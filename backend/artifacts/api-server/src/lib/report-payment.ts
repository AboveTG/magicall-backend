import Stripe from "stripe";

export const REPORT_PRODUCT_NAME = "North Pole Post-Call Parent Report";
export const REPORT_PRODUCT_TAX_CODE = "txcd_10701411";
export const REPORT_PRICE_CENTS = 150;
export const REPORT_CHECKOUT_PURPOSE = "santa_post_call_report";

export async function getReportStripeClient(): Promise<Stripe> {
  const secretKey = process.env.STRIPE_TEST_SECRET_KEY?.trim();
  if (!secretKey || !/^(sk|rk)_test_/.test(secretKey)) {
    throw new Error("Report checkout requires a Stripe test-mode secret key.");
  }
  return new Stripe(secretKey);
}

export async function getVerifiedReportCheckoutSession(
  sessionId: string,
): Promise<Stripe.Checkout.Session | null> {
  if (!sessionId.startsWith("cs_")) return null;

  const stripe = await getReportStripeClient();
  const session = await stripe.checkout.sessions.retrieve(sessionId);
  if (
    session.livemode ||
    session.mode !== "payment" ||
    session.payment_status !== "paid" ||
    session.amount_total !== REPORT_PRICE_CENTS ||
    session.currency !== "usd" ||
    session.metadata?.checkoutPurpose !== REPORT_CHECKOUT_PURPOSE
  ) {
    return null;
  }

  return session;
}

export function getCheckoutSessionEmail(session: Stripe.Checkout.Session): string | null {
  const email = session.customer_details?.email ?? session.customer_email;
  return typeof email === "string" && email.trim()
    ? email.trim().toLowerCase()
    : null;
}
