import { Router, type IRouter } from "express";
import { GoogleGenAI } from "@google/genai";
import { logger } from "../lib/logger";
import {
  getCheckoutSessionEmail,
  getVerifiedReportCheckoutSession,
} from "../lib/report-payment";
import {
  hasExactlyTwoSentences,
  createReportDispatchId,
  ParentReportDeliveryError,
  sendParentReport,
} from "../lib/report-mailer";
import { checkReportOpsAuthorization } from "../lib/report-ops-auth";
import {
  beginReportEmailDispatch,
  claimReportSession,
  getReportHealthOverview,
  getReportSessionStatus,
  markReportSessionCompleted,
  markReportSessionDeliveryRetryable,
  markReportSessionFailed,
  markReportSessionRetryable,
  reconcileReportSession,
} from "../lib/report-processing";
import {
  extractChildTranscript,
  parseAndValidateReportAnalysis,
  ReportContentValidationError,
  type ValidatedReportAnalysis,
} from "../lib/report-analysis";

const router: IRouter = Router();
const PARENT_EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const MAX_GEMINI_ATTEMPTS = 3;
const GEMINI_RETRY_BASE_DELAY_MS = 1_000;
const GEMINI_RETRY_AFTER_SECONDS = 15;

function getProviderStatus(error: unknown): number | null {
  if (typeof error !== "object" || error === null) return null;
  const record = error as Record<string, unknown>;
  for (const candidate of [record.status, record.statusCode, record.code]) {
    if (candidate === undefined || candidate === null || candidate === "") continue;
    const status = Number(candidate);
    if (Number.isInteger(status)) return status;
  }
  return null;
}

function isTransientGeminiError(error: unknown): boolean {
  return [429, 503].includes(getProviderStatus(error) ?? -1);
}

async function withGeminiTransientRetries<T>(
  operation: () => Promise<T>,
): Promise<T> {
  for (let attempt = 1; attempt <= MAX_GEMINI_ATTEMPTS; attempt += 1) {
    try {
      return await operation();
    } catch (error) {
      const providerStatus = getProviderStatus(error);
      if (
        ![429, 503].includes(providerStatus ?? -1) ||
        attempt === MAX_GEMINI_ATTEMPTS
      ) {
        throw error;
      }

      const delayMs = GEMINI_RETRY_BASE_DELAY_MS * 2 ** (attempt - 1);
      logger.warn(
        { processingStage: "gemini_analysis", providerStatus, attempt, delayMs },
        "Gemini temporarily unavailable; retrying paid report analysis",
      );
      await new Promise((resolve) => setTimeout(resolve, delayMs));
    }
  }

  throw new Error("Gemini analysis retries were exhausted.");
}

function readSessionId(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

function readParentEmail(body: Record<string, unknown> | undefined): string {
  if (typeof body?.parent_email === "string") return body.parent_email.trim();
  if (typeof body?.parentEmail === "string") return body.parentEmail.trim();
  return "";
}

router.post("/process-session", async (req, res): Promise<void> => {
  let processingStage = "payment_verification";
  const checkoutSessionId =
    typeof req.body?.checkoutSessionId === "string"
      ? req.body.checkoutSessionId.trim()
      : typeof req.body?.checkout_session_id === "string"
        ? req.body.checkout_session_id.trim()
        : "";
  const parentEmail =
    typeof req.body?.parent_email === "string"
      ? req.body.parent_email.trim()
      : typeof req.body?.parentEmail === "string"
        ? req.body.parentEmail.trim()
        : "";
  const childName =
    typeof req.body?.child_name === "string" ? req.body.child_name.trim() : "";
  const childAge = req.body?.child_age;
  const transcripts = req.body?.transcripts;

  if (!checkoutSessionId.startsWith("cs_")) {
    res.status(400).json({ error: "A valid checkoutSessionId is required." });
    return;
  }
  if (!PARENT_EMAIL_PATTERN.test(parentEmail) || parentEmail.length > 254) {
    res.status(400).json({ error: "parent_email must be a valid email address." });
    return;
  }
  if (!childName || childName.length > 100) {
    res.status(400).json({ error: "child_name must contain 1 to 100 characters." });
    return;
  }
  if (
    childAge !== undefined &&
    (!Number.isInteger(childAge) || childAge < 1 || childAge > 18)
  ) {
    res.status(400).json({ error: "child_age must be an integer between 1 and 18." });
    return;
  }
  if (
    !Array.isArray(transcripts) ||
    transcripts.length === 0 ||
    transcripts.length > 2000 ||
    transcripts.some((entry: unknown) => typeof entry !== "string")
  ) {
    res.status(400).json({ error: "transcripts must be a non-empty array of text entries." });
    return;
  }

  const conversationHistory = (transcripts as string[])
    .map((entry) => entry.trim())
    .filter(Boolean)
    .join("\n");
  if (!conversationHistory || conversationHistory.length > 100_000) {
    res.status(400).json({ error: "The transcript is empty or too large to process." });
    return;
  }
  const childTranscript = extractChildTranscript(transcripts as string[]);
  if (!childTranscript) {
    res.status(400).json({
      error: 'transcripts must include speaker-labeled child entries such as "Child: ...".',
    });
    return;
  }

  try {
    const checkoutSession = await getVerifiedReportCheckoutSession(checkoutSessionId);
    if (!checkoutSession) {
      res.status(402).json({ error: "A completed $1.50 report payment is required." });
      return;
    }

    const checkoutEmail = getCheckoutSessionEmail(checkoutSession);
    if (!checkoutEmail || checkoutEmail !== parentEmail.toLowerCase()) {
      res.status(403).json({ error: "The report email must match the paid Checkout Session." });
      return;
    }

    const claim = await claimReportSession(checkoutSession.id);
    if (claim.state === "completed") {
      res.status(200).json({
        status: "processed",
        dispatchId: claim.dispatchId,
        checkoutSessionId: checkoutSession.id,
      });
      return;
    }
    if (claim.state === "processing") {
      res
        .status(409)
        .json({
          error: "The report for this Checkout Session is already processing.",
        });
      return;
    }

    const apiKey = process.env.GEMINI_API_KEY?.trim();
    if (!apiKey) {
      await markReportSessionFailed(checkoutSession.id);
      res.status(503).json({ error: "The report analysis service is not configured." });
      return;
    }

    processingStage = "gemini_analysis";
    const ai = new GoogleGenAI({ apiKey });
    let analysis: ValidatedReportAnalysis;
    try {
      const analysisResponse = await withGeminiTransientRetries(() =>
        ai.models.generateContent({
          model: "gemini-3.8-flash",
          contents: `Analyze this speaker-labeled conversation between Santa or another character and a child named ${childName}.\n\nFull conversation:\n${conversationHistory}\n\nChild-attributed speech for evidence quotes:\n${childTranscript}`,
          config: {
            responseMimeType: "application/json",
            systemInstruction: `You are Santa's Head Archivist Elf. Analyze the conversation between Santa and a child. Output only valid JSON with exactly these fields:
{
  "certificate_proclamation": "A warm, formal proclamation in exactly two sentences, based only on the child's good deeds mentioned during the call.",
  "wishlist_items": [{"quote": "An exact, contiguous quote copied verbatim from a Child-attributed line. Include every specific wish or interest; do not paraphrase or infer, and return [] if none were expressed."}],
  "behavior_notes": [{"note": "A concise, observable behavior note supported directly by the transcript; do not speculate about traits or use medical, developmental, or mental-health labels. Return [] if none are supported.", "evidence": "An exact, contiguous quote copied verbatim from a Child-attributed line that supports the note."}]
}`,
          },
        }),
      );

      const rawAnalysis = analysisResponse.text?.trim() ?? "";
      analysis = parseAndValidateReportAnalysis(rawAnalysis, childTranscript);
      if (!hasExactlyTwoSentences(analysis.certificateProclamation)) {
        throw new ReportContentValidationError(
          "The certificate proclamation must contain exactly two sentences.",
        );
      }
    } catch (error) {
      if (
        isTransientGeminiError(error) ||
        error instanceof ReportContentValidationError
      ) {
        await markReportSessionRetryable(checkoutSession.id);
        res.setHeader("Retry-After", String(GEMINI_RETRY_AFTER_SECONDS));
        res.status(503).json({
          status: "retryable",
          checkoutSessionId: checkoutSession.id,
          retryable: true,
          retryAfterSeconds: GEMINI_RETRY_AFTER_SECONDS,
          error:
            error instanceof ReportContentValidationError
              ? "Report content could not be verified against the child's words. Please try again later."
              : "Report analysis is temporarily unavailable.",
        });
        return;
      }
      await markReportSessionFailed(checkoutSession.id);
      throw error;
    }

    processingStage = "email_delivery";
    const proposedDispatchId = createReportDispatchId();
    const dispatchId = await beginReportEmailDispatch(
      checkoutSession.id,
      proposedDispatchId,
    );
    if (!dispatchId) {
      res.status(409).json({
        error: "The report for this Checkout Session is already processing.",
      });
      return;
    }

    try {
      await sendParentReport({
        parentEmail,
        childName,
        ...(Number.isInteger(childAge) ? { childAge: childAge as number } : {}),
        proclamation: analysis.certificateProclamation,
        wishlistReport: analysis.wishlistReport,
      }, dispatchId);
    } catch (error) {
      if (
        error instanceof ParentReportDeliveryError &&
        error.confirmedNotSent
      ) {
        await markReportSessionDeliveryRetryable(checkoutSession.id);
      }
      throw error;
    }

    await markReportSessionCompleted(checkoutSession.id, dispatchId);
    res.status(200).json({
      status: "processed",
      dispatchId,
      checkoutSessionId: checkoutSession.id,
    });
  } catch (error) {
    const errorRecord =
      typeof error === "object" && error !== null
        ? (error as Record<string, unknown>)
        : {};
    const providerStatus = errorRecord.status ?? errorRecord.statusCode;
    const providerCode = errorRecord.code;
    logger.error(
      {
        processingStage,
        errorName: error instanceof Error ? error.name : "UnknownError",
        ...(typeof providerStatus === "string" || typeof providerStatus === "number"
          ? { providerStatus }
          : {}),
        ...(typeof providerCode === "string" || typeof providerCode === "number"
          ? { providerCode }
          : {}),
      },
      "Paid transcript processing failed",
    );
    res.status(502).json({ error: "The paid parent report could not be completed." });
  }
});

router.post("/report-status", async (req, res): Promise<void> => {
  res.setHeader("Cache-Control", "no-store");
  const body = req.body as Record<string, unknown> | undefined;
  const checkoutSessionId = readSessionId(
    body?.checkoutSessionId ?? body?.checkout_session_id,
  );
  const parentEmail = readParentEmail(body);
  const operatorAuthorized =
    checkReportOpsAuthorization(req.get("authorization")) === "authorized";

  if (!checkoutSessionId.startsWith("cs_")) {
    res.status(400).json({ error: "A valid checkoutSessionId is required." });
    return;
  }
  if (
    !operatorAuthorized &&
    (!PARENT_EMAIL_PATTERN.test(parentEmail) || parentEmail.length > 254)
  ) {
    res.status(400).json({ error: "parent_email must be a valid email address." });
    return;
  }

  try {
    const checkoutSession = await getVerifiedReportCheckoutSession(checkoutSessionId);
    if (!checkoutSession) {
      res.status(402).json({ error: "A completed $1.50 report payment is required." });
      return;
    }

    const checkoutEmail = getCheckoutSessionEmail(checkoutSession);
    if (
      !operatorAuthorized &&
      (!checkoutEmail || checkoutEmail !== parentEmail.toLowerCase())
    ) {
      res.status(403).json({ error: "The report email must match the paid Checkout Session." });
      return;
    }

    const report = await getReportSessionStatus(checkoutSession.id);
    const canProcess = report.status === "not_started" || report.status === "retryable";
    res.json({
      checkoutSessionId: checkoutSession.id,
      status: report.status,
      retryable: report.status === "retryable",
      canProcess,
      ...(report.status === "retryable"
        ? { retryAfterSeconds: GEMINI_RETRY_AFTER_SECONDS }
        : {}),
      ...(report.dispatchId ? { dispatchId: report.dispatchId } : {}),
    });
  } catch (error) {
    logger.error(
      { errorName: error instanceof Error ? error.name : "UnknownError" },
      "Paid report status lookup failed",
    );
    res.status(502).json({ error: "Report status could not be checked." });
  }
});

router.post("/ops/report-reconciliation", async (req, res): Promise<void> => {
  res.setHeader("Cache-Control", "no-store");
  const authResult = checkReportOpsAuthorization(req.get("authorization"));
  if (authResult === "not_configured") {
    res.status(503).json({ error: "Report health diagnostics are not configured." });
    return;
  }
  if (authResult === "unauthorized") {
    res.setHeader("WWW-Authenticate", "Bearer");
    res.status(401).json({ error: "Operator authorization is required." });
    return;
  }

  const body = req.body as Record<string, unknown> | undefined;
  const checkoutSessionId = readSessionId(
    body?.checkoutSessionId ?? body?.checkout_session_id,
  );
  const outcome = body?.outcome;
  if (!checkoutSessionId.startsWith("cs_")) {
    res.status(400).json({ error: "A valid checkoutSessionId is required." });
    return;
  }
  if (outcome !== "delivered" && outcome !== "not_delivered") {
    res.status(400).json({
      error: 'outcome must be either "delivered" or "not_delivered".',
    });
    return;
  }

  try {
    const report = await reconcileReportSession(checkoutSessionId, outcome);
    if (!report) {
      res.status(409).json({
        error:
          "The report session is not awaiting reconciliation or has not been sending for at least 15 minutes.",
      });
      return;
    }
    res.json({
      checkoutSessionId,
      status: report.status,
      dispatchId: report.dispatchId,
    });
  } catch (error) {
    logger.error(
      { errorName: error instanceof Error ? error.name : "UnknownError" },
      "Paid report reconciliation failed",
    );
    res.status(500).json({ error: "Report reconciliation could not be completed." });
  }
});

router.get("/ops/report-health", async (req, res): Promise<void> => {
  res.setHeader("Cache-Control", "no-store");
  const authResult = checkReportOpsAuthorization(req.get("authorization"));
  if (authResult === "not_configured") {
    res.status(503).json({ error: "Report health diagnostics are not configured." });
    return;
  }
  if (authResult === "unauthorized") {
    res.setHeader("WWW-Authenticate", "Bearer");
    res.status(401).json({ error: "Operator authorization is required." });
    return;
  }

  try {
    const overview = await getReportHealthOverview();
    res.json({
      checkedAt: new Date().toISOString(),
      counts: overview.counts,
      oldestAgeSeconds: overview.oldestAgeSeconds,
      totalCount: overview.totalCount,
      truncated: overview.truncated,
      sessions: overview.sessions.map((session) => ({
        checkoutSessionId: session.checkoutSessionId,
        status: session.status,
        ageSeconds: session.ageSeconds,
        statusCheck: {
          method: "POST",
          path: "/api/santa/report-status",
        },
        ...(session.status === "sending"
          ? {
              reconciliation: {
                method: "POST",
                path: "/api/santa/ops/report-reconciliation",
              },
            }
          : {}),
      })),
    });
  } catch (error) {
    logger.error(
      { errorName: error instanceof Error ? error.name : "UnknownError" },
      "Paid report health lookup failed",
    );
    res.status(500).json({ error: "Report health could not be checked." });
  }
});

export default router;
