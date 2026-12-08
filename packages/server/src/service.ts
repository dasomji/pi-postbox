import { randomUUID } from "node:crypto";
import { access, lstat, mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { constants, realpathSync } from "node:fs";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { homedir } from "node:os";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const OWNER = "Managed by pi-postbox-server service v1";
const UNIT = "pi-postbox.service";
const LABEL = "com.pi-postbox.server";
const USAGE = "Usage: pi-postbox-server service install|uninstall|status [--dry-run] [--force] [--no-tailscale] [--node /absolute/path/to/node]";

export interface ServiceRuntime {
  platform: NodeJS.Platform;
  home: string;
  configHome?: string;
  nodePath: string;
  nodeVersion: string;
  cliPath: string;
  uid: number;
  cwd?: string;
}

export interface ServiceDefinition {
  path: string;
  stateDir: string;
  content: string;
  startCommands: string[];
  restartCommands: string[];
  logDir?: string;
  stopCommands: string[];
  statusCommands: string[];
}

// No shell, PATH lookup, database open, or service-manager invocation occurs here.
export function renderService(runtime: ServiceRuntime, noTailscale = false): ServiceDefinition {
  if (runtime.platform !== "linux" && runtime.platform !== "darwin") {
    throw new Error("Postbox services support Linux systemd user instances and macOS LaunchAgents only.");
  }
  const [major, minor] = runtime.nodeVersion.replace(/^v/, "").split(".").map(Number);
  if (!(major > 22 || (major === 22 && minor >= 19))) throw new Error("Service requires Node >=22.19.0.");
  for (const path of [runtime.home, runtime.nodePath, runtime.cliPath, runtime.configHome ?? runtime.home]) {
    if (!isAbsolute(path) || /[\x00-\x1f\x7f]/.test(path)) throw new Error("Service paths must be absolute and contain no control characters.");
  }
  const stateDir = join(runtime.home, ".pi-postbox");
  const args = [runtime.nodePath, runtime.cliPath, "serve", "--profile", "production",
    "--profile-state-dir", stateDir, "--database", join(stateDir, "postbox.sqlite"),
    "--host", "127.0.0.1", "--port", "32187"];
  if (noTailscale) args.push("--no-tailscale");
  // Only for optional Tailscale discovery; Node and CLI always use absolute paths.
  const path = [...new Set([dirname(runtime.nodePath), "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin"])].join(":");

  if (runtime.platform === "linux") {
    const unitPath = join(runtime.configHome ?? join(runtime.home, ".config"), "systemd", "user", UNIT);
    return {
      path: unitPath,
      stateDir,
      content: `# ${OWNER}
[Unit]
Description=Pi Postbox production server
StartLimitIntervalSec=0

[Service]
Type=simple
WorkingDirectory=${stateDir.replaceAll("%", "%%")}
ExecStart=${args.map((arg) => systemdQuote(arg, true)).join(" ")}
Environment=${systemdQuote(`PATH=${path}`)}
Restart=always
RestartSec=5
TimeoutStopSec=30
UMask=0077
StandardOutput=journal
StandardError=journal
SyslogIdentifier=pi-postbox

[Install]
WantedBy=default.target
`,
      startCommands: ["systemctl --user daemon-reload", `systemctl --user enable --now ${UNIT}`],
      restartCommands: ["systemctl --user daemon-reload", `systemctl --user restart ${UNIT}`],
      stopCommands: [`systemctl --user disable --now ${UNIT}`, "systemctl --user daemon-reload"],
      statusCommands: [`systemctl --user status ${UNIT}`, `journalctl --user -u ${UNIT} -n 100 --no-pager`]
    };
  }

  const plistPath = join(runtime.home, "Library", "LaunchAgents", `${LABEL}.plist`);
  const domain = `gui/${runtime.uid}`;
  const logDir = join(runtime.home, "Library", "Logs", "pi-postbox");
  args.push("--service-stderr-log", join(logDir, "server.err.log"));
  return {
    path: plistPath,
    stateDir,
    logDir,
    content: `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<!-- ${OWNER} -->
<plist version="1.0">
<dict>
  <key>Label</key><string>${LABEL}</string>
  <key>ProgramArguments</key>
  <array>
${args.map((arg) => `    <string>${xml(arg)}</string>`).join("\n")}
  </array>
  <key>WorkingDirectory</key><string>${xml(stateDir)}</string>
  <key>EnvironmentVariables</key>
  <dict><key>PATH</key><string>${xml(path)}</string></dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ThrottleInterval</key><integer>5</integer>
  <key>ExitTimeOut</key><integer>30</integer>
  <key>Umask</key><integer>63</integer>
  <key>StandardOutPath</key><string>/dev/null</string>
  <key>StandardErrorPath</key><string>${xml(join(logDir, "server.err.log"))}</string>
</dict>
</plist>
`,
    startCommands: [`launchctl enable ${domain}/${LABEL}`, `launchctl bootstrap ${domain} ${shellQuote(plistPath)}`, `launchctl kickstart -k ${domain}/${LABEL}`],
    restartCommands: [`launchctl bootout ${domain}/${LABEL}`, `launchctl bootstrap ${domain} ${shellQuote(plistPath)}`, `launchctl kickstart -k ${domain}/${LABEL}`],
    stopCommands: [`launchctl bootout ${domain}/${LABEL}`],
    statusCommands: [`launchctl print ${domain}/${LABEL}`, `log show --last 1h --style compact --predicate 'process == "launchd" AND eventMessage CONTAINS "${LABEL}"'`]
  };
}

function systemdQuote(value: string, command = false): string {
  return `"${value.replaceAll("\\", "\\\\").replaceAll('"', '\\"').replaceAll("%", "%%").replaceAll("$", () => command ? "$$" : "$")}"`;
}

function xml(value: string): string {
  return value.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;").replaceAll('"', "&quot;").replaceAll("'", "&apos;");
}

function shellQuote(value: string): string {
  return `'${value.replaceAll("'", "'\\''")}'`;
}

export function preferredServiceNodePath(path: string, canonicalize: (path: string) => string = realpathSync): string {
  const cellar = /^(\/opt\/homebrew|\/usr\/local)\/Cellar\/([^/]+)\/[^/]+\/bin\/node$/.exec(path);
  if (!cellar) return path;
  const stable = `${cellar[1]}/opt/${cellar[2]}/bin/node`;
  try { if (canonicalize(stable) === canonicalize(path)) return stable; } catch { /* retain the known executable */ }
  return path;
}

function isWithin(candidate: string, parent: string): boolean {
  const remainder = relative(parent, candidate);
  return remainder === "" || (!remainder.startsWith("..") && !isAbsolute(remainder));
}

function isDevelopmentServiceCheckout(runtime: ServiceRuntime): boolean {
  // Match extension resolvePackageOrigin's loaded-package/cwd boundary, including
  // Pi's installed npm/git caches. Do not classify arbitrary Git repositories.
  const canonicalize = (path: string) => { try { return realpathSync(path); } catch { return resolve(path); } };
  const packageRoot = canonicalize(resolve(dirname(runtime.cliPath), "../../.."));
  const home = canonicalize(runtime.home);
  if (["npm", "git"].some((cache) => isWithin(packageRoot, join(home, ".pi", "agent", cache)) || packageRoot.includes(`/.pi/${cache}/`))) return false;
  return isWithin(canonicalize(runtime.cwd ?? process.cwd()), packageRoot);
}

function pinnedServicePaths(content: string, platform: NodeJS.Platform): [string, string] | undefined {
  if (platform === "linux") {
    const match = /^ExecStart="((?:\\.|[^"\\])*)"\s+"((?:\\.|[^"\\])*)"/m.exec(content);
    const decode = (value: string) => value.replace(/\\([\\"])/g, "$1").replaceAll("%%", "%").replaceAll("$$", "$");
    return match ? [decode(match[1]!), decode(match[2]!)] : undefined;
  }
  const array = /<key>ProgramArguments<\/key>\s*<array>([\s\S]*?)<\/array>/.exec(content)?.[1];
  const values = [...(array ?? "").matchAll(/<string>([\s\S]*?)<\/string>/g)].slice(0, 2);
  const entities: Record<string, string> = { amp: "&", lt: "<", gt: ">", quot: '"', apos: "'" };
  const decode = (value: string) => value.replace(/&(amp|lt|gt|quot|apos);/g, (_, key: string) => entities[key]!);
  return values.length === 2 ? [decode(values[0]![1]!), decode(values[1]![1]!)] : undefined;
}

export async function serviceMain(
  argv: string[],
  env: NodeJS.ProcessEnv = process.env,
  runtime: ServiceRuntime = {
    platform: process.platform,
    home: env.HOME ?? homedir(),
    configHome: env.XDG_CONFIG_HOME,
    nodePath: realpathSync(process.execPath),
    nodeVersion: process.versions.node,
    cliPath: realpathSync(fileURLToPath(new URL("./cli.js", import.meta.url))),
    uid: process.getuid?.() ?? 0
  },
  print: (message: string) => void = console.log
): Promise<void> {
  const [action, ...rawFlags] = argv;
  const flags: string[] = [];
  let nodeOverride: string | undefined;
  for (let index = 0; index < rawFlags.length; index += 1) {
    const flag = rawFlags[index]!;
    if (flag === "--node" || flag.startsWith("--node=")) {
      if (nodeOverride !== undefined) throw new Error(USAGE);
      nodeOverride = flag === "--node" ? rawFlags[++index] : flag.slice("--node=".length);
      if (!nodeOverride || !isAbsolute(nodeOverride) || /[\x00-\x1f\x7f]/.test(nodeOverride)) throw new Error("--node requires an absolute executable path");
    } else flags.push(flag);
  }
  if (!["install", "uninstall", "status"].includes(action ?? "") || flags.some((flag) => !["--dry-run", "--force", "--no-tailscale"].includes(flag))) {
    throw new Error(USAGE);
  }
  const dryRun = flags.includes("--dry-run");
  if (action === "install" && isDevelopmentServiceCheckout(runtime)) {
    if (!flags.includes("--force")) throw new Error("Refusing production service installation from a development checkout; use the Pi-installed copy, or --force to override.");
    print("WARNING: installing production service from a development checkout (--force).");
  }
  runtime = { ...runtime, nodePath: nodeOverride ?? preferredServiceNodePath(runtime.nodePath) };
  if (nodeOverride !== undefined) {
    const { stdout } = await promisify(execFile)(nodeOverride, ["-p", "process.versions.node"], { timeout: 5000, encoding: "utf8" });
    runtime.nodeVersion = stdout.trim();
  }
  const definition = renderService(runtime, flags.includes("--no-tailscale") || ["off", "0", "false", "no"].includes((env.PI_POSTBOX_TAILSCALE ?? "").toLowerCase()));
  let existing: string | undefined;
  try {
    const stat = await lstat(definition.path);
    if (!stat.isFile() || stat.isSymbolicLink()) throw new Error(`Refusing non-regular service file: ${definition.path}`);
    existing = await readFile(definition.path, "utf8");
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
  }
  const owned = existing?.split("\n").includes(runtime.platform === "linux" ? `# ${OWNER}` : `<!-- ${OWNER} -->`) ?? false;
  if (action !== "status" && existing !== undefined && !owned && !flags.includes("--force")) {
    throw new Error(`Refusing foreign service file: ${definition.path}. Inspect it first; use --force to replace/remove it.`);
  }
  print(`Service file: ${definition.path} (${existing === undefined ? "missing" : owned ? "managed" : "foreign"})`);
  if (action === "status" && owned && existing !== undefined) {
    if (existing !== definition.content) print("WARNING: installed definition differs from the current render; review flags/paths and reinstall, then restart.");
    const pinned = pinnedServicePaths(existing, runtime.platform);
    if (!pinned) print("WARNING: could not read pinned Node/CLI paths from managed definition.");
    else for (const [label, path, mode] of [["Node", pinned[0], constants.X_OK], ["CLI", pinned[1], constants.R_OK]] as const) {
      try { await access(path, mode); } catch { print(`WARNING: pinned ${label} path is missing or inaccessible: ${path}`); }
    }
  }
  if (action === "install") {
    print(definition.content);
    if (!dryRun) {
      await mkdir(definition.stateDir, { recursive: true, mode: 0o700 });
      if (definition.logDir) await mkdir(definition.logDir, { recursive: true, mode: 0o700 });
      await mkdir(dirname(definition.path), { recursive: true, mode: 0o700 });
      if (existing !== definition.content) {
        const temporaryPath = `${definition.path}.${randomUUID()}.tmp`;
        try {
          await writeFile(temporaryPath, definition.content, { flag: "wx", mode: 0o600 });
          await rename(temporaryPath, definition.path);
        } finally {
          await rm(temporaryPath, { force: true });
        }
      }
    }
    print(owned ? "To apply the installed definition, restart the service:" : "To enable/start (stop any existing detached server first; see deployment guide):");
    print((owned ? definition.restartCommands : definition.startCommands).join("\n"));
  } else if (action === "uninstall") {
    print("Run these commands first to stop/disable the service; uninstall only removes its file and does not stop a running process:");
    print(definition.stopCommands.join("\n"));
    if (!dryRun && existing !== undefined) await rm(definition.path);
  }
  print("Inspect supervisor state (file presence does not prove a running server):");
  print(definition.statusCommands.join("\n"));
  print(`${dryRun ? "Dry run: no files changed. " : ""}No service-manager commands were run; database and images were not opened or changed.`);
}
