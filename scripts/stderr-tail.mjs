// Store at most limit bytes, preserving UTF-8 boundaries both across stream
// chunks (setEncoding's StringDecoder) and when discarding the oldest bytes.
export function createStderrTail(limit = 64 * 1024) {
  let tail = Buffer.alloc(0);
  const append = (text) => {
    const next = Buffer.from(text, "utf8");
    const joined = Buffer.concat([tail, next]);
    let start = Math.max(0, joined.length - limit);
    while (start < joined.length && (joined[start] & 0xc0) === 0x80) start++;
    tail = Buffer.from(joined.subarray(start));
  };
  return {
    append,
    capture(stream) {
      stream?.setEncoding("utf8");
      stream?.on("data", append);
    },
    text() {
      return tail.toString("utf8").trimEnd().split("\n").slice(-200).join("\n");
    },
  };
}
