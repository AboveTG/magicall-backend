---
name: Paid report idempotency
description: Retry-safety constraints for sending paid reports through SMTP.
---

Keep the Checkout Session ledger as the authority for paid-report retries. Give transient Gemini 429/503 failures a bounded retry before returning a durable retryable state; the same verified Checkout Session can then resume without another payment. Commit a durable `sending` state before calling SMTP; if the process stops during delivery or the SMTP outcome is ambiguous, leave that session blocked rather than risk sending the same report twice. Store the dispatch ID on completion so repeated successful requests return the original result.

For email recovery, persist the dispatch ID before SMTP starts. Automatically retry only explicit SMTP rejection; uncertain outcomes stay blocked until an authorized operator confirms delivery or non-delivery after the send has gone stale. Keep the same dispatch ID when a confirmed non-delivery is retried.

Before email dispatch, validate every wishlist and behavior-note quote against child-attributed transcript text. Keep malformed or unsupported generated content in the pre-email retry path; never create a dispatch ID or start SMTP until the report passes validation.

**Why:** PostgreSQL and SMTP cannot participate in one atomic transaction. If the server stops after an SMTP server accepts a message but before the database records completion, the delivery outcome is ambiguous; retrying may duplicate the email. In contrast, invalid report content can be safely regenerated before delivery, but sending it cannot be undone.

**How to apply:** Preserve this preference for at-most-once report delivery when changing the paid-report route or mail provider. Retry transient model or content-validation failures only before the SMTP stage. Add reconciliation or provider-side idempotency before attempting automatic recovery of ambiguous `sending` records.
