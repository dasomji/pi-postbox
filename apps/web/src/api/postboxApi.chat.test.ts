import type { QuestionChatSnapshot } from "@pi-postbox/protocol";
import { afterEach, describe, expect, it, vi } from "vitest";
import { connectQuestionChatEvents, probeQuestionChatSnapshot } from "./postboxApi";

const SNAPSHOT: QuestionChatSnapshot = {
  requestId: "question/probe",
  state: "ready",
  forkKind: "fresh",
  model: { id: "test/model", source: "postbox-settings" },
  sequence: 0,
  messages: [],
  tools: []
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" }
  });
}

afterEach(() => { vi.unstubAllGlobals(); vi.useRealTimers(); });

describe("Question Chat snapshot discovery", () => {
  it("returns a running snapshot without issuing an activation request", async () => {
    const fetchMock = vi.fn(async () => jsonResponse({ status: "ready", snapshot: SNAPSHOT }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(probeQuestionChatSnapshot(SNAPSHOT.requestId)).resolves.toEqual({
      status: "ready",
      snapshot: SNAPSHOT
    });
    expect(fetchMock).toHaveBeenCalledWith("/api/requests/question%2Fprobe/chat");
  });

  it("treats chat_not_started as normal discovery and rejects invalid or non-OK ready bodies", async () => {
    const fetchMock = vi
      .fn<() => Promise<Response>>()
      .mockResolvedValueOnce(jsonResponse({
        status: "unavailable",
        error: { code: "chat_not_started", message: "Start Question Chat first." }
      }, 409))
      .mockResolvedValueOnce(jsonResponse({ status: "ready", snapshot: SNAPSHOT }, 500))
      .mockResolvedValueOnce(jsonResponse({ status: "ready", snapshot: { requestId: "broken" } }));
    vi.stubGlobal("fetch", fetchMock);

    await expect(probeQuestionChatSnapshot("question-one")).resolves.toEqual({ status: "not-started" });
    await expect(probeQuestionChatSnapshot("question-one")).rejects.toThrow("probe failed with 500");
    await expect(probeQuestionChatSnapshot("question-one")).rejects.toThrow();
  });

  it("returns typed extension_offline discovery instead of reconstructing browser history", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => jsonResponse({
      status: "unavailable",
      error: { code: "extension_offline", message: "The originating extension is offline." }
    }, 503)));
    await expect(probeQuestionChatSnapshot("question-offline")).resolves.toEqual({
      status: "unavailable",
      error: { code: "extension_offline", message: "The originating extension is offline." }
    });
  });

  it("reports an established event stream becoming stale", async () => {
    let source!: { onopen: (() => void) | null; onerror: (() => void) | null; onmessage: ((event: MessageEvent) => void) | null };
    class FakeEventSource {
      onopen: (() => void) | null = null;
      onerror: (() => void) | null = null;
      onmessage: ((event: MessageEvent) => void) | null = null;
      constructor() {
        source = this;
      }
      addEventListener(): void {}
      close(): void {}
    }
    vi.stubGlobal("EventSource", FakeEventSource);
    const events: unknown[] = [];
    const connection = connectQuestionChatEvents("question-offline", (event) => events.push(event));
    source.onopen?.();
    await connection.ready;
    source.onerror?.();
    expect(events).toEqual([{ requestId: "question-offline", type: "transport", state: "offline" }]);
    connection.close();
  });

  it("delivers protocol-stamped transport events from the server", async () => {
    let source!: { onmessage: ((event: MessageEvent) => void) | null };
    class FakeEventSource {
      onopen: (() => void) | null = null;
      onerror: (() => void) | null = null;
      onmessage: ((event: MessageEvent) => void) | null = null;
      constructor() { source = this; }
      addEventListener(): void {}
      close(): void {}
    }
    vi.stubGlobal("EventSource", FakeEventSource);
    const events: unknown[] = [];
    connectQuestionChatEvents("question-online", (event) => events.push(event));

    source.onmessage?.({
      data: JSON.stringify({
        protocolVersion: (await import("@pi-postbox/protocol")).PROTOCOL_VERSION,
        requestId: "question-online",
        type: "transport",
        state: "online"
      })
    } as MessageEvent);

    expect(events).toEqual([{
      protocolVersion: (await import("@pi-postbox/protocol")).PROTOCOL_VERSION,
      requestId: "question-online",
      type: "transport",
      state: "online"
    }]);
  });
});
