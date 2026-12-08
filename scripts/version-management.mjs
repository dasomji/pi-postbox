import { globSync, readFileSync, writeFileSync, existsSync } from "node:fs";
import { resolve } from "node:path";
import { serverContractIdentity } from "./android-contract-inputs.mjs";

const dependencyFields = [
  "dependencies",
  "devDependencies",
  "optionalDependencies",
  "peerDependencies",
];
const releaseVersion = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;

export function validateVersion(version) {
  if (typeof version !== "string" || !releaseVersion.test(version))
    throw Error("Version must be a release semver: x.y.z (no leading zeroes).");
  return version.split(".").map(BigInt);
}

// Replace selected JSON scalar tokens, preserving every other byte (including
// npm's metadata, key order, whitespace and final newline).
export function editJson(text, updates) {
  JSON.parse(text);
  const tokens = [
    ...text.matchAll(/"(?:\\.|[^"\\])*"|[{}\[\]:,]|[^\s{}\[\]:,]+/g),
  ];
  let cursor = 0;
  const replacements = [];
  const pending = new Map(
    updates.map(([path, value]) => [JSON.stringify(path), value]),
  );
  function visit(path) {
    const token = tokens[cursor++];
    if (token[0] === "{" || token[0] === "[") {
      const object = token[0] === "{";
      const end = object ? "}" : "]";
      let index = 0;
      while (tokens[cursor][0] !== end) {
        const key = object ? JSON.parse(tokens[cursor++][0]) : index++;
        if (object) cursor++; // colon
        visit([...path, key]);
        if (tokens[cursor][0] === ",") cursor++;
      }
      cursor++;
    } else {
      const key = JSON.stringify(path);
      if (pending.has(key)) {
        replacements.push([
          token.index,
          token[0].length,
          JSON.stringify(pending.get(key)),
        ]);
        pending.delete(key);
      }
    }
  }
  visit([]);
  if (pending.size)
    throw Error(
      `Missing JSON version fields: ${[...pending.keys()].join(", ")}`,
    );
  for (const [offset, length, value] of replacements.reverse())
    text = text.slice(0, offset) + value + text.slice(offset + length);
  return text;
}

function readJson(root, file) {
  const text = readFileSync(resolve(root, file), "utf8");
  return { file, text, data: JSON.parse(text) };
}

function readProject(root) {
  const manifest = readJson(root, "package.json");
  const patterns =
    manifest.data.workspaces?.packages ?? manifest.data.workspaces;
  if (!Array.isArray(patterns))
    throw Error("Root package.json must declare workspaces.");
  const workspaceFiles = [
    ...new Set(
      patterns.flatMap((pattern) =>
        globSync(`${pattern}/package.json`, {
          cwd: root,
          exclude: ["**/node_modules/**"],
        }),
      ),
    ),
  ].sort();
  const manifests = [
    manifest,
    ...workspaceFiles.map((file) => readJson(root, file)),
  ];
  const names = new Set(manifests.map(({ data }) => data.name));
  if (names.has(undefined) || names.size !== manifests.length)
    throw Error("Root and workspace package names must be present and unique.");
  const lock = readJson(root, "package-lock.json");
  if (lock.data.lockfileVersion !== 3 || !lock.data.packages)
    throw Error(
      "Expected package-lock.json lockfileVersion 3 with workspace entries.",
    );
  return { manifests, names, lock, version: manifest.data.version };
}

function internalPins(data, names, prefix = []) {
  return dependencyFields.flatMap((field) =>
    Object.entries(data[field] ?? {})
      .filter(([name]) => names.has(name))
      .flatMap(([name, spec]) => {
        // Unversioned workspace/link references do not pin a release identity.
        if (/^(?:workspace:[~^*]|\*)$|^(?:file|link):/.test(spec)) return [];
        const match = /^(workspace:)?([~^]?)(\d+\.\d+\.\d+)$/.exec(spec);
        if (!match)
          throw Error(`Unsupported internal version pin ${name}: ${spec}`);
        return [
          {
            path: [...prefix, field, name],
            version: match[3],
            prefix: `${match[1] ?? ""}${match[2]}`,
          },
        ];
      }),
  );
}

function versionFields(project) {
  const fields = project.manifests.map(({ file, data }) => ({
    file,
    fields: [
      { path: ["version"], version: data.version, prefix: "" },
      ...internalPins(data, project.names),
    ],
  }));
  const lockFields = [
    { path: ["version"], version: project.lock.data.version, prefix: "" },
  ];
  for (const { file } of project.manifests) {
    const key =
      file === "package.json" ? "" : file.slice(0, -"/package.json".length);
    const entry = project.lock.data.packages[key];
    if (!entry)
      throw Error(
        `Missing package-lock.json workspace entry: ${key || "(root)"}`,
      );
    lockFields.push({
      path: ["packages", key, "version"],
      version: entry.version,
      prefix: "",
    });
  }
  // Include internal pins wherever they occur in lockfile package metadata.
  for (const [key, entry] of Object.entries(project.lock.data.packages))
    lockFields.push(...internalPins(entry, project.names, ["packages", key]));
  fields.push({ file: project.lock.file, fields: lockFields });
  return fields;
}

// Only explicitly labelled current app identities belong to the release. Bare
// numbers, Android/protocol versions and historical release notes are independent.
const documentedAppVersion =
  /((?:npm package is version|^- Package|Pi Postbox(?: app)? version)\s+\*{0,2}\x60?)(\d+\.\d+\.\d+)(?![\d.])/gim;

function readVersionDocs(root) {
  return globSync(["**/README.md", "docs/**/*.md"], {
    cwd: root,
    exclude: [
      "**/node_modules/**",
      "**/build/**",
      "**/dist/**",
      "docs/adr/**",
      "docs/work/**",
    ],
  }).map((file) => ({ file, text: readFileSync(resolve(root, file), "utf8") }));
}

export function checkVersions(root) {
  const project = readProject(root);
  validateVersion(project.version);
  const mismatches = versionFields(project).flatMap(({ file, fields }) =>
    fields
      .filter(({ version }) => version !== project.version)
      .map(
        ({ path, version }) =>
          `${file} ${path.join("/")}: ${version} (expected ${project.version})`,
      ),
  );
  const fixture = readJson(
    root,
    "packages/protocol/fixtures/android/contract.json",
  );
  const health = fixture.data.fixtures?.health;
  for (const [key, expected] of Object.entries(
    serverContractIdentity(project.version),
  ))
    if (health?.[key] !== expected)
      mismatches.push(`${fixture.file} health.${key}: expected ${expected}`);
  for (const { file, text } of readVersionDocs(root)) {
    for (const match of text.matchAll(documentedAppVersion)) {
      if (match[2] !== project.version) {
        const line = text.slice(0, match.index).split("\n").length;
        mismatches.push(
          `${file}:${line}: ${match[2]} (expected ${project.version})`,
        );
      }
    }
  }
  if (mismatches.length)
    throw Error(`Version mismatch:\n- ${mismatches.join("\n- ")}`);
  return project.version;
}

export function checkTestVersionPins(root) {
  const files = globSync(["packages/**/*", "apps/**/*", "scripts/test/**/*"], {
    cwd: root,
    exclude: [
      "**/node_modules/**",
      "**/build/**",
      "**/dist/**",
      "**/.gradle/**",
    ],
  }).filter(
    (file) =>
      /\.(?:[cm]?js|tsx?|svelte|kt|java)$/.test(file) &&
      (/(?:^|\/)(?:test|tests|androidTest)\//.test(file) ||
        /(?:[.]test[.]|[.]spec[.]|Test[.])/.test(file)),
  );
  const pins = files.flatMap((file) =>
    readFileSync(resolve(root, file), "utf8")
      .split("\n")
      .flatMap((line, index) =>
        /\b\d+(?:\\*\.\d+){2}\\*\+sha256\b/.test(line)
          ? [`${file}:${index + 1}`]
          : [],
      ),
  );
  if (pins.length)
    throw Error(
      `Literal app-version build IDs in tests (derive the version from package.json):\n- ${pins.join("\n- ")}`,
    );
}

export function setVersion(
  root,
  version,
  { force = false, dryRun = false } = {},
) {
  const next = validateVersion(version);
  checkVersions(root);
  const project = readProject(root);
  const current = validateVersion(project.version);
  const direction =
    next
      .map((part, i) => (part < current[i] ? -1 : part > current[i] ? 1 : 0))
      .find(Boolean) ?? 0;
  if (direction <= 0 && !force)
    throw Error(
      `Refusing ${direction === 0 ? "to reuse" : "to go backwards from"} ${project.version}; use --force to override.`,
    );

  const changes = [];
  const plan = (file, before, after) => {
    if (before !== after) changes.push({ file, before, after });
  };
  for (const { file, fields } of versionFields(project)) {
    const { text } = readJson(root, file);
    plan(
      file,
      text,
      editJson(
        text,
        fields.map(({ path, prefix }) => [path, `${prefix}${version}`]),
      ),
    );
  }
  for (const { file, text } of readVersionDocs(root)) {
    plan(
      file,
      text,
      text.replace(documentedAppVersion, (_, label) => `${label}${version}`),
    );
  }
  const fixtureFile = "packages/protocol/fixtures/android/contract.json";
  if (existsSync(resolve(root, fixtureFile))) {
    const fixture = readJson(root, fixtureFile);
    if (fixture.data.fixtures?.health?.version !== undefined) {
      const identity = serverContractIdentity(version);
      plan(
        fixtureFile,
        fixture.text,
        editJson(
          fixture.text,
          Object.entries(identity).map(([key, value]) => [
            ["fixtures", "health", key],
            value,
          ]),
        ),
      );
    }
  }
  if (!dryRun) {
    const written = [];
    try {
      for (const change of changes) {
        writeFileSync(resolve(root, change.file), change.after);
        written.push(change);
      }
    } catch (error) {
      for (const change of written.reverse())
        writeFileSync(resolve(root, change.file), change.before);
      throw error;
    }
  }
  return {
    previous: project.version,
    version,
    files: changes.map(({ file }) => file),
  };
}
