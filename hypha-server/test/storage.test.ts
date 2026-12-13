/**
 * GET /storage/usage — the size of HYPHA_DATA_DIR, shown in the app's help panel.
 */

import test from "node:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import bcrypt from "bcryptjs";
import { generateKeyPair, exportJWK } from "jose";

import { buildApp } from "../src/app.ts";
import { directorySize } from "../src/routes/storage.ts";
import type { HyphaRuntime } from "../src/config.ts";

const ACCESS_CODE = "storage-test";

async function makeRuntime(): Promise<HyphaRuntime> {
  const { privateKey, publicKey } = await generateKeyPair("RS256", { extractable: true });
  const publicJwk = await exportJWK(publicKey);
  publicJwk.kid = "hypha-test-key";
  publicJwk.use = "sig";
  publicJwk.alg = "RS256";
  return {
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
    dataDir: await mkdtemp(join(tmpdir(), "hypha-storage-")),
    signingPrivateKey: privateKey,
    signingPublicJwk: publicJwk,
  };
}

test("GET /storage/usage — needs a session", async () => {
  const app = await buildApp({ config: await makeRuntime(), logLevel: "silent" });

  const res = await app.inject({ method: "GET", url: "/storage/usage" });

  assert.equal(res.statusCode, 401);
  await app.close();
});

test("GET /storage/usage — sums the files below the data dir", async () => {
  const config = await makeRuntime();
  const app = await buildApp({ config, logLevel: "silent" });
  const login = await app.inject({ method: "POST", url: "/auth/login", payload: { code: ACCESS_CODE } });
  const session = login.cookies.find((c) => c.name === "hypha-session");
  assert.ok(session, "test login must set the session cookie");
  // The login may have written files of its own (sessions).
  const before = await directorySize(config.dataDir);
  await mkdir(join(config.dataDir, "assets", "g1"), { recursive: true });
  await writeFile(join(config.dataDir, "db.sqlite"), Buffer.alloc(1000));
  await writeFile(join(config.dataDir, "assets", "g1", "a.png"), Buffer.alloc(234));

  const res = await app.inject({
    method: "GET",
    url: "/storage/usage",
    headers: { cookie: `hypha-session=${session.value}` },
  });

  assert.equal(res.statusCode, 200);
  assert.deepEqual(res.json(), { bytes: before + 1234 });
  await app.close();
});
