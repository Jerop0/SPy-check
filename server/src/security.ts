import { createHash, createHmac, randomBytes, randomInt, scrypt, timingSafeEqual } from "node:crypto";

const LOG_N = 15;

function derive(password: string, salt: Buffer, logN: number): Promise<Buffer> {
  const N = 2 ** logN;
  return new Promise((ok, fail) =>
    scrypt(password.normalize("NFKC"), salt, 32, { N, r: 8, p: 1, maxmem: 256 * N * 8 }, (e, k) => (e ? fail(e) : ok(k))),
  );
}

export async function hashPassword(password: string) {
  const salt = randomBytes(16);
  return `scrypt$${LOG_N}$${salt.toString("base64")}$${(await derive(password, salt, LOG_N)).toString("base64")}`;
}

const decoy = await hashPassword(randomBytes(16).toString("hex"));

/** With no stored hash it still does the full work, so timing does not reveal which emails exist. */
export async function checkPassword(password: string, stored: string | undefined) {
  const [, logN, salt, hash] = (stored ?? decoy).split("$") as [string, string, string, string];
  const got = await derive(password, Buffer.from(salt, "base64"), Number(logN));
  return timingSafeEqual(got, Buffer.from(hash, "base64")) && stored !== undefined;
}

export const newToken = () => randomBytes(32).toString("base64url");
export const hashToken = (token: string) => createHash("sha256").update(token).digest("hex");

export const newDigits = () => String(randomInt(0, 1_000_000)).padStart(6, "0");

const ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"; // 32 characters without 0, 1, I and O
export const newInviteCode = () => Array.from(randomBytes(12), (b) => ALPHABET[b & 31]).join("");
export const cleanInviteCode = (s: string) => s.toUpperCase().replace(/[^A-Z0-9]/g, "");

/** Short codes are easy to guess from a plain hash, so theirs is keyed with the server secret. */
export const hashCode = (secret: string, ...parts: string[]) => createHmac("sha256", secret).update(parts.join("\0")).digest("hex");

export function sameText(a: string, b: string) {
  const x = createHash("sha256").update(a).digest();
  const y = createHash("sha256").update(b).digest();
  return timingSafeEqual(x, y);
}

/** Counts events per key in a fixed window. One server process runs, so memory is enough. */
export class Limiter {
  private hits = new Map<string, { n: number; until: number }>();

  take(key: string, max: number, seconds: number, now = Date.now()): boolean {
    if (this.hits.size > 50_000) for (const [k, v] of this.hits) if (v.until <= now) this.hits.delete(k);
    const h = this.hits.get(key);
    if (!h || h.until <= now) {
      this.hits.set(key, { n: 1, until: now + seconds * 1000 });
      return true;
    }
    return ++h.n <= max;
  }

  reset(key: string) {
    this.hits.delete(key);
  }
}
