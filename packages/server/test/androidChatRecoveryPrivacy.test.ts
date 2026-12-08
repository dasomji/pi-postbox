// postbox:reads-repository
import { readFileSync, readdirSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

const android = resolve(import.meta.dirname, "../../../apps/android/app/src/main/java/dev/pi/postbox");
const read = (file: string) => readFileSync(resolve(android, file), "utf8");

describe("Android Question Chat retry privacy boundary", () => {
  it("keeps recovery dependencies free of storage, logging, saved state and notification sinks", () => {
    for (const file of readdirSync(resolve(android, "questionchat")).filter((file) => file.endsWith(".kt"))) {
      const source = read(`questionchat/${file}`);
      expect(source, file).not.toMatch(/import (?:android\.(?:util\.Log|content|os\.Bundle)|androidx\.lifecycle\.SavedStateHandle|java\.io\.(?:File|FileOutputStream|ObjectOutputStream)|java\.nio\.file|.*(?:Preferences|DraftStore|Notification|Analytics|Crashlytics|Timber))/);
      expect(source, file).not.toMatch(/\b(?:println|printStackTrace|rememberSaveable|savedStateHandle|writeText|writeBytes|cacheDir|filesDir)\b/);
    }
  });

  it("has no retry data routes into durable drafts, settings, push, notifications or server storage", () => {
    for (const directory of ["notification", "push", "server", "settings"]) {
      for (const file of readdirSync(resolve(android, directory)).filter((file) => file.endsWith(".kt"))) {
        expect(read(`${directory}/${file}`), `${directory}/${file}`).not.toMatch(/\b(?:pendingCommand|QuestionChatPendingCommand|clientCommandId)\b/);
      }
    }
    for (const file of ["question/QuestionDraftStore.kt", "question/AndroidKeystoreQuestionDraftStore.kt"]) {
      expect(read(file), file).not.toMatch(/\b(?:pendingCommand|QuestionChatPendingCommand|clientCommandId|QuestionChatSnapshot)\b/);
    }
    expect(read("question/QuestionChatUi.kt")).not.toMatch(/rememberSaveable|SavedStateHandle/);
    expect(read("questionchat/QuestionChatOwner.kt")).toContain('override fun toString(): String = "QuestionChatPendingCommand(redacted)"');
  });
});
