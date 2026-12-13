package com.gts.magicall.network

import android.content.Context
import org.json.JSONArray

data class PendingReport(
    val sessionId: String,
    val parentEmail: String,
    val childName: String,
    val childAge: Int,
    val transcriptsJson: String
) {
    fun toJSONArray(): JSONArray = JSONArray(transcriptsJson)
}

object ReportRecoveryManager {
    private const val PREF_NAME = "magi_call_report_recovery"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_PARENT_EMAIL = "parent_email"
    private const val KEY_CHILD_NAME = "child_name"
    private const val KEY_CHILD_AGE = "child_age"
    private const val KEY_TRANSCRIPTS = "transcripts"

    fun savePendingReport(
        context: Context,
        sessionId: String,
        parentEmail: String,
        childName: String,
        childAge: Int,
        transcripts: JSONArray
    ) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_SESSION_ID, sessionId)
            .putString(KEY_PARENT_EMAIL, parentEmail)
            .putString(KEY_CHILD_NAME, childName)
            .putInt(KEY_CHILD_AGE, childAge)
            .putString(KEY_TRANSCRIPTS, transcripts.toString())
            .apply()
    }

    fun getPendingReport(context: Context): PendingReport? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val sessionId = prefs.getString(KEY_SESSION_ID, null) ?: return null
        val email = prefs.getString(KEY_PARENT_EMAIL, "") ?: ""
        val name = prefs.getString(KEY_CHILD_NAME, "") ?: ""
        val age = prefs.getInt(KEY_CHILD_AGE, 5)
        val transcripts = prefs.getString(KEY_TRANSCRIPTS, "[]") ?: "[]"
        return PendingReport(sessionId, email, name, age, transcripts)
    }

    fun clearPendingReport(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
    }
}
