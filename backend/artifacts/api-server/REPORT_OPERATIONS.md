# Paid report operations

The API provides an operator-only health summary for retryable, processing, and email-sending reports. It returns aggregate counts and ages plus a bounded list of Checkout Session IDs for per-session checks. It never returns parent email, child name, or transcript content.

## Configure operator access

Add `REPORT_OPS_TOKEN` as a Replit Secret. Use a randomly generated token with at least 32 characters; do not commit it, put it in a URL, or include it in logs. The health endpoint fails closed with HTTP `503` until the secret is configured.

Send the token only over HTTPS in the `Authorization` header:

```sh
curl -H "Authorization: Bearer $REPORT_OPS_TOKEN" \
  "$API_BASE_URL/api/santa/ops/report-health"
```

Missing or invalid authorization returns HTTP `401`. Responses use `Cache-Control: no-store`.

## Health summary

`GET /api/santa/ops/report-health` returns:

```json
{
  "checkedAt": "2026-10-25T12:00:00.000Z",
  "counts": {
    "retryable": 1,
    "processing": 0,
    "sending": 0
  },
  "oldestAgeSeconds": {
    "retryable": 420,
    "processing": null,
    "sending": null
  },
  "totalCount": 1,
  "truncated": false,
  "sessions": [
    {
      "checkoutSessionId": "cs_test_...",
      "status": "retryable",
      "ageSeconds": 420,
      "statusCheck": {
        "method": "POST",
        "path": "/api/santa/report-status"
      }
    }
  ]
}
```

The response includes at most 100 sessions; `counts` and `oldestAgeSeconds` cover the full set. Processing and sending ages use the processing start time. Retryable age uses the report record's creation time as a measure of how long the paid report has remained outstanding.

## Check one report

Use the returned `checkoutSessionId` and the same operator token to query the existing per-session status endpoint:

```sh
curl -X POST "$API_BASE_URL/api/santa/report-status" \
  -H "Authorization: Bearer $REPORT_OPS_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"checkoutSessionId":"cs_test_..."}'
```

The operator token authorizes lookup without a parent email. The API still verifies the Checkout Session with Stripe and only returns its processing status and dispatch ID. Do not call the report-processing endpoint for `sending` or ambiguous `failed` records; SMTP cannot share a transaction with the database, so an uncertain delivery must not be retried automatically.
