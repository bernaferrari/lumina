import assert from "node:assert/strict";
import { earliestTurnExpiry } from "../src/webrtc.js";

{
  assert.equal(earliestTurnExpiry(null), null);
  assert.equal(earliestTurnExpiry([]), null);
  assert.equal(
    earliestTurnExpiry([{ urls: ["stun:x"], username: "not-an-expiry" }]),
    null,
  );
  assert.equal(
    earliestTurnExpiry([
      { urls: ["stun:x"] },
      {
        urls: ["turn:x"],
        username: "1700003600:sess-a",
        credential: "x",
      },
      {
        urls: ["turn:y"],
        username: "1700001000:sess-b",
        credential: "y",
      },
    ]),
    1700001000,
  );
  console.log("webrtc-ice-refresh.test.mjs ok");
}
