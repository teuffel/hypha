// Starts the MCP server against test/fake-cli.mjs and talks to it through a
// real MCP client, so the tests check what an MCP client sees and which CLI
// commands the server runs.
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";

const HERE = dirname(fileURLToPath(import.meta.url));
const SUFFIX = ["--graph", "test-graph"];

export async function startServer() {
  const dir = mkdtempSync(join(tmpdir(), "hypha-mcp-test-"));
  const log = join(dir, "cli.log");
  const rules = join(dir, "rules.json");
  const root = join(dir, "root");
  const transport = new StdioClientTransport({
    command: process.execPath,
    args: [resolve(HERE, "..", "hypha-mcp-server.mjs")],
    env: {
      ...process.env,
      HYPHA_CLI: resolve(HERE, "fake-cli.mjs"),
      HYPHA_NO_BOOTSTRAP: "1",
      HYPHA_URL: "https://hypha.test",
      HYPHA_GRAPH: "test-graph",
      HYPHA_ROOT: root,
      FAKE_CLI_LOG: log,
      FAKE_CLI_RULES: rules,
    },
    stderr: "ignore",
  });
  const client = new Client({ name: "test", version: "0" });
  await client.connect(transport);

  return {
    root,
    assetsDir: join(root, "graphs", "test-graph", "assets"),
    // Reset the call log and set the fake CLI's answers for the next calls.
    reset(ruleList = []) {
      writeFileSync(log, "");
      writeFileSync(rules, JSON.stringify(ruleList));
    },
    // CLI calls since the last reset, without the global options the server
    // appends to every call, and without the sync checks after writes.
    calls() {
      return readFileSync(log, "utf8")
        .split("\n")
        .filter(Boolean)
        .map((l) => JSON.parse(l))
        .map((a) => a.slice(0, a.indexOf(SUFFIX[0])))
        .filter((a) => a[0] !== "sync" || a[1] === "asset");
    },
    call: (name, args) => client.callTool({ name, arguments: args }),
    listTools: async () => (await client.listTools()).tools.map((t) => t.name),
    async stop() {
      await client.close();
      rmSync(dir, { recursive: true, force: true });
    },
  };
}

export const ok = (data) => JSON.stringify({ status: "ok", data });
