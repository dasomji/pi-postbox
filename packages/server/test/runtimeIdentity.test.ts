// postbox:reads-repository
import { readFileSync } from "node:fs";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { createRuntimeBuildId } from "../src/runtimeIdentity.js";

const { version: packageVersion } = JSON.parse(readFileSync(new URL("../package.json", import.meta.url), "utf8"));

const tempDirs: string[] = [];
afterEach(async () => {
  await Promise.all(tempDirs.splice(0).map((dir) => rm(dir, { recursive: true, force: true })));
});

describe("server runtime build identity", () => {
  it("is deterministic for identical runtime content and changes with executable bytes", async () => {
    const runtimeDir = await mkdtemp(join(tmpdir(), "postbox-runtime-identity-"));
    tempDirs.push(runtimeDir);
    await mkdir(join(runtimeDir, "nested"));
    await writeFile(join(runtimeDir, "cli.js"), "export const value = 1;\n");
    await writeFile(join(runtimeDir, "nested", "app.js"), "export const app = true;\n");

    const first = createRuntimeBuildId(packageVersion, runtimeDir);
    expect(first).toMatch(new RegExp(`^${packageVersion.replaceAll(".", "\\.")}\\+sha256\\.[a-f0-9]{16}$`));
    expect(createRuntimeBuildId(packageVersion, runtimeDir)).toBe(first);

    await writeFile(join(runtimeDir, "nested", "app.js"), "export const app = false;\n");
    expect(createRuntimeBuildId(packageVersion, runtimeDir)).not.toBe(first);
  });
});
