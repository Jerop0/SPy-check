import assert from "node:assert/strict";
import { after, before, beforeEach, test } from "node:test";
import { cleanUp, deliver } from "../src/jobs.ts";
import { settleClaims } from "../src/claims.ts";
import { Limiter } from "../src/security.ts";
import { buy, diditEvent, join, Phone, type World, world } from "./helpers.ts";

let w: World;
before(async () => void (w = await world()));
beforeEach(() => void ((w.ctx as { limiter: Limiter }).limiter = new Limiter()));
after(() => w.close());

let n = 0;
async function family() {
  const k = ++n;
  const owner = await join(w, `owner${k}@example.com`);
  const helper = await join(w, `helper${k}@example.com`);
  await buy(w, owner, `purchase-token-f${k}`);
  await owner.ok("POST", "/family", { name: "Home" });
  const { code } = await owner.ok("POST", "/family/invites", { email: helper.email, role: "helper" });
  await helper.ok("POST", "/invites/accept", { code });
  return { owner, helper };
}
const scan = (level: string, danger = 0) => ({ level, danger, review: 0, monitoring: true, scannedAt: new Date().toISOString() });

test("a family needs the family plan, and members get premium", async () => {
  const free = await join(w, "free@example.com");
  assert.equal((await free.call("POST", "/family", { name: "X" })).body.error, "needs_plan");
  const { helper } = await family();
  const { plan } = await helper.ok("GET", "/account");
  assert.equal(plan.name, "premium");
  assert.equal(plan.viaFamily, true);
});

test("invitations work once, only for the invited address, and show who sent them", async () => {
  const { owner, helper } = await family();
  const guest = await join(w, `guest${n}@example.com`);
  const invite = await owner.ok("POST", "/family/invites", { email: guest.email });
  assert.match(w.mails.findLast((m) => m.to === guest.email)!.text, new RegExp(invite.code));
  const stranger = await join(w, `stranger${n}@example.com`);
  assert.equal((await stranger.call("POST", "/invites/preview", { code: invite.code })).status, 404);
  const typed = `${invite.code.slice(0, 4)}-${invite.code.slice(4)}`.toLowerCase();
  const seen = await guest.ok("POST", "/invites/preview", { code: typed });
  assert.deepEqual([seen.family, seen.ownerEmail, seen.members], ["Home", owner.email, 2]);
  await guest.ok("POST", "/invites/accept", { code: typed });
  assert.equal((await stranger.call("POST", "/invites/accept", { code: invite.code })).status, 404);
  assert.equal((await helper.call("POST", "/family/invites", {})).status, 403);
  const open = await owner.ok("POST", "/family/invites", {});
  assert.equal((await guest.call("POST", "/invites/accept", { code: open.code })).body.error, "in_family");
  await owner.ok("DELETE", `/family/invites/${open.id}`);
  assert.equal((await stranger.call("POST", "/invites/accept", { code: open.code })).status, 404);
});

test("open invitations count towards the size limit", async () => {
  const { owner } = await family();
  const results = [];
  for (let i = 0; i < 5; i++) results.push((await owner.call("POST", "/family/invites", {})).status);
  assert.deepEqual(results, [200, 200, 200, 200, 409]);
});

test("status is shared only while the member allows it", async () => {
  const { owner, helper } = await family();
  const view = async () => (await owner.ok("GET", "/family")).family.members.find((m: any) => m.userId === helper.id);
  await helper.ok("PUT", "/status", scan("DANGER", 1));
  assert.equal((await view()).devices, null);
  assert.equal((await owner.ok("GET", "/notifications")).notifications.filter((x: any) => x.type === "danger").length, 0);

  await helper.ok("PUT", "/family/sharing", { share: true });
  await helper.ok("PUT", "/status", scan("DANGER", 1));
  await helper.ok("PUT", "/status", scan("DANGER", 2));
  assert.equal((await view()).devices[0].danger, 2);
  assert.equal((await owner.ok("GET", "/notifications")).notifications.filter((x: any) => x.type === "danger").length, 1, "one alert per incident");

  await helper.ok("PUT", "/family/sharing", { share: false });
  assert.equal((await view()).devices, null);
});

test("members can leave, owners can remove, strangers can do neither", async () => {
  const { owner, helper } = await family();
  const other = await family();
  assert.equal((await owner.call("DELETE", `/family/members/${other.helper.id}`)).status, 404);
  assert.equal((await helper.call("DELETE", `/family/members/${owner.id}`)).status, 403);
  assert.equal((await owner.call("DELETE", `/family/members/${owner.id}`)).body.error, "owner_stays");
  await helper.ok("DELETE", `/family/members/${helper.id}`);
  assert.equal((await helper.ok("GET", "/family")).family, null);
  await other.owner.ok("DELETE", "/family");
  assert.equal((await other.helper.ok("GET", "/family")).family, null);
});

async function claim(helper: Phone) {
  const c = await helper.ok("POST", "/claims", { reason: "Owner is gone" });
  const session = c.url.split("/").at(-1)!;
  return { id: c.id, session };
}
const status = async (p: Phone, id: string) => (await p.ok("GET", "/claims")).claims.find((c: any) => c.id === id)?.status;

test("a confirmed claim hands over the family after the waiting time", async () => {
  const { owner, helper } = await family();
  assert.equal((await owner.call("POST", "/claims", {})).body.error, "not_helper");
  const c = await claim(helper);
  const sent = w.web.sent("/v3/session/").at(-1)!;
  assert.equal(sent.headers.get("x-api-key"), "didit-key");
  assert.deepEqual(sent.body, { workflow_id: "a1b2c3d4-5678-90ab-cdef-111111111111", vendor_data: c.id, callback: "https://spycheck.test/verified" });
  assert.equal((await helper.call("POST", "/claims", {})).body.error, "claim_open");

  w.web.diditStatus.set(c.session, "Approved");
  const event = { event_id: `e-${c.id}`, webhook_type: "status.updated", session_id: c.session, status: "Approved" };
  assert.equal((await diditEvent(w, event)).statusCode, 200);
  assert.equal((await diditEvent(w, event)).statusCode, 200);
  assert.equal(await status(helper, c.id), "waiting");
  assert.equal(await status(owner, c.id), "waiting", "the owner sees it too");

  await settleClaims(w.ctx);
  assert.equal(await status(helper, c.id), "waiting", "not before the time is up");
  await w.ctx.db.query("update claims set objection_until = now() - interval '1 second' where id = $1", [c.id]);
  await settleClaims(w.ctx);
  assert.equal(await status(helper, c.id), "approved");
  assert.equal((await helper.ok("GET", "/family")).family.role, "owner");
  assert.equal((await owner.ok("GET", "/family")).family.role, "member");
  await deliver(w.ctx);
  assert.ok(w.mails.some((m) => m.to === owner.email && /will take over/.test(m.subject)));
  await cleanUp(w.ctx);
  assert.equal(w.web.sent(`/v3/session/${c.session}/delete/`).length, 1, "documents are erased at Didit");
});

test("the owner can object, and a late approval changes nothing", async () => {
  const { owner, helper } = await family();
  const c = await claim(helper);
  await owner.ok("POST", `/claims/${c.id}/object`);
  w.web.diditStatus.set(c.session, "Approved");
  await diditEvent(w, { event_id: `late-${c.id}`, webhook_type: "status.updated", session_id: c.session });
  assert.equal(await status(helper, c.id), "rejected");
  assert.equal((await owner.ok("GET", "/family")).family.role, "owner");
});

test("a declined identity closes the claim, found by refresh when no webhook came", async () => {
  const { helper } = await family();
  const c = await claim(helper);
  w.web.diditStatus.set(c.session, "In Review");
  await helper.ok("POST", `/claims/${c.id}/refresh`);
  assert.equal(await status(helper, c.id), "identity");
  w.web.diditStatus.set(c.session, "Declined");
  await helper.ok("POST", `/claims/${c.id}/refresh`);
  assert.equal(await status(helper, c.id), "rejected");
});

test("forged, old and failing Didit deliveries are refused", async () => {
  const { helper } = await family();
  const c = await claim(helper);
  w.web.diditStatus.set(c.session, "Approved");
  const event = { event_id: `f-${c.id}`, webhook_type: "status.updated", session_id: c.session };
  assert.equal((await diditEvent(w, event, { secret: "wrong" })).statusCode, 401);
  assert.equal((await diditEvent(w, event, { at: Math.floor(Date.now() / 1000) - 301 })).statusCode, 401);
  w.web.down = true;
  assert.equal((await diditEvent(w, event)).statusCode, 500, "an outage makes Didit try again");
  w.web.down = false;
  assert.equal(await status(helper, c.id), "identity");
  assert.equal((await diditEvent(w, event)).statusCode, 200);
  assert.equal(await status(helper, c.id), "waiting", "the retry is not mistaken for a duplicate");
});

test("play integrity can be required for claims", async () => {
  const { helper } = await family();
  w.ctx.cfg.requireIntegrity = true;
  try {
    const { nonce } = await helper.ok("POST", "/integrity/nonce");
    const verdict = (nonce: string, device: string[]) => ({
      requestDetails: { nonce, requestPackageName: "app.spycheck" },
      appIntegrity: { appRecognitionVerdict: "PLAY_RECOGNIZED" },
      deviceIntegrity: { deviceRecognitionVerdict: device },
    });
    w.web.integrity = verdict(nonce, ["MEETS_DEVICE_INTEGRITY"]);
    await helper.ok("POST", "/claims", { integrityToken: "t" });
    assert.equal((await helper.call("POST", "/claims", { integrityToken: "t" })).body.error, "integrity", "a nonce works once");
    const again = (await helper.ok("POST", "/integrity/nonce")).nonce;
    w.web.integrity = verdict(again, []);
    assert.equal((await helper.call("POST", "/claims", { integrityToken: "t" })).body.error, "integrity");
  } finally {
    w.ctx.cfg.requireIntegrity = false;
  }
});

test("leaving in the middle of a claim ends it and erases the documents", async () => {
  const { owner, helper } = await family();
  const c = await claim(helper);
  await owner.ok("DELETE", `/family/members/${helper.id}`);
  assert.equal(await status(helper, c.id), "cancelled");
  const second = await family();
  const d = await claim(second.helper);
  await second.owner.ok("DELETE", "/family");
  await cleanUp(w.ctx);
  for (const s of [c.session, d.session]) assert.equal(w.web.sent(`/v3/session/${s}/delete/`).length, 1);
});

test("when an owner deletes their account a helper takes over", async () => {
  const { owner, helper } = await family();
  await owner.ok("POST", "/account/delete", { password: Phone.password });
  assert.equal((await helper.ok("GET", "/family")).family.role, "owner");
});
