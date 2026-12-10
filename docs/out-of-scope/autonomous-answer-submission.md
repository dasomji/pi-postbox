# Autonomous Answer submission

Decider: agent: gpt-6.1-sol, high, Codex harness. Retained the existing non-goal
during contract adoption; the historical source does not identify its original
human decider.

The human submits the authoritative Answer. Question Chat may explain, read
bounded repository evidence and append a server-validated proposed option. It
cannot select, submit, cancel, expire or otherwise resolve the Question. Proposed
options do not change a human's current selection or unblock the owner by themselves.

Keeping advice separate from decision authority preserves the reason the coding
agent requested human input. The normal Answer path retains concurrency checks
and first-terminal-transition behavior; Chat has no shell or mutation tools.

Sources: [accepted Chat boundary](https://github.com/dasomji/pi-postbox/blob/1529347528fda310869ed6221af2c136e589260d/docs/brainstorms/2026-07-17-postbox-question-chat-grill.md#proposed-answers),
[explicit non-goals](https://github.com/dasomji/pi-postbox/blob/1529347528fda310869ed6221af2c136e589260d/docs/prd/postbox-question-chat.md#out-of-scope),
[runtime tool allowlist](../../packages/extension/src/questionChatRuntime.ts),
[authoritative proposal tests](../../packages/server/test/requestStoreProposal.test.ts).

Enforcement: `packages/extension/src/questionChatRuntime.ts#isQuestionChatTool`,
`packages/extension/src/repositoryEvidenceTools.ts#REPOSITORY_EVIDENCE_TOOL_NAMES`,
`packages/server/src/services/requestStore.ts#RequestStore` and
`packages/server/test/requestStoreProposal.test.ts#atomically appends an authoritative, answerable option without persisting Chat internals`.
