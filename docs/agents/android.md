# Android gotchas

Start with the [install guide](../../apps/android/README.md) and
[verification contract](verify.md). The app is independent of npm release identity:
read `versionName`/`versionCode` in `app/build.gradle.kts` and the protocol package
before reporting compatibility. Currently those are Android **0.6.2 (19)** and
protocol **0.1.12**. A root npm patch does not automatically bump the APK.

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

`questionchat/QuestionChatHttpClient.kt` and `QuestionChatEventTransport.kt` own
cancellable bounded I/O. `QuestionChatOwner.kt` alone owns selected-question
bootstrap, snapshot/event sequencing, reconnect and stale-generation rejection.
Open/buffer SSE before fetching the authoritative snapshot; reconnect must take a
new snapshot before applying events. Keep this separate from the dashboard state
stream. Backgrounding cancels work; resume reconstructs it from the live runtime.

Send, Steer and Stop share one unresolved operation. UUID command IDs survive only
in a single bounded RAM retry slot (8,000 characters for Send/Steer, ID only for
Stop). An ACK changes feedback, never transcript or lifecycle; its `turn`/`steer`
mode comes from the server. Missing, mismatched, cancelled or timed-out ACKs trigger
a fresh stream-first synchronization. Only then can **Retry command** explicitly
resend the same ID and payload; neither OkHttp nor reconnect replays commands.
Foreground pauses retain that ambiguous slot, while terminal resolution, key
replacement and disposal destroy it. Process recreation starts with an empty owner
and probes the private runtime. Terminal state blocks probe, activation, resume,
parse and late ACK work even when no snapshot exists yet.

EOF, failure and invalid/gapped frames close the old stream before reconnect.
Automatic retries wait 0.5, 1, 2, 4 and 8 seconds, then require explicit Retry;
backgrounding cancels the delay. A server that lost its transient Chat registration
is reattached idempotently before opening a fresh stream and snapshot. Stream opening has a 10-second deadline and the
fresh snapshot has a 15-second deadline. A 64-event synchronization buffer forces
resynchronization on overflow. `QuestionChatRecoveryTest` uses virtual time for
command races and lifecycle recovery; the repository privacy guard rejects retry
routes to persistence/logging and the workflow test checks the durable answer
store receives no Chat writes.

Chat transcript, composer, tools and rendered Markdown are in-memory state. They
must not enter SavedState, preferences, diagnostics or the encrypted Question
answer-draft store. `question/AndroidKeystoreQuestionDraftStore.kt` persists only
human answer drafts, excludes backups and degrades to in-memory editing on secure
store failure. These are different privacy contracts.

## Markdown and IME

`SafeMarkdown.kt` converts CommonMark into an app-owned finite model; Compose
renders it with inert HTML, image alt text and allowlisted HTTP(S) links. Keep
source/node/nesting/code limits, plain-text fallback and conflated off-main parsing.
Do not add WebView or network image loading to Question Chat Markdown; Question
image galleries have their own bounded loader/viewer.

`QuestionChatUi.kt` bounds the transcript with a weighted `LazyColumn` and gives
the bottom composer one IME inset ownership path. Duplicating outer `imePadding`
can double-consume space and push the composer out of view. Keep Send/Steer/Stop
in the same accessible action slot, 48dp starter hit targets and explicit partial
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
hardware/configuration as a coverage limit. On Coolify the only bootable
emulator is the software (TCG) API 26 AVD; see
[verification](verify.md#android-emulator-on-coolify) for its location, launch
command and limits. It covers native journeys, but not IME, TalkBack or performance. Do not claim native History or rename
parity until those destinations/operations exist. Plane follow-ups track the remaining
work: **POSTBOX-2** covers native History and session metadata parity;
**POSTBOX-3** covers cross-client and physical-device release evidence.
**POSTBOX-5** tracks the web UI showing Connected/"Question resolved" during a server
outage, found by L3 and predating this PR. **POSTBOX-4** tracks GitHub backlog
reconciliation so earlier requests retain an explicit disposition.
