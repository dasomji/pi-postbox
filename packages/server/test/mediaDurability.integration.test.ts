// postbox:reads-repository
// Runs/fingerprints fresh built output and checks source/build mtimes.
import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { mkdtemp, readdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import WebSocket from "ws";
import sharp from "sharp";
import { afterEach, describe, expect, it } from "vitest";
import { createRuntimeBuildId } from "../src/runtimeIdentity.js";
import { HealthResponseSchema, IMAGE_LIMITS, PROTOCOL_VERSION, type QuestionImage } from "../../protocol/src/index.js";

const cleanups: Array<() => Promise<unknown>> = [];
afterEach(async () => {
  const failures = [];
  for (const cleanup of cleanups.splice(0).reverse()) {
    try { await cleanup(); } catch (error) { failures.push(error); }
  }
  if (failures.length) throw new AggregateError(failures, "Media fixture teardown failed");
});
async function within<T>(promise: Promise<T>, label: string): Promise<T> {
  let timer: NodeJS.Timeout | undefined;
  try {
    return await Promise.race([promise, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(new Error(`Timed out: ${label}`)), 10_000);
    })]);
  } finally { clearTimeout(timer); }
}
// Queue receipts so a child event can never race installation of its waiter.
function inbox() {
  const queued: any[] = [];
  const waiters: Array<{ predicate: (value: any) => boolean; resolve: (value: any) => void }> = [];
  return {
    push(value: any) {
      const index = waiters.findIndex(waiter => waiter.predicate(value));
      if (index >= 0) waiters.splice(index, 1)[0]!.resolve(value);
      else queued.push(value);
    },
    take(predicate: (value: any) => boolean): Promise<any> {
      const index = queued.findIndex(predicate);
      if (index >= 0) return Promise.resolve(queued.splice(index, 1)[0]);
      return new Promise(resolve => waiters.push({ predicate, resolve }));
    }
  };
}
async function newestMtime(path: string): Promise<number> {
  const info = await stat(path);
  if (!info.isDirectory()) return info.mtimeMs;
  return Math.max(info.mtimeMs, ...await Promise.all((await readdir(path)).map(name => newestMtime(join(path, name)))));
}
async function fixture() {
  const root = await mkdtemp(join(tmpdir(), "postbox-media-durability-"));
  cleanups.push(async () => {
    await rm(root, { recursive: true, force: true });
    await expect(stat(root)).rejects.toMatchObject({ code: "ENOENT" });
  });
  return root;
}
async function start(root: string, clock = Date.now()) {
  const receipts = inbox();
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("PI_POSTBOX_") && !key.startsWith("POSTBOX_")));
  const child = spawn(process.execPath, [resolve("packages/server/test/fixtures/mediaDurabilityServer.mjs"), root, String(clock)], {
    env: { ...env, HOME: root, XDG_CONFIG_HOME: join(root, "config"), XDG_STATE_HOME: join(root, "state"), PI_POSTBOX_TAILSCALE: "off" },
    stdio: ["ignore", "pipe", "pipe", "ipc"]
  });
  const exited = new Promise((resolve, reject) => {
    child.once("exit", (code, signal) => resolve({ code, signal }));
    child.once("error", reject);
  });
  cleanups.push(async () => {
    if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    await within(exited, "child teardown");
    expect(() => process.kill(child.pid!, 0)).toThrow();
  });
  let output = "";
  let pendingLines = "";
  child.stderr!.on("data", data => { output += data.toString(); });
  child.stdout!.on("data", data => {
    output += data.toString();
    pendingLines += data.toString();
    const lines = pendingLines.split("\n");
    pendingLines = lines.pop()!;
    for (const line of lines) {
      if (line.startsWith("MEDIA_BARRIER ")) receipts.push({ type: "barrier", ...JSON.parse(line.slice(14)) });
      else if (line.startsWith("{")) {
        const value = JSON.parse(line);
        if (value.code === "image_storage_unavailable") receipts.push({ type: "diagnostic", value });
      }
    }
  });
  child.on("message", value => receipts.push(value));
  async function take(type: string) {
    return within(Promise.race([
      receipts.take(value => value.type === type),
      exited.then(result => { throw new Error(`Child exited: ${JSON.stringify(result)}\n${output}`); })
    ]), type);
  }
  const ready = await take("ready");
  expect(ready.pid).toBe(child.pid);
  expect([32187, 45795]).not.toContain(Number(new URL(ready.url).port));
  const { version } = JSON.parse(await readFile(resolve("packages/server/package.json"), "utf8"));
  const buildId = createRuntimeBuildId(version, resolve("packages/server/dist"));
  const newest = Math.max(...await Promise.all([
    "packages/server/src", "packages/server/dist", "packages/protocol/dist"
  ].map(newestMtime)));
  expect(ready.startedAt).toBeGreaterThan(newest);
  const health = HealthResponseSchema.parse(await (await fetch(`${ready.url}/healthz`)).json());
  expect(health).toMatchObject({ version, buildId, protocolVersion: PROTOCOL_VERSION,
    profile: { kind: "development", id: "development:0000000000000028" }, instance: { url: ready.url, buildId } });
  process.stdout.write("MEDIA_RUNTIME " + JSON.stringify({ ...ready, health, newestSourceBuildMtime: newest, state: root }) + "\n");
  return {
    ...ready, health, take,
    async control(command: string, payload: object = {}) {
      const id = randomUUID();
      const response = receipts.take(value => value.type === "ack" && value.id === id);
      child.send({ command, id, ...payload });
      await within(response, command);
    },
    async kill() {
      child.kill("SIGKILL");
      expect(await within(exited, "SIGKILL"), output).toEqual({ code: null, signal: "SIGKILL" });
    }
  };
}
type Server = Awaited<ReturnType<typeof start>>;
const owner = { harness: "pi", ownerId: "12345678-1234-4123-8123-123456789abc" };
async function connect(server: Server, root: string) {
  const socket = new WebSocket(server.url.replace("http:", "ws:") + "/api/extension/ws");
  cleanups.push(async () => { socket.terminate(); });
  await within(new Promise<void>((resolve, reject) => { socket.once("open", resolve); socket.once("error", reject); }), "WebSocket open");
  async function query(type: string, payload: object): Promise<any> {
    const requestId = randomUUID();
    let listener: (data: WebSocket.RawData) => void;
    let onClose: () => void;
    try {
      const response = new Promise<any>((resolve, reject) => {
        listener = data => {
          const value = JSON.parse(data.toString());
          if (value.requestId !== requestId) return;
          if (value.type === "error") reject(Object.assign(new Error(value.error.message), value.error));
          else resolve(value.payload);
        };
        onClose = () => reject(new Error("WebSocket closed"));
        socket.on("message", listener);
        socket.once("close", onClose);
      });
      socket.send(JSON.stringify({ type, requestId, payload }));
      return await within(response, type);
    } finally { socket.off("message", listener!); socket.off("close", onClose!); }
  }
  const registered = await query("session.register", {
    machine: { machineId: "durability-machine", hostname: "test" },
    project: { projectId: "durability-project", name: "Durability", cwd: root },
    session: { sessionId: "durability-session", cwd: root, semanticState: "idle", owner }
  });
  return {
    query,
    async stage(bytes: Buffer) {
      const response = await fetch(`${server.url}/api/images/stage`, { method: "POST", body: bytes,
        headers: { "content-type": "image/png", "x-postbox-session": "durability-session",
          "x-postbox-upload-token": registered.imageUploadToken, "x-postbox-media-instance": server.health.mediaInstanceId!,
          "x-postbox-protocol-version": PROTOCOL_VERSION } });
      expect(response.status).toBe(200);
      const { uploadId } = await response.json() as { uploadId: string };
      return { uploadId };
    },
    create(requestId: string, images: object[]) {
      return query("ask.create", { requestId, sessionId: "durability-session", mode: "single",
        question: { prompt: "Private design prompt", ambiguity: "Private ambiguity" },
        options: [{ value: "yes", label: "Yes" }], images });
    },
    revise(questionId: string, expectedRevision: number, images?: object[]) {
      return query("question.update", { sessionId: "durability-session", questionId,
        update: { action: "revise", expectedRevision, expectedOwnerRevision: 1,
          question: { prompt: "Private revised prompt", ambiguity: "Private ambiguity" },
          ...(images === undefined ? {} : { images }) } });
    },
    async full(questionId: string) {
      return (await query("questions.get", { questionIds: [questionId], view: "full" }))[0];
    },
    history(questionId: string) { return query("question.history.get", { questionId, view: "full" }); }
  };
}
const png = (color: string) => sharp({ create: { width: 16, height: 8, channels: 3, background: color } }).png().toBuffer();
async function sweep(server: Server) {
  const response = await fetch(`${server.url}/api/requests`);
  expect(response.status).toBe(200);
  return response.json();
}
async function media(server: Server, image: QuestionImage, expectedBytes?: Buffer) {
  const response = await fetch(`${server.url}/media/images/${image.imageId}`);
  expect(response.status).toBe(200);
  expect(response.headers.get("content-type")).toBe(image.mediaType);
  expect(response.headers.get("content-length")).toBe(String(image.byteSize));
  expect(response.headers.get("content-disposition")).toBe("inline");
  expect(response.headers.get("x-content-type-options")).toBe("nosniff");
  expect(response.headers.get("cache-control")).toBe("private, max-age=31536000, immutable");
  expect(response.headers.get("etag")).toBe(`"${image.imageId}"`);
  const bytes = Buffer.from(await response.arrayBuffer());
  if (expectedBytes) expect(bytes).toEqual(expectedBytes);
  for (const tag of [`"${image.imageId}"`, `"other", W/"${image.imageId}"`, "*"]) {
    const conditional = await fetch(`${server.url}/media/images/${image.imageId}`, { headers: { "if-none-match": tag } });
    expect(conditional.status).toBe(304);
    expect(conditional.headers.get("etag")).toBe(response.headers.get("etag"));
    expect(conditional.headers.get("cache-control")).toBe(response.headers.get("cache-control"));
    expect(await conditional.text()).toBe("");
  }
  const miss = await fetch(`${server.url}/media/images/${image.imageId}`, { headers: { "if-none-match": '"other"' } });
  expect(miss.status).toBe(200);
  expect(Buffer.from(await miss.arrayBuffer())).toEqual(bytes);
  return bytes;
}
async function retained(client: Awaited<ReturnType<typeof connect>>, server: Server) {
  const red = await png("red"), blue = await png("blue");
  const a = { ...await client.stage(red), alt: "Private red alt", caption: "Private caption" };
  await client.create("gallery", [a, a]);
  await client.revise("gallery", 1); // omit preserves
  const b = { ...await client.stage(blue), alt: "Private blue alt" };
  await client.revise("gallery", 2, [b, { ...await client.stage(red), alt: a.alt }]);
  await client.revise("gallery", 3, []);
  await client.create("current", [{ ...await client.stage(blue), alt: b.alt }]);
  const history = await client.history("gallery");
  expect(history.revisions.map((revision: any) => revision.images.length)).toEqual([2, 2, 2, 0]);
  expect(history.revisions[0].images[0].imageId).toBe(history.revisions[0].images[1].imageId);
  const images = new Map<string, { image: QuestionImage; bytes: Buffer }>();
  for (const revision of history.revisions) for (const image of revision.images) {
    images.set(image.imageId, { image, bytes: await media(server, image) });
  }
  return { history, current: await client.full("current"), images };
}
async function assertRetained(client: Awaited<ReturnType<typeof connect>>, server: Server, before: Awaited<ReturnType<typeof retained>>) {
  expect(await client.history("gallery")).toEqual(before.history);
  expect((await client.full("gallery")).images).toEqual([]);
  expect((await client.full("current")).images).toEqual(before.current.images);
  for (const { image, bytes } of before.images.values()) await media(server, image, bytes);
}

describe("media durability at the built server process boundary", () => {
  it("keeps every immutable gallery, ID, bytes and cache validators across SIGKILL on the same state directory", async () => {
    const root = await fixture(), server = await start(root), client = await connect(server, root);
    const before = await retained(client, server);
    const oldClaim = { ...await client.stage(await png("green")), alt: "Old claim" };
    await server.kill();
    const restarted = await start(root), reconnected = await connect(restarted, root);
    expect(restarted.pid).not.toBe(server.pid);
    expect(restarted.health.buildId).toBe(server.health.buildId);
    expect(restarted.health.instance!.instanceId).not.toBe(server.health.instance!.instanceId);
    expect(restarted.health.mediaInstanceId).not.toBe(server.health.mediaInstanceId);
    await expect(reconnected.create("old-instance", [oldClaim])).rejects.toMatchObject({ code: "image_target_changed" });
    await restarted.control("clock", { value: Date.now() + IMAGE_LIMITS.stagingMs + 1 });
    await sweep(restarted); await sweep(restarted);
    await assertRetained(reconnected, restarted, before);
    expect(await reconnected.create("gallery", [oldClaim])).toMatchObject({ disposition: "idempotent", revision: 4 });
  }, 30_000);

  it.each(["partial-write", "before-rename", "after-rename"])("reclaims an interrupted %s without publishing partial media or damaging retained galleries", async point => {
    const root = await fixture(), server = await start(root), client = await connect(server, root);
    const before = await retained(client, server);
    await server.control("arm", { point });
    const staging = client.stage(await png("green")).then(() => ({ failed: false }), () => ({ failed: true }));
    const barrier = await server.take("barrier");
    expect(barrier.point).toBe(point);
    const orphanPath = point === "after-rename" ? barrier.destination : barrier.temporary;
    const orphan = await readFile(orphanPath);
    expect(orphan.length).toBeGreaterThan(0);
    if (point === "partial-write") await expect(sharp(orphan).toBuffer()).rejects.toThrow();
    await server.kill();
    expect(await staging).toEqual({ failed: true });
    const restarted = await start(root), reconnected = await connect(restarted, root);
    await sweep(restarted); // fresh orphans have a grace period
    expect(await readFile(orphanPath)).toEqual(orphan);
    const hidden = await fetch(`${restarted.url}/media/images/${orphanPath.split("/").at(-1)}`);
    expect(hidden.status).toBe(404);
    await hidden.arrayBuffer();
    await restarted.control("clock", { value: (await stat(orphanPath)).mtimeMs + IMAGE_LIMITS.stagingMs + 1 });
    await sweep(restarted); await sweep(restarted);
    await expect(stat(orphanPath)).rejects.toMatchObject({ code: "ENOENT" });
    await assertRetained(reconnected, restarted, before);
    await reconnected.create("retry", [{ ...await reconnected.stage(await png("green")), alt: "Retried image" }]);
    await media(restarted, (await reconnected.full("retry")).images[0]);
  }, 30_000);

  it("serializes commit/read/prune while decoding overlaps, protecting live claims and every reference at exact expiry", async () => {
    const root = await fixture(), clock = Date.now(), server = await start(root, clock), client = await connect(server, root);
    const before = await retained(client, server);
    const expired = { ...await client.stage(await png("green")), alt: "Expired" };
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs / 2 });
    const live = { ...await client.stage(await png("green")), alt: "Live duplicate" };
    const abandoned = { ...await client.stage(await png("yellow")), alt: "Abandoned" };
    expect((await fetch(`${server.url}/media/images/${live.uploadId}`)).status).toBe(404);
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs });
    await server.control("arm", { point: "decode" });
    const staging = client.stage(await png("red"));
    await server.take("decoding");
    // These requests are in flight together while native decode is suspended.
    // Read/commit/prune are synchronous IMMEDIATE transactions on the server;
    // overlap must serialize rather than remove a live claim/reference.
    await Promise.all([
      sweep(server), client.create("live", [live]),
      media(server, before.history.revisions[0].images[0]),
      expect(client.create("expired", [expired])).rejects.toMatchObject({ code: "image_claim_expired" })
    ]);
    expect(await client.full("expired")).toBeUndefined();
    await server.control("release");
    await client.create("in-flight", [{ ...await staging, alt: "Red duplicate" }]);
    expect((await client.full("in-flight")).images[0].imageId).toBe(before.history.revisions[0].images[0].imageId);
    const liveImage = (await client.full("live")).images[0];
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs * 2 });
    await Promise.all([sweep(server), media(server, liveImage), assertRetained(client, server, before)]);
    await sweep(server);
    expect(await readdir(join(root, "questions.sqlite.images"))).toHaveLength(3); // red, blue and committed green; yellow is reclaimed
    await expect(client.create("abandoned", [abandoned])).rejects.toMatchObject({ code: "image_claim_expired" });
    expect(await client.full("abandoned")).toBeUndefined();
  }, 30_000);

  it("reports same-size corruption opaquely with 503 even for matching validators, leaving JSON/history/Answer valid", async () => {
    const root = await fixture(), server = await start(root), client = await connect(server, root);
    const before = await retained(client, server);
    const image = before.current.images[0] as QuestionImage;
    const bytes = before.images.get(image.imageId)!.bytes;
    const digest = createHash("sha256").update(bytes).digest("hex");
    const path = join(root, "questions.sqlite.images", digest);
    const corrupt = Buffer.from(bytes); corrupt[corrupt.length - 1] ^= 0xff;
    await writeFile(path, corrupt);
    expect((await stat(path)).size).toBe(image.byteSize);
    for (const tag of [undefined, `"${image.imageId}"`, "*"]) {
      const response = await fetch(`${server.url}/media/images/${image.imageId}`, { headers: tag ? { "if-none-match": tag } : {} });
      expect(response.status).toBe(503);
      expect(response.headers.get("cache-control")).toBe("no-store");
      expect(response.headers.get("etag")).toBeNull();
      const body = await response.text();
      expect(body).toBe('{"error":"image_storage_unavailable"}');
      expect(Number(response.headers.get("content-length"))).toBeLessThan(128);
    }
    expect(await client.history("gallery")).toEqual(before.history);
    expect((await client.full("current")).images).toEqual(before.current.images);
    const state = await sweep(server);
    expect(state.requests.find((question: any) => question.requestId === "current").images).toEqual(before.current.images);
    const answer = await fetch(`${server.url}/api/requests/current/answer`, { method: "POST", headers: { "content-type": "application/json" },
      body: JSON.stringify({ expectedRevision: 1, selectedValues: ["yes"] }) });
    expect(answer.status).toBe(200);
    expect(await answer.json()).toMatchObject({ result: { status: "answered", selectedValues: ["yes"] } });
    // stdout is an actual operator logger, not an injected logger mock.
    const diagnostics = await Promise.all([server.take("diagnostic"), server.take("diagnostic"), server.take("diagnostic")]);
    expect(diagnostics).toHaveLength(3);
    for (const { value: diagnostic } of diagnostics) {
      expect(diagnostic).toMatchObject({ imageId: image.imageId, code: "image_storage_unavailable", msg: "Question media is missing or corrupt" });
      expect(Object.keys(diagnostic).sort()).toEqual(["code", "hostname", "imageId", "level", "msg", "pid", "time"]);
      expect(JSON.stringify(diagnostic).length).toBeLessThan(512);
      expect(JSON.stringify(diagnostic)).not.toMatch(/Private|questions.sqlite|sha256|\.png|\.tmp/);
      expect(JSON.stringify(diagnostic)).not.toContain(root);
      expect(JSON.stringify(diagnostic)).not.toContain(digest);
    }
    // A repaired blob is readable under the same opaque immutable ID.
    await writeFile(path, bytes);
    await media(server, image, bytes);
  }, 30_000);
});
