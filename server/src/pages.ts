import type { FastifyInstance, FastifyReply } from "fastify";
import { webDeletion } from "./account.ts";
import { ApiError, type Ctx, fields, parse } from "./context.ts";
import { z } from "zod";

const esc = (s: string) => s.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);

const page = (reply: FastifyReply, title: string, body: string, status = 200) =>
  reply
    .status(status)
    .type("text/html; charset=utf-8")
    .header("content-security-policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
    .send(`<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(title)} · SpyCheck</title>
<style>
:root{color-scheme:light dark;--bg:#f6f7f4;--ink:#14211b;--soft:#51615a;--line:#d5dbd4;--key:#12573f;--on:#fff}
@media(prefers-color-scheme:dark){:root{--bg:#0f1512;--ink:#e6ece7;--soft:#9fb0a7;--line:#2b3832;--key:#7fd1ad;--on:#0b2018}}
body{margin:0;background:var(--bg);color:var(--ink);font:17px/1.6 system-ui,sans-serif}
main{max-width:38rem;margin:0 auto;padding:3rem 1.25rem}
h1{font-size:1.7rem;line-height:1.25;margin:0 0 1rem;text-wrap:balance}h2{font-size:1.1rem;margin:2rem 0 .4rem}
p,li{color:var(--soft)}label{display:block;margin:1.2rem 0 .3rem;font-weight:600}
input{box-sizing:border-box;width:100%;padding:.8rem;font:inherit;color:inherit;background:transparent;border:1px solid var(--line);border-radius:.6rem}
button,.button{display:inline-block;margin-top:1.2rem;padding:.8rem 1.3rem;font:inherit;font-weight:600;border:0;border-radius:.6rem;background:var(--key);color:var(--on);text-decoration:none;cursor:pointer}
code{font-size:1.3rem;letter-spacing:.12em;color:var(--ink)}:focus-visible{outline:3px solid var(--key);outline-offset:2px}
</style><main><h1>${esc(title)}</h1>${body}</main></html>`);

export function pageRoutes(app: FastifyInstance, ctx: Ctx) {
  app.addContentTypeParser("application/x-www-form-urlencoded", { parseAs: "string" }, (_req, body, done) => done(null, Object.fromEntries(new URLSearchParams(body as string))));

  app.setErrorHandler((e, _req, reply) => {
    if (e instanceof ApiError) return page(reply, "That did not work", `<p>${esc(e.message)}</p><p><a class="button" href="/delete-account">Start again</a></p>`, e.status);
    console.error(e);
    return page(reply, "Something went wrong", "<p>Please try again in a few minutes.</p>", 500);
  });

  app.get("/", (_req, reply) => page(reply, "SpyCheck", `<p>SpyCheck looks for spy apps and unwanted connections on your Android phone.</p><p><a href="/privacy">Privacy</a> · <a href="/delete-account">Delete your account</a></p>`));

  app.get("/invite/:code", (req, reply) => {
    const code = (req.params as { code: string }).code.toUpperCase().replace(/[^A-Z0-9]/g, "").slice(0, 20);
    return page(
      reply,
      "You are invited to a SpyCheck family",
      `<p>Open the invitation in the app, or type this code under Account &rarr; Family:</p><p><code>${code}</code></p>
<p>The app shows who invites you before you join. Joining shares nothing by itself.</p><a class="button" href="spycheck://invite/${code}">Open in SpyCheck</a>`,
    );
  });

  app.get("/verified", (_req, reply) => page(reply, "Thank you", `<p>Your documents were handed in. Go back to the app to see the result.</p><a class="button" href="spycheck://claims">Back to SpyCheck</a>`));

  app.get("/delete-account", (_req, reply) =>
    page(
      reply,
      "Delete your SpyCheck account",
      `<p>This removes your account, encrypted backups, synchronized data, family membership, claims and notifications for good. A Google Play subscription is set to stop renewing.</p>
<form method="post" action="/delete-account"><label for="email">Email of your account</label><input id="email" name="email" type="email" autocomplete="email" required><button>Send me a code</button></form>`,
    ),
  );

  app.post("/delete-account", async (req, reply) => {
    const { email } = parse(z.object({ email: fields.email }), req.body);
    await webDeletion.request(ctx, req.ip, email);
    return page(
      reply,
      "Check your email",
      `<p>If ${esc(email)} has an account, a 6-digit code is on its way. Nothing is deleted until you enter it.</p>
<form method="post" action="/delete-account/confirm"><input type="hidden" name="email" value="${esc(email)}"><label for="code">Code</label><input id="code" name="code" inputmode="numeric" autocomplete="one-time-code" pattern="[0-9]{6}" required><button>Delete my account for good</button></form>`,
    );
  });

  app.post("/delete-account/confirm", async (req, reply) => {
    const b = parse(z.object({ email: fields.email, code: fields.code }), req.body);
    await webDeletion.confirm(ctx, req.ip, b.email, b.code);
    return page(reply, "Your account is deleted", "<p>All your data is gone from our server.</p>");
  });

  app.get("/privacy", (_req, reply) =>
    page(
      reply,
      "Privacy",
      `<p>SpyCheck works on your phone. You can use every security check without an account, and then nothing leaves your phone.</p>
<h2>What stays on your phone</h2><p>Your list of installed apps, the connections they make, and the camera and microphone log. The connection monitor is a VPN that runs only inside your phone. It passes traffic straight on and does not send it to us or read its contents.</p>
<h2>What we store if you make an account</h2><ul><li>Your email, name and a scrambled form of your password.</li><li>The names of your signed-in phones and when they were last used.</li><li>Backups and synchronized data, encrypted on your phone. We do not have the key and cannot read them.</li><li>Your family membership and invitations.</li><li>The status and end date of a Google Play subscription. Google handles the payment.</li></ul>
<h2>Family</h2><p>Only if you switch sharing on, your family sees whether your phone passed its check, how many warnings there are, when it was checked and whether monitoring is on. It never sees your apps, connections or location.</p>
<h2>Identity checks</h2><p>If you claim a family whose owner is gone, our partner Didit checks your identity document. We only receive the result, and ask Didit to erase the documents once the claim is decided.</p>
<h2>Services we use</h2><p>Google Play for payments, Firebase Cloud Messaging for notifications, and Didit for identity checks.</p>
<h2>Deleting your data</h2><p>Use Account &rarr; Delete account in the app, or <a href="/delete-account">this page</a>. It takes effect at once. Database copies kept for emergencies are overwritten within 7 days.</p>`,
    ),
  );
}
