import { createHash } from "node:crypto";
import { closeSync, lstatSync, openSync, readSync, readdirSync } from "node:fs";
import { copyFile, mkdir, mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";

export interface UiAssetManifest {
  root: string;
  files: ReadonlyMap<string, string>;
}

// Stream the fingerprint with fixed working memory, including for explicit UI
// overrides. User images live beside SQLite and never enter this manifest.
export function hashAssetFile(path: string): string {
  const hash = createHash("sha256");
  const buffer = Buffer.allocUnsafe(64 * 1024);
  const fd = openSync(path, "r");
  try {
    let length: number;
    while ((length = readSync(fd, buffer, 0, buffer.length, null)) > 0) {
      hash.update(buffer.subarray(0, length));
    }
    return hash.digest("hex");
  } finally {
    closeSync(fd);
  }
}

export function readUiAssetManifest(root: string): UiAssetManifest {
  root = resolve(root);
  const files = new Map<string, string>();
  const visit = (directory: string, prefix: string): void => {
    for (const entry of readdirSync(directory, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
      const path = join(directory, entry.name);
      const name = prefix + entry.name;
      if (entry.isDirectory()) visit(path, `${name}/`);
      else if (entry.isFile()) files.set(name, hashAssetFile(path));
      else throw new Error(`UI assets must be regular files or directories: ${path}`);
    }
  };
  try {
    // An explicitly selected root may itself be a symlink; nested symlinks are
    // refused so the served snapshot cannot escape through a linked file/tree.
    lstatSync(root);
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return { root, files };
    throw error;
  }
  visit(root, "");
  return { root, files };
}

export interface UiAssetSnapshot {
  root: string;
  dispose(): Promise<void>;
}

export async function snapshotUiAssets(manifest: UiAssetManifest): Promise<UiAssetSnapshot | undefined> {
  if (!manifest.files.has("index.html")) return undefined;
  // mkdtemp creates a private directory; copy bytes, never hardlink mutable
  // build output. Only manifest files can become visible to Fastify.
  const root = await mkdtemp(join(tmpdir(), "postbox-ui-"));
  const dispose = () => rm(root, { recursive: true, force: true });
  try {
    for (const [name, expectedHash] of manifest.files) {
      const destination = join(root, name);
      await mkdir(dirname(destination), { recursive: true });
      await copyFile(join(manifest.root, name), destination);
      if (hashAssetFile(destination) !== expectedHash) {
        throw new Error(`UI asset changed after build identity was captured: ${name}. Rebuild and restart the server.`);
      }
    }
    return { root, dispose };
  } catch (error) {
    await dispose();
    throw error;
  }
}
