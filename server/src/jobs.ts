import { refreshLapsed } from "./billing.ts";
import { settleClaims } from "./claims.ts";
import type { Ctx } from "./context.ts";

const MAX_TRIES = 8;

/** Sends waiting pushes and emails. Failures are retried later, with growing pauses. */
export async function deliver(ctx: Ctx) {
  const { rows } = await ctx.db.query(
    `update notifications n set attempts = attempts + 1, retry_at = now() + make_interval(mins => power(2, least(attempts, 9))::int)
       from users u where u.id = n.user_id and n.id in (
         select id from notifications where (push_pending or email_pending) and retry_at <= now() order by created_at limit 50 for update skip locked)
     returning n.id, n.user_id, n.type, n.title, n.body, n.push_pending, n.email_pending, n.attempts, u.email`,
  );
  for (const n of rows) {
    const giveUp = n.attempts >= MAX_TRIES;
    let push = n.push_pending;
    let email = n.email_pending;
    if (push) {
      try {
        const phones = ctx.google ? (await ctx.db.query("select id, push_token from sessions where user_id = $1 and push_token is not null and expires_at > now()", [n.user_id])).rows : [];
        for (const p of phones) {
          if (!(await ctx.google!.push(p.push_token, n.title, n.body, n.type))) await ctx.db.query("update sessions set push_token = null where id = $1", [p.id]);
        }
        push = false;
      } catch (e) {
        console.error("push failed:", (e as Error).message);
      }
    }
    if (email) {
      try {
        await ctx.mail?.send({ to: n.email, subject: n.title, text: n.body });
        email = false;
      } catch (e) {
        console.error("mail failed:", (e as Error).message);
      }
    }
    await ctx.db.query("update notifications set push_pending = $2, email_pending = $3 where id = $1", [n.id, push && !giveUp, email && !giveUp]);
  }
}

/** Finishes work at Google and Didit for deleted accounts and closed claims. */
export async function cleanUp(ctx: Ctx) {
  const { rows } = await ctx.db.query(
    `update cleanup_tasks set attempts = attempts + 1, retry_at = now() + make_interval(mins => power(2, least(attempts, 10))::int)
      where id in (select id from cleanup_tasks where retry_at <= now() order by id limit 20 for update skip locked) returning *`,
  );
  for (const t of rows) {
    try {
      if (t.kind === "didit_delete") {
        if (!ctx.didit) continue;
        await ctx.didit.deleteSession(t.ref);
      } else {
        if (!ctx.google) continue;
        const [product, token] = t.ref.split(" ");
        await ctx.google.cancel(product, token);
      }
    } catch (e) {
      console.error(`cleanup ${t.kind} failed:`, (e as Error).message);
      if (t.attempts < 15) continue;
    }
    await ctx.db.query("delete from cleanup_tasks where id = $1", [t.id]);
  }
}

export async function purge(ctx: Ctx) {
  await ctx.db.query("delete from pending_registrations where expires_at < now()");
  await ctx.db.query("delete from email_codes where expires_at < now()");
  await ctx.db.query("delete from sessions where expires_at < now()");
  await ctx.db.query("delete from family_invites where expires_at < now()");
  await ctx.db.query("delete from webhook_events where received_at < now() - interval '30 days'");
  await ctx.db.query("delete from notifications where created_at < now() - interval '180 days'");
}

/** Starts the repeating jobs and returns a function that stops them and waits for the running ones. */
export function startJobs(ctx: Ctx) {
  const timers: NodeJS.Timeout[] = [];
  const active = new Map<string, Promise<void>>();
  const every = (name: string, seconds: number, job: (ctx: Ctx) => Promise<void>) => {
    const run = () => {
      if (active.has(name)) return;
      const p = job(ctx)
        .catch((e) => console.error(`job ${name} failed:`, e.message))
        .finally(() => active.delete(name));
      active.set(name, p);
    };
    timers.push(setInterval(run, seconds * 1000));
    run();
  };
  every("deliver", 10, deliver);
  every("claims", 60, settleClaims);
  every("cleanup", 60, cleanUp);
  every("subscriptions", 900, refreshLapsed);
  every("purge", 3600, purge);
  return async () => {
    timers.forEach(clearInterval);
    await Promise.all(active.values());
  };
}
