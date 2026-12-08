#!/usr/bin/env node
import { resolve } from "node:path";
import { setVersion } from "./version-management.mjs";

try {
  const args = process.argv.slice(2);
  const flags = args.filter((arg) => arg.startsWith("--"));
  const versions = args.filter((arg) => !arg.startsWith("--"));
  if (
    versions.length !== 1 ||
    flags.some((arg) => !["--force", "--dry-run"].includes(arg)) ||
    new Set(flags).size !== flags.length
  )
    throw Error("Usage: npm run version:set -- <x.y.z> [--dry-run] [--force]");
  // npm consumes its own flags before the script separator and exports them
  // as configuration; honor those forms as well as explicitly forwarded flags.
  const dryRun =
    flags.includes("--dry-run") || process.env.npm_config_dry_run === "true";
  const result = setVersion(resolve(import.meta.dirname, ".."), versions[0], {
    dryRun,
    force: flags.includes("--force") || process.env.npm_config_force === "true",
  });
  console.log(
    `${dryRun ? "Dry run" : "Version set"}: ${result.previous} → ${result.version} (${result.files.length} files)`,
  );
  for (const file of result.files) console.log(`- ${file}`);
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
