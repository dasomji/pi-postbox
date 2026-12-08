// @vitest-environment jsdom
import { createHealthResponse, type StateSnapshot } from "@pi-postbox/protocol";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { PostboxStore } from "./store.svelte";

let store: PostboxStore;

const SNAPSHOT: StateSnapshot = {
  timestamp: "2026-07-29T12:00:00.000Z",
  sessions: [{
    sessionId: "session-notification",
    machineId: "machine-1",
    machineName: "Workstation",
    hostname: "workstation.local",
    projectId: "project-notification",
    projectName: "Notification project",
    cwd: "/workspace/project-notification",
    branch: "main",
    semanticState: "blocked",
    presence: "live",
    updatedAt: "2026-07-29T12:00:00.000Z"
  }],
  requests: [{
    requestId: "ask-notification",
    sessionId: "session-notification",
    revision: 1,
    ownerRevision: 1,
    creator: { harness: "pi", ownerId: "owner" },
    owner: { harness: "pi", ownerId: "owner" },
    images: [],
      mode: "single",
    question: { prompt: "Choose the rollout?" },
    options: [{ value: "ship", label: "Ship" }],
    status: "pending",
    createdAt: "2026-07-29T11:59:00.000Z"
  }]
};

class FakeEventSource {
  static instances: FakeEventSource[] = [];
  readyState = 0;
  onerror: ((event: Event) => unknown) | null = null;
  private readonly listeners = new Map<string, Array<(event: Event) => unknown>>();

  constructor(readonly url: string) {
    FakeEventSource.instances.push(this);
  }

  addEventListener(type: string, listener: EventListener): void {
    const listeners = this.listeners.get(type) ?? [];
    listeners.push(listener);
    this.listeners.set(type, listeners);
  }

  emitState(snapshot: StateSnapshot): void {
    this.readyState = 1;
    const event = new MessageEvent("state", { data: JSON.stringify(snapshot) });
    for (const listener of this.listeners.get("state") ?? []) listener(event);
  }

  emitOpen(): void {
    this.readyState = 1;
    for (const listener of this.listeners.get("open") ?? []) listener(new Event("open"));
  }

  emitHeartbeat(): void {
    this.readyState = 1;
    for (const listener of this.listeners.get("heartbeat") ?? []) listener(new MessageEvent("heartbeat", { data: "{}" }));
  }

  close(): void { this.readyState = 2; }
}

beforeEach(() => {
  store = new PostboxStore();
  FakeEventSource.instances = [];
  store.snapshot = { status: "loading" };
  store.history = { status: "loading" };
  store.connection = { status: "checking" };
  store.selection = { kind: "none" };
  store.syncing = true;
  vi.stubGlobal("EventSource", FakeEventSource);
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("dashboard live-state bootstrap", () => {
  it("keeps a legacy comment-only stream connected across multiple watchdog intervals", async () => {
    vi.useFakeTimers();
    const fetcher = vi.fn(async () => Response.json(createHealthResponse({ startedAtMs: 1_000 })));
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const source = FakeEventSource.instances[0]!;
      source.emitState(SNAPSHOT);
      await vi.advanceTimersByTimeAsync(45_000);
      expect(fetcher).toHaveBeenCalledTimes(2); // Startup plus the legacy capability probe.
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(source.readyState).toBe(1);
      source.emitState(SNAPSHOT); // Further changes must not rearm the legacy inactivity check.
      await vi.advanceTimersByTimeAsync(135_000);
      expect(fetcher).toHaveBeenCalledTimes(2);
      expect(FakeEventSource.instances).toHaveLength(1);
      expect(store.connection.status).toBe("connected");
      // A server upgraded in place can start emitting heartbeats on this subscription.
      source.emitHeartbeat();
      await vi.advanceTimersByTimeAsync(45_000);
      expect(source.readyState).toBe(2);
    } finally { stop(); }
  });

  it.each(["headers", "body"])("bounds a hung legacy health probe's %s and enters recovery", async (phase) => {
    vi.useFakeTimers();
    let offline = false;
    let probeSignal: AbortSignal | null | undefined;
    const fetcher = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if (!offline) return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      probeSignal ??= init?.signal;
      if (phase === "headers") return new Promise<Response>(() => {});
      return { ok: true, json: () => new Promise(() => {}) } as Response;
    });
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const source = FakeEventSource.instances[0]!;
      source.emitState(SNAPSHOT);
      offline = true;
      await vi.advanceTimersByTimeAsync(45_000);
      expect(store.connection.status).toBe("connected"); // Probe does not interrupt delivery.
      await vi.advanceTimersByTimeAsync(4_000);
      expect(probeSignal?.aborted).toBe(true);
      expect(source.readyState).toBe(2);
      expect(store.connection.status).toBe("unavailable");
      expect(store.pendingRequests).toHaveLength(1);
    } finally { stop(); }
  });

  it("invalidates an in-flight legacy probe when a heartbeat arrives or the store stops", async () => {
    vi.useFakeTimers();
    let releaseProbe!: (response: Response) => void;
    let signal: AbortSignal | null | undefined;
    let calls = 0;
    vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if (++calls === 1) return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      signal = init?.signal;
      return new Promise<Response>((resolve) => { releaseProbe = resolve; });
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const source = FakeEventSource.instances[0]!;
      source.emitState(SNAPSHOT);
      await vi.advanceTimersByTimeAsync(45_000);
      source.emitHeartbeat();
      expect(signal?.aborted).toBe(true);
      releaseProbe(Response.json(createHealthResponse({ startedAtMs: 1_000 })));
      await vi.advanceTimersByTimeAsync(45_000);
      expect(source.readyState).toBe(2); // Late probe success cannot disarm a heartbeat-capable stream.
      const callsAtStop = calls;
      stop();
      await vi.advanceTimersByTimeAsync(60_000);
      expect(calls).toBe(callsAtStop);
    } finally { stop(); }
  });

  it("aborts a pending legacy probe on cleanup without applying its late failure", async () => {
    vi.useFakeTimers();
    let signal: AbortSignal | null | undefined;
    let calls = 0;
    vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      if (++calls === 1) return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      signal = init?.signal;
      return new Promise<Response>(() => {});
    }));
    const stop = store.start();
    await vi.advanceTimersByTimeAsync(0);
    const source = FakeEventSource.instances[0]!;
    source.emitState(SNAPSHOT);
    await vi.advanceTimersByTimeAsync(45_000);
    stop();
    expect(signal?.aborted).toBe(true);
    await vi.advanceTimersByTimeAsync(60_000);
    expect(calls).toBe(2);
    expect(store.connection.status).toBe("connected");
  });

  it("rearms the watchdog when native EventSource reconnects without delivering state", async () => {
    vi.useFakeTimers();
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => Response.json(String(input) === "/healthz"
      ? createHealthResponse({ startedAtMs: 1_000 }) : SNAPSHOT)));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const source = FakeEventSource.instances[0]!;
      source.emitState(SNAPSHOT);
      source.readyState = 0;
      source.onerror?.(new Event("error"));
      source.emitOpen(); // Headers arrive after native reconnect, but no state/heartbeats follow.
      await vi.advanceTimersByTimeAsync(0);
      expect(store.connection.status).toBe("connected"); // Recovery's HTTP snapshot succeeded.
      await vi.advanceTimersByTimeAsync(45_000);
      expect(source.readyState).toBe(2);
      expect(FakeEventSource.instances).toHaveLength(2);
    } finally { stop(); }
  });

  it("detects a silently dead stream within three heartbeat intervals and recovers on resume", async () => {
    vi.useFakeTimers();
    let offline = false;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (offline) throw new TypeError("Host asleep");
      return Response.json(String(input) === "/healthz" ? createHealthResponse({ startedAtMs: 1_000 }) : SNAPSHOT);
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      store.selectRequest("ask-notification");
      const draft = store.questionDraft(SNAPSHOT.requests[0]!);
      draft.selected = ["ship"];
      draft.note = "Resume this answer";
      await vi.advanceTimersByTimeAsync(30_000);
      events.emitHeartbeat();
      offline = true;
      await vi.advanceTimersByTimeAsync(44_999);
      expect(store.connection.status).toBe("connected");
      await vi.advanceTimersByTimeAsync(1);
      expect(events.readyState).toBe(2);
      expect(store.connection.status).toBe("unavailable");
      expect(store.syncing).toBe(true);
      expect(store.selectedRequest?.status).toBe("pending");
      expect(store.questionDraft(SNAPSHOT.requests[0]!)).toEqual(draft);
      offline = false;
      await vi.advanceTimersByTimeAsync(5_000);
      expect(FakeEventSource.instances).toHaveLength(2);
      const replacement = FakeEventSource.instances[1]!;
      replacement.emitState(SNAPSHOT);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      // A stale callback from the closed stream must not touch the new subscription.
      events.onerror?.(new Event("error"));
      events.emitState({ ...SNAPSHOT, requests: [] });
      expect(store.pendingRequests).toHaveLength(1);
      for (let count = 0; count < 4; count++) {
        await vi.advanceTimersByTimeAsync(15_000);
        replacement.emitHeartbeat();
        expect(store.connection.status).toBe("connected");
      }
      stop();
      await vi.advanceTimersByTimeAsync(60_000);
      expect(FakeEventSource.instances).toHaveLength(2);
    } finally { stop(); }
  });

  it("times out a subscription that never delivers its initial state", async () => {
    vi.useFakeTimers();
    vi.stubGlobal("fetch", vi.fn(async () => Response.json(createHealthResponse({ startedAtMs: 1_000 }))));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const source = FakeEventSource.instances[0]!;
      await vi.advanceTimersByTimeAsync(30_000);
      source.emitHeartbeat();
      await vi.advanceTimersByTimeAsync(15_000);
      expect(source.readyState).toBe(2);
      expect(store.connection.status).toBe("unavailable");
      expect(store.syncing).toBe(true);
    } finally { stop(); }
  });

  it("releases a hung visibility refresh and shared notification read so recovery can retry", async () => {
    vi.useFakeTimers();
    let hanging = true;
    let signal: AbortSignal | null | undefined;
    const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input) === "/healthz") return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      if (hanging) {
        signal = init?.signal;
        return new Promise<Response>(() => {}); // Even a transport ignoring abort cannot hold callers.
      }
      return Response.json(SNAPSHOT);
    });
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      FakeEventSource.instances[0]!.emitState(SNAPSHOT);
      vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
      document.dispatchEvent(new Event("visibilitychange"));
      const notification = store.openRequestFromNotification("ask-notification");
      expect(fetcher.mock.calls.filter(([url]) => url === "/api/state")).toHaveLength(1);
      const visibilitySignal = signal;
      await vi.advanceTimersByTimeAsync(4_000);
      await notification;
      expect(visibilitySignal?.aborted).toBe(true);
      expect(store.connection.status).toBe("unavailable");
      expect(store.pendingRequests).toHaveLength(1);
      hanging = false;
      await store.openRequestFromNotification("ask-notification");
      expect(store.selection).toEqual({ kind: "request", requestId: "ask-notification" });
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
    } finally { stop(); }
  });

  it("lets a healthy snapshot body finish after the response-header deadline", async () => {
    vi.useFakeTimers();
    let signal: AbortSignal | null | undefined;
    vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      signal = init?.signal;
      return new Response(new ReadableStream({ start(controller) {
        setTimeout(() => {
          controller.enqueue(new TextEncoder().encode(JSON.stringify(SNAPSHOT)));
          controller.close();
        }, 12_000);
      } }));
    }));
    let finished = false;
    const refresh = store.refresh().then(() => { finished = true; });
    await vi.advanceTimersByTimeAsync(5_000);
    expect(finished).toBe(false);
    expect(signal?.aborted).toBe(false);
    await vi.advanceTimersByTimeAsync(7_000);
    await refresh;
    expect(store.pendingRequests).toHaveLength(1);
    expect(signal?.aborted).toBe(false);
  });

  it("immediately retries a failed recovery when the stream is no longer OPEN", async () => {
    vi.useFakeTimers();
    let rejectRecovery!: (error: Error) => void;
    let firstStateRead = true;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === "/healthz") return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      if (firstStateRead) {
        firstStateRead = false;
        return new Promise<Response>((_resolve, reject) => { rejectRecovery = reject; });
      }
      return Response.json({ ...SNAPSHOT, requests: [] });
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      events.onerror?.(new Event("error"));
      await vi.advanceTimersByTimeAsync(0);
      events.emitState(SNAPSHOT); // Stops fallback polling while the HTTP read is pending.
      // EventSource can enter CONNECTING before delivering its next error callback.
      events.readyState = 0;
      rejectRecovery(new TypeError("Recovery connection reset"));
      await vi.advanceTimersByTimeAsync(0);
      expect(store.connection.status).toBe("connected");
      expect(store.pendingRequests).toEqual([]); // The immediate retry sees the resolved Question.
    } finally { stop(); }
  });

  it.each(["startup health", "recovery health", "recovery state"])("aborts an in-flight %s fetch on stop", async (phase) => {
    vi.useFakeTimers();
    let hanging = phase === "startup health";
    let signal: AbortSignal | null | undefined;
    const fetcher = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (hanging && String(input) === (phase === "recovery state" ? "/api/state" : "/healthz")) {
        signal = init?.signal;
        return new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener("abort", () => reject(init.signal?.reason), { once: true });
        });
      }
      return Response.json(String(input) === "/healthz" ? createHealthResponse({ startedAtMs: 1_000 }) : SNAPSHOT);
    });
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      if (phase !== "startup health") {
        FakeEventSource.instances[0]!.emitState(SNAPSHOT);
        hanging = true;
        FakeEventSource.instances[0]!.onerror?.(new Event("error"));
        await vi.advanceTimersByTimeAsync(0);
      }
      stop();
      expect(signal?.aborted).toBe(true);
      const callsAtStop = fetcher.mock.calls.length;
      await vi.advanceTimersByTimeAsync(10_000);
      expect(fetcher).toHaveBeenCalledTimes(callsAtStop);
    } finally { stop(); }
  });

  it("recovers from a failed startup health check without reloading", async () => {
    vi.useFakeTimers();
    let offline = true;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (offline) throw new TypeError("Failed to fetch");
      return Response.json(String(input) === "/healthz"
        ? createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }) : SNAPSHOT);
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      expect(store.connection.status).toBe("unavailable");
      offline = false;
      // A visibility refresh alone must not strand the form without health.
      await store.loadSnapshot();
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(FakeEventSource.instances).toHaveLength(1);
    } finally { stop(); }
  });

  it("retries a failed state refresh while the stream is otherwise healthy", async () => {
    vi.useFakeTimers();
    let offline = false;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (offline) throw new TypeError("Failed to fetch");
      return Response.json(String(input) === "/healthz"
        ? createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }) : SNAPSHOT);
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      FakeEventSource.instances[0]!.emitState(SNAPSHOT);
      offline = true;
      await store.refresh();
      expect(store.connection.status).toBe("unavailable");
      offline = false;
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(store.pendingRequests).toHaveLength(1);
    } finally { stop(); }
  });

  it.each(["compatible", "incompatible"])("requires fresh %s health after SSE reconnects before a poll", async (compatibility) => {
    vi.useFakeTimers();
    const before = createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 });
    const after = { ...before, version: "9.9.9", buildId: "9.9.9+restarted",
      profile: { kind: "development" as const, id: "development:0123456789abcdef" },
      protocolVersion: compatibility === "compatible" ? before.protocolVersion : "99.0.0" };
    const healthResponse = before;
    let releaseHealth!: (response: Response) => void;
    let delayHealth = false;
    const fetcher = vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) !== "/healthz") return Response.json(SNAPSHOT);
      if (delayHealth) return new Promise<Response>((resolve) => { releaseHealth = resolve; });
      return Response.json(healthResponse);
    });
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      delayHealth = true;
      events.onerror?.(new Event("error"));
      // Native EventSource reconnects before the outstanding health probe settles.
      events.emitState(SNAPSHOT);
      expect(store.connection.status).toBe("unavailable");
      expect(store.syncing).toBe(true);
      releaseHealth(Response.json(after));
      await vi.advanceTimersByTimeAsync(0);
      if (compatibility === "compatible") {
        expect(store.connection).toEqual({ status: "connected", health: after });
        expect(store.syncing).toBe(false);
        const recoveredCalls = fetcher.mock.calls.length;
        await vi.advanceTimersByTimeAsync(5_000);
        expect(fetcher).toHaveBeenCalledTimes(recoveredCalls);
      } else {
        expect(store.connection.status).toBe("unavailable");
        expect(store.connection).toHaveProperty("message", expect.stringContaining("Incompatible"));
        events.emitState(SNAPSHOT);
        expect(store.connection.status).toBe("unavailable");
      }
    } finally { stop(); }
  });

  it("applies a reconnected stream's first state once slow recovery health succeeds", async () => {
    vi.useFakeTimers();
    // Slow link: health takes 500 ms and state reads never finish before the 4 s deadline.
    // The server sends state only on subscribe/change, so the reconnected stream stays quiet.
    let snapshotReads = 0;
    vi.stubGlobal("fetch", vi.fn((input: RequestInfo | URL, init?: RequestInit) => new Promise<Response>((resolve, reject) => {
      const signal = init?.signal;
      signal?.addEventListener("abort", () => reject(signal.reason ?? new DOMException("Aborted", "AbortError")));
      if (String(input) === "/healthz") {
        setTimeout(() => resolve(Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }))), 500);
      } else {
        snapshotReads += 1;
      }
    })));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(500);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      expect(store.connection.status).toBe("connected");
      events.readyState = 0;
      events.onerror?.(new Event("error"));
      // The first recovery attempt times out before the browser reconnects the stream.
      await vi.advanceTimersByTimeAsync(4_500);
      expect(store.connection.status).toBe("unavailable");
      // The reconnected stream's subscribe-time state arrives while health is stale.
      events.emitState(SNAPSHOT);
      expect(store.connection.status).toBe("unavailable");
      await vi.advanceTimersByTimeAsync(1_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      const readsWhenLive = snapshotReads;
      await vi.advanceTimersByTimeAsync(30_000);
      expect(store.connection.status).toBe("connected");
      expect(store.pendingRequests).toHaveLength(1);
      expect(snapshotReads).toBe(readsWhenLive);
    } finally { stop(); }
  });

  it("never lets a deferred stream event overwrite a newer resolution", async () => {
    vi.useFakeTimers();
    const resolved = { ...SNAPSHOT, requests: [] };
    let state: StateSnapshot = SNAPSHOT;
    let releaseHealth: ((response: Response) => void) | undefined;
    let delayHealth = false;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) !== "/healthz") return Response.json(state);
      if (delayHealth) return new Promise<Response>((resolve) => { releaseHealth = resolve; });
      return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      delayHealth = true;
      events.readyState = 0;
      events.onerror?.(new Event("error"));
      // The reconnected stream delivers the still-pending state while health is stale…
      events.emitState(SNAPSHOT);
      // …then a newer refresh observes that the Question was resolved elsewhere.
      state = resolved;
      await store.refresh();
      expect(store.pendingRequests).toHaveLength(0);
      releaseHealth!(Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 })));
      await vi.advanceTimersByTimeAsync(0);
      expect(store.pendingRequests).toHaveLength(0);
      expect(store.connection.status).toBe("connected");
      await vi.advanceTimersByTimeAsync(30_000);
      expect(store.pendingRequests).toHaveLength(0);
      expect(store.connection.status).toBe("connected");
    } finally { stop(); }
  });

  it("leaves syncing once a stale deferred event confirms the stream after a failed refresh", async () => {
    vi.useFakeTimers();
    let failState = false;
    let releaseHealth: ((response: Response) => void) | undefined;
    let delayHealth = false;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) !== "/healthz") {
        if (failState) throw new TypeError("Failed to fetch");
        return Response.json(SNAPSHOT);
      }
      if (delayHealth) return new Promise<Response>((resolve) => { releaseHealth = resolve; });
      return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      delayHealth = true;
      events.readyState = 0;
      events.onerror?.(new Event("error"));
      events.emitState(SNAPSHOT);
      await store.refresh(); // Newer than the deferred event.
      failState = true;
      await store.refresh(); // A transport failure marks the view as syncing again.
      expect(store.syncing).toBe(true);
      releaseHealth!(Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 })));
      await vi.advanceTimersByTimeAsync(0);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      await vi.advanceTimersByTimeAsync(30_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(store.pendingRequests).toHaveLength(1);
    } finally { stop(); }
  });

  it.each(["live event", "deferred replay"])("does not strand a stale resume on a refresh superseded by a %s", async (supersededBy) => {
    vi.useFakeTimers();
    const resolved = { ...SNAPSHOT, requests: [] };
    let delayHealth = false;
    let releaseHealth: ((response: Response) => void) | undefined;
    let releaseSlowRefresh!: (response: Response) => void;
    let reads = 0;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === "/healthz") {
        if (delayHealth) return new Promise<Response>((resolve) => { releaseHealth = resolve; });
        return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
      }
      if (++reads === 1) return new Promise<Response>((resolve) => { releaseSlowRefresh = resolve; });
      return Response.json(resolved);
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      const slowRefresh = store.refresh(); // Still reads the pending Question.
      if (supersededBy === "live event") {
        events.emitState(resolved);
      } else {
        delayHealth = true;
        events.readyState = 0;
        events.onerror?.(new Event("error"));
        events.emitState(resolved); // Deferred while health is stale.
        releaseHealth!(Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 })));
      }
      await vi.advanceTimersByTimeAsync(11_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(store.pendingRequests).toHaveLength(0);
      vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
      document.dispatchEvent(new Event("visibilitychange"));
      await vi.advanceTimersByTimeAsync(0);
      // The resume issues its own read instead of joining the superseded one.
      expect(store.syncing).toBe(false);
      releaseSlowRefresh(Response.json(SNAPSHOT));
      await slowRefresh;
      await vi.advanceTimersByTimeAsync(30_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(store.pendingRequests).toHaveLength(0);
    } finally { stop(); }
  });

  it("does not overlap slow recovery polls", async () => {
    vi.useFakeTimers();
    let stateReads = 0;
    let releaseState!: (response: Response) => void;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === "/healthz") return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      stateReads++;
      // Headers arrive, but the body is slow. The headers deadline must not
      // create overlapping reads while this transfer is still pending.
      return { ok: true, json: () => new Promise((resolve) => {
        releaseState = (response) => { void response.json().then(resolve); };
      }) } as Response;
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      FakeEventSource.instances[0]!.emitState(SNAPSHOT);
      FakeEventSource.instances[0]!.onerror?.(new Event("error"));
      await vi.advanceTimersByTimeAsync(15_000);
      expect(stateReads).toBe(1);
      releaseState(Response.json(SNAPSHOT));
      await vi.advanceTimersByTimeAsync(0);
    } finally { stop(); }
  });

  it("drops an older recovery snapshot that arrives after a newer live resolution", async () => {
    vi.useFakeTimers();
    let releaseState!: (response: Response) => void;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === "/healthz") return Response.json(createHealthResponse({ startedAtMs: 1_000 }));
      return new Promise<Response>((resolve) => { releaseState = resolve; });
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      events.onerror?.(new Event("error"));
      await vi.advanceTimersByTimeAsync(0);
      events.emitState({ ...SNAPSHOT, requests: [] });
      expect(store.pendingRequests).toEqual([]);
      releaseState(Response.json(SNAPSHOT));
      await vi.advanceTimersByTimeAsync(0);
      expect(store.pendingRequests).toEqual([]);
    } finally { stop(); }
  });

  it("reopens a CLOSED stream on recovery and stops polling after a healthy live event", async () => {
    vi.useFakeTimers();
    const fetcher = vi.fn(async (input: RequestInfo | URL) => Response.json(String(input) === "/healthz"
      ? createHealthResponse({ startedAtMs: 1_000 }) : SNAPSHOT));
    vi.stubGlobal("fetch", fetcher);
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      events.close(); // A proxy can make native EventSource give up permanently.
      events.onerror?.(new Event("error"));
      await vi.advanceTimersByTimeAsync(0);
      expect(FakeEventSource.instances).toHaveLength(2);
      FakeEventSource.instances[1]!.emitState(SNAPSHOT);
      const recoveredCalls = fetcher.mock.calls.length;
      await vi.advanceTimersByTimeAsync(15_000);
      expect(fetcher).toHaveBeenCalledTimes(recoveredCalls);
      expect(store.connection.status).toBe("connected");
    } finally { stop(); }
  });

  it("marks a lost stream unavailable, retains pending Questions through failed polls, and recovers automatically", async () => {
    vi.useFakeTimers();
    let offline = false;
    let currentSnapshot = SNAPSHOT;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      if (offline) throw new TypeError("Failed to fetch");
      if (String(input) === "/healthz") {
        return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
      }
      return Response.json(currentSnapshot);
    }));
    const stop = store.start();
    try {
      await vi.advanceTimersByTimeAsync(0);
      const events = FakeEventSource.instances[0]!;
      events.emitState(SNAPSHOT);
      store.selectRequest("ask-notification");
      expect(store.connection.status).toBe("connected");

      offline = true;
      events.onerror?.(new Event("error"));
      // Losing the stream is enough to stop claiming connectivity, even before a poll settles.
      expect(store.connection.status).toBe("unavailable");
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.selectedRequest?.status).toBe("pending");
      expect(store.pendingRequests.map((request) => request.requestId)).toEqual(["ask-notification"]);
      expect(store.syncing).toBe(true);

      offline = false;
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.connection.status).toBe("connected");
      expect(store.syncing).toBe(false);
      expect(store.selectedRequest?.status).toBe("pending");

      // A Question resolved elsewhere while this tab is offline disappears on recovery.
      offline = true;
      events.onerror?.(new Event("error"));
      await vi.advanceTimersByTimeAsync(5_000);
      currentSnapshot = { ...SNAPSHOT, requests: [] };
      offline = false;
      await vi.advanceTimersByTimeAsync(5_000);
      expect(store.connection.status).toBe("connected");
      expect(store.pendingRequests).toEqual([]);
      expect(store.selectedRequest).toBeUndefined();
      expect(store.selection).toEqual({ kind: "none" });
    } finally {
      stop();
    }
  });

  it("uses the initial event-stream snapshot for startup and notification routing without state or History fetches", async () => {
    const requestedUrls: string[] = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      requestedUrls.push(url);
      if (url === "/healthz") {
        return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
      }
      throw new Error(`Unexpected startup fetch: ${url}`);
    }));

    const stop = store.start();
    const navigation = store.openRequestFromNotification("ask-notification");

    await vi.waitFor(() => expect(requestedUrls).toEqual(["/healthz"]));
    await vi.waitFor(() => expect(FakeEventSource.instances.map((source) => source.url)).toEqual(["/api/state/events"]));
    expect(store.selection).toEqual({ kind: "none" });

    FakeEventSource.instances[0]?.emitState(SNAPSHOT);
    await navigation;

    expect(store.selection).toEqual({ kind: "request", requestId: "ask-notification" });
    expect(store.selectedRequest?.question.prompt).toBe("Choose the rollout?");
    expect(requestedUrls).toEqual(["/healthz"]);
    expect(store.history).toEqual({ status: "loading" });

    stop();
  });

  it("leaves a failed fallback bootstrap recoverable and permits a notification retry", async () => {
    let stateAttempts = 0;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url === "/healthz") {
        return Response.json(createHealthResponse({ startedAtMs: 1_000, nowMs: 2_000 }));
      }
      if (url === "/api/state") {
        stateAttempts += 1;
        if (stateAttempts === 1) throw new Error("state temporarily unavailable");
        return Response.json(SNAPSHOT);
      }
      throw new Error(`Unexpected startup fetch: ${url}`);
    }));

    const stop = store.start();
    const failedNavigation = store.openRequestFromNotification("ask-notification");
    await vi.waitFor(() => expect(FakeEventSource.instances).toHaveLength(1));
    FakeEventSource.instances[0]?.onerror?.(new Event("error"));
    await failedNavigation;

    expect(store.snapshot).toEqual({ status: "error", message: "state temporarily unavailable" });
    expect(store.selection).toEqual({ kind: "none" });

    await store.openRequestFromNotification("ask-notification");

    expect(stateAttempts).toBe(2);
    expect(store.selection).toEqual({ kind: "request", requestId: "ask-notification" });
    stop();
  });
});
