import { createHmac, timingSafeEqual } from "node:crypto";
import type { Config } from "./config.ts";

export type DiditSession = { id: string; url: string; status: string };

/** Identity checks at Didit (https://docs.didit.me). Only the overall status is ever read or stored. */
export class Didit {
  private cfg: NonNullable<Config["didit"]>;
  private http: typeof fetch;

  constructor(cfg: NonNullable<Config["didit"]>, http: typeof fetch = fetch) {
    this.cfg = cfg;
    this.http = http;
  }

  private async call(method: string, path: string, body?: unknown): Promise<any> {
    const res = await this.http(this.cfg.baseUrl + path, {
      method,
      headers: { "x-api-key": this.cfg.apiKey, "content-type": "application/json", accept: "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(15_000),
    });
    const text = await res.text();
    if (res.status === 404 && method === "DELETE") return {};
    if (!res.ok) throw new Error(`Didit API ${res.status}: ${text.slice(0, 300)}`);
    return text ? JSON.parse(text) : {};
  }

  /** `reference` is our claim id. Didit returns the same unfinished session when it is used again. */
  async createSession(reference: string, callback: string): Promise<DiditSession> {
    const s = await this.call("POST", "/v3/session/", { workflow_id: this.cfg.workflowId, vendor_data: reference, callback });
    if (typeof s.session_id !== "string" || !String(s.url).startsWith("https://")) throw new Error("Didit API: unexpected answer");
    return { id: s.session_id, url: s.url, status: s.status };
  }

  async status(sessionId: string): Promise<string> {
    const s = await this.call("GET", `/v3/session/${encodeURIComponent(sessionId)}/decision/`);
    return String(s.status);
  }

  async deleteSession(sessionId: string) {
    await this.call("DELETE", `/v3/session/${encodeURIComponent(sessionId)}/delete/`, { deletion_instruction: "privacy_erasure" });
  }

  /** Checks the signature over the exact bytes received, and that the delivery is recent. */
  verifyWebhook(body: Buffer, signature: string | undefined, timestamp: string | undefined, now = Date.now()): boolean {
    const t = Number(timestamp);
    if (!timestamp || !signature || !Number.isInteger(t) || Math.abs(now / 1000 - t) > 300) return false;
    const want = createHmac("sha256", this.cfg.webhookSecret).update(body).digest();
    const got = Buffer.from(signature, "hex");
    return got.length === want.length && timingSafeEqual(got, want);
  }
}
