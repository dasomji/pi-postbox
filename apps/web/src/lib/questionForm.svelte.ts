/**
 * Shared answer-form logic for the open-question view.
 *
 * Each layout variation renders its own markup but drives the same selection,
 * note, submit and cancel behaviour through this factory. Keeping it here means
 * switching layouts never resets the form, and mock questions can short-circuit
 * the network calls.
 */
import { OTHER_OPTION_VALUE, type AskRequestSnapshot } from "@pi-postbox/protocol";
import { PostboxStaleRevisionError, postJson } from "../api/postboxApi";
import { store } from "./store.svelte";

export interface QuestionForm {
  readonly selected: string[];
  note: string;
  readonly error: string | undefined;
  readonly done: string | undefined;
  readonly busy: boolean;
  readonly canSubmit: boolean;
  readonly deliveryUnavailable: string | undefined;
  updateRequest(request: AskRequestSnapshot): void;
  isSelected(value: string): boolean;
  toggle(value: string): void;
  submit(): void;
  cancel(): void;
}

export function createQuestionForm(request: AskRequestSnapshot, isMock = false): QuestionForm {
  let currentRequest = request;
  let draft = $state(isMock
    ? { revision: request.revision, selected: [] as string[], note: "" }
    : store.questionDraft(request));
  let error = $state<string | undefined>(undefined);
  let deliveryError = $state(false);
  let done = $state<string | undefined>(undefined);
  let busy = $state(false);

  function deliveryUnavailable(): string | undefined {
    if (isMock) return undefined;
    if (store.connection.status !== "connected") {
      return "Answers cannot be sent while offline or reconnecting. Your Question and draft are kept here until the server returns.";
    }
    return store.syncing ? "Refreshing… Answers will be available when the latest Question state arrives. Your draft is kept here." : undefined;
  }

  function toggle(value: string): void {
    done = undefined;
    if (currentRequest.mode === "single") {
      draft.selected = [value];
      return;
    }
    draft.selected = draft.selected.includes(value) ? draft.selected.filter((item) => item !== value) : [...draft.selected, value];
  }

  async function resolveVia(action: () => Promise<void>, fallback: string): Promise<void> {
    const unavailable = deliveryUnavailable();
    if (unavailable) {
      deliveryError = true;
      return;
    }
    deliveryError = false;
    busy = true;
    error = undefined;
    store.beginLocalResolve(currentRequest.requestId);
    try {
      await action();
      store.discardQuestionDraft(currentRequest.requestId);
      await store.refresh();
      store.routeAfterRequestResolved();
    } catch (caught) {
      if (caught instanceof PostboxStaleRevisionError) await store.refresh();
      error = caught instanceof Error ? caught.message : fallback;
    } finally {
      busy = false;
      store.endLocalResolve(currentRequest.requestId);
    }
  }

  function labelFor(values: string[]): string {
    return values
      .map((value) => currentRequest.options.find((option) => option.value === value)?.label ?? (value === OTHER_OPTION_VALUE ? "Other" : value))
      .join(", ");
  }

  function submit(): void {
    if (draft.selected.length === 0) return;
    if (isMock) {
      done = `Mock submit · ${labelFor(draft.selected)}${draft.note.trim() ? ` · note: "${draft.note.trim()}"` : ""}`;
      return;
    }
    void resolveVia(async () => {
      // Local submits resolve in milliseconds; hold the view long enough for the
      // delivered-stamp animation to land before routing away.
      const minimumStampTime = new Promise((resolve) => setTimeout(resolve, 900));
      await postJson(`/api/requests/${encodeURIComponent(currentRequest.requestId)}/answer`, {
        expectedRevision: currentRequest.revision,
        selectedValues: draft.selected,
        note: draft.note.trim() || undefined
      });
      await minimumStampTime;
    }, "Unable to submit answer");
  }

  function cancel(): void {
    if (isMock) {
      done = "Mock cancel";
      return;
    }
    void resolveVia(
      () => postJson(`/api/requests/${encodeURIComponent(currentRequest.requestId)}/cancel`, { note: draft.note.trim() || undefined }),
      "Unable to cancel request"
    );
  }

  return {
    get selected() {
      return draft.selected;
    },
    get note() {
      return draft.note;
    },
    set note(value: string) {
      draft.note = value;
    },
    get error() {
      return deliveryError ? deliveryUnavailable() : error;
    },
    get done() {
      return done;
    },
    get busy() {
      return busy;
    },
    get canSubmit() {
      return draft.selected.length > 0 && !busy && !deliveryUnavailable();
    },
    get deliveryUnavailable() {
      return deliveryUnavailable();
    },
    updateRequest(nextRequest) {
      if (nextRequest.requestId !== currentRequest.requestId) return;
      if (nextRequest.revision !== currentRequest.revision) {
        draft = isMock ? { revision: nextRequest.revision, selected: [], note: "" } : store.questionDraft(nextRequest);
      }
      currentRequest = nextRequest;
    },
    isSelected: (value: string) => draft.selected.includes(value),
    toggle,
    submit,
    cancel
  };
}
