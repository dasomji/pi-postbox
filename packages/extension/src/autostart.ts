import { spawn, type ChildProcess } from "node:child_process";
import { closeSync, existsSync, mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { resolveServerProfile, type ResolvedServerProfile } from "./serverProfile.js";
import { openAutostartLog } from "./autostartLog.js";
import { hasManagedProductionService } from "./managedService.js";

export interface PostboxAutostartResult {
  status: "started" | "already-started" | "supervised" | "disabled" | "failed";
  diagnostic: string;
}

export interface PostboxAutostartStatusSnapshot {
  enabled: boolean;
  startedByThisSession: boolean;
}

export interface PostboxAutostartOptions {
  onFailure?: (diagnostic: string) => void;
  profile?: ResolvedServerProfile;
}

interface AutostartedProcess {
  child: ChildProcess;
  diagnostic: string;
  available: boolean;
}

const DEFAULT_AUTOSTART_TIMEOUT_MS = 10_000;
const AUTOSTART_OFF_VALUES = new Set(["0", "false", "no", "off"]);
const autostartedByConfigBase = new Map<string, AutostartedProcess>();
const lastAutostartFailureByConfigBase = new Map<string, string>();

export function isPostboxAutostartDisabled(env: NodeJS.ProcessEnv = process.env): boolean {
  const value = env.PI_POSTBOX_AUTOSTART?.trim().toLowerCase();
  return value ? AUTOSTART_OFF_VALUES.has(value) : false;
}

export function postboxAutostartTimeoutMs(env: NodeJS.ProcessEnv = process.env): number {
  const configured = env.PI_POSTBOX_AUTOSTART_TIMEOUT_MS;
  if (!configured) return DEFAULT_AUTOSTART_TIMEOUT_MS;

  const parsed = Number.parseInt(configured, 10);
  return Number.isInteger(parsed) && parsed > 0 ? parsed : DEFAULT_AUTOSTART_TIMEOUT_MS;
}

export function getPostboxAutostartFailureDiagnostic(env: NodeJS.ProcessEnv = process.env): string | undefined {
  return lastAutostartFailureByConfigBase.get(autostartKey(env));
}

// A healthy same-profile target may belong to a service that won the bind race.
// Successful discovery takes precedence over a competing child's exit status.
export function acknowledgePostboxServerAvailable(profile: ResolvedServerProfile): void {
  lastAutostartFailureByConfigBase.delete(profile.stateDir);
  const existing = autostartedByConfigBase.get(profile.stateDir);
  if (existing) existing.available = true;
}

export function getPostboxAutostartStatus(env: NodeJS.ProcessEnv = process.env): PostboxAutostartStatusSnapshot {
  const profile = resolveServerProfile({ env });
  const existing = autostartedByConfigBase.get(autostartKey(env));
  return {
    enabled: !isPostboxAutostartDisabled(env) && !(profile.kind === "production" && hasManagedProductionService(env)),
    startedByThisSession: !!existing && isSpawnedChildStillRunning(existing.child)
  };
}

export function ensurePostboxServerAutostarted(
  env: NodeJS.ProcessEnv = process.env,
  options: PostboxAutostartOptions = {}
): PostboxAutostartResult {
  if (isPostboxAutostartDisabled(env)) {
    return {
      status: "disabled",
      diagnostic: "Pi Postbox autostart disabled by PI_POSTBOX_AUTOSTART=off."
    };
  }

  const profile = options.profile ?? resolveServerProfile({ env });
  if (profile.kind === "production" && hasManagedProductionService(env)) {
    return {
      status: "supervised",
      diagnostic: "A managed production service is installed. Waiting for its healthy server; restart/inspect the service if unavailable. Detached autostart is suppressed."
    };
  }
  const key = profile.stateDir;
  const existing = autostartedByConfigBase.get(key);
  if (existing && isSpawnedChildStillRunning(existing.child)) {
    return { status: "already-started", diagnostic: existing.diagnostic };
  }
  if (existing) autostartedByConfigBase.delete(key);

  const command = resolveAutostartCommand(profile);
  let logDescriptor: number | undefined;
  try {
    mkdirSync(profile.stateDir, { recursive: true, mode: 0o700 });
    logDescriptor = openAutostartLog(profile.logPath);
    const child = spawn(command.executable, command.args, {
      detached: true,
      stdio: ["ignore", logDescriptor, logDescriptor],
      env: {
        ...process.env,
        ...env
      }
    });
    closeSync(logDescriptor);
    logDescriptor = undefined;
    child.once("error", (error) => {
      if (clearAutostartedChild(key, child)) return;
      rememberAutostartFailure(
        key,
        `Pi Postbox autostart failed while spawning ${command.executable}: ${messageFrom(error)}`,
        options
      );
    });
    child.once("exit", (code, signal) => {
      if (clearAutostartedChild(key, child)) return;
      rememberAutostartFailure(
        key,
        `Pi Postbox autostart process ${command.executable} exited before becoming available (code ${code ?? "null"}, signal ${signal ?? "null"}).`,
        options
      );
    });
    child.unref?.();
    lastAutostartFailureByConfigBase.delete(key);
    autostartedByConfigBase.set(key, { child, diagnostic: command.diagnostic, available: false });
    return { status: "started", diagnostic: command.diagnostic };
  } catch (error) {
    if (logDescriptor !== undefined) closeSync(logDescriptor);
    const diagnostic = `Pi Postbox autostart failed: ${messageFrom(error)}`;
    rememberAutostartFailure(key, diagnostic, options);
    return { status: "failed", diagnostic };
  }
}

export function resolveAutostartCommand(profile: ResolvedServerProfile): { executable: string; args: string[]; diagnostic: string } {
  const packageRoot = join(dirname(fileURLToPath(import.meta.url)), "../../..");
  const packageLocalCli = join(packageRoot, "packages", "server", "dist", "cli.js");
  const serverArgs = [
    "serve",
    "--profile",
    profile.id,
    "--profile-state-dir",
    profile.stateDir,
    "--database",
    profile.databasePath
  ];
  if (profile.kind === "development") {
    const developmentUi = join(packageRoot, "apps", "web", "dist");
    if (existsSync(developmentUi)) serverArgs.push("--ui-dist-dir", developmentUi);
  }

  if (existsSync(packageLocalCli)) {
    return {
      executable: process.execPath,
      args: [packageLocalCli, ...serverArgs],
      diagnostic: `Started package-local Pi Postbox server via ${packageLocalCli} for profile ${profile.id}.`
    };
  }

  return {
    executable: "pi-postbox-server",
    args: serverArgs,
    diagnostic: `Started Pi Postbox server from pi-postbox-server on PATH for profile ${profile.id} because the package-local CLI was not found.`
  };
}

function isSpawnedChildStillRunning(child: ChildProcess): boolean {
  return !child.killed && child.exitCode === null && child.signalCode === null;
}

function clearAutostartedChild(key: string, child: ChildProcess): boolean {
  const existing = autostartedByConfigBase.get(key);
  if (existing?.child === child) {
    autostartedByConfigBase.delete(key);
    return existing.available;
  }
  return false;
}

function rememberAutostartFailure(key: string, diagnostic: string, options?: PostboxAutostartOptions): void {
  lastAutostartFailureByConfigBase.set(key, diagnostic);
  options?.onFailure?.(diagnostic);
}

function messageFrom(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function autostartKey(env: NodeJS.ProcessEnv): string {
  return resolveServerProfile({ env }).stateDir;
}
