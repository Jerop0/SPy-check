import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { type Ctx, parse } from "./context.ts";
import type { Queryable } from "./db.ts";

export type Notice = { type: string; title: string; body: string; email?: boolean };

/** Stores the message. The outbox job delivers it, so nothing is lost if Google or the mail server is down. */
export async function notify(q: Queryable, userId: string, n: Notice) {
  await q.query("insert into notifications (user_id, type, title, body, email_pending) values ($1, $2, $3, $4, $5)", [
    userId,
    n.type,
    n.title,
    n.body,
    n.email ?? false,
  ]);
}

export function notificationRoutes(app: FastifyInstance, ctx: Ctx) {
  app.get("/notifications", async (req) => {
    const { rows } = await ctx.db.query(
      `select id, type, title, body, created_at as "createdAt", read_at is not null as read
         from notifications where user_id = $1 order by created_at desc limit 100`,
      [req.auth.userId],
    );
    return { notifications: rows, unread: rows.filter((r) => !r.read).length };
  });

  app.post("/notifications/read", async (req) => {
    const { ids } = parse(z.object({ ids: z.array(z.uuid()).max(100).optional() }), req.body);
    await ctx.db.query(
      "update notifications set read_at = now() where user_id = $1 and read_at is null and ($2::uuid[] is null or id = any($2))",
      [req.auth.userId, ids ?? null],
    );
    return {};
  });

  app.put("/push-token", async (req) => {
    const { token } = parse(z.object({ token: z.string().min(10).max(4096).nullable() }), req.body);
    await ctx.db.tx(async (q) => {
      // A phone that changes accounts must stop receiving the previous person's messages.
      if (token) await q.query("update sessions set push_token = null where push_token = $1", [token]);
      await q.query("update sessions set push_token = $2 where id = $1", [req.auth.sessionId, token]);
    });
    return {};
  });
}
