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
    { readers: [], uncertain: [file] },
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

test("ordinary source imports stay related; script path mentions broaden even for pure helpers", () => {
  assert.deepEqual(
    classify(
      "import {x} from '../src/foo.ts'; import {y} from '../../../scripts/pure.mjs';",
      { "scripts/pure.mjs": "export const y = 1;" },
    ),
    { readers: [], uncertain: [file] },
  );
});

test("review probes cannot silently escape repository coverage", () => {
  for (const body of [
    `import {open} from 'node:fs/promises'; open('README.md')`,
    `import {glob} from 'node:fs/promises'; glob('docs/**/*.md')`,
    `copyFile('README.md', tmp)`,
    `cp('docs', tmp)`,
    `opendir('docs/')`,
    `readSync(fd, buffer); const path = 'README.md'`,
    `require('../../../README.md')`,
    `import readme from '../../../README.md?raw'`,
    `import url from '../../../README.md?url'`,
    `execFileSync('git', ['show', 'HEAD:README.md'])`,
    `execFileSync(process.execPath, ['scripts/check-docs.mjs'])`,
    `import {promises as fsp} from 'node:fs'; fsp.open(resolve(__dirname, '../src/app.ts'))`,
  ])
    assert.throws(() => classify(body), /repository reader requires/, body);
});

test("path mentions without recognizable reads broaden unless audited as fixtures", () => {
  for (const body of [
    `customRead('README.md')`,
    `customRead('docs/**/*.md')`,
    `const target = 'apps/android/app/src/main'; unknown(target)`,
    `const target = 'scripts/check-docs.mjs'; customRunner(target)`,
    `import {promises as fsp} from 'node:fs'; mysterious(fsp)`,
    `import {open as load} from 'node:fs/promises'; load(computedPath)`,
  ]) {
    assert.deepEqual(classify(body), { readers: [], uncertain: [file] }, body);
    assert.deepEqual(
      classify(
        "// postbox:reads-fixtures-only -- temporary fixture paths.\n" + body,
      ),
      { readers: [], uncertain: [] },
      body,
    );
  }
  assert.deepEqual(classify(`import {x} from '../src/foo.ts'`), {
    readers: [],
    uncertain: [],
  });
});

test("follows script and adjacent test helpers transitively, including .js source imports", () => {
  for (const [body, helpers] of [
    [
      `import {read} from '../../../scripts/wrapper.mjs'`,
      {
        "scripts/wrapper.mjs": `export {read} from './nested/reader.mjs'`,
        "scripts/nested/reader.mjs": `import {readFile} from 'node:fs/promises'; export const read = () => readFile('README.md')`,
      },
    ],
    [
      `import {read} from '../testSupport/wrapper.mjs'`,
      {
        "packages/server/testSupport/wrapper.mjs": `export {read} from './reader.mjs'`,
        "packages/server/testSupport/reader.mjs": `readFile('README.md')`,
      },
    ],
    [
      `import {read} from './helpers/wrapper.js'`,
      {
        "packages/server/test/helpers/wrapper.ts": `export {read} from './reader.js'`,
        "packages/server/test/helpers/reader.ts": `export const read = () => open('README.md')`,
      },
    ],
  ])
    assert.throws(() => classify(body, helpers), /repository reader requires/);
});

test("incomplete helper scans broaden; cycles terminate without losing reachable reads", () => {
  assert.deepEqual(classify(`import {x} from './missing-helper.mjs'`), {
    readers: [],
    uncertain: [file],
  });
  const helpers = {};
  for (let i = 0; i < 12; i++)
    helpers[`packages/server/test/h${i}.mjs`] =
      `export {x} from './h${i + 1}.mjs'`;
  assert.deepEqual(classify(`import {x} from './h0.mjs'`, helpers), {
    readers: [],
    uncertain: [file],
  });
  const many = Object.fromEntries(
    Array.from({ length: 70 }, (_, i) => [
      `packages/server/test/h${i}.mjs`,
      "export const x = 1",
    ]),
  );
  many["packages/server/test/many.mjs"] = Array.from(
    { length: 70 },
    (_, i) => `import './h${i}.mjs'`,
  ).join("\n");
  assert.deepEqual(classify(`import './many.mjs'`, many), {
    readers: [],
    uncertain: [file],
  });
  assert.throws(
    () =>
      classify(`import './cycle.mjs'`, {
        "packages/server/test/cycle.mjs": `import './cycle.mjs'; import './reader.mjs'`,
        "packages/server/test/reader.mjs": `readFile('README.md')`,
      }),
    /repository reader requires/,
  );
});
