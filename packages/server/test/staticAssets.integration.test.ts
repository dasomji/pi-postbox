// postbox:reads-repository
import { spawn } from "node:child_process";
import { cp, mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { createRuntimeBuildId } from "../src/runtimeIdentity.js";
import { readUiAssetManifest } from "../src/staticAssets.js";

const cleanups: Array<() => Promise<unknown>> = [];
afterEach(async () => {
  // A failed/timed-out child cleanup must not prevent later root-directory
  // cleanup. Try every teardown, then retain every failure for the test report.
  const errors = [];
  for (const cleanup of cleanups.splice(0).reverse()) {
    try { await cleanup(); } catch (error) { errors.push(error); }
  }
  if (errors.length) throw new AggregateError(errors, "Asset fixture cleanup failed");
});

async function within<T>(promise: Promise<T>, label: string): Promise<T> {
  let timer: NodeJS.Timeout | undefined;
  try {
    return await Promise.race([promise, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`Timed out: ${label}`)), 10_000);
    })]);
  } finally {
    clearTimeout(timer);
  }
}

// Exercise the built CLI's identity/options/bootstrap with a real production
// profile, but bind port 0 directly so neither canonical port is ever touched.
const runner = `
import { createCliPostboxApp, parseCliOptions } from './packages/server/dist/cli.js';
const options = parseCliOptions(process.argv.slice(1), {});
const app = await createCliPostboxApp(options);
process.once('SIGTERM', () => { void app.close(); });
const address = await app.listen({ host: '127.0.0.1', port: 0 });
console.log('ASSETS_READY ' + JSON.stringify({ url: address, startedAt: performance.timeOrigin, pid: process.pid }));
`;

async function startServer(root: string, extraArgs: string[] = [], script = runner) {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("PI_POSTBOX_")));
  const child = spawn(process.execPath, ["--input-type=module", "-e", script, "--",
    "--profile=production", `--profile-state-dir=${root}`, "--database=:memory:", "--no-tailscale", ...extraArgs
  ], {
    cwd: root,
    env: { ...env, HOME: root, XDG_CONFIG_HOME: join(root, "config"), XDG_STATE_HOME: join(root, "state"), TMPDIR: join(root, "tmp") },
    stdio: ["ignore", "pipe", "pipe"]
  });
  const exited = new Promise<{ code: number | null; signal: NodeJS.Signals | null }>((resolve, reject) => {
    child.once("exit", (code, signal) => resolve({ code, signal }));
    child.once("error", reject);
  });
  cleanups.push(async () => {
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGTERM");
    try { await within(exited, "asset server cleanup"); }
    catch (error) { child.kill("SIGKILL"); await exited; throw error; }
  });
  let output = "";
  child.stderr.on("data", (data) => { output += data.toString(); });
  const receipt = await within(new Promise<{ url: string; startedAt: number; pid: number }>((resolve, reject) => {
    child.stdout.on("data", (data) => {
      output += data.toString();
      const receipt = output.match(/ASSETS_READY (\{[^\n]+\})/)?.[1];
      if (receipt) resolve(JSON.parse(receipt));
    });
    void exited.then((result) => reject(new Error(`Server exited before ready: ${JSON.stringify(result)}\n${output}`)), reject);
  }), "asset server startup");
  expect([32187, 45795]).not.toContain(Number(new URL(receipt.url).port));
  return { ...receipt, exitNow: async () => {
    child.kill("SIGUSR2");
    expect(await within(exited, "asset server exit backstop"), output).toEqual({ code: 23, signal: null });
  }, stop: async () => {
    child.kill("SIGTERM");
    expect(await within(exited, "asset server shutdown"), output).toEqual({ code: 0, signal: null });
  } };
}

describe("built executable/static asset consistency", () => {
  it.each([false, true])("keeps its original UI after build output replacement (explicit override: %s)", async (override) => {
    const root = await mkdtemp(join(tmpdir(), "postbox-built-assets-"));
    cleanups.push(() => rm(root, { recursive: true, force: true }));
    const dist = join(root, "packages/server/dist");
    await mkdir(join(root, "packages/server"), { recursive: true });
    await mkdir(join(root, "tmp"));
    await cp(resolve("packages/server/dist"), dist, { recursive: true });
    await cp(resolve("packages/server/package.json"), join(root, "packages/server/package.json"));
    await cp(resolve("packages/protocol/dist"), join(root, "packages/protocol/dist"), { recursive: true });
    await cp(resolve("packages/protocol/package.json"), join(root, "packages/protocol/package.json"));
    await symlink(resolve("node_modules"), join(root, "node_modules"), "dir");
    const uiRoot = override ? join(root, "custom-ui") : join(dist, "public");
    if (override) await cp(join(dist, "public"), uiRoot, { recursive: true });
    const manifest = readUiAssetManifest(uiRoot);
    const { version } = JSON.parse(await readFile(join(root, "packages/server/package.json"), "utf8"));
    const expectedBuildId = createRuntimeBuildId(version, dist, manifest);
    const originalIndex = await readFile(join(uiRoot, "index.html"), "utf8");
    const originalFiles = new Map(await Promise.all([...manifest.files.keys()].map(async (name) =>
      [name, await readFile(join(uiRoot, name))] as const)));
    const newestBuildMs = Math.max(...await Promise.all([join(dist, "cli.js"), ...[...manifest.files.keys()].map((name) => join(uiRoot, name))]
      .map(async (path) => (await stat(path)).mtimeMs)));
    const args = override ? [`--ui-dist-dir=${uiRoot}`] : [];
    const server = await startServer(root, args);
    expect(await readdir(join(root, "ui-snapshots"))).toHaveLength(1);
    expect(server.startedAt).toBeGreaterThan(newestBuildMs);
    const health = await (await fetch(`${server.url}/healthz`)).json();
    expect(health).toMatchObject({ version, buildId: expectedBuildId, profile: { kind: "production", id: "production" } });

    // Replace the entire build: old hashed files vanish, new names and index
    // arrive, and stable names change too. No sleeps or filesystem timestamps
    // decide correctness; the snapshot is complete before readiness is printed.
    await rm(uiRoot, { recursive: true });
    await mkdir(join(uiRoot, "assets"), { recursive: true });
    await writeFile(join(uiRoot, "assets", "replacement-01234567.js"), "console.log('replacement UI');");
    await writeFile(join(uiRoot, "assets", "replacement-01234567.css"), "body { color: red }");
    const replacementIndex = '<html>replacement UI<script src="/assets/replacement-01234567.js"></script></html>';
    await writeFile(join(uiRoot, "index.html"), replacementIndex);
    await writeFile(join(uiRoot, "sw.js"), "// replacement service worker");

    for (const [name] of manifest.files) {
      const response = await fetch(`${server.url}/${name}`);
      expect(response.status, name).toBe(200);
      expect(Buffer.from(await response.arrayBuffer()), name).toEqual(originalFiles.get(name));
      expect(response.headers.get("etag"), name).toBeTruthy();
      if (name === "index.html") expect(response.headers.get("cache-control")).toBe("no-cache");
      else expect(response.headers.get("cache-control")).toBe("public, max-age=0");
      // Avoid fetch's implicit request no-cache on conditional requests, which
      // deliberately bypasses @fastify/send's freshness check.
      expect((await fetch(`${server.url}/${name}`, { headers: {
        "if-none-match": response.headers.get("etag")!, "cache-control": "max-age=0"
      } })).status, name).toBe(304);
    }
    for (const path of ["/", "/questions/example"]) {
      const response = await fetch(`${server.url}${path}`, { headers: { accept: "text/html" } });
      expect(await response.text()).toBe(originalIndex);
      expect(response.headers.get("cache-control")).toBe("no-cache");
    }
    expect((await fetch(`${server.url}/assets/replacement-01234567.js`)).status).toBe(404);
    expect((await (await fetch(`${server.url}/healthz`)).json()).buildId).toBe(expectedBuildId);
    const newBuildId = createRuntimeBuildId(version, dist, readUiAssetManifest(uiRoot));
    expect(newBuildId).not.toBe(expectedBuildId);
    const restarted = await startServer(root, args);
    expect(await (await fetch(`${restarted.url}/`)).text()).toBe(replacementIndex);
    expect((await (await fetch(`${restarted.url}/healthz`)).json()).buildId).toBe(newBuildId);
    await restarted.stop();
    await server.stop();
    expect(await readdir(join(root, "ui-snapshots"))).toEqual([]);
    expect(await readdir(join(root, "tmp"))).toEqual([]);
    // process.exit skips Fastify hooks (as on an uncaught crash or shutdown
    // timeout). The synchronous exit listener still removes the owned copy.
    const exiting = await startServer(root, args, runner + "\nprocess.once('SIGUSR2', () => process.exit(23));\n");
    expect(await readdir(join(root, "ui-snapshots"))).toHaveLength(1);
    await exiting.exitNow();
    expect(await readdir(join(root, "ui-snapshots"))).toEqual([]);
  }, 30_000);
});
