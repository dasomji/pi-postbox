import { QUESTION_CHAT_HEARTBEAT_INTERVAL_MS } from "@pi-postbox/protocol";

/** One SSE subscription; HTTP health alone never proves that socket is alive. */
export class QuestionChatStreamWatchdog {
  private timer: ReturnType<typeof setTimeout> | undefined;
  private cancelProbe: (() => void) | undefined;
  private observation = 0;
  private closed = false;
  private sawHeartbeat = false;
  private legacyDeadline: number | undefined;

  constructor(
    private readonly probeHealth: (signal: AbortSignal) => Promise<unknown>,
    private readonly onTimeout: () => void
  ) { this.activity(); }

  activity(heartbeat = false): void {
    if (this.closed) return;
    if (heartbeat) {
      this.sawHeartbeat = true;
      this.legacyDeadline = undefined;
    }
    const observed = ++this.observation;
    this.cancelProbe?.();
    clearTimeout(this.timer);
    const deadline = this.legacyDeadline ?? Date.now() + 3 * QUESTION_CHAT_HEARTBEAT_INTERVAL_MS;
    this.timer = setTimeout(() => {
      if (this.closed || observed !== this.observation) return;
      if (!this.sawHeartbeat && this.legacyDeadline === undefined) void this.probe(observed);
      else this.expire();
    }, Math.max(0, deadline - Date.now()));
  }

  private async probe(observed: number): Promise<void> {
    const controller = new AbortController();
    let rejectProbe!: (error: unknown) => void;
    const deadline = new Promise<never>((_resolve, reject) => { rejectProbe = reject; });
    const timeout = setTimeout(() => {
      controller.abort();
      rejectProbe(new Error("Question Chat liveness probe timed out"));
    }, 4_000);
    const cancel = () => {
      clearTimeout(timeout);
      controller.abort();
      rejectProbe(new Error("Question Chat liveness probe cancelled"));
    };
    this.cancelProbe = cancel;
    try {
      await Promise.race([this.probeHealth(controller.signal), deadline]);
      if (this.closed || observed !== this.observation) return;
      this.legacyDeadline = Date.now() + 180_000;
      this.activity();
    } catch {
      if (!this.closed && observed === this.observation) this.expire();
    } finally {
      clearTimeout(timeout);
      if (this.cancelProbe === cancel) this.cancelProbe = undefined;
    }
  }

  private expire(): void {
    this.close();
    this.onTimeout();
  }

  close(): void {
    this.closed = true;
    ++this.observation;
    clearTimeout(this.timer);
    this.cancelProbe?.();
    this.cancelProbe = undefined;
  }
}
