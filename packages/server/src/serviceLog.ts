import { closeSync, constants, fchmodSync, fstatSync, ftruncateSync, openSync } from "node:fs";

// launchd opens stderr before exec. Truncate the same inode so that descriptor
// remains valid; repeated failed starts cannot grow this file without bound.
export function capServiceStderrLog(path: string, maxBytes = 5 * 1024 * 1024): void {
  if (!Number.isSafeInteger(maxBytes) || maxBytes <= 0) throw new Error("Invalid service stderr log size limit");
  const fd = openSync(path, constants.O_WRONLY | constants.O_CREAT | constants.O_NOFOLLOW, 0o600);
  try {
    if (!fstatSync(fd).isFile()) throw new Error("Service stderr log must be a regular file");
    fchmodSync(fd, 0o600);
    if (fstatSync(fd).size >= maxBytes) ftruncateSync(fd, 0);
  } finally { closeSync(fd); }
}
