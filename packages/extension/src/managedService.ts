import { lstatSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

export function managedProductionServicePath(env: NodeJS.ProcessEnv, platform = process.platform): string | undefined {
  const home = env.HOME ?? homedir();
  if (platform === "linux") return join(env.XDG_CONFIG_HOME ?? join(home, ".config"), "systemd", "user", "pi-postbox.service");
  if (platform === "darwin") return join(home, "Library", "LaunchAgents", "com.pi-postbox.server.plist");
  return undefined;
}

export function hasManagedProductionService(env: NodeJS.ProcessEnv, platform = process.platform): boolean {
  const path = managedProductionServicePath(env, platform);
  if (!path) return false;
  try {
    const stat = lstatSync(path);
    if (!stat.isFile() || stat.isSymbolicLink() || stat.size > 256 * 1024) return false;
    const marker = "Managed by pi-postbox-server service v1";
    return readFileSync(path, "utf8").split("\n").includes(platform === "linux" ? `# ${marker}` : `<!-- ${marker} -->`);
  } catch { return false; }
}
