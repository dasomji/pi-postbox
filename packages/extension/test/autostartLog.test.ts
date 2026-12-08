// postbox:reads-fixtures-only -- reads only files created in its temporary directory.
import { closeSync, writeSync } from "node:fs";
import { mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { openAutostartLog } from "../src/autostartLog.js";

const roots: string[] = [];
afterEach(async () => {
  await Promise.all(roots.splice(0).map((root) => rm(root, { recursive: true, force: true })));
});
async function fixture() {
  const root = await mkdtemp(join(tmpdir(), "postbox-log-"));
  roots.push(root);
  return join(root, "server.log");
}

describe("detached autostart log", () => {
  it("creates a private appendable log and preserves small logs", async () => {
    const path = await fixture();
    for (const text of ["first", "second"]) {
      const fd = openAutostartLog(path, 64);
      try { writeSync(fd, text); } finally { closeSync(fd); }
    }
    expect(await readFile(path, "utf8")).toBe("firstsecond");
    expect((await stat(path)).mode & 0o777).toBe(0o600);
    expect(await readdir(join(path, ".."))).toEqual(["server.log"]);
  });

  it("tightens the permissions of an existing legacy log without changing its contents", async () => {
    const path = await fixture();
    await writeFile(path, "legacy private output", { mode: 0o644 });
    closeSync(openAutostartLog(path));
    expect((await stat(path)).mode & 0o777).toBe(0o600);
    expect(await readFile(path, "utf8")).toBe("legacy private output");
  });

  it("caps a legacy oversized archive to its newest bytes and replaces only one generation", async () => {
    const path = await fixture();
    await writeFile(path, `${"legacy".repeat(10_000)}tail0123456789`);
    await writeFile(`${path}.1`, "previous oversized archive".repeat(100));
    const fd = openAutostartLog(path, 10);
    try { writeSync(fd, "new"); } finally { closeSync(fd); }
    expect(await readFile(path, "utf8")).toBe("new");
    expect(await readFile(`${path}.1`, "utf8")).toBe("0123456789");
    expect((await stat(`${path}.1`)).mode & 0o777).toBe(0o600);
    await writeFile(path, "abcdefghij");
    closeSync(openAutostartLog(path, 10));
    expect(await readFile(`${path}.1`, "utf8")).toBe("abcdefghij");
    expect((await stat(path)).size).toBe(0);
    expect((await readdir(join(path, ".."))).sort()).toEqual(["server.log", "server.log.1"]);
  });

  it("refuses log symlinks and never follows an archive symlink", async () => {
    const path = await fixture();
    const foreign = `${path}.foreign`;
    await writeFile(foreign, "private bytes");
    await symlink(foreign, path);
    expect(() => openAutostartLog(path, 4)).toThrow();
    await rm(path);
    await writeFile(path, "12345678");
    await symlink(foreign, `${path}.1`);
    closeSync(openAutostartLog(path, 4));
    expect(await readFile(foreign, "utf8")).toBe("private bytes");
    expect(await readFile(`${path}.1`, "utf8")).toBe("5678");
  });
});
