import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  cpSync,
  globSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";

const source = resolve(import.meta.dirname, "../..");
const currentVersion = JSON.parse(
  readFileSync(join(source, "package.json"), "utf8"),
).version;
const nextVersion = currentVersion
  .split(".")
  .map((part, i) => (i === 2 ? String(BigInt(part) + 1n) : part))
  .join(".");
const workspaceFiles = globSync(
  ["packages/*/package.json", "apps/*/package.json"],
  { cwd: source },
).sort();
const fixtureFile = "packages/protocol/fixtures/android/contract.json";
const files = [
  "package.json",
  "package-lock.json",
  ...workspaceFiles,
  "README.md",
  "docs/protocol.md",
  fixtureFile,
  "scripts/version-set.mjs",
  "scripts/version-check.mjs",
  "scripts/version-management.mjs",
  "scripts/android-contract-inputs.mjs",
];
function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), "postbox-version-test-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const put = (file, text) => {
    mkdirSync(dirname(join(root, file)), { recursive: true });
    writeFileSync(join(root, file), text);
  };
  for (const file of files) {
    mkdirSync(dirname(join(root, file)), { recursive: true });
    cpSync(join(source, file), join(root, file));
  }
  const read = (file) => readFileSync(join(root, file), "utf8");
  const json = (file) => JSON.parse(read(file));
  const run = (script, ...args) =>
    spawnSync(process.execPath, [`scripts/${script}.mjs`, ...args], {
      cwd: root,
      encoding: "utf8",
    });
  const npm = (...args) =>
    spawnSync("npm", ["run", ...args], { cwd: root, encoding: "utf8" });
  return { root, put, read, json, run, npm };
}

function assertSuccess(result) {
  assert.equal(result.status, 0, result.stdout + result.stderr);
}

test("npm version:set dry run lists every planned file and writes no bytes", (t) => {
  const f = fixture(t);
  const before = files.map(f.read);
  const result = f.npm("version:set", "--", nextVersion, "--dry-run");
  assertSuccess(result);
  assert.match(result.stdout, /Dry run/);
  const listed = result.stdout
    .split("\n")
    .filter((line) => line.startsWith("- "))
    .map((line) => line.slice(2));
  assert.deepEqual(
    listed.sort(),
    [
      "package.json",
      "package-lock.json",
      ...workspaceFiles,
      "README.md",
      "docs/protocol.md",
      fixtureFile,
    ].sort(),
  );
  assert.deepEqual(files.map(f.read), before);
});

test("npm version:set honors dry-run and force flags without the script separator", (t) => {
  const f = fixture(t);
  const before = files.map(f.read);
  for (const args of [
    [nextVersion, "--dry-run"],
    ["0.0.0", "--dry-run", "--force"],
  ]) {
    const result = f.npm("version:set", ...args);
    assertSuccess(result);
    assert.match(result.stdout, /Dry run/);
    assert.deepEqual(files.map(f.read), before);
  }
});

test("npm lint adds version validation and preserves the existing lint failure", (t) => {
  const f = fixture(t);
  assertSuccess(f.npm("version:check"));
  f.put(
    "scripts/lint.mjs",
    'console.error("original-lint-sentinel"); process.exitCode = 42;',
  );
  const existing = f.npm("lint");
  assert.equal(existing.status, 42, existing.stdout + existing.stderr);
  assert.match(existing.stderr, /original-lint-sentinel/);
  const workspace = f.json(workspaceFiles[0]);
  workspace.version = "0.0.0";
  f.put(workspaceFiles[0], JSON.stringify(workspace));
  const mismatch = f.npm("lint");
  assert.equal(mismatch.status, 1, mismatch.stdout + mismatch.stderr);
  assert.match(mismatch.stderr, /Version mismatch/);
  assert.doesNotMatch(mismatch.stderr, /original-lint-sentinel/);
});

test("real run changes only version fields, preserving lock metadata and independent versions", (t) => {
  const f = fixture(t);
  // Preserve even noncanonical lock formatting, and metadata npm has stripped in the past.
  const lock = f.json("package-lock.json");
  lock.packages["node_modules/external-fixture"] = {
    version: currentVersion,
    resolved: "https://example.invalid/package.tgz",
    integrity: "sha512-example",
    license: "MIT",
    hasInstallScript: true,
    devOptional: true,
    os: ["darwin"],
    funding: { url: "https://example.invalid/fund" },
    dependencies: { "external-also": currentVersion },
  };
  lock.packages["packages/server"].peerDependencies = {
    "@pi-postbox/protocol": `^${currentVersion}`,
  };
  f.put("package-lock.json", JSON.stringify(lock, null, 4) + "\r\n");
  const server = f.json("packages/server/package.json");
  server.peerDependencies = { "@pi-postbox/protocol": `^${currentVersion}` };
  server.optionalDependencies = {
    "@pi-postbox/extension": `workspace:~${currentVersion}`,
  };
  server.devDependencies = { external: currentVersion };
  f.put("packages/server/package.json", JSON.stringify(server, null, 2) + "\n");
  const independentDocs = `Android ${currentVersion}; protocol ${currentVersion}; protocol package ${currentVersion}; dependency ${currentVersion}.\n`;
  f.put("docs/independent.md", independentDocs);
  const historicalDocs = `- Package ${currentVersion} used an older protocol.\n`;
  f.put("docs/adr/history.md", historicalDocs);
  const beforeLock = f.read("package-lock.json");
  const beforeFixture = f.json(fixtureFile);
  const beforeReadme = f.read("README.md");
  const beforeProtocol = f.read("docs/protocol.md");
  assertSuccess(f.run("version-set", nextVersion));
  assertSuccess(f.run("version-check"));
  for (const file of ["package.json", ...workspaceFiles])
    assert.equal(f.json(file).version, nextVersion);
  const afterLock = f.json("package-lock.json");
  assert.equal(afterLock.version, nextVersion);
  afterLock.version = lock.version;
  for (const file of ["package.json", ...workspaceFiles]) {
    const key =
      file === "package.json" ? "" : file.slice(0, -"/package.json".length);
    assert.equal(afterLock.packages[key].version, nextVersion);
    afterLock.packages[key].version = lock.packages[key].version;
    for (const field of [
      "dependencies",
      "devDependencies",
      "peerDependencies",
      "optionalDependencies",
    ]) {
      for (const [name, old] of Object.entries(
        lock.packages[key][field] ?? {},
      )) {
        if (name.startsWith("@pi-postbox/")) {
          assert.equal(
            afterLock.packages[key][field][name],
            old.replace(currentVersion, nextVersion),
          );
          afterLock.packages[key][field][name] = old;
        }
      }
    }
  }
  assert.deepEqual(afterLock, lock, "no other lockfile data changed");
  assert.equal(
    f.read("package-lock.json").replaceAll(nextVersion, currentVersion),
    beforeLock,
    "no other lockfile bytes changed",
  );
  const afterServer = f.json("packages/server/package.json");
  assert.equal(
    afterServer.peerDependencies["@pi-postbox/protocol"],
    `^${nextVersion}`,
  );
  assert.equal(
    afterServer.optionalDependencies["@pi-postbox/extension"],
    `workspace:~${nextVersion}`,
  );
  assert.equal(afterServer.devDependencies.external, currentVersion);
  assert.equal(
    f.read("README.md"),
    beforeReadme.replace(
      `npm package is version ${currentVersion}`,
      `npm package is version ${nextVersion}`,
    ),
  );
  assert.equal(
    f.read("docs/protocol.md"),
    beforeProtocol.replace(
      `- Package ${currentVersion}`,
      `- Package ${nextVersion}`,
    ),
  );
  assert.equal(f.read("docs/independent.md"), independentDocs);
  assert.equal(f.read("docs/adr/history.md"), historicalDocs);
  const afterFixture = f.json(fixtureFile);
  assert.equal(afterFixture.fixtures.health.version, nextVersion);
  assert.equal(afterFixture.fixtures.health.buildId, `${nextVersion}+contract`);
  afterFixture.fixtures.health.version = beforeFixture.fixtures.health.version;
  afterFixture.fixtures.health.buildId = beforeFixture.fixtures.health.buildId;
  assert.deepEqual(
    afterFixture,
    beforeFixture,
    "wire/protocol/Android identities unchanged",
  );
  // Release-only regeneration must exactly match a fresh full generation. This
  // also catches any future app-version fields added to the full generator.
  const releaseFixture = f.read(fixtureFile);
  for (const file of [
    "scripts/generate-android-protocol-contract.mjs",
    "apps/android/app/build.gradle.kts",
    "apps/android/app/src/main/java/dev/pi/postbox/protocol/GeneratedPostboxProtocolContract.kt",
    "packages/protocol/src",
    "packages/protocol/dist",
  ]) {
    mkdirSync(dirname(join(f.root, file)), { recursive: true });
    cpSync(join(source, file), join(f.root, file), { recursive: true });
  }
  symlinkSync(
    join(source, "node_modules"),
    join(f.root, "node_modules"),
    "dir",
  );
  assertSuccess(f.run("generate-android-protocol-contract"));
  assert.equal(f.read(fixtureFile), releaseFixture);
});

test("rejects malformed, reused and backwards versions without writing; force is explicit", (t) => {
  const f = fixture(t);
  const before = files.map(f.read);
  for (const args of [
    [],
    ["1.2"],
    ["v1.2.3"],
    ["01.2.3"],
    ["1.2.3.4"],
    ["1.2.3-beta"],
    ["1.2.3+meta"],
    ["-1.2.3"],
    ["1.2.3\n"],
    [currentVersion],
    ["0.0.0"],
    [currentVersion, "--dry-run"],
    [nextVersion, "--unknown"],
    [nextVersion, "extra"],
    [nextVersion, "--force", "--force"],
  ]) {
    const result = f.run("version-set", ...args);
    assert.notEqual(result.status, 0, JSON.stringify(args));
    assert.deepEqual(files.map(f.read), before);
  }
  const same = f.run("version-set", currentVersion, "--force");
  assertSuccess(same);
  assert.match(same.stdout, /\(0 files\)/);
  assertSuccess(f.run("version-set", "0.0.0", "--force", "--dry-run"));
  assert.deepEqual(files.map(f.read), before);
  assertSuccess(f.run("version-set", "0.0.0", "--force"));
  assertSuccess(f.run("version-check"));
});

test("numeric semver ordering handles minor/major transitions and arbitrarily large components", (t) => {
  const f = fixture(t);
  assertSuccess(f.run("version-set", "1.9.9", "--force"));
  assertSuccess(f.run("version-set", "1.10.0"));
  assert.notEqual(f.run("version-set", "1.9.99").status, 0);
  assertSuccess(f.run("version-set", "2.0.0"));
  assertSuccess(f.run("version-set", "9007199254740993.0.0"));
  assert.notEqual(f.run("version-set", "9007199254740992.99.99").status, 0);
});

test("version:check refuses each manifest, lock, pin and fixture mismatch", (t) => {
  const f = fixture(t);
  assertSuccess(f.run("version-check"));
  const cases = [
    [
      "package.json",
      (data) => {
        data.version = "0.0.0";
      },
    ],
    ...workspaceFiles.map((file) => [
      file,
      (data) => {
        data.version = "0.0.0";
      },
    ]),
    [
      "package-lock.json",
      (data) => {
        data.version = "0.0.0";
      },
    ],
    [
      "package-lock.json",
      (data) => {
        data.packages[""].version = "0.0.0";
      },
    ],
    [
      "package-lock.json",
      (data) => {
        data.packages["apps/web"].version = "0.0.0";
      },
    ],
    [
      "package-lock.json",
      (data) => {
        data.packages["packages/server"].dependencies["@pi-postbox/protocol"] =
          "0.0.0";
      },
    ],
    [
      "package-lock.json",
      (data) => {
        delete data.packages["packages/server"];
      },
    ],
    [
      "packages/server/package.json",
      (data) => {
        data.dependencies["@pi-postbox/protocol"] = "0.0.0";
      },
    ],
    [
      fixtureFile,
      (data) => {
        data.fixtures.health.version = "0.0.0";
      },
    ],
    [
      fixtureFile,
      (data) => {
        data.fixtures.health.buildId = "stale";
      },
    ],
  ];
  for (const [file, mutate] of cases) {
    const original = f.read(file);
    const data = JSON.parse(original);
    mutate(data);
    f.put(file, JSON.stringify(data));
    const result = f.run("version-check");
    assert.notEqual(result.status, 0, file);
    assert.match(result.stderr, /Version mismatch|Missing.*workspace entry/);
    f.put(file, original);
  }
});

test("documented version drift blocks version:check and version:set without writing", (t) => {
  const f = fixture(t);
  for (const [file, label] of [
    ["README.md", "npm package is version"],
    ["docs/protocol.md", "- Package"],
  ]) {
    const original = f.read(file);
    f.put(
      file,
      original.replace(`${label} ${currentVersion}`, `${label} 0.0.0`),
    );
    const before = files.map(f.read);
    for (const [script, args] of [
      ["version-check", []],
      ["version-set", [nextVersion]],
      ["version-set", [nextVersion, "--dry-run", "--force"]],
    ]) {
      const result = f.run(script, ...args);
      assert.notEqual(result.status, 0, script);
      assert.match(result.stderr, /Version mismatch/);
      assert.ok(result.stderr.includes(file), result.stderr);
      assert.deepEqual(files.map(f.read), before);
    }
    f.put(file, original);
  }
  assertSuccess(f.run("version-check"));
});

test("literal build-ID guard covers raw strings and escaped regexes in each test tree", (t) => {
  const f = fixture(t);
  // Assemble forbidden examples so this test itself contains no literal pin.
  const version = ["1", "2", "3"].join(".");
  const examples = [
    `const build = "${version}+sha256.0123456789abcdef";`,
    `const build = /^${version.replaceAll(".", "\\.")}\\+sha256\\.[a-f0-9]{16}$/;`,
    `const build = "^${version.replaceAll(".", "\\\\.")}\\\\+sha256";`,
  ];
  for (const file of [
    "packages/server/test/pin.test.ts",
    "packages/protocol/src/pin.test.ts",
    "apps/web/src/pin.test.ts",
    "scripts/test/pin.test.mjs",
    "apps/android/app/src/test/PinTest.kt",
  ]) {
    for (const example of examples) {
      f.put(file, example);
      const result = f.run("version-check");
      assert.notEqual(result.status, 0, example);
      assert.ok(result.stderr.includes(`${file}:1`), result.stderr);
    }
    f.put(
      file,
      "const version = package.version; const build = `${version}+sha256.example`;",
    );
  }
  assertSuccess(f.run("version-check"));
});

test("missing version fields fail before any file is written", (t) => {
  const f = fixture(t);
  const lock = f.json("package-lock.json");
  delete lock.packages["apps/web"].version;
  f.put("package-lock.json", JSON.stringify(lock));
  const before = files.map(f.read);
  const result = f.run("version-set", nextVersion);
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /Version mismatch/);
  assert.deepEqual(files.map(f.read), before);
});
