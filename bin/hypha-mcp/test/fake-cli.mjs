#!/usr/bin/env node
// Stand-in for the logseq CLI in tests. Logs each call's arguments as one JSON
// line to $FAKE_CLI_LOG and answers from the rules in $FAKE_CLI_RULES: the
// first rule whose `match` is a prefix of the arguments wins. A rule may write
// a file first (`writeFile: {path, base64}`), e.g. a downloaded asset.
import { appendFileSync, existsSync, readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname } from "node:path";

const args = process.argv.slice(2);
appendFileSync(process.env.FAKE_CLI_LOG, JSON.stringify(args) + "\n");

const rules = existsSync(process.env.FAKE_CLI_RULES) ? JSON.parse(readFileSync(process.env.FAKE_CLI_RULES, "utf8")) : [];
const rule = rules.find((r) => r.match.every((m, i) => args[i] === m));

if (rule) {
  if (rule.writeFile) {
    mkdirSync(dirname(rule.writeFile.path), { recursive: true });
    writeFileSync(rule.writeFile.path, Buffer.from(rule.writeFile.base64, "base64"));
  }
  process.stdout.write(rule.stdout ?? "");
  process.exit(rule.exit ?? 0);
}
if (args[0] === "sync") {
  process.stdout.write(JSON.stringify({ status: "ok", data: { "ws-state": "open" } }));
} else {
  process.stdout.write(JSON.stringify({ status: "ok", data: { result: [1] } }));
}
