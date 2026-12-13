import { Router, type IRouter } from "express";
import { logger } from "../lib/logger";
import {
  REPORT_CHECKOUT_PURPOSE,
  REPORT_PRODUCT_NAME,
  REPORT_PRODUCT_TAX_CODE,
  REPORT_PRICE_CENTS,
  getReportStripeClient,
  getVerifiedReportCheckoutSession,
} from "../lib/report-payment";

const router: IRouter = Router();
const PARENT_EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

async function getReportPrice(stripe: Awaited<ReturnType<typeof getReportStripeClient>>) {
  const products = await stripe.products.list({ active: true, limit: 100 });
  let product = products.data.find(
    (candidate) =>
      candidate.name === REPORT_PRODUCT_NAME &&
      candidate.metadata["magi_call_parent_report"] === "true",
  );

  if (!product) {
    product = await stripe.products.create(
      {
        name: REPORT_PRODUCT_NAME,
        description: "One post-call child transcript analysis and parent report.",
        tax_code: REPORT_PRODUCT_TAX_CODE,
        metadata: { magi_call_parent_report: "true" },
      },
      { idempotencyKey: "magi-call-parent-report-product-v2" },
    );
  } else if (product.tax_code !== REPORT_PRODUCT_TAX_CODE) {
    product = await stripe.products.update(product.id, {
      tax_code: REPORT_PRODUCT_TAX_CODE,
    });
  }

  const prices = await stripe.prices.list({
    product: product.id,
    active: true,
    limit: 100,
  });
  const existingPrice = prices.data.find(
    (price) =>
      price.unit_amount === REPORT_PRICE_CENTS &&
      price.currency === "usd" &&
      price.type === "one_time",
  );
  if (existingPrice) return existingPrice;

  return stripe.prices.create(
    {
      product: product.id,
      unit_amount: REPORT_PRICE_CENTS,
      currency: "usd",
      nickname: "One parent report",
    },
    { idempotencyKey: "magi-call-parent-report-price-150-usd-v2" },
  );
}

function publicBaseUrl(): string {
  const configuredUrl = process.env.PUBLIC_APP_URL;
  if (configuredUrl) {
    const url = new URL(configuredUrl);
    if (url.protocol !== "https:" && url.protocol !== "http:") {
      throw new Error("PUBLIC_APP_URL must use HTTP or HTTPS.");
    }
    return url.origin;
  }

  const domain = process.env.REPLIT_DOMAINS?.split(",")[0]?.trim();
  if (!domain) {
    throw new Error("PUBLIC_APP_URL or REPLIT_DOMAINS is required for Stripe Checkout.");
  }
  return new URL(domain.includes("://") ? domain : `https://${domain}`).origin;
}

router.post("/checkout", async (req, res) => {
  const parentEmail =
    typeof req.body?.parentEmail === "string" ? req.body.parentEmail.trim() : "";
  if (!PARENT_EMAIL_PATTERN.test(parentEmail) || parentEmail.length > 254) {
    res.status(400).json({ error: "parentEmail must be a valid email address." });
    return;
  }

  try {
    const stripe = await getReportStripeClient();
    const price = await getReportPrice(stripe);
    const baseUrl = publicBaseUrl();
    const session = await stripe.checkout.sessions.create({
      mode: "payment",
      managed_payments: { enabled: true },
      customer_email: parentEmail,
      client_reference_id: parentEmail,
      line_items: [{ price: price.id, quantity: 1 }],
      metadata: { checkoutPurpose: REPORT_CHECKOUT_PURPOSE },
      success_url: `${baseUrl}/api/payment/return?session_id={CHECKOUT_SESSION_ID}`,
      cancel_url: `${baseUrl}/api/payment/cancel`,
    });

    if (session.livemode || !session.id.startsWith("cs_test_")) {
      await stripe.checkout.sessions.expire(session.id).catch((expireError: unknown) => {
        logger.error(
          { errorName: expireError instanceof Error ? expireError.name : "UnknownError" },
          "Unexpected live Checkout Session could not be expired",
        );
      });
      res.status(502).json({ error: "Checkout was not created in Stripe test mode." });
      return;
    }

    if (!session.url) {
      res.status(502).json({ error: "Stripe did not return a checkout URL." });
      return;
    }

    res.status(201).json({
      checkoutUrl: session.url,
      checkoutSessionId: session.id,
      livemode: session.livemode,
      amount: REPORT_PRICE_CENTS,
      currency: "usd",
    });
  } catch (err) {
    logger.error(
      { errorName: err instanceof Error ? err.name : "UnknownError" },
      "Stripe checkout session creation failed",
    );
    res.status(502).json({ error: "Checkout could not be started. Please try again." });
  }
});

router.get("/return", async (req, res) => {
  const sessionId = typeof req.query.session_id === "string" ? req.query.session_id : "";
  if (!sessionId.startsWith("cs_")) {
    res.status(400).json({ error: "A valid checkout session is required." });
    return;
  }

  try {
    const session = await getVerifiedReportCheckoutSession(sessionId);
    if (!session) {
      res.status(402).json({ error: "Payment has not been completed." });
      return;
    }

    const appReturnUrl = process.env.PARENT_APP_RETURN_URL;
    if (appReturnUrl) {
      const redirect = new URL(appReturnUrl);
      if (redirect.protocol === "javascript:" || redirect.protocol === "data:") {
        res.status(500).json({ error: "PARENT_APP_RETURN_URL is not allowed." });
        return;
      }
      redirect.searchParams.set("checkoutSessionId", session.id);
      res.redirect(303, redirect.toString());
      return;
    }

    res.json({ status: "paid", checkoutSessionId: session.id });
  } catch (err) {
    logger.error(
      { errorName: err instanceof Error ? err.name : "UnknownError" },
      "Stripe checkout return verification failed",
    );
    res.status(502).json({ error: "Payment status could not be checked." });
  }
});

router.get("/cancel", (_req, res) => {
  res.status(200).type("text").send("Checkout was cancelled. You can return to MagiCall.");
});

export default router;
