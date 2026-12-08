// postbox:reads-fixtures-only -- reads only files created in its temporary directory.
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { lstat, mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { renderService, serviceMain, type ServiceRuntime } from "../src/service.js";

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
    expect(service.content).toContain(`WorkingDirectory="${runtime.home}/.pi-postbox"`);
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
    expect(service.content.match(/<string>\/dev\/null<\/string>/g)).toHaveLength(2);
    expect(service.startCommands[1]).toBe("launchctl bootstrap gui/501 '/Users/Daniel & Pi/Library/LaunchAgents/com.pi-postbox.server.plist'");
    expect(service.statusCommands[1]).toContain("log show");
  });

  it("escapes systemd specifiers, dollar expansion, quotes and backslashes", async () => {
    const runtime = { ...await fixture(), home: '/home/space $d%u"x\\y' };
    const service = renderService(runtime);
    expect(service.content).toContain('WorkingDirectory="/home/space $d%%u\\"x\\\\y/.pi-postbox"');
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
    await serviceMain(["install"], {}, runtime, print());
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

  it("routes the built CLI before opening the database or inheriting production overrides", async () => {
    const runtime = await fixture();
    const cliPath = resolve("packages/server/dist/cli.js");
    const { stdout } = await promisify(execFile)(process.execPath, [cliPath, "service", "install", "--dry-run"], {
      env: { ...process.env, HOME: runtime.home, XDG_CONFIG_HOME: runtime.configHome,
        PI_POSTBOX_PROFILE: "invalid", PI_POSTBOX_DATABASE: "/must-not-open/database", PI_POSTBOX_PORT: "invalid" }
    });
    expect(stdout).toContain("Dry run: no files changed");
    expect(stdout).toContain(cliPath);
    expect(await readdir(runtime.home)).toEqual([]);
  });
});
