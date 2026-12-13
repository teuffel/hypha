import { test, before, after, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { join } from "node:path";
import { startServer, ok } from "./harness.mjs";

let s;
before(async () => (s = await startServer()));
after(() => s.stop());
beforeEach(() => s.reset());

// Split a CLI call into its command words and a flag map, so tests do not
// depend on flag order. A flag without a value maps to true.
function parse(args) {
  const cmd = [];
  const flags = {};
  let i = 0;
  while (i < args.length && !args[i].startsWith("--")) cmd.push(args[i++]);
  while (i < args.length) {
    const flag = args[i++];
    if (i < args.length && !args[i].startsWith("--")) flags[flag] = args[i++];
    else flags[flag] = true;
  }
  delete flags["--output"];
  return { cmd, flags };
}

const text = (r) => r.content.map((c) => c.text ?? "").join("\n");

async function expectCalls(tool, input, expected) {
  const r = await s.call(tool, input);
  assert.ok(!r.isError, `${tool} failed: ${text(r)}`);
  assert.deepEqual(s.calls().map(parse), expected);
  return r;
}

async function expectError(tool, input, pattern) {
  const r = await s.call(tool, input);
  assert.equal(r.isError, true, `${tool} should fail`);
  assert.match(text(r), pattern);
  assert.deepEqual(s.calls(), [], "no CLI call on invalid input");
}

test("lists every tool", async () => {
  const tools = await s.listTools();
  for (const name of [
    "upload_asset", "list_nodes", "query", "list_assets", "get_asset",
    "search_pages", "search_tags", "search_properties",
  ]) assert.ok(tools.includes(name), `missing tool ${name}`);
});

// ---- 1: place blocks under a block, set position, move ---------------------

test("upsert_block creates a block under another block at a position", () =>
  expectCalls("upsert_block", { content: "Kind", targetId: 5, pos: "first-child" }, [
    { cmd: ["upsert", "block"], flags: { "--target-id": "5", "--pos": "first-child", "--content": "Kind" } },
  ]));

test("upsert_block still creates on a page", () =>
  expectCalls("upsert_block", { content: "x", targetPage: "Home" }, [
    { cmd: ["upsert", "block"], flags: { "--target-page": "Home", "--content": "x" } },
  ]));

test("upsert_block moves an existing block when given a target", () =>
  expectCalls("upsert_block", { id: 7, targetUuid: "u-1", pos: "sibling" }, [
    { cmd: ["upsert", "block"], flags: { "--id": "7", "--target-uuid": "u-1", "--pos": "sibling" } },
  ]));

test("upsert_block rejects several targets", () =>
  expectError("upsert_block", { content: "x", targetPage: "Home", targetId: 5 }, /only one of/));

test("upsert_block needs content to create", () =>
  expectError("upsert_block", { targetId: 5 }, /content/));

test("upsert_block in update mode needs something to change", () =>
  expectError("upsert_block", { id: 7 }, /nothing to change/));

test("upsert_blocks inserts a tree under a block", () =>
  expectCalls("upsert_blocks", { targetUuid: "u-2", pos: "last-child", blocks: [{ title: "a" }] }, [
    { cmd: ["upsert", "block"], flags: { "--target-uuid": "u-2", "--pos": "last-child", "--blocks": "- a" } },
  ]));

test("upsert_blocks needs a target", () =>
  expectError("upsert_blocks", { blocks: [{ title: "a" }] }, /targetPage, targetId or targetUuid/));

// ---- 2: filter by tag/property, query ---------------------------------------

test("list_nodes filters by tags and properties", () =>
  expectCalls("list_nodes", { tags: ["Meeting", "Projekt"], properties: ["Kunde"], limit: 5 }, [
    { cmd: ["list", "node"], flags: { "--tags": "Meeting,Projekt", "--properties": "Kunde", "--limit": "5" } },
  ]));

test("list_nodes needs a tag or property", () =>
  expectError("list_nodes", {}, /tags or properties/));

test("query runs a datascript query with inputs", () =>
  expectCalls("query", { query: "[:find ?e :in $ ?t :where [?e :block/title ?t]]", inputsEdn: '["Home"]' }, [
    {
      cmd: ["query"],
      flags: { "--query": "[:find ?e :in $ ?t :where [?e :block/title ?t]]", "--inputs": '["Home"]' },
    },
  ]));

// ---- 3: read assets ---------------------------------------------------------

test("list_assets lists assets", () =>
  expectCalls("list_assets", { limit: 3, sort: "updated-at", order: "desc" }, [
    { cmd: ["list", "asset"], flags: { "--limit": "3", "--sort": "updated-at", "--order": "desc" } },
  ]));

const PNG = Buffer.from(
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC",
  "base64",
);
const sha = (b) => createHash("sha256").update(b).digest("hex");
const UUID = "11111111-2222-3333-4444-555555555555";
const assetMeta = (type, bytes) =>
  ok({
    result: {
      "block/uuid": UUID,
      "logseq.property.asset/type": type,
      "logseq.property.asset/checksum": sha(bytes),
    },
  });

test("get_asset looks the asset up by id through a query input", async () => {
  s.reset([{ match: ["query"], stdout: ok({ result: null }) }]);
  await s.call("get_asset", { id: 9 });
  const { flags } = parse(s.calls()[0]);
  assert.match(flags["--query"], /:in \$ \?e/);
  assert.equal(flags["--inputs"], "[9]");
});

test("get_asset downloads an image and returns it as image content", async () => {
  s.reset([
    { match: ["query"], stdout: assetMeta("png", PNG) },
    {
      match: ["sync", "asset", "download"],
      stdout: ok({ "asset-uuid": UUID, "asset-type": "png" }),
      writeFile: { path: join(s.assetsDir, `${UUID}.png`), base64: PNG.toString("base64") },
    },
  ]);
  const r = await s.call("get_asset", { id: 9 });
  assert.ok(!r.isError, text(r));
  const image = r.content.find((c) => c.type === "image");
  assert.equal(image.mimeType, "image/png");
  assert.equal(image.data, PNG.toString("base64"));
  assert.deepEqual(parse(s.calls().find((c) => c[0] === "sync")), {
    cmd: ["sync", "asset", "download"],
    flags: { "--id": "9" },
  });
});

test("get_asset uses the local file when its checksum matches", async () => {
  const pdf = Buffer.from("%PDF-1.4 test");
  s.reset([
    { match: ["query"], stdout: assetMeta("pdf", pdf) },
    { match: ["sync"], exit: 1, stdout: "must not download" },
  ]);
  // a local copy with the right checksum is already there
  const { writeFileSync, mkdirSync } = await import("node:fs");
  mkdirSync(s.assetsDir, { recursive: true });
  writeFileSync(join(s.assetsDir, `${UUID}.pdf`), pdf);
  const r = await s.call("get_asset", { uuid: UUID });
  assert.ok(!r.isError, text(r));
  assert.equal(r.content.some((c) => c.type === "image"), false);
  assert.match(text(r), new RegExp(`${UUID}\\.pdf`));
  assert.equal(s.calls().some((c) => c[0] === "sync"), false);
});

test("get_asset reports an unknown asset", async () => {
  s.reset([{ match: ["query"], stdout: ok({ result: null }) }]);
  const r = await s.call("get_asset", { id: 404 });
  assert.equal(r.isError, true);
  assert.match(text(r), /not found/);
});

test("get_asset rejects an invalid uuid", () =>
  expectError("get_asset", { uuid: "nope" }, /invalid uuid/));

// ---- 4: search pages, tags, properties --------------------------------------

for (const kind of ["page", "tag", "property"]) {
  const tool = { page: "search_pages", tag: "search_tags", property: "search_properties" }[kind];
  test(`${tool} searches ${kind} titles`, () =>
    expectCalls(tool, { searchTerm: "meet" }, [{ cmd: ["search", kind], flags: { "--content": "meet" } }]));
}

// ---- 5: tags and properties when creating ------------------------------------

test("upsert_block sets tags and properties while creating", () =>
  expectCalls("upsert_block", { content: "x", targetPage: "Home", tags: ["Meeting"], propertiesEdn: '{:kunde "A"}' }, [
    {
      cmd: ["upsert", "block"],
      flags: { "--target-page": "Home", "--content": "x", "--update-tags": '["Meeting"]', "--update-properties": '{:kunde "A"}' },
    },
  ]));

test("upsert_task sets tags and properties on the created task", async () => {
  s.reset([{ match: ["upsert", "task"], stdout: ok({ result: [42] }) }]);
  await expectCalls("upsert_task", { content: "t", targetPage: "Home", status: "todo", tags: ["Kunde"], propertiesEdn: "{:prio 1}" }, [
    { cmd: ["upsert", "task"], flags: { "--target-page": "Home", "--content": "t", "--status": "todo" } },
    { cmd: ["upsert", "block"], flags: { "--id": "42", "--update-tags": '["Kunde"]', "--update-properties": "{:prio 1}" } },
  ]);
});

// `upsert task` only creates on a page, so under a block the server creates a
// block there and makes it a task.
test("upsert_task creates a task under a block", async () => {
  s.reset([{ match: ["upsert", "block"], stdout: ok({ result: [43] }) }]);
  await expectCalls("upsert_task", { content: "t", targetId: 5, pos: "sibling", status: "todo", tags: ["Kunde"] }, [
    { cmd: ["upsert", "block"], flags: { "--target-id": "5", "--content": "t", "--pos": "sibling", "--update-tags": '["Kunde"]' } },
    { cmd: ["upsert", "task"], flags: { "--id": "43", "--status": "todo" } },
  ]);
});

test("upsert_task rejects pos on a page target", () =>
  expectError("upsert_task", { content: "t", targetPage: "Home", pos: "first-child" }, /pos/));

test("upsert_task without tags makes one call", () =>
  expectCalls("upsert_task", { uuid: "u-3", status: "done" }, [
    { cmd: ["upsert", "task"], flags: { "--uuid": "u-3", "--status": "done" } },
  ]));

// ---- 6: tag properties ---------------------------------------------------------

test("upsert_tag adds and removes tag properties", () =>
  expectCalls("upsert_tag", { name: "Projekt", addProperties: ["Kunde", "Status"], removeProperties: ["Alt"] }, [
    {
      cmd: ["upsert", "tag"],
      flags: { "--name": "Projekt", "--add-properties": '["Kunde" "Status"]', "--remove-properties": '["Alt"]' },
    },
  ]));

// ---- 7: remove_page by id, permanently ---------------------------------------

test("remove_page by id, permanently", () =>
  expectCalls("remove_page", { id: 9, force: true }, [{ cmd: ["remove", "page"], flags: { "--id": "9", "--force": true } }]));

test("remove_page by name recycles", () =>
  expectCalls("remove_page", { page: "Alt" }, [{ cmd: ["remove", "page"], flags: { "--page": "Alt" } }]));

test("remove_page needs page or id", () => expectError("remove_page", {}, /page or id/));

// ---- existing: upload_asset ------------------------------------------------------

test("upload_asset creates the asset block and waits for the upload", async () => {
  s.reset([
    { match: ["upsert", "asset"], stdout: ok({ result: [77] }) },
    { match: ["query"], stdout: ok({ result: { checksum: "c", type: "png" } }) },
  ]);
  const r = await s.call("upload_asset", { path: import.meta.filename, targetId: 5 });
  assert.ok(!r.isError, text(r));
  assert.deepEqual(JSON.parse(text(r)), { id: 77, uploaded: true });
  assert.deepEqual(parse(s.calls()[0]), {
    cmd: ["upsert", "asset"],
    flags: { "--path": import.meta.filename, "--target-id": "5" },
  });
});
