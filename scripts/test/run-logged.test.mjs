import test from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { join, resolve } from "node:path";
import { tmpdir } from "node:os";
import { once } from "node:events";
const runner = resolve(import.meta.dirname, "../run-logged.mjs");
function fixture() {
  const root = mkdtempSync(join(tmpdir(), "postbox-log-test-"));
  execFileSync("git", ["init", "-q", root]);
  mkdirSync(join(root, ".kitchen"));
  writeFileSync(join(root, ".gitignore"), ".kitchen/\n");
  const env = { ...process.env, INIT_CWD: root };
  delete env.POSTBOX_CHECK_LOG_ACTIVE;
  return { root, env };
}
function readLog(output) {
  assert.equal(output.trim().split("\n").length, 1, output);
  return readFileSync(output.match(/; log: ([^;\n]+)/)[1], "utf8");
}
for (const code of [0, 7])
  test(`logs complete stdout/stderr with one result line and preserves exit ${code}`, () => {
    const { root, env } = fixture();
    try {
      const p = spawnSync(
        process.execPath,
        [
          runner,
          "fixture",
          process.execPath,
          "-e",
          `console.log('out'); console.error('err'); process.exitCode=${code}`,
        ],
        { cwd: root, env, encoding: "utf8" },
      );
      assert.equal(p.status, code);
      assert.match(p.stdout, new RegExp(`^${code ? "FAIL" : "PASS"} fixture`));
      const log = readLog(p.stdout);
      assert.match(log, /out/);
      assert.match(log, /err/);
      assert.equal(p.stderr, "");
      assert.equal(
        execFileSync("git", ["status", "--porcelain"], {
          cwd: root,
          encoding: "utf8",
        }).includes(".kitchen"),
        false,
      );
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });
test("nested check details are retained in the owning log", () => {
  const { root, env } = fixture();
  try {
    const p = spawnSync(
      process.execPath,
      [
        runner,
        "outer",
        process.execPath,
        runner,
        "inner",
        process.execPath,
        "-e",
        "console.log('nested details'); process.exitCode=9",
      ],
      { cwd: root, env, encoding: "utf8" },
    );
    assert.equal(p.status, 9);
    assert.match(readLog(p.stdout), /nested details/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
test("a missing executable fails with a result and log", () => {
  const { root, env } = fixture();
  try {
    const p = spawnSync(
      process.execPath,
      [runner, "missing", "postbox-nonexistent-executable"],
      { cwd: root, env, encoding: "utf8" },
    );
    assert.equal(p.status, 1);
    assert.match(p.stdout, /^FAIL missing/);
    readLog(p.stdout);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
test("SIGINT is forwarded and the wrapper waits for child cleanup", async () => {
  const { root, env } = fixture();
  const child = spawn(
    process.execPath,
    [
      runner,
      "interrupted",
      process.execPath,
      "-e",
      "process.on('SIGINT',()=>setTimeout(()=>{console.log('cleanup complete');process.exit(3)},50)); console.log('ready'); setInterval(()=>{},1000)",
    ],
    { cwd: root, env, stdio: ["ignore", "pipe", "pipe"] },
  );
  let output = "";
  child.stdout.on("data", (chunk) => {
    output += chunk;
  });
  const timeout = setTimeout(() => child.kill("SIGKILL"), 10000);
  try {
    // The child's output is already in its log; poll that bounded readiness only.
    const { readdirSync } = await import("node:fs");
    for (let attempt = 0; ; attempt++) {
      const files = readdirSync(join(root, ".kitchen"), {
        recursive: true,
      }).filter((p) => p.endsWith(".log"));
      if (
        files.some((p) =>
          readFileSync(join(root, ".kitchen", p), "utf8").includes("ready"),
        )
      )
        break;
      if (attempt === 100) throw Error("child did not become ready");
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    const exited = once(child, "exit");
    child.kill("SIGINT");
    const [code] = await exited;
    assert.equal(code, 3);
    assert.match(readLog(output), /cleanup complete/);
  } finally {
    clearTimeout(timeout);
    child.kill("SIGKILL");
    rmSync(root, { recursive: true, force: true });
  }
});
