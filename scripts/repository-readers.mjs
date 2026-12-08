import { posix } from "node:path";
// File reads are outside Vitest's dependency graph. Declarations are a review
// contract; unfamiliar APIs, path mentions and incomplete helper scans broaden.
export const readerMarker = /^\/\/ postbox:reads-repository(?:\r?\n|$)/;
const fixtureMarker =
  /^\/\/ postbox:reads-fixtures-only -- [^\r\n]+(?:\r?\n|$)/;
const readOperation =
  /\b(?:readFile(?:Sync)?|readdir(?:Sync)?|createReadStream|readSync|(?:l?stat|exists|access|open|opendir|glob|copyFile|cp)Sync)\b|\b(?:l?stat|exists|access|open|opendir|glob|copyFile|cp|require)\s*\(/;
const namedFsRead =
  /import\s*\{[^}]*\b(?:open|opendir|glob|copyFile|cp|readSync)\b[^}]*\}\s*from\s*["'](?:node:)?fs(?:\/promises)?["']/;
const hasReads = (text) => readOperation.test(text) || namedFsRead.test(text);
const repositoryPath =
  /README\.md|\b(?:docs(?:\/|["'])|apps\/android|scripts\/)|\bpackages\/[^"'`\s]*(?:src\/|package\.json)|\bpackage\.json\b/;
const subprocess = /\b(?:exec(?:File)?|spawn)(?:Sync)?\s*\(/;
const namespaceFs =
  /import\s+(?:\*\s+as\s+\w+|\w+)\s+from\s*["'](?:node:)?fs(?:\/promises)?["']|\bpromises\s+as\s+\w+/;
const imports = (text) =>
  [
    ...text.matchAll(
      /(?:from\s*|import\s*\(\s*|require\s*\(\s*|import\s*)["']([^"']+)["']/g,
    ),
  ].map((match) => match[1]);
const stripImports = (text) =>
  text.replace(/\bimport\s+(?!\()[\s\S]*?\sfrom\s*["'][^"']+["'];?/g, "");

// Follow script and test helper entry points, then their relative imports. Do
// not traverse ordinary production imports: related tests cover that graph.
function helperReads(file, text, read) {
  const visited = new Set();
  let uncertain = false;
  let reads = false;
  const visit = (parent, specifier, depth) => {
    if (!specifier.startsWith(".")) return;
    const path = posix.normalize(posix.join(posix.dirname(parent), specifier));
    if (path.startsWith("../") || depth > 8 || visited.size >= 64) {
      uncertain = true;
      return;
    }
    if (visited.has(path)) return;
    visited.add(path);
    let source;
    for (const candidate of [
      path,
      path.replace(/\.js$/, ".ts"),
      `${path}.ts`,
      `${path}.mjs`,
      `${path}.js`,
    ]) {
      try {
        source = read(candidate);
      } catch {
        /* Try the source equivalent. */
      }
      if (typeof source === "string") break;
    }
    if (typeof source !== "string") {
      uncertain = true;
      return;
    }
    if (hasReads(source)) reads = true;
    if (namespaceFs.test(source) || repositoryPath.test(stripImports(source)))
      uncertain = true;
    for (const child of imports(source)) visit(path, child, depth + 1);
  };
  for (const specifier of imports(text)) {
    const path = posix.normalize(posix.join(posix.dirname(file), specifier));
    if (
      specifier.startsWith(".") &&
      (path.startsWith("scripts/") ||
        !/\/(?:src|dist)\//.test(path) ||
        /(?:^|\/)(?:test[-_]?utils|helpers?|fixtures)(?:\/|\.)/.test(path))
    )
      visit(file, specifier, 0);
  }
  return { reads, uncertain };
}

export function repositoryReaders(files, read) {
  const readers = [];
  const uncertain = [];
  for (const file of files) {
    const text = read(file);
    const marked = readerMarker.test(text);
    const fixtures = fixtureMarker.test(text);
    const body = stripImports(text);
    // Raw/URL imports consume repository assets, even though static code imports
    // are removed from the runtime-path scan below.
    const asset = imports(text).some((specifier) =>
      /\?(?:raw|url)(?:[&#]|$)/.test(specifier),
    );
    const helper = helperReads(file, text, read);
    const root =
      /\b(?:repoRoot|repositoryRoot)\b|(?:resolve|join)\(\s*process\.cwd\(\)/.test(
        body,
      );
    const relative =
      /(?:import\.meta\.(?:url|dirname)|__dirname)/.test(body) &&
      /["']\.\.(?:\/|["'])/.test(body);
    const paths = repositoryPath.test(body);
    const reads = hasReads(text);
    const subprocessReads = subprocess.test(body) && paths && !fixtures;
    const repository =
      asset ||
      helper.reads ||
      root ||
      relative ||
      (reads && paths) ||
      subprocessReads;
    if (repository && !marked)
      throw Error(
        `${file}: repository reader requires // postbox:reads-repository`,
      );
    if (marked) readers.push(file);
    else if (
      !fixtures &&
      (reads ||
        paths ||
        repositoryPath.test(text) ||
        helper.uncertain ||
        namespaceFs.test(text))
    )
      uncertain.push(file);
  }
  return { readers, uncertain };
}
