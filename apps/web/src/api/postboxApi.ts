import { QuestionChatStreamWatchdog } from "./questionChatStreamWatchdog";
import { AvailableChatModelsSchema, PostboxSettingsSchema, UpdatePostboxSettingsSchema, type PostboxSettings } from "@pi-postbox/protocol";
import {
  HealthResponseSchema,
  PROTOCOL_VERSION,
  HistoryResponseSchema,
  PushConfigResponseSchema,
  StateSnapshotSchema,
  type HealthResponse,
  type HistoryResponse,
  type PushConfigResponse,
  type PushSubscriptionPayload,
  type StateSnapshot
} from "@pi-postbox/protocol";
import {
  QuestionChatHeartbeatSchema,
  QuestionChatActivationResponseSchema,
  QuestionChatStreamEventSchema,
  QuestionChatSendHttpResponseSchema,
  QuestionChatSnapshotHttpResponseSchema,
  QuestionChatStopHttpResponseSchema,
  type QuestionChatActivationResponse,
  type QuestionChatStreamEvent,
  type QuestionChatSendPayload,
  type QuestionChatSendResponse,
  type QuestionChatSnapshot,
  type QuestionChatStopPayload,
  type QuestionChatStopResponse
} from "@pi-postbox/protocol";

export async function fetchHealth(signal?: AbortSignal): Promise<HealthResponse> {
  const response = await fetch("/healthz", { signal });
  if (!response.ok) throw new Error(`Health check failed with ${response.status}`);
  const body: unknown = await response.json();
  if (
    body && typeof body === "object" && "protocolVersion" in body
    && (body as { protocolVersion?: unknown }).protocolVersion !== PROTOCOL_VERSION
  ) {
    throw new Error(
      `Incompatible Pi Postbox server protocol: dashboard requires ${PROTOCOL_VERSION}, server reports ${String((body as { protocolVersion?: unknown }).protocolVersion)}.`
    );
  }
  return HealthResponseSchema.parse(body);
}

export async function fetchSnapshot(signal?: AbortSignal): Promise<StateSnapshot> {
  const timeoutAbort = new AbortController();
  // Forward cancellation without AbortSignal.any (unavailable on older Safari).
  // Keep forwarding through the body read even after the header deadline clears.
  const forwardAbort = () => timeoutAbort.abort(signal?.reason);
  if (signal?.aborted) forwardAbort();
  else signal?.addEventListener("abort", forwardAbort, { once: true });
  let timeout: ReturnType<typeof setTimeout> | undefined;
  // Fetch resolves at response headers. Stop this deadline before reading the body:
  // a large snapshot on a healthy slow link must not trigger reconnect flapping.
  const deadline = new Promise<never>((_resolve, reject) => {
    timeout = setTimeout(() => {
      const error = new DOMException("State snapshot response timed out", "TimeoutError");
      reject(error);
      timeoutAbort.abort(error);
    }, 4_000);
  });
  try {
    const response = await Promise.race([
      fetch("/api/state", { signal: timeoutAbort.signal }),
      deadline
    ]).finally(() => clearTimeout(timeout));
    if (!response.ok) throw new Error(`State snapshot failed with ${response.status}`);
    return StateSnapshotSchema.parse(await response.json());
  } finally {
    clearTimeout(timeout);
    signal?.removeEventListener("abort", forwardAbort);
  }
}

export async function fetchHistory(): Promise<HistoryResponse> {
  const response = await fetch("/api/history");
  if (!response.ok) throw new Error(`History failed with ${response.status}`);
  return HistoryResponseSchema.parse(await response.json());
}

export async function fetchPushConfig(): Promise<PushConfigResponse> {
  const response = await fetch("/api/push/config");
  if (!response.ok) throw new Error(`Push config failed with ${response.status}`);
  return PushConfigResponseSchema.parse(await response.json());
}

export async function savePushSubscription(subscription: PushSubscriptionPayload): Promise<void> {
  const response = await fetch("/api/push/subscriptions", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(subscription)
  });

  if (!response.ok) throw new Error(`Push subscription save failed with ${response.status}`);
}

export async function deletePushSubscription(endpoint: string): Promise<void> {
  const response = await fetch("/api/push/subscriptions", {
    method: "DELETE",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ endpoint })
  });

  if (!response.ok) throw new Error(`Push subscription delete failed with ${response.status}`);
}

export async function postJson(path: string, payload: unknown): Promise<void> {
  const response = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload)
  });

  if (!response.ok) {
    const fallback = response.status === 409 ? "This request was already resolved on another device." : `Action failed with ${response.status}`;
    const body = (await response.json().catch(() => undefined)) as { error?: string; message?: string } | undefined;
    if (response.status === 409 && body?.error === "stale_revision") {
      throw new PostboxStaleRevisionError();
    }
    throw new Error(body?.message ?? fallback);
  }
}

export class PostboxStaleRevisionError extends Error {
  constructor() {
    super("This question was updated. Review the latest revision and submit again.");
    this.name = "PostboxStaleRevisionError";
  }
}

export async function activateQuestionChat(requestId: string): Promise<QuestionChatActivationResponse> {
  const response = await fetch(`/api/requests/${encodeURIComponent(requestId)}/chat`, { method: "POST" });
  const parsed = QuestionChatActivationResponseSchema.parse(await response.json());
  if (!response.ok && parsed.status === "ready") {
    throw new Error(`Chat activation failed with ${response.status}`);
  }
  return parsed;
}

export async function fetchQuestionChatSnapshot(requestId: string): Promise<QuestionChatSnapshot> {
  const response = await fetch(`/api/requests/${encodeURIComponent(requestId)}/chat`);
  const body = QuestionChatSnapshotHttpResponseSchema.parse(await response.json());
  if (!response.ok || body.status === "unavailable") {
    throw new Error(body.status === "unavailable" ? body.error.message : `Chat snapshot failed with ${response.status}`);
  }
  return body.snapshot;
}

export type QuestionChatProbeResult =
  | { status: "ready"; snapshot: QuestionChatSnapshot }
  | { status: "not-started" }
  | { status: "unavailable"; error: import("@pi-postbox/protocol").QuestionChatAvailabilityError };

/** Read-only discovery used to reattach a browser to an already-running Chat. */
export async function probeQuestionChatSnapshot(requestId: string): Promise<QuestionChatProbeResult> {
  const response = await fetch(`/api/requests/${encodeURIComponent(requestId)}/chat`);
  const body = QuestionChatSnapshotHttpResponseSchema.parse(await response.json());
  if (body.status === "ready") {
    if (!response.ok) throw new Error(`Chat snapshot probe failed with ${response.status}`);
    return body;
  }
  if (body.error.code === "chat_not_started") return { status: "not-started" };
  return { status: "unavailable", error: body.error };
}

export async function sendQuestionChatMessage(requestId: string, command: QuestionChatSendPayload): Promise<QuestionChatSendResponse> {
  const response = await fetch(`/api/requests/${encodeURIComponent(requestId)}/chat/messages`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(command)
  });
  const body = QuestionChatSendHttpResponseSchema.parse(await response.json());
  if (!response.ok || body.status === "unavailable") {
    throw new Error(body.status === "unavailable" ? body.error.message : `Chat send failed with ${response.status}`);
  }
  return body;
}

export async function stopQuestionChat(requestId: string, command: QuestionChatStopPayload): Promise<QuestionChatStopResponse> {
  const response = await fetch(`/api/requests/${encodeURIComponent(requestId)}/chat/stop`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(command)
  });
  const body = QuestionChatStopHttpResponseSchema.parse(await response.json());
  if (!response.ok || body.status === "unavailable") {
    throw new Error(body.status === "unavailable" ? body.error.message : `Chat stop failed with ${response.status}`);
  }
  return body;
}

export interface QuestionChatEventConnection {
  ready: Promise<void>;
  close(): void;
}

export function connectQuestionChatEvents(requestId: string, onEvent: (event: QuestionChatStreamEvent) => void): QuestionChatEventConnection {
  let source: EventSource;
  let closed = false;
  let opened = false;
  let watchdog: QuestionChatStreamWatchdog | undefined;
  let reconnectTimer: ReturnType<typeof setTimeout> | undefined;
  let resolveReady!: () => void;
  let rejectReady!: (error: Error) => void;
  const ready = new Promise<void>((resolve, reject) => { resolveReady = resolve; rejectReady = reject; });
  const open = () => {
    if (closed) return;
    const current = new EventSource(`/api/requests/${encodeURIComponent(requestId)}/chat/events`);
    source = current;
    let retired = false;
    const isCurrent = () => !closed && !retired && source === current;
    const offline = () => onEvent({ requestId, type: "transport", state: "offline" });
    current.onopen = () => {
      if (!isCurrent()) return;
      watchdog?.close();
      watchdog = new QuestionChatStreamWatchdog(fetchHealth, () => {
        if (!isCurrent()) return;
        retired = true;
        current.close();
        reconnectTimer = setTimeout(open, 1_000);
        offline();
      });
      const reconnected = opened;
      opened = true;
      resolveReady();
      // The lifecycle opens/buffers a new subscription and takes a fresh snapshot.
      if (reconnected) onEvent({ requestId, type: "transport", state: "online" });
    };
    current.onerror = () => {
      if (!isCurrent()) return;
      watchdog?.close();
      if (!opened) rejectReady(new Error("Question Chat event stream is unavailable."));
      else offline(); // Native EventSource reconnect will emit open, then resynchronize.
    };
    current.addEventListener("heartbeat", (message) => {
      if (!isCurrent()) return;
      try {
        if (QuestionChatHeartbeatSchema.safeParse(JSON.parse((message as MessageEvent).data)).success) watchdog?.activity(true);
      } catch { /* Invalid/unknown keepalives cannot extend liveness. */ }
    });
    current.onmessage = (message) => {
      if (!isCurrent()) return;
      try {
        const parsed = QuestionChatStreamEventSchema.safeParse(JSON.parse(message.data));
        if (parsed.success && parsed.data.requestId === requestId) {
          watchdog?.activity();
          onEvent(parsed.data);
        }
      } catch {
        // Ignore malformed transient frames; the next snapshot can resynchronize.
      }
    };
  };
  open();
  return {
    ready,
    close: () => {
      closed = true;
      clearTimeout(reconnectTimer);
      watchdog?.close();
      source.close();
      if (!opened) rejectReady(new Error("Question Chat event stream closed before connecting."));
    }
  };
}

export async function fetchSettings(): Promise<PostboxSettings> {
  const response = await fetch("/api/settings", { headers: { "X-Postbox-Client-Protocol-Version": PROTOCOL_VERSION } });
  if (!response.ok) throw new Error(`Could not load settings (${response.status}).`);
  return PostboxSettingsSchema.parse(await response.json());
}

export async function fetchChatModels() {
  const response = await fetch("/api/settings/models", { cache: "no-store", headers: { "X-Postbox-Client-Protocol-Version": PROTOCOL_VERSION } });
  if (!response.ok) throw new Error("Could not load available models from Pi. Try again.");
  return AvailableChatModelsSchema.parse(await response.json());
}

export async function saveSettings(settings: PostboxSettings): Promise<PostboxSettings> {
  const response = await fetch("/api/settings", {
    method: "PUT", headers: { "Content-Type": "application/json", "X-Postbox-Client-Protocol-Version": PROTOCOL_VERSION },
    body: JSON.stringify(UpdatePostboxSettingsSchema.parse(settings))
  });
  if (response.status === 409) throw new Error("Settings changed on another device. Reload saved settings before saving again.");
  if (!response.ok) throw new Error(`Could not save settings (${response.status}).`);
  return PostboxSettingsSchema.parse(await response.json());
}
