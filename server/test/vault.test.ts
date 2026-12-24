import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { buy, join, Phone, type World, world } from "./helpers.ts";

let w: World;
before(async () => void (w = await world()));
after(() => w.close());

const keyId = "0123456789abcdef";
const id = (n: number) => n.toString(16).padStart(64, "0");
const b64 = (s: string) => Buffer.from(s).toString("base64");

test("backups are kept per plan, private, and tied to one key", async () => {
  const a = await join(w, "a@example.com");
  const other = await join(w, "b@example.com");
  await a.ok("POST", "/backups", { keyId, data: b64("one") });
  const two = await a.ok("POST", "/backups", { keyId, data: b64("two") });
  let list = (await a.ok("GET", "/backups")).backups;
  assert.deepEqual(list.map((b: any) => b.id), [two.id], "the free plan keeps the newest one");
  assert.deepEqual(await a.ok("GET", `/backups/${two.id}`), { keyId, data: b64("two") });
  assert.equal((await other.call("GET", `/backups/${two.id}`)).status, 404);
  assert.equal((await a.call("POST", "/backups", { keyId: "ffffffffffffffff", data: b64("x") })).body.error, "wrong_key");

  await buy(w, a, "purchase-token-a", "spycheck_premium");
  await a.ok("POST", "/backups", { keyId, data: b64("three") });
  list = (await a.ok("GET", "/backups")).backups;
  assert.equal(list.length, 2);

  await a.ok("DELETE", "/cloud-data");
  assert.equal((await a.ok("GET", "/backups")).backups.length, 0);
  await a.ok("POST", "/backups", { keyId: "ffffffffffffffff", data: b64("fresh") });
});

test("a large backup fits and a huge one is refused", async () => {
  const a = await join(w, "big@example.com");
  await a.ok("POST", "/backups", { keyId, data: Buffer.alloc(7_000_000, 1).toString("base64") });
  assert.equal((await a.call("POST", "/backups", { keyId, data: Buffer.alloc(8_500_000, 1).toString("base64") })).status, 413);
});

test("two phones stay in step and conflicts keep the newer item", async () => {
  const one = await join(w, "sync@example.com");
  const change = (n: number, data: string | null, base = 0) => ({ collection: "trusted", id: id(n), base, data: data === null ? null : b64(data) });
  assert.equal((await one.call("POST", "/sync", { keyId, since: 0, changes: [] })).body.error, "needs_plan");
  await buy(w, one, "purchase-token-s", "spycheck_premium");
  const two = new Phone(w, one.email);
  two.token = (await two.ok("POST", "/auth/login", { email: one.email, password: Phone.password, device: "Two" })).token;

  const first = await one.ok("POST", "/sync", { keyId, since: 0, changes: [change(1, "x"), change(2, "y")] });
  assert.equal(first.seq, 2);
  const got = await two.ok("POST", "/sync", { keyId, since: 0, changes: [] });
  assert.deepEqual(got.items.map((i: any) => i.data), [b64("x"), b64("y")]);

  await two.ok("POST", "/sync", { keyId, since: got.seq, changes: [change(1, "x2", 1), change(2, null, 2)] });
  const clash = await one.ok("POST", "/sync", { keyId, since: first.seq, changes: [change(1, "mine", 1)] });
  assert.equal(clash.conflicts.length, 1);
  assert.deepEqual(clash.items.map((i: any) => i.data), [b64("x2"), null]);
});

test("long histories arrive in pages without gaps", async () => {
  const p = await join(w, "pages@example.com");
  await buy(w, p, "purchase-token-p", "spycheck_premium");
  for (let k = 0; k < 3; k++) {
    await p.ok("POST", "/sync", { keyId, since: 0, changes: Array.from({ length: 400 }, (_, i) => ({ collection: "history", id: id(k * 400 + i), base: 0, data: b64("item") })) });
  }
  let since = 0;
  const seen = new Set<string>();
  for (let more = true; more; ) {
    const r = await p.ok("POST", "/sync", { keyId, since, changes: [] });
    r.items.forEach((i: any) => seen.add(i.id));
    since = r.seq;
    more = r.more;
  }
  assert.equal(seen.size, 1200);
});

test("phones writing at the same time never share a version number", async () => {
  const p = await join(w, "race@example.com");
  await buy(w, p, "purchase-token-r", "spycheck_premium");
  await Promise.all(Array.from({ length: 20 }, (_, i) => p.ok("POST", "/sync", { keyId, since: 0, changes: [{ collection: "trusted", id: id(i), base: 0, data: b64("v") }] })));
  const { items } = await p.ok("POST", "/sync", { keyId, since: 0, changes: [] });
  assert.equal(new Set(items.map((i: any) => i.seq)).size, 20);
});
