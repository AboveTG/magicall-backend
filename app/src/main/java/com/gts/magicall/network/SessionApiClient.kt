package com.gts.magicall.network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private val JSON_TYPE = "application/json; charset=utf-8"

data class Checkout(val url: String, val sessionId: String)

data class ReportStatusResult(
    val status: String,
    val retryAfterMs: Long = 0,
    val dispatchId: String? = null,
    val error: String? = null
)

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

object SessionApiClient {
    private const val TAG = "SessionApiClient"

    private val reportHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun parseJsonObjectSafe(responseString: String?): JSONObject {
        if (responseString.isNullOrBlank()) return JSONObject()
        val trimmed = responseString.trim()
        if (trimmed.startsWith("<", true) || trimmed.startsWith("<!DOCTYPE", true)) {
            Log.e(TAG, "Received HTML response instead of JSON: $trimmed")
            return JSONObject()
        }
        return try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse JSON response: $trimmed", e)
            JSONObject()
        }
    }

    private suspend fun postReportJson(path: String, payload: JSONObject): Pair<Int, JSONObject> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${ApiConfig.API_BASE_URL}$path")
                .post(payload.toString().toRequestBody(JSON_TYPE.toMediaType()))
                .build()
            try {
                reportHttpClient.newCall(request).execute().use { response ->
                    val body = parseJsonObjectSafe(response.body?.string())
                    response.code to body
                }
            } catch (e: IOException) {
                Log.e(TAG, "Network exception at $path", e)
                502 to JSONObject().put("error", e.localizedMessage ?: "Network error")
            }
        }

    suspend fun checkHealth(): Boolean =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${ApiConfig.API_BASE_URL}/api/healthz")
                .get()
                .build()
            try {
                reportHttpClient.newCall(request).execute().use { response ->
                    val body = parseJsonObjectSafe(response.body?.string())
                    response.isSuccessful && body.optString("status") == "ok"
                }
            } catch (e: IOException) {
                false
            }
        }

    suspend fun createReportCheckout(parentEmail: String): Checkout =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("parentEmail", parentEmail)
                .toString().toRequestBody(JSON_TYPE.toMediaType())
            val request = Request.Builder()
                .url("${ApiConfig.API_BASE_URL}/api/payment/checkout")
                .post(body)
                .build()
            reportHttpClient.newCall(request).execute().use { response ->
                val json = parseJsonObjectSafe(response.body?.string())
                if (!response.isSuccessful) {
                    throw IllegalStateException(json.optString("error", "Checkout failed."))
                }
                Checkout(
                    url = json.getString("checkoutUrl"),
                    sessionId = json.getString("checkoutSessionId"),
                )
            }
        }

    suspend fun checkPaidReport(input: PaidReportInput): PaidReportState {
        val (httpCode, body) = postReportJson(
            "/api/santa/report-status",
            JSONObject()
                .put("checkoutSessionId", input.checkoutSessionId)
                .put("parent_email", input.parentEmail),
        )
        if (httpCode !in 200..299) {
            return PaidReportState.Failed
        }
        return when (body.optString("status")) {
            "not_started" -> PaidReportState.Ready
            "processing", "sending" -> PaidReportState.Processing
            "retryable" -> {
                val retryAfterSeconds = body.optInt("retryAfterSeconds", 15)
                PaidReportState.Retryable(maxOf(retryAfterSeconds, 0))
            }
            "completed" -> PaidReportState.Completed(body.optString("dispatchId", "unknown_dispatch"))
            "failed" -> PaidReportState.Failed
            else -> PaidReportState.Failed
        }
    }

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
            .put("transcripts", JSONArray(input.transcripts))
        input.childAge?.let { payload.put("child_age", it) }

        val (httpCode, body) = postReportJson("/api/santa/process-session", payload)
        if (httpCode in 200..299 && body.optString("status") == "processed") {
            return PaidReportState.Completed(body.optString("dispatchId", "unknown_dispatch"))
        }
        return checkPaidReport(input)
    }

    suspend fun submitPostCallReport(
        parentEmail: String,
        childName: String,
        childAge: Int?,
        checkoutSessionId: String,
        transcripts: JSONArray,
    ): String = withContext(Dispatchers.IO) {
        val list = mutableListOf<String>()
        for (i in 0 until transcripts.length()) {
            val item = transcripts.opt(i)
            if (item != null) list.add(item.toString())
        }
        val payload = JSONObject()
            .put("parentEmail", parentEmail)
            .put("childName", childName)
            .put("checkoutSessionId", checkoutSessionId)
            .put("transcripts", JSONArray(list))
        childAge?.let { payload.put("childAge", it) }

        val request = Request.Builder()
            .url("${ApiConfig.API_BASE_URL}/api/santa/process-session")
            .post(payload.toString().toRequestBody(JSON_TYPE.toMediaType()))
            .build()
        reportHttpClient.newCall(request).execute().use { response ->
            val json = parseJsonObjectSafe(response.body?.string())
            if (!response.isSuccessful) {
                throw IllegalStateException(json.optString("error", "The parent report failed."))
            }
            json.getString("dispatchId")
        }
    }

    // Explicit non-recursive testing method for MainActivity testing mode bypass
    suspend fun submitTestingReport(
        parentEmail: String,
        childName: String,
        childAge: Int,
        checkoutSessionId: String,
        transcripts: JSONArray,
        isTestingMode: Boolean = true
    ): String? {
        return try {
            submitPostCallReport(parentEmail, childName, childAge, checkoutSessionId, transcripts)
        } catch (e: Exception) {
            null
        }
    }

    suspend fun checkReportStatus(sessionId: String, parentEmail: String): ReportStatusResult? {
        val input = PaidReportInput(sessionId, parentEmail, "", null, emptyList())
        val state = checkPaidReport(input)
        return when (state) {
            is PaidReportState.Ready -> ReportStatusResult("not_started", 0, null, null)
            is PaidReportState.Processing -> ReportStatusResult("processing", 0, null, null)
            is PaidReportState.Retryable -> ReportStatusResult("retryable", state.retryAfterSeconds * 1000L, null, null)
            is PaidReportState.Completed -> ReportStatusResult("completed", 0, state.dispatchId, null)
            is PaidReportState.Failed -> ReportStatusResult("failed", 0, null, "Failed")
        }
    }

    // Operator Operations Support
    suspend fun getReportHealth(opsToken: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${ApiConfig.API_BASE_URL}/api/santa/ops/report-health")
                .header("Authorization", "Bearer $opsToken")
                .get()
                .build()
            try {
                reportHttpClient.newCall(request).execute().use { response ->
                    val body = parseJsonObjectSafe(response.body?.string())
                    if (response.isSuccessful) body else null
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error fetching report health", e)
                null
            }
        }

    suspend fun checkReportStatusAsOperator(opsToken: String, sessionId: String): ReportStatusResult? =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().put("checkoutSessionId", sessionId)
            val request = Request.Builder()
                .url("${ApiConfig.API_BASE_URL}/api/santa/report-status")
                .header("Authorization", "Bearer $opsToken")
                .post(payload.toString().toRequestBody(JSON_TYPE.toMediaType()))
                .build()
            try {
                reportHttpClient.newCall(request).execute().use { response ->
                    val body = parseJsonObjectSafe(response.body?.string())
                    if (!response.isSuccessful) {
                        return@withContext ReportStatusResult(status = "failed", error = body.optString("error", "Operator check failed"))
                    }
                    ReportStatusResult(
                        status = body.optString("status", "unknown"),
                        retryAfterMs = body.optLong("retryAfterSeconds", 15L) * 1000L,
                        dispatchId = body.optString("dispatchId", "unknown_dispatch")
                    )
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error checking report status as operator", e)
                null
            }
        }
}
