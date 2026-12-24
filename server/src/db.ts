import { readdir, readFile } from "node:fs/promises";
import pg from "pg";

// Sequence numbers stay far below 2^53, so plain numbers are safe and easier to use.
pg.types.setTypeParser(pg.types.builtins.INT8, Number);

type Row = Record<string, any>;
export type Queryable = { query<R extends Row = Row>(sql: string, values?: unknown[]): Promise<pg.QueryResult<R>> };

export class Db implements Queryable {
  readonly pool: pg.Pool;

  constructor(url: string) {
    this.pool = new pg.Pool({ connectionString: url, max: 10, connectionTimeoutMillis: 10_000 });
    this.pool.on("error", (e) => console.error("idle database connection failed:", e.message));
  }

  query<R extends Row = Row>(sql: string, values?: unknown[]) {
    return this.pool.query<R>(sql, values);
  }

  async tx<T>(fn: (q: Queryable) => Promise<T>): Promise<T> {
    const c = await this.pool.connect();
    try {
      await c.query("begin");
      const out = await fn(c);
      await c.query("commit");
      return out;
    } catch (e) {
      await c.query("rollback").catch(() => {});
      throw e;
    } finally {
      c.release();
    }
  }

  close() {
    return this.pool.end();
  }

  /** Applies each file in migrations/ once, in name order. */
  async migrate() {
    const dir = new URL("../migrations/", import.meta.url);
    const files = (await readdir(dir)).filter((f) => f.endsWith(".sql")).sort();
    await this.tx(async (q) => {
      await q.query("select pg_advisory_xact_lock(727001)");
      await q.query("create table if not exists schema_migrations (name text primary key, applied_at timestamptz not null default now())");
      const done = new Set((await q.query("select name from schema_migrations")).rows.map((r) => r.name));
      for (const f of files) {
        if (done.has(f)) continue;
        await q.query(await readFile(new URL(f, dir), "utf8"));
        await q.query("insert into schema_migrations (name) values ($1)", [f]);
        console.log("applied migration", f);
      }
    });
  }
}

export const isUniqueViolation = (e: unknown) => (e as { code?: string })?.code === "23505";
