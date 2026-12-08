// postbox:reads-repository
import { readFileSync, readdirSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";

const android = resolve(import.meta.dirname, "../../../apps/android/app/src/main/java/dev/pi/postbox");
const read = (file: string) => readFileSync(resolve(android, file), "utf8");

describe("Android Question Chat retry privacy boundary", () => {
  it("keeps recovery and Question UI/ViewModel code free of storage and logging sinks", () => {
    for (const directory of ["questionchat", "question"]) {
      for (const file of readdirSync(resolve(android, directory)).filter((file) => file.endsWith(".kt"))) {
        const source = read(`${directory}/${file}`);
        if (file === "AndroidKeystoreQuestionDraftStore.kt") {
          // The durable Answer store is an explicit exception, and cannot accept Chat.
          expect(source).not.toMatch(/QuestionChat|pendingCommand|clientCommandId/);
          continue;
        }
        expect(source, file).not.toMatch(/\bandroid\.util\.Log\b|\bLog\s*\.|java\.io\.(?:File|FileOutputStream|ObjectOutputStream)\b|java\.nio\.file\b|\b(?:FileOutputStream|ObjectOutputStream|File)\s*\(|\b(?:SharedPreferences|SavedStateHandle|Timber|(?:Firebase)?Crashlytics|Analytics)\b/);
        const noImageCache = file === "QuestionGallery.kt" ? source.replaceAll("context.cacheDir", "imageCache") : source;
        expect(noImageCache, file).not.toMatch(/\b(?:println|printStackTrace|savedStateHandle|writeText|writeBytes|cacheDir|filesDir)\b/);
        // Gallery SavedState contains image position only, never Chat references.
        if (file === "QuestionGallery.kt") expect(source).not.toMatch(/QuestionChat|pendingCommand|clientCommandId/);
        else expect(source, file).not.toMatch(/rememberSaveable/);
      }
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
  });
});
