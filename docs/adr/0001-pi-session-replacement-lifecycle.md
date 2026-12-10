# Pi Session Replacement Lifecycle

## Status

Accepted; retained during POSTBOX-1.

Pi Postbox treats durable decisions independently from the lifetime of a Pi turn or process. `/new`, `/resume`, `/fork`, `/clone`, quit, disconnect, and process death preserve unresolved Questions and unread Answers under their durable owner identity. `/reload` reconnects with that same owner identity and retains queue responsibility.

Before a session switch or fork, Postbox checks the current owner's active Questions and unread Answers. An interactive Pi client warns and asks for explicit confirmation; declining cancels only the navigation, so the guard is never inescapable. Ordinary shutdown marks the session offline and clears ephemeral waits and adapter resources without cancelling Questions or deleting Answers. For an ungraceful crash, the heartbeat lease first marks the owner stale and then offline; Postbox does not inspect transcripts, JSONL files, or PIDs.

## Consequences

Extension UI/status callbacks are session-scoped and disposable: shutdown deactivates the old scope before WebSocket close/reconnect events can fire. If Pi does not expose a durable session file, Postbox uses a per-session generated identity so `/new` still produces a distinct Postbox Session.

Creating an open Question does not retain an agent turn. Once persistence is acknowledged, a later abort of the originating tool signal—including turn compaction—does not cancel the durable Question. The owning Pi Session receives an Answer-available notification and must not poll status/list tools or `get_answer`.

Only the explicit `wait_for_postbox` tool blocks, publishes `waiting_for_postbox` to Postbox and parent status systems, and retains adapter capacity until it wakes or is cancelled. It is called once only when the human decision is the sole remaining blocker and all independent work is exhausted. Local `ask_user` and Herdr waiting behavior remain independent.

## Enforcement

Session navigation and shutdown enforcement: `packages/extension/src/index.ts#createPostboxNavigationGuard`,
`packages/extension/test/lifecyclePreservationContract.test.ts#preserves reload identity while shutdown clears only ephemeral adapter resources` and
`packages/server/src/services/sessionStore.ts#SessionStore`.
Durable transitions and explicit waiting: `packages/server/src/services/requestStore.ts#RequestStore`,
`packages/extension/test/postboxWaitContract.test.ts#retains each configured runnable slot until its waiting child wakes or is cancelled` and
`packages/extension/test/answerNotificationInbox.test.ts#serializes concurrent inbox writers without clobbering extension config`.
The instruction to wait only after exhausting independent work is agent workflow
policy; the product cannot inspect that condition.
