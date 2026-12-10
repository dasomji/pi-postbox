# Trust log

Precedents and actions under trust rules for pi-postbox, newest last. Format and
rules: the kitchen `trust` skill (repo-contract K7).

## 2026-12-09 · Merging #139 (glob 13.0.7 with the required version bump)
- Case: dependency fix glob 13.0.6 → 13.0.7 (advisory, LOW). Because every PR here must bump the package version (POSTBOX-13), the diff also moves 0.5.39 → 0.5.40 in manifests, lockfile, `README.md`, `docs/protocol.md` and the Android contract fixture, so the dependency-merge rule did not cover it. Affected: public npm users; the merge publishes 0.5.40; noticed through CI and the publish run; undone by a revert and 0.5.41 (a published version stays).
- Proposal: audit run 2026-12-09 and the agent in the "Audit-Entscheidungen" thread: merge.
- Decision: Daniel, in the "Audit-Entscheidungen" thread: "Ja, mergen".
- Scope: this PR and its npm publish.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/139

## 2026-12-10 · Contract adoption verification toolbox
- Case: contract adoption changes agent guidance and verification tooling for a public npm package. Existing hook, CI, packaging and Android gates must remain effective; publication remains the parent's responsibility after review.
- Proposal: implement the repository-specific toolbox in the migration gap list, with full check logs, the kitchen reference checker and explicit device/network coverage limits.
- Decision: Daniel, standing migration instructions in IMPLEMENT.md: "implement the toolbox your gap list proposes (check:fast, check:full, declared absences with reasons). List it in the PR; Daniel objects only where he disagrees. Never remove, skip or weaken an existing test, hook, CI job or gate."
- Scope: Daniel's standing permission of 2026-12-10 for this migration; no merge or publication permission.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/compare/main...kitchen/contract-v5
