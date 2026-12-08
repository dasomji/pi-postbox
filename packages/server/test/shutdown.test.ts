import { describe, expect, it, vi } from "vitest";
import { createShutdownHandler, SHUTDOWN_TIMEOUT_MS } from "../src/shutdown.js";

describe("bounded CLI shutdown", () => {
  it("shares one close operation across shutdown requests and clears the deadline", async () => {
    vi.useFakeTimers();
    try {
      let finish!: () => void;
      const app = { close: vi.fn(() => new Promise<void>((resolve) => { finish = resolve; })), log: { error: vi.fn() } };
      const exit = vi.fn();
      const shutdown = createShutdownHandler(app, { exit });
      const first = shutdown();
      expect(shutdown()).toBe(first);
      expect(app.close).toHaveBeenCalledOnce();
      expect(exit).not.toHaveBeenCalled();
      finish();
      await first;
      expect(exit).toHaveBeenCalledExactlyOnceWith(0);
      await vi.advanceTimersByTimeAsync(SHUTDOWN_TIMEOUT_MS);
      expect(exit).toHaveBeenCalledOnce();
      expect(app.log.error).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it("logs and exits non-zero after five seconds even if close never settles", async () => {
    vi.useFakeTimers();
    try {
      const app = { close: vi.fn(() => new Promise<void>(() => {})), log: { error: vi.fn() } };
      const exit = vi.fn();
      const shutdown = createShutdownHandler(app, { exit });
      void shutdown();
      await vi.advanceTimersByTimeAsync(SHUTDOWN_TIMEOUT_MS - 1);
      expect(exit).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(1);
      expect(app.log.error).toHaveBeenCalledWith({ timeoutMs: SHUTDOWN_TIMEOUT_MS }, expect.stringContaining("timed out"));
      expect(exit).toHaveBeenCalledExactlyOnceWith(1);
      void shutdown();
      expect(app.close).toHaveBeenCalledOnce();
    } finally {
      vi.useRealTimers();
    }
  });

  it("logs close failures and exits non-zero instead of claiming success", async () => {
    const error = new Error("fixture close failure");
    const app = { close: vi.fn().mockRejectedValue(error), log: { error: vi.fn() } };
    const exit = vi.fn();
    await createShutdownHandler(app, { exit })();
    expect(app.log.error).toHaveBeenCalledWith({ err: error }, expect.stringContaining("failed"));
    expect(exit).toHaveBeenCalledExactlyOnceWith(1);
  });
});
