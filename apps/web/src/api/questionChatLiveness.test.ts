import { QuestionChatLifecycle } from "../lib/questionChatLifecycle.svelte";
import { PROTOCOL_VERSION, type QuestionChatSnapshot } from "@pi-postbox/protocol";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { connectQuestionChatEvents } from "./postboxApi";
import { QuestionChatStreamWatchdog } from "./questionChatStreamWatchdog";

class Source {
  static all: Source[] = [];
  onopen?: () => void;
  onerror?: () => void;
  onmessage?: (event: { data: string }) => void;
  listeners = new Map<string, (event: { data: string }) => void>();
  closed = false;
  constructor(readonly url: string) { Source.all.push(this); }
  addEventListener(name: string, handler: (event: { data: string }) => void) { this.listeners.set(name, handler); }
  close() { this.closed = true; }
  heartbeat(payload: unknown = { protocolVersion: PROTOCOL_VERSION, intervalMs: 15_000 }) {
    this.listeners.get("heartbeat")?.({ data: JSON.stringify(payload) });
  }
  message(payload: unknown) { this.onmessage?.({ data: JSON.stringify(payload) }); }
}

beforeEach(() => { vi.useFakeTimers(); Source.all = []; vi.stubGlobal("EventSource", Source); });
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals(); });

describe("Question Chat stream liveness", () => {
  it("keeps idle heartbeating bindings live, reconnects only a stalled binding, and emits recovery for snapshot resync", async () => {
    const events: unknown[] = [];
    const a = connectQuestionChatEvents("a", event => events.push(event));
    const b = connectQuestionChatEvents("b", () => {});
    const [first, peer] = Source.all;
    first.onopen?.(); peer.onopen?.();
    await Promise.all([a.ready, b.ready]);
    first.heartbeat(); peer.heartbeat();
    for (let i = 0; i < 2; i++) {
      await vi.advanceTimersByTimeAsync(15_000); peer.heartbeat();
    }
    await vi.advanceTimersByTimeAsync(14_999);
    expect(first.closed).toBe(false);
    await vi.advanceTimersByTimeAsync(1);
    peer.heartbeat();
    expect(first.closed).toBe(true);
    expect(peer.closed).toBe(false);
    expect(events).toEqual([{ requestId: "a", type: "transport", state: "offline" }]);
    await vi.advanceTimersByTimeAsync(1_000);
    Source.all[2].onopen?.();
    expect(events.at(-1)).toEqual({ requestId: "a", type: "transport", state: "online" });
    a.close(); b.close();
    expect(vi.getTimerCount()).toBe(0);
  });

  it("watchdog reconnect opens and buffers a new stream before fetching the authoritative Chat snapshot", async () => {
    const initial: QuestionChatSnapshot = {
      requestId: "a", sequence: 0, state: "ready", forkKind: "fresh",
      model: { id: "test", source: "pi-default" }, messages: [], tools: []
    };
    const fresh = { ...initial, sequence: 5 };
    const fetchSnapshot = vi.fn().mockResolvedValueOnce(initial).mockResolvedValueOnce(fresh);
    const lifecycle = new QuestionChatLifecycle({
      activate: async () => ({ status: "ready", snapshot: initial }),
      probeSnapshot: async () => ({ status: "ready", snapshot: initial }),
      fetchSnapshot, connectEvents: connectQuestionChatEvents
    }, {});
    lifecycle.selectRequest("a");
    const starting = lifecycle.start();
    await vi.advanceTimersByTimeAsync(0);
    Source.all[0].onopen?.(); await starting;
    Source.all[0].heartbeat();
    await vi.advanceTimersByTimeAsync(45_000);
    expect(lifecycle.view).toMatchObject({ kind: "ready", connection: "offline", snapshot: initial });
    await vi.advanceTimersByTimeAsync(1_000);
    Source.all[1].onopen?.();
    expect(Source.all[1].closed).toBe(true);
    expect(fetchSnapshot).toHaveBeenCalledTimes(1); // Replacement subscription must open first.
    Source.all[2].onopen?.();
    await vi.advanceTimersByTimeAsync(0);
    expect(fetchSnapshot).toHaveBeenCalledTimes(2);
    expect(lifecycle.view).toMatchObject({ kind: "ready", connection: "online", snapshot: fresh });
    lifecycle.destroy();
    expect(vi.getTimerCount()).toBe(0);
  });

  it("native reconnect reports online for the existing lifecycle resync path", async () => {
    const events: unknown[] = [];
    const connection = connectQuestionChatEvents("a", event => events.push(event));
    const source = Source.all[0];
    source.onopen?.(); await connection.ready;
    source.onerror?.(); source.onopen?.();
    expect(events).toEqual([
      { requestId: "a", type: "transport", state: "offline" },
      { requestId: "a", type: "transport", state: "online" }
    ]);
    connection.close();
  });

  it("valid Chat events renew the deadline but malformed, wrong-binding and unknown keepalives do not", async () => {
    const connection = connectQuestionChatEvents("a", () => {});
    const source = Source.all[0]; source.onopen?.(); await connection.ready; source.heartbeat();
    await vi.advanceTimersByTimeAsync(30_000);
    source.message({ requestId: "a", sequence: 1, type: "lifecycle", state: "ready" });
    await vi.advanceTimersByTimeAsync(30_000);
    source.heartbeat({ intervalMs: 15_000 });
    source.message({ requestId: "b", sequence: 2, type: "lifecycle", state: "ready" });
    source.message({ broken: true });
    await vi.advanceTimersByTimeAsync(15_000);
    expect(source.closed).toBe(true);
    connection.close();
  });

  it("probes a legacy stream without going offline, then bounds its exemption despite subsequent traffic", async () => {
    const probe = vi.fn(async () => {});
    const timeout = vi.fn();
    const watchdog = new QuestionChatStreamWatchdog(probe, timeout);
    await vi.advanceTimersByTimeAsync(45_000);
    expect(probe).toHaveBeenCalledOnce(); expect(timeout).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(120_000); watchdog.activity();
    await vi.advanceTimersByTimeAsync(59_999); expect(timeout).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1); expect(timeout).toHaveBeenCalledOnce();
    watchdog.close();
  });

  it("bounds failed and hung health probes", async () => {
    for (const probe of [async () => { throw new Error("offline"); }, () => new Promise(() => {})]) {
      const timeout = vi.fn();
      const watchdog = new QuestionChatStreamWatchdog(probe, timeout);
      await vi.advanceTimersByTimeAsync(49_000);
      expect(timeout).toHaveBeenCalledOnce(); watchdog.close();
    }
  });

  it("heartbeat cancels a late legacy probe and restores silence detection; close cancels all remaining work", async () => {
    let resolve!: () => void;
    let signal!: AbortSignal;
    const timeout = vi.fn();
    const watchdog = new QuestionChatStreamWatchdog(s => { signal = s; return new Promise<void>(r => { resolve = r; }); }, timeout);
    await vi.advanceTimersByTimeAsync(45_000);
    watchdog.activity(true);
    expect(signal.aborted).toBe(true);
    resolve(); await Promise.resolve();
    await vi.advanceTimersByTimeAsync(44_999); expect(timeout).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1); expect(timeout).toHaveBeenCalledOnce();
    const second = new QuestionChatStreamWatchdog(() => new Promise(() => {}), timeout);
    await vi.advanceTimersByTimeAsync(45_000);
    second.close();
    await vi.advanceTimersByTimeAsync(300_000);
    expect(timeout).toHaveBeenCalledOnce(); expect(vi.getTimerCount()).toBe(0);
  });
});
