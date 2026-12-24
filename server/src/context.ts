import type { FastifyRequest } from "fastify";
import { z } from "zod";
import type { Config } from "./config.ts";
import type { Db } from "./db.ts";
import type { Didit } from "./didit.ts";
import type { Google } from "./google.ts";
import type { Mailer } from "./mail.ts";
import { Limiter } from "./security.ts";

export type Ctx = { cfg: Config; db: Db; mail: Mailer | null; google: Google | null; didit: Didit | null; limiter: Limiter };

/** The signed-in person and phone behind a request. */
export type Auth = { userId: string; sessionId: string; email: string; name: string; device: string; keyId: string | null };

declare module "fastify" {
  interface FastifyRequest {
    auth: Auth;
  }
}

export class ApiError extends Error {
  status: number;
  code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export const notConfigured = (what: string) => new ApiError(503, "not_configured", `${what} is not set up on this server yet.`);

export function parse<T extends z.ZodType>(schema: T, value: unknown): z.infer<T> {
  const r = schema.safeParse(value ?? {});
  if (r.success) return r.data;
  const issue = r.error.issues[0];
  throw new ApiError(400, "invalid", `${issue?.path.join(".") || "request"}: ${issue?.message ?? "invalid"}`);
}

export const uuidParam = (req: FastifyRequest) => parse(z.object({ id: z.uuid() }), req.params).id;

export function limit(ctx: Ctx, key: string, max: number, seconds: number) {
  if (!ctx.limiter.take(key, max, seconds)) throw new ApiError(429, "slow_down", "Too many attempts. Please wait a while and try again.");
}

export const fields = {
  email: z.string().trim().toLowerCase().max(254).pipe(z.email()),
  password: z.string().min(10, "use at least 10 characters").max(200),
  name: z.string().trim().min(1).max(60),
  code: z.string().trim().regex(/^\d{6}$/, "must be the 6 digits from the email"),
  device: z.string().trim().min(1).max(60).catch("Android phone"),
};
