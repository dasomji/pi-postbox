// postbox:reads-fixtures-only -- open() connects the test SSE client to its isolated server; no repository files are read.
import { StateSnapshotSchema, type ExtensionClientMessage, type StateSnapshot } from "@pi-postbox/protocol";
import type { FastifyInstance } from "fastify";
import WebSocket from "ws";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createPostboxApp } from "../src/app.js";

const apps: Array<{ close: () => Promise<void> }> = [];
const sockets: WebSocket[] = [];
const sseClients: SseClient[] = [];

afterEach(async () => {
  for (const client of sseClients.splice(0)) client.close();
  for (const socket of sockets.splice(0)) {
    if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) socket.close();
  }
  await Promise.all(apps.splice(0).map((app) => app.close()));
});

function listenerPort(app: FastifyInstance): number {
  const address = app.server.address();
  if (!address || typeof address === "string") throw new Error("Expected TCP listener");
  return address.port;
}

function registrationMessage(): ExtensionClientMessage {
  return {
    type: "session.register",
    requestId: "register-1",
    payload: {
      machine: { machineId: "machine-1", hostname: "workstation" },
      project: { projectId: "project-1", name: "pi-postbox", cwd: "/repo", branch: "main" },
      session: {
        sessionId: "session-1",
        title: "Reactive answer loop",
        cwd: "/repo",
        branch: "main",
        semanticState: "working",
        owner: { harness: "pi", ownerId: "11111111-1111-4111-8111-111111111111" },
        agentSessionPath: "/repo/session.jsonl",
        leafId: "leaf-1"
      }
    }
  };
}

async function connectAndRegister(port: number): Promise<WebSocket> {
  const socket = new WebSocket(`ws://127.0.0.1:${port}/api/extension/ws`);
  sockets.push(socket);

  await new Promise<void>((resolve, reject) => {
    socket.once("open", resolve);
    socket.once("error", reject);
  });

  const registered = nextMessage(socket);
  socket.send(JSON.stringify(registrationMessage()));
  await expect(registered).resolves.toMatchObject({ type: "registered" });
  return socket;
}

function nextMessage(socket: WebSocket): Promise<unknown> {
  return new Promise((resolve, reject) => {
    socket.once("message", (raw) => resolve(JSON.parse(raw.toString())));
    socket.once("error", reject);
  });
}

async function openSseClient(port: number): Promise<SseClient> {
  const client = new SseClient(`http://127.0.0.1:${port}/api/state/events`);
  await client.open();
  sseClients.push(client);
  return client;
}

class SseClient {
  private readonly controller = new AbortController();
  private reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  private buffer = "";
  private readonly decoder = new TextDecoder();

  constructor(private readonly url: string) {}

  async open(): Promise<void> {
    const response = await fetch(this.url, { signal: this.controller.signal });
    expect(response.status).toBe(200);
    expect(response.headers.get("content-type")).toContain("text/event-stream");
    if (!response.body) throw new Error("Expected SSE response body");
    this.reader = response.body.getReader();
  }

  async nextStateMatching(predicate: (snapshot: StateSnapshot) => boolean, timeoutMs = 1_500): Promise<StateSnapshot> {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const snapshot = await this.nextState(deadline - Date.now());
      if (predicate(snapshot)) return snapshot;
    }
    throw new Error("Timed out waiting for matching SSE state snapshot");
  }

  close(): void {
    this.controller.abort();
    void this.reader?.cancel().catch(() => undefined);
  }

  private async nextState(timeoutMs: number): Promise<StateSnapshot> {
    while (true) {
      const parsed = this.shiftParsedStateEvent();
      if (parsed) return parsed;

      if (!this.reader) throw new Error("SSE client is not open");
      const read = await Promise.race([
        this.reader.read(),
        new Promise<ReadableStreamReadResult<Uint8Array>>((_, reject) =>
          setTimeout(() => reject(new Error("Timed out waiting for SSE data")), Math.max(timeoutMs, 1))
        )
      ]);
      if (read.done) throw new Error("SSE stream closed");
      this.buffer += this.decoder.decode(read.value, { stream: true });
    }
  }

  private shiftParsedStateEvent(): StateSnapshot | undefined {
    const boundary = this.buffer.indexOf("\n\n");
    if (boundary === -1) return undefined;

    const rawEvent = this.buffer.slice(0, boundary);
    this.buffer = this.buffer.slice(boundary + 2);

    const lines = rawEvent.split("\n");
    const eventName = lines.find((line) => line.startsWith("event: "))?.slice("event: ".length);
    const data = lines
      .filter((line) => line.startsWith("data: "))
      .map((line) => line.slice("data: ".length))
      .join("\n");

    if (eventName !== "state" || !data) return this.shiftParsedStateEvent();
    return StateSnapshotSchema.parse(JSON.parse(data));
  }
}

describe("browser state SSE reactivity", () => {
  it("sends named heartbeat events every 15 seconds on an otherwise quiet stream", async () => {
    const app = await createPostboxApp({ databasePath: ":memory:", now: () => 5_000 });
    apps.push(app);
    await app.listen({ host: "127.0.0.1", port: 0 });
    // Keep networking and deadlines real; advance only the server heartbeat interval.
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const controller = new AbortController();
    let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
    try {
      const response = await fetch(`http://127.0.0.1:${listenerPort(app)}/api/state/events`, { signal: controller.signal });
      reader = response.body!.getReader();
      const decoder = new TextDecoder();
      expect(decoder.decode((await reader.read()).value)).toContain("event: state\n");
      for (let count = 0; count < 2; count++) {
        let arrived = false;
        const frame = reader.read().then((chunk) => { arrived = true; return decoder.decode(chunk.value); });
        await vi.advanceTimersByTimeAsync(14_999);
        expect(arrived).toBe(false);
        await vi.advanceTimersByTimeAsync(1);
        expect(await frame).toBe(`event: heartbeat\ndata: ${JSON.stringify({ protocolVersion: response.headers.get("X-Postbox-Protocol-Version") })}\n\n`);
      }
    } finally {
      controller.abort();
      await reader?.cancel().catch(() => undefined);
      // Let the close callback dispose its interval using the same clock that created it.
      await new Promise((resolve) => setTimeout(resolve, 0));
      vi.useRealTimers();
    }
  });

  it("broadcasts a durable Chat-proposed option without resolving or selecting the Question", async () => {
    const app = await createPostboxApp({ databasePath: ":memory:", now: () => 5_000 });
    apps.push(app);
    await app.listen({ host: "127.0.0.1", port: 0 });
    const port = listenerPort(app);
    const client = await openSseClient(port);
    await client.nextStateMatching((snapshot) => snapshot.sessions.length === 0);
    const socket = await connectAndRegister(port);
    await client.nextStateMatching((snapshot) => snapshot.sessions.some((session) => session.sessionId === "session-1"));

    const created = nextMessage(socket);
    socket.send(JSON.stringify({
      type: "ask.create",
      requestId: "wire-proposal-ask",
      payload: {
        requestId: "ask-proposal-sse",
        sessionId: "session-1",
        mode: "single",
        question: { prompt: "Which rollout?", ambiguity: "Test ambiguity." },
        options: [{ value: "ship", label: "Ship now" }],

      }
    } satisfies ExtensionClientMessage));
    await created;
    await client.nextStateMatching((snapshot) => snapshot.requests.some((request) => request.requestId === "ask-proposal-sse"));

    const activation = app.inject({ method: "POST", url: "/api/requests/ask-proposal-sse/chat" });
    const activationCommand = await nextMessage(socket) as { type: string; requestId: string };
    expect(activationCommand.type).toBe("chat.activate");
    socket.send(JSON.stringify({
      type: "chat.ready",
      requestId: activationCommand.requestId,
      payload: {
        requestId: "ask-proposal-sse",
        state: "ready",
        forkKind: "fresh",
        model: { id: "test/model", source: "postbox-settings" },
        sequence: 0,
        messages: [],
        tools: []
      }
    } satisfies ExtensionClientMessage));
    expect((await activation).statusCode).toBe(200);

    const appendedState = client.nextStateMatching((snapshot) =>
      snapshot.requests.some((request) => request.requestId === "ask-proposal-sse"
        && request.options.some((option) => option.provenance === "chat"))
    );
    const result = nextMessage(socket);
    socket.send(JSON.stringify({
      type: "chat.propose-answer",
      requestId: "proposal-sse-command",
      payload: { requestId: "ask-proposal-sse", proposal: { label: "Stage first" } }
    } satisfies ExtensionClientMessage));
    await expect(result).resolves.toMatchObject({
      type: "chat.propose-answer.result",
      requestId: "proposal-sse-command",
      payload: { requestId: "ask-proposal-sse", result: { status: "appended" } }
    });
    await expect(appendedState).resolves.toMatchObject({
      requests: [expect.objectContaining({
        requestId: "ask-proposal-sse",
        status: "pending",
        options: [
          { value: "ship", label: "Ship now" },
          expect.objectContaining({ label: "Stage first", provenance: "chat" })
        ]
      })]
    });
  });

  it("broadcasts pending and resolved request state to two clients while first answer wins", async () => {
    const app = await createPostboxApp({ databasePath: ":memory:", now: () => 5_000 });
    apps.push(app);
    await app.listen({ host: "127.0.0.1", port: 0 });
    const port = listenerPort(app);

    const clientA = await openSseClient(port);
    const clientB = await openSseClient(port);

    await expect(clientA.nextStateMatching((snapshot) => snapshot.sessions.length === 0)).resolves.toMatchObject({ requests: [] });
    await expect(clientB.nextStateMatching((snapshot) => snapshot.sessions.length === 0)).resolves.toMatchObject({ requests: [] });

    const socket = await connectAndRegister(port);
    await expect(clientA.nextStateMatching((snapshot) => snapshot.sessions.some((session) => session.sessionId === "session-1"))).resolves.toMatchObject({
      sessions: [expect.objectContaining({ sessionId: "session-1", presence: "live" })]
    });
    await expect(clientB.nextStateMatching((snapshot) => snapshot.sessions.some((session) => session.sessionId === "session-1"))).resolves.toMatchObject({
      sessions: [expect.objectContaining({ sessionId: "session-1", presence: "live" })]
    });

    const created = nextMessage(socket);
    socket.send(
      JSON.stringify({
        type: "ask.create",
        requestId: "wire-reactive-ask",
        payload: {
          requestId: "ask-reactive",
          sessionId: "session-1",
          mode: "single",
          question: { prompt: "Which client wins?", ambiguity: "Test ambiguity." },
          options: [
            { value: "first", label: "First browser" },
            { value: "second", label: "Second browser" }
          ],

        }
      } satisfies ExtensionClientMessage)
    );
    await expect(created).resolves.toMatchObject({ type: "ask.created", payload: { requestId: "ask-reactive" } });

    const pendingA = await clientA.nextStateMatching((snapshot) =>
      snapshot.requests.some((request) => request.requestId === "ask-reactive" && request.status === "pending")
    );
    const pendingB = await clientB.nextStateMatching((snapshot) =>
      snapshot.requests.some((request) => request.requestId === "ask-reactive" && request.status === "pending")
    );
    expect(pendingA.requests[0]).toMatchObject({ requestId: "ask-reactive", status: "pending" });
    expect(pendingB.requests[0]).toMatchObject({ requestId: "ask-reactive", status: "pending" });

    const resolvedA = clientA.nextStateMatching((snapshot) => snapshot.requests.length === 0);
    const resolvedB = clientB.nextStateMatching((snapshot) => snapshot.requests.length === 0);
    const answerResponse = await app.inject({
      method: "POST",
      url: "/api/requests/ask-reactive/answer",
      payload: { expectedRevision: 1, selectedValues: ["first"], note: "Client A got there first" }
    });
    expect(answerResponse.statusCode).toBe(200);

    await expect(resolvedA).resolves.toMatchObject({ requests: [] });
    await expect(resolvedB).resolves.toMatchObject({ requests: [] });

    const lateAnswerResponse = await app.inject({
      method: "POST",
      url: "/api/requests/ask-reactive/answer",
      payload: { expectedRevision: 1, selectedValues: ["second"], note: "Too late" }
    });
    expect(lateAnswerResponse.statusCode).toBe(409);
    expect(lateAnswerResponse.json()).toMatchObject({ error: "request_already_resolved" });

    const lateCancelResponse = await app.inject({
      method: "POST",
      url: "/api/requests/ask-reactive/cancel",
      payload: { note: "Also too late" }
    });
    expect(lateCancelResponse.statusCode).toBe(409);
    expect(lateCancelResponse.json()).toMatchObject({ error: "request_already_resolved" });
  });
});
