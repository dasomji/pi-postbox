// postbox:reads-repository
// Runs/fingerprints fresh built output and checks source/build mtimes.
import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { mkdtemp, readdir, readFile, rm, stat, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import WebSocket from "ws";
import sharp from "sharp";
import Database from "better-sqlite3";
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
  expect(Number(new URL(ready.url).port)).toBeGreaterThan(0);
  const { version } = JSON.parse(await readFile(resolve("packages/server/package.json"), "utf8"));
  const buildId = createRuntimeBuildId(version, resolve("packages/server/dist"));
  const [serverSource, serverDist, serverBuildInfo, protocolSource, protocolDist, protocolBuildInfo] = await Promise.all([
    "packages/server/src", "packages/server/dist", "packages/server/tsconfig.tsbuildinfo",
    "packages/protocol/src", "packages/protocol/dist", "packages/protocol/tsconfig.tsbuildinfo"
  ].map(path => newestMtime(path).catch(() => 0)));
  // An incremental tsc build that finds no output change refreshes only tsbuildinfo,
  // so a touched-but-unchanged source is still a fresh build.
  const staleBuild = "stale build: run `npm run build` (or `npm run build -w <package>`) before this test";
  expect(Math.max(serverDist, serverBuildInfo), staleBuild).toBeGreaterThanOrEqual(serverSource);
  expect(Math.max(protocolDist, protocolBuildInfo), staleBuild).toBeGreaterThanOrEqual(protocolSource);
  const newest = Math.max(serverSource, serverDist, protocolSource, protocolDist);
  expect(ready.startedAt).toBeGreaterThan(newest);
  const health = HealthResponseSchema.parse(await (await fetch(`${ready.url}/healthz`)).json());
  expect(health).toMatchObject({ version, buildId, protocolVersion: PROTOCOL_VERSION,
    profile: { kind: "development", id: "development:0000000000000028" }, instance: { url: ready.url, buildId } });
  process.stdout.write("MEDIA_RUNTIME " + JSON.stringify({ ...ready, health, newestSourceBuildMtime: newest,
    mtimes: { serverSource, serverDist, protocolSource, protocolDist }, state: root }) + "\n");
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
const sanitizedPng = (bytes: Buffer) => sharp(bytes).rotate().png().toBuffer();
const sha256 = (bytes: Buffer) => createHash("sha256").update(bytes).digest("hex");
const blobPath = (root: string, bytes: Buffer) => join(root, "questions.sqlite.images", sha256(bytes));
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
    const green = await png("green"), greenBytes = await sanitizedPng(green);
    const oldClaim = { ...await client.stage(green), alt: "Old claim" };
    await server.kill();
    const restarted = await start(root), reconnected = await connect(restarted, root);
    expect(restarted.pid).not.toBe(server.pid);
    expect(restarted.health.buildId).toBe(server.health.buildId);
    expect(restarted.health.instance!.instanceId).not.toBe(server.health.instance!.instanceId);
    expect(restarted.health.mediaInstanceId).not.toBe(server.health.mediaInstanceId);
    await expect(reconnected.create("old-instance", [oldClaim])).rejects.toMatchObject({ code: "image_target_changed" });
    await restarted.control("clock", { value: Date.now() + IMAGE_LIMITS.stagingMs + 1 });
    for (let pass = 0; pass < 2; pass++) {
      await sweep(restarted);
      await expect(stat(blobPath(root, greenBytes))).rejects.toMatchObject({ code: "ENOENT" });
      await assertRetained(reconnected, restarted, before);
    }
    // Replay returns the stored Question before consulting now-invalid claims.
    expect(await reconnected.create("gallery", [oldClaim])).toMatchObject({ disposition: "idempotent", revision: 4 });
  }, 30_000);

  it.each([
    { point: "partial-write", color: "green", alreadyRetained: false },
    { point: "before-rename", color: "green", alreadyRetained: false },
    { point: "after-rename", color: "green", alreadyRetained: false },
    { point: "after-rename", color: "red", alreadyRetained: true }
  ])("recovers interrupted $point publication of $color media without damaging retained galleries", async ({ point, color, alreadyRetained }) => {
    const root = await fixture(), server = await start(root), client = await connect(server, root);
    const before = await retained(client, server);
    const source = await png(color), expectedBytes = await sanitizedPng(source);
    await server.control("arm", { point });
    const staging = client.stage(source).then(() => ({ failed: false }), () => ({ failed: true }));
    const barrier = await server.take("barrier");
    expect(barrier.point).toBe(point);
    const interruptedPath = point === "after-rename" ? barrier.destination : barrier.temporary;
    const interruptedBytes = await readFile(interruptedPath);
    expect(interruptedBytes.length).toBeGreaterThan(0);
    if (point === "partial-write") await expect(sharp(interruptedBytes).toBuffer()).rejects.toThrow();
    else expect(interruptedBytes).toEqual(expectedBytes);
    await server.kill();
    expect(await staging).toEqual({ failed: true });
    const restarted = await start(root), reconnected = await connect(restarted, root);
    await sweep(restarted); // fresh untracked files have a grace period
    expect(await readFile(interruptedPath)).toEqual(interruptedBytes);
    await restarted.control("clock", { value: (await stat(interruptedPath)).mtimeMs + IMAGE_LIMITS.stagingMs + 1 });
    for (let pass = 0; pass < 2; pass++) {
      await sweep(restarted);
      if (alreadyRetained) expect(await readFile(interruptedPath)).toEqual(expectedBytes);
      else await expect(stat(interruptedPath)).rejects.toMatchObject({ code: "ENOENT" });
      await assertRetained(reconnected, restarted, before);
    }
    await reconnected.create("retry", [{ ...await reconnected.stage(source), alt: "Retried image" }]);
    const retriedImage = (await reconnected.full("retry")).images[0];
    if (alreadyRetained) expect(retriedImage.imageId).toBe(before.history.revisions[0].images[0].imageId);
    await media(restarted, retriedImage, expectedBytes);
  }, 30_000);

  it.each(["sweep-then-commit", "commit-then-sweep"])("rematerializes a blob pruned during decode and protects claims/references (%s)", async order => {
    const root = await fixture(), clock = Date.now(), server = await start(root, clock), client = await connect(server, root);
    const before = await retained(client, server);
    const green = await png("green"), greenBytes = await sanitizedPng(green);
    const yellow = await png("yellow"), yellowBytes = await sanitizedPng(yellow);
    const expired = { ...await client.stage(green), alt: "Expired" };
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs / 2 });
    const live = { ...await client.stage(green), alt: "Live duplicate" };
    const abandoned = { ...await client.stage(yellow), alt: "Abandoned" };
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs });
    await server.control("arm", { point: "decode" });
    const staging = client.stage(yellow);
    await server.take("decoding");
    // The event loop serializes synchronous storage operations. Exercise both
    // explicit sweep/commit orders while an unreferenced digest is decoding.
    if (order === "sweep-then-commit") {
      await sweep(server);
      expect(await readFile(blobPath(root, greenBytes))).toEqual(greenBytes);
      await client.create("live", [live]);
    } else {
      await client.create("live", [live]);
      await sweep(server);
    }
    const liveImage = (await client.full("live")).images[0];
    await media(server, liveImage, greenBytes);
    await assertRetained(client, server, before);
    await expect(client.create("expired", [expired])).rejects.toMatchObject({ code: "image_claim_expired" });
    expect(await client.full("expired")).toBeUndefined();
    expect(await readFile(blobPath(root, yellowBytes))).toEqual(yellowBytes);
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs * 1.5 + 1 });
    await sweep(server);
    await expect(stat(blobPath(root, yellowBytes))).rejects.toMatchObject({ code: "ENOENT" });
    await media(server, liveImage, greenBytes);
    await expect(client.create("abandoned", [abandoned])).rejects.toMatchObject({ code: "image_claim_expired" });
    expect(await client.full("abandoned")).toBeUndefined();
    await server.control("release");
    await client.create("in-flight", [{ ...await staging, alt: "Recreated yellow" }]);
    const recreatedImage = (await client.full("in-flight")).images[0];
    await media(server, recreatedImage, yellowBytes);
    expect(await readFile(blobPath(root, yellowBytes))).toEqual(yellowBytes);
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs * 3 });
    const expectedFiles = [...before.images.values()].map(({ bytes }) => sha256(bytes)).concat(sha256(greenBytes), sha256(yellowBytes)).sort();
    for (let pass = 0; pass < 2; pass++) {
      await sweep(server);
      expect((await readdir(join(root, "questions.sqlite.images"))).sort()).toEqual(expectedFiles);
      await media(server, liveImage, greenBytes);
      await media(server, recreatedImage, yellowBytes);
      await assertRetained(client, server, before);
    }
  }, 30_000);

  it("recovers cleanup killed after unlink but before its metadata transaction commits", async () => {
    const root = await fixture(), clock = Date.now(), server = await start(root, clock), client = await connect(server, root);
    const before = await retained(client, server);
    const source = await png("green"), expectedBytes = await sanitizedPng(source);
    await client.stage(source);
    // Public reads cannot expose uncommitted metadata. Inspect only this fixture's
    // row to distinguish rollback/reclamation from a hidden, fileless metadata leak.
    const blobRow = () => {
      const db = new Database(join(root, "questions.sqlite"), { readonly: true, fileMustExist: true });
      try { return db.prepare("SELECT image_id FROM image_blobs WHERE digest=?").get(sha256(expectedBytes)); }
      finally { db.close(); }
    };
    await server.control("clock", { value: clock + IMAGE_LIMITS.stagingMs + 1 });
    await server.control("arm", { point: "after-unlink" });
    const pruning = sweep(server).then(() => ({ failed: false }), () => ({ failed: true }));
    const barrier = await server.take("barrier");
    expect(barrier).toMatchObject({ point: "after-unlink", path: blobPath(root, expectedBytes) });
    await expect(stat(barrier.path)).rejects.toMatchObject({ code: "ENOENT" });
    await server.kill();
    expect(await pruning).toEqual({ failed: true });
    expect(blobRow()).toMatchObject({ image_id: expect.any(String) }); // unlink survived, SQL delete rolled back
    const restarted = await start(root, clock + IMAGE_LIMITS.stagingMs + 1), reconnected = await connect(restarted, root);
    for (let pass = 0; pass < 2; pass++) {
      await sweep(restarted);
      expect(blobRow()).toBeUndefined();
      await expect(stat(barrier.path)).rejects.toMatchObject({ code: "ENOENT" });
      await assertRetained(reconnected, restarted, before);
    }
    await reconnected.create("restaged", [{ ...await reconnected.stage(source), alt: "Recovered after interrupted prune" }]);
    await media(restarted, (await reconnected.full("restaged")).images[0], expectedBytes);
  }, 30_000);

  it("reports corrupt and missing bytes opaquely with 503 even for matching validators, leaving JSON/history/Answer valid", async () => {
    const root = await fixture(), server = await start(root), client = await connect(server, root);
    const before = await retained(client, server);
    const image = before.current.images[0] as QuestionImage;
    const bytes = before.images.get(image.imageId)!.bytes;
    await client.create("missing-media", [{ ...await client.stage(await png("blue")), alt: "Missing media answer check" }]);
    const digest = createHash("sha256").update(bytes).digest("hex");
    const path = join(root, "questions.sqlite.images", digest);
    const corrupt = Buffer.from(bytes); corrupt[corrupt.length - 1] ^= 0xff;
    for (const failure of ["same-size corruption", "missing file"]) {
      if (failure === "same-size corruption") {
        await writeFile(path, corrupt);
        expect((await stat(path)).size).toBe(image.byteSize);
      } else {
        await unlink(path);
        await expect(stat(path)).rejects.toMatchObject({ code: "ENOENT" });
      }
      for (const tag of [undefined, `"${image.imageId}"`, "*"]) {
        const response = await fetch(`${server.url}/media/images/${image.imageId}`, { headers: tag ? { "if-none-match": tag } : {} });
        expect(response.status, failure).toBe(503);
        expect(response.headers.get("content-type")).toBe("application/json; charset=utf-8");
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
      const questionId = failure === "same-size corruption" ? "current" : "missing-media";
      const answer = await fetch(`${server.url}/api/requests/${questionId}/answer`, { method: "POST", headers: { "content-type": "application/json" },
        body: JSON.stringify({ expectedRevision: 1, selectedValues: ["yes"] }) });
      expect(answer.status, failure).toBe(200);
      expect(await answer.json()).toMatchObject({ result: { status: "answered", selectedValues: ["yes"] } });
    }
    // stdout is an actual operator logger, not an injected logger mock.
    const diagnostics = await Promise.all(Array.from({ length: 6 }, () => server.take("diagnostic")));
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
