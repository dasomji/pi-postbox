import { randomUUID } from "node:crypto";
import { closeSync, constants, fchmodSync, fstatSync, ftruncateSync, openSync, readSync, renameSync, rmSync, writeFileSync } from "node:fs";

export const AUTOSTART_LOG_MAX_BYTES = 5 * 1024 * 1024;

// Bound both files at startup, including an oversized log left by an older build.
// Keep the newest bytes; never copy a multi-GB legacy log into the archive.
// Long-running installations should use the supervisor's log handling instead.
export function openAutostartLog(path: string, maxBytes = AUTOSTART_LOG_MAX_BYTES): number {
  if (!Number.isSafeInteger(maxBytes) || maxBytes <= 0) throw new Error("Invalid autostart log size limit");
  const descriptor = openSync(path, constants.O_CREAT | constants.O_RDWR | constants.O_APPEND | constants.O_NOFOLLOW, 0o600);
  try {
    const stat = fstatSync(descriptor);
    if (!stat.isFile()) throw new Error("Autostart log must be a regular file");
    fchmodSync(descriptor, 0o600);
    if (stat.size >= maxBytes) {
      const tail = Buffer.alloc(maxBytes);
      const count = readSync(descriptor, tail, 0, tail.length, stat.size - maxBytes);
      // Free the legacy log's space before writing the bounded archive so a full
      // disk can recover. If archiving fails, the previous archive is retained.
      ftruncateSync(descriptor, 0);
      const temporaryPath = `${path}.${randomUUID()}.tmp`;
      try {
        writeFileSync(temporaryPath, tail.subarray(0, count), { flag: "wx", mode: 0o600 });
        renameSync(temporaryPath, `${path}.1`);
      } finally {
        rmSync(temporaryPath, { force: true });
      }
    }
    return descriptor;
  } catch (error) {
    closeSync(descriptor);
    throw error;
  }
}
