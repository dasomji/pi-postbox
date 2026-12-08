import test from "node:test";
import assert from "node:assert/strict";
import { PassThrough } from "node:stream";
import { createStderrTail } from "../stderr-tail.mjs";

test("stderr decoder preserves a multi-byte character split across chunks", () => {
  const stream = new PassThrough();
  const tail = createStderrTail();
  tail.capture(stream);
  const bytes = Buffer.from("diagnostic: 🦊 café\n");
  for (const byte of bytes) stream.write(Buffer.from([byte]));
  stream.end();
  assert.equal(tail.text(), "diagnostic: 🦊 café");
});

test("stderr retention stays bounded while receiving output", () => {
  const tail = createStderrTail();
  tail.append("old\n");
  for (let i = 0; i < 200; i++) {
    tail.append("é🦊".repeat(1000));
    assert.ok(Buffer.byteLength(tail.text()) <= 65536);
    assert.ok(!tail.text().includes("�"));
  }
  tail.append(
    "\n" + Array.from({ length: 220 }, (_, i) => `line ${i}`).join("\n"),
  );
  assert.equal(tail.text().split("\n").length, 200);
  assert.ok(tail.text().endsWith("line 219"));
});
