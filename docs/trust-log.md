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

## 2026-12-10 · Kitchen contract v5 migration
- Case: bring the repo to kitchen contract v5 (agent docs, verification toolbox, trust log); merging publishes npm 0.5.41, a public release requiring Daniel's per-PR approval.
- Proposal: the agent's migration gap list and the verification toolbox listed in the PR.
- Decision: Daniel, "Alle aktiven jetzt" (migrate all active repos now), "Pauschal, Abweichungen im PR" (accept each proposed toolbox, objections in the PR) and "Du, nach CI + Review" (the orchestrating agent merges after green CI and a clean cross-family review); T3 thread of 2026-12-10.
- Scope: this migration PR; merged by the orchestrating agent after green CI on the head, a clean cross-family review with nothing weakened, and the deploy check afterwards.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/140

## 2026-12-10 · Remove main branch protection
- Case: remove GitHub's leftover branch protection from the old squash-only setup. GitHub no longer enforces required checks; merge G4's exact-head verification enforces the CI gate.
- Proposal: agent; remove the obsolete branch protection, following migration decision 2b.
- Decision: Daniel, "Branch-Schutz entfernen"; T3 migration thread of 2026-12-10, recorded in DECISIONS.md item 2b.
- Scope: this migration PR; the parent thread removed main branch protection on 2026-12-10 and saved a pre-change snapshot outside the repository in the kitchen repo-settings logs.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/140

## 2026-11-05 · Historical npm-publishing merge approval
- Case: approve a merge that publishes the public npm package; the historical record does not identify the individual PR.
- Proposal: none recorded.
- Decision: Daniel approved the npm-publishing merge. The historical record says, verbatim: "Daniel approved npm-publishing merges on 2026-11-05 and 2026-11-06". His exact approval words for this date are not recorded in that source.
- Scope: the historical approval on 2026-11-05, not a standing permission for future releases.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/120

## 2026-11-06 · Historical npm-publishing merge approval
- Case: approve a merge that publishes the public npm package; the historical record does not identify the individual PR.
- Proposal: none recorded.
- Decision: Daniel approved the npm-publishing merge. The historical record says, verbatim: "Daniel approved npm-publishing merges on 2026-11-05 and 2026-11-06". His exact approval words for this date are not recorded in that source.
- Scope: the historical approval on 2026-11-06, not a standing permission for future releases.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/120

## 2026-11-06 · Historical KITCHEN-27 single-user sign-off
- Case: allow merges of single-user services without asking on each occasion.
- Proposal: none recorded.
- Decision: Daniel, "kitchen 27: yes, you are allowed to merge single-user services without asking me"; KITCHEN-27 sign-off preserved in the historical Single-user opt-in section.
- Scope: single-user services as authorized on 2026-11-06; public releases returned to per-PR approval on 2026-11-07.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/120

## 2026-11-07 · Historical return to per-PR public-release approval
- Case: public releases are irreversible; recovery requires a newer release containing the revert.
- Proposal: none recorded.
- Decision: Daniel returned public releases to per-PR approval. The historical record says, verbatim: "The 2026-11-07 decision put public releases back to per-PR approval." His exact decision words are not recorded in that source.
- Scope: public releases, including npm publication triggered by a merge; this superseded the earlier broader permission for those releases.
- Rule: none.
- Link: https://github.com/dasomji/pi-postbox/pull/120
