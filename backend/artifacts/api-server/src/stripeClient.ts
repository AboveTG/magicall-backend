import Stripe from "stripe";

async function getStripeSecretKey(): Promise<string> {
  const secretKey = process.env.STRIPE_SECRET_KEY?.trim();
  if (secretKey) return secretKey;

  const hostname = process.env.REPLIT_CONNECTORS_HOSTNAME;
  const replitToken = process.env.REPL_IDENTITY
    ? `repl ${process.env.REPL_IDENTITY}`
    : process.env.WEB_REPL_RENEWAL
      ? `depl ${process.env.WEB_REPL_RENEWAL}`
      : undefined;

  if (!hostname || !replitToken) {
    throw new Error(
      "Stripe credentials are unavailable. Set STRIPE_SECRET_KEY in Replit Secrets or connect Stripe with the API integration.",
    );
  }

  const response = await fetch(
    `https://${hostname}/api/v2/connection?include_secrets=true&connector_names=stripe`,
    {
      headers: {
        Accept: "application/json",
        X_REPLIT_TOKEN: replitToken,
      },
      signal: AbortSignal.timeout(10_000),
    },
  );

  if (!response.ok) {
    throw new Error(`Stripe credential lookup failed with status ${response.status}.`);
  }

  const payload = (await response.json()) as {
    items?: Array<{ settings?: Record<string, unknown> }>;
  };
  const settings = payload.items?.[0]?.settings;
  const connectedSecretKey =
    typeof settings?.secret_key === "string" ? settings.secret_key : undefined;

  if (!connectedSecretKey) {
    throw new Error(
      "The connected Stripe integration did not provide a secret key. Set STRIPE_SECRET_KEY in Replit Secrets or connect Stripe with the API integration.",
    );
  }

  return connectedSecretKey;
}

export async function getUncachableStripeClient(): Promise<Stripe> {
  return new Stripe(await getStripeSecretKey());
}
