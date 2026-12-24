import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { loadConfig } from "../src/config.ts";
import { cleanUp, deliver } from "../src/jobs.ts";
import { Limiter } from "../src/security.ts";
import { buy, env, join, Phone, type World, world } from "./helpers.ts";

let w: World;
before(async () => void (w = await world()));
after(() => w.close());

test("sign up needs the emailed code and the same password", async () => {
  const p = new Phone(w, "ann@example.com");
  await p.ok("POST", "/auth/register", { email: " Ann@Example.com ", password: Phone.password, name: "Ann" });
  const right = { email: p.email, password: Phone.password, code: p.code(), device: "Pixel" };
  const wrongCode = String((Number(right.code) + 1) % 1_000_000).padStart(6, "0");
  assert.equal((await p.call("POST", "/auth/verify", { ...right, code: wrongCode })).status, 400);
  assert.equal((await p.call("POST", "/auth/verify", { ...right, password: "another password" })).status, 400);
  p.token = (await p.ok("POST", "/auth/verify", right)).token;
  assert.equal((await p.ok("GET", "/account")).email, "ann@example.com");
  assert.equal((await p.call("POST", "/auth/verify", right)).status, 400, "a code works once");
});

test("signing up with a taken address looks the same and warns its owner", async () => {
  const p = new Phone(w, "ann@example.com");
  const r = await p.call("POST", "/auth/register", { email: p.email, password: "attacker password", name: "X" });
  assert.equal(r.status, 202);
  assert.match(w.mails.at(-1)!.subject, /already have/);
});

test("a code stops working after five wrong guesses", async () => {
  const p = new Phone(w, "guess@example.com");
  await p.ok("POST", "/auth/register", { email: p.email, password: Phone.password, name: "G" });
  const code = p.code();
  const wrong = code === "000000" ? "000001" : "000000";
  for (let i = 0; i < 5; i++) await p.call("POST", "/auth/verify", { email: p.email, password: Phone.password, code: wrong });
  assert.equal((await p.call("POST", "/auth/verify", { email: p.email, password: Phone.password, code })).status, 400);
});

test("sign in, see phones, sign one out", async () => {
  (w.ctx as { limiter: Limiter }).limiter = new Limiter();
  const a = await join(w, "bob@example.com");
  const b = new Phone(w, a.email);
  assert.equal((await b.call("POST", "/auth/login", { email: a.email, password: "wrong", device: "Other" })).status, 401);
  b.token = (await b.ok("POST", "/auth/login", { email: a.email, password: Phone.password, device: "Other" })).token;
  assert.ok((await a.ok("GET", "/notifications")).notifications.some((n: any) => n.type === "login"));
  const { sessions } = await a.ok("GET", "/account/sessions");
  assert.equal(sessions.length, 2);
  await a.ok("DELETE", `/account/sessions/${sessions.find((s: any) => !s.current).id}`);
  assert.equal((await b.call("GET", "/account")).status, 401);
});

test("resetting the password signs out every phone", async () => {
  const a = await join(w, "carl@example.com");
  await a.ok("POST", "/auth/forgot", { email: a.email });
  await a.ok("POST", "/auth/forgot", { email: "nobody@example.com" });
  const old = a.token;
  a.token = "";
  a.token = (await a.ok("POST", "/auth/reset", { email: a.email, code: a.code(), password: "a brand new password", device: "P" })).token;
  a.token = old;
  assert.equal((await a.call("GET", "/account")).status, 401);
  assert.equal((await a.call("POST", "/auth/login", { email: a.email, password: "a brand new password" })).status, 200);
});

test("too many sign-in attempts are slowed down", async () => {
  const p = new Phone(w, "victim@example.com");
  const codes = [];
  for (let i = 0; i < 12; i++) codes.push((await p.call("POST", "/auth/login", { email: p.email, password: "x" })).status);
  assert.equal(codes.at(-1), 429);
  (w.ctx as { limiter: Limiter }).limiter = new Limiter();
});

test("emails and pushes go out once, and dead push tokens are dropped", async () => {
  const p = await join(w, "push@example.com");
  await p.ok("PUT", "/push-token", { token: "phone-token-alive" });
  await p.ok("POST", "/auth/login", { email: p.email, password: Phone.password, device: "Second" });
  await deliver(w.ctx);
  await deliver(w.ctx);
  const pushes = w.web.sent("messages:send").filter((c) => c.body.message.token === "phone-token-alive");
  assert.equal(pushes.length, 1);
  assert.equal(pushes[0]!.headers.get("authorization"), "Bearer google-token");
  assert.equal(w.mails.filter((m) => m.to === p.email && /New sign-in/.test(m.subject)).length, 1);

  w.web.deadTokens.add("phone-token-alive");
  await p.ok("POST", "/auth/login", { email: p.email, password: Phone.password, device: "Third" });
  await deliver(w.ctx);
  assert.equal((await w.ctx.db.query("select count(*)::int as n from sessions where push_token is not null")).rows[0]!.n, 0);
});

test("deleting an account erases it everywhere", async () => {
  const p = await join(w, "gone@example.com");
  await buy(w, p, "purchase-token-gone");
  await p.ok("POST", "/backups", { keyId: "0123456789abcdef", data: "AAAA" });
  assert.equal((await p.call("POST", "/account/delete", { password: "wrong" })).status, 403);
  await p.ok("POST", "/account/delete", { password: Phone.password });
  assert.equal((await p.call("GET", "/account")).status, 401);
  for (const t of ["backups", "sessions", "subscriptions", "notifications"]) {
    assert.equal((await w.ctx.db.query(`select count(*)::int as n from ${t} where user_id = $1`, [p.id])).rows[0]!.n, 0, t);
  }
  await cleanUp(w.ctx);
  assert.equal(w.web.sent("spycheck_family/tokens/purchase-token-gone:cancel").length, 1);
  assert.equal((await w.ctx.db.query("select count(*)::int as n from cleanup_tasks")).rows[0]!.n, 0);
});

test("the web page deletes an account with an emailed code", async () => {
  const p = await join(w, "web@example.com");
  const post = (url: string, form: Record<string, string>) =>
    w.app.inject({ method: "POST", url, payload: new URLSearchParams(form).toString(), headers: { "content-type": "application/x-www-form-urlencoded" } });
  assert.match((await post("/delete-account", { email: p.email })).body, /Check your email/);
  assert.match((await post("/delete-account", { email: `"><script>@x.com` })).body, /did not work/);
  assert.equal((await post("/delete-account/confirm", { email: p.email, code: "12345" })).statusCode, 400);
  assert.match((await post("/delete-account/confirm", { email: p.email, code: p.code() })).body, /is deleted/);
  assert.equal((await p.call("GET", "/account")).status, 401);
});

test("public pages work and private routes need a sign-in", async () => {
  for (const url of ["/", "/privacy", "/delete-account", "/invite/ABCD", "/verified", "/health"]) assert.equal((await w.app.inject(url)).statusCode, 200, url);
  assert.ok(!(await w.app.inject("/invite/%3Cscript%3E")).body.includes("<script"));
  for (const url of ["/account", "/backups", "/family", "/claims", "/notifications"]) assert.equal((await new Phone(w, "").call("GET", url)).status, 401, url);
});

test("configuration mistakes stop the server with a clear message", () => {
  assert.throws(() => loadConfig({}), /DATABASE_URL is required[\s\S]*APP_SECRET is required/);
  assert.throws(() => loadConfig({ ...env, DIDIT_API_KEY: "" }), /DIDIT_API_KEY must be set together/);
  const bare = loadConfig({ DATABASE_URL: env.DATABASE_URL, APP_SECRET: env.APP_SECRET, PUBLIC_URL: env.PUBLIC_URL });
  assert.equal(bare.didit, null);
  assert.equal(bare.google, null);
});
