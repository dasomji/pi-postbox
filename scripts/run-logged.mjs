#!/usr/bin/env node
import { execFileSync, spawn } from "node:child_process";
import { closeSync, mkdirSync, openSync, writeSync } from "node:fs";
import { join } from "node:path";

// Nested checks stream into the owning check's log, including index snapshots.
const [name, command, ...args] = process.argv.slice(2);
if (!name || !command)
  throw Error("Usage: run-logged <name> <command> [args...]");
const nested = process.env.POSTBOX_CHECK_LOG_ACTIVE === "1";
const root = execFileSync("git", ["rev-parse", "--show-toplevel"], {
  cwd: process.env.INIT_CWD ?? process.cwd(),
  encoding: "utf8",
}).trim();
const directory = join(root, ".kitchen/logs");
if (!nested) mkdirSync(directory, { recursive: true });
const log = join(
  directory,
  `${name.replace(/[^\w.-]/g, "-")}-${Date.now()}-${process.pid}.log`,
);
const fd = nested ? undefined : openSync(log, "wx", 0o600);
const started = performance.now();
const child = spawn(command, args, {
  stdio: nested ? "inherit" : ["inherit", fd, fd],
  env: { ...process.env, POSTBOX_CHECK_LOG_ACTIVE: "1" },
});
// Keep the wrapper alive until the check has handled interruption and teardown.
const handlers = new Map(
  ["SIGINT", "SIGTERM", "SIGHUP"].map((signal) => [
    signal,
    () => child.kill(signal),
  ]),
);
for (const [signal, handler] of handlers) process.on(signal, handler);
const outcome = await new Promise((resolve) => {
  child.once("error", (error) => resolve({ code: 1, error }));
  child.once("exit", (code, signal) => resolve({ code: code ?? 1, signal }));
});
for (const [signal, handler] of handlers) process.off(signal, handler);
if (!nested) {
  if (outcome.error) writeSync(fd, `${outcome.error.stack}\n`);
  closeSync(fd);
  console.log(
    `${outcome.code === 0 ? "PASS" : "FAIL"} ${name} (${((performance.now() - started) / 1000).toFixed(2)}s); log: ${log}${outcome.signal ? `; signal: ${outcome.signal}` : ""}${outcome.error ? `; ${outcome.error.message}` : ""}`,
  );
}
process.exitCode = outcome.code;
