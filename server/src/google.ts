import { createRemoteJWKSet, importPKCS8, jwtVerify, SignJWT } from "jose";
import type { Config } from "./config.ts";

export type PlaySubscription = {
  productId: string;
  state: string;
  expiresAt: Date;
  autoRenewing: boolean;
  acknowledged: boolean;
  accountId: string | null;
  linkedToken: string | null;
};

export type IntegrityVerdict = { nonce: string; packageName: string; app: string; device: string[] };

export class GoogleError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

const PLAY = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications";

/** Google Play Developer API, Play Integrity API and Firebase Cloud Messaging, over one service account. */
export class Google {
  private cfg: Config;
  private http: typeof fetch;
  private tokens = new Map<string, { value: string; until: number }>();

  constructor(cfg: Config, http: typeof fetch = fetch) {
    this.cfg = cfg;
    this.http = http;
  }

  private async accessToken(scope: string) {
    const hit = this.tokens.get(scope);
    if (hit && hit.until > Date.now()) return hit.value;
    const sa = this.cfg.google!;
    const assertion = await new SignJWT({ scope: `https://www.googleapis.com/auth/${scope}` })
      .setProtectedHeader({ alg: "RS256", typ: "JWT" })
      .setIssuer(sa.client_email)
      .setAudience("https://oauth2.googleapis.com/token")
      .setIssuedAt()
      .setExpirationTime("1h")
      .sign(await importPKCS8(sa.private_key, "RS256"));
    const res = await this.http("https://oauth2.googleapis.com/token", {
      method: "POST",
      body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion }),
      signal: AbortSignal.timeout(15_000),
    });
    if (!res.ok) throw new GoogleError(res.status, `Google sign-in failed (${res.status})`);
    const t = (await res.json()) as { access_token: string; expires_in: number };
    this.tokens.set(scope, { value: t.access_token, until: Date.now() + (t.expires_in - 120) * 1000 });
    return t.access_token;
  }

  private async call(scope: string, method: string, url: string, body?: unknown): Promise<any> {
    const res = await this.http(url, {
      method,
      headers: { authorization: `Bearer ${await this.accessToken(scope)}`, "content-type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(15_000),
    });
    const text = await res.text();
    if (!res.ok) throw new GoogleError(res.status, `Google API ${res.status}: ${text.slice(0, 300)}`);
    return text ? JSON.parse(text) : {};
  }

  async getSubscription(token: string): Promise<PlaySubscription> {
    const s = await this.call("androidpublisher", "GET", `${PLAY}/${this.cfg.androidPackage}/purchases/subscriptionsv2/tokens/${encodeURIComponent(token)}`);
    // While a plan change is pending there can be two items; the one that lasts longest counts.
    const items = [...(s.lineItems ?? [])].sort((a, b) => Date.parse(b.expiryTime ?? 0) - Date.parse(a.expiryTime ?? 0));
    const item = items[0];
    if (!item?.productId) throw new GoogleError(404, "The purchase has no subscription in it");
    return {
      productId: item.productId,
      state: String(s.subscriptionState ?? "").replace("SUBSCRIPTION_STATE_", ""),
      expiresAt: new Date(item.expiryTime ?? 0),
      autoRenewing: item.autoRenewingPlan?.autoRenewEnabled === true,
      acknowledged: s.acknowledgementState === "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
      accountId: s.externalAccountIdentifiers?.obfuscatedExternalAccountId ?? null,
      linkedToken: s.linkedPurchaseToken ?? null,
    };
  }

  /** Google refunds purchases that are not acknowledged within three days. */
  acknowledge(productId: string, token: string) {
    return this.call("androidpublisher", "POST", `${this.legacy(productId, token)}:acknowledge`, {});
  }

  cancel(productId: string, token: string) {
    return this.call("androidpublisher", "POST", `${this.legacy(productId, token)}:cancel`);
  }

  private legacy(productId: string, token: string) {
    return `${PLAY}/${this.cfg.androidPackage}/purchases/subscriptions/${encodeURIComponent(productId)}/tokens/${encodeURIComponent(token)}`;
  }

  async decodeIntegrity(token: string): Promise<IntegrityVerdict> {
    const r = await this.call("playintegrity", "POST", `https://playintegrity.googleapis.com/v1/${this.cfg.androidPackage}:decodeIntegrityToken`, {
      integrity_token: token,
    });
    const p = r.tokenPayloadExternal ?? {};
    return {
      nonce: p.requestDetails?.nonce ?? "",
      packageName: p.requestDetails?.requestPackageName ?? "",
      app: p.appIntegrity?.appRecognitionVerdict ?? "UNEVALUATED",
      device: p.deviceIntegrity?.deviceRecognitionVerdict ?? [],
    };
  }

  /** Returns false when the phone no longer accepts messages for this token. */
  async push(token: string, title: string, body: string, type: string): Promise<boolean> {
    try {
      await this.call("firebase.messaging", "POST", `https://fcm.googleapis.com/v1/projects/${this.cfg.google!.project_id}/messages:send`, {
        message: { token, data: { title, body, type }, android: { priority: "HIGH" } },
      });
      return true;
    } catch (e) {
      if (e instanceof GoogleError && (e.status === 404 || (e.status === 400 && e.message.includes("registration token")))) return false;
      throw e;
    }
  }
}

export type PushVerifier = (authorization: string | undefined) => Promise<void>;

/** Checks that a Pub/Sub delivery really comes from the configured Google service account. */
export function createRtdnVerifier(cfg: Config): PushVerifier | null {
  const want = cfg.rtdn;
  if (!want) return null;
  const keys = createRemoteJWKSet(new URL("https://www.googleapis.com/oauth2/v3/certs"));
  return async (authorization) => {
    const jwt = authorization?.replace(/^Bearer /i, "") ?? "";
    const { payload } = await jwtVerify(jwt, keys, {
      issuer: ["https://accounts.google.com", "accounts.google.com"],
      audience: want.audience,
    });
    if (payload.email !== want.email || payload.email_verified !== true) throw new Error("unexpected sender");
  };
}
