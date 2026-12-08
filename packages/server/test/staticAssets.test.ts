// postbox:reads-fixtures-only -- asset manifests and snapshots read only owned temporary UI fixtures.
import { existsSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { mkdir, mkdtemp, readFile, readdir, rm, symlink, utimes, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { createPostboxApp } from "../src/app.js";
import { readUiAssetManifest, snapshotUiAssets } from "../src/staticAssets.js";

const cleanups: Array<() => Promise<unknown>> = [];
afterEach(async () => {
  const errors = [];
  for (const cleanup of cleanups.splice(0).reverse()) {
    try { await cleanup(); } catch (error) { errors.push(error); }
  }
  if (errors.length) throw new AggregateError(errors, "Fixture cleanup failed");
});

async function fixture() {
  const root = await mkdtemp(join(tmpdir(), "postbox-static-test-"));
  cleanups.push(() => rm(root, { recursive: true, force: true }));
  const ui = join(root, "ui");
  const state = join(root, "state");
  await mkdir(ui);
  await writeFile(join(ui, "index.html"), "<html>original UI</html>");
  return { root: ui, state };
}

describe("process-owned UI snapshots", () => {
  it("refuses a startup copy that differs from the build identity's manifest", async () => {
    const { root, state } = await fixture();
    const uiAssets = readUiAssetManifest(root);
    await writeFile(join(root, "index.html"), "<html>replacement UI</html>");
    await expect(createPostboxApp({ uiAssets, profileStateDir: state, databasePath: ":memory:" })).rejects.toThrow("UI asset changed after build identity was captured: index.html");
    expect(await readdir(join(state, "ui-snapshots"))).toEqual([]);
  });

  it("survives source removal after copying and cleans up explicitly", async () => {
    const { root, state } = await fixture();
    const manifest = readUiAssetManifest(root);
    const snapshot = (await snapshotUiAssets(manifest, state))!;
    cleanups.push(snapshot.dispose);
    await rm(root, { recursive: true });
    expect(await readdir(snapshot.root)).toEqual(["index.html"]);
    expect(await readFile(join(snapshot.root, "index.html"), "utf8")).toBe("<html>original UI</html>");
    await snapshot.dispose();
    expect(existsSync(snapshot.root)).toBe(false);
  });

  it("refuses an asset set that grew after capture and an index missing its chunks", async () => {
    const { root, state } = await fixture();
    const manifest = readUiAssetManifest(root);
    await writeFile(join(root, "new.js"), "new UI");
    await expect(snapshotUiAssets(manifest, state)).rejects.toThrow("UI asset set changed while snapshotting");
    await writeFile(join(root, "index.html"), '<script src="/assets/missing.js"></script>');
    await expect(snapshotUiAssets(readUiAssetManifest(root), state)).rejects.toThrow("UI index references a missing asset");
    expect(await readdir(join(state, "ui-snapshots"))).toEqual([]);
  });

  it("sweeps old dead owners and its own reused PID, keeping live, newer and unrelated entries", async () => {
    const { root, state } = await fixture();
    const parent = join(state, "ui-snapshots");
    await mkdir(parent, { recursive: true });
    const deadPid = Number(execFileSync(process.execPath, ["-e", "process.stdout.write(String(process.pid))"], { encoding: "utf8" }));
    const dead = join(parent, `${deadPid}-1-dead`);
    const reused = join(parent, `${process.pid}-1-reused`);
    const live = join(parent, `${process.ppid}-1-live`);
    const newer = join(parent, `${deadPid}-${Date.now() + 10_000}-newer`);
    const unrelated = join(parent, "operator-data");
    for (const path of [dead, reused, live, newer, unrelated]) {
      await mkdir(path);
      await writeFile(join(path, "keep-or-remove"), "fixture");
    }
    const snapshot = (await snapshotUiAssets(readUiAssetManifest(root), state))!;
    cleanups.push(snapshot.dispose);
    expect(existsSync(dead)).toBe(false);
    expect(existsSync(reused)).toBe(false);
    for (const path of [live, newer, unrelated, snapshot.root]) expect(existsSync(path)).toBe(true);
    const second = (await snapshotUiAssets(readUiAssetManifest(root), state))!;
    cleanups.push(second.dispose);
    expect(existsSync(snapshot.root)).toBe(true);
  });

  it("keeps ETag and Last-Modified stable across app instances over unchanged source", async () => {
    const { root, state } = await fixture();
    await writeFile(join(root, "sw.js"), "// service worker");
    for (const name of ["index.html", "sw.js"]) {
      await utimes(join(root, name), new Date("2020-01-01T00:00:00Z"), new Date("2020-01-01T00:00:00Z"));
    }
    const first = await createPostboxApp({ uiDistDir: root, profileStateDir: state, databasePath: ":memory:" });
    cleanups.push(() => first.close());
    const initial = await Promise.all(["/index.html", "/sw.js"].map((path) => first.inject(path)));
    await first.close();
    const second = await createPostboxApp({ uiDistDir: root, profileStateDir: state, databasePath: ":memory:" });
    cleanups.push(() => second.close());
    for (const [i, path] of ["/index.html", "/sw.js"].entries()) {
      const current = await second.inject(path);
      expect(current.headers.etag).toBe(initial[i].headers.etag);
      expect(current.headers["last-modified"]).toBe(initial[i].headers["last-modified"]);
      expect(current.headers["last-modified"]).toBe("Wed, 01 Jan 2020 00:00:00 GMT");
      expect((await second.inject({ url: path, headers: { "if-none-match": String(initial[i].headers.etag) } })).statusCode).toBe(304);
    }
  });

  it("refuses nested symlinks instead of exposing files outside the selected UI", async () => {
    const { root } = await fixture();
    await symlink(join(root, "index.html"), join(root, "linked.html"));
    expect(() => readUiAssetManifest(root)).toThrow("UI assets must be regular files or directories");
  });

  it("keeps the unbuilt shell fixed even if assets appear after startup", async () => {
    const { root, state } = await fixture();
    await rm(join(root, "index.html"));
    const app = await createPostboxApp({ uiDistDir: root, profileStateDir: state, databasePath: ":memory:" });
    cleanups.push(() => app.close());
    await writeFile(join(root, "index.html"), "<html>later UI</html>");
    const response = await app.inject("/");
    expect(response.body).toContain("UI assets have not been built yet");
    expect(response.body).not.toContain("later UI");
  });
});
