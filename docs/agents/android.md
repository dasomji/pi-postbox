# Android gotchas

Start with the [install guide](../../apps/android/README.md) and
[verification toolbox](verify.md). Read Android identity in
`apps/android/app/build.gradle.kts#defaultConfig` and protocol identity in
`packages/protocol/src/index.ts#PROTOCOL_VERSION` before reporting compatibility;
the root npm patch is independent (`scripts/version-management.mjs#setVersion`).

## Generated boundary and temporary Chat state

Treat `packages/protocol` schemas/fixtures as the wire source of truth. Run the
root generator/check; never hand-edit the generated Android contract. The app
checks health before state/actions/Chat/push/media and refuses incompatible endpoints.
Android keeps a verified server list and a unified inbox. The normalized URL is the
stable server identity; Question, session and project navigation keys are qualified
by that identity. Each server owns its own workflow, SSE stream and Chat owner.
Offline/incompatible endpoints cannot block compatible peers. The Activity's
`ConnectedInboxViewModel` retains inbox navigation and per-server owners across
configuration changes; foreground lifecycle pauses their streams and ViewModel
clearing disposes them. The Servers destination, server URL/label form fields
and gallery position use SavedState, while shared Chat settings edits and
Question Chat remain in memory. Notification navigation saves
its pending/consumed state so recreation cannot replay the original launch intent. Answer drafts retain
the existing URL + request ID encrypted keys. FCM payloads lack a server ID: resolve
push hints against each server's fresh state, never infer source from a request ID.
Notifications and prefetch caches must preserve peers when reconciling one server.
An emulator uses `10.0.2.2` for the host; a real device needs its reachable Tailnet
HTTPS URL. Loopback health is not proof of phone reachability.

Each dashboard state subscription owns a monotonic 45-second liveness watchdog.
Compatible `state` events, named `heartbeat` events and SSE comment lines reset
activity; unknown named events do not. Keepalives cannot extend the initial-state
deadline. Once either a heartbeat or comment has been observed, 45 seconds of silence
cancels the subscription, including on legacy comment-only servers. If state has
arrived but neither keepalive form has been observed, probe `/healthz` through the
stream's own OkHttpClient with a four-second whole-response deadline. A healthy
compatible response grants a three-minute grace period, then forces a reconnect;
state events cannot extend that grace. A heartbeat or comment immediately restores
the 45-second bound. Health success can use another socket/path and does not prove
the old stream is alive; it must never exempt a silent subscription forever.
Health/protocol versions alone do not advertise heartbeat support. The default
client also sends HTTP/2 pings every 15 seconds. Timeout cancels only that server's OkHttp
call and follows its reconnect path: Submit/Cancel stay disabled for that server,
its pending Questions/drafts stay visible, and peers remain usable. Close/restart
must cancel both watchdog and probe; late probes cannot change a new subscription.
`StateStreamLivenessTest` uses virtual time, an injected monotonic clock and
suspendable stream I/O, with no socket/port ordering or wall-clock sleeps. Subscribe
to replay=1 status flows before `start()` using `CoroutineStart.UNDISPATCHED`.

`apps/android/app/src/main/java/dev/pi/postbox/questionchat/QuestionChatHttpClient.kt#QuestionChatHttpClient` and `apps/android/app/src/main/java/dev/pi/postbox/questionchat/QuestionChatEventTransport.kt#QuestionChatEventTransport` own
cancellable bounded I/O. `apps/android/app/src/main/java/dev/pi/postbox/questionchat/QuestionChatOwner.kt#QuestionChatOwner` alone owns selected-question
bootstrap, snapshot/event sequencing, reconnect and stale-generation rejection.
Open/buffer SSE before fetching the authoritative snapshot; reconnect must take a
new snapshot before applying events. Keep this separate from the dashboard state
stream. Chat reuses the state stream's monotonic watchdog per subscription: the
initial named `heartbeat` advertises a 15-second interval, and valid heartbeats or
matching Chat events renew the 45-second deadline. Timeout cancels only that
binding's call and follows the owner's existing backoff and fresh snapshot path.
Heartbeats are consumed by the transport and never count as a live runtime event
for reconnect-budget reset; the owner's 60-second healthy ONLINE reset still
applies. It deliberately exceeds the 45-second silence bound, so a stream that
connects and then goes silent is cut before it can refill the budget. The Chat HTTP client sends HTTP/2 pings every 15 seconds.

The legacy Chat opening comment is not a periodic keepalive advertisement. Without
a named heartbeat, silence triggers a four-second compatible health probe and
at most three minutes of grace before reconnecting, as on the state stream.
Traffic cannot extend that grace. A heartbeat restores the normal silence bound.
Close, pause, replacement and disposal cancel the probe/watchdog along with the
stream. `QuestionChatLivenessTest` covers transport silence, cancellation,
legacy fallback, per-server isolation and owner reconnect/resync with virtual time.

Backgrounding closes stream/bootstrap/reconnect work; an already-dispatched
command may finish within its 70-second deadline while paused. Terminal resolution,
key replacement and disposal cancel it and reject stale ACKs.

Send and Steer share one unresolved operation. An authoritative running turn keeps
Stop available alongside Steer, even while a Send is unresolved; Stop supersedes
that Send and restores its text for review. UUID command IDs survive only in a
single bounded RAM retry slot (8,000 characters for Send/Steer, ID only for Stop).
A runtime failure releases the slot with a reviewable draft; it is not replayed.
An ACK changes feedback, never transcript or lifecycle; its optional `turn`/`steer`
mode comes from the server. Missing/future modes mean accepted with unknown mode.
Unmatched ACK IDs release the slot, restore the draft and resynchronize.

Ambiguous outcomes synchronize before offering explicit same-ID Retry. Retry and
Discard identify the operation and preview its text. Discard, a definitive Retry
rejection, or expiry returns the text to the draft with a warning that it may have
been sent. The four-minute retry deadline uses Android `SystemClock.elapsedRealtime()`
from **first** dispatch, so deep sleep counts toward expiry. Retry, foreground
entry and fresh-snapshot promotion each check the elapsed deadline independently
of the uptime-based coroutine delay. Foreground entry starts a fresh reconnect
budget as user intent. Retry, pause and rotation never extend the command deadline;
it expires before the server/extension default five-minute dedupe lifetime. No command replays
implicitly. A completed or changed authoritative turn clears an unconfirmed Stop;
a Stop retry is discarded only for a later user-message count or a completed
turn, so snapshot renumbering of the same messages preserves it.

Key changes retain only bounded text drafts for up to eight released Question
keys in RAM (at most 16,002 characters each when restoring alongside a newer draft);
command IDs and transcripts are released. Plain unsent drafts retain their ordinary
status rather than acquiring an unconfirmed-send warning. A restored superseded
Send/Steer draft clears when a user message with its command ID is observed. A combined draft must be shortened to
8,000 characters before sending. Disposal and process recreation retain no local
Chat state. Terminal state blocks probe, activation, resume, parse and late ACK
work even when no snapshot exists yet. Owner/command diagnostic strings redact
private data.

EOF, failure and invalid/gapped frames close the old stream before reconnect.
Consecutive failed retries wait 0.5, 1, 2, 4 and 8 seconds, then require explicit
Retry. An ONLINE snapshot alone does not reset that budget: the stream must remain
online for 60 seconds (longer than the 45-second silence bound) or deliver a
live runtime event. Rapid snapshot/EOF cycles
therefore exhaust the budget. Backgrounding cancels the delay. A `chat_not_started` result requires
explicit **Start Chat**; discovery/reconnect cannot silently create a new runtime.
Stream opening has a 10-second deadline and the fresh snapshot has a 15-second
deadline. A 64-event synchronization buffer forces resynchronization on overflow.
`QuestionChatRecoveryTest` uses virtual time for expiry, command races and lifecycle
recovery. The repository privacy guard covers recovery and Question UI/ViewModel
code, including fully qualified sink calls. The workflow test checks the durable
answer store receives no Chat writes.

Suggested-option review belongs to the Question workspace shell, not the Chat
transcript. Review immediately returns to Question and retains a server-qualified
request/value/token in RAM. The exact option value must appear in an independently
authoritative pending Question within **10 seconds** (elapsed realtime, including
sleep). An unclaimed ready target expires after another **three seconds**; claims
check elapsed time even if a coroutine timer has not run. Duplicate pending taps
do not extend either deadline; tapping an expired suggestion starts an explicit retry. Waiting and timeout are visible;
**Refresh and retry** starts a fresh bounded attempt and explicitly fetches Question
state. Late convergence after timeout requires that retry before moving focus.
Never add an option, select it or submit from Chat state. Preserve the complete
human draft; ordinary authoritative reconciliation alone removes invalid selections.

The ready row scrolls into view, then claims its token against the live owner and
requests focus without another suspension. A user-interrupted scroll consumes the
intent without moving focus; cancelled/disposed effects cannot claim it. Selecting
the Chat tab cancels review, including when convergence has not happened yet. A stale claim cannot move focus. Its local
highlight lasts at most **two seconds**, with a polite “Ready to review. No answer
submitted.” announcement appended to its selected/checked state; tab recreation
cannot replay a consumed token. Timeout text reflects whether the exact option has
since arrived, while focus still requires an explicit retry. Key/server
changes, terminal/disappearing Questions, protocol mismatch,
removed ready values and disposal cancel pending review. Acknowledgements/retries
must match both the original server-qualified key and unique attempt token; a stale
callback cannot consume a replacement. Review targets and timers are never saved.
JVM tests use virtual time and an injected elapsed clock; Compose tests cover focus,
rich option semantics, bounded highlight, live status and explicit retry labels.
The dashboard state collector inherits the owner's dispatcher (Main in production),
so reconciliation and focus claims stay on one thread. Test streams yield to their
collector rather than relying on unconfined inline processing.
Physical-device TalkBack output still needs separate evidence.

Chat transcript, composer, tools and rendered Markdown are in-memory state. They
must not enter SavedState, preferences, diagnostics or the encrypted Question
answer-draft store. `apps/android/app/src/main/java/dev/pi/postbox/question/AndroidKeystoreQuestionDraftStore.kt#AndroidKeystoreQuestionDraftStore` persists only
human answer drafts, excludes backups and degrades to in-memory editing on secure
store failure. These are different privacy contracts.

## Markdown and IME

`apps/android/app/src/main/java/dev/pi/postbox/questionchat/SafeMarkdown.kt#SafeMarkdownParser` converts CommonMark into an app-owned finite model; Compose
renders it with inert HTML, image alt text and allowlisted HTTP(S) links. Keep
source/node/nesting/code limits, plain-text fallback and conflated off-main parsing.
Do not add WebView or network image loading to Question Chat Markdown; Question
image galleries have their own bounded loader/viewer.

`apps/android/app/src/main/java/dev/pi/postbox/question/QuestionChatUi.kt#QuestionChatPanel` bounds the transcript with a weighted `LazyColumn` and gives
the bottom composer one IME inset ownership path. Duplicating outer `imePadding`
can double-consume space and push the composer out of view. Keep Send/Steer/Stop
in accessible 48dp action slots, 48dp starter hit targets and explicit partial
Stopped/Interrupted labels. The note editor has its own keyboard/scroll behavior;
check both entry surfaces when changing insets.

The committed `QuestionChatImeGeometryTest` uses a bounded real-keyboard probe and
may skip on a headless emulator that never exposes the IME. A passing suite with
that skip is not keyboard-visible evidence. `QuestionChatEvidenceCaptureTest`
requires an explicit evidence prefix; its default skip is intentional. Preserve
these limits when reporting proof; no fabricated keyboard screenshot.

## Remaining device proof

Historical emulator/gallery tests and an ADR-recorded user confirmation do not
prove this checkout's full release journey. Physical-device TalkBack, maximum-image
memory use, rotation/Back/gestures, IME, notification permission/tray/tap routing and
FCM delivery need explicit coverage with the exact tested build. Record any missing
hardware/configuration as a coverage limit. Host capabilities must be checked live through T3 device tools; do not infer them
from historical emulator runs. Check the actual destinations before claiming native feature parity; legacy
follow-up ticket descriptions are not evidence of current behavior.

## Enforcement references

Server isolation/navigation: `apps/android/app/src/main/java/dev/pi/postbox/server/ConnectedInboxViewModel.kt#ConnectedInboxViewModel`.
Liveness/probes: `apps/android/app/src/main/java/dev/pi/postbox/protocol/StateStreamWatchdog.kt#StateStreamWatchdog`,
`apps/android/app/src/test/java/dev/pi/postbox/protocol/StateStreamLivenessTest.kt#StateStreamLivenessTest`,
`apps/android/app/src/test/java/dev/pi/postbox/questionchat/QuestionChatLivenessTest.kt#QuestionChatLivenessTest`.
Command retry/recovery/draft limits: `apps/android/app/src/main/java/dev/pi/postbox/questionchat/QuestionChatOwner.kt#QuestionChatOwner`,
`apps/android/app/src/test/java/dev/pi/postbox/questionchat/QuestionChatRecoveryTest.kt#QuestionChatRecoveryTest`.
Suggested-option timers and focus: `apps/android/app/src/main/java/dev/pi/postbox/questionchat/QuestionChatWorkspaceShell.kt#QuestionChatWorkspaceShell`,
`apps/android/app/src/test/java/dev/pi/postbox/questionchat/QuestionChatWorkspaceShellTest.kt#QuestionChatWorkspaceShellTest`,
`apps/android/app/src/androidTest/java/dev/pi/postbox/question/QuestionChatUiTest.kt#QuestionChatUiTest`.
RAM/privacy boundary: `packages/server/test/androidChatRecoveryPrivacy.test.ts#has no retry data routes into durable drafts, settings, push, notifications or server storage`,
`apps/android/app/src/test/java/dev/pi/postbox/question/QuestionWorkflowQuestionChatTest.kt#QuestionWorkflowQuestionChatTest`.
Markdown and keyboard: `apps/android/app/src/test/java/dev/pi/postbox/questionchat/SafeMarkdownParserTest.kt#SafeMarkdownParserTest`,
`apps/android/app/src/androidTest/java/dev/pi/postbox/question/QuestionChatImeGeometryTest.kt#QuestionChatImeGeometryTest`,
`apps/android/app/src/androidTest/java/dev/pi/postbox/question/QuestionChatEvidenceCaptureTest.kt#QuestionChatEvidenceCaptureTest`.
Emulator networking and hardware limitations require live host/device verification;
they are not product guarantees.
