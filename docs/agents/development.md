# Development

## Install and boot

Use the Node engine declared in `package.json#engines` and npm workspaces.
From a dedicated checkout:

```bash
npm ci
npm run build
npm run dev
```

When credentials are required, start the application with `phase run 'npm run dev'`
after the Phase app has been linked with the kitchen secrets workflow. Never put
credential values in files, instructions or check logs.

The launcher derives a checkout-specific profile and puts mutable state outside
the worktree (`scripts/dev.mjs#profileStateDir`, `scripts/dev.mjs#databasePath`).
Use its printed URL; do not copy a production address into a development session.
For concurrent checkouts choose a distinct API port with `PI_POSTBOX_PORT` and,
when needed, `POSTBOX_DEV_WEB_PORT`; both ports must differ
(`scripts/dev.mjs#choosePort`). Never stop production to resolve a conflict.

For experiments set `PI_POSTBOX_PROFILE_STATE_DIR` to a dedicated directory outside
the worktree. Align extension config overrides with the selected profile, and set
`PI_POSTBOX_TAILSCALE=off` for local tests. Profile selection is enforced by
`packages/extension/src/serverProfile.ts#resolveServerProfile`; see
[ADR 0005](../adr/0005-package-provenance-isolates-server-profiles.md).
Private preview mappings must belong to that checkout; never reset shared Serve
mappings. See [deployment](../deployment.md) for exposure procedures.

## Build and process freshness

After protocol, server, extension or generated-output changes, build affected
outputs and restart this checkout's server before manual verification. Web changes
require `npm run build` for the CLI-served UI; Vite HMR is a separate development
surface (`scripts/copy-web-to-server.mjs#webDist`, `scripts/dev.mjs#start`).
`npm run typecheck` also emits output (`package.json#typecheck`).

1. Inspect the tested PID's start time, for example with `ps -o pid,lstart,args -p <pid>`.
   It must be newer than the tested source/build output.
2. Read `/healthz` at the explicit checkout URL and compare version, protocol,
   profile, instance and build identity with the built runtime. Connectivity alone
   does not establish freshness (`packages/server/src/runtimeIdentity.ts#getServerRuntimeBuild`,
   `packages/extension/src/serverTargetResolver.ts#verifyHealth`).
3. Reload Pi after registration/tool-schema changes; fully restart it if shared
   protocol modules remain cached. Limitation: external harness module-cache
   invalidation is not enforced by this repository.

The CLI serves a verified per-process UI snapshot rather than changing files under
an older process. When debugging stale UI or leaked snapshots, inspect
`packages/server/src/staticAssets.ts#snapshotUiAssets` and
`packages/server/test/staticAssets.integration.test.ts#keeps its original UI after build output replacement (explicit override: %s)`.
Do not treat an older process's result as proof of this build.

Bump the project version once per PR relative to its base; bump again if already
published or handed over for testing. Never reuse a version for a different state.
Use `npm run version:set -- <x.y.z>` (preview with `--dry-run`) to synchronize
manifests, internal pins, lock metadata, app-version docs and Android health fixture.
`npm run version:check` validates synchronization; implementation is
`scripts/version-management.mjs#setVersion` and `scripts/version-management.mjs#checkVersions`.
Application and protocol identities are separate; protocol changes require deliberate
fixture regeneration. Release recovery is in [release.md](release.md).

## Database and seeding

`packages/server/src/db/database.ts#openPostboxDatabase` opens SQLite and runs
startup migrations. Use isolated temporary storage for migration/boot proof.
Before testing existing schemas, copy and verify a backup outside the checkout;
include the adjacent image store. Retained Question revisions own their media;
removing the current gallery does not authorize deleting historical blobs
(`packages/server/src/services/imageStore.ts#ImageStore`, [media guide](../question-images.md)).

There is no app-level login to seed (`packages/server/src/app.ts#createPostboxApp`).
Use synthetic Sessions, Questions and image fixtures with isolated storage and
push/exposure disabled. Tailnet/proxy reachability is the access boundary, including
Chat model spend and scoped repository reads
(`packages/server/test/security.test.ts#browser-origin and payload safety`,
`packages/extension/src/repositoryEvidenceTools.ts#createRepositoryEvidenceTools`).

## Android and evidence

Use the committed Gradle wrapper, an external SDK and a JDK supported by
`scripts/check-android.mjs#sdk` and `.github/workflows/ci.yml#android`.
Run `npm run check:android-protocol-contract` after schema changes and
`npm run check:android` for JVM/lint/APK proof. Review protocol, fixture and generated
Kotlin together; never hide drift. See [Android install](../../apps/android/README.md)
and [Android gotchas](android.md) for device proof limits.

Keep automatic memory off. Review durable knowledge as repository edits.
Direct-thread plans stay in the thread/PR; temporary ticket work is removed before
merge. Store evidence outside git, review it for private data and upload with
`evidence put <file> --ticket <ticket> --markdown`. Retain textual results because
links expire. [Verification](verify.md) lists the available checks and their limits.
