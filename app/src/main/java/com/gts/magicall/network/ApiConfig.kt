package com.gts.magicall.network

import android.content.Context

object ApiConfig {
    // Default to local emulator backend http://10.0.2.2:3000 for out-of-the-box zero-config testing
    var API_BASE_URL: String = "http://10.0.2.2:3000"

    fun getWebSocketUrl(): String {
        return API_BASE_URL
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/api/chat/voice/live"
    }

    fun loadFromPrefs(context: Context) {
        val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
        API_BASE_URL = prefs.getString("server_origin", "http://10.0.2.2:3000") ?: "http://10.0.2.2:3000"
    }
}
