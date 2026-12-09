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
