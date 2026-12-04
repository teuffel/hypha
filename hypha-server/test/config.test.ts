/**
 * loadConfig fails fast on values that would otherwise break silently at
 * runtime (every login 401, sessions that never expire, a 500 at the first
 * login).
 */

import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { loadConfig } from "../src/config.ts";
import { signHyphaJwt, verifyHyphaJwt } from "../src/auth/jwt.ts";

const VALID_HASH = "$2b$10$QsHRSpOlRo8R7Be1GspghOlxi5beCNAN2b2en9F7mezJZ253gNui2";

async function withEnv<T>(env: Record<string, string | undefined>, f: () => Promise<T>): Promise<T> {
  const previous: Record<string, string | undefined> = {};
  for (const [k, v] of Object.entries(env)) {
    previous[k] = process.env[k];
    if (v === undefined) delete process.env[k];
    else process.env[k] = v;
  }
  try {
    return await f();
  } finally {
    for (const [k, v] of Object.entries(previous)) {
      if (v === undefined) delete process.env[k];
      else process.env[k] = v;
    }
  }
}

const BASE = {
  HYPHA_ACCESS_CODE_HASH: VALID_HASH,
  HYPHA_JWT_ISSUER: "https://hypha.test",
  HYPHA_JWT_AUDIENCE: "hypha-test",
  // loadConfig keeps the signing key here.
  HYPHA_DATA_DIR: mkdtempSync(join(tmpdir(), "hypha-config-test-")),
  HYPHA_JWT_TTL: undefined,
  HYPHA_SESSION_TTL_SECONDS: undefined,
  HYPHA_COOKIE_SECURE: undefined,
  PORT: undefined,
  HYPHA_DB_SYNC_PORT: undefined,
};

test("loadConfig — accepts the defaults with a valid hash", async () => {
  const config = await withEnv(BASE, () => loadConfig());
  assert.equal(config.accessCodeHash, VALID_HASH);
  assert.equal(config.cookieSecure, true, "https issuer");
  assert.equal(config.sessionTtlSeconds, 2592000);
});

test("loadConfig — Secure cookie follows the issuer scheme unless set", async () => {
  assert.equal((await withEnv({ ...BASE, HYPHA_JWT_ISSUER: "https://notes.example.org" }, () => loadConfig())).cookieSecure, true);
  assert.equal((await withEnv({ ...BASE, HYPHA_JWT_ISSUER: "http://localhost:3000" }, () => loadConfig())).cookieSecure, false);
  assert.equal(
    (await withEnv({ ...BASE, HYPHA_JWT_ISSUER: "https://notes.example.org", HYPHA_COOKIE_SECURE: "false" }, () => loadConfig()))
      .cookieSecure,
    false,
  );
});

test("loadConfig — rejects a hash mangled by unquoted $ in .env", async () => {
  // what docker compose leaves of $2b$10$<53 chars> when $2b and $10 expand to ""
  await assert.rejects(
    withEnv({ ...BASE, HYPHA_ACCESS_CODE_HASH: "QsHRSpOlRo8R7Be1GspghOlxi5beCNAN2b2en9F7mezJZ253gNui2" }, () =>
      loadConfig(),
    ),
    /HYPHA_ACCESS_CODE_HASH is not a bcrypt hash/,
  );
});

test("loadConfig — rejects malformed numbers, booleans and durations", async () => {
  await assert.rejects(withEnv({ ...BASE, HYPHA_SESSION_TTL_SECONDS: "30 days" }, () => loadConfig()), /HYPHA_SESSION_TTL_SECONDS/);
  await assert.rejects(withEnv({ ...BASE, HYPHA_COOKIE_SECURE: "True" }, () => loadConfig()), /HYPHA_COOKIE_SECURE/);
  await assert.rejects(withEnv({ ...BASE, PORT: "http" }, () => loadConfig()), /PORT/);
  await assert.rejects(withEnv({ ...BASE, HYPHA_JWT_TTL: "a month" }, () => loadConfig()), /HYPHA_JWT_TTL/);
});

test("loadConfig — a token outlives a restart on the same data directory", async () => {
  const env = { ...BASE, HYPHA_DATA_DIR: mkdtempSync(join(tmpdir(), "hypha-config-test-")) };
  const before = await withEnv(env, () => loadConfig());
  const token = await signHyphaJwt(before);
  const after = await withEnv(env, () => loadConfig());
  assert.equal(await verifyHyphaJwt(token, after), true);
  assert.deepEqual(after.signingPublicJwk, before.signingPublicJwk);
});

test("loadConfig — another data directory has another key", async () => {
  const first = await withEnv(BASE, () => loadConfig());
  const second = await withEnv({ ...BASE, HYPHA_DATA_DIR: mkdtempSync(join(tmpdir(), "hypha-config-test-")) }, () =>
    loadConfig(),
  );
  assert.equal(await verifyHyphaJwt(await signHyphaJwt(first), second), false);
});

test("loadConfig — the key file is private and the published key is public only", async () => {
  const dir = mkdtempSync(join(tmpdir(), "hypha-config-test-"));
  const config = await withEnv({ ...BASE, HYPHA_DATA_DIR: dir }, () => loadConfig());
  const path = join(dir, "signing-key.json");
  assert.equal(statSync(path).mode & 0o777, 0o600);
  assert.ok(JSON.parse(readFileSync(path, "utf8")).d, "the file holds the private key");
  assert.deepEqual(Object.keys(config.signingPublicJwk).sort(), ["alg", "e", "kid", "kty", "n", "use"]);
});

test("loadConfig — a damaged key file stops the start instead of replacing the key", async () => {
  const dir = mkdtempSync(join(tmpdir(), "hypha-config-test-"));
  const path = join(dir, "signing-key.json");
  writeFileSync(path, "{ truncated");
  await assert.rejects(withEnv({ ...BASE, HYPHA_DATA_DIR: dir }, () => loadConfig()), /signing-key\.json is not valid JSON/);
  writeFileSync(path, JSON.stringify({ kty: "RSA", n: "x", e: "AQAB" }));
  await assert.rejects(
    withEnv({ ...BASE, HYPHA_DATA_DIR: dir }, () => loadConfig()),
    /signing-key\.json does not hold an RSA private key/,
  );
  assert.equal(readFileSync(path, "utf8"), JSON.stringify({ kty: "RSA", n: "x", e: "AQAB" }), "left untouched");
});
