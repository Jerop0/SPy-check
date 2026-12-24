import { buildApp } from "./app.ts";
import { loadConfig } from "./config.ts";
import type { Ctx } from "./context.ts";
import { Db } from "./db.ts";
import { Didit } from "./didit.ts";
import { Google } from "./google.ts";
import { startJobs } from "./jobs.ts";
import { createMailer } from "./mail.ts";
import { Limiter } from "./security.ts";

const cfg = loadConfig();
const db = new Db(cfg.databaseUrl);
await db.migrate();
const ctx: Ctx = {
  cfg,
  db,
  mail: createMailer(cfg),
  google: cfg.google && new Google(cfg),
  didit: cfg.didit && new Didit(cfg.didit),
  limiter: new Limiter(),
};
const state = (on: unknown) => (on ? "on" : "OFF (not configured)");
console.log(`email ${state(ctx.mail)}, google ${state(ctx.google)}, play notifications ${state(cfg.rtdn)}, didit ${state(ctx.didit)}`);

const app = buildApp(ctx);
const stopJobs = startJobs(ctx);
await app.listen({ host: cfg.host, port: cfg.port });
console.log(`listening on ${cfg.host}:${cfg.port}`);

for (const signal of ["SIGINT", "SIGTERM"] as const) {
  process.once(signal, async () => {
    await app.close();
    await stopJobs();
    await db.close();
    process.exit(0);
  });
}
