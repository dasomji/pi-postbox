import { posix } from "node:path";
// File reads are outside Vitest's dependency graph. These declarations are a
// review contract, not inferred imports. Unknown reads retain the broader gates.
export const readerMarker = /^\/\/ postbox:reads-repository(?:\r?\n|$)/;
const fixtureMarker =
  /^\/\/ postbox:reads-fixtures-only -- [^\r\n]+(?:\r?\n|$)/;
const readOperation =
  /\b(?:readFile(?:Sync)?|readdir(?:Sync)?|createReadStream|(?:l?stat|exists|access)Sync)\b|\b(?:l?stat|exists|access)\s*\(/;

export function repositoryReaders(files, read) {
  const readers = [];
  const uncertain = [];
  for (const file of files) {
    const text = read(file);
    const marked = readerMarker.test(text);
    const fixtures = fixtureMarker.test(text);
    if (marked && fixtures) throw Error(`${file}: conflicting reader markers`);
    // Ignore ordinary static source imports when looking for runtime paths.
    const body = text.replace(
      /\bimport\s+(?!\()[\s\S]*?\sfrom\s*["'][^"']+["'];?/g,
      "",
    );
    const helper = [
      ...text.matchAll(
        /(?:from\s*|import\s*\()["']([^"']*scripts\/[^"']+)["']/g,
      ),
    ].some(([, specifier]) =>
      readOperation.test(
        read(posix.normalize(posix.join(posix.dirname(file), specifier))),
      ),
    );
    const root =
      /\b(?:repoRoot|repositoryRoot)\b|(?:resolve|join)\(\s*process\.cwd\(\)/.test(
        body,
      );
    const relative =
      /import\.meta\.(?:url|dirname)/.test(body) && /["']\.\.\//.test(body);
    const paths =
      /["'`](?:README\.md|docs(?:\/|["'])|apps\/android|packages\/[^"'`]+(?:src\/|package\.json))/.test(
        body,
      );
    const reads = readOperation.test(text);
    const repository = helper || root || relative || (reads && paths);
    if (repository && !marked)
      throw Error(
        `${file}: repository reader requires // postbox:reads-repository`,
      );
    if (marked) readers.push(file);
    else if (reads && !fixtures) uncertain.push(file);
    // Namespace/default fs imports can hide reads behind aliases. Named imports
    // of write-only operations need no declaration (e.g. temp fixture setup).
    else if (
      !fixtures &&
      /import\s+(?:\*\s+as\s+\w+|\w+)\s+from\s*["'](?:node:)?fs(?:\/promises)?["']/.test(
        text,
      )
    )
      uncertain.push(file);
  }
  return { readers, uncertain };
}
