// Uploads an app bundle to Google Play. Usage: node play_upload.mjs app-release.aab
// Needs PLAY_SERVICE_ACCOUNT (JSON key or base64), optional PLAY_TRACK and PLAY_RELEASE_STATUS.
import { createSign } from "node:crypto";
import { readFile } from "node:fs/promises";

const PACKAGE = "app.spycheck";
const raw = process.env.PLAY_SERVICE_ACCOUNT;
const account = JSON.parse(raw.trim().startsWith("{") ? raw : Buffer.from(raw, "base64").toString());
const track = process.env.PLAY_TRACK || "internal";
const status = process.env.PLAY_RELEASE_STATUS || "draft";

const part = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
const now = Math.floor(Date.now() / 1000);
const unsigned = `${part({ alg: "RS256", typ: "JWT" })}.${part({
  iss: account.client_email,
  scope: "https://www.googleapis.com/auth/androidpublisher",
  aud: "https://oauth2.googleapis.com/token",
  iat: now,
  exp: now + 3600,
})}`;
const assertion = `${unsigned}.${createSign("RSA-SHA256").update(unsigned).sign(account.private_key, "base64url")}`;

async function call(url, init) {
  const res = await fetch(url, init);
  const text = await res.text();
  if (!res.ok) throw new Error(`${init.method} ${new URL(url).pathname}: ${res.status} ${text.slice(0, 500)}`);
  return JSON.parse(text);
}

const { access_token } = await call("https://oauth2.googleapis.com/token", {
  method: "POST",
  body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion }),
});
const api = `androidpublisher/v3/applications/${PACKAGE}/edits`;
const headers = { authorization: `Bearer ${access_token}` };
const json = { ...headers, "content-type": "application/json" };

const edit = await call(`https://androidpublisher.googleapis.com/${api}`, { method: "POST", headers: json, body: "{}" });
const bundle = await call(`https://androidpublisher.googleapis.com/upload/${api}/${edit.id}/bundles?uploadType=media`, {
  method: "POST",
  headers: { ...headers, "content-type": "application/octet-stream" },
  body: await readFile(process.argv[2]),
});
await call(`https://androidpublisher.googleapis.com/${api}/${edit.id}/tracks/${track}`, {
  method: "PUT",
  headers: json,
  body: JSON.stringify({ track, releases: [{ status, versionCodes: [String(bundle.versionCode)] }] }),
});
await call(`https://androidpublisher.googleapis.com/${api}/${edit.id}:commit`, { method: "POST", headers: json });
console.log(`Version ${bundle.versionCode} is on the ${track} track (${status}).`);
