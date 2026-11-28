import { test } from "node:test";
import assert from "node:assert/strict";
import { answerParts } from "./answer-content.js";

test("render only canonical notice assets, preserve text and order", () => {
  assert.deepEqual(answerParts("정류장\n![승차 위치](/api/notice-assets/42/content)\n설명"), [
    { type: "text", text: "정류장\n" }, { type: "image", alt: "승차 위치", url: "/api/notice-assets/42/content" },
    { type: "text", text: "\n설명" },
  ]);
});
test("external, traversal and invalid IDs remain plain text", () => {
  for (const url of ["https://tracker.test/pixel", "//tracker.test", "/api/notice-assets/0/content", "/api/notice-assets/42/content?key=secret", "/api/notice-assets/../content"]) {
    assert.deepEqual(answerParts(`![x](${url})`), [{ type: "text", text: `![x](${url})` }]);
  }
});
