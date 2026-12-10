# Pi Postbox deployment with Tailscale and lizardtail

For terminology see [GLOSSARY](../GLOSSARY.md). Contributors use the
[development](agents/development.md) and [verification](agents/verify.md) guides.

Pi Postbox v1 is a plain local HTTP service with automatic Tailnet-private Tailscale Serve convenience for the common private-dashboard workflow. Tailscale exposure is best-effort and non-clobbering; lizardtail remains a useful external wrapper for custom workflows.

## Security boundary

V1 intentionally uses a **Tailscale-only** trust boundary with **no app-level authentication**. Anyone who can reach the Postbox HTTP service can see sessions/questions/history and can submit answers, cancel requests, or rename machines/projects. Postbox rejects cross-origin browser state-changing requests and browser-origin extension WebSockets unless the `Origin` host matches the service host; this reduces malicious-page browser pivots but does not authenticate users or devices.

Question Chat adds model spend and scoped read-only repository evidence. Its interviewer receives only bounded custom read/grep/find/list tools rooted at the originating Git worktree (or cwd outside Git), with ignored/secret/out-of-scope paths denied and no shell or mutation tools. Treat Tailnet reachability as permission to trigger that bounded capability as well as to view and resolve Postbox Questions.

Recommended deployment rule:

- Bind `pi-postbox-server` to `127.0.0.1` or a private Tailnet-only interface.
- Use the built-in Tailnet-private Tailscale Serve path or expose it separately with lizardtail/Tailscale.
- Do not bind it to a public internet interface without an external auth/reverse-proxy layer.
- Access the dashboard through one canonical URL; cross-origin POST/WebSocket attempts are rejected by the server.

## Run the server locally

From a checkout:

```bash
npm install
npm run build
node packages/server/dist/cli.js
```

For manual shell use from the public package, install the global CLI first:

```bash
npm install -g @wienerberliner/pi-postbox
pi-postbox-server
```

With npm 12, dependency install scripts are blocked by default. Before starting
the global server, explicitly build its native SQLite addon:

```bash
npm --prefix "$(npm root -g)/@wienerberliner/pi-postbox/node_modules/better-sqlite3" run install
```

For a checkout, use `npm --prefix node_modules/better-sqlite3 run install` after
installing dependencies and before smoke verification/startup. For a Pi-managed
install, use its actual package directory plus `node_modules/better-sqlite3` as
the prefix. Repeat after an update if npm blocks the script again or SQLite
bindings fail to load. This runs only that addon's install command and changes
no repository/global install-script policy.

This is separate from `pi install npm:@wienerberliner/pi-postbox`, which installs Pi resources and bundled package-local autostart support but does not add `pi-postbox-server` to `PATH`.

The installed server uses the `production` profile: it binds to `127.0.0.1`, uses fixed canonical port `32187`, stores data in `~/.pi-postbox/postbox.sqlite`, and publishes `~/.pi-postbox/active-local/server.json`. If the configured port is already in use, startup fails instead of changing the local and Tailnet URLs. Use `--port` / `PI_POSTBOX_PORT` only to configure a deliberate stable alternative.

After binding, startup tries automatic Tailnet-private Tailscale Serve for the configured bound port. It inspects `tailscale serve status --json` first and only mutates when the matching HTTPS port is free or already points at the same Postbox target. Disable this with `--no-tailscale` or `PI_POSTBOX_TAILSCALE=off`.

## Production lifecycle (systemd or launchd)

Use a supervisor for an always-available installation. Extension autostart is a
convenience fallback: `spawn`/`unref` does not restart a crashed process or start
one after reboot. Tailscale Serve retains its mapping independently; a missing
backend can therefore return HTTP 502 even when the mapping looks correct.

SIGTERM, SIGINT and the loopback `/admin/shutdown` endpoint drain state and
Question Chat event streams, pending Chat commands and extension WebSockets before
closing SQLite (including its normal WAL checkpoint). WebSocket peers get a
250 ms close-handshake grace period before termination; disconnect bookkeeping is
persisted before the database closes. Clients treat this as a disconnect and can
reconnect when the server returns. Shutdown normally exits successfully; a close
failure or a five-second shutdown timeout is logged and exits non-zero so the
supervisor can report or recover from it.

Use **Node >=22.19.0** and the same package copy installed for Pi. A global npm
installation is optional; the usual `pi install` copy can install its service directly:

```bash
pi install npm:@wienerberliner/pi-postbox
node ~/.pi/agent/npm/node_modules/@wienerberliner/pi-postbox/packages/server/dist/cli.js service install --dry-run
node ~/.pi/agent/npm/node_modules/@wienerberliner/pi-postbox/packages/server/dist/cli.js service install
node ~/.pi/agent/npm/node_modules/@wienerberliner/pi-postbox/packages/server/dist/cli.js service status
```

Use the actual package path if your Pi installation uses another location. In the
commands below, `pi-postbox-server` means this same CLI (invoke it with `node` and
its full path if it is not on PATH). Installation from a development checkout is
refused unless `--force` is supplied; this avoids tying production to disposable
worktree build output. `--force` prints a warning and deliberately overrides this
boundary as well as foreign-file protection.

`service install|uninstall|status [--dry-run] [--force] [--no-tailscale] [--node /absolute/path/to/node]` renders
for the current OS, writes/removes only the user service file (and creates the
production working directory and macOS log directory on install), and prints
exact supervisor commands.
It **never executes those commands**, opens SQLite, modifies images, or stops an
existing process. `status` reports file ownership and inspection commands; it does
not claim that a service is running. It warns if a managed definition differs
from the current render or its pinned Node/CLI paths are missing/inaccessible.
Dry runs write nothing. Reinstallation is idempotent and prints restart commands
for an existing managed definition (systemd restart; launchd bootout/bootstrap). A foreign file requires inspection and `--force` to replace/remove;
a symlink or non-regular service file is always refused.

The definition pins the absolute Node executable and installed CLI. Homebrew
Cellar Node paths are mapped to the stable `/opt/homebrew/opt/<formula>/bin/node`
(or `/usr/local/opt/...`) only when that symlink resolves to the same binary.
Use `--node /absolute/path/to/node` to retain another deliberate stable symlink
or runtime path; the helper executes that Node to verify its version. A versioned
mise path must remain installed until you regenerate the definition before pruning
it. Homebrew can still remove a formula or advance its runtime; run service status
and identity checks after runtime upgrades. The service uses an explicit production profile, loopback host, port **32187**, state directory
`~/.pi-postbox`, database `~/.pi-postbox/postbox.sqlite` and unchanged adjacent
`.images` storage. It does not snapshot shell credentials or arbitrary
`PI_POSTBOX_*` settings. `--no-tailscale` (or `PI_POSTBOX_TAILSCALE=off` when
installing) persists the existing exposure opt-out. Otherwise Serve retains its
best-effort, non-clobbering behavior. The fixed service PATH includes the Node
bin directory and standard Linux/Homebrew binary locations for optional
`tailscale` discovery. An unavailable Tailscale binary does not prevent local
startup. Custom production ports/paths or other overrides require deliberate
editing of the generated definition; keep extension discovery/config aligned.
Reinstalling replaces such managed-file edits, so retain an operator copy.

Before first enabling the service, identify any existing production listener with
`pi-postbox-server status --json`, `/healthz`, and its PID/command line. Pause Pi
mutations or temporarily set `PI_POSTBOX_AUTOSTART=off` in Pi to prevent fallback
startup during the handoff. After confirming ownership, stop only that detached
Postbox server with `curl -f -X POST http://127.0.0.1:32187/admin/shutdown` (direct
loopback, no proxy), or SIGTERM its confirmed PID. Wait for it to exit before
starting the supervisor. Never kill an unknown port owner. Once the service is
healthy, Pi reuses its production metadata without spawning another backend;
a racing child that loses the port does not override successful healthy discovery.
While an owned service definition exists, production extension autostart is
suppressed even during supervisor restart windows; Pi waits for healthy metadata
instead. A stopped/disabled/broken installed service therefore needs operator
repair or uninstall to restore detached fallback. Development autostart is
independent. CLI startup also checks the configured port before opening/migrating
SQLite, so retries against an already occupied port stop before database migration.

### Linux: systemd user service

The file is `$XDG_CONFIG_HOME/systemd/user/pi-postbox.service`, defaulting to
`~/.config/systemd/user/pi-postbox.service`. No system Node or login-shell PATH is
used. For example, a Node selected by mise is pinned as
`/home/dev/.local/share/mise/installs/node/22.22.2/bin/node`, even if `/usr/bin/node`
is too old. Keep this version installed until the definition is regenerated.
`WorkingDirectory=` is an unquoted absolute path; only percent specifiers are
escaped there. ExecStart arguments have their separate systemd quoting.

**XDG caveat:** the installer and extension use their current `XDG_CONFIG_HOME`.
The systemd user manager gets its environment at session/manager startup, so a
shell-only XDG override may place the unit outside the manager's search path.
Keep the manager, installer and Pi environments aligned (including after reboot),
or use the default `~/.config`. Confirm discovery with
`systemctl --user show pi-postbox.service -p FragmentPath`. Changing XDG later can
also hide the ownership marker from Pi and re-enable detached fallback.

Run the printed commands as the owning user (for example `dev`):

```bash
systemctl --user daemon-reload
systemctl --user enable --now pi-postbox.service
systemctl --user status pi-postbox.service
journalctl --user -u pi-postbox.service -n 100 --no-pager
```

Enable lingering once so the user manager starts at boot and survives logout:

```bash
sudo loginctl enable-linger "$USER"
loginctl show-user "$USER" -p Linger
```

Expect `Linger=yes`. `Restart=always`, `RestartSec=5`, and `WantedBy=default.target`
restart exits (including crashes/OOM) and start the enabled service at boot.
Explicit `systemctl --user stop` still stops it. Repeated startup errors retry
without a start-limit lockout; inspect the journal for a bad path, full disk or
occupied port. Output goes to journald, whose rotation/retention belongs to the
host configuration, rather than an ever-growing `server.log`.

### macOS: launchd LaunchAgent

The file is `~/Library/LaunchAgents/com.pi-postbox.server.plist`. After install,
run the printed commands; for a typical UID 501:

```bash
plutil -lint "$HOME/Library/LaunchAgents/com.pi-postbox.server.plist"
launchctl enable gui/501/com.pi-postbox.server
launchctl bootstrap gui/501 "$HOME/Library/LaunchAgents/com.pi-postbox.server.plist"
launchctl kickstart -k gui/501/com.pi-postbox.server
launchctl print gui/501/com.pi-postbox.server
log show --last 1h --style compact --predicate 'process == "launchd" AND eventMessage CONTAINS "com.pi-postbox.server"'
```

Use the UID printed by the helper (or `id -u`), not necessarily 501. `RunAtLoad`
and `KeepAlive` start/restart the backend within the user's GUI login session;
a five-second throttle bounds crash retries. This survives Pi exit and starts
again after reboot **when the user logs in**. A LaunchAgent does not run before
login or survive GUI logout; a headless, pre-login macOS daemon requires a
separately administered LaunchDaemon, outside this helper's scope.

Node and CLI paths are absolute, including stable Homebrew/mise paths as described
above. Stdout goes to `/dev/null`; stderr goes to the private
`~/Library/Logs/pi-postbox/server.err.log` (the helper creates its directory).
Read it with `tail -n 100 ~/Library/Logs/pi-postbox/server.err.log` for application
startup errors. The CLI tightens its mode to 0600 and truncates it at startup when
it reaches 5 MiB, keeping launchd's already-open stderr descriptor valid. This
bounds repeated crash-start logs; it is not a continuous quota for a long-running
process. Stop the agent before manually archiving/truncating an unusually busy log,
then bootstrap it again. The `log` command above shows supervisor lifecycle events,
including executable-not-found failures that happen before Node can write stderr;
OS logging/privacy settings may limit those events. For detailed interactive
diagnostics, boot out the agent and run its printed absolute Node/CLI command in a
terminal, then stop it and bootstrap the agent again. Do not start a second listener.

### Verify identity, upgrade and rollback

After every start/restart, verify both supervisor state and the actual backend:

```bash
curl --fail --silent http://127.0.0.1:32187/healthz
pi-postbox-server status --json
node --input-type=module -e 'import { getServerRuntimeIdentity } from "./packages/server/dist/runtimeIdentity.js"; console.log(getServerRuntimeIdentity())'
```

Run the last command from the **installed package root**, not an unrelated
checkout. Match health `version` and content-specific `buildId` to this installed
runtime, and match `profile`, `instance.instanceId`, URL, protocol and build to
`~/.pi-postbox/active-local/server.json`. CLI status includes the validated runtime
identity. If the server uses an explicit UI override, pass that same path to
`getServerRuntimeIdentity(path)` when computing the expected identity.
For Linux, obtain the PID/start time with
`systemctl --user show pi-postbox.service -p MainPID -p ExecMainStartTimestamp`;
for macOS obtain `pid` with `launchctl print gui/<uid>/com.pi-postbox.server`.
Inspect `ps -o pid,lstart,args -p <pid>` and confirm the start is newer than the
installed CLI/build. An old build, a surviving Serve mapping or HTTP 200 alone
is not proof that the upgraded executable is running. Also check the Tailnet
`/healthz` URL after local verification.

For the recommended single-copy installation, upgrade is `pi update` followed by
a service restart. Use this maintenance sequence so the stopped snapshot precedes
any migration:

1. Record the current package version, runtime identity, Node path and service
   definition; retain the old package version for rollback. Pause Pi mutations
   and disable fallback autostart during maintenance.
2. Stop the supervisor: Linux `systemctl --user stop pi-postbox.service`; macOS
   `launchctl bootout gui/<uid>/com.pi-postbox.server`. Wait for the confirmed PID
   to exit. If the running process was detached instead, stop that confirmed
   process as described above.
3. **Before upgrading or starting new code**, copy the stopped
   `~/.pi-postbox/postbox.sqlite` and the complete
   `~/.pi-postbox/postbox.sqlite.images` directory to a private, timestamped backup
   outside the package/checkout. If present, keep SQLite `-wal`/`-shm` sidecars
   together with that stopped snapshot. Preserve `config.json` and any configured
   FCM credentials securely as well. Verify the copy (including SQLite integrity
   and image contents) before proceeding. Never copy just the main database from
   a running WAL connection. The database also contains browser push keys and
   subscriptions; see [configuration backups](configuration.md#browser-push-keys-and-backups).
4. Run `pi update`; the service points at that Pi-installed package's CLI, so both
   advance together. If you chose a separate global npm copy, update it as well
   (`npm install -g @wienerberliner/pi-postbox@<version>`); `pi update` does not update
   a separate CLI. Run service status to check drift/missing paths. Regenerate with
   the same package's `service install` using the intended Node when paths or the
   definition change; repeat `--node` and `--no-tailscale` if applicable.
5. Linux: `systemctl --user daemon-reload` then
   `systemctl --user restart pi-postbox.service`. macOS: bootstrap the updated
   plist and kickstart it using the freshly printed commands. Repeat all identity
   checks above, restore Pi autostart if desired, and fully restart Pi after shared
   protocol changes (reload after registration/tool-schema changes).

For rollback, pause mutations and stop the supervisor first, install the recorded
previous Pi package version (and separate CLI, if used), and regenerate its
service definition. If the newer server migrated/wrote incompatible state,
restore the **matching stopped database, sidecars and `.images` snapshot together**;
retain the failed state separately and never merge snapshots or discard newer
Questions silently. Restart with the platform commands and verify the old
version/build and data. A code downgrade alone cannot undo a database migration.
Neither install nor uninstall touches database content or Serve mappings.

To remove supervision, stop/disable it first: Linux
`systemctl --user disable --now pi-postbox.service`, or macOS
`launchctl bootout gui/<uid>/com.pi-postbox.server` followed by
`launchctl disable gui/<uid>/com.pi-postbox.server`. Then run
`pi-postbox-server service uninstall` and, on Linux,
`systemctl --user daemon-reload`. The production data remains available for a
later reinstall or manual startup.

### Detached fallback logs

Extension autostart still supports casual use and recovery when no healthy server
or managed production service definition is available. On each actual spawn, an existing `~/.pi-postbox/server.log` of at
least **5 MiB** is reduced to its newest 5 MiB in `server.log.1`, replacing the
previous archive, and the active log is truncated before appending. This also
caps oversized legacy logs without copying their full contents. Development uses
the same policy in its isolated profile. Successful health polling no longer
produces Fastify info request/completion records; health warnings/errors and other
request logging remain enabled. Startup rotation is not a continuous disk quota:
a long-running detached server can grow again between starts. Use supervision for
long-lived production and journald retention on Linux; the macOS agent keeps
startup-capped stderr and discards stdout. Existing legacy detached logs have their
permissions tightened to 0600 on startup. Old detached log files are not deleted by the service helper;
once no detached process owns them, operators can archive/remove them separately.

## Run in development (live HMR)

For active development of the web UI or server, use the dev orchestrator instead of a built bundle:

```bash
npm run dev
```

`npm run dev` derives a stable `development:<checkout-id>` profile from the canonical checkout root, builds the current protocol/backend, and starts that checkout's backend on the fixed development API port `45795` plus Vite/HMR on a separate available port. Set `PI_POSTBOX_PORT` only when a different explicit development API port is required. The launcher prints the profile identity, state directory, API URL, and dashboard URL. Vite proxies `/api` and `/healthz` to that backend.

Development state lives under `$XDG_STATE_HOME/pi-postbox/dev/<checkout-id>` (normally `~/.local/state/pi-postbox/dev/<checkout-id>`), including its SQLite database, `active-local/server.json`, and `dev-ports.json`. The launcher atomically records the selected API and Vite ports, but only the Vite port is reused as a preference on the next restart. If the canonical or explicitly requested API port is occupied, startup exits instead of changing the API URL. If the remembered Vite port is occupied, the launcher selects and records a safe replacement; an occupied explicit `POSTBOX_DEV_WEB_PORT` instead causes startup to exit. API and web ports must differ.

The development profile never reads, migrates, stops, replaces, or retargets production. Its optional non-clobbering Tailscale Serve mapping uses the separate development API port, so it does not replace the production mapping. Separate clones/worktrees receive distinct identities, but the canonical API port is intentionally shared; use distinct explicit `PI_POSTBOX_PORT` values to run multiple development checkouts concurrently.

## Tailnet-private Tailscale Serve status

Use the status command to inspect one profile's metadata, `/healthz`, and Tailscale Serve state without combining unrelated candidates:

```bash
pi-postbox-server status
pi-postbox-server status --json
```

Human status includes the profile identity, local URL, Tailnet URL when available, conflict/unavailable diagnostics, remediation, and a copy-paste line for remote Pi machines. Use `--profile development:<id> --profile-state-dir <path>` to inspect a development profile explicitly.

```bash
export PI_POSTBOX_URL="https://your-postbox.tailnet.example:32187"
```

The automatic Serve command shape is `tailscale serve --bg --https <actual-port> http://127.0.0.1:<actual-port>`. If that mapping conflicts with another service, Postbox reports the conflict and leaves the existing Serve config untouched. Permission diagnostics include `sudo tailscale set --operator=$USER` or the printed manual `tailscale serve --bg --https ...` command.

## lizardtail/custom exposure

lizardtail is still supported as a generic Tailscale Serve wrapper (no Postbox-specific logic) when you want a custom wrapper lifecycle. Built-in Postbox startup does not require it for the default Tailnet-private case. Use lizardtail public/Funnel modes only when you intentionally want public internet exposure outside Postbox's automatic path.

Point remote Pi extensions at the printed startup/status Tailnet URL:

```bash
export PI_POSTBOX_URL="https://your-postbox.tailnet.example:32187"
```

or write the extension config:

```json
{
  "serverUrl": "https://your-postbox.tailnet.example"
}
```

`PI_POSTBOX_URL` is an explicit override. Otherwise, the extension reads only the selected profile's config and `active-local/server.json`, and package-local autostart starts that same profile. Health negotiation validates protocol, profile, instance, URL, and build identity before connecting. A session never treats another profile as failover.

## Install the Pi package

For source-checkout development, keep the installed npm source globally and let this repository's `.pi/settings.json` shadow it after project trust:

```bash
npm install
pi list --approve     # includes project package `..`
pi list --no-approve  # includes only installed npm package
```

Run `/trust` and restart Pi if the checkout is not trusted. Inside the checkout, the local package resolves the matching development profile; outside it, the npm/git package resolves production.

The workspace root advertises the extension through its `pi.extensions` metadata. Published package installs use the single public package:

```bash
pi install npm:@wienerberliner/pi-postbox
```

`pi install npm:@wienerberliner/pi-postbox` installs the Pi resources/extension resources plus bundled package-local autostart support. The extension connects in the background and does not block Pi startup if the preferred server is down; `write_question` and `/postbox` can autostart the bundled server when needed.

Autostart is enabled by default. Set `PI_POSTBOX_AUTOSTART=off` to opt out, or set `PI_POSTBOX_AUTOSTART_TIMEOUT_MS` to change the wait for a started server; the default timeout is 10 seconds (`10000` ms).

## Install/run the manual shell CLI

From this source checkout, the server package exposes the `pi-postbox-server` binary through npm workspaces:

```bash
npm exec --workspace @pi-postbox/server -- pi-postbox-server
```

For manual shell command usage after package publication, install the same public package globally:

```bash
npm install -g @wienerberliner/pi-postbox
pi-postbox-server
```

The global npm install is only for shell `PATH` access; it is not required for Pi-installed bundled autostart.

## Health and monitoring

The built server pins its static UI to the executable at startup: it copies the
selected assets into a private directory under
`<profile-state-dir>/ui-snapshots/<pid>-<process-start>-<random>`, verifies the copy against the
file hashes included in `buildId`, and serves only that snapshot. Replacing an
installation or rebuilding a checkout cannot give an older API the newer UI.
Startup fails if a copied file differs from its captured hash, the source manifest
changes during copying, or the index references missing Vite chunks. Profile state
survives OS temporary-file cleaners. A disk snapshot keeps memory bounded and
preserves streaming and cache headers. Source mtimes are copied too, keeping ETags
and Last-Modified stable across restarts over unchanged assets; `index.html` uses
`no-cache`. Normal shutdown and a synchronous process-exit backstop remove the copy.
SIGKILL, power loss or filesystem failures may leave orphans; startup collects older
snapshots with dead owners, recognizes its own reused PID by process start time,
and preserves other live owners conservatively. Database images are not static UI assets.
Explicit `--ui-dist-dir` / `PI_POSTBOX_UI_DIST_DIR` overrides are also snapshotted
and included in the build hash. A root symlink must resolve to a directory; nested
symlinks and special files are refused. `status` does not read local UI output.
Restart after a build
to use the updated UI. The separate Vite/HMR development flow is unchanged.

Use the printed local URL for wrappers or manual checks:

```bash
curl <printed-url>/healthz
curl <printed-url>/api/state
curl <printed-url>/api/history
```

`/api/state/events` is an SSE stream for browser clients and can also be used by simple monitors that understand Server-Sent Events. Consumers must filter on `event: state` when reading snapshots; the stream also sends named `heartbeat` events every 15 seconds.

## Release/readiness smoke test

Run the packaged-path smoke after a build:

```bash
npm run build
npm run smoke
```

The credential-free smoke starts `node packages/server/dist/cli.js` with a temporary SQLite database and temporary `PI_POSTBOX_CONFIG_DIR`. It fetches the exact hashed JavaScript/CSS referenced by the served HTML plus the manifest, service worker, and icons; connects a fake extension/runtime over WebSocket; and verifies `/healthz`, state and Chat SSE, registration, fresh question-only activation without an automatic model prompt, streaming/tool output, Stop/resume, restart recovery, an authoritative proposal, generated-value selection, legacy handoff-context removal, terminal cleanup, state/history correctness, and non-persistence of private Chat text and repository evidence.

## Manual test checklist

1. Start `pi-postbox-server` and confirm Postbox prints a listening URL, Tailscale Serve status, and `/healthz` returns `{ "ok": true }`.
2. Open the UI from a laptop/phone over the Tailnet URL when Tailscale Serve is available.
3. Start Pi with `PI_POSTBOX_URL` set to the same URL.
4. Confirm the session card appears with machine/project/branch metadata.
5. Create a test Question with `write_question({ action: "create", ... })` and answer it from the browser.
6. Confirm `get_answer` returns only `questionId`, `answerId`, the selected option values in `answer`, and optional `note`.
7. Confirm the decision appears in recent history.
8. Test `/postbox-status` and `/postbox-answer` from the terminal as a fallback.
9. Test the read-only `postbox_status` tool and confirm it reports status/open-question count without pending question contents.
10. Run `/postbox` as a user command and confirm it opens the dashboard/browser. `/postbox` is user-only/manual browser-opening behavior and is not exposed as an LLM tool or agent side effect.

## Enforcement references

Access boundary: `packages/server/test/security.test.ts#browser-origin and payload safety`,
`packages/extension/src/repositoryEvidenceTools.ts#createRepositoryEvidenceTools`.
CLI/defaults/exposure: `packages/server/src/cli.ts#parseCliOptions`,
`packages/server/src/cli.ts#main`, `packages/server/src/tailscaleServe.ts#exposePostboxWithTailscale`.
Supervisor rendering/ownership/Node paths: `packages/server/src/service.ts#renderService`,
`packages/server/src/service.ts#preferredServiceNodePath`,
`packages/server/test/service.test.ts#refuses foreign files unless forced and never follows a service-file symlink`.
Autostart and profile isolation: `packages/extension/src/autostart.ts#ensurePostboxServerAutostarted`,
`packages/extension/src/serverProfile.ts#resolveServerProfile` and
`packages/server/test/profileIsolation.integration.test.ts#keeps production and checkout development ports, databases, metadata, state, and shutdown isolated`.
Shutdown: `packages/server/src/shutdown.ts#createShutdownHandler`,
`packages/server/test/shutdown.integration.test.ts#drains state/Chat SSE, pending Chat HTTP and extension waits before closing SQLite`.
Identity and static snapshots: `packages/server/src/runtimeIdentity.ts#getServerRuntimeBuild`,
`packages/server/src/staticAssets.ts#snapshotUiAssets`.
Public packaging/native addon validation: `packages/server/test/packageDocs.test.ts#packs the combined runtime without local Pi/cache/secret files`.
Supervisor commands, host paths and npm lifecycle behavior are operator examples,
not verified live installation state. Check local paths/tool behavior before use.
Release health/rollback: [release guide](agents/release.md).
