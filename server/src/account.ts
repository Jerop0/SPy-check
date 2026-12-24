import type { FastifyInstance } from "fastify";
import { z } from "zod";
import { ApiError, type Auth, type Ctx, fields, limit, notConfigured, parse, uuidParam } from "./context.ts";
import type { Queryable } from "./db.ts";
import { cancelClaims, eraseDocuments } from "./erase.ts";
import type { Mailer } from "./mail.ts";
import { notify } from "./notify.ts";
import { LIVE, planOf } from "./plans.ts";
import { checkPassword, hashCode, hashPassword, hashToken, newDigits, newToken, sameText } from "./security.ts";

const SESSION = "90 days";
const CODE = "15 minutes";
const TRIES = 5;

const needMail = (ctx: Ctx): Mailer => {
  if (!ctx.mail) throw notConfigured("Email");
  return ctx.mail;
};

const badCode = () => new ApiError(400, "bad_code", "That code is wrong or has expired. Ask for a new one.");

async function openSession(q: Queryable, userId: string, device: string) {
  const token = newToken();
  const { rows } = await q.query(
    `insert into sessions (user_id, token_hash, device_name, expires_at) values ($1, $2, $3, now() + interval '${SESSION}') returning id`,
    [userId, hashToken(token), device],
  );
  return { token, sessionId: rows[0]!.id as string };
}

/** Finds the person behind a bearer token, and keeps active sessions alive. */
export async function authenticate(ctx: Ctx, header: string | undefined): Promise<Auth> {
  const token = /^Bearer (\S{20,200})$/.exec(header ?? "")?.[1];
  const row = token
    ? (
        await ctx.db.query(
          `select s.id, s.user_id, s.device_name, s.last_seen_at < now() - interval '1 hour' as stale, u.email, u.name, u.key_id
             from sessions s join users u on u.id = s.user_id where s.token_hash = $1 and s.expires_at > now()`,
          [hashToken(token)],
        )
      ).rows[0]
    : undefined;
  if (!row) throw new ApiError(401, "signed_out", "Please sign in again.");
  if (row.stale) await ctx.db.query(`update sessions set last_seen_at = now(), expires_at = now() + interval '${SESSION}' where id = $1`, [row.id]);
  return { userId: row.user_id, sessionId: row.id, email: row.email, name: row.name, device: row.device_name, keyId: row.key_id };
}

/** Checks an emailed code. The attempt is counted before comparing, so guesses cannot be raced. */
async function useCode(ctx: Ctx, userId: string | undefined, purpose: "reset" | "delete", code: string) {
  if (!userId) throw badCode();
  const { rows } = await ctx.db.query(
    `update email_codes set attempts = attempts + 1 where user_id = $1 and purpose = $2 and expires_at > now() and attempts < ${TRIES} returning code_hash`,
    [userId, purpose],
  );
  if (!rows[0] || !sameText(rows[0].code_hash, hashCode(ctx.cfg.secret, userId, purpose, code))) throw badCode();
  await ctx.db.query("delete from email_codes where user_id = $1 and purpose = $2", [userId, purpose]);
}

async function sendCode(ctx: Ctx, email: string, purpose: "reset" | "delete", subject: string, text: (code: string) => string) {
  const mail = needMail(ctx);
  const user = (await ctx.db.query("select id from users where email = $1", [email])).rows[0];
  if (!user) return;
  const code = newDigits();
  await ctx.db.query(
    `insert into email_codes (user_id, purpose, code_hash, expires_at) values ($1, $2, $3, now() + interval '${CODE}')
     on conflict (user_id, purpose) do update set code_hash = excluded.code_hash, attempts = 0, expires_at = excluded.expires_at`,
    [user.id, purpose, hashCode(ctx.cfg.secret, user.id, purpose, code)],
  );
  // Sent in the background so that the answer takes equally long for unknown addresses.
  mail.send({ to: email, subject, text: text(code) }).catch((e) => console.error("mail failed:", e.message));
}

export function authRoutes(app: FastifyInstance, ctx: Ctx) {
  const guard = (ip: string, email: string) => {
    limit(ctx, `auth-ip:${ip}`, 30, 600);
    limit(ctx, `auth-mail:${email}`, 10, 900);
  };

  app.post("/auth/register", async (req, reply) => {
    const b = parse(z.object({ email: fields.email, password: fields.password, name: fields.name }), req.body);
    guard(req.ip, b.email);
    const mail = needMail(ctx);
    const hash = await hashPassword(b.password);
    const exists = (await ctx.db.query("select 1 from users where email = $1", [b.email])).rowCount;
    // The answer is the same either way, so nobody can find out who has an account.
    if (exists) {
      mail
        .send({
          to: b.email,
          subject: "You already have a SpyCheck account",
          text: "Someone, perhaps you, tried to sign up with this address. You already have an account, so just sign in. If you forgot your password, choose \"Forgot password\" in the app. If this was not you, you can ignore this email.",
        })
        .catch((e) => console.error("mail failed:", e.message));
    } else {
      const code = newDigits();
      await ctx.db.query(
        `insert into pending_registrations (email, password_hash, name, code_hash, expires_at) values ($1, $2, $3, $4, now() + interval '${CODE}')
         on conflict (email) do update set password_hash = excluded.password_hash, name = excluded.name, code_hash = excluded.code_hash, attempts = 0, expires_at = excluded.expires_at`,
        [b.email, hash, b.name, hashCode(ctx.cfg.secret, b.email, "register", code)],
      );
      mail
        .send({ to: b.email, subject: `${code} is your SpyCheck code`, text: `Your code is ${code}. It works for 15 minutes.\n\nIf you did not ask for it, ignore this email and share the code with nobody.` })
        .catch((e) => console.error("mail failed:", e.message));
    }
    return reply.status(202).send({});
  });

  app.post("/auth/verify", async (req) => {
    const b = parse(z.object({ email: fields.email, password: fields.password, code: fields.code, device: fields.device }), req.body);
    guard(req.ip, b.email);
    const p = (
      await ctx.db.query(`update pending_registrations set attempts = attempts + 1 where email = $1 and expires_at > now() and attempts < ${TRIES} returning *`, [b.email])
    ).rows[0];
    // The password must match too. Otherwise someone could sign up with your address and have you confirm it.
    const passwordOk = await checkPassword(b.password, p?.password_hash);
    if (!p || !passwordOk || !sameText(p.code_hash, hashCode(ctx.cfg.secret, b.email, "register", b.code))) throw badCode();
    return ctx.db.tx(async (q) => {
      const used = await q.query("delete from pending_registrations where email = $1 and code_hash = $2", [b.email, p.code_hash]);
      if (!used.rowCount) throw badCode();
      const u = (await q.query("insert into users (email, password_hash, name) values ($1, $2, $3) returning id", [b.email, p.password_hash, p.name])).rows[0]!;
      return { token: (await openSession(q, u.id, b.device)).token };
    });
  });

  app.post("/auth/login", async (req) => {
    const b = parse(z.object({ email: fields.email, password: z.string().max(200), device: fields.device }), req.body);
    guard(req.ip, b.email);
    const u = (await ctx.db.query("select id, password_hash from users where email = $1", [b.email])).rows[0];
    if (!(await checkPassword(b.password, u?.password_hash)) || !u) throw new ApiError(401, "bad_login", "The email or password is wrong.");
    ctx.limiter.reset(`auth-mail:${b.email}`);
    return ctx.db.tx(async (q) => {
      const s = await openSession(q, u.id, b.device);
      await notify(q, u.id, {
        type: "login",
        title: "New sign-in to your account",
        body: `${b.device} just signed in. If this was not you, change your password now. That signs out every phone.`,
        email: true,
      });
      return { token: s.token };
    });
  });

  app.post("/auth/forgot", async (req, reply) => {
    const { email } = parse(z.object({ email: fields.email }), req.body);
    guard(req.ip, email);
    await sendCode(ctx, email, "reset", "Reset your SpyCheck password", (c) => `Your code is ${c}. It works for 15 minutes.\n\nIf you did not ask for it, ignore this email.`);
    return reply.status(202).send({});
  });

  app.post("/auth/reset", async (req) => {
    const b = parse(z.object({ email: fields.email, code: fields.code, password: fields.password, device: fields.device }), req.body);
    guard(req.ip, b.email);
    const u = (await ctx.db.query("select id from users where email = $1", [b.email])).rows[0];
    await useCode(ctx, u?.id, "reset", b.code);
    const hash = await hashPassword(b.password);
    return ctx.db.tx(async (q) => {
      await q.query("update users set password_hash = $2 where id = $1", [u!.id, hash]);
      await q.query("delete from sessions where user_id = $1", [u!.id]);
      await notify(q, u!.id, { type: "password", title: "Your password was changed", body: "All phones were signed out.", email: true });
      return { token: (await openSession(q, u!.id, b.device)).token };
    });
  });
}

export function accountRoutes(app: FastifyInstance, ctx: Ctx) {
  const checkOwn = async (req: { auth: Auth }, password: string) => {
    limit(ctx, `password:${req.auth.userId}`, 10, 900);
    const u = (await ctx.db.query("select password_hash from users where id = $1", [req.auth.userId])).rows[0];
    if (!(await checkPassword(password, u?.password_hash))) throw new ApiError(403, "bad_password", "The password is wrong.");
  };

  app.get("/account", async (req) => ({
    id: req.auth.userId,
    email: req.auth.email,
    name: req.auth.name,
    keyId: req.auth.keyId,
    plan: await planOf(ctx, ctx.db, req.auth.userId),
    server: { claims: ctx.didit !== null, billing: ctx.google !== null, push: ctx.google !== null, claimWaitDays: ctx.cfg.claimWaitDays },
  }));

  app.post("/account", async (req) => {
    const { name } = parse(z.object({ name: fields.name }), req.body);
    await ctx.db.query("update users set name = $2 where id = $1", [req.auth.userId, name]);
    return {};
  });

  app.post("/account/password", async (req) => {
    const b = parse(z.object({ current: z.string().max(200), password: fields.password }), req.body);
    await checkOwn(req, b.current);
    const hash = await hashPassword(b.password);
    await ctx.db.tx(async (q) => {
      await q.query("update users set password_hash = $2 where id = $1", [req.auth.userId, hash]);
      await q.query("delete from sessions where user_id = $1 and id <> $2", [req.auth.userId, req.auth.sessionId]);
      await notify(q, req.auth.userId, { type: "password", title: "Your password was changed", body: "Your other phones were signed out.", email: true });
    });
    return {};
  });

  app.get("/account/sessions", async (req) => {
    const { rows } = await ctx.db.query(
      `select id, device_name as device, created_at as "createdAt", last_seen_at as "lastSeenAt", id = $2 as current
         from sessions where user_id = $1 and expires_at > now() order by last_seen_at desc`,
      [req.auth.userId, req.auth.sessionId],
    );
    return { sessions: rows };
  });

  app.delete("/account/sessions/:id", async (req) => {
    await ctx.db.query("delete from sessions where user_id = $1 and id = $2", [req.auth.userId, uuidParam(req)]);
    return {};
  });

  app.post("/auth/logout", async (req) => {
    await ctx.db.query("delete from sessions where id = $1", [req.auth.sessionId]);
    return {};
  });

  app.post("/account/delete", async (req) => {
    const { password } = parse(z.object({ password: z.string().max(200) }), req.body);
    await checkOwn(req, password);
    await deleteAccount(ctx, req.auth.userId);
    return {};
  });
}

/** Deletes everything at once. Follow-up work at Google and Didit is queued, without personal data. */
export async function deleteAccount(ctx: Ctx, userId: string) {
  const email = await ctx.db.tx(async (q) => {
    const u = (await q.query("select email from users where id = $1 for update", [userId])).rows[0];
    if (!u) return null;
    await eraseDocuments(q, "person", userId);
    await q.query(
      `insert into cleanup_tasks (kind, ref) select 'play_cancel', product_id || ' ' || purchase_token
         from subscriptions where user_id = $1 and auto_renewing and ${LIVE}`,
      [userId],
    );
    const own = (await q.query("select family_id from family_members where user_id = $1 and role = 'owner'", [userId])).rows[0];
    if (own) await leaveOwnerless(q, own.family_id, userId);
    await q.query("delete from users where id = $1", [userId]);
    return u.email as string;
  });
  if (email) {
    ctx.mail
      ?.send({ to: email, subject: "Your SpyCheck account was deleted", text: "Your account, backups, synchronized data, family membership and notifications are gone. A subscription bought in Google Play was set to stop renewing; you can check this in the Play Store." })
      .catch((e) => console.error("mail failed:", e.message));
  }
}

/** A helper takes over a family that loses its owner. Without a helper the family ends. */
async function leaveOwnerless(q: Queryable, familyId: string, ownerId: string) {
  await q.query("delete from family_members where user_id = $1", [ownerId]);
  const next = (await q.query("select user_id from family_members where family_id = $1 and role = 'helper' order by joined_at limit 1", [familyId])).rows[0];
  if (next) {
    await q.query("update family_members set role = 'owner' where user_id = $1", [next.user_id]);
    await cancelClaims(q, familyId);
    await notify(q, next.user_id, { type: "family", title: "You now manage the family", body: "The previous owner deleted their account." });
    return;
  }
  const rest = await q.query("select user_id from family_members where family_id = $1", [familyId]);
  for (const r of rest.rows) await notify(q, r.user_id, { type: "family", title: "Your family group has ended", body: "The owner deleted their account." });
  await eraseDocuments(q, "family", familyId);
  await q.query("delete from families where id = $1", [familyId]);
}

/** Account deletion for people who no longer have the app (used by the web page). */
export const webDeletion = {
  request: (ctx: Ctx, ip: string, email: string) => {
    limit(ctx, `auth-ip:${ip}`, 30, 600);
    limit(ctx, `auth-mail:${email}`, 10, 900);
    return sendCode(ctx, email, "delete", "Delete your SpyCheck account", (c) => `Your code is ${c}. Entering it deletes your account and all its data for good. It works for 15 minutes.\n\nIf you did not ask for this, ignore this email. Nothing will be deleted.`);
  },
  confirm: async (ctx: Ctx, ip: string, email: string, code: string) => {
    limit(ctx, `auth-ip:${ip}`, 30, 600);
    const u = (await ctx.db.query("select id from users where email = $1", [email])).rows[0];
    await useCode(ctx, u?.id, "delete", code);
    await deleteAccount(ctx, u!.id);
  },
};
