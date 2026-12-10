# Release health and recovery

## Before handoff

Bump once per PR with `npm run version:set -- <x.y.z>` and never reuse a version
for a different repository state (`scripts/version-management.mjs#setVersion`,
`scripts/version-management.mjs#checkVersions`). Do not publish manually during verification.
The migration owner handles review and merge authority through the installed
kitchen trust register; this guide grants no permission.

## Publish health

After an authorized merge, inspect the merge commit's CI and resulting Publish
workflow. Successful eligible main CI triggers publication of the tested revision;
PR, failed, cancelled and superseded completions cannot release
(`.github/workflows/publish.yml#workflow_run`,
`scripts/test/check-full.test.mjs#publishing accepts only successful same-repository main CI at its own SHA`).

Require the Publish run to succeed and verify that
`npm view @wienerberliner/pi-postbox version` shows the expected version. A superseded
merge is covered by the later merge's release; its intermediate version is skipped.
Compare the exact release's registry `gitHead` with its tested SHA when diagnosing
reruns. A published version skips only for the same SHA, lookup errors fail closed,
and the workflow refuses moving npm latest backwards
(`scripts/test/check-full.test.mjs#registry guard skips only the same published commit and fails closed on lookup errors`,
`scripts/test/check-full.test.mjs#latest guard compares semantic versions and refuses a backwards release`).
OIDC publication is confined to the workflow; do not introduce agent npm credentials
(`.github/workflows/publish.yml#publish`).

## Rollback

Open a revert PR restoring the affected code/docs and choose a newer patch version
unused by any repository state, test handoff or npm release. Synchronize root,
workspace and lockfile metadata with the version command, run the same applicable
gates and hand it back for the required approval. The subsequent authorized merge's
successful CI publishes a newer patch containing the revert; an already published
version cannot be reused. Never unpublish or publish manually; deprecation needs
Daniel's decision. Version checks and registry guards are cited above.

For database/lifecycle/media changes, reverting code cannot restore deleted or
transformed records. Establish an isolated migration proof and verified backup/
restore plan before touching existing state (`packages/server/src/db/database.ts#runMigrations`,
`packages/server/src/services/imageStore.ts#ImageStore`). This release rollback
procedure does not authorize data repair, secret changes or production exposure.
