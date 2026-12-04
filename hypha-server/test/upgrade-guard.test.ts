/**
 * Tests for the guard in front of the WebSocket proxy.
 *
 * Raw sockets on purpose: the point is what the server writes back and
 * whether it closes the connection, which a WebSocket client hides.
 */

import test from "node:test";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import assert from "node:assert/strict";
import http, { type AddressInfo } from "node:http";
import net from "node:net";
import { createHash } from "node:crypto";
import bcrypt from "bcryptjs";
import { generateKeyPair, exportJWK } from "jose";

import { buildApp } from "../src/app.ts";
import { signHyphaJwt } from "../src/auth/jwt.ts";
import type { HyphaRuntime } from "../src/config.ts";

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
    accessCodeHash: await bcrypt.hash("ignored", 4),
    jwtIssuer: "https://hypha.test/issuer",
    jwtAudience: "hypha-test-audience",
    jwtTtl: "1h",
    sessionTtlSeconds: 3600,
    cookieSecure: false,
    signingKid: "hypha-test-key",
    staticDirs: [],
    dbSyncInternalPort: 0,
    // Own directory per test process: the session store persists into it,
    // and test files run in parallel.
    dataDir: mkdtempSync(join(tmpdir(), "hypha-test-")),
    signingPrivateKey: privateKey,
    signingPublicJwk: publicJwk,
  };
}

/** Stand-in for the node-adapter: completes every WebSocket handshake. */
async function startWsUpstream(): Promise<{
  url: string;
  upgrades: string[];
  close: () => Promise<void>;
}> {
  const upgrades: string[] = [];
  const sockets = new Set<net.Socket>();
  const server = http.createServer((_req, res) => res.writeHead(404).end());
  server.on("upgrade", (req, socket) => {
    upgrades.push(req.url ?? "");
    sockets.add(socket as net.Socket);
    const accept = createHash("sha1")
      .update(`${req.headers["sec-websocket-key"]}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`)
      .digest("base64");
    socket.write(
      "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        `Sec-WebSocket-Accept: ${accept}\r\n\r\n`,
    );
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
  const { port } = server.address() as AddressInfo;
  return {
    url: `http://127.0.0.1:${port}`,
    upgrades,
    close: () =>
      new Promise<void>((resolve) => {
        for (const socket of sockets) socket.destroy();
        server.close(() => resolve());
      }),
  };
}

interface UpgradeOutcome {
  /** First line of what the server wrote, "" when it wrote nothing. */
  statusLine: string;
  /** Whether the server closed the connection within `waitMs`. */
  closed: boolean;
}

function requestUpgrade(port: number, path: string, waitMs = 1500): Promise<UpgradeOutcome> {
  return new Promise((resolve) => {
    let data = "";
    let settled = false;
    const socket = net.connect(port, "127.0.0.1", () => {
      socket.write(
        `GET ${path} HTTP/1.1\r\nHost: 127.0.0.1:${port}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n` +
          "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n",
      );
    });
    const settle = (closed: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      socket.destroy();
      resolve({ statusLine: data.split("\r\n")[0] ?? "", closed });
    };
    socket.on("data", (chunk: Buffer) => {
      data += chunk.toString("latin1");
    });
    socket.on("close", () => settle(true));
    socket.on("error", () => settle(true));
    const timer = setTimeout(() => settle(false), waitMs);
  });
}

async function startHypha(upstreamUrl: string) {
  const config = await makeRuntime();
  const app = await buildApp({ config, syncUpstreamUrl: upstreamUrl, logLevel: "silent" });
  await app.listen({ port: 0, host: "127.0.0.1" });
  const { port } = app.server.address() as AddressInfo;
  return { app, config, port };
}

test("an upgrade on an HTTP-only prefix is answered and closed", async () => {
  // Without the guard these sockets stay open for good: @fastify/http-proxy
  // hijacks the reply and then fails on its missing WebSocket proxy.
  const upstream = await startWsUpstream();
  const { app, port } = await startHypha(upstream.url);
  try {
    for (const path of ["/graphs", "/e2ee/user-keys", "/assets/graph-abc/x.png", "/api/v1/graphs", "/"]) {
      const outcome = await requestUpgrade(port, path);
      assert.deepEqual(outcome, { statusLine: "HTTP/1.1 404 Not Found", closed: true }, path);
    }
    assert.deepEqual(upstream.upgrades, []);
  } finally {
    await app.close();
    await upstream.close();
  }
});

test("a sync upgrade without a valid Hypha token never reaches the adapter", async () => {
  // The adapter leaves a socket open when the token does not even parse
  // ("a.b.c"): its verification rejects and nothing closes the socket.
  const upstream = await startWsUpstream();
  const { app, port } = await startHypha(upstream.url);
  const other = await makeRuntime();
  const foreignToken = await signHyphaJwt(other);
  try {
    for (const path of [
      "/sync/graph-abc",
      "/sync/graph-abc?token=garbage",
      "/sync/graph-abc?token=a.b.c",
      `/sync/graph-abc?token=${foreignToken}`,
    ]) {
      const outcome = await requestUpgrade(port, path);
      assert.deepEqual(outcome, { statusLine: "HTTP/1.1 401 Unauthorized", closed: true }, path);
    }
    assert.deepEqual(upstream.upgrades, []);
  } finally {
    await app.close();
    await upstream.close();
  }
});

test("a sync upgrade with a valid Hypha token is proxied to the adapter", async () => {
  const upstream = await startWsUpstream();
  const { app, config, port } = await startHypha(upstream.url);
  const token = await signHyphaJwt(config);
  try {
    const viaQuery = await requestUpgrade(port, `/sync/graph-abc?token=${token}`, 500);
    assert.equal(viaQuery.statusLine, "HTTP/1.1 101 Switching Protocols");
    assert.equal(upstream.upgrades.length, 1);
    assert.equal(upstream.upgrades[0], `/sync/graph-abc?token=${token}`);
  } finally {
    await app.close();
    await upstream.close();
  }
});
