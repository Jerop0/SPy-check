import { loadConfig } from "./config.ts";
import { Db } from "./db.ts";

const db = new Db(loadConfig().databaseUrl);
await db.migrate();
await db.close();
