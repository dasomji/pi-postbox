# Verification toolbox

Install dependencies with `npm ci` using `package.json#engines`. Native SQLite
repair for npm versions that block dependency scripts is described in
[configuration](../configuration.md); never enable dependency scripts globally.

## Checks

Estimates are warm-cache planning ranges, not guarantees. Each listed check prints
one result line and stores full stdout/stderr in ignored `.kitchen/logs/` through
`scripts/run-logged.mjs#child`. Nested checks stream into the owning log. On failure,
read the reported log before retrying. Logs may contain synthetic fixture data;
review before sharing. The wrapper preserves nonzero status and forwards interrupts
so child teardown can finish (`scripts/test/run-logged.test.mjs#SIGINT is forwarded and the wrapper waits for child cleanup`).

| Check | Command | Coverage / when | Rough runtime / full log volume |
| --- | --- | --- | --- |
| Fast | `npm run check:fast` | Every commit: indexed lint/format, applicable type gates, related-or-full tests, repository readers, protocol discipline, generated contract and conservative Android JVM fallback; always kitchen references. | About 1–10 min depending on selection/cache; hundreds to thousands of lines. |
| Full | `npm run check:full -- --base origin/main` | Before handoff: all CI gates, including isolated SQLite migration/boot/journeys and Android JVM/lint/debug and instrumented-test APK assembly. | About 5–20 min; thousands of lines. |
| Tooling | `npm run build` then `npm run test:scripts` | Hook/runner/selector/base/logging changes; conflict preservation, staged-byte isolation, commit rejection, fail-closed comparisons and cleanup. | About 1–3 min; hundreds of lines. |
| Functional | `npm run verify:app` | Linux host check after runtime/storage/packaging changes: rebuild then real isolated smoke, freshness and cleanup. Refuses CI. | About 1–3 min; hundreds of lines. |
| Smoke | `npm run smoke` after build | CI-safe isolated functional journey without another rebuild. | About 20–90 s; hundreds of lines. |
| Android | `npm run check:android` (or `-- --unit`) | Native/protocol changes; full JVM/lint/APK gates or fast JVM selection. | About 1–10 min; hundreds of lines. |
| Package | `node scripts/run-logged.mjs package npm pack --dry-run --json` | Release/package/build changes: inspect shipped whitelist after build; never publish during verification. | About 15–60 s; hundreds of lines. |

Gate definitions: `scripts/check-fast.mjs#run`, `scripts/check-full.mjs#run`,
`scripts/check-android.mjs#sdk`, `scripts/verify-app.mjs#run`,
`scripts/smoke-postbox.mjs#main` and `package.json#scripts`.
`npm run lint:docs` checks all tracked Markdown links and anchors
(`scripts/check-docs.mjs#check`); the unchanged kitchen checker adds paths,
symbols and package scripts (`scripts/check_refs.py#main`). Both remain gates.
Lint/type/format policy is defined in `scripts/lint.mjs#run`, `.oxlintrc.json` and
`package.json#typecheck`, rather than duplicated here.

## Index snapshots and hooks

Fast checks export indexed bytes with independent Git metadata. Build output and
workspace links belong to the snapshot; dependencies must match the staged lock.
The live index/worktree is never stashed or rewritten. Deletions, unknown paths,
uncertain readers and an empty staged diff select broad gates. Known source edits
use related tests, falling back to the full suite on a trustworthy empty report.
Related failures remain failures. See `scripts/check-fast.mjs#snapshot`,
`scripts/repository-readers.mjs#repositoryReaders` and
`scripts/test/check-fast.test.mjs#real hook checks indexed bytes, blocks a bad commit, and preserves partial staging`.

Run `npm run hooks:install` in a dedicated clone. It preserves conflicting settings
and existing hooks and refuses linked-worktree clones; do not install in Daniel's
shared clone (`scripts/install-hooks.mjs#existing`, `scripts/install-hooks.mjs#trees`).
The hook bootstraps the npm command, runner and logger from the index
(`.githooks/pre-commit#bootstrap`). Unstaged edits cannot replace the indexed gate.
Undo only a setting you installed with `git config --local --unset core.hooksPath`.

## Full comparison and CI

Use a meaningful PR target for `--base`; CI main pushes use `--push` with the exact
previous push SHA. Invalid/self/empty comparisons fail closed. For indexed work,
`node scripts/check-protocol-discipline.mjs --staged` compares index to HEAD.
Enforcement: `scripts/check-protocol-discipline.mjs#comparison`,
`scripts/test/check-full.test.mjs#full contract rejects empty and option-shaped comparison values before gates` and
`packages/server/test/protocolDiscipline.test.ts#rejects a health fixture/server package version mismatch independently of protocol version`.

Ubuntu CI runs full Node and Android partitions for PRs and main pushes
(`.github/workflows/ci.yml#validate`, `.github/workflows/ci.yml#android`).
Local partitions are `npm run check:full -- --part node --base origin/main` and
`npm run check:full -- --part android`; both are required for full coverage.
Preserve both jobs and every existing gate. Node logs are uploaded after each run;
Android failure reports include the check log (`.github/workflows/ci.yml#path`).

If a push has a zero or unavailable previous SHA, use **CI → Run workflow** on the
affected revision with a reviewed nonzero full SHA or available `refs/` / `origin/`
ref as `base`. Confirm the revision before relying on recovery; rerunning the same
broken push event cannot repair its input. Dispatch validation and concurrency are
in `.github/workflows/ci.yml#workflow_dispatch` and
`scripts/test/check-full.test.mjs#recovery workflow validates its environment base before invoking gates`.
Release health and rollback are in [release.md](release.md).

## Functional isolation and declared absences

The smoke selects a free loopback port and owns its temporary HOME/XDG/config,
SQLite and media state, with push/exposure disabled. It compares compiled identity
and process freshness, exercises ordered Questions/Answers, History/revisions,
stale writes, reconnect/restart, galleries, legacy migrations and fake-adapter Chat,
then verifies PID and storage cleanup. SIGINT/SIGTERM share teardown; SIGKILL cannot
clean up. Inspect only the fixture's reported paths/PIDs after interruption.
Enforcement: `scripts/smoke-postbox.mjs#main`, `scripts/smoke-postbox.mjs#cleanup`,
`scripts/test/smoke-teardown.test.mjs#interrupting the real smoke removes its server/state and leaves default home data untouched`.

Device usability, visual interaction, real tailnet reachability, physical-device
TalkBack/IME/notification routing and real model/push-provider delivery are absent
from ordinary CI: they require hardware, network or credentials. Android CI assembles
instrumented tests but does not execute a device. These limits do not remove the
existing database/journey checks. Account seeding is inapplicable because there is
no app login (`packages/server/src/app.ts#createPostboxApp`).

For a requested browser/device acceptance journey, use shared T3 browser/device
tools and the exact tested build. JVM/HTTP success does not prove usability. See
[Android gotchas](android.md#remaining-device-proof). Upload sanitized evidence
outside git and list command, commit, result, duration and evidence/log in the PR;
there is no separate receipts file. `package.json#files` and
`packages/server/test/packageDocs.test.ts#packs the combined runtime without local Pi/cache/secret files`
define the public artifact boundary. Agent docs, tooling, logs and Android must not
ship in the npm artifact.
