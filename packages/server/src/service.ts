import { randomUUID } from "node:crypto";
import { lstat, mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { realpathSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, isAbsolute, join } from "node:path";
import { fileURLToPath } from "node:url";

const OWNER = "Managed by pi-postbox-server service v1";
const UNIT = "pi-postbox.service";
const LABEL = "com.pi-postbox.server";
const USAGE = "Usage: pi-postbox-server service install|uninstall|status [--dry-run] [--force] [--no-tailscale]";

export interface ServiceRuntime {
  platform: NodeJS.Platform;
  home: string;
  configHome?: string;
  nodePath: string;
  nodeVersion: string;
  cliPath: string;
  uid: number;
}

export interface ServiceDefinition {
  path: string;
  stateDir: string;
  content: string;
  startCommands: string[];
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
WorkingDirectory=${systemdQuote(stateDir)}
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
      stopCommands: [`systemctl --user disable --now ${UNIT}`, "systemctl --user daemon-reload"],
      statusCommands: [`systemctl --user status ${UNIT}`, `journalctl --user -u ${UNIT} -n 100 --no-pager`]
    };
  }

  const plistPath = join(runtime.home, "Library", "LaunchAgents", `${LABEL}.plist`);
  const domain = `gui/${runtime.uid}`;
  return {
    path: plistPath,
    stateDir,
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
  <key>StandardErrorPath</key><string>/dev/null</string>
</dict>
</plist>
`,
    startCommands: [`launchctl enable ${domain}/${LABEL}`, `launchctl bootstrap ${domain} ${shellQuote(plistPath)}`, `launchctl kickstart -k ${domain}/${LABEL}`],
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
  const [action, ...flags] = argv;
  if (!["install", "uninstall", "status"].includes(action ?? "") || flags.some((flag) => !["--dry-run", "--force", "--no-tailscale"].includes(flag))) {
    throw new Error(USAGE);
  }
  const dryRun = flags.includes("--dry-run");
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
  if (action === "install") {
    print(definition.content);
    if (!dryRun) {
      await mkdir(definition.stateDir, { recursive: true, mode: 0o700 });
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
    print("To enable/start (stop any existing detached server first; see deployment guide):");
    print(definition.startCommands.join("\n"));
  } else if (action === "uninstall") {
    print("Stop/disable the service with these commands (uninstall removes only its file):");
    print(definition.stopCommands.join("\n"));
    if (!dryRun && existing !== undefined) await rm(definition.path);
  }
  print("Inspect supervisor state (file presence does not prove a running server):");
  print(definition.statusCommands.join("\n"));
  print(`${dryRun ? "Dry run: no files changed. " : ""}No service-manager commands were run; database and images were not opened or changed.`);
}
