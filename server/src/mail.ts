import nodemailer from "nodemailer";
import type { Config } from "./config.ts";

export type Mail = { to: string; subject: string; text: string };
export type Mailer = { send(mail: Mail): Promise<void> };

export function createMailer(cfg: Config): Mailer | null {
  if (!cfg.smtpUrl) return null;
  const transport = nodemailer.createTransport(cfg.smtpUrl);
  return {
    async send({ to, subject, text }) {
      await transport.sendMail({ from: cfg.mailFrom, to, subject, text: `${text}\n\n--\nSpyCheck\n${cfg.publicUrl}` });
    },
  };
}
