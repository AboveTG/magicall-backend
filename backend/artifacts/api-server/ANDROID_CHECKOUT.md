# Android handoff: paid parent report

This guide describes the current API contract for opening Stripe-hosted Checkout from MagiCall and submitting the post-call transcript after payment.

## Current environment limitation

The API currently creates **test-mode Checkout Sessions only**. Development requires a Stripe test secret key, and the Checkout route rejects live sessions. Do not use this guide as a production go-live checklist; live-mode support must be enabled and verified separately.

Set `API_BASE_URL` to the HTTPS origin of the API server for the environment. Do not hardcode a development URL in the Android app.

## 1. Create the Checkout Session

Call `POST {API_BASE_URL}/api/payment/checkout` with JSON:

```json
{
  "parentEmail": "parent@example.com"
}
```

`parentEmail` is required and must be a valid email address. The server creates a one-time **$1.50 USD** Checkout Session and returns HTTP `201`:

```json
{
  "checkoutUrl": "https://checkout.stripe.com/...",
  "checkoutSessionId": "cs_test_...",
  "livemode": false,
  "amount": 150,
  "currency": "usd"
}
```

`amount` is in cents. Open `checkoutUrl` in an Android Custom Tab or the system browser. Do not collect or send card details through the MagiCall API.

If Checkout creation fails, the API returns a generic `502` response. Do not treat a client-side redirect or a received URL as proof of payment.

## 2. Handle the Checkout return

Stripe redirects to `{API_BASE_URL}/api/payment/return?session_id={CHECKOUT_SESSION_ID}`. The API retrieves the session from Stripe and checks that it is a paid, one-time $1.50 USD report purchase.

- If `PARENT_APP_RETURN_URL` is configured, the API redirects to that app callback and adds `checkoutSessionId` as a query parameter.
- Otherwise, the API returns JSON:

```json
{
  "status": "paid",
  "checkoutSessionId": "cs_test_..."
}
```

The Android client may use the returned session ID to continue, but it must not make its own payment decision from the redirect. The report endpoint independently verifies the Checkout Session with Stripe.

## 3. Submit the post-call report

After the call ends and payment is complete, call `POST {API_BASE_URL}/api/santa/process-session` with the session ID, the same parent email, the child’s name, and the full transcript array:

```json
{
  "checkoutSessionId": "cs_test_...",
  "parent_email": "parent@example.com",
  "child_name": "Alex",
  "child_age": 8,
  "transcripts": [
    "Santa: What kind thing did you do today?",
    "Child: I helped clean up after dinner.",
    "Santa: What are you excited about?",
    "Child: I would love a blue bicycle."
  ]
}
```

`child_age` is optional and must be an integer from 1 to 18 when supplied. `transcripts` must be a non-empty array of strings. The server verifies the session is paid, is the correct $1.50 USD report checkout, and has an email matching `parent_email` before calling Gemini or sending email.

On success, the API returns HTTP `200`:

```json
{
  "status": "processed",
  "dispatchId": "NP-...",
  "checkoutSessionId": "cs_test_..."
}
```

The parent receives an HTML certificate in the email body and the wishlist report as `SECRET_NORTH_POLE_WISHLIST.txt`.

## 4. Check status and recover from Gemini outages

To check a paid report without resending the transcript, call `POST {API_BASE_URL}/api/santa/report-status`:

```json
{
  "checkoutSessionId": "cs_test_...",
  "parent_email": "parent@example.com"
}
```

The server verifies the paid Checkout Session and matching email, then returns a status without returning or logging the transcript or email address. Example:

```json
{
  "checkoutSessionId": "cs_test_...",
  "status": "retryable",
  "retryable": true,
  "canProcess": true,
  "retryAfterSeconds": 15
}
```

Possible statuses are `not_started`, `processing`, `sending`, `retryable`, `failed`, and `completed`. A completed response also includes the original `dispatchId`.

Gemini `429` and `503` errors receive up to three attempts in one request, with 1-second and 2-second backoff delays. If all attempts fail, `POST /api/santa/process-session` returns HTTP `503`, `status: "retryable"`, and a `Retry-After: 15` header. Wait at least 15 seconds, then submit the same paid Checkout Session and transcript again; do not create another Checkout Session. The persisted `retryable` state survives a server restart.

### Android client flow

Keep the original `checkoutSessionId`, parent email, child details, and transcript available until the report reaches `completed`. After payment, call `report-status` first and map the result to a parent-facing state:

| API status | Parent-facing state | Client action |
| --- | --- | --- |
| `not_started` | Report ready to start | Submit the report once with the saved session ID and transcript. |
| `processing` or `sending` | Report is processing | Show progress; do not submit again. |
| `retryable` | Temporary delay; report can be retried | Show a retry countdown using `retryAfterSeconds`; retry only after the delay and a fresh status check still says `retryable`. |
| `completed` | Report sent | Show confirmation. The response includes the original `dispatchId`. |
| `failed` | Report needs help | Show a non-retry message or support path. Do not automatically resubmit. |

Do not use `canProcess` as a retry signal: it is also true for `not_started`. Use the explicit `retryable` value/status for retries. The following Kotlin example uses OkHttp, `org.json`, and coroutines; connect the returned states to the app’s UI:

```kotlin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private val reportHttpClient = OkHttpClient()
private val reportJsonType = "application/json; charset=utf-8".toMediaType()

data class PaidReportInput(
    val checkoutSessionId: String,
    val parentEmail: String,
    val childName: String,
    val childAge: Int?,
    val transcripts: List<String>,
)

sealed interface PaidReportState {
    data object Ready : PaidReportState
    data object Processing : PaidReportState
    data class Retryable(val retryAfterSeconds: Int) : PaidReportState
    data class Completed(val dispatchId: String) : PaidReportState
    data object Failed : PaidReportState
}

private suspend fun postReportJson(path: String, payload: JSONObject): Pair<Int, JSONObject> =
    withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$API_BASE_URL$path")
            .post(payload.toString().toRequestBody(reportJsonType))
            .build()

        reportHttpClient.newCall(request).execute().use { response ->
            val body = JSONObject(response.body?.string().orEmpty().ifBlank { "{}" })
            response.code to body
        }
    }

/** Refresh this when the report screen opens or the parent asks for an update. */
suspend fun checkPaidReport(input: PaidReportInput): PaidReportState {
    val (httpCode, body) = postReportJson(
        "/api/santa/report-status",
        JSONObject()
            .put("checkoutSessionId", input.checkoutSessionId)
            .put("parent_email", input.parentEmail),
    )
    check(httpCode in 200..299) {
        body.optString("error", "Report status could not be checked.")
    }

    return when (body.optString("status")) {
        "not_started" -> PaidReportState.Ready
        "processing", "sending" -> PaidReportState.Processing
        "retryable" -> {
            val retryAfterSeconds = body.optInt("retryAfterSeconds", -1)
            check(retryAfterSeconds >= 0) {
                "The retryable status response did not include a valid retry delay."
            }
            PaidReportState.Retryable(retryAfterSeconds)
        }
        "completed" -> PaidReportState.Completed(body.optString("dispatchId"))
        "failed" -> PaidReportState.Failed
        else -> error("The report status response was not recognized.")
    }
}

/**
 * Call after payment and when the parent chooses to retry.
 * A retry waits for the API-provided delay, checks status again, and only submits
 * if the API still reports retryable. A new Checkout Session is never created here.
 */
suspend fun resumePaidReport(input: PaidReportInput): PaidReportState {
    var state = checkPaidReport(input)
    if (state is PaidReportState.Retryable) {
        delay(state.retryAfterSeconds * 1_000L)
        state = checkPaidReport(input)
        if (state !is PaidReportState.Retryable) return state
    } else if (state !is PaidReportState.Ready) {
        return state
    }

    val payload = JSONObject()
        .put("checkoutSessionId", input.checkoutSessionId)
        .put("parent_email", input.parentEmail)
        .put("child_name", input.childName)
        .put("transcripts", org.json.JSONArray(input.transcripts))
    input.childAge?.let { payload.put("child_age", it) }

    val (httpCode, body) = postReportJson("/api/santa/process-session", payload)
    if (httpCode in 200..299 && body.optString("status") == "processed") {
        return PaidReportState.Completed(body.optString("dispatchId"))
    }

    // A response may be lost after the server has advanced the report. Ask the
    // status endpoint before showing an error or allowing another retry.
    return checkPaidReport(input)
}
```

Render `Processing` as “Your report is being prepared,” `Retryable` as “We hit a temporary delay; retrying in N seconds,” `Completed` as “Your report has been sent,” and `Failed` as “We couldn’t complete this report; contact support.” When the parent starts a retry, disable duplicate taps while `resumePaidReport` waits for the API-provided delay and performs a fresh status check before resubmitting.
Refresh with `checkPaidReport` when the report screen opens, returns to the foreground, or the parent asks for an update so a `Processing` state can become `Completed` without resubmitting the report.

### Important payment and retry rules

- `is_testing_mode` does **not** bypass payment verification. The server ignores it; a successfully paid Checkout Session is always required.
- Never call the report endpoint before Checkout is paid. Unpaid sessions are rejected with HTTP `402`.
- Use the parent email from the paid Checkout Session. A mismatch is rejected with HTTP `403`.
- A successful redirect alone is not proof of payment; rely on the server response.
- A repeated request after `completed` returns the original dispatch ID without sending another email.
- Only automatically retry when status is `retryable`. If status is `sending` or `failed`, do not blindly resubmit: email delivery may be ambiguous and could duplicate the report.
- Keep the original Checkout Session ID for every status lookup and report submission; do not create another checkout to recover a report.

## Sandbox card

In Stripe test mode, use:

- Card number: `4242 4242 4242 4242`
- Expiration: any future date
- CVC: any three digits
- Postal code: any valid test postal code

Test-mode payments do not move real money. See [Stripe testing](https://docs.stripe.com/testing) for additional test cards and scenarios.
