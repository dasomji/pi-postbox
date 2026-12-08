import { createHash } from "node:crypto";
import { closeSync, lstatSync, openSync, readFileSync, readSync, readdirSync, rmSync, statSync } from "node:fs";
import { chmod, copyFile, lstat, mkdir, mkdtemp, readdir, rm, stat, utimes } from "node:fs/promises";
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
    for (const entry of readdirSync(directory, { withFileTypes: true }).sort((a, b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0)) {
      const path = join(directory, entry.name);
      const name = prefix + entry.name;
      if (entry.isDirectory()) visit(path, `${name}/`);
      else if (entry.isFile()) files.set(name, hashAssetFile(path));
      else throw new Error(`UI assets must be regular files or directories: ${path}`);
    }
  };
  let rootInfo;
  try {
    rootInfo = lstatSync(root);
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return { root, files };
    throw new Error(`Cannot inspect UI asset root ${root}: ${(error as Error).message}. Check the selected directory and its permissions.`, { cause: error });
  }
  try {
    // A selected root may be a symlink to a directory. Require it to resolve;
    // nested links and non-regular entries are refused by the traversal above.
    if (!(rootInfo.isSymbolicLink() ? statSync(root) : rootInfo).isDirectory()) {
      throw new Error("UI asset root must be a directory");
    }
    visit(root, "");
  } catch (error) {
    throw new Error(`Cannot capture UI assets at ${root}: ${(error as Error).message}. Rebuild and restart the server.`, { cause: error });
  }
  return { root, files };
}

export interface UiAssetSnapshot {
  root: string;
  dispose(): Promise<void>;
}

const processStartedAt = Math.floor(performance.timeOrigin);
const ownedSnapshots = new Set<string>();
const removeOnExit = () => {
  for (const root of ownedSnapshots) {
    try { rmSync(root, { recursive: true, force: true }); }
    catch { /* A later startup retries cleanup if a filesystem failure prevents removal. */ }
  }
};

export async function sweepUiSnapshots(parent: string): Promise<void> {
  for (const entry of await readdir(parent, { withFileTypes: true })) {
    const owner = /^([1-9]\d*)-(\d+)-[A-Za-z0-9]+$/.exec(entry.name);
    if (!entry.isDirectory() || !owner) continue;
    const pid = Number(owner[1]);
    const startedAt = Number(owner[2]);
    // Never collect a newer concurrent startup. PID reuse by this process is
    // identifiable by its start time; other live/EPERM owners stay untouched.
    if (!Number.isSafeInteger(pid) || startedAt >= processStartedAt) continue;
    if (pid !== process.pid) {
      try { process.kill(pid, 0); continue; }
      catch (error) { if ((error as NodeJS.ErrnoException).code !== "ESRCH") continue; }
    }
    await rm(join(parent, entry.name), { recursive: true, force: true });
  }
}

export async function snapshotUiAssets(manifest: UiAssetManifest, profileStateDir?: string): Promise<UiAssetSnapshot | undefined> {
  if (!manifest.files.has("index.html")) return undefined;
  if (!profileStateDir) throw new Error("Static UI snapshots require a profileStateDir (including for in-memory app fixtures).");
  const parent = resolve(profileStateDir, "ui-snapshots");
  await mkdir(parent, { recursive: true, mode: 0o700 });
  if (!(await lstat(parent)).isDirectory()) throw new Error(`UI snapshot parent must be a directory, not a symlink: ${parent}`);
  await chmod(parent, 0o700);
  await sweepUiSnapshots(parent);
  // mkdtemp creates a private directory; copy bytes, never hardlink mutable
  // build output. Profile state survives OS temporary-file cleaners.
  const root = await mkdtemp(join(parent, `${process.pid}-${processStartedAt}-`));
  if (ownedSnapshots.size === 0) process.once("exit", removeOnExit);
  ownedSnapshots.add(root);
  const dispose = async () => {
    await rm(root, { recursive: true, force: true });
    ownedSnapshots.delete(root);
    if (ownedSnapshots.size === 0) process.off("exit", removeOnExit);
  };
  try {
    for (const [name, expectedHash] of manifest.files) {
      const destination = join(root, name);
      const source = join(manifest.root, name);
      const metadata = await stat(source);
      await mkdir(dirname(destination), { recursive: true });
      await copyFile(source, destination);
      if (hashAssetFile(destination) !== expectedHash) {
        throw new Error(`UI asset changed after build identity was captured: ${name}. Rebuild and restart the server.`);
      }
      // @fastify/send derives both ETag and Last-Modified from this metadata.
      await utimes(destination, metadata.atime, metadata.mtime);
    }
    const current = readUiAssetManifest(manifest.root);
    if (current.files.size !== manifest.files.size || [...manifest.files].some(([name, hash]) => current.files.get(name) !== hash)) {
      throw new Error("UI asset set changed while snapshotting. Rebuild and restart the server.");
    }
    // Catch the build copier's index-before-chunks window even when that partial
    // set remains unchanged during the copy. Vite uses /assets/ chunk references.
    const indexPath = join(root, "index.html");
    if (statSync(indexPath).size > 1024 * 1024) throw new Error("UI index.html exceeds the 1 MiB startup validation limit");
    const index = readFileSync(indexPath, "utf8");
    for (const reference of index.matchAll(/(?:src|href)\s*=\s*["'](\/?assets\/[^"']+)["']/g)) {
      const name = decodeURIComponent(new URL(reference[1], "http://postbox.invalid/").pathname.slice(1));
      if (!manifest.files.has(name)) throw new Error(`UI index references a missing asset: ${name}. Finish the build and restart the server.`);
    }
    return { root, dispose };
  } catch (error) {
    await dispose();
    throw new Error(`Cannot snapshot UI assets from ${manifest.root}: ${(error as Error).message}. Rebuild and restart the server.`, { cause: error });
  }
}
