import assert from "node:assert/strict";
import { test } from "node:test";
import { FrameParser } from "../../load/sse-frames.mjs";

test("a flag frame split across chunks counts once, when it is complete", () => {
  const p = new FrameParser();
  assert.deepEqual(p.push("id: 7\nevent: flag\ndata: {\"mark"), []);
  assert.deepEqual(p.push("er\":\"x\"}\n"), []);
  assert.deepEqual(p.push("\n: heartbeat\n\n"), [{ id: "7", event: "flag", data: "{\"marker\":\"x\"}" }]);
});

test("comments and CRLF line ends are handled and several frames in one chunk all come out", () => {
  const p = new FrameParser();
  const out = p.push(": ping\r\n\r\ndata: a\r\n\r\ndata: b\ndata: c\n\n");
  assert.deepEqual(out.map((f) => f.data), ["a", "b\nc"]);
});
