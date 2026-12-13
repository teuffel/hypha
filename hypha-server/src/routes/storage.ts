/**
 * GET /storage/usage
 *
 * How much disk space HYPHA_DATA_DIR takes: the sync server's SQLite files,
 * uploaded assets, the capture inbox and the signing key. The app shows it
 * in its help panel.
 *
 * Success (200): { "bytes": <number> }
 * Failure (401): { error: "unauthorized" }  (no session cookie)
 *
 * The sizes are the files' lengths, summed on each request. Files that
 * vanish while the directory is walked (SQLite's -wal/-shm) are skipped.
 */

import { lstat, readdir } from "node:fs/promises";
import { join } from "node:path";
import type { FastifyPluginAsync } from "fastify";

import type { HyphaRuntime } from "../config.js";
import type { SessionStore } from "../auth/session.js";
import { requireSession } from "../plugin-cache.js";

interface StorageDeps {
  config: HyphaRuntime;
  sessions: SessionStore;
}

function isGone(err: unknown): boolean {
  return (err as NodeJS.ErrnoException).code === "ENOENT";
}

export async function directorySize(dir: string): Promise<number> {
  let total = 0;
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const path = join(dir, entry.name);
    try {
      if (entry.isDirectory()) {
        total += await directorySize(path);
      } else if (entry.isFile()) {
        total += (await lstat(path)).size;
      }
    } catch (err) {
      if (!isGone(err)) throw err;
    }
  }
  return total;
}

export const storageRoute: FastifyPluginAsync<StorageDeps> = async (app, deps) => {
  app.get("/storage/usage", { preHandler: requireSession(deps.sessions) }, async (_request, reply) => {
    reply.header("Cache-Control", "no-store");
    return { bytes: await directorySize(deps.config.dataDir) };
  });
};
