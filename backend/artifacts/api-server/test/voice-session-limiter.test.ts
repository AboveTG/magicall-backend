import assert from "node:assert/strict";
import test from "node:test";
import { VoiceSessionLimiter } from "../src/lib/voice-session-limiter";

test("blocks starts over the per-client limit until the window expires", () => {
  const limiter = new VoiceSessionLimiter(2, 1_000);

  assert.deepEqual(limiter.consume("client-a", 1_000), { allowed: true });
  assert.deepEqual(limiter.consume("client-a", 1_100), { allowed: true });
  assert.deepEqual(limiter.consume("client-a", 1_200), {
    allowed: false,
    retryAfterMs: 800,
  });
  assert.deepEqual(limiter.consume("client-a", 2_000), { allowed: true });
});

test("tracks clients independently", () => {
  const limiter = new VoiceSessionLimiter(1, 1_000);

  assert.deepEqual(limiter.consume("client-a", 1_000), { allowed: true });
  assert.deepEqual(limiter.consume("client-b", 1_000), { allowed: true });
  assert.equal(limiter.consume("client-a", 1_001).allowed, false);
});

test("cleans up only expired client windows", () => {
  const limiter = new VoiceSessionLimiter(1, 1_000);

  limiter.consume("expired-client", 100);
  limiter.consume("active-client", 200);

  assert.equal(limiter.cleanup(1_100), 1);
  assert.deepEqual(limiter.consume("expired-client", 1_100), { allowed: true });
  assert.equal(limiter.consume("active-client", 1_100).allowed, false);
});

test("bounds retained client state without evicting existing client limits", () => {
  const limiter = new VoiceSessionLimiter(1, 1_000, 2);

  limiter.consume("client-a", 100);
  limiter.consume("client-b", 200);
  assert.deepEqual(limiter.consume("client-c", 300), {
    allowed: false,
    retryAfterMs: 800,
  });

  assert.equal(limiter.consume("client-a", 101).allowed, false);
  assert.equal(limiter.cleanup(1_100), 1);
  assert.deepEqual(limiter.consume("client-c", 1_100), { allowed: true });
  assert.equal(limiter.cleanup(1_200), 1);
});
