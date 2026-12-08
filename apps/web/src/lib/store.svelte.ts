import {
  StateSnapshotSchema,
  type AskRequestSnapshot,
  type HealthResponse,
  type HistoryResponse,
  type SessionSnapshot,
  type StateSnapshot
} from "@pi-postbox/protocol";
import { fetchHealth, fetchHistory, fetchSnapshot } from "../api/postboxApi";
import { branchLabel } from "./status";

export type Selection =
  | { kind: "none" }
  | { kind: "session"; sessionId: string }
  | { kind: "request"; requestId: string }
  | { kind: "project"; projectId: string }
  | { kind: "history" }
  | { kind: "settings" };

export type ConnectionState =
  | { status: "checking" }
  | { status: "connected"; health: HealthResponse }
  | { status: "unavailable"; message: string };

export type Loadable<T> =
  | { status: "loading" }
  | { status: "ready"; data: T }
  | { status: "error"; message: string };

export interface ProjectGroup {
  projectId: string;
  projectName: string;
  projectIcon?: SessionSnapshot["projectIcon"];
  sessions: SessionSnapshot[];
}

export function comparePendingRequests(a: AskRequestSnapshot, b: AskRequestSnapshot): number {
  return Date.parse(a.createdAt) - Date.parse(b.createdAt);
}

export interface QuestionDraft {
  revision: number;
  selected: string[];
  note: string;
}

export class PostboxStore {
  // Tab-local answer drafts only; Question Chat state never enters this cache.
  private readonly questionDrafts = new Map<string, QuestionDraft>();

  questionDraft(request: AskRequestSnapshot): QuestionDraft {
    let draft = this.questionDrafts.get(request.requestId);
    if (!draft || draft.revision !== request.revision) {
      const fresh = $state<QuestionDraft>({ revision: request.revision, selected: [], note: "" });
      draft = fresh;
      if (request.status === "pending") this.questionDrafts.set(request.requestId, draft);
    }
    return draft;
  }

  discardQuestionDraft(requestId: string): void {
    this.questionDrafts.delete(requestId);
  }

  /**
   * Requests this tab is resolving itself. Their snapshot transition to a terminal
   * status must not auto-deselect, so the local answer flow keeps its delivered-stamp
   * confirmation and does its own routing afterwards.
   */
  private readonly locallyResolvingRequestIds = new Set<string>();
  private locallyRetainedRequest: AskRequestSnapshot | undefined;
  private displayedRequest: AskRequestSnapshot | undefined;
  private historyLoadPromise: Promise<HistoryResponse> | undefined;
  private snapshotLoadPromise: Promise<StateSnapshot> | undefined;
  private snapshotLoadSequence = 0;
  private readonly snapshotWaiters = new Set<{
    resolve: (snapshot: StateSnapshot) => void;
    reject: (error: Error) => void;
  }>();
  private notificationNavigationAttempt = 0;
  // Fetches carry their dispatch order; a later SSE snapshot supersedes in-flight reads.
  private snapshotSequence = 0;
  private appliedSnapshotSequence = 0;
  private startRecovery: (() => void) | undefined;
  private lastHealth: HealthResponse | undefined;

  snapshot = $state<Loadable<StateSnapshot>>({ status: "loading" });
  history = $state<Loadable<HistoryResponse>>({ status: "loading" });
  connection = $state<ConnectionState>({ status: "checking" });
  selection = $state<Selection>({ kind: "none" });

  /**
   * True while the data on screen may be stale: before the first snapshot, and again after the
   * tab returns from the background or loses connectivity until a fresh snapshot lands. Empty views say "checking"
   * instead of claiming there are no open questions.
   */
  syncing = $state(true);
  private lastSnapshotAtMs = 0;

  sessions = $derived(this.snapshot.status === "ready" ? this.snapshot.data.sessions : []);
  requests = $derived(this.snapshot.status === "ready" ? this.snapshot.data.requests : []);
  pendingRequests = $derived(
    this.requests.filter((request) => request.status === "pending").sort(comparePendingRequests)
  );
  timestamp = $derived(this.snapshot.status === "ready" ? this.snapshot.data.timestamp : undefined);

  requestsBySession = $derived.by(() => {
    const map = new Map<string, AskRequestSnapshot[]>();
    for (const request of this.pendingRequests) {
      const list = map.get(request.sessionId);
      if (list) list.push(request);
      else map.set(request.sessionId, [request]);
    }
    return map;
  });

  projects = $derived.by<ProjectGroup[]>(() => {
    const groups = new Map<string, ProjectGroup>();
    const snapshotTimestamp = this.timestamp;
    for (const session of this.sessions) {
      if (!isSidebarSessionVisible(session, snapshotTimestamp)) continue;

      const group = groups.get(session.projectId);
      if (group) group.sessions.push(session);
      else
        groups.set(session.projectId, {
          projectId: session.projectId,
          projectName: session.projectName,
          projectIcon: session.projectIcon,
          sessions: [session]
        });
    }
    const list = [...groups.values()];
    list.sort((a, b) => a.projectName.localeCompare(b.projectName));
    for (const group of list) {
      group.sessions.sort((a, b) => branchLabel(a).localeCompare(branchLabel(b)));
    }
    return list;
  });

  selectedRequest = $derived.by<AskRequestSnapshot | undefined>(() => {
    const selection = this.selection;
    if (selection.kind !== "request") return undefined;
    return this.requests.find((request) => request.requestId === selection.requestId)
      ?? (this.locallyRetainedRequest?.requestId === selection.requestId ? this.locallyRetainedRequest : undefined);
  });

  displayedSelectedRequest = $derived.by(() => this.displayedRequest?.requestId === this.selectedRequest?.requestId ? this.displayedRequest : this.selectedRequest);

  selectedSession = $derived.by<SessionSnapshot | undefined>(() => {
    const selection = this.selection;
    if (selection.kind === "session") {
      return this.sessions.find((session) => session.sessionId === selection.sessionId);
    }
    if (selection.kind === "request") {
      const request = this.requests.find((entry) => entry.requestId === selection.requestId)
        ?? (this.locallyRetainedRequest?.requestId === selection.requestId ? this.locallyRetainedRequest : undefined);
      return request ? this.sessions.find((session) => session.sessionId === request.sessionId) : undefined;
    }
    return undefined;
  });

  openQuestionsFor(sessionId: string): AskRequestSnapshot[] {
    return this.requestsBySession.get(sessionId) ?? [];
  }

  selectSession(sessionId: string): void {
    this.displayedRequest = undefined;
    this.locallyRetainedRequest = undefined;
    this.selection = { kind: "session", sessionId };
  }

  selectRequest(requestId: string): void {
    if (this.selection.kind !== "request" || this.selection.requestId !== requestId) {
      this.displayedRequest = this.requests.find((request) => request.requestId === requestId);
    }
    if (this.locallyRetainedRequest?.requestId !== requestId) this.locallyRetainedRequest = undefined;
    this.selection = { kind: "request", requestId };
  }

  selectProject(projectId: string): void {
    this.displayedRequest = undefined;
    this.locallyRetainedRequest = undefined;
    this.selection = { kind: "project", projectId };
  }

  async showHistory(fetchCurrentHistory: () => Promise<HistoryResponse> = fetchHistory): Promise<void> {
    this.locallyRetainedRequest = undefined;
    this.selection = { kind: "history" };
    await this.loadHistory(fetchCurrentHistory);
  }

  clearSelection(): void {
    this.displayedRequest = undefined;
    this.locallyRetainedRequest = undefined;
    this.selection = { kind: "none" };
  }

  /**
   * A notification can outlive its question. Hide any previously selected question while a fresh
   * snapshot is fetched, then open the target only when the server still reports it as pending.
   */
  async openRequestFromNotification(
    requestId: string,
    fetchCurrentSnapshot?: () => Promise<StateSnapshot>
  ): Promise<void> {
    const attempt = ++this.notificationNavigationAttempt;
    this.clearSelection();
    this.syncing = true;

    try {
      const next = fetchCurrentSnapshot
        ? await this.requestSnapshot(fetchCurrentSnapshot)
        : this.snapshot.status === "loading"
          ? await this.waitForNextSnapshot()
          : await this.requestSnapshot(fetchSnapshot);
      if (attempt !== this.notificationNavigationAttempt) return;
      const request = next.requests.find((candidate) => candidate.requestId === requestId);
      if (request?.status === "pending") this.selectRequest(requestId);
      else this.clearSelection();
    } catch (error) {
      if (attempt !== this.notificationNavigationAttempt) return;
      this.failStateSnapshot(error, "Unknown state snapshot error");
      this.clearSelection();
    }
  }

  beginLocalResolve(requestId: string): void {
    this.locallyResolvingRequestIds.add(requestId);
  }

  endLocalResolve(requestId: string): void {
    this.locallyResolvingRequestIds.delete(requestId);
  }

  /** Continue the decision workflow with the oldest open question, or return home when none remain. */
  routeAfterRequestResolved(): void {
    const nextRequest = this.pendingRequests[0];
    if (nextRequest) this.selectRequest(nextRequest.requestId);
    else this.clearSelection();
  }

  applyStateSnapshot(next: StateSnapshot, sequence = ++this.snapshotSequence): void {
    if (sequence < this.appliedSnapshotSequence) return;
    this.appliedSnapshotSequence = sequence;
    const selection = this.selection;
    const previouslySelectedRequest = selection.kind === "request"
      ? this.requests.find((entry) => entry.requestId === selection.requestId)
        ?? (this.locallyRetainedRequest?.requestId === selection.requestId ? this.locallyRetainedRequest : undefined)
      : undefined;

    if (previouslySelectedRequest && !this.displayedRequest) this.displayedRequest = previouslySelectedRequest;
    for (const [requestId, draft] of this.questionDrafts) {
      const request = next.requests.find((entry) => entry.requestId === requestId);
      if (!request || request.status !== "pending" || request.revision !== draft.revision) {
        this.questionDrafts.delete(requestId);
      }
    }
    this.snapshot = { status: "ready", data: next };
    this.syncing = false;
    if (this.lastHealth) this.connection = { status: "connected", health: this.lastHealth };
    this.lastSnapshotAtMs = Date.now();
    this.deselectRemotelyResolvedRequest(previouslySelectedRequest);
    for (const waiter of this.snapshotWaiters) waiter.resolve(next);
    this.snapshotWaiters.clear();
  }

  /** A question answered or cancelled elsewhere disappears from the device that still had it open. */
  private deselectRemotelyResolvedRequest(previouslySelectedRequest: AskRequestSnapshot | undefined): void {
    const selection = this.selection;
    if (selection.kind !== "request") return;

    const currentRequest = this.requests.find((entry) => entry.requestId === selection.requestId);
    if (currentRequest?.status === "pending") {
      this.locallyRetainedRequest = undefined;
      return;
    }
    if (this.locallyResolvingRequestIds.has(selection.requestId)) {
      this.locallyRetainedRequest = previouslySelectedRequest;
      return;
    }
    if (previouslySelectedRequest) this.routeAfterRequestResolved();
  }

  async loadSnapshot(fetchCurrentSnapshot: () => Promise<StateSnapshot> = fetchSnapshot): Promise<void> {
    try {
      await this.requestSnapshot(fetchCurrentSnapshot);
    } catch (error) {
      this.failStateSnapshot(error, "Unknown state snapshot error");
    }
  }

  private requestSnapshot(fetchCurrentSnapshot: () => Promise<StateSnapshot>): Promise<StateSnapshot> {
    // Join an in-flight read only while it can still apply. One superseded by a newer
    // snapshot will be discarded, so a caller waiting on it (e.g. a stale resume that
    // marked the view syncing) would never see fresh state.
    if (this.snapshotLoadPromise && this.snapshotLoadSequence >= this.appliedSnapshotSequence) {
      return this.snapshotLoadPromise;
    }

    const sequence = ++this.snapshotSequence;
    this.snapshotLoadSequence = sequence;
    let tracked: Promise<StateSnapshot>;
    tracked = fetchCurrentSnapshot()
      .then((next) => {
        this.applyStateSnapshot(next, sequence);
        return this.snapshot.status === "ready" ? this.snapshot.data : next;
      })
      .catch((error: unknown) => {
        // A newer authoritative snapshot also supersedes a failed/expired read.
        if (sequence < this.appliedSnapshotSequence && this.snapshot.status === "ready") return this.snapshot.data;
        throw error;
      })
      .finally(() => {
        if (this.snapshotLoadPromise === tracked) this.snapshotLoadPromise = undefined;
      });
    this.snapshotLoadPromise = tracked;
    return tracked;
  }

  private waitForNextSnapshot(): Promise<StateSnapshot> {
    return new Promise<StateSnapshot>((resolve, reject) => {
      this.snapshotWaiters.add({ resolve, reject });
    });
  }

  private failStateSnapshot(error: unknown, fallback: string): void {
    const message = messageOf(error, fallback);
    // A transport failure says nothing about a Question's lifecycle. Keep the last
    // authoritative snapshot until another snapshot can actually replace it.
    if (this.snapshot.status !== "ready") this.snapshot = { status: "error", message };
    this.lastHealth = undefined;
    this.connection = { status: "unavailable", message };
    this.syncing = true;
    for (const waiter of this.snapshotWaiters) waiter.reject(new Error(message));
    this.snapshotWaiters.clear();
    this.startRecovery?.();
  }

  async loadHistory(fetchCurrentHistory: () => Promise<HistoryResponse> = fetchHistory): Promise<void> {
    this.history = { status: "loading" };
    const load = this.historyLoadPromise ?? fetchCurrentHistory();
    this.historyLoadPromise = load;
    try {
      this.history = { status: "ready", data: await load };
    } catch (error) {
      this.history = { status: "error", message: messageOf(error, "Unknown history error") };
    } finally {
      if (this.historyLoadPromise === load) this.historyLoadPromise = undefined;
    }
  }

  async refresh(): Promise<void> {
    await this.loadSnapshot();
  }

  /** Begin live updates (health probe, SSE stream, polling fallback). Returns a cleanup function. */
  start(): () => void {
    let cancelled = false;
    let fallbackTimer: ReturnType<typeof setInterval> | undefined;
    let events: EventSource | undefined;
    let watchdogTimer: ReturnType<typeof setTimeout> | undefined;
    let cancelLegacyProbe: (() => void) | undefined;
    let polling = false;
    const startupAbort = new AbortController();
    let recoveryAbort: AbortController | undefined;
    // The server sends state only on subscribe and on change. A state event that
    // arrives before compatibility is re-negotiated is kept (unparsed) and applied
    // once recovery health succeeds, so a quiet reconnected stream is not ignored.
    // Its sequence is taken on receipt, so a newer refresh is never overwritten.
    let deferredLiveState: { data: string; sequence: number } | undefined;

    const applySnapshot = (next: StateSnapshot, sequence?: number) => {
      if (!cancelled) this.applyStateSnapshot(next, sequence);
    };

    const stopPollingIfLive = () => {
      if (events?.readyState !== 1 || !this.lastHealth) return;
      if (fallbackTimer) clearInterval(fallbackTimer);
      fallbackTimer = undefined;
    };

    const parseLiveState = (data: string): StateSnapshot | undefined => {
      try {
        return StateSnapshotSchema.parse(JSON.parse(data));
      } catch (error) {
        if (!cancelled) this.failStateSnapshot(error, "Invalid live state event");
        return undefined;
      }
    };

    const applyLiveState = (data: string) => {
      const next = parseLiveState(data);
      if (!next) return;
      applySnapshot(next);
      stopPollingIfLive();
    };

    /** Returns true when a deferred event proved the open stream live under fresh health. */
    const applyDeferredLiveState = (): boolean => {
      const deferred = deferredLiveState;
      deferredLiveState = undefined;
      if (!deferred || events?.readyState !== 1 || cancelled) return false;
      const next = parseLiveState(deferred.data);
      if (!next) return false;
      if (deferred.sequence >= this.appliedSnapshotSequence) {
        applySnapshot(next, deferred.sequence);
      } else if (this.lastHealth && this.snapshot.status === "ready") {
        // A newer snapshot already applied; keep it. A deferred event survives only while
        // the stream stays open (errors discard it), and that snapshot was requested after
        // the event arrived, so it plus later stream events is authoritative even if a
        // refresh failed since.
        this.connection = { status: "connected", health: this.lastHealth };
        this.syncing = false;
      }
      stopPollingIfLive();
      return true;
    };

    const load = () => {
      if (cancelled || polling) return;
      polling = true;
      const controller = new AbortController();
      recoveryAbort = controller;
      // Bound even hung bodies; a newer healthy live snapshot supersedes a late failure.
      const timeout = setTimeout(() => controller.abort(new DOMException("Recovery attempt timed out", "TimeoutError")), 4_000);
      const sequence = ++this.snapshotSequence;
      let liveConfirmed = false;
      // Re-negotiate compatibility after a restart before accepting state again.
      fetchHealth(controller.signal)
        .then((health) => {
          if (cancelled) return;
          this.lastHealth = health;
          startStateTransport();
          liveConfirmed = applyDeferredLiveState();
          return fetchSnapshot(controller.signal);
        })
        .then((next) => {
          if (!next || cancelled) return;
          applySnapshot(next, sequence);
          stopPollingIfLive();
        })
        .finally(() => {
          clearTimeout(timeout);
          recoveryAbort = undefined;
          polling = false;
        })
        .catch((error: unknown) => {
          const superseded = (this.appliedSnapshotSequence > sequence || liveConfirmed)
            && this.connection.status === "connected" && this.lastHealth && events?.readyState === 1;
          // Release this attempt before failStateSnapshot can start an immediate retry.
          if (!cancelled && !superseded) this.failStateSnapshot(error, "Unknown state snapshot error");
        });
    };

    const startPollingFallback = () => {
      if (fallbackTimer) return;
      fallbackTimer = setInterval(load, 5_000);
      load();
    };

    const startStateTransport = () => {
      if (!("EventSource" in window)) {
        startPollingFallback();
      } else if (!events || events.readyState === 2) {
        deferredLiveState = undefined;
        cancelLegacyProbe?.();
        const source = new EventSource("/api/state/events");
        events = source;
        let receivedState = false;
        let sawHeartbeat = false;
        let legacy = false;
        let observation = 0;
        let initialStateDeadline = Date.now() + LIVE_STATE_TIMEOUT_MS;
        const streamError = () => {
          if (cancelled || events !== source) return;
          ++observation;
          cancelLegacyProbe?.();
          clearTimeout(watchdogTimer);
          deferredLiveState = undefined;
          this.lastHealth = undefined;
          this.connection = { status: "unavailable", message: "Live updates disconnected. Reconnecting…" };
          this.syncing = true;
          startPollingFallback();
        };
        const probeLegacyServer = async (observed: number) => {
          const controller = new AbortController();
          let rejectProbe!: (error: unknown) => void;
          const deadline = new Promise<never>((_resolve, reject) => { rejectProbe = reject; });
          const timeout = setTimeout(() => {
            const error = new DOMException("Stream liveness check timed out", "TimeoutError");
            controller.abort(error);
            rejectProbe(error);
          }, 4_000);
          const cancel = () => {
            clearTimeout(timeout);
            controller.abort();
            rejectProbe(controller.signal.reason);
          };
          cancelLegacyProbe = cancel;
          try {
            // Old servers send only SSE comments, which EventSource cannot expose.
            // Probe without changing Connected or disabling delivery. Bound the whole
            // health response, including hung bodies and transports ignoring abort.
            await Promise.race([fetchHealth(controller.signal), deadline]);
            if (!cancelled && events === source && observation === observed && !sawHeartbeat) legacy = true;
          } catch {
            if (!cancelled && events === source && observation === observed) {
              source.close();
              streamError();
            }
          } finally {
            clearTimeout(timeout);
            if (cancelLegacyProbe === cancel) cancelLegacyProbe = undefined;
          }
        };
        const observeActivity = () => {
          if (cancelled || events !== source) return;
          const observed = ++observation;
          cancelLegacyProbe?.();
          clearTimeout(watchdogTimer);
          if (legacy && receivedState) return;
          // Heartbeats must not extend the initial state bootstrap bound.
          const delay = receivedState ? LIVE_STATE_TIMEOUT_MS : Math.max(0, initialStateDeadline - Date.now());
          watchdogTimer = setTimeout(() => {
            if (cancelled || events !== source || observation !== observed) return;
            if (receivedState && !sawHeartbeat) {
              void probeLegacyServer(observed);
            } else {
              source.close();
              streamError();
            }
          }, delay);
        };
        observeActivity();
        source.addEventListener("open", () => {
          receivedState = false;
          sawHeartbeat = false;
          legacy = false;
          initialStateDeadline = Date.now() + LIVE_STATE_TIMEOUT_MS;
          observeActivity();
        });
        source.addEventListener("heartbeat", () => {
          sawHeartbeat = true;
          legacy = false;
          observeActivity();
        });
        source.addEventListener("state", (event) => {
          if (cancelled || events !== source) return;
          receivedState = true;
          observeActivity();
          const data = String((event as MessageEvent).data);
          if (!this.lastHealth) deferredLiveState = { data, sequence: ++this.snapshotSequence };
          else applyLiveState(data);
        });
        source.onerror = streamError;
      }
    };

    this.startRecovery = startPollingFallback;

    // Compatibility is negotiated before any state payload is parsed. This turns an
    // old API/new UI mismatch into a targeted health diagnostic instead of a Zod error.
    void fetchHealth(startupAbort.signal)
      .then((health) => {
        if (cancelled) return;
        this.lastHealth = health;
        this.connection = { status: "connected", health };
        startStateTransport();
      })
      .catch((error: unknown) => {
        if (!cancelled) {
          this.connection = { status: "unavailable", message: messageOf(error, "Unknown health check error") };
          startPollingFallback();
        }
      });

    // Returning from the background: the SSE stream may be dead or throttled, so refetch right
    // away, and stop claiming "no open questions" if what we show is more than briefly stale.
    const onVisibilityChange = () => {
      if (document.visibilityState !== "visible" || cancelled) return;
      if (Date.now() - this.lastSnapshotAtMs > STALE_AFTER_RESUME_MS) this.syncing = true;
      void this.loadSnapshot();
    };
    document.addEventListener("visibilitychange", onVisibilityChange);

    return () => {
      cancelled = true;
      this.startRecovery = undefined;
      startupAbort.abort();
      recoveryAbort?.abort();
      events?.close();
      cancelLegacyProbe?.();
      clearTimeout(watchdogTimer);
      if (fallbackTimer) clearInterval(fallbackTimer);
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }
}

const SIDEBAR_RECENT_OFFLINE_WINDOW_MS = 5 * 60 * 1000;
const STALE_AFTER_RESUME_MS = 10_000;
const LIVE_STATE_TIMEOUT_MS = 45_000;

function isSidebarSessionVisible(session: SessionSnapshot, snapshotTimestamp: string | undefined): boolean {
  if (session.presence !== "offline") return true;
  if (!snapshotTimestamp || !session.disconnectedAt) return false;

  const snapshotTime = Date.parse(snapshotTimestamp);
  const disconnectedTime = Date.parse(session.disconnectedAt);
  if (!Number.isFinite(snapshotTime) || !Number.isFinite(disconnectedTime)) return false;

  return snapshotTime - disconnectedTime < SIDEBAR_RECENT_OFFLINE_WINDOW_MS;
}

function messageOf(error: unknown, fallback: string): string {
  return error instanceof Error ? error.message : fallback;
}

export const store = new PostboxStore();
