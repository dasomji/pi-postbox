// postbox:reads-repository
// @vitest-environment jsdom
import { spawn, execFileSync } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import WebSocket from "ws";
import { expect, it, vi } from "vitest";
import { PostboxStore } from "../src/lib/store.svelte";

// A real HTTP SSE adapter for this Node journey; the store still uses the browser
// EventSource interface. No synthetic stream errors or clock advancement here.
class HttpEventSource extends EventTarget {
  static heartbeatCount = 0;
  readyState = 0;
  onerror: ((event: Event) => unknown) | null = null;
  private readonly controller = new AbortController();
  constructor(url: string) {
    super();
    void this.consume(url);
  }
  close(): void {
    this.readyState = 2;
    this.controller.abort();
  }
  private async consume(url: string): Promise<void> {
    try {
      const response = await fetch(url, { signal: this.controller.signal });
      if (!response.ok || !response.body) throw new Error("SSE unavailable");
      this.readyState = 1;
      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let buffer = "";
      while (!this.controller.signal.aborted) {
        const chunk = await reader.read();
        if (chunk.done) throw new Error("SSE ended");
        buffer += decoder.decode(chunk.value, { stream: true });
        let boundary: number;
        while ((boundary = buffer.indexOf("\n\n")) !== -1) {
          const lines = buffer.slice(0, boundary).split("\n");
          buffer = buffer.slice(boundary + 2);
          const name = lines.find((line) => line.startsWith("event: "))?.slice(7);
          const data = lines.filter((line) => line.startsWith("data: ")).map((line) => line.slice(6)).join("\n");
          if (name === "heartbeat") HttpEventSource.heartbeatCount += 1;
          if (name && data) this.dispatchEvent(new MessageEvent(name, { data }));
        }
      }
    } catch {
      if (!this.controller.signal.aborted) {
        this.readyState = 2;
        this.onerror?.(new Event("error"));
      }
    }
  }
}

it.skipIf(process.platform === "win32")("detects a SIGSTOP half-open server and recovers pending state after SIGCONT", async () => {
  let builtAt: number;
  try {
    builtAt = (await stat("packages/server/dist/routes/sseRoutes.js")).mtimeMs;
    await stat("packages/server/dist/cli.js");
    if (builtAt < (await stat("packages/server/src/routes/sseRoutes.ts")).mtimeMs) throw new Error("Stale SSE build");
  } catch (error) {
    throw new Error("State-liveness integration requires fresh server dist. Run npm run build before this test.", { cause: error });
  }
  const stateDir = await mkdtemp(join(tmpdir(), "postbox-liveness-"));
  HttpEventSource.heartbeatCount = 0;
  const launchedAt = Date.now();
  expect(launchedAt).toBeGreaterThanOrEqual(builtAt);
  const child = spawn(process.execPath, [
    resolve("packages/server/dist/cli.js"), "--host", "127.0.0.1", "--port", "0",
    "--profile", "development:0123456789abcdef", "--profile-state-dir", stateDir,
    "--database", join(stateDir, "postbox.sqlite"), "--no-tailscale"
  ], {
    env: { ...Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("PI_POSTBOX_"))),
      HOME: stateDir, XDG_CONFIG_HOME: stateDir, XDG_STATE_HOME: stateDir,
      PI_POSTBOX_CONFIG_DIR: stateDir, PI_POSTBOX_TAILSCALE: "off" },
    stdio: ["ignore", "pipe", "pipe"]
  });
  let output = "";
  child.stdout.on("data", (data) => { output += String(data); });
  child.stderr.on("data", (data) => { output += String(data); });
  const nativeFetch = globalThis.fetch;
  let stop: (() => void) | undefined;
  let socket: WebSocket | undefined;
  const store = new PostboxStore();
  try {
    await vi.waitFor(() => expect(output).toMatch(/listening on http:\/\/127\.0\.0\.1:\d+/), { timeout: 10_000 });
    const baseUrl = output.match(/listening on (http:\/\/127\.0\.0\.1:\d+)/)![1]!;
    expect(new URL(baseUrl).port).not.toMatch(/^(32187|45795)$/);
    const health = await (await nativeFetch(`${baseUrl}/healthz`)).json();
    const expectedIdentity = JSON.parse(execFileSync(process.execPath, ["--input-type=module", "-e",
      "import { getServerRuntimeIdentity } from './packages/server/dist/runtimeIdentity.js'; console.log(JSON.stringify(getServerRuntimeIdentity()));"
    ], { encoding: "utf8" }));
    expect(health).toMatchObject(expectedIdentity);
    const processStart = execFileSync("ps", ["-o", "pid,lstart,args", "-p", String(child.pid)], { encoding: "utf8" }).trim();
    console.info(JSON.stringify({ journey: "SIGSTOP/SIGCONT", launchedAt, builtAt, processStart, baseUrl,
      stateDir, version: health.version, buildId: health.buildId, protocolVersion: health.protocolVersion }));
    socket = new WebSocket(baseUrl.replace("http:", "ws:") + "/api/extension/ws");
    await once(socket, "open");
    const registered = once(socket, "message");
    socket.send(JSON.stringify({ type: "session.register", requestId: "register", payload: {
      machine: { machineId: "machine-liveness", hostname: "test" },
      project: { projectId: "project-liveness", name: "Liveness", cwd: stateDir },
      session: { sessionId: "session-liveness", cwd: stateDir, semanticState: "working",
        owner: { harness: "pi", ownerId: "11111111-1111-4111-8111-111111111111" } }
    } }));
    expect(JSON.parse(String((await registered)[0])).type).toBe("registered");
    const created = once(socket, "message");
    socket.send(JSON.stringify({ type: "ask.create", requestId: "create", payload: {
      requestId: "question-liveness", sessionId: "session-liveness", mode: "single",
      question: { prompt: "Keep the pending Question?", ambiguity: "Test only." }, options: [{ value: "yes", label: "Yes" }]
    } }));
    expect(JSON.parse(String((await created)[0])).type).toBe("ask.created");
    vi.stubGlobal("fetch", (input: RequestInfo | URL, init?: RequestInit) => nativeFetch(new URL(String(input), baseUrl), init));
    vi.stubGlobal("EventSource", HttpEventSource);
    stop = store.start();
    await vi.waitFor(() => expect(store.pendingRequests).toHaveLength(1));
    store.selectRequest("question-liveness");
    const draft = store.questionDraft(store.selectedRequest!);
    draft.selected = ["yes"];
    draft.note = "Kept through host sleep";
    // Prove this subscription supports named heartbeats before testing their loss.
    // A client connected to an older server instead probes health before classifying it.
    await vi.waitFor(() => expect(HttpEventSource.heartbeatCount).toBeGreaterThan(0), { timeout: 20_000 });
    const pausedAt = Date.now();
    child.kill("SIGSTOP");
    await vi.waitFor(() => expect(store.connection.status).toBe("unavailable"), { timeout: 49_000, interval: 100 });
    expect(Date.now() - pausedAt).toBeLessThan(48_000);
    expect(store.syncing).toBe(true);
    expect(store.selectedRequest?.status).toBe("pending");
    expect(store.questionDraft(store.selectedRequest!)).toEqual(draft);
    child.kill("SIGCONT");
    await vi.waitFor(() => expect(store.connection.status).toBe("connected"), { timeout: 12_000 });
    expect(store.syncing).toBe(false);
    expect(store.selectedRequest?.status).toBe("pending");
    console.info("SIGSTOP detected within 48s; SIGCONT restored compatible pending state and draft.");
  } finally {
    stop?.();
    vi.unstubAllGlobals();
    socket?.terminate();
    if (child.exitCode === null && child.signalCode === null) {
      const exited = once(child, "exit");
      child.kill("SIGCONT");
      child.kill("SIGTERM");
      const escalation = setTimeout(() => child.kill("SIGKILL"), 3_000);
      await exited;
      clearTimeout(escalation);
    }
    expect(() => process.kill(child.pid!, 0)).toThrow();
    await rm(stateDir, { recursive: true, force: true });
  }
}, 95_000);
