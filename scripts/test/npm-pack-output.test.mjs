import test from "node:test";
import assert from "node:assert/strict";
import { parseNpmPackOutput } from "../npm-pack-output.mjs";
const pack = { filename: "fixture.tgz", files: [{ path: "README.md" }] };
for (const [version, value] of [
  ["10/11", [pack]],
  ["12", { "@fixture/package": pack }],
])
  test(`parses npm ${version} pack output with lifecycle stdout`, () => {
    for (const prefix of ["", "vite v6.4.5\n[build noise]\n{not json}\n"]) {
      assert.deepEqual(
        parseNpmPackOutput(prefix + JSON.stringify(value, null, 2) + "\n"),
        [pack],
      );
    }
  });
test("refuses missing, malformed or empty pack inventories", () => {
  for (const output of [
    "vite only",
    "[]",
    "{}",
    '[{"files":[]}]',
    "[null]",
    JSON.stringify([{ ...pack, files: [null] }]),
  ])
    assert.throws(() => parseNpmPackOutput(output), /No valid npm pack/);
});
