# Pi Postbox Android developer install

This is a developer-installable native Android client for several Postbox servers reachable from your Tailnet. It is intentionally outside the npm package/workspace release path.

## Build and test

Install JDK 17 and Android SDK (compile/target 36, minimum 26) first, then run from the repository root:

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"

cd apps/android
./gradlew test assembleDebug lintDebug
```

The debug APK is written to:

```text
apps/android/app/build/outputs/apk/debug/app-debug.apk
```

## Install on a real device

Enable Developer Options and USB or Wireless debugging, then confirm the device is visible:

```bash
adb devices
```

Install or replace the debug build:

```bash
adb install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
```

If you are already inside `apps/android`, use:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Server URL guidance

For a real phone or tablet, enter the Tailnet HTTPS URL for the Postbox server, for example:

```text
https://postbox.your-tailnet.ts.net/
```

The app verifies the server with `GET /healthz` before saving the URL. Keep the existing Tailnet-private trust model: do not expose the Postbox server publicly for this prototype.

Android 0.6.5 (build 22) supports Postbox protocol 0.1.13 exactly. The app displays this identity before and after connection, rechecks saved endpoints, and blocks state, Answer, cancel, refresh, Question Chat, and push registration when the active endpoint reports missing or different protocol evidence. Regenerate the shared contract with `npm run generate:android-protocol-contract`; CI uses `npm run check:android-protocol-contract` plus Android unit/lint/assembly gates to reject drift.

## Multiple servers and offline decisions

First-run onboarding verifies and adds the first server. Open **Settings → Servers**
to verify and add more, edit optional display labels, re-verify a saved endpoint,
remove a server, or open that server's shared Question Chat settings. After an answer, the app advances to the oldest pending Question across all servers
unless you navigated elsewhere while submission was in flight. The unified
inbox shows pending Questions from every server; labels (or host names) identify
the source when several are configured. Each server has its own health check,
state stream, reconnect loop and compatibility status. Failed health checks use
exponential backoff with jitter (up to 30 seconds), including protocol mismatches;
an upgraded server recovers automatically, including after background/foreground
transitions; refresh also rechecks an incompatible server. The all-connected state stays quiet;
an offline Question explains the disabled controls beside Submit and Cancel. Compatible servers may use
different application versions and build IDs.

Upgrades migrate the existing verified URL into the server list once. The normalized
URL is the stable server identity, so existing encrypted answer drafts remain
readable without rewriting their keys. Removing the last server returns to onboarding;
it does not resurrect the legacy URL. Changing an endpoint means removing it and
adding its newly verified URL. Adding an alias of an already configured server
is refused using the health response's instance ID, so alternate host names do
not create duplicate queues. Existing endpoints are probed concurrently with short
timeouts; live identity overrides cached identity. A corrupt saved-list payload
is preserved under a private recovery key before migration replaces it.

While a Question's server is offline, Submit, Cancel and queue dismiss are disabled.
The Question stays pending, its draft stays editable, and a fresh connected state
re-enables decisions. Another server can continue receiving answers during the outage.
Question Chat and image requests always use the selected Question's source server.
Chat transcripts and composers remain in memory only. Native History is still pending.

## Reviewing an option suggested in Question Chat

**View in Question** returns to the answer form without changing your selected
values or Note. Android waits up to 10 seconds for the suggested option's exact
value in Question state. It never creates an option from Chat output. If the
option is delayed, the form shows syncing status; after the deadline, use
**Refresh and retry** to fetch Question state and try again. A late update does
not move focus until you retry; the status tells you when the option has arrived.
Tapping **View in Question** again after timeout also retries.

When the option is available, Android has three seconds to scroll to it and focus
it once; an unclaimed target expires and offers retry. Returning to the Chat tab
cancels review. Scrolling yourself interrupts the jump and consumes the review
intent without taking focus. A focused option is highlighted for two seconds with “Ready to review. No answer submitted.” You still choose
an option and submit through the ordinary Question form. The full description,
impact and **Suggested in Chat** badge come from Question state. Switching
Questions or servers, resolving the Question or ending the app process discards the
review target. Your human answer draft follows its normal secure storage rules.

## Emulator localhost fallback

Android emulators cannot reach the host machine at `localhost`. If the Postbox server is running on the development machine and you are testing in an emulator, use `10.0.2.2` as the host, for example:

```text
http://10.0.2.2:45795/
```

Prefer the Tailnet HTTPS URL for real-device evidence; use the emulator fallback only for local development.

## Notifications and FCM push

The native app does not reuse browser Web Push subscriptions. Two notification paths share the same notifier and server-qualified Question identities, so the same question does not produce duplicate per-question notifications:

1. **In-app observation**: while the connected question screen is active, fetched/SSE state snapshots are observed and newly seen pending request ids post one Android local notification.
2. **FCM push (app closed or backgrounded)**: when Firebase is configured, the app registers its FCM token with every configured, compatible Postbox server, and each server pushes new pending questions as data-only FCM messages that `PostboxFirebaseMessagingService` renders through the same notifier. The current push payload contains no server identity, so the app verifies health and
   fetches each server's authoritative state before posting or resolving notifications.
   A failed or incompatible server is isolated; its last known notifications remain
   until a fresh snapshot can reconcile them. Each lookup has bounded connect/read/call
   timeouts and an eight-second per-server deadline that cancels the underlying
   socket call, including reads after response headers. Servers run concurrently and a
   healthy source posts immediately without waiting for a sleeping peer. This can delay a notification while
   its source is unreachable; the app never guesses a source from a request ID.

In addition to per-question notifications, every authoritative pending snapshot maintains one quiet, ongoing summary notification for the complete Android queue. The summary carries the pending count with Android's standard `setNumber` metadata and drives the launcher app-icon badge when the launcher supports notification badges. Launchers and OEMs control the presentation: some display the number and others display only a dot. Resolving the final pending question removes the summary and badge source.

Pending-notification state lives in private app storage independently of the
summary channel. Disabling or dismissing the summary cannot erase another server's
Question notifications. Summary extras and notification tags use opaque hashes,
not server URLs. Each reconciliation atomically prunes servers no longer configured;
late push snapshots cannot restore removed entries. Notification ledger and mismatch
evidence preferences are excluded from backup and device transfer. A per-server “Postbox update required” alert records protocol
evidence and opens its details; unchanged evidence does not repeatedly alert or rewrite storage. A healthy recovery
rearms alerts if the same mismatch occurs again.

All notification content is privacy-preserving and omits Question prompts. Notification IDs, deep links and the prefetch cache include server identity, so identical request IDs on two servers remain distinct. Removing a server stops its stream, clears its notifications/cache and queues its FCM token unregistration using the existing DELETE endpoint.
Failed deletions persist privately and retry with bounded I/O and backoff (up to
five minutes) while the process remains alive; subsequent app launches or push
handling resume the queue. Entries expire after 100 attempts or seven days. The
configured server list is rechecked immediately before deletion; re-adding a URL
cancels its queued deletion and registration waits for any in-flight deletion to
finish. Token-bearing retry storage is excluded from backup.

Tapping a per-question notification reopens the app and selects that Question if it is still present in the latest observed state; tapping the summary opens the app.

On Android 13+, the app requests `POST_NOTIFICATIONS` and gates posting on the runtime permission. If permission is denied—or launcher/channel badges are disabled—the notification-backed launcher badge is unavailable, but the question workflow remains usable: loading, viewing, answering, and cancelling Questions are not blocked.

### Firebase setup

FCM needs per-developer Firebase artifacts that are not committed:

1. Create a Firebase project at <https://console.firebase.google.com> and add an Android app with package name `dev.pi.postbox`.
2. Download `google-services.json` into `apps/android/app/` (gitignored). The Gradle build applies the `google-services` plugin only when this file exists, so builds without it still work — they just never initialize Firebase and fall back to in-app notifications only.
3. In Firebase project settings → Service accounts, generate a service-account key JSON and start the Postbox server with `--fcm-service-account /path/to/key.json` (or `PI_POSTBOX_FCM_SERVICE_ACCOUNT`). See [configuration](../../docs/configuration.md#android-push-notifications-fcm).

Token registration happens independently for each configured server whenever the connected question workflow starts, and again on FCM token rotation.

## Evidence limitations

Automated gates include JVM tests, Gradle build/lint and debug APK assembly.
Historical emulator tests and user confirmation of selected UI behaviors are not
proof of the current checkout's full release journey. Emulator or real device
smoke requires a selected device, a reachable Tailnet HTTPS Postbox URL and suitable
hardware/KVM availability. Report the exact build, device and any skipped IME,
TalkBack, notification or memory checks; see the [Android guide](../../docs/agents/android.md).

## Shared chat settings

Open **Settings → Servers → Chat settings** for the relevant server to choose the model ID and effort for new Question Chats. These defaults live on the selected Postbox server and are shared with the web UI. Settings refresh while foregrounded; unsaved edits are retained, and stale saves require reloading the server values. Fresh chats receive only the selected question and options, without the originating transcript.

## Contributor routing

Use the [glossary](../../GLOSSARY.md), [development guide](../../docs/agents/development.md),
[Android gotchas](../../docs/agents/android.md) and [verification contract](../../docs/agents/verify.md).
Android versionName/versionCode come from `app/build.gradle.kts`; the shared
protocol package owns compatibility. The npm package version is independent.

The dashboard stream detects 45 seconds without state, named SSE heartbeats or
keepalive comments and reconnects that server independently. For servers sending
neither keepalive form, a bounded health probe through the same HTTP client grants
at most three minutes before reconnecting. During reconnect, pending Questions and
answer drafts remain visible, while Submit/Cancel wait for fresh compatible state;
other servers remain usable. See the [stream contract](../../docs/protocol.md).
