import { createHmac, generateKeyPairSync } from "node:crypto";
import type { FastifyInstance } from "fastify";
import { buildApp } from "../src/app.ts";
import { type Config, loadConfig } from "../src/config.ts";
import type { Ctx } from "../src/context.ts";
import { Db } from "../src/db.ts";
import { Didit } from "../src/didit.ts";
import { Google } from "../src/google.ts";
import type { Mail } from "../src/mail.ts";
import { Limiter } from "../src/security.ts";

const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
export const env = {
  DATABASE_URL: process.env.DATABASE_URL ?? "postgres://postgres:postgres@localhost:5432/spycheck_test",
  APP_SECRET: "test-secret-test-secret-test-secret!",
  PUBLIC_URL: "https://spycheck.test",
  SMTP_URL: "smtp://unused",
  GOOGLE_SERVICE_ACCOUNT: JSON.stringify({
    client_email: "server@test.iam.gserviceaccount.com",
    private_key: privateKey.export({ type: "pkcs8", format: "pem" }),
    project_id: "test-project",
  }),
  PLAY_RTDN_AUDIENCE: "https://spycheck.test/webhooks/google-play",
  PLAY_RTDN_SERVICE_ACCOUNT: "pubsub@test.iam.gserviceaccount.com",
  DIDIT_API_KEY: "didit-key",
  DIDIT_WORKFLOW_ID: "a1b2c3d4-5678-90ab-cdef-111111111111",
  DIDIT_WEBHOOK_SECRET: "didit-webhook-secret",
};

type Call = { method: string; url: string; headers: Headers; body: any };

/** Stands in for Google and Didit. Tests set the answers and inspect the requests. */
export class FakeWeb {
  calls: Call[] = [];
  purchases = new Map<string, Record<string, unknown>>();
  diditStatus = new Map<string, string>();
  deadTokens = new Set<string>();
  integrity: Record<string, unknown> = {};
  down = false;

  fetch = (async (input: string | URL | Request, init: RequestInit = {}) => {
    const url = String(input);
    const text = typeof init.body === "string" ? init.body : undefined;
    this.calls.push({ method: init.method ?? "GET", url, headers: new Headers(init.headers), body: text ? JSON.parse(text) : init.body });
    const answer = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });
    if (this.down) return answer(500, { error: "down" });
    if (url === "https://oauth2.googleapis.com/token") return answer(200, { access_token: "google-token", expires_in: 3600 });
    const sub = /subscriptionsv2\/tokens\/(.+)$/.exec(url);
    if (sub) {
      const p = this.purchases.get(decodeURIComponent(sub[1]!));
      return p ? answer(200, p) : answer(404, { error: "unknown purchase" });
    }
    if (url.endsWith(":acknowledge") || url.endsWith(":cancel")) return new Response("", { status: 200 });
    if (url.endsWith("messages:send")) return this.deadTokens.has(this.calls.at(-1)!.body.message.token) ? answer(404, { error: { status: "UNREGISTERED" } }) : answer(200, { name: "sent" });
    if (url.endsWith(":decodeIntegrityToken")) return answer(200, { tokenPayloadExternal: this.integrity });
    if (url.endsWith("/v3/session/")) {
      const id = `didit-${this.diditStatus.size + 1}-${Date.now()}`;
      this.diditStatus.set(id, "Not Started");
      return answer(201, { session_id: id, url: `https://verify.didit.me/session/${id}`, status: "Not Started" });
    }
    const decision = /\/v3\/session\/(.+)\/decision\/$/.exec(url);
    if (decision) return answer(200, { session_id: decision[1], status: this.diditStatus.get(decision[1]!) });
    if (/\/v3\/session\/.+\/delete\/$/.test(url)) return new Response(null, { status: 204 });
    throw new Error(`unexpected request to ${url}`);
  }) as typeof fetch;

  sent(part: string) {
    return this.calls.filter((c) => c.url.includes(part));
  }
}

export type World = { app: FastifyInstance; ctx: Ctx; web: FakeWeb; mails: Mail[]; close: () => Promise<void> };

export async function world(overrides: Partial<Config> = {}): Promise<World> {
  const cfg = { ...loadConfig(env), ...overrides };
  const db = new Db(cfg.databaseUrl);
  await db.query("drop schema public cascade; create schema public");
  await db.migrate();
  await db.migrate(); // a second run must change nothing
  const web = new FakeWeb();
  const mails: Mail[] = [];
  const ctx: Ctx = {
    cfg,
    db,
    mail: { send: async (m) => void mails.push(m) },
    google: new Google(cfg, web.fetch),
    didit: new Didit(cfg.didit!, web.fetch),
    limiter: new Limiter(),
  };
  const app = buildApp(ctx, async (auth) => {
    if (auth !== "Bearer from-google") throw new Error("no");
  });
  await app.ready();
  return {
    app,
    ctx,
    web,
    mails,
    close: async () => {
      await app.close();
      await db.close();
    },
  };
}

export class Phone {
  w: World;
  token = "";
  id = "";
  email: string;
  static password = "correct horse battery";

  constructor(w: World, email: string) {
    this.w = w;
    this.email = email;
  }

  async call(method: "GET" | "POST" | "PUT" | "DELETE", url: string, body?: object) {
    const r = await this.w.app.inject({ method, url: `/v1${url}`, payload: body, headers: this.token ? { authorization: `Bearer ${this.token}` } : {} });
    return { status: r.statusCode, body: r.json() as any };
  }

  async ok(method: "GET" | "POST" | "PUT" | "DELETE", url: string, body?: object) {
    const r = await this.call(method, url, body);
    if (r.status >= 300) throw new Error(`${method} ${url}: ${r.status} ${JSON.stringify(r.body)}`);
    return r.body;
  }

  code() {
    const m = this.w.mails.findLast((x) => x.to === this.email && /\b\d{6}\b/.test(x.text));
    return /\b\d{6}\b/.exec(m!.text)![0];
  }
}

export async function join(w: World, email: string, name = email.split("@")[0]!): Promise<Phone> {
  const p = new Phone(w, email);
  await p.ok("POST", "/auth/register", { email, password: Phone.password, name });
  p.token = (await p.ok("POST", "/auth/verify", { email, password: Phone.password, code: p.code(), device: `${name}'s phone` })).token;
  p.id = (await p.ok("GET", "/account")).id;
  return p;
}

export function purchase(userId: string, o: Record<string, unknown> = {}, productId = "spycheck_family", days = 30) {
  return {
    subscriptionState: "SUBSCRIPTION_STATE_ACTIVE",
    acknowledgementState: "ACKNOWLEDGEMENT_STATE_PENDING",
    externalAccountIdentifiers: { obfuscatedExternalAccountId: userId },
    lineItems: [{ productId, expiryTime: new Date(Date.now() + days * 86_400_000).toISOString(), autoRenewingPlan: { autoRenewEnabled: true } }],
    ...o,
  };
}

export async function buy(w: World, p: Phone, token: string, productId = "spycheck_family") {
  w.web.purchases.set(token, purchase(p.id, {}, productId));
  return (await p.ok("POST", "/billing/google", { purchaseToken: token })).plan;
}

export function diditEvent(w: World, body: object, o: { secret?: string; at?: number } = {}) {
  const at = String(o.at ?? Math.floor(Date.now() / 1000));
  const payload = JSON.stringify(body);
  const signature = createHmac("sha256", o.secret ?? env.DIDIT_WEBHOOK_SECRET).update(payload).digest("hex");
  return w.app.inject({ method: "POST", url: "/webhooks/didit", payload, headers: { "content-type": "application/json", "x-signature": signature, "x-timestamp": at } });
}
