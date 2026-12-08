#!/usr/bin/env node
import { resolve } from "node:path";
import { checkTestVersionPins, checkVersions } from "./version-management.mjs";

try {
  const root = resolve(import.meta.dirname, "..");
  const version = checkVersions(root);
  checkTestVersionPins(root);
  console.log(
    `Version ${version}: manifests, internal pins, lockfile, current app-version docs and Android fixture agree; tests have no literal versioned build IDs.`,
  );
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
