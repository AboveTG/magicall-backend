import { timingSafeEqual } from "node:crypto";

export type ReportOpsAuthResult =
  | "authorized"
  | "unauthorized"
  | "not_configured";

export function checkReportOpsAuthorization(
  authorizationHeader: string | undefined,
): ReportOpsAuthResult {
  const expectedToken = process.env.REPORT_OPS_TOKEN?.trim();
  if (!expectedToken || expectedToken.length < 32) return "not_configured";

  const match = authorizationHeader?.match(/^Bearer ([^\s]+)$/i);
  if (!match) return "unauthorized";

  const providedBytes = Buffer.from(match[1]);
  const expectedBytes = Buffer.from(expectedToken);
  if (providedBytes.length !== expectedBytes.length) return "unauthorized";

  return timingSafeEqual(providedBytes, expectedBytes)
    ? "authorized"
    : "unauthorized";
}
