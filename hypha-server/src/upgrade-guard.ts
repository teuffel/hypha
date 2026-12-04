/**
 * Guard in front of the WebSocket proxy.
 *
 * Only `/sync/<graph-id>` speaks WebSocket, and only with a Hypha JWT in
 * `?token=` (or an `Authorization: Bearer` header). Every other HTTP Upgrade
 * request used to leave its socket open for good, without a login:
 *
 *   - On the HTTP-only proxy prefixes (/graphs, /e2ee, /assets, /api)
 *     @fastify/http-proxy hijacks the reply for an upgrade and then fails
 *     on its missing WebSocket proxy, so nothing ever answers or closes.
 *   - On /sync the node-adapter verifies the token in a promise chain that
 *     has no error handler. A token that does not even parse rejects there
 *     and the adapter never closes its side.
 *
 * The guard answers those requests itself and closes the socket. The
 * node-adapter still decides who may open which graph: a token that passes
 * here is verified there again, against the same key.
 */

import type { IncomingMessage } from "node:http";
import type { Duplex } from "node:stream";
import type { FastifyInstance } from "fastify";

import type { HyphaRuntime } from "./config.js";
import { verifyHyphaJwt } from "./auth/jwt.js";

type UpgradeListener = (req: IncomingMessage, socket: Duplex, head: Buffer) => void;

function refuse(socket: Duplex, status: number, reason: string): void {
  socket.end(`HTTP/1.1 ${status} ${reason}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
}

function tokenFrom(req: IncomingMessage, url: URL): string | null {
  const auth = req.headers.authorization;
  if (typeof auth === "string" && auth.startsWith("Bearer ")) {
    return auth.slice("Bearer ".length);
  }
  return url.searchParams.get("token");
}

/**
 * Put the guard in front of the upgrade listeners registered so far. Call
 * it after the proxy routes are registered.
 */
export function installUpgradeGuard(app: FastifyInstance, config: HyphaRuntime): void {
  const proxied = app.server.listeners("upgrade") as UpgradeListener[];
  if (proxied.length === 0) {
    throw new Error("upgrade-guard: no WebSocket proxy is registered yet");
  }
  app.server.removeAllListeners("upgrade");

  app.server.on("upgrade", (req: IncomingMessage, socket: Duplex, head: Buffer) => {
    // Nothing else listens until the proxy takes over; an unhandled socket
    // error (peer reset while the token is verified) would end the process.
    socket.on("error", () => socket.destroy());

    const url = new URL(req.url ?? "/", "http://localhost");
    if (!url.pathname.startsWith("/sync/")) {
      refuse(socket, 404, "Not Found");
      return;
    }
    const token = tokenFrom(req, url);
    if (!token) {
      refuse(socket, 401, "Unauthorized");
      return;
    }
    void verifyHyphaJwt(token, config).then((valid) => {
      if (socket.destroyed) return;
      if (!valid) {
        refuse(socket, 401, "Unauthorized");
        return;
      }
      for (const listener of proxied) {
        listener.call(app.server, req, socket, head);
      }
    });
  });
}
