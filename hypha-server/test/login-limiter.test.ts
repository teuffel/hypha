/**
 * Limit on access-code attempts: the limiter on its own with a fake clock,
 * and POST /auth/login through it.
 */

import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import bcrypt from "bcryptjs";
import { generateKeyPair, exportJWK } from "jose";

import { buildApp } from "../src/app.ts";
import type { HyphaRuntime } from "../src/config.ts";
import { LoginLimiter } from "../src/auth/login-limiter.ts";

function fakeClock() {
  let now = 1_000_000;
  return { now: () => now, advance: (ms: number) => (now += ms) };
}

const wrong = async () => false;
const correct = async () => true;

/** Seconds the limiter makes the next attempt wait (0: it would run). */
async function blockedFor(limiter: LoginLimiter): Promise<number> {
  // A correct code that is let through resets the count, so probe only
  // where the test expects a block or ends afterwards.
  const result = await limiter.attempt(correct);
  return "retryAfter" in result ? result.retryAfter : 0;
}

test("LoginLimiter — five wrong codes in a row are free, the fifth starts a 1 s block", async () => {
  const clock = fakeClock();
  const limiter = new LoginLimiter(clock.now);
  for (let i = 0; i < 5; i++) {
    assert.deepEqual(await limiter.attempt(wrong), { ok: false }, `wrong code ${i + 1} is verified`);
  }
  assert.deepEqual(await limiter.attempt(correct), { retryAfter: 1 }, "even the correct code waits");
  clock.advance(999);
  assert.deepEqual(await limiter.attempt(correct), { retryAfter: 1 });
  clock.advance(1);
  assert.deepEqual(await limiter.attempt(correct), { ok: true });
});

test("LoginLimiter — the block doubles with every further wrong code, up to 60 s", async () => {
  const clock = fakeClock();
  const limiter = new LoginLimiter(clock.now);
  for (let i = 0; i < 5; i++) await limiter.attempt(wrong);
  const blocks: number[] = [];
  for (let i = 0; i < 8; i++) {
    clock.advance(60_000);
    assert.deepEqual(await limiter.attempt(wrong), { ok: false });
    const next = await limiter.attempt(wrong);
    blocks.push("retryAfter" in next ? next.retryAfter : 0);
  }
  assert.deepEqual(blocks, [2, 4, 8, 16, 32, 60, 60, 60]);
});

test("LoginLimiter — a correct code starts over", async () => {
  const clock = fakeClock();
  const limiter = new LoginLimiter(clock.now);
  for (let i = 0; i < 4; i++) await limiter.attempt(wrong);
  assert.deepEqual(await limiter.attempt(correct), { ok: true });
  for (let i = 0; i < 4; i++) await limiter.attempt(wrong);
  assert.equal(await blockedFor(limiter), 0, "four wrong codes after a correct one do not block");
});

test("LoginLimiter — 15 minutes without a wrong code start over", async () => {
  const clock = fakeClock();
  const limiter = new LoginLimiter(clock.now);
  for (let i = 0; i < 4; i++) await limiter.attempt(wrong);
  clock.advance(15 * 60_000 + 1);
  await limiter.attempt(wrong);
  assert.equal(await blockedFor(limiter), 0, "counted as the first wrong code, not the fifth");
});

test("LoginLimiter — attempts at the same time are verified one after the other", async () => {
  const limiter = new LoginLimiter(fakeClock().now);
  let running = 0;
  let mostAtOnce = 0;
  const slowCorrect = async () => {
    running += 1;
    mostAtOnce = Math.max(mostAtOnce, running);
    await sleep(5);
    running -= 1;
    return true;
  };
  const results = await Promise.all(Array.from({ length: 10 }, () => limiter.attempt(slowCorrect)));
  assert.deepEqual(results, Array(10).fill({ ok: true }), "all ten are let through");
  assert.equal(mostAtOnce, 1);
});

test("LoginLimiter — more than ten attempts at once are turned away", async () => {
  const limiter = new LoginLimiter(fakeClock().now);
  const results = await Promise.all(Array.from({ length: 12 }, () => limiter.attempt(correct)));
  assert.deepEqual(results.slice(0, 10), Array(10).fill({ ok: true }));
  assert.deepEqual(results.slice(10), [{ retryAfter: 1 }, { retryAfter: 1 }]);
  assert.deepEqual(await limiter.attempt(correct), { ok: true }, "the queue drains");
});

test("LoginLimiter — a verification that throws does not block the queue", async () => {
  const limiter = new LoginLimiter(fakeClock().now);
  await assert.rejects(
    limiter.attempt(async () => {
      throw new Error("bcrypt failed");
    }),
    /bcrypt failed/,
  );
  assert.deepEqual(await limiter.attempt(correct), { ok: true });
});

const ACCESS_CODE = "test-access-code";

async function makeApp() {
  const { privateKey, publicKey } = await generateKeyPair("RS256", { extractable: true });
  const config: HyphaRuntime = {
    port: 0,
    host: "127.0.0.1",
    username: "hypha-user",
    userUuid: "00000000-0000-0000-0000-000000000001",
    email: "user@hypha.test",
    accessCodeHash: await bcrypt.hash(ACCESS_CODE, 4),
    jwtIssuer: "https://hypha.test/issuer",
    jwtAudience: "hypha-test-audience",
    jwtTtl: "1h",
    sessionTtlSeconds: 3600,
    cookieSecure: false,
    signingKid: "hypha-test-key",
    staticDirs: [],
    dbSyncInternalPort: 0,
    dataDir: mkdtempSync(join(tmpdir(), "hypha-test-")),
    signingPrivateKey: privateKey,
    signingPublicJwk: await exportJWK(publicKey),
  };
  return buildApp({ config, logLevel: "silent" });
}

test("POST /auth/login — after five wrong codes even the correct one waits, then works", async () => {
  const app = await makeApp();
  const login = (code: unknown) => app.inject({ method: "POST", url: "/auth/login", payload: { code } });
  try {
    for (let i = 0; i < 5; i++) {
      assert.equal((await login("wrong-code")).statusCode, 401);
    }
    const blocked = await login(ACCESS_CODE);
    assert.equal(blocked.statusCode, 429);
    assert.equal(blocked.headers["retry-after"], "1");
    assert.deepEqual(blocked.json(), { error: "too_many_attempts", "retry-after": 1 });
    assert.equal(blocked.headers["set-cookie"], undefined);

    await sleep(1050);
    assert.equal((await login(ACCESS_CODE)).statusCode, 200);
  } finally {
    await app.close();
  }
});

test("POST /auth/login — requests without a code are not counted as attempts", async () => {
  const app = await makeApp();
  try {
    for (let i = 0; i < 10; i++) {
      assert.equal((await app.inject({ method: "POST", url: "/auth/login", payload: {} })).statusCode, 401);
    }
    const res = await app.inject({ method: "POST", url: "/auth/login", payload: { code: ACCESS_CODE } });
    assert.equal(res.statusCode, 200);
  } finally {
    await app.close();
  }
});

test("POST /auth/login — two logins at the same moment both succeed", async () => {
  const app = await makeApp();
  try {
    const statuses = (
      await Promise.all(
        [1, 2].map(() => app.inject({ method: "POST", url: "/auth/login", payload: { code: ACCESS_CODE } })),
      )
    ).map((r) => r.statusCode);
    assert.deepEqual(statuses, [200, 200]);
  } finally {
    await app.close();
  }
});

test("POST /auth/login — of a flood of wrong codes only five are verified", async () => {
  const app = await makeApp();
  try {
    const statuses = (
      await Promise.all(
        Array.from({ length: 30 }, () => app.inject({ method: "POST", url: "/auth/login", payload: { code: "wrong-code" } })),
      )
    ).map((r) => r.statusCode);
    assert.equal(statuses.filter((s) => s === 401).length, 5, `got ${statuses.join(",")}`);
    assert.equal(statuses.filter((s) => s === 429).length, 25);
  } finally {
    await app.close();
  }
});
