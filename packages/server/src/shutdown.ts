import type { FastifyBaseLogger } from "fastify";

export const SHUTDOWN_TIMEOUT_MS = 5_000;

export function createShutdownHandler(
  app: { close(): Promise<unknown>; log: Pick<FastifyBaseLogger, "error"> },
  options: { timeoutMs?: number; exit?: (code: number) => void } = {}
): () => Promise<void> {
  const timeoutMs = options.timeoutMs ?? SHUTDOWN_TIMEOUT_MS;
  const exit = options.exit ?? ((code) => process.exit(code));
  let shutdown: Promise<void> | undefined;
  return () => shutdown ??= (async () => {
    // Keep this timer referenced: even a stalled hook with no open sockets must
    // produce a non-zero exit instead of silently abandoning store cleanup.
    const deadline = setTimeout(() => {
      app.log.error({ timeoutMs }, "Graceful shutdown timed out; forcing process exit");
      exit(1);
    }, timeoutMs);
    try {
      await app.close();
    } catch (error) {
      app.log.error({ err: error }, "Graceful shutdown failed");
      exit(1);
      return;
    } finally {
      clearTimeout(deadline);
    }
    exit(0);
  })();
}
