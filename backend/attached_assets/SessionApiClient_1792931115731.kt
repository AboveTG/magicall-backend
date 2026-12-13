package com.gts.magicall.network

import android.util.Log
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val API_BASE_URL = "https://replit.app"
private const val JSON_TYPE = "application/json; charset=utf-8"

data class Checkout(val url: String, val sessionId: String)

sealed class PaidReportState {
    object Checking : PaidReportState()
    object Submitting : PaidReportState()
    object Ready : PaidReportState()
    object Processing : PaidReportState()
    object Sending : PaidReportState()
    data class Retryable(val retryAfterSeconds: Int) : PaidReportState()
    data class Completed(val dispatchId: String) : PaidReportState()
    object Failed : PaidReportState()
    data class Problem(val message: String) : PaidReportState()
}

object SessionApiClient {
    private const val TAG = "SessionApiClient"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun createReportCheckout(parentEmail: String): Checkout? {
        val body = JSONObject().put("parentEmail", parentEmail)
            .toString().toRequestBody(JSON_TYPE.toMediaType())
        val request = Request.Builder()
            .url("$API_BASE_URL/api/payment/checkout")
            .post(body)
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val json = JSONObject(response.body?.string().orEmpty())
                if (!response.isSuccessful) {
                    Log.e(TAG, "Checkout failed: ${json.optString("error", "Unknown error")}")
                    return null
                }
                Checkout(
                    url = json.getString("checkoutUrl"),
                    sessionId = json.getString("checkoutSessionId"),
                )
            }
        } catch (e: IOException) {
            Log.e(TAG, "Network exception during checkout creation", e)
            null
        }
    }

    fun submitPostCallReport(
        parentEmail: String,
        childName: String,
        childAge: Int,
        checkoutSessionId: String,
        transcripts: JSONArray,
        isTestingMode: Boolean = false
    ): String? {
        return when (
            val result = submitReport(
                parentEmail,
                childName,
                childAge,
                checkoutSessionId,
                transcripts,
                isTestingMode,
            )
        ) {
            is PaidReportState.Completed -> result.dispatchId
            else -> null
        }
    }

    /** Check the paid report using the original checkout ID and parent email. */
    fun checkPaidReport(checkoutSessionId: String, parentEmail: String): PaidReportState =
        try {
            val payload = JSONObject()
                .put("checkoutSessionId", checkoutSessionId)
                .put("parent_email", parentEmail)
            val (httpCode, body) = postJson("/api/santa/report-status", payload)
            parseStatus(httpCode, body)
        } catch (e: Exception) {
            Log.e(TAG, "Could not check paid report status", e)
            PaidReportState.Problem("Report status could not be checked. Please try again.")
        }

    /**
     * Start only a report that the API still says has not started. This protects
     * against duplicate taps and a status change while the screen is open.
     */
    fun startPaidReport(
        parentEmail: String,
        childName: String,
        childAge: Int,
        checkoutSessionId: String,
        transcripts: JSONArray,
    ): PaidReportState {
        val state = checkPaidReport(checkoutSessionId, parentEmail)
        if (state !is PaidReportState.Ready) return state
        return submitReport(parentEmail, childName, childAge, checkoutSessionId, transcripts)
    }

    /**
     * Recheck status immediately before retrying. The UI waits the delay returned
     * by the API before enabling this action; no new checkout is created.
     */
    fun retryPaidReport(
        parentEmail: String,
        childName: String,
        childAge: Int,
        checkoutSessionId: String,
        transcripts: JSONArray,
    ): PaidReportState {
        val state = checkPaidReport(checkoutSessionId, parentEmail)
        if (state !is PaidReportState.Retryable) return state
        return submitReport(parentEmail, childName, childAge, checkoutSessionId, transcripts)
    }

    private fun submitReport(
        parentEmail: String,
        childName: String,
        childAge: Int,
        checkoutSessionId: String,
        transcripts: JSONArray,
        isTestingMode: Boolean = false,
    ): PaidReportState {
        val payload = JSONObject()
            .put("checkoutSessionId", checkoutSessionId)
            .put("parent_email", parentEmail)
            .put("child_name", childName)
            .put("child_age", childAge)
            .put("transcripts", transcriptStrings(transcripts))
            // The API intentionally does not let this flag bypass payment verification.
            .put("is_testing_mode", isTestingMode)

        return try {
            val (httpCode, body) = postJson("/api/santa/process-session", payload)
            if (httpCode in 200..299 && body.optString("status") == "processed") {
                PaidReportState.Completed(body.optString("dispatchId"))
            } else if (body.optString("status") == "retryable") {
                parseStatus(httpCode, body)
            } else {
                // A request can lose its response after the server advanced its state.
                checkPaidReport(checkoutSessionId, parentEmail)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not submit paid report", e)
            // Resolve ambiguous outcomes before displaying an error or allowing retry.
            checkPaidReport(checkoutSessionId, parentEmail)
        }
    }

    private fun postJson(path: String, payload: JSONObject): Pair<Int, JSONObject> {
        val request = Request.Builder()
            .url("$API_BASE_URL$path")
            .post(payload.toString().toRequestBody(JSON_TYPE.toMediaType()))
            .build()
        return httpClient.newCall(request).execute().use { response ->
            val body = JSONObject(response.body?.string().orEmpty().ifBlank { "{}" })
            response.code to body
        }
    }

    private fun parseStatus(httpCode: Int, body: JSONObject): PaidReportState {
        if (httpCode !in 200..299 && body.optString("status") != "retryable") {
            return PaidReportState.Problem(
                body.optString("error", "Report status could not be checked."),
            )
        }
        return when (body.optString("status")) {
            "not_started" -> PaidReportState.Ready
            "processing" -> PaidReportState.Processing
            "sending" -> PaidReportState.Sending
            "retryable" -> {
                val retryAfterSeconds = body.optInt("retryAfterSeconds", -1)
                if (retryAfterSeconds < 0) {
                    PaidReportState.Problem("The server did not provide a valid retry delay.")
                } else {
                    PaidReportState.Retryable(retryAfterSeconds)
                }
            }
            "completed" -> PaidReportState.Completed(body.optString("dispatchId"))
            "failed" -> PaidReportState.Failed
            else -> PaidReportState.Problem("The report status response was not recognized.")
        }
    }

    private fun transcriptStrings(transcripts: JSONArray): JSONArray {
        val normalized = JSONArray()
        for (index in 0 until transcripts.length()) {
            when (val item = transcripts.opt(index)) {
                is JSONObject -> {
                    val text = item.optString("text").trim()
                    val role = item.optString("role").trim()
                    if (text.isNotEmpty()) {
                        normalized.put(if (role.isNotEmpty()) "$role: $text" else text)
                    }
                }
                is String -> item.trim().takeIf { it.isNotEmpty() }?.let(normalized::put)
            }
        }
        return normalized
    }
}
