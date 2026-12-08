// postbox:reads-fixtures-only -- asset manifests and snapshots read only owned temporary UI fixtures.
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, readFile, readdir, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { createPostboxApp } from "../src/app.js";
import { readUiAssetManifest, snapshotUiAssets } from "../src/staticAssets.js";

const cleanups: Array<() => Promise<unknown>> = [];
afterEach(async () => {
  for (const cleanup of cleanups.splice(0).reverse()) await cleanup();
});

async function fixture() {
  const root = await mkdtemp(join(tmpdir(), "postbox-static-test-"));
  cleanups.push(() => rm(root, { recursive: true, force: true }));
  await writeFile(join(root, "index.html"), "<html>original UI</html>");
  return root;
}

describe("process-owned UI snapshots", () => {
  it("refuses a startup copy that differs from the build identity's manifest", async () => {
    const root = await fixture();
    const uiAssets = readUiAssetManifest(root);
    await writeFile(join(root, "index.html"), "<html>replacement UI</html>");
    await expect(createPostboxApp({ uiAssets, databasePath: ":memory:" })).rejects.toThrow("UI asset changed after build identity was captured: index.html");
  });

  it("copies only captured files, survives source removal, and cleans up explicitly", async () => {
    const root = await fixture();
    const manifest = readUiAssetManifest(root);
    await mkdir(join(root, "assets"));
    await writeFile(join(root, "assets", "new-build.js"), "new UI");
    const snapshot = (await snapshotUiAssets(manifest))!;
    cleanups.push(snapshot.dispose);
    await rm(root, { recursive: true });
    expect(await readdir(snapshot.root)).toEqual(["index.html"]);
    expect(await readFile(join(snapshot.root, "index.html"), "utf8")).toBe("<html>original UI</html>");
    await snapshot.dispose();
    expect(existsSync(snapshot.root)).toBe(false);
  });

  it("refuses nested symlinks instead of exposing files outside the selected UI", async () => {
    const root = await fixture();
    await symlink(join(root, "index.html"), join(root, "linked.html"));
    expect(() => readUiAssetManifest(root)).toThrow("UI assets must be regular files or directories");
  });

  it("keeps the unbuilt shell fixed even if assets appear after startup", async () => {
    const root = await fixture();
    await rm(join(root, "index.html"));
    const app = await createPostboxApp({ uiDistDir: root, databasePath: ":memory:" });
    cleanups.push(() => app.close());
    await writeFile(join(root, "index.html"), "<html>later UI</html>");
    const response = await app.inject("/");
    expect(response.body).toContain("UI assets have not been built yet");
    expect(response.body).not.toContain("later UI");
  });
});
