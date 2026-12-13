# Toddler Voice API Backend

An Express API that turns children's voice recordings into short character replies and emails parent-facing Nice List certificates.

## Run & Operate

- `pnpm --filter @workspace/api-server run dev` — run the API server
- `pnpm run typecheck` — full typecheck across all packages
- `pnpm run build` — typecheck + build all packages
- `pnpm --filter @workspace/api-spec run codegen` — regenerate API hooks and Zod schemas from the OpenAPI spec
- `pnpm --filter @workspace/db run push` — push DB schema changes (dev only)
- Required secrets: `GEMINI_API_KEY`, `PARENT_SMTP_EMAIL`, `PARENT_SMTP_PASSWORD`
- Optional non-secret SMTP settings: `PARENT_SMTP_HOST`, `PARENT_SMTP_PORT` (defaults to Gmail SMTP when host is omitted)
- Optional non-secret settings: `PUBLIC_APP_URL`, `PARENT_APP_RETURN_URL`

## Stack

- pnpm workspaces, Node.js 24, TypeScript 5.9
- API: Express 5
- DB: PostgreSQL + Drizzle ORM
- Validation: Zod (`zod/v4`), `drizzle-zod`
- API codegen: Orval (from OpenAPI spec)
- Build: esbuild (CJS bundle)

## Where things live

- `artifacts/api-server/src/routes/voice-live.ts` — Gemini Live WebSocket relay and transcript/audio forwarding.
- `artifacts/api-server/src/routes/payment.ts` — Stripe $1.50 Checkout and payment return verification.
- `artifacts/api-server/src/routes/santa.ts` — paid transcript analysis and one-time redemption.
- `artifacts/api-server/src/lib/report-mailer.ts` — private wishlist attachment and printable inline certificate.
- `ANDROID_STUDIO_VAD_GUIDE.md` — Android voice, checkout, and post-call integration examples.

## Architecture decisions

- Live voice uses 16 kHz mono PCM input and 24 kHz mono PCM output over a WebSocket; audio is not written to disk or logged.
- Santa, Tooth Fairy, and Easter Bunny each use a fixed named voice plus a similar fallback; the default AI voice is never used.
- Transcript reports require a directly retrieved, paid $1.50 USD Stripe Checkout Session and can only be redeemed once.
- Stripe API and webhook credentials are fetched from the connected Replit Stripe integration, not stored in app secrets.
- SMTP uses Gmail by default; setting `PARENT_SMTP_HOST` and `PARENT_SMTP_PORT` enables another SMTP provider.

## Product

- `WS /api/chat/voice/live` — stream child audio and receive character audio/transcripts.
- `POST /api/payment/checkout` — create a fixed $1.50 USD Checkout Session.
- `POST /api/santa/process-session` — verify payment, analyze the transcript, and email the parent report.
- `POST /api/stripe/webhook` — verified Stripe event synchronization.

## User preferences

_Populate as you build — explicit user instructions worth remembering across sessions._

## Gotchas

_Populate as you build — sharp edges, "always run X before Y" rules._

## Pointers

- See the `pnpm-workspace` skill for workspace structure, TypeScript setup, and package details
