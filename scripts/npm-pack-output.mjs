// npm 10/11 return an array; npm 12 keys records by package name and may put
// lifecycle output before the JSON. Only accept complete, nonempty pack records.
export function parseNpmPackOutput(stdout) {
  for (const match of stdout.matchAll(/^[\[{]/gm)) {
    let value;
    try {
      value = JSON.parse(stdout.slice(match.index));
    } catch {
      continue;
    }
    const records = Array.isArray(value) ? value : Object.values(value);
    if (
      records.length &&
      records.every(
        (pack) =>
          pack &&
          typeof pack.filename === "string" &&
          Array.isArray(pack.files) &&
          pack.files.length &&
          pack.files.every((file) => file && typeof file.path === "string"),
      )
    )
      return records;
  }
  throw Error("No valid npm pack JSON records in stdout");
}
