#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { repositoryReaders } from "./repository-readers.mjs";
const files = execFileSync("git", ["ls-files", "-z"], { encoding: "utf8" })
  .split("\0")
  .filter((p) => /^(?:packages|apps)\/.*\.test\.ts$/.test(p));
const result = repositoryReaders(files, (p) => readFileSync(p, "utf8"));
console.log(
  `Repository reader guard passed (${result.readers.length} marked).`,
);
if (result.uncertain.length)
  console.log(
    `Unclassified filesystem access forces broad checks: ${result.uncertain.join(", ")}`,
  );
