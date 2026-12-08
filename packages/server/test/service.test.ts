// postbox:reads-fixtures-only -- reads only files created in its temporary directory.
import { execFile } from "node:child_process";
import { closeSync, openSync, writeSync } from "node:fs";
import { capServiceStderrLog } from "../src/serviceLog.js";
import { promisify } from "node:util";
import { lstat, mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { preferredServiceNodePath, renderService, serviceMain, type ServiceRuntime } from "../src/service.js";

const roots: string[] = [];
afterEach(async () => {
  await Promise.all(roots.splice(0).map((root) => rm(root, { recursive: true, force: true })));
});

async function fixture(platform: NodeJS.Platform = "linux"): Promise<ServiceRuntime> {
  const home = await mkdtemp(join(tmpdir(), "postbox-service-"));
  roots.push(home);
  return {
    platform, home, configHome: join(home, "xdg-config"),
    nodePath: "/home/dev/.local/share/mise/installs/node/22.22.2/bin/node",
    nodeVersion: "22.22.2", cliPath: "/home/dev/.npm/lib/node_modules/@wienerberliner/pi-postbox/packages/server/dist/cli.js", uid: 501
  };
}

const print = () => vi.fn<(message: string) => void>();

describe("production service helper", () => {
  it("renders a restartable systemd user unit with absolute runtime and canonical production paths", async () => {
    const runtime = await fixture();
    const service = renderService(runtime);
    expect(service.path).toBe(join(runtime.configHome!, "systemd/user/pi-postbox.service"));
    expect(service.content).toContain(`WorkingDirectory=${runtime.home}/.pi-postbox\n`);
    expect(service.content).toContain(`ExecStart="${runtime.nodePath}" "${runtime.cliPath}" "serve" "--profile" "production"`);
    expect(service.content).toContain('"--port" "32187"');
    expect(service.content).toContain(`"--database" "${runtime.home}/.pi-postbox/postbox.sqlite"`);
    for (const directive of ["WantedBy=default.target", "Restart=always", "RestartSec=5", "StartLimitIntervalSec=0", "StandardOutput=journal", "StandardError=journal", "UMask=0077"]) {
      expect(service.content).toContain(directive);
    }
    expect(service.content).not.toContain("PI_POSTBOX_");
    expect(service.content).not.toContain("server.log");
    expect(service.startCommands).toEqual(["systemctl --user daemon-reload", "systemctl --user enable --now pi-postbox.service"]);
    expect(renderService({ ...runtime, configHome: undefined }).path).toBe(join(runtime.home, ".config/systemd/user/pi-postbox.service"));
  });

  it("renders a launchd agent with persistent startup, bounded log storage and literal XML paths", async () => {
    const runtime = { ...await fixture("darwin"), home: "/Users/Daniel & Pi", cliPath: '/Users/Daniel & Pi/a<"b>/cli.js' };
    const service = renderService(runtime, true);
    expect(service.path).toBe("/Users/Daniel & Pi/Library/LaunchAgents/com.pi-postbox.server.plist");
    expect(service.content).toContain("<key>RunAtLoad</key><true/>");
    expect(service.content).toContain("<key>KeepAlive</key><true/>");
    expect(service.content).toContain("<key>ThrottleInterval</key><integer>5</integer>");
    expect(service.content).toContain("/Users/Daniel &amp; Pi/a&lt;&quot;b&gt;/cli.js");
    expect(service.content).toContain("<string>--no-tailscale</string>");
    expect(service.content.match(/<string>\/dev\/null<\/string>/g)).toHaveLength(1);
    expect(service.content).toContain("/Users/Daniel &amp; Pi/Library/Logs/pi-postbox/server.err.log");
    expect(service.content).toContain("<string>--service-stderr-log</string>");
    expect(service.startCommands[1]).toBe("launchctl bootstrap gui/501 '/Users/Daniel & Pi/Library/LaunchAgents/com.pi-postbox.server.plist'");
    expect(service.statusCommands[1]).toContain("log show");
  });

  it("escapes systemd specifiers, dollar expansion, quotes and backslashes", async () => {
    const runtime = { ...await fixture(), home: '/home/space $d%u"x\\y' };
    const service = renderService(runtime);
    expect(service.content).toContain('WorkingDirectory=/home/space $d%%u"x\\y/.pi-postbox\n');
    expect(service.content).toContain('"/home/space $$d%%u\\"x\\\\y/.pi-postbox"');
  });

  it("validates platform, Node version and absolute paths", async () => {
    const runtime = await fixture();
    for (const invalid of [{ platform: "win32" as const }, { nodeVersion: "18.20.8" }, { nodeVersion: "22.18.0" }, { cliPath: "relative/cli.js" }, { home: "/tmp/a\nb" }, { configHome: "relative" }]) {
      expect(() => renderService({ ...runtime, ...invalid })).toThrow();
    }
    expect(() => renderService({ ...runtime, nodeVersion: "24.0.0" })).not.toThrow();
  });

  it.each(["linux", "darwin"] as const)("dry-run creates nothing, including state, on %s", async (platform) => {
    const runtime = await fixture(platform);
    const output = print();
    await serviceMain(["install", "--dry-run"], {}, runtime, output);
    expect(await readdir(runtime.home)).toEqual([]);
    expect(output.mock.calls.flat().join("\n")).toContain("Dry run: no files changed");
  });

  it("persists only the explicit Tailscale opt-out from the invoking environment", async () => {
    const runtime = await fixture();
    const output = print();
    await serviceMain(["install", "--dry-run"], { PI_POSTBOX_TAILSCALE: "off", PI_POSTBOX_PORT: "9999" }, runtime, output);
    const rendered = output.mock.calls.flat().join("\n");
    expect(rendered).toContain('"--no-tailscale"');
    expect(rendered).not.toContain("9999");
  });

  it.each(["linux", "darwin"] as const)("installs idempotently and uninstalls only its file on %s", async (platform) => {
    const runtime = await fixture(platform);
    const service = renderService(runtime);
    await mkdir(service.stateDir);
    const database = join(service.stateDir, "postbox.sqlite");
    const image = join(`${database}.images`, "retained.png");
    await mkdir(dirname(image));
    await writeFile(database, "opaque database bytes");
    await writeFile(image, "opaque image bytes");
    await serviceMain(["install"], {}, runtime, print());
    expect(await readFile(service.path, "utf8")).toBe(service.content);
    expect((await stat(service.path)).mode & 0o777).toBe(0o600);
    const before = await stat(service.path);
    const restartOutput = print();
    await serviceMain(["install"], {}, runtime, restartOutput);
    expect(restartOutput.mock.calls.flat().join("\n")).toContain(platform === "linux" ? "systemctl --user restart pi-postbox.service" : "launchctl bootout gui/501/com.pi-postbox.server");
    expect((await stat(service.path)).mtimeMs).toBe(before.mtimeMs);
    const output = print();
    await serviceMain(["status"], {}, runtime, output);
    expect(output.mock.calls.flat().join("\n")).toContain("(managed)");
    await serviceMain(["uninstall", "--dry-run"], {}, runtime, print());
    expect(await readFile(service.path, "utf8")).toBe(service.content);
    await serviceMain(["uninstall"], {}, runtime, print());
    await serviceMain(["uninstall"], {}, runtime, print());
    await expect(lstat(service.path)).rejects.toMatchObject({ code: "ENOENT" });
    expect(await readFile(database, "utf8")).toBe("opaque database bytes");
    expect(await readFile(image, "utf8")).toBe("opaque image bytes");
  });

  it("refuses foreign files unless forced and never follows a service-file symlink", async () => {
    const runtime = await fixture();
    const service = renderService(runtime);
    await mkdir(dirname(service.path), { recursive: true });
    await writeFile(service.path, "someone else's unit");
    for (const action of ["install", "uninstall"]) {
      await expect(serviceMain([action], {}, runtime, print())).rejects.toThrow("foreign service file");
    }
    await serviceMain(["install", "--force", "--dry-run"], {}, runtime, print());
    expect(await readFile(service.path, "utf8")).toBe("someone else's unit");
    await serviceMain(["install", "--force"], {}, runtime, print());
    expect(await readFile(service.path, "utf8")).toBe(service.content);
    await rm(service.path);
    const foreign = join(runtime.home, "foreign");
    await writeFile(foreign, "untouched");
    await symlink(foreign, service.path);
    await expect(serviceMain(["install", "--force"], {}, runtime, print())).rejects.toThrow("non-regular");
    expect(await readFile(foreign, "utf8")).toBe("untouched");
  });

  it("rejects unknown actions/options without writing", async () => {
    const runtime = await fixture();
    for (const args of [[], ["enable"], ["install", "--enable"], ["install", "--profile", "development:0123456789abcdef"]]) {
      await expect(serviceMain(args, {}, runtime, print())).rejects.toThrow("Usage:");
    }
    expect(await readdir(runtime.home)).toEqual([]);
  });

  it("prefers a Homebrew opt path only if it resolves to the running binary", () => {
    const pinned = "/opt/homebrew/Cellar/node@22/22.23.5_2/bin/node";
    const stable = "/opt/homebrew/opt/node@22/bin/node";
    expect(preferredServiceNodePath(pinned, () => pinned)).toBe(stable);
    expect(preferredServiceNodePath(pinned, (path) => path)).toBe(pinned);
    expect(preferredServiceNodePath(pinned, () => { throw Error("missing"); })).toBe(pinned);
    expect(preferredServiceNodePath("/home/dev/mise/node/bin/node", () => pinned)).toBe("/home/dev/mise/node/bin/node");
  });

  it("accepts and validates an explicit Node executable without resolving away its stable path", async () => {
    const runtime = await fixture();
    const stable = join(runtime.home, "stable-node");
    await symlink(process.execPath, stable);
    const output = print();
    await serviceMain(["install", "--dry-run", "--node", stable], {}, runtime, output);
    expect(output.mock.calls.flat().join("\n")).toContain(`ExecStart="${stable}"`);
    for (const args of [["install", "--node"], ["install", "--node=relative"], ["install", "--node=/missing/node"]]) {
      await expect(serviceMain(args, {}, runtime, print())).rejects.toThrow();
    }
  });

  it("refuses a checkout installation unless explicitly forced, but permits the Pi-installed copy", async () => {
    const runtime = { ...await fixture(), cliPath: resolve("packages/server/dist/cli.js"), cwd: process.cwd() };
    await expect(serviceMain(["install", "--dry-run"], {}, runtime, print())).rejects.toThrow("development checkout");
    const output = print();
    await serviceMain(["install", "--dry-run", "--force"], {}, runtime, output);
    expect(output.mock.calls.flat().join("\n")).toContain("WARNING: installing production service from a development checkout");
    const installedRoot = join(runtime.home, ".pi/agent/npm/node_modules/@wienerberliner/pi-postbox");
    await serviceMain(["install", "--dry-run"], {}, { ...runtime, cliPath: join(installedRoot, "packages/server/dist/cli.js"), cwd: installedRoot }, print());
  });

  it.each(["linux", "darwin"] as const)("reports installed drift and missing pinned executables on %s", async (platform) => {
    const runtime = await fixture(platform);
    await serviceMain(["install"], {}, runtime, print());
    const output = print();
    await serviceMain(["status"], {}, { ...runtime, cliPath: "/new/package/cli.js" }, output);
    const report = output.mock.calls.flat().join("\n");
    expect(report).toContain("installed definition differs");
    expect(report).toContain(`pinned Node path is missing or inaccessible: ${runtime.nodePath}`);
    expect(report).toContain(`pinned CLI path is missing or inaccessible: ${runtime.cliPath}`);
    expect(report).not.toContain("pinned CLI path is missing or inaccessible: /new/package/cli.js");
    if (platform === "darwin") expect((await stat(join(runtime.home, "Library/Logs/pi-postbox"))).isDirectory()).toBe(true);
  });

  it("caps legacy service stderr without invalidating the launchd descriptor or leaving broad permissions", async () => {
    const runtime = await fixture("darwin");
    const path = join(runtime.home, "errors.log");
    await writeFile(path, "old-errors".repeat(10), { mode: 0o644 });
    const launchdDescriptor = openSync(path, "a");
    try {
      capServiceStderrLog(path, 64);
      writeSync(launchdDescriptor, "new-error");
    } finally { closeSync(launchdDescriptor); }
    expect(await readFile(path, "utf8")).toBe("new-error");
    expect((await stat(path)).mode & 0o777).toBe(0o600);
    capServiceStderrLog(path, 64);
    expect(await readFile(path, "utf8")).toBe("new-error");
  });

  it("routes the built CLI before opening the database or inheriting production overrides", async () => {
    const runtime = await fixture();
    const cliPath = resolve("packages/server/dist/cli.js");
    const { stdout } = await promisify(execFile)(process.execPath, [cliPath, "service", "install", "--dry-run", "--force"], {
      env: { ...process.env, HOME: runtime.home, XDG_CONFIG_HOME: runtime.configHome,
        PI_POSTBOX_PROFILE: "invalid", PI_POSTBOX_DATABASE: "/must-not-open/database", PI_POSTBOX_PORT: "invalid" }
    });
    expect(stdout).toContain("Dry run: no files changed");
    expect(stdout).toContain(cliPath);
    expect(await readdir(runtime.home)).toEqual([]);
  });
});
