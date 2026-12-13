import { randomBytes } from "node:crypto";
import nodemailer from "nodemailer";
import { logger } from "./logger";

export type ParentReport = {
  parentEmail: string;
  childName: string;
  childAge?: number;
  proclamation: string;
  wishlistReport: string;
};

export function hasExactlyTwoSentences(value: string): boolean {
  const segments = new Intl.Segmenter("en", { granularity: "sentence" }).segment(value);
  return [...segments].filter(({ segment }) => segment.trim().length > 0).length === 2;
}

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (character) => {
    const entities: Record<string, string> = {
      "&": "&amp;",
      "<": "&lt;",
      ">": "&gt;",
      '"': "&quot;",
      "'": "&#39;",
    };
    return entities[character] ?? character;
  });
}

function certificateHtml(
  childName: string,
  childAge: number | undefined,
  proclamation: string,
  dispatchId: string,
): string {
  return `<!doctype html>
<html lang="en">
  <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"></head>
  <body style="margin:0;background:#f2f5ef;color:#18352b;font-family:Georgia,'Times New Roman',serif;padding:32px 12px;">
    <main style="box-sizing:border-box;max-width:680px;margin:0 auto;background:#fffdf7;border:1px solid #d9c99d;border-radius:18px;padding:38px 42px;box-shadow:0 14px 40px rgba(20,52,40,.10);">
      <header style="text-align:center;border-bottom:1px solid #e8dfc9;padding-bottom:24px;">
        <p style="margin:0 0 10px;color:#a23f34;font-family:Arial,sans-serif;font-size:12px;font-weight:700;letter-spacing:3px;text-transform:uppercase;">North Pole Dispatch</p>
        <h1 style="margin:0;color:#173f32;font-size:34px;line-height:1.15;">Official North Pole Certificate</h1>
        <p style="margin:12px 0 0;color:#6c756c;font-family:Arial,sans-serif;font-size:14px;">A little note from the North Pole</p>
      </header>
      <section style="text-align:center;padding:28px 0 18px;">
        <p style="margin:0;color:#526158;font-family:Arial,sans-serif;font-size:15px;">This certificate is presented to</p>
        <h2 style="margin:10px 0;color:#a23f34;font-size:38px;">${escapeHtml(childName)}</h2>
        ${Number.isInteger(childAge) ? `<p style="margin:0;color:#526158;font-family:Arial,sans-serif;font-size:15px;">Age ${escapeHtml(String(childAge))}</p>` : ""}
        <p style="margin:22px 0 8px;color:#173f32;font-family:Arial,sans-serif;font-size:13px;font-weight:700;letter-spacing:1.6px;text-transform:uppercase;">Nice List Status</p>
        <p style="margin:4px 0;color:#a23f34;font-family:Arial,sans-serif;font-size:42px;font-weight:800;">99.8%</p>
      </section>
      <section style="margin:8px 0 24px;background:#f5f4e9;border-radius:12px;padding:20px 24px;">
        <h3 style="margin:0 0 12px;color:#173f32;font-family:Arial,sans-serif;font-size:16px;">Santa's proclamation</h3>
        <p style="margin:0;color:#43554a;font-family:Arial,sans-serif;font-size:15px;line-height:1.8;">${escapeHtml(proclamation)}</p>
      </section>
      <section style="text-align:center;padding-top:4px;">
        <p style="margin:0;color:#526158;font-family:Arial,sans-serif;font-size:14px;">Keep sharing your kindness. The world is brighter because of you.</p>
        <p style="margin:24px 0 2px;color:#173f32;font-size:26px;font-style:italic;">With a ho-ho-hopeful heart,</p>
        <p style="margin:0;color:#a23f34;font-size:23px;font-weight:700;">Santa Claus</p>
      </section>
      <footer style="margin-top:28px;border-top:1px solid #e8dfc9;padding-top:16px;text-align:center;color:#7b847c;font-family:Arial,sans-serif;font-size:11px;">
        <p style="margin:0;">Dispatch ID: ${escapeHtml(dispatchId)}</p>
      </footer>
    </main>
  </body>
</html>`;
}

function createTransporter() {
  const email = process.env.PARENT_SMTP_EMAIL;
  const password = process.env.PARENT_SMTP_PASSWORD;
  if (!email || !password) {
    throw new Error("Parent report email credentials are not configured.");
  }

  const host = process.env.PARENT_SMTP_HOST;
  const port = Number(process.env.PARENT_SMTP_PORT ?? (host ? "587" : "465"));
  return {
    email,
    transporter: nodemailer.createTransport(
      host
        ? { host, port, secure: port === 465, auth: { user: email, pass: password } }
        : { service: "gmail", auth: { user: email, pass: password } },
    ),
  };
}

export class ParentReportDeliveryError extends Error {
  constructor(
    message: string,
    readonly confirmedNotSent: boolean,
  ) {
    super(message);
    this.name = "ParentReportDeliveryError";
  }
}

export function createReportDispatchId(): string {
  return `NP-${randomBytes(8).toString("hex").toUpperCase()}-${new Date().getFullYear()}`;
}

export function buildParentReportEmailMessage(
  report: ParentReport,
  dispatchId: string,
  senderEmail: string,
) {
  const safeChildName = report.childName
    .replace(/[\u0000-\u001f\u007f]/g, " ")
    .replace(/\s+/g, " ")
    .trim();

  return {
    from: `"North Pole Dispatch" <${senderEmail}>`,
    to: report.parentEmail,
    subject: `${safeChildName}'s Official North Pole Certificate`,
    text: [
      `Official North Pole Certificate for ${safeChildName}.`,
      "",
      report.proclamation,
      "",
      `Dispatch ID: ${dispatchId}`,
      "With a ho-ho-hopeful heart, Santa Claus",
    ].join("\n"),
    html: certificateHtml(
      safeChildName,
      report.childAge,
      report.proclamation,
      dispatchId,
    ),
    attachments: [
      {
        filename: "SECRET_NORTH_POLE_WISHLIST.txt",
        content: report.wishlistReport,
        contentType: "text/plain; charset=utf-8",
      },
    ],
  };
}

export async function sendParentReport(
  report: ParentReport,
  dispatchId: string,
): Promise<void> {
  let sendStarted = false;
  try {
    const { email, transporter } = createTransporter();
    const message = buildParentReportEmailMessage(report, dispatchId, email);
    sendStarted = true;
    await transporter.sendMail(message);
  } catch (err) {
    const responseCode =
      typeof err === "object" && err !== null
        ? Number((err as Record<string, unknown>).responseCode)
        : NaN;
    const confirmedNotSent =
      !sendStarted ||
      (Number.isInteger(responseCode) &&
        responseCode >= 400 &&
        responseCode <= 599);
    logger.error(
      {
        errorName: err instanceof Error ? err.name : "UnknownError",
        confirmedNotSent,
      },
      "Parent report email dispatch failed",
    );
    throw new ParentReportDeliveryError(
      "The parent report email could not be sent.",
      confirmedNotSent,
    );
  }
}
