import { afterEach, expect, it, vi } from "vitest";
import { fetchSnapshot } from "./postboxApi";

const SNAPSHOT = { timestamp: "2026-07-29T12:00:00.000Z", sessions: [], requests: [] };

afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

it("forwards an already-aborted signal without AbortSignal.any", async () => {
  vi.spyOn(AbortSignal, "any").mockImplementation(() => { throw new Error("Unavailable on older Safari"); });
  const outer = new AbortController();
  outer.abort(new Error("Stopped before dispatch"));
  vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
    expect(init?.signal?.aborted).toBe(true);
    expect(init?.signal?.reason).toBe(outer.signal.reason);
    throw init?.signal?.reason;
  }));
  await expect(fetchSnapshot(outer.signal)).rejects.toThrow("Stopped before dispatch");
});

it("forwards later cancellation while reading the body and removes the listener", async () => {
  vi.spyOn(AbortSignal, "any").mockImplementation(() => { throw new Error("Unavailable on older Safari"); });
  const outer = new AbortController();
  const remove = vi.spyOn(outer.signal, "removeEventListener");
  let bodyStarted!: () => void;
  const started = new Promise<void>((resolve) => { bodyStarted = resolve; });
  vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => new Response(new ReadableStream({
    start(controller) {
      init?.signal?.addEventListener("abort", () => controller.error(init.signal?.reason), { once: true });
      bodyStarted();
    }
  }))));
  const result = fetchSnapshot(outer.signal);
  await started;
  outer.abort(new Error("Stopped during transfer"));
  await expect(result).rejects.toThrow("Stopped during transfer");
  expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
});

it("removes the forwarding listener after a completed snapshot", async () => {
  const outer = new AbortController();
  const remove = vi.spyOn(outer.signal, "removeEventListener");
  let innerSignal: AbortSignal | null | undefined;
  vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
    innerSignal = init?.signal;
    return Response.json(SNAPSHOT);
  }));
  await expect(fetchSnapshot(outer.signal)).resolves.toEqual(SNAPSHOT);
  expect(remove).toHaveBeenCalledWith("abort", expect.any(Function));
  outer.abort();
  expect(innerSignal?.aborted).toBe(false);
});
