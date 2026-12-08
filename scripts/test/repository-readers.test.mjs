import test from "node:test";
import assert from "node:assert/strict";
import { repositoryReaders } from "../repository-readers.mjs";
const file = "packages/server/test/reader.test.ts";
const classify = (text, helpers = {}) =>
  repositoryReaders([file], (p) => (p === file ? text : helpers[p]));

test("only explicit repository markers select reader tests", () => {
  assert.deepEqual(classify("// postbox:reads-repository\n"), {
    readers: [file],
    uncertain: [],
  });
  assert.deepEqual(
    classify(
      "// postbox:reads-fixtures-only -- temporary files.\nreadFile(path)",
    ),
    { readers: [], uncertain: [] },
  );
  assert.deepEqual(classify("readFile(computedPath)"), {
    readers: [],
    uncertain: [file],
  });
  assert.deepEqual(
    classify("import fs from 'node:fs'; fs.promises.open(path)"),
    { readers: [], uncertain: [file] },
  );
  assert.deepEqual(
    classify(
      "import {writeFile} from 'node:fs/promises'; writeFile(temp, 'README.md')",
    ),
    { readers: [], uncertain: [] },
  );
});

test("unmarked repository paths and helper-mediated reads fail the guard", () => {
  for (const body of [
    "readFile('README.md')",
    "readFile(join('docs', 'protocol.md'))",
    "readFile('apps/android/README.md')",
    "readFile('packages/server/package.json')",
    "const repoRoot = process.cwd(); helper(repoRoot)",
    "readFile(new URL('../src/index.ts', import.meta.url))",
    "const root = resolve(import.meta.dirname, '../../..'); helper(root)",
    "import {readInputs} from '../../../scripts/android-contract-inputs.mjs'; readInputs()",
    "await import('../../../scripts/android-contract-inputs.mjs')",
  ]) {
    for (const prefix of [
      "",
      "// postbox:reads-fixtures-only -- claimed temp reads.\n",
    ])
      assert.throws(
        () =>
          classify(prefix + body, {
            "scripts/android-contract-inputs.mjs":
              "readFile('packages/protocol/src/index.ts')",
          }),
        /repository reader requires/,
      );
  }
});

test("ordinary static imports and pure script helpers do not imply repository reads", () => {
  assert.deepEqual(
    classify(
      "import {x} from '../src/foo.ts'; import {y} from '../../../scripts/pure.mjs';",
      { "scripts/pure.mjs": "export const y = 1;" },
    ),
    { readers: [], uncertain: [] },
  );
});
