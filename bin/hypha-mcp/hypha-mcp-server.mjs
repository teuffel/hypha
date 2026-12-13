#!/usr/bin/env node
// Thin MCP (stdio) server bridging opencode to a Hypha graph.
//
// Self-bootstrapping (like the redmine MCP that `docker run`s its server): on
// the FIRST tool call this process brings up the RTC-synced db-worker-node
// daemon itself (auth -> sync config -> download-if-missing -> sync start), so
// you do NOT need to run hypha-sync-up.sh first. The daemon is detached and
// persists across opencode restarts; subsequent startups just reuse it.
//
// Each tool shells out to the built logseq CLI (static/logseq-cli.js) against
// the local replica. The daemon holds the DB lock + RTC connection; this proxy
// is otherwise stateless. Reads see live data; writes flow through
// apply-outliner-ops -> :db-sync listener -> RTC -> node-adapter -> browsers.
//
// IMPORTANT: never write to stdout here (it carries the JSON-RPC stream). All
// diagnostics go to stderr. The MCP handshake returns immediately; bootstrap is
// lazy, so set a generous `timeout` on the opencode mcp entry for cold starts.

import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { dirname, resolve, join, isAbsolute } from "node:path";
import { homedir } from "node:os";
import { existsSync, readFileSync, unlinkSync } from "node:fs";
import { createHash } from "node:crypto";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, "..", "..");

const CLI = process.env.HYPHA_CLI ?? resolve(REPO, "static", "logseq-cli.js");
const AUTH = resolve(HERE, "hypha-auth.mjs");
const requireEnv = (name, hint) => {
  const v = process.env[name];
  if (!v) {
    console.error(`[hypha-mcp] set ${name} (${hint})`);
    process.exit(1);
  }
  return v;
};
const GRAPH = requireEnv("HYPHA_GRAPH", "remote graph name");
const ROOT = process.env.HYPHA_ROOT ?? resolve(homedir(), ".local", "share", "hypha-cli-graph");
// cli.edn lives at ~/logseq/cli.edn regardless of --root-dir; --config decouples
// the (global) sync config from the (replica) root-dir, so writes hit Hypha.
const CONFIG = process.env.HYPHA_CONFIG ?? resolve(homedir(), "logseq", "cli.edn");
const HYPHA_URL = requireEnv("HYPHA_URL", "e.g. https://hypha.example.com");
const WS_URL = process.env.HYPHA_WS_URL ?? `${HYPHA_URL.replace(/^http/, "ws")}/sync/%s`;
const DB_PATH = join(ROOT, "graphs", GRAPH, "db.sqlite");
const LOCK_PATH = join(ROOT, "graphs", GRAPH, "db-worker.lock");
const NO_BOOTSTRAP = process.env.HYPHA_NO_BOOTSTRAP === "1";
// The CLI only keeps a db-worker-node whose build revision matches its own; on a
// mismatch it stops and respawns the worker on every call, and the respawned
// worker runs without RTC sync. static/db-worker-node.js is overwritten by any
// shadow-cljs dev build (e.g. `pnpm cljs:watch`), so use the release bundle in
// dist/, which is built together with the CLI (see README).
const WORKER_SCRIPT = process.env.LOGSEQ_DB_WORKER_NODE_SCRIPT ?? resolve(REPO, "dist", "db-worker-node.js");

const log = (...m) => console.error("[hypha-mcp]", ...m);

// Spawn a node script/CLI and collect stdout. Never throws.
function run(scriptArgs, { extraEnv } = {}) {
  return new Promise((res) => {
    const child = spawn(process.execPath, scriptArgs, {
      stdio: ["ignore", "pipe", "pipe"],
      env: extraEnv ? { ...process.env, ...extraEnv } : process.env,
    });
    let out = "";
    let err = "";
    child.stdout.on("data", (d) => (out += d));
    child.stderr.on("data", (d) => (err += d));
    child.on("error", (e) => res({ ok: false, text: `spawn error: ${e.message}` }));
    child.on("close", (code) =>
      // On failure keep stdout too: the CLI prints its JSON error there, while
      // stderr usually only carries Node warnings.
      res(code === 0 ? { ok: true, text: out.trim() || "(no output)" } : { ok: false, text: [`exited ${code}`, out.trim(), err.trim()].filter(Boolean).join("\n") }),
    );
  });
}

// Run the logseq CLI with graph/config/root-dir always applied (no bootstrap).
// Spawns with the same node binary running this process (must be Node >= 22.5
// for the worker's node:sqlite), so opencode launching us with node22 is enough.
const runCliRaw = (args) =>
  run([CLI, ...args, "--graph", GRAPH, "--config", CONFIG, "--root-dir", ROOT], {
    extraEnv: { LOGSEQ_DB_WORKER_NODE_SCRIPT: WORKER_SCRIPT },
  });

// --- Self-bootstrap --------------------------------------------------------
// Idempotent bring-up of the RTC-synced daemon. We do NOT pre-check status
// (that would spawn a worker just to ask, and can stall on a stale lock from an
// unclean shutdown). Instead we always run the sequence: when the daemon is
// already up and synced every step is a fast no-op (sync start returns "open"
// in ~1s); when cold it auth/config/download(once)/start. `server cleanup`
// first clears any orphaned server-list entry left by a reboot/kill.
let bootstrapPromise = null;

// Remove a db-worker lock left behind by an unclean shutdown (e.g. reboot).
// Only removes it when the owning pid is dead, so it never steals a live lock.
// A stale lock otherwise makes the next cold spawn hang on orphan recovery.
function clearStaleLock() {
  if (!existsSync(LOCK_PATH)) return;
  try {
    const pid = JSON.parse(readFileSync(LOCK_PATH, "utf8")).pid;
    if (typeof pid !== "number") return;
    try {
      process.kill(pid, 0); // alive -> keep lock
    } catch {
      unlinkSync(LOCK_PATH); // dead pid -> stale lock, remove it
      log(`removed stale db-worker lock (dead pid ${pid})`);
    }
  } catch (e) {
    log("could not inspect lock file:", e.message);
  }
}

async function bootstrap() {
  if (NO_BOOTSTRAP) {
    log("HYPHA_NO_BOOTSTRAP=1, skipping bootstrap");
    return;
  }
  log("ensuring synced daemon (cleanup stale entries)...");
  clearStaleLock();
  await runCliRaw(["server", "cleanup"]); // best-effort; ignore result

  log("auth...");
  const auth = await run([AUTH], { extraEnv: { HYPHA_URL } });
  if (!auth.ok) throw new Error(`auth failed: ${auth.text}`);

  await runCliRaw(["sync", "config", "set", "ws-url", WS_URL]);
  await runCliRaw(["sync", "config", "set", "http-base", HYPHA_URL]);

  if (!existsSync(DB_PATH)) {
    log("downloading graph (first run, may take a while)...");
    const dl = await runCliRaw(["sync", "download", "--progress"]);
    if (!dl.ok) throw new Error(`download failed: ${dl.text}`);
  }

  log("sync start...");
  const start = await runCliRaw(["sync", "start", "--output", "json"]);
  if (!start.ok) throw new Error(`sync start failed: ${start.text}`);
  log(/"ws-state":"open"/.test(start.text) ? "sync ready (ws-state open)" : "sync started (ws-state not yet open)");
}

// Memoized; every tool awaits this so the first call brings sync up.
function ensureReady() {
  if (!bootstrapPromise) {
    bootstrapPromise = bootstrap().catch((e) => {
      bootstrapPromise = null; // allow retry on next tool call
      throw e;
    });
  }
  return bootstrapPromise;
}

// Tool entrypoint: ensure sync, then run the CLI. Bootstrap errors surface as
// an MCP error response rather than crashing the server.
async function runCli(args) {
  try {
    await ensureReady();
  } catch (e) {
    return { ok: false, text: `hypha sync bootstrap failed: ${e.message}` };
  }
  return runCliRaw(args);
}

// The worker can lose its RTC connection after bootstrap (restart, crash,
// revision mismatch). A write then only lands in the local replica. So after
// every write, check the sync state and restart sync if needed; that also
// pushes the pending local change. If sync cannot be restarted, the caller
// gets an error instead of a silent local-only write.
async function ensureSyncOpen() {
  const status = await runCliRaw(["sync", "status", "--output", "json"]);
  if (status.ok && /"ws-state":"open"/.test(status.text)) return { ok: true };
  log("sync not open after write, restarting sync...");
  const start = await runCliRaw(["sync", "start", "--output", "json"]);
  if (start.ok && /"ws-state":"open"/.test(start.text)) return { ok: true };
  return { ok: false, text: start.text };
}

async function runCliWrite(args) {
  const result = await runCli(args);
  if (!result.ok) return result;
  const sync = await ensureSyncOpen();
  if (sync.ok) return result;
  return {
    ok: false,
    text: `${result.text}\nWARNING: change saved only in the local replica, sync could not be restarted:\n${sync.text}`,
  };
}

function mcpText({ ok, text }) {
  return { content: [{ type: "text", text }], ...(ok ? {} : { isError: true }) };
}

// Serialize a JS string array to an EDN vector of strings, e.g.
// ["AI-GENERATED","CLI"] -> ["AI-GENERATED" "CLI"]. Used for --update-tags.
function ednStringVector(items) {
  const esc = (s) => `"${String(s).replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
  return `[${items.map(esc).join(" ")}]`;
}

// Push an optional flag/value pair onto an args array when the value is set.
function pushOpt(args, flag, value) {
  if (value !== undefined && value !== null && value !== "") args.push(flag, String(value));
}

// Pick the CLI flag for targeting an existing entity. Read tools expose
// `db/id`, so we accept either `id` (db/id) or `uuid`. Returns [] when neither
// is given (caller decides whether that's create-mode or an error).
function entitySelector({ id, uuid }) {
  if (uuid) return ["--uuid", String(uuid)];
  if (id !== undefined && id !== null && String(id) !== "") return ["--id", String(id)];
  return [];
}

// Pick the CLI flag for where a new (or moved) block goes: a page or a block.
// Returns { args } or { error }; args is [] when no target is given.
function targetSelector({ targetPage, targetId, targetUuid }) {
  const given = [
    targetPage ? ["--target-page", targetPage] : null,
    targetId !== undefined && targetId !== null && String(targetId) !== "" ? ["--target-id", String(targetId)] : null,
    targetUuid ? ["--target-uuid", targetUuid] : null,
  ].filter(Boolean);
  if (given.length > 1) return { error: "provide only one of targetPage, targetId, targetUuid" };
  return { args: given[0] ?? [] };
}

const targetInputs = {
  targetPage: z.string().optional().describe("Target page name"),
  targetId: z.union([z.number(), z.string()]).optional().describe("Target block db/id"),
  targetUuid: z.string().optional().describe("Target block uuid"),
  pos: z
    .enum(["first-child", "last-child", "sibling"])
    .optional()
    .describe("Position relative to a target block (default: last child); sibling needs targetId/targetUuid"),
};

// Serialize a nested block tree ([{title, children?}]) to the markdown outline
// the `logseq upsert block --blocks` flag expects, e.g.
//   - Obst
//     - Äpfel
// Continuation lines of a multi-line title stay inside their block.
function markdownBlockTree(nodes, depth = 0) {
  const indent = "  ".repeat(depth);
  return nodes
    .map((n) => {
      const [first, ...rest] = String(n.title).split("\n");
      const lines = [`${indent}- ${first}`, ...rest.map((line) => `${indent}  ${line}`)];
      if (n.children && n.children.length) lines.push(markdownBlockTree(n.children, depth + 1));
      return lines.join("\n");
    })
    .join("\n");
}

const server = new McpServer({ name: "Hypha MCP Server", version: "0.1.0" });

server.registerTool(
  "get_page",
  {
    title: "Get Page",
    description:
      "Get a page's content tree (blocks). A tag or property is also a page. " +
      "Accepts the page name or its title as shown by list_pages (e.g. a journal title like 'Monday, 23.11.2026').",
    inputSchema: { pageName: z.string().describe("The page's name or title") },
  },
  async ({ pageName }) => {
    const byName = await runCli(["show", "--page", pageName, "--output", "json"]);
    if (byName.ok || !byName.text.includes('"page-not-found"')) return mcpText(byName);
    // `show --page` matches :block/name. For journals that is the internal date
    // name (e.g. "nov 23rd, 2026"), not the displayed title from list_pages, so
    // resolve the page by its exact title instead.
    const query = await runCli([
      "query",
      "--query", "[:find [?e ...] :in $ ?title :where [?e :block/title ?title] [?e :block/name]]",
      "--inputs", ednStringVector([pageName]),
      "--output", "json",
    ]);
    if (!query.ok) return mcpText(query);
    const ids = JSON.parse(query.text).data.result;
    if (ids.length === 0) return mcpText(byName);
    if (ids.length > 1) {
      return mcpText({ ok: false, text: `get_page: title "${pageName}" matches several pages (db/ids ${ids.join(", ")}); use one id` });
    }
    return mcpText(await runCli(["show", "--id", String(ids[0]), "--output", "json"]));
  },
);

server.registerTool(
  "list_pages",
  {
    title: "List Pages",
    description: "List pages in the graph.",
    inputSchema: {
      limit: z.number().int().optional().describe("Max number of pages"),
    },
  },
  async ({ limit }) => {
    const args = ["list", "page", "--output", "json"];
    if (limit) args.push("--limit", String(limit));
    return mcpText(await runCli(args));
  },
);

server.registerTool(
  "search_blocks",
  {
    title: "Search Blocks",
    description: "Search the graph for blocks whose content contains the search term.",
    inputSchema: { searchTerm: z.string().describe("Text to search for") },
  },
  async ({ searchTerm }) =>
    mcpText(await runCli(["search", "block", "--content", searchTerm, "--output", "json"])),
);

for (const [kind, plural, Plural] of [
  ["page", "pages", "Pages"],
  ["tag", "tags", "Tags"],
  ["property", "properties", "Properties"],
]) {
  server.registerTool(
    `search_${plural}`,
    {
      title: `Search ${Plural}`,
      description: `Search the graph for ${plural} whose title contains the search term.`,
      inputSchema: { searchTerm: z.string().describe("Text to search for") },
    },
    async ({ searchTerm }) =>
      mcpText(await runCli(["search", kind, "--content", searchTerm, "--output", "json"])),
  );
}

const listInputs = (fields) => ({
  limit: z.number().int().optional().describe("Max number of results"),
  offset: z.number().int().optional().describe("Skip this many results"),
  sort: z.enum(fields).optional().describe("Sort field"),
  order: z.enum(["asc", "desc"]).optional().describe("Sort order"),
});

function pushListOpts(args, { limit, offset, sort, order }) {
  pushOpt(args, "--limit", limit);
  pushOpt(args, "--offset", offset);
  pushOpt(args, "--sort", sort);
  pushOpt(args, "--order", order);
}

server.registerTool(
  "list_nodes",
  {
    title: "List Nodes",
    description:
      "List pages and blocks that carry all given tags and/or have the given properties set " +
      "(by name). For filters on property values use query.",
    inputSchema: {
      tags: z.array(z.string()).optional().describe("Tag names, e.g. [\"Meeting\"]"),
      properties: z.array(z.string()).optional().describe("Property names the node must have"),
      ...listInputs(["id", "title", "type", "page-id", "page-title", "created-at", "updated-at"]),
    },
  },
  async ({ tags, properties, ...list }) => {
    if (!tags?.length && !properties?.length) return mcpText({ ok: false, text: "list_nodes: provide tags or properties" });
    const args = ["list", "node", "--output", "json"];
    if (tags?.length) args.push("--tags", tags.join(","));
    if (properties?.length) args.push("--properties", properties.join(","));
    pushListOpts(args, list);
    return mcpText(await runCli(args));
  },
);

server.registerTool(
  "query",
  {
    title: "Query",
    description:
      "Run a read-only Datascript query against the graph, e.g. " +
      "'[:find [(pull ?b [:db/id :block/title]) ...] :in $ ?t :where [?b :block/title ?t]]' " +
      "with inputsEdn '[\"Home\"]'. Use for filters the other read tools do not cover.",
    inputSchema: {
      query: z.string().describe("Datascript query (EDN)"),
      inputsEdn: z.string().optional().describe("EDN vector of values for the query's :in parameters after $"),
    },
  },
  async ({ query, inputsEdn }) => {
    const args = ["query", "--query", query, "--output", "json"];
    pushOpt(args, "--inputs", inputsEdn);
    return mcpText(await runCli(args));
  },
);

const UUID_RE = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

server.registerTool(
  "get_property_history",
  {
    title: "Get Property History",
    description:
      "Read the recorded value-change history of a node's properties. Requires 'Enable property " +
      "history' to have been on for that property when the changes happened (built-in Status is " +
      "tracked by default). Identify the node by page name, blockId (db/id from read tools), or " +
      "blockUuid; optionally filter by property name. Returns entries oldest-first: {at, property, value}.",
    inputSchema: {
      page: z.string().optional().describe("Page name whose property history to read"),
      blockId: z.union([z.number(), z.string()]).optional().describe("Node db/id (from read tools)"),
      blockUuid: z.string().optional().describe("Node uuid"),
      property: z.string().optional().describe("Only return entries for this property name/title"),
    },
  },
  async ({ page, blockId, blockUuid, property }) => {
    let where;
    if (blockId !== undefined && blockId !== null && String(blockId) !== "") {
      where = `[?h :logseq.property.history/block ${Number(blockId)}]`;
    } else if (blockUuid) {
      if (!UUID_RE.test(blockUuid)) return mcpText({ ok: false, text: "get_property_history: invalid blockUuid" });
      where = `[?b :block/uuid #uuid "${blockUuid}"] [?h :logseq.property.history/block ?b]`;
    } else if (page) {
      const lc = page.toLowerCase().replace(/\\/g, "\\\\").replace(/"/g, '\\"');
      where = `[?b :block/name "${lc}"] [?h :logseq.property.history/block ?b]`;
    } else {
      return mcpText({ ok: false, text: "get_property_history: provide page, blockId, or blockUuid" });
    }
    const pull =
      "(pull ?h [:db/id :block/created-at :logseq.property.history/scalar-value " +
      "{:logseq.property.history/ref-value [:db/id :block/title :db/ident]} " +
      "{:logseq.property.history/property [:block/title :db/ident]}])";
    const r = await runCli(["query", "--query", `[:find [${pull} ...] :where ${where}]`, "--output", "json"]);
    if (!r.ok) return mcpText(r);
    try {
      const rows = JSON.parse(r.text)?.data?.result ?? [];
      const entries = rows
        .map((h) => {
          const prop = h["logseq.property.history/property"] ?? {};
          const ref = h["logseq.property.history/ref-value"];
          const scalar = h["logseq.property.history/scalar-value"];
          const at = h["block/created-at"];
          return {
            at: typeof at === "number" ? new Date(at).toISOString() : at ?? null,
            property: prop["block/title"] ?? prop["db/ident"] ?? null,
            value: ref ? ref["block/title"] ?? ref["db/ident"] ?? ref["db/id"] : scalar,
          };
        })
        .filter((e) => !property || (e.property && String(e.property).toLowerCase().includes(property.toLowerCase())))
        .sort((a, b) => String(a.at ?? "").localeCompare(String(b.at ?? "")));
      return mcpText({ ok: true, text: JSON.stringify({ count: entries.length, entries }) });
    } catch {
      return mcpText(r);
    }
  },
);

server.registerTool(
  "upsert_page",
  {
    title: "Upsert Page",
    description:
      "Create a page (or update an existing one) and optionally set its tags, properties, and " +
      "namespace parent. A page IS a node, so it can carry tags/properties just like a block. " +
      "Target by page name or id (db/id from read tools). Tags/properties must already exist " +
      "(upsert_tag/upsert_property). Since '/' is literal in titles, hierarchy is created via " +
      "parent (nests this page under it; the parent page is created if missing). RTC-synced.",
    inputSchema: {
      page: z.string().optional().describe("Page name (create, or target an existing page by name)"),
      id: z.union([z.number(), z.string()]).optional().describe("Existing page db/id (update mode)"),
      tags: z.array(z.string()).optional().describe("Tag names/uuids to add"),
      removeTags: z.array(z.string()).optional().describe("Tag names/uuids to remove"),
      propertiesEdn: z.string().optional().describe("EDN map keyed by property name, e.g. {:mcpnote \"hello\"}"),
      removeProperties: z.array(z.string()).optional().describe("Property names to remove"),
      parent: z.string().optional().describe("Parent page name or db/id; nests this page under it"),
      removeParent: z.boolean().optional().describe("Remove the page's parent (make it top-level)"),
    },
  },
  async ({ page, id, tags, removeTags, propertiesEdn, removeProperties, parent, removeParent }) => {
    const hasId = id !== undefined && id !== null && String(id) !== "";
    const sel = hasId ? ["--id", String(id)] : page ? ["--page", page] : [];
    if (!sel.length) return mcpText({ ok: false, text: "upsert_page: provide page (name) or id" });
    const args = ["upsert", "page", ...sel, "--output", "json"];
    if (tags?.length) args.push("--update-tags", ednStringVector(tags));
    if (removeTags?.length) args.push("--remove-tags", ednStringVector(removeTags));
    if (propertiesEdn) args.push("--update-properties", propertiesEdn);
    if (removeProperties?.length) args.push("--remove-properties", ednStringVector(removeProperties));
    pushOpt(args, "--parent", parent);
    if (removeParent) args.push("--remove-parent");
    return mcpText(await runCliWrite(args));
  },
);

server.registerTool(
  "rename_page",
  {
    title: "Rename Page",
    description:
      "Rename a page's title (updates its name and references). Identify the page by name or id " +
      "(db/id from read tools); `to` is the new title (a literal '/' is kept literal). RTC-synced.",
    inputSchema: {
      page: z.string().optional().describe("Current page name"),
      id: z.union([z.number(), z.string()]).optional().describe("Page db/id"),
      to: z.string().describe("New page title"),
    },
  },
  async ({ page, id, to }) => {
    const hasId = id !== undefined && id !== null && String(id) !== "";
    const sel = hasId ? ["--id", String(id)] : page ? ["--page", page] : [];
    if (!sel.length) return mcpText({ ok: false, text: "rename_page: provide page or id" });
    return mcpText(await runCliWrite(["upsert", "page", ...sel, "--rename", to, "--output", "json"]));
  },
);

server.registerTool(
  "set_page_parent",
  {
    title: "Set Page Parent",
    description:
      "Set or remove a page's namespace parent (the DB-native way to build a hierarchy now that " +
      "'/' is literal). Identify the page by name or id; give a parent (page name/id, created if " +
      "missing) to nest it, or removeParent to make it top-level. RTC-synced.",
    inputSchema: {
      page: z.string().optional().describe("Page name to re-parent"),
      id: z.union([z.number(), z.string()]).optional().describe("Page db/id to re-parent"),
      parent: z.string().optional().describe("Parent page name or db/id"),
      removeParent: z.boolean().optional().describe("Make the page top-level (no parent)"),
    },
  },
  async ({ page, id, parent, removeParent }) => {
    const hasId = id !== undefined && id !== null && String(id) !== "";
    const sel = hasId ? ["--id", String(id)] : page ? ["--page", page] : [];
    if (!sel.length) return mcpText({ ok: false, text: "set_page_parent: provide page (name) or id" });
    if (!parent && !removeParent) return mcpText({ ok: false, text: "set_page_parent: provide parent or removeParent" });
    const args = ["upsert", "page", ...sel, "--output", "json"];
    if (removeParent) args.push("--remove-parent");
    else pushOpt(args, "--parent", parent);
    return mcpText(await runCliWrite(args));
  },
);

server.registerTool(
  "upsert_block",
  {
    title: "Upsert Block",
    description:
      "Create a block (create mode: content + one target) or change an existing block (update mode: " +
      "id or uuid). Target is a page (targetPage) or a block (targetId/targetUuid; the new block " +
      "becomes its child, or its sibling with pos 'sibling'). In update mode a target MOVES the block " +
      "there; content rewrites it. id is the db/id returned by read tools. tags/propertiesEdn are set " +
      "in the same step (they must already exist). RTC-synced.",
    inputSchema: {
      content: z.string().optional().describe("Block content (markdown); required to create"),
      ...targetInputs,
      id: z.union([z.number(), z.string()]).optional().describe("Existing block db/id (update mode)"),
      uuid: z.string().optional().describe("Existing block uuid (update mode)"),
      tags: z.array(z.string()).optional().describe("Tag names/uuids to add"),
      propertiesEdn: z.string().optional().describe("EDN map keyed by property name, e.g. {:mcpnote \"hello\"}"),
    },
  },
  async ({ content, targetPage, targetId, targetUuid, pos, id, uuid, tags, propertiesEdn }) => {
    const target = targetSelector({ targetPage, targetId, targetUuid });
    if (target.error) return mcpText({ ok: false, text: `upsert_block: ${target.error}` });
    const sel = entitySelector({ id, uuid });
    if (sel.length) {
      if (!target.args.length && content === undefined && !tags?.length && !propertiesEdn) {
        return mcpText({ ok: false, text: "upsert_block: nothing to change (give content, a target, tags or propertiesEdn)" });
      }
    } else {
      if (!target.args.length) return mcpText({ ok: false, text: "upsert_block: provide a target (create) or id/uuid (update)" });
      if (!content) return mcpText({ ok: false, text: "upsert_block: content is required to create a block" });
    }
    const args = ["upsert", "block", ...sel, ...target.args, "--output", "json"];
    pushOpt(args, "--pos", pos);
    if (content !== undefined) args.push("--content", content);
    if (tags?.length) args.push("--update-tags", ednStringVector(tags));
    pushOpt(args, "--update-properties", propertiesEdn);
    return mcpText(await runCliWrite(args));
  },
);

const blockNode = z.lazy(() =>
  z.object({
    title: z.string().describe("Block content (markdown)"),
    children: z.array(blockNode).optional().describe("Nested child blocks"),
  }),
);

server.registerTool(
  "upsert_blocks",
  {
    title: "Upsert Blocks (tree)",
    description:
      "Create multiple blocks at once, including nested children, in a single operation, on a page " +
      "(targetPage) or under a block (targetId/targetUuid, with pos). " +
      "Use this for structured content (lists, outlines, hierarchies) instead of many upsert_block calls. RTC-synced. " +
      'Example blocks: [{"title":"Obst","children":[{"title":"Äpfel"},{"title":"Bananen"}]},{"title":"Brot"}]',
    inputSchema: {
      ...targetInputs,
      blocks: z.array(blockNode).describe("Nested block tree to insert"),
    },
  },
  async ({ targetPage, targetId, targetUuid, pos, blocks }) => {
    if (!blocks.length) return mcpText({ ok: false, text: "upsert_blocks: blocks is empty" });
    const target = targetSelector({ targetPage, targetId, targetUuid });
    if (target.error) return mcpText({ ok: false, text: `upsert_blocks: ${target.error}` });
    if (!target.args.length) return mcpText({ ok: false, text: "upsert_blocks: provide targetPage, targetId or targetUuid" });
    const args = ["upsert", "block", ...target.args, "--blocks", markdownBlockTree(blocks), "--output", "json"];
    pushOpt(args, "--pos", pos);
    return mcpText(await runCliWrite(args));
  },
);

// ---- Assets ---------------------------------------------------------------

// The CLI copies the file into the replica's assets dir and creates the asset
// block; the worker then uploads the file in the background and sets
// :logseq.property.asset/remote-metadata once the server has it. Wait for that,
// so the caller knows whether other clients can see the file.
async function waitForAssetUpload(id, timeoutMs = 60000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const r = await runCliRaw([
      "query",
      "--query", `[:find ?m . :where [${Number(id)} :logseq.property.asset/remote-metadata ?m]]`,
      "--output", "json",
    ]);
    if (r.ok && JSON.parse(r.text)?.data?.result != null) return true;
    await new Promise((res) => setTimeout(res, 1000));
  }
  return false;
}

server.registerTool(
  "upload_asset",
  {
    title: "Upload Asset",
    description:
      "Upload a local file (image, PDF, ...) into the graph as an asset block. Give an absolute " +
      "file path and where to put the block: targetPage (appended to the page) or targetId/targetUuid " +
      "(block to nest it under). The block's title defaults to the file name. Waits until the file " +
      "is uploaded to the server, so other clients can show it. Returns the asset block's db/id.",
    inputSchema: {
      path: z.string().describe("Absolute path of the local file"),
      targetPage: z.string().optional().describe("Page name to add the asset to"),
      targetId: z.union([z.number(), z.string()]).optional().describe("Parent block db/id"),
      targetUuid: z.string().optional().describe("Parent block uuid"),
      title: z.string().optional().describe("Asset block title (default: file name)"),
    },
  },
  async ({ path, targetPage, targetId, targetUuid, title }) => {
    if (!isAbsolute(path)) return mcpText({ ok: false, text: "upload_asset: path must be absolute" });
    if (!existsSync(path)) return mcpText({ ok: false, text: `upload_asset: file not found: ${path}` });
    const args = ["upsert", "asset", "--path", path, "--output", "json"];
    if (targetId !== undefined && targetId !== null && String(targetId) !== "") args.push("--target-id", String(targetId));
    else if (targetUuid) args.push("--target-uuid", targetUuid);
    else if (targetPage) args.push("--target-page", targetPage);
    else return mcpText({ ok: false, text: "upload_asset: provide targetPage, targetId or targetUuid" });
    pushOpt(args, "--content", title);
    const result = await runCliWrite(args);
    if (!result.ok) return mcpText(result);
    const id = JSON.parse(result.text).data.result[0];
    if (await waitForAssetUpload(id)) return mcpText({ ok: true, text: JSON.stringify({ id, uploaded: true }) });
    return mcpText({
      ok: false,
      text: `upload_asset: block ${id} created, but the file was not uploaded to the server within 60s; it is only in the local replica so far`,
    });
  },
);

server.registerTool(
  "list_assets",
  {
    title: "List Assets",
    description: "List asset blocks (uploaded files such as images and PDFs) with type and size.",
    inputSchema: listInputs(["id", "title", "asset-type", "size", "created-at", "updated-at"]),
  },
  async (list) => {
    const args = ["list", "asset", "--output", "json"];
    pushListOpts(args, list);
    return mcpText(await runCli(args));
  },
);

const IMAGE_MIME = { png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", gif: "image/gif", webp: "image/webp" };

const fileSha256 = (path) => createHash("sha256").update(readFileSync(path)).digest("hex");
const localAssetReady = (path, checksum) => existsSync(path) && fileSha256(path) === checksum;

server.registerTool(
  "get_asset",
  {
    title: "Get Asset",
    description:
      "Get an asset's file by id (db/id) or uuid, downloading it from the server when it is not " +
      "in the local replica yet. Images (png, jpg, gif, webp) are returned as image content; for " +
      "other files the local path is returned.",
    inputSchema: {
      id: z.union([z.number(), z.string()]).optional().describe("Asset block db/id"),
      uuid: z.string().optional().describe("Asset block uuid"),
    },
  },
  async ({ id, uuid }) => {
    if (uuid && !UUID_RE.test(uuid)) return mcpText({ ok: false, text: "get_asset: invalid uuid" });
    const sel = entitySelector({ id, uuid });
    if (!sel.length) return mcpText({ ok: false, text: "get_asset: provide id or uuid" });
    const find = "[:find (pull ?e [:block/uuid :logseq.property.asset/type :logseq.property.asset/checksum]) . ";
    const meta = await runCli(
      uuid
        ? ["query", "--query", `${find}:where [?e :block/uuid #uuid "${uuid}"] [?e :logseq.property.asset/checksum]]`, "--output", "json"]
        : ["query", "--query", `${find}:in $ ?e :where [?e :logseq.property.asset/checksum]]`, "--inputs", `[${Number(id)}]`, "--output", "json"],
    );
    if (!meta.ok) return mcpText(meta);
    const asset = JSON.parse(meta.text).data.result;
    if (!asset) return mcpText({ ok: false, text: `get_asset: asset not found: ${uuid ?? id}` });
    const type = asset["logseq.property.asset/type"];
    const checksum = asset["logseq.property.asset/checksum"];
    const path = join(ROOT, "graphs", GRAPH, "assets", `${asset["block/uuid"]}.${type}`);

    if (!localAssetReady(path, checksum)) {
      // The download runs in the worker; the file is complete once its checksum matches.
      const dl = await runCli(["sync", "asset", "download", ...sel, "--output", "json"]);
      if (!dl.ok) return mcpText(dl);
      const deadline = Date.now() + 60000;
      while (!localAssetReady(path, checksum)) {
        if (Date.now() > deadline) return mcpText({ ok: false, text: "get_asset: download did not finish within 60s" });
        await new Promise((res) => setTimeout(res, 500));
      }
    }
    const info = { type: "text", text: JSON.stringify({ uuid: asset["block/uuid"], type, path }) };
    const mimeType = IMAGE_MIME[type];
    if (!mimeType) return { content: [info] };
    return { content: [{ type: "image", data: readFileSync(path).toString("base64"), mimeType }, info] };
  },
);

// ---- Tasks ----------------------------------------------------------------

server.registerTool(
  "list_tasks",
  {
    title: "List Tasks",
    description: "List tasks, optionally filtered by status, priority, or content.",
    inputSchema: {
      status: z.string().optional().describe("Filter by status (e.g. todo, doing, done)"),
      priority: z.string().optional().describe("Filter by priority (e.g. low, medium, high)"),
      content: z.string().optional().describe("Filter by task title content"),
      limit: z.number().int().optional().describe("Max number of tasks"),
    },
  },
  async ({ status, priority, content, limit }) => {
    const args = ["list", "task", "--output", "json"];
    pushOpt(args, "--status", status);
    pushOpt(args, "--priority", priority);
    pushOpt(args, "--content", content);
    pushOpt(args, "--limit", limit);
    return mcpText(await runCli(args));
  },
);

server.registerTool(
  "upsert_task",
  {
    title: "Upsert Task",
    description:
      "Create a task (create mode: content + targetPage, or targetId/targetUuid to put it under a " +
      "block) or update an existing task (update mode: id or uuid). id is the db/id from read tools. " +
      "Keep status markers OUT of content; use the status field. tags/propertiesEdn are set on the " +
      "task right after (they must already exist). RTC-synced.",
    inputSchema: {
      content: z.string().optional().describe("Task content (create mode)"),
      ...targetInputs,
      tags: z.array(z.string()).optional().describe("Tag names/uuids to add"),
      propertiesEdn: z.string().optional().describe("EDN map keyed by property name, e.g. {:kunde \"A\"}"),
      id: z.union([z.number(), z.string()]).optional().describe("Existing task db/id (update mode)"),
      uuid: z.string().optional().describe("Existing task block uuid (update mode)"),
      status: z.string().optional().describe("Task status (e.g. todo, doing, done)"),
      priority: z.string().optional().describe("Task priority (e.g. low, medium, high)"),
      scheduled: z.string().optional().describe("Scheduled date, ISO-8601: YYYY-MM-DD or YYYY-MM-DDTHH:MM:SS[.fff][Z|±HH:MM], or epoch ms. Ambiguous formats (DD.MM.YYYY, YYYY/MM/DD) are rejected."),
      deadline: z.string().optional().describe("Deadline date, ISO-8601: YYYY-MM-DD or YYYY-MM-DDTHH:MM:SS[.fff][Z|±HH:MM], or epoch ms. Ambiguous formats (DD.MM.YYYY, YYYY/MM/DD) are rejected."),
    },
  },
  async ({ content, targetPage, targetId, targetUuid, pos, tags, propertiesEdn, id, uuid, status, priority, scheduled, deadline }) => {
    const target = targetSelector({ targetPage, targetId, targetUuid });
    if (target.error) return mcpText({ ok: false, text: `upsert_task: ${target.error}` });
    if (pos && (!target.args.length || targetPage)) {
      return mcpText({ ok: false, text: "upsert_task: pos needs targetId or targetUuid" });
    }
    const sel = entitySelector({ id, uuid });
    if (!sel.length && !(target.args.length && content)) {
      return mcpText({ ok: false, text: "upsert_task: provide id/uuid (update) or a target + content (create)" });
    }
    const tagArgs = [];
    if (tags?.length) tagArgs.push("--update-tags", ednStringVector(tags));
    pushOpt(tagArgs, "--update-properties", propertiesEdn);
    const taskOpts = [];
    pushOpt(taskOpts, "--status", status);
    pushOpt(taskOpts, "--priority", priority);
    pushOpt(taskOpts, "--scheduled", scheduled);
    pushOpt(taskOpts, "--deadline", deadline);

    if (!sel.length && !targetPage) {
      // `upsert task` creates only on a page: create the block under the target
      // block (with its tags/properties), then make it a task.
      const args = ["upsert", "block", ...target.args, "--content", content, ...tagArgs, "--output", "json"];
      pushOpt(args, "--pos", pos);
      const block = await runCliWrite(args);
      if (!block.ok) return mcpText(block);
      const blockId = String(JSON.parse(block.text).data.result[0]);
      const task = await runCliWrite(["upsert", "task", "--id", blockId, ...taskOpts, "--output", "json"]);
      if (task.ok) return mcpText(task);
      return mcpText({ ok: false, text: `upsert_task: block ${blockId} created, but making it a task failed:\n${task.text}` });
    }

    const args = ["upsert", "task", ...(sel.length ? sel : [...target.args, "--content", content]), ...taskOpts, "--output", "json"];
    const result = await runCliWrite(args);
    if (!result.ok || !tagArgs.length) return mcpText(result);
    // `upsert task` has no tag/property options, so set them on the task block.
    const taskSel = sel.length ? sel : ["--id", String(JSON.parse(result.text).data.result[0])];
    const tagged = await runCliWrite(["upsert", "block", ...taskSel, ...tagArgs, "--output", "json"]);
    if (tagged.ok) return mcpText(result);
    return mcpText({ ok: false, text: `upsert_task: task saved (${result.text}), but setting tags/properties failed:\n${tagged.text}` });
  },
);

// ---- Tags -----------------------------------------------------------------

server.registerTool(
  "list_tags",
  {
    title: "List Tags",
    description: "List tags in the graph.",
    inputSchema: { limit: z.number().int().optional().describe("Max number of tags") },
  },
  async ({ limit }) => {
    const args = ["list", "tag", "--output", "json"];
    pushOpt(args, "--limit", limit);
    return mcpText(await runCli(args));
  },
);

server.registerTool(
  "upsert_tag",
  {
    title: "Upsert Tag",
    description:
      "Create a tag (or rename when id given). Tags must exist before associating them with blocks. " +
      "addProperties/removeProperties set which properties the tag gives its nodes (the properties " +
      "must exist). RTC-synced.",
    inputSchema: {
      name: z.string().describe("Tag name"),
      id: z.string().optional().describe("Existing tag db/id to rename (update mode)"),
      addProperties: z.array(z.string()).optional().describe("Property names to add to the tag"),
      removeProperties: z.array(z.string()).optional().describe("Property names to remove from the tag"),
    },
  },
  async ({ name, id, addProperties, removeProperties }) => {
    const args = ["upsert", "tag", "--name", name, "--output", "json"];
    pushOpt(args, "--id", id);
    if (addProperties?.length) args.push("--add-properties", ednStringVector(addProperties));
    if (removeProperties?.length) args.push("--remove-properties", ednStringVector(removeProperties));
    return mcpText(await runCliWrite(args));
  },
);

server.registerTool(
  "set_block_tags",
  {
    title: "Set Block Tags",
    description:
      "Associate tags with an existing block (add/update). Identify the block by id (db/id from " +
      "read tools) or uuid. Tags must already exist (create them with upsert_tag). RTC-synced.",
    inputSchema: {
      id: z.union([z.number(), z.string()]).optional().describe("Block db/id"),
      uuid: z.string().optional().describe("Block uuid"),
      tags: z.array(z.string()).describe("Tag names/uuids to add"),
      removeTags: z.array(z.string()).optional().describe("Tag names/uuids to remove"),
    },
  },
  async ({ id, uuid, tags, removeTags }) => {
    const sel = entitySelector({ id, uuid });
    if (!sel.length) return mcpText({ ok: false, text: "set_block_tags: provide id or uuid" });
    const args = ["upsert", "block", ...sel, "--output", "json"];
    if (tags?.length) args.push("--update-tags", ednStringVector(tags));
    if (removeTags?.length) args.push("--remove-tags", ednStringVector(removeTags));
    return mcpText(await runCliWrite(args));
  },
);

// ---- Properties -----------------------------------------------------------

server.registerTool(
  "list_properties",
  {
    title: "List Properties",
    description: "List properties in the graph.",
    inputSchema: { limit: z.number().int().optional().describe("Max number of properties") },
  },
  async ({ limit }) => {
    const args = ["list", "property", "--output", "json"];
    pushOpt(args, "--limit", limit);
    return mcpText(await runCli(args));
  },
);

server.registerTool(
  "upsert_property",
  {
    title: "Upsert Property",
    description:
      "Create a property (or update when id given). A property must exist before setting it on a block. RTC-synced.",
    inputSchema: {
      name: z.string().describe("Property name"),
      type: z.string().optional().describe("Property type (e.g. default, number, date, checkbox, node)"),
      cardinality: z.enum(["one", "many"]).optional().describe("Property cardinality"),
      public: z.boolean().optional().describe("Public visibility"),
      id: z.string().optional().describe("Existing property db/id (update mode)"),
    },
  },
  async ({ name, type, cardinality, public: isPublic, id }) => {
    const args = ["upsert", "property", "--name", name, "--output", "json"];
    pushOpt(args, "--type", type);
    pushOpt(args, "--cardinality", cardinality);
    pushOpt(args, "--id", id);
    if (isPublic !== undefined) args.push("--public", String(isPublic));
    return mcpText(await runCliWrite(args));
  },
);

server.registerTool(
  "set_block_properties",
  {
    title: "Set Block Properties",
    description:
      "Set/update properties on an existing block. Each property must already exist " +
      "(create it with upsert_property first). propertiesEdn is a raw EDN map whose keys are " +
      "property NAMES as keywords (not idents), e.g. '{:mcpnote \"hello\" :rating 5}'. " +
      "Identify the block by id (db/id from read tools) or uuid. RTC-synced.",
    inputSchema: {
      id: z.union([z.number(), z.string()]).optional().describe("Block db/id"),
      uuid: z.string().optional().describe("Block uuid"),
      propertiesEdn: z.string().describe("EDN map keyed by property name, e.g. {:mcpnote \"hello\"}"),
      removeProperties: z.array(z.string()).optional().describe("Property names to remove"),
    },
  },
  async ({ id, uuid, propertiesEdn, removeProperties }) => {
    const sel = entitySelector({ id, uuid });
    if (!sel.length) return mcpText({ ok: false, text: "set_block_properties: provide id or uuid" });
    const args = ["upsert", "block", ...sel, "--update-properties", propertiesEdn, "--output", "json"];
    if (removeProperties?.length) args.push("--remove-properties", ednStringVector(removeProperties));
    return mcpText(await runCliWrite(args));
  },
);

// ---- Delete ---------------------------------------------------------------

server.registerTool(
  "remove_block",
  {
    title: "Remove Block",
    description: "Delete a block (and its children) by id (db/id from read tools) or uuid. RTC-synced.",
    inputSchema: {
      id: z.union([z.number(), z.string()]).optional().describe("Block db/id"),
      uuid: z.string().optional().describe("Block uuid"),
    },
  },
  async ({ id, uuid }) => {
    const sel = entitySelector({ id, uuid });
    if (!sel.length) return mcpText({ ok: false, text: "remove_block: provide id or uuid" });
    return mcpText(await runCliWrite(["remove", "block", ...sel, "--output", "json"]));
  },
);

server.registerTool(
  "remove_page",
  {
    title: "Remove Page",
    description:
      "Delete a page and all its blocks by name or id (db/id). It goes to the recycle bin unless " +
      "force is set, which deletes it permanently. RTC-synced.",
    inputSchema: {
      page: z.string().optional().describe("Page name to delete"),
      id: z.union([z.number(), z.string()]).optional().describe("Page db/id to delete"),
      force: z.boolean().optional().describe("Delete permanently instead of recycling"),
    },
  },
  async ({ page, id, force }) => {
    const hasId = id !== undefined && id !== null && String(id) !== "";
    const sel = hasId ? ["--id", String(id)] : page ? ["--page", page] : [];
    if (!sel.length) return mcpText({ ok: false, text: "remove_page: provide page or id" });
    const args = ["remove", "page", ...sel, "--output", "json"];
    if (force) args.push("--force");
    return mcpText(await runCliWrite(args));
  },
);

server.registerTool(
  "remove_tag",
  {
    title: "Remove Tag",
    description: "Delete a tag by name. RTC-synced.",
    inputSchema: { name: z.string().describe("Tag name to delete") },
  },
  async ({ name }) =>
    mcpText(await runCliWrite(["remove", "tag", "--name", name, "--output", "json"])),
);

server.registerTool(
  "remove_property",
  {
    title: "Remove Property",
    description: "Delete a property by name. RTC-synced.",
    inputSchema: { name: z.string().describe("Property name to delete") },
  },
  async ({ name }) =>
    mcpText(await runCliWrite(["remove", "property", "--name", name, "--output", "json"])),
);

const transport = new StdioServerTransport();
await server.connect(transport);

// Warm up the synced daemon right after connecting (non-blocking, so the MCP
// handshake stays instant). The first tool call awaits the same promise.
ensureReady().catch((e) => log("bootstrap error (will retry on tool use):", e.message));
