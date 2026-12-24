import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { ApiError, type Ctx, parse, uuidParam } from "./context.ts";
import type { Queryable } from "./db.ts";
import { planOf } from "./plans.ts";

/**
 * Encrypted storage. The phone encrypts everything before it gets here, so this file only handles
 * opaque bytes. `keyId` is a fingerprint that tells phones whether they hold the right key.
 */
const keyId = z.string().regex(/^[0-9a-f]{16}$/);
const base64 = z.string().regex(/^[A-Za-z0-9+/]+={0,2}$/);
const MAX_BACKUP = 8 * 1024 * 1024;
const MAX_ITEM = 16 * 1024;
const MAX_ITEMS = 5000;
const PAGE = 500;

async function claimKey(q: Queryable, userId: string, id: string) {
  const u = (await q.query("select key_id from users where id = $1 for update", [userId])).rows[0]!;
  if (u.key_id === null) await q.query("update users set key_id = $2 where id = $1", [userId, id]);
  else if (u.key_id !== id) {
    throw new ApiError(409, "wrong_key", "Your cloud data is locked with a different recovery code. Enter that code, or erase the cloud data to start again.");
  }
}

export function vaultRoutes(app: FastifyInstance, ctx: Ctx) {
  app.get("/backups", async (req) => {
    const { rows } = await ctx.db.query(
      `select id, device_name as device, created_at as "createdAt", length(data) as size from backups where user_id = $1 order by created_at desc`,
      [req.auth.userId],
    );
    return { backups: rows };
  });

  app.post("/backups", { bodyLimit: 12 * 1024 * 1024 }, async (req) => {
    const b = parse(z.object({ keyId, data: base64 }), req.body);
    const data = Buffer.from(b.data, "base64");
    if (data.length > MAX_BACKUP) throw new ApiError(413, "too_big", "This backup is too large.");
    return ctx.db.tx(async (q) => {
      await claimKey(q, req.auth.userId, b.keyId);
      const keep = (await planOf(ctx, q, req.auth.userId)).limits.backups;
      const { rows } = await q.query(
        `insert into backups (user_id, key_id, device_name, data) values ($1, $2, $3, $4) returning id, created_at as "createdAt"`,
        [req.auth.userId, b.keyId, req.auth.device, data],
      );
      await q.query("delete from backups where user_id = $1 and id not in (select id from backups where user_id = $1 order by created_at desc, id limit $2)", [
        req.auth.userId,
        keep,
      ]);
      return rows[0];
    });
  });

  app.get("/backups/:id", async (req) => {
    const { rows } = await ctx.db.query("select key_id, data from backups where user_id = $1 and id = $2", [req.auth.userId, uuidParam(req)]);
    if (!rows[0]) throw new ApiError(404, "not_found", "This backup no longer exists.");
    return { keyId: rows[0].key_id, data: (rows[0].data as Buffer).toString("base64") };
  });

  app.delete("/backups/:id", async (req) => {
    await ctx.db.query("delete from backups where user_id = $1 and id = $2", [req.auth.userId, uuidParam(req)]);
    return {};
  });

  /**
   * Two-way sync. The phone sends its changes with the version it last saw. If another phone
   * changed the same item since, the change is refused and the newer item is returned instead.
   */
  app.post("/sync", { bodyLimit: 12 * 1024 * 1024 }, async (req) => {
    const b = parse(
      z.object({
        keyId,
        since: z.number().int().min(0),
        changes: z
          .array(
            z.object({
              collection: z.string().regex(/^[a-z]{1,20}$/),
              id: z.string().regex(/^[0-9a-f]{64}$/),
              base: z.number().int().min(0),
              data: base64.max(Math.ceil((MAX_ITEM * 4) / 3) + 4).nullable(),
            }),
          )
          .max(PAGE),
      }),
      req.body,
    );
    const me = req.auth.userId;
    return ctx.db.tx(async (q) => {
      await claimKey(q, me, b.keyId); // also locks the user row, so phones take turns
      if (!(await planOf(ctx, q, me)).limits.sync) throw new ApiError(402, "needs_plan", "Synchronization is part of Premium.");
      let seq = (await q.query("select sync_seq from users where id = $1", [me])).rows[0]!.sync_seq as number;
      const applied: { collection: string; id: string; seq: number }[] = [];
      const conflicts: { collection: string; id: string }[] = [];
      for (const c of b.changes) {
        const r = await q.query(
          `insert into sync_items (user_id, collection, item_id, seq, data) values ($1, $2, $3, $4, $5)
           on conflict (user_id, collection, item_id) do update set seq = excluded.seq, data = excluded.data, updated_at = now()
             where sync_items.seq <= $6`,
          [me, c.collection, c.id, seq + 1, c.data === null ? null : Buffer.from(c.data, "base64"), c.base],
        );
        if (r.rowCount) applied.push({ collection: c.collection, id: c.id, seq: ++seq });
        else conflicts.push({ collection: c.collection, id: c.id });
      }
      if (applied.length) {
        await q.query("update users set sync_seq = $2 where id = $1", [me, seq]);
        const n = (await q.query("select count(*)::int as n from sync_items where user_id = $1 and data is not null", [me])).rows[0]!.n;
        if (n > MAX_ITEMS) throw new ApiError(413, "too_big", "There are too many synchronized items.");
      }
      const { rows } = await q.query(
        `select collection, item_id as id, seq, encode(data, 'base64') as data from sync_items where user_id = $1 and seq > $2 order by seq limit ${PAGE + 1}`,
        [me, b.since],
      );
      const more = rows.length > PAGE;
      const items = rows.slice(0, PAGE).map((r) => ({
        collection: r.collection as string,
        id: r.id as string,
        seq: r.seq as number,
        data: r.data === null ? null : (r.data as string).replace(/\n/g, ""),
      }));
      return { items, applied, conflicts, more, seq: items.at(-1)?.seq ?? b.since };
    });
  });

  /** For people who lost their recovery code: nobody can read the old data, so start clean. */
  app.delete("/cloud-data", async (req) => {
    await ctx.db.tx(async (q) => {
      await q.query("delete from backups where user_id = $1", [req.auth.userId]);
      await q.query("delete from sync_items where user_id = $1", [req.auth.userId]);
      await q.query("update users set key_id = null where id = $1", [req.auth.userId]);
    });
    return {};
  });
}
