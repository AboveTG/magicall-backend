---
name: MagiCall Stripe checkout
description: The durable Stripe integration choice and approved tax classification for the paid parent report.
---

MagiCall uses the direct Stripe API with Stripe-hosted Checkout; the user chose to remove Stripe Sync rather than add its database requirement. The one-time $1.50 parent report uses Stripe product tax code `txcd_10701411` (Electronically Delivered Information Services - Personal Use), selected by the user after confirming the report is delivered digitally.

Sandbox report checkout must use a dedicated `STRIPE_TEST_SECRET_KEY`; never use `STRIPE_SECRET_KEY` for a test-mode session because the user identified it as the main key. Fail closed when the test key is missing or is not a test-mode key.

**Why:** Stripe Sync required a database setup the user did not want, and the selected code describes the report product rather than the unrelated downloaded-image category.

**How to apply:** Keep the direct Checkout flow and the approved report tax code. Use the dedicated test key for sandbox report flows; ask before changing the payment architecture or reclassifying the report.
