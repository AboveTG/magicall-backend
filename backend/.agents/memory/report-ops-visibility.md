---
name: Report operations visibility
description: Authentication and privacy boundary for paid-report operational diagnostics.
---

Require a dedicated `REPORT_OPS_TOKEN` bearer token for aggregate report-health diagnostics and operator access to per-session status. Never reuse `SESSION_SECRET`. Operator responses may contain status, age, and Checkout Session IDs, but must not expose parent email, child name, or transcript content.

**Why:** Operators need to find delayed paid reports without creating a public endpoint or exposing family data.

**How to apply:** Keep health summaries behind the dedicated secret, redact authorization headers, and preserve Stripe payment verification when an operator requests a session status.
