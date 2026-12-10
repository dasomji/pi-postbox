# Fresh Question Chat and shared defaults

## Status

Accepted 2026-09-10. Supersedes the exact-fork-only context construction and inherited
model policy in the [Question Chat PRD](https://github.com/dasomji/pi-postbox/blob/1529347528fda310869ed6221af2c136e589260d/docs/prd/postbox-question-chat.md),
[earlier fork research](https://github.com/dasomji/pi-postbox/blob/1529347528fda310869ed6221af2c136e589260d/docs/research/2026-07-17-postbox-question-fork-chat.md)
and [checkpoint recommendation](https://github.com/dasomji/pi-postbox/blob/1529347528fda310869ed6221af2c136e589260d/docs/research/2026-09-10-question-chat-checkpoints.md).
Those source requirements are superseded by this ADR; surviving historical
compatibility notes describe past releases, not current activation policy.

Question Chat creates a fresh private Pi session from the selected Question's current revision, prompt, ambiguity and options. The interviewer helps the human understand that decision; it does not inherit the originating agent's transcript or resolve the Question. The human still submits an Answer through Postbox. Repository tools retain their existing read-only boundaries.

Model and effort defaults live in the server SQLite database. Web and Android expose Settings, fetch the same record and save with an expected revision. A stale write returns 409. Screens refresh while foregrounded and retain unsaved drafts when another device changes the settings. The installation has no app-level user accounts, so these are shared defaults for the user of that server, not per-device preferences.

An empty model setting delegates to the chat host's configured Pi default; an explicit provider/model ID must be available and authenticated there. Unavailable explicit models fail rather than silently falling back. Pi adjusts effort to model capabilities and the snapshot reports the effective effort. Settings changes apply to newly created chats; recovered chats retain their saved model and effort.

The extension continues to host the runtime and hold credentials. Fresh context removes dependence on the source transcript and checkpoint, but does not add an always-on runtime host: offline extensions cannot serve chat. Version-2 recovery manifests preserve fresh chats across reload, including the initial question seed before the first model response. Old exact-fork manifests are discarded rather than mislabeled as fresh chats.

Settings loads `GET /api/settings/models` on opening (and Android resume). This reads the server user's Pi authenticated model catalog, including custom models, using the same offline catalog policy as fresh chats. It does not start a Pi session or expose credentials. Deployments with remote chat hosts must keep their Pi model configuration aligned with the server; activation still checks availability on the actual chat host. A missing selected model is retained as a disabled `(legacy)` option with a warning. Catalog failures show a retryable error instead of treating every model as removed.

Historical acceptance: Daniel confirmed the Android presentation and note-editor
keyboard behavior on a physical device on 2026-09-10. This is not proof for a new build.

## Enforcement

Fresh context/recovery/model selection: `packages/extension/src/questionChatRuntime.ts#PiQuestionChatRuntimeAdapter`,
`packages/extension/src/questionChatRecoveryStore.ts#QuestionChatRecoveryStore` and
`packages/extension/test/questionChatRuntime.test.ts#creates one fresh question-only session without reading the source or spending model capacity`.
Shared defaults, optimistic revision and model catalog:
`packages/server/src/services/settingsStore.ts#SettingsStore`,
`packages/server/src/services/modelCatalog.ts#loadAvailableChatModels`,
`packages/server/test/settings.test.ts#shares saved defaults between devices, rejects stale writes, and survives restart`.
Android settings and note editor: `apps/android/app/src/main/java/dev/pi/postbox/MainActivity.kt#MainActivity`.
The dated physical-device confirmation is historical evidence, not proof for a new build.
