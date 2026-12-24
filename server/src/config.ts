/** All settings come from the environment. See docs/SETUP.md for the full list. */
export type ServiceAccount = { client_email: string; private_key: string; project_id: string };

export type Config = {
  databaseUrl: string;
  secret: string;
  publicUrl: string;
  host: string;
  port: number;
  smtpUrl: string | null;
  mailFrom: string;
  requireSubscription: boolean;
  claimWaitDays: number;
  androidPackage: string;
  requireIntegrity: boolean;
  google: ServiceAccount | null;
  rtdn: { audience: string; email: string } | null;
  didit: { apiKey: string; workflowId: string; webhookSecret: string; baseUrl: string } | null;
};

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  const problems: string[] = [];
  const need = (name: string) => {
    const v = env[name]?.trim();
    if (!v) problems.push(`${name} is required`);
    return v ?? "";
  };
  /** A group of settings is either complete or absent; a half-filled one is a mistake worth stopping for. */
  const group = <K extends string>(names: K[]): Record<K, string> | null => {
    const set = names.filter((n) => env[n]?.trim());
    if (set.length === 0) return null;
    if (set.length < names.length) {
      problems.push(`${names.filter((n) => !set.includes(n)).join(", ")} must be set together with ${set.join(", ")}`);
      return null;
    }
    return Object.fromEntries(names.map((n) => [n, env[n]!.trim()])) as Record<K, string>;
  };

  const databaseUrl = need("DATABASE_URL");
  const secret = need("APP_SECRET");
  if (secret && secret.length < 32) problems.push("APP_SECRET must have at least 32 characters");
  const publicUrl = need("PUBLIC_URL").replace(/\/+$/, "");
  if (publicUrl && !URL.canParse(publicUrl)) problems.push("PUBLIC_URL is not a URL");

  let google: ServiceAccount | null = null;
  const raw = env.GOOGLE_SERVICE_ACCOUNT?.trim();
  if (raw) {
    try {
      const json = JSON.parse(raw.startsWith("{") ? raw : Buffer.from(raw, "base64").toString("utf8"));
      if (!json.client_email || !json.private_key || !json.project_id) throw new Error("incomplete");
      google = json;
    } catch {
      problems.push("GOOGLE_SERVICE_ACCOUNT must be a service account key, as JSON or base64");
    }
  }
  const didit = group(["DIDIT_API_KEY", "DIDIT_WORKFLOW_ID", "DIDIT_WEBHOOK_SECRET"]);
  const rtdn = group(["PLAY_RTDN_AUDIENCE", "PLAY_RTDN_SERVICE_ACCOUNT"]);
  const claimWaitDays = Number(env.CLAIM_WAIT_DAYS || 7);
  if (!(claimWaitDays >= 1)) problems.push("CLAIM_WAIT_DAYS must be 1 or more");

  if (problems.length) throw new Error("Configuration problems:\n- " + problems.join("\n- "));
  return {
    databaseUrl,
    secret,
    publicUrl,
    host: env.HOST || "0.0.0.0",
    port: Number(env.PORT || 8080),
    smtpUrl: env.SMTP_URL?.trim() || null,
    mailFrom: env.MAIL_FROM?.trim() || `SpyCheck <no-reply@${new URL(publicUrl).hostname}>`,
    requireSubscription: env.REQUIRE_SUBSCRIPTION !== "false",
    claimWaitDays,
    androidPackage: env.ANDROID_PACKAGE?.trim() || "app.spycheck",
    requireIntegrity: env.REQUIRE_PLAY_INTEGRITY === "true",
    google,
    rtdn: rtdn && { audience: rtdn.PLAY_RTDN_AUDIENCE, email: rtdn.PLAY_RTDN_SERVICE_ACCOUNT },
    didit: didit && {
      apiKey: didit.DIDIT_API_KEY,
      workflowId: didit.DIDIT_WORKFLOW_ID,
      webhookSecret: didit.DIDIT_WEBHOOK_SECRET,
      baseUrl: (env.DIDIT_BASE_URL?.trim() || "https://verification.didit.me").replace(/\/+$/, ""),
    },
  };
}
