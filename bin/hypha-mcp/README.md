# hypha-mcp

A local MCP bridge that lets an MCP client (e.g. opencode) read and **write**
a Hypha graph, with writes propagating to all browser clients through the
normal RTC/db-sync path (no direct SQLite writes).

## How it works

```
opencode --stdio--> hypha-mcp-server.mjs --exec--> logseq CLI
                                                     |
                                          reuses running db-worker-node daemon
                                          (local replica + open RTC WebSocket)
                                                     v
                       wss://<hypha-host>/sync --> node-adapter --> browsers
```

The headless `db-worker-node` daemon is a normal RTC client (like a browser):
it holds a local replica and an open WebSocket. Any write goes through the
outliner transaction pipeline → the `:db-sync` listener → RTC push → the
server → every connected client within seconds.

**Self-bootstrapping:** on the first tool call the MCP server brings the daemon
up itself (clears any stale lock from a reboot → auth → sync config →
download-if-missing → sync start), so you do not need to start anything by hand.
The daemon is detached and persists across opencode restarts; later startups
just reuse it (warm start ~1s, cold start a few seconds, first-ever run longer
because it downloads the graph). `hypha-sync-up.sh` remains available for manual
pre-warming. Set `HYPHA_NO_BOOTSTRAP=1` to disable auto-bootstrap.

## Requirements

- **Node >= 22.5** (the worker uses the `node:sqlite` builtin). Node 20 will not
  work. Set `HYPHA_NODE` to a Node 22 binary if your default `node` is older.
- Built artifacts in the repo: `static/logseq-cli.js` (the OCaml CLI from
  `cli/`) and `static/db-worker-node.js`. Build them in the dev container; the
  worker **with the literal-slash define** (Patch #15) so it matches the Hypha
  web build:
  ```sh
  bin/dev bash -c "clojure -M:cljs release db-worker-node \
    --config-merge '{:closure-defines {logseq.common.util.namespace/HYPHA-LITERAL-SLASH true}}' \
    && pnpm db-worker-node:bundle \
    && (cd cli && opam install . --deps-only --with-test) \
    && pnpm cli:release"
  ```
  (Build both from the same commit; the CLI checks the worker's revision.)

## Secrets stay OUT of this repo

This directory contains **no** credentials. At runtime, two files live in your
home directory and must never be committed:

- `~/.config/hypha/access-code` — your plaintext Hypha access code (you create it).
- `~/logseq/auth.json` — the short-lived id-token, written by `hypha-auth.mjs`.

## Setup

```sh
# 1. one-time: store your access code (outside the repo)
echo 'YOUR-ACCESS-CODE' > ~/.config/hypha/access-code && chmod 600 ~/.config/hypha/access-code

# 2. install this bridge's deps
pnpm install            # in bin/hypha-mcp
```

That's it — the MCP server self-bootstraps the synced daemon on first use.
Register it with your MCP client; for opencode (`~/.config/opencode/opencode.json`):

```json
{
  "mcp": {
    "hypha-notes": {
      "type": "local",
      "command": ["/path/to/node22/bin/node", "/path/to/repo/bin/hypha-mcp/hypha-mcp-server.mjs"],
      "enabled": true,
      "timeout": 120000,
      "environment": { "HYPHA_URL": "https://hypha.example.com", "HYPHA_GRAPH": "<your-graph>" }
    }
  }
}
```

`timeout` is generous so the first cold tool call (which may download the graph)
does not exceed the MCP request timeout.

## Configuration (env vars)

| Var            | Default                              | Meaning                              |
| -------------- | ------------------------------------ | ------------------------------------ |
| `HYPHA_URL`    | required                             | Hypha server base URL, e.g. `https://hypha.example.com` |
| `HYPHA_GRAPH`  | required                             | Graph name                           |
| `HYPHA_WS_URL` | derived: `wss://<host>/sync/%s`      | RTC WebSocket URL (`%s` = graph id)  |
| `HYPHA_ROOT`   | `~/.local/share/hypha-cli-graph`     | Local replica root dir               |
| `HYPHA_CONFIG` | `~/logseq/cli.edn`                   | logseq CLI sync config path          |
| `HYPHA_NODE`   | `~/.local/node22/bin/node`           | Node >= 22.5 binary                  |
| `LOGSEQ_DB_WORKER_NODE_SCRIPT` | `<repo>/dist/db-worker-node.js` | db-worker-node script the CLI starts |

**Worker revision:** the CLI only keeps a db-worker-node whose build revision
matches its own. On a mismatch it stops and respawns the worker on every call,
and the respawned worker runs without RTC sync, so writes stay local. Any
shadow-cljs dev build (`pnpm cljs:watch`, `db-worker-node:compile`) overwrites
`static/db-worker-node.js`; that is why the server defaults to the release
bundle in `dist/`, which `pnpm db-worker-node:bundle` builds together with the
CLI (see Requirements). After rebuilding the CLI, rebuild the bundle too.

**Sync check after writes:** after every write the server checks `sync status`
and runs `sync start` if the connection is not open, which also pushes the
pending local change. If sync cannot be restarted, the tool returns an error
saying the change is only in the local replica.

`HYPHA_URL` and `HYPHA_GRAPH` must be set; the scripts exit if they are missing.

## Tools

Read: `get_page`, `list_pages`, `search_blocks`, `list_tasks`, `list_tags`,
`list_properties`, `get_property_history`.
Create/update (RTC-synced): `upsert_page`, `upsert_block`, `upsert_blocks`,
`upsert_task`, `upsert_tag`, `set_block_tags`, `upsert_property`,
`set_block_properties`, `set_page_parent`, `rename_page`.
Delete (RTC-synced): `remove_block`, `remove_page`, `remove_tag`,
`remove_property`.

Notes:
- **`get_page` and journals:** `get_page` accepts the page name or the title
  shown by `list_pages`. Journal pages have an internal date name (e.g.
  `nov 23rd, 2026`) that differs from their title (e.g. `Monday, 23.11.2026`);
  if the name lookup fails, the page is resolved by its exact title.
- **Literal "/" + namespaces (Patch #15):** in Hypha builds "/" is a literal
  character in page titles (e.g. `2024/Q3`), so titles are never split
  into a hierarchy. Build a hierarchy explicitly with `set_page_parent` (or the
  `parent` field of `upsert_page`); a child page is then referenced by its leaf
  title or `id`/`uuid` (not by a `Parent/Child` path). `remove_parent` / a
  `removeParent: true` makes a page top-level again.
- **Tagging / properties on pages:** a page is a node too. `upsert_page` accepts
  `tags`/`removeTags` and `propertiesEdn`/`removeProperties` (target by page name
  or `id`), so you can tag a page and set page-level properties in one call.
- **Editing existing blocks:** the block tools that target an existing block
  (`upsert_block`/`upsert_task` update mode, `set_block_tags`,
  `set_block_properties`, `remove_block`) accept either `id` (the `db/id`
  returned by the read tools) or `uuid`. So you can read a page and edit/delete
  its blocks directly by `id`.
- `upsert_blocks` creates a nested block tree in one call, e.g.
  `[{"title":"Obst","children":[{"title":"Äpfel"}]},{"title":"Brot"}]`. Prefer
  it over many `upsert_block` calls for structured/hierarchical content.
- Tags/properties must exist before associating them with a block
  (`upsert_tag` / `upsert_property` first).
- `set_block_properties` takes an EDN map keyed by property **name** keywords,
  e.g. `{:mcpnote "hello"}`.
