import { afterEach, describe, expect, it, vi } from "vitest";
import type { WebSocket } from "ws";
import { QuestionChatRelay } from "../src/services/questionChatRelay.js";

// No sockets or wall time: retain the original in-flight extension outcome while
// the relay deadline expires, then correlate a same-ID retry to that outcome.
afterEach(() => vi.useRealTimers());

describe("Question Chat transient replay results", () => {
  it("retries the same command after command_timeout and retains its accepted outcome", async () => {
    vi.useFakeTimers();
    const sent: any[] = [];
    const relay = new QuestionChatRelay({ commandTimeoutMs: 10_000 });
    const socket = { readyState: 1, send: (raw: string) => sent.push(JSON.parse(raw)) } as unknown as WebSocket;
    relay.bind("owner", "connection", socket);
    relay.finishRecovery("owner");
    relay.restore("connection", "owner", "fresh", {
      requestId: "ask", state: "ready", forkKind: "fresh",
      model: { id: "test", source: "postbox-settings" }, sequence: 0, messages: []
    });
    const command = { clientCommandId: "same-id", message: "Run once" };
    const first = relay.sendMessage("ask", "owner", command);
    await vi.advanceTimersByTimeAsync(10_000);
    await expect(first).resolves.toMatchObject({ status: "unavailable", error: { code: "command_timeout" } });
    expect(relay.replaySend("ask", command)).toBeUndefined();
    const retry = relay.sendMessage("ask", "owner", command);
    expect(sent).toHaveLength(2);
    expect(sent[1].payload.command).toEqual(sent[0].payload.command);
    relay.resolveSend(sent[1].requestId, "connection", "ask", { status: "accepted", clientCommandId: "same-id", mode: "turn" });
    await expect(retry).resolves.toMatchObject({ status: "ok", value: { clientCommandId: "same-id", mode: "turn" } });
    await expect(relay.sendMessage("ask", "owner", command)).resolves.toMatchObject({ status: "ok" });
    expect(sent).toHaveLength(2);
    relay.close();
  });
});
