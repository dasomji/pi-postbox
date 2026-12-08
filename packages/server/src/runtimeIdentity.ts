import { createHash } from "node:crypto";
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { readUiAssetManifest, type UiAssetManifest } from "./staticAssets.js";

export interface ServerRuntimeIdentity {
  version: string;
  buildId: string;
}

const packageJsonPath = fileURLToPath(new URL("../package.json", import.meta.url));
const defaultRuntimeDir = dirname(fileURLToPath(import.meta.url));
const cachedBuilds = new Map<string, { identity: ServerRuntimeIdentity; uiAssets: UiAssetManifest }>();

export function createRuntimeBuildId(version: string, runtimeDir: string, uiAssets = readUiAssetManifest(join(runtimeDir, "public"))): string {
  const hash = createHash("sha256");
  hash.update(`version\0${version}\0`);

  const visit = (directory: string): void => {
    const entries = readdirSync(directory, { withFileTypes: true })
      .sort((left, right) => left.name < right.name ? -1 : left.name > right.name ? 1 : 0);
    for (const entry of entries) {
      // Fingerprint the selected UI's captured manifest below, including explicit
      // overrides. Those same file hashes validate the process-owned snapshot.
      if (directory === runtimeDir && entry.name === "public") continue;
      const absolutePath = join(directory, entry.name);
      const runtimePath = relative(runtimeDir, absolutePath).replaceAll("\\", "/");
      if (entry.isDirectory()) {
        hash.update(`directory\0${runtimePath}\0`);
        visit(absolutePath);
      } else if (entry.isFile()) {
        hash.update(`file\0${runtimePath}\0`);
        hash.update(readFileSync(absolutePath));
        hash.update("\0");
      }
    }
  };

  visit(runtimeDir);
  hash.update("ui-assets\0");
  for (const [name, digest] of uiAssets.files) hash.update(`file\0${name}\0${digest}\0`);
  return `${version}+sha256.${hash.digest("hex").slice(0, 16)}`;
}

export function getServerRuntimeIdentity(uiDistDir?: string): ServerRuntimeIdentity {
  return getServerRuntimeBuild(uiDistDir).identity;
}

export function getServerPackageVersion(): string {
  const packageJson = JSON.parse(readFileSync(packageJsonPath, "utf8")) as { version?: unknown };
  if (typeof packageJson.version !== "string" || packageJson.version.length === 0) {
    throw new Error(`Server package version is missing from ${packageJsonPath}`);
  }
  return packageJson.version;
}

export function getServerRuntimeBuild(uiDistDir = join(defaultRuntimeDir, "public")): {
  identity: ServerRuntimeIdentity;
  uiAssets: UiAssetManifest;
} {
  const root = resolve(uiDistDir);
  const cached = cachedBuilds.get(root);
  if (cached) return cached;
  const version = getServerPackageVersion();
  const uiAssets = readUiAssetManifest(root);
  const build = {
    identity: {
      version,
      buildId: createRuntimeBuildId(version, defaultRuntimeDir, uiAssets)
    },
    uiAssets
  };
  cachedBuilds.set(root, build);
  return build;
}
