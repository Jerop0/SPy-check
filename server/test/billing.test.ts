import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { refreshLapsed } from "../src/billing.ts";
import { buy, join, purchase, type World, world } from "./helpers.ts";

let w: World;
before(async () => void (w = await world()));
after(() => w.close());

let m = 0;
const rtdn = (data: object, auth = "Bearer from-google", messageId = `m${++m}`) =>
  w.app.inject({
    method: "POST",
    url: "/webhooks/google-play",
    headers: { authorization: auth, "content-type": "application/json" },
    payload: JSON.stringify({ message: { messageId, data: Buffer.from(JSON.stringify(data)).toString("base64") } }),
  });
const changed = (purchaseToken: string) => ({ packageName: "app.spycheck", subscriptionNotification: { notificationType: 4, purchaseToken } });

test("a purchase is checked with Google, acknowledged and unlocks the plan", async () => {
  const p = await join(w, "buyer@example.com");
  assert.equal((await p.ok("GET", "/account")).plan.name, "free");
  const plan = await buy(w, p, "purchase-token-1", "spycheck_premium");
  assert.equal(plan.name, "premium");
  assert.equal(plan.autoRenewing, true);
  const ack = w.web.sent(":acknowledge");
  assert.equal(ack.length, 1);
  assert.match(ack[0]!.url, /applications\/app\.spycheck\/purchases\/subscriptions\/spycheck_premium\/tokens\/purchase-token-1:acknowledge$/);
});

test("made-up purchases and purchases of other people are refused", async () => {
  const thief = await join(w, "thief@example.com");
  assert.equal((await thief.call("POST", "/billing/google", { purchaseToken: "invented-token" })).body.error, "bad_purchase");
  assert.equal((await thief.call("POST", "/billing/google", { purchaseToken: "purchase-token-1" })).body.error, "other_account");
  w.web.purchases.set("no-account-token", purchase("", { externalAccountIdentifiers: undefined }));
  assert.equal((await thief.call("POST", "/billing/google", { purchaseToken: "no-account-token" })).body.error, "other_account");
  assert.equal((await thief.ok("GET", "/account")).plan.name, "free");
});

test("Google's messages update the plan, even before the phone reports the purchase", async () => {
  const p = await join(w, "rtdn@example.com");
  w.web.purchases.set("rtdn-token-1", purchase(p.id));
  assert.equal((await rtdn(changed("rtdn-token-1"), "Bearer someone-else")).statusCode, 401);
  assert.equal((await rtdn(changed("rtdn-token-1"))).statusCode, 200);
  assert.equal((await p.ok("GET", "/account")).plan.name, "family");

  w.web.purchases.set("rtdn-token-1", purchase(p.id, { subscriptionState: "SUBSCRIPTION_STATE_CANCELED" }));
  await rtdn(changed("rtdn-token-1"));
  assert.equal((await p.ok("GET", "/account")).plan.name, "family", "cancelled plans last until they run out");

  w.web.purchases.set("rtdn-token-1", purchase(p.id, { subscriptionState: "SUBSCRIPTION_STATE_ON_HOLD" }));
  await rtdn(changed("rtdn-token-1"));
  assert.equal((await p.ok("GET", "/account")).plan.name, "free");
  assert.ok((await p.ok("GET", "/notifications")).notifications.some((x: any) => /payment/.test(x.title)));
});

test("a message is retried after an outage and ignored when Google forgot the purchase", async () => {
  const p = await join(w, "outage@example.com");
  w.web.purchases.set("outage-token", purchase(p.id));
  w.web.down = true;
  assert.equal((await rtdn(changed("outage-token"), undefined, "same-id")).statusCode, 500);
  w.web.down = false;
  assert.equal((await rtdn(changed("outage-token"), undefined, "same-id")).statusCode, 200);
  assert.equal((await p.ok("GET", "/account")).plan.name, "family");
  assert.equal((await rtdn(changed("forgotten-token"))).statusCode, 200);
  assert.equal((await rtdn({ packageName: "app.spycheck", testNotification: { version: "1.0" } })).statusCode, 200);
});

test("switching plans retires the old purchase", async () => {
  const p = await join(w, "switch@example.com");
  await buy(w, p, "switch-family", "spycheck_family");
  w.web.purchases.set("switch-premium", purchase(p.id, { linkedPurchaseToken: "switch-family" }, "spycheck_premium"));
  assert.equal((await p.ok("POST", "/billing/google", { purchaseToken: "switch-premium" })).plan.name, "premium");
});

test("a plan that ran out without a message is checked again", async () => {
  const p = await join(w, "lapsed@example.com");
  await buy(w, p, "lapsed-token");
  await w.ctx.db.query("update subscriptions set expires_at = now() - interval '1 hour', updated_at = now() - interval '7 hours' where purchase_token = 'lapsed-token'");
  assert.equal((await p.ok("GET", "/account")).plan.name, "free");
  await refreshLapsed(w.ctx); // Google says it renewed
  assert.equal((await p.ok("GET", "/account")).plan.name, "family");
});
