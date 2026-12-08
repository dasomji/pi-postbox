// postbox:reads-repository
import Database from "better-sqlite3";
import { type ExtensionClientMessage, type ExtensionServerMessage, PROTOCOL_VERSION } from "@pi-postbox/protocol";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { existsSync } from "node:fs";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { createConnection, type Socket } from "node:net";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import WebSocket from "ws";
import { createPostboxApp } from "../src/app.js";
import { createRuntimeBuildId } from "../src/runtimeIdentity.js";
import { SessionStore } from "../src/services/sessionStore.js";

const cleanups: Array<() => void | Promise<unknown>> = [];
afterEach(async () => {
  for (const cleanup of cleanups.splice(0).reverse()) await cleanup();
  vi.restoreAllMocks();
});

async function within<T>(operation: Promise<T>, timeoutMs: number, label: string): Promise<T> {
  let timer: NodeJS.Timeout | undefined;
  try {
    return await Promise.race([operation, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`Timed out: ${label}`)), timeoutMs);
    })]);
  } finally {
    clearTimeout(timer);
  }
}

async function temporaryProfile(): Promise<string> {
  const root = await mkdtemp(join(tmpdir(), "postbox-shutdown-"));
  cleanups.push(() => rm(root, { recursive: true, force: true }));
  return root;
}

async function openStream(url: string): Promise<{ ended: Promise<void> }> {
  const controller = new AbortController();
  cleanups.push(() => controller.abort());
  const response = await within(fetch(url, { signal: controller.signal }), 5_000, "SSE connection");
  expect(response.status).toBe(200);
  expect(response.headers.get("content-type")).toContain("text/event-stream");
  const reader = response.body!.getReader();
  expect((await within(reader.read(), 5_000, "initial SSE frame")).done).toBe(false);
  const ended = (async () => { while (!(await reader.read()).done) { /* drain frames until clean EOF */ } })();
  return { ended };
}

function send(socket: WebSocket, message: ExtensionClientMessage): Promise<ExtensionServerMessage> {
  const response = within(once(socket, "message"), 5_000, message.type);
  socket.send(JSON.stringify(message));
  return response.then(([raw]) => JSON.parse(raw.toString()));
}

async function openSilentExtension(url: string): Promise<Socket> {
  const address = new URL(url);
  const peer = createConnection({ host: address.hostname, port: Number(address.port) });
  cleanups.push(() => peer.destroy());
  await within(once(peer, "connect"), 5_000, "raw extension connection");
  const upgraded = new Promise<string>((resolve, reject) => {
    let response = "";
    const onData = (chunk: Buffer) => {
      response += chunk.toString("latin1");
      if (!response.includes("\r\n\r\n")) return;
      peer.off("data", onData);
      resolve(response);
    };
    peer.on("data", onData);
    peer.once("error", reject);
  });
  peer.write([
    "GET /api/extension/ws HTTP/1.1", `Host: ${address.host}`,
    "Connection: Upgrade", "Upgrade: websocket", "Sec-WebSocket-Version: 13",
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==", "", ""
  ].join("\r\n"));
  expect(await within(upgraded, 5_000, "raw extension upgrade")).toMatch(/^HTTP\/1\.1 101 /);
  // Consume bytes but never send a WebSocket close-frame reply, as with a lost
  // or sleeping remote peer. A normal ws client would reply automatically.
  peer.resume();
  return peer;
}

describe("server shutdown with live clients", () => {
  it("closes promptly when a raw upgraded extension peer never answers the close frame", async () => {
    const root = await temporaryProfile();
    const app = await createPostboxApp({ databasePath: join(root, "postbox.sqlite") });
    cleanups.push(() => app.close());
    const url = await app.listen({ host: "127.0.0.1", port: 0 });
    const peer = await openSilentExtension(url);
    const peerClosed = once(peer, "close");
    await within(Promise.all([app.close(), peerClosed]), 2_000, "silent extension shutdown");
    expect(app.websocketServer.clients.size).toBe(0);
    expect(existsSync(join(root, "postbox.sqlite-wal"))).toBe(false);
  });

  it("drains state/Chat SSE, pending Chat HTTP and extension waits before closing SQLite", async () => {
    const root = await temporaryProfile();
    const databasePath = join(root, "postbox.sqlite");
    const closeDatabase = vi.spyOn(Database.prototype, "close");
    const app = await createPostboxApp({ databasePath, chatCommandTimeoutMs: 60_000 });
    cleanups.push(() => app.close());
    cleanups.push(() => app.server.closeAllConnections());
    const url = await app.listen({ host: "127.0.0.1", port: 0 });
    const socket = new WebSocket(url.replace("http:", "ws:") + "/api/extension/ws");
    cleanups.push(() => socket.terminate());
    await within(once(socket, "open"), 5_000, "extension connection");
    expect(await send(socket, {
      type: "session.register", requestId: "register-shutdown", payload: {
        machine: { machineId: "shutdown-machine", hostname: "fixture" },
        project: { projectId: "shutdown-project", name: "Fixture", cwd: root },
        session: { sessionId: "shutdown-session", cwd: root, semanticState: "working",
          owner: { harness: "pi", ownerId: "shutdown-owner" } }
      }
    })).toMatchObject({ type: "registered" });
    expect(await send(socket, {
      type: "ask.create", requestId: "create-shutdown", payload: {
        requestId: "shutdown-question", sessionId: "shutdown-session", mode: "single",
        question: { prompt: "Keep this Question after restart?", ambiguity: "Whether it survives server shutdown." },
        options: [{ value: "yes", label: "Yes" }]
      }
    })).toMatchObject({ type: "ask.created" });
    const { ended: stateEnded } = await openStream(`${url}/api/state/events`);
    const { ended: chatEnded } = await openStream(`${url}/api/requests/shutdown-question/chat/events`);
    // Keep an HTTP command pending at shutdown, rather than waiting its 60s timeout.
    const chatCommand = within(once(socket, "message"), 5_000, "Chat activation command");
    const pendingChat = fetch(`${url}/api/requests/shutdown-question/chat`, { method: "POST" });
    expect(JSON.parse((await chatCommand)[0].toString()).type).toBe("chat.activate");
    socket.send(JSON.stringify({ type: "postbox.wait", requestId: "wait-shutdown", payload: { sessionId: "shutdown-session" } } satisfies ExtensionClientMessage));
    // A round trip after wait begins proves the handler has installed its wait.
    expect(await send(socket, { type: "heartbeat", requestId: "heartbeat-shutdown", payload: { sessionId: "shutdown-session" } })).toMatchObject({ type: "ack" });
    const extensionEnded = once(socket, "close");
    await Promise.all([
      within(app.close(), 3_000, "app.close with live clients"),
      within(stateEnded, 3_000, "state SSE EOF"),
      within(chatEnded, 3_000, "Chat SSE EOF"),
      within(extensionEnded, 3_000, "extension close")
    ]);
    const chatResponse = await pendingChat;
    expect(chatResponse.status).toBe(503);
    expect(await chatResponse.json()).toMatchObject({ status: "unavailable", error: { code: "extension_offline" } });
    expect(closeDatabase).toHaveBeenCalledOnce();
    expect(closeDatabase.mock.contexts[0].open).toBe(false);
    expect(existsSync(`${databasePath}-wal`)).toBe(false);
    expect(existsSync(`${databasePath}-shm`)).toBe(false);
    const reopened = new Database(databasePath);
    try {
      expect(reopened.prepare("SELECT status FROM questions WHERE question_id = ?").get("shutdown-question")).toEqual({ status: "pending" });
      const session = reopened.prepare("SELECT disconnected_at, shutdown_at FROM sessions WHERE session_id = ?").get("shutdown-session") as { disconnected_at: string | null; shutdown_at: string | null };
      expect(session.disconnected_at).toEqual(expect.any(String));
      expect(Number.isFinite(Date.parse(session.disconnected_at!))).toBe(true);
      expect(session.shutdown_at).toBeNull();
      const restoredSessions = new SessionStore(reopened, Date.now, { staleAfterMs: 30_000, offlineAfterMs: 120_000 });
      expect(restoredSessions.hasOfflineLease({ harness: "pi", ownerId: "shutdown-owner" })).toBe(true);
      restoredSessions.close();
    } finally {
      reopened.close();
    }
  });

  it.each(["SIGTERM", "SIGINT", "admin"] as const)("built serve exits cleanly on %s with SSE and a silent upgraded peer", async (trigger) => {
    const root = await temporaryProfile();
    const databasePath = join(root, "postbox.sqlite");
    const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("PI_POSTBOX_")));
    const child = spawn(process.execPath, [resolve("packages/server/dist/cli.js"), "serve",
      "--profile", "development:0123456789abcdef", "--profile-state-dir", root,
      "--database", databasePath, "--host", "127.0.0.1", "--port", "0", "--no-tailscale"
    ], { env: { ...env, HOME: root, XDG_CONFIG_HOME: join(root, "config"), XDG_STATE_HOME: join(root, "state") }, stdio: ["ignore", "pipe", "pipe"] });
    const exited = new Promise<{ code: number | null; signal: NodeJS.Signals | null }>((resolve, reject) => {
      child.once("exit", (code, signal) => resolve({ code, signal }));
      child.once("error", reject);
    });
    cleanups.push(async () => {
      if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
      await within(exited, 3_000, "fixture process cleanup");
    });
    let output = "";
    child.stderr.on("data", (data) => { output += data.toString(); });
    const ready = new Promise<string>((resolve, reject) => {
      child.stdout.on("data", (data) => {
        output += data.toString();
        const address = output.match(/pi-postbox-server listening on (http:\/\/[^\s]+)/)?.[1];
        if (address) resolve(address);
      });
      void exited.then((result) => reject(new Error(`Server exited before ready: ${JSON.stringify(result)}\n${output}`)), reject);
    });
    const url = await within(ready, 10_000, "built server startup");
    const { version } = JSON.parse(await readFile(resolve("packages/server/package.json"), "utf8"));
    const health = await (await fetch(`${url}/healthz`)).json();
    expect(health).toMatchObject({ version, protocolVersion: PROTOCOL_VERSION,
      buildId: createRuntimeBuildId(version, resolve("packages/server/dist")),
      profile: { kind: "development", id: "development:0123456789abcdef" },
      instance: { buildId: health.buildId, url: `${url}/` } });
    const { ended: streamEnded } = await openStream(`${url}/api/state/events`);
    const silentPeer = await openSilentExtension(url);
    const peerClosed = once(silentPeer, "close");
    if (trigger === "admin") {
      expect((await fetch(`${url}/admin/shutdown`, { method: "POST" })).status).toBe(202);
    } else {
      expect(child.kill(trigger)).toBe(true);
    }
    const [result] = await within(Promise.all([exited, streamEnded, peerClosed]), 4_000, `built server ${trigger}\n${output}`);
    expect(result, output).toEqual({ code: 0, signal: null });
    expect(existsSync(join(root, "active-local", "server.json"))).toBe(false);
    expect(existsSync(`${databasePath}-wal`)).toBe(false);
    expect(existsSync(`${databasePath}-shm`)).toBe(false);
  }, 20_000);
});
