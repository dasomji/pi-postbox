import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { runInNewContext } from "node:vm";
import { parse } from "yaml";
const root = resolve(import.meta.dirname, "../..");
test("full contract requires an explicit base and rejects unsupported partitions before running gates", () => {
  for (const args of [[], ["--part", "bogus"], ["--part", "node"]]) {
    const p = spawnSync(process.execPath, ["scripts/check-full.mjs", ...args], {
      cwd: root,
      encoding: "utf8",
    });
    assert.notEqual(p.status, 0);
    assert.match(p.stderr, /Usage|explicit base/);
  }
});
test("full contract rejects empty and option-shaped comparison values before gates", () => {
  for (const flag of ["--base", "--push"]) {
    for (const value of ["", "--staged", "--push", "-x"]) {
      const p = spawnSync(
        process.execPath,
        ["scripts/check-full.mjs", flag, value],
        {
          cwd: root,
          encoding: "utf8",
        },
      );
      assert.notEqual(p.status, 0);
      assert.match(p.stderr, /Usage/);
      assert.equal(p.stdout, "", "must reject before starting any gate");
    }
  }
});
test("verify:app refuses CI before a build or fixture can start", () => {
  const p = spawnSync(process.execPath, ["scripts/verify-app.mjs"], {
    cwd: root,
    env: { ...process.env, CI: "true" },
    encoding: "utf8",
  });
  assert.notEqual(p.status, 0);
  assert.match(p.stderr, /refuses CI/);
  assert.doesNotMatch(p.stdout, /build|server/);
});

test("recovery workflow validates its environment base before invoking gates", () => {
  const workflow = readFileSync(
    resolve(root, ".github/workflows/ci.yml"),
    "utf8",
  );
  const step = workflow
    .split("- name: Full Node contract (reviewed recovery base)")[1]
    .split("\n  android:")[0];
  assert.match(step, /POSTBOX_BASE_REF: \$\{\{ inputs.base \}\}/);
  const command = step
    .split("        run: |\n")[1]
    ?.replace(/^          /gm, "");
  assert.ok(command, "recovery must validate before running check:full");
  assert.doesNotMatch(command, /\$\{\{/);
  // Replace only the external npm command: accepted input exits at this sentinel.
  for (const [base, accepted] of [
    ["", false],
    ["--staged", false],
    ["HEAD", false],
    ["abc123", false],
    ["0".repeat(40), false],
    ["a".repeat(40), true],
    ["refs/heads/main", true],
    ["origin/main", true],
  ]) {
    const p = spawnSync(
      "bash",
      ["-e", "-c", `npm() { echo gates-started; };\n${command}`],
      {
        encoding: "utf8",
        env: { ...process.env, POSTBOX_BASE_REF: base },
      },
    );
    assert.equal(p.status === 0, accepted, `${base}: ${p.stdout}${p.stderr}`);
    assert.equal(p.stdout.includes("gates-started"), accepted);
  }
});

const ci = parse(
  readFileSync(resolve(root, ".github/workflows/ci.yml"), "utf8"),
);
const publish = parse(
  readFileSync(resolve(root, ".github/workflows/publish.yml"), "utf8"),
);

test("successful CI requires both unconditional full-contract jobs", () => {
  for (const name of ["validate", "android"]) {
    const job = ci.jobs[name];
    assert.ok(job, `${name} must exist`);
    assert.equal(job.if, undefined, `${name} must not skip`);
    assert.equal(job["continue-on-error"], undefined);
    assert.ok(job.steps.every((step) => !step["continue-on-error"]));
  }
  for (const event of ["pull_request", "push", "workflow_dispatch"]) {
    const step = ci.jobs.validate.steps.find(
      (step) => step.if === `github.event_name == '${event}'`,
    );
    assert.match(step.run, /npm run check:full -- --part node --(?:base|push)/);
  }
  const android = ci.jobs.android.steps.find(
    (step) => step.run === "npm run check:full -- --part android",
  );
  assert.ok(android);
  assert.equal(android.if, undefined);
});

test("publishing accepts only successful same-repository main CI at its own SHA", () => {
  assert.deepEqual(publish.on, {
    workflow_run: {
      workflows: [ci.name],
      types: ["completed"],
      branches: ["main"],
    },
  });
  const sha = "a".repeat(40);
  const run = {
    conclusion: "success",
    head_branch: "main",
    head_repository: { full_name: "dasomji/pi-postbox" },
    head_sha: sha,
    event: "push",
  };
  for (const [label, overrides, accepted] of [
    ["main push", {}, true],
    ["successful rerun", { run_attempt: 2 }, true],
    ["reviewed recovery", { event: "workflow_dispatch" }, true],
    ["pull request", { event: "pull_request" }, false],
    ["other event", { event: "schedule" }, false],
    ["other branch", { head_branch: "feature" }, false],
    ["superseded SHA", { head_sha: "b".repeat(40) }, false],
    ["missing SHA", { head_sha: null }, false],
    ["fork", { head_repository: { full_name: "fork/pi-postbox" } }, false],
    ...["failure", "cancelled", "skipped", "neutral", "timed_out", null].map(
      (conclusion) => [String(conclusion), { conclusion }, false],
    ),
    [
      "failed recovery",
      { event: "workflow_dispatch", conclusion: "failure" },
      false,
    ],
  ]) {
    assert.equal(
      runInNewContext(publish.jobs.release.if, {
        github: {
          sha,
          repository: "dasomji/pi-postbox",
          event: { workflow_run: { ...run, ...overrides } },
        },
      }),
      accepted,
      label,
    );
  }
});

test("release checks use the tested SHA, retain OIDC, and serialize by package version", () => {
  assert.deepEqual(publish.permissions, { contents: "read" });
  assert.deepEqual(publish.jobs.publish.permissions, {
    contents: "read",
    "id-token": "write",
  });
  assert.equal(publish.jobs.release.permissions, undefined);
  assert.equal(publish.jobs.publish.needs, "release");
  assert.equal(publish.jobs.publish.if, undefined);
  assert.equal(
    publish.env.POSTBOX_RELEASE_SHA,
    "${{ github.event.workflow_run.head_sha }}",
  );
  for (const job of Object.values(publish.jobs)) {
    assert.equal(job.steps[0].uses, "actions/checkout@v7");
    assert.equal(
      job.steps[0].with.ref,
      "${{ github.event.workflow_run.head_sha }}",
    );
    assert.match(
      job.steps[1].run,
      /test "\$\(git rev-parse HEAD\)" = "\$POSTBOX_RELEASE_SHA"/,
    );
    assert.equal(job["continue-on-error"], undefined);
    assert.ok(job.steps.every((step) => !step["continue-on-error"]));
  }
  assert.equal(
    publish.jobs.release.outputs.version,
    "${{ steps.package.outputs.version }}",
  );
  assert.equal(publish.jobs.release.steps[1].id, "package");
  assert.match(
    publish.jobs.release.steps[1].run,
    /require\("\.\/package.json"\).version/,
  );
  assert.deepEqual(publish.jobs.publish.concurrency, {
    group: "npm-publish-${{ needs.release.outputs.version }}",
    "cancel-in-progress": false,
  });
  const steps = publish.jobs.publish.steps;
  for (const command of [
    "npm ci",
    "npm run check:android-protocol-contract",
    "./apps/android/gradlew -p apps/android testDebugUnitTest lintDebug assembleDebug",
    "npm run typecheck",
    "npm test",
    "npm run check -w @pi-postbox/web",
    "npm run build",
    "npm run smoke",
    "npm pack --dry-run",
  ]) {
    const index = steps.findIndex((step) => step.run === command);
    assert.ok(index >= 0, `release check retained: ${command}`);
    assert.equal(steps[index].if, undefined);
    assert.ok(index < steps.findIndex((step) => step.id === "registry"));
  }
  for (const workflow of [ci, publish]) {
    const sdk = Object.values(workflow.jobs)
      .flatMap((job) => job.steps)
      .find((step) => step.uses?.startsWith("android-actions/setup-android@"));
    assert.equal(
      sdk.uses,
      "android-actions/setup-android@9fc6c4e9069bf8d3d10b2204b1fb8f6ef7065407",
    );
    assert.equal(sdk.with.packages, "platform-tools");
  }
  const last = steps.at(-1);
  assert.equal(last.if, "steps.registry.outputs.published == 'false'");
  assert.equal(last.run, "npm publish --access public --provenance");
  assert.equal(steps.at(-2).name, "Refuse moving latest backwards");
  assert.equal(steps.at(-2).if, last.if);
});

function runRegistryRead(command, env) {
  const dir = mkdtempSync(join(tmpdir(), "postbox-registry-test-"));
  try {
    const output = join(dir, "outputs");
    const args = join(dir, "args");
    const p = spawnSync(
      "bash",
      [
        "-e",
        "-o",
        "pipefail",
        "-c",
        `npm() {
          printf '%s\\n' "$@" >> "$NPM_ARGS"
          case "$3" in
            version)
              printf '%s' "$REGISTRY_RESPONSE"
              return "$REGISTRY_STATUS" ;;
            gitHead)
              printf '%s' "$REGISTRY_GIT_HEAD"
              return "$REGISTRY_GIT_HEAD_STATUS" ;;
            dist-tags.latest)
              printf '%s' "$REGISTRY_LATEST"
              return "$REGISTRY_LATEST_STATUS" ;;
            *) echo "Unexpected npm command" >&2; return 99 ;;
          esac
        }
        ${command}`,
      ],
      {
        cwd: root,
        encoding: "utf8",
        env: {
          ...process.env,
          TMPDIR: dir,
          GITHUB_OUTPUT: output,
          NPM_ARGS: args,
          REGISTRY_GIT_HEAD_STATUS: "0",
          REGISTRY_LATEST_STATUS: "0",
          ...env,
        },
      },
    );
    return {
      ...p,
      args: readFileSync(args, "utf8"),
      output: existsSync(output) ? readFileSync(output, "utf8") : null,
    };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test("registry guard skips only the same published commit and fails closed on lookup errors", () => {
  const command = publish.jobs.publish.steps.find(
    (step) => step.id === "registry",
  ).run;
  const { name, version } = JSON.parse(
    readFileSync(resolve(root, "package.json"), "utf8"),
  );
  const sha = "a".repeat(40);
  for (const [
    label,
    status,
    response,
    published,
    gitHead = sha,
    gitHeadStatus = 0,
  ] of [
    ["already published from same commit", 0, JSON.stringify(version), true],
    ["version reused", 0, JSON.stringify(version), null, "b".repeat(40)],
    ["missing gitHead", 0, JSON.stringify(version), null, ""],
    ["gitHead lookup failure", 0, JSON.stringify(version), null, "", 1],
    ["unpublished", 1, '{"error":{"code":"E404"}}', false],
    ["network error", 1, '{"error":{"code":"ECONNRESET"}}', null],
    ["registry error", 1, '{"error":{"code":"E500"}}', null],
    ["auth error", 1, '{"error":{"code":"E403"}}', null],
    ["malformed error", 1, "unavailable", null],
    ["empty result", 0, "", null],
    ["unexpected version", 0, '"0.0.0-unexpected"', null],
  ]) {
    const p = runRegistryRead(command, {
      POSTBOX_RELEASE_SHA: sha,
      REGISTRY_STATUS: String(status),
      REGISTRY_RESPONSE: response,
      REGISTRY_GIT_HEAD: gitHead,
      REGISTRY_GIT_HEAD_STATUS: String(gitHeadStatus),
    });
    assert.equal(p.status === 0, published !== null, `${label}: ${p.stderr}`);
    const queriedGitHead = status === 0 && response === JSON.stringify(version);
    assert.equal(
      p.args,
      `view\n${name}@${version}\nversion\n--json\n--registry=https://registry.npmjs.org\n` +
        (queriedGitHead
          ? `view\n${name}@${version}\ngitHead\n--registry=https://registry.npmjs.org\n`
          : ""),
      "only exact-version registry reads are allowed in this test",
    );
    assert.equal(
      p.output,
      published === null ? null : `published=${published}\n`,
    );
    if (published)
      assert.match(p.stdout, /already published from .*; skipping/);
    if (queriedGitHead && gitHead !== sha && gitHeadStatus === 0) {
      assert.match(p.stderr, /version reused for a different repository state/);
    }
  }
});

test("latest guard compares semantic versions and refuses a backwards release", () => {
  const command = publish.jobs.publish.steps.at(-2).run;
  const { name, version } = JSON.parse(
    readFileSync(resolve(root, "package.json"), "utf8"),
  );
  for (const [latest, accepted, status = 0] of [
    [version, true],
    ["0.0.1", true],
    [`${version}-beta.1`, true],
    [`${version}+build.1`, true],
    ["99.0.0", false],
    ["99.0.0-beta.1", false],
    ["invalid", false],
    [null, false],
    [42, false],
    [version, false, 1],
  ]) {
    const p = runRegistryRead(command, {
      REGISTRY_LATEST: JSON.stringify(latest),
      REGISTRY_LATEST_STATUS: String(status),
    });
    assert.equal(p.status === 0, accepted, `${latest}: ${p.stderr}`);
    assert.equal(
      p.args,
      `view\n${name}\ndist-tags.latest\n--json\n--registry=https://registry.npmjs.org\n`,
    );
    if (latest?.startsWith?.("99.")) {
      assert.match(p.stderr, /Refusing to move npm latest backwards/);
    }
  }
});
