package com.gts.magicall.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val API_BASE_URL = "https://replit.app"

private val client = OkHttpClient.Builder()
    .pingInterval(20, TimeUnit.SECONDS)
    .build()

class CharacterVoiceSession(
    private val onMicStateChanged: (Boolean) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onVoiceSelected: (String, String, Boolean) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transcript = mutableListOf<JSONObject>()
    private val endOfAudioTurn = ByteArray(0)
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var closed = false
    @Volatile private var sessionReady = false
    private var socket: WebSocket? = null
    private var audioTrack: android.media.AudioTrack? = null

    fun connect(characterId: String, childName: String?, childDeeds: String?) {
        require(
            characterId == "santa" ||
                characterId == "tooth_fairy" ||
                characterId == "easter_bunny",
        )
        val wsUrl = API_BASE_URL
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/api/chat/voice/live"

        val outputFormat = android.media.AudioFormat.Builder()
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(24_000)
            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minOutputBuffer = android.media.AudioTrack.getMinBufferSize(
            24_000,
            android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minOutputBuffer > 0) { "AudioTrack is not supported on this device." }

        audioTrack = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(outputFormat)
            .setBufferSizeInBytes(maxOf(minOutputBuffer, 24_000 * 2))
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .build()

        scope.launch { drainAudioQueue() }

        val request = Request.Builder().url(wsUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val start = JSONObject()
                    .put("type", "start")
                    .put("characterId", characterId)
                childName?.takeIf { it.isNotBlank() }?.let { start.put("childName", it) }
                childDeeds?.takeIf { it.isNotBlank() }?.let { start.put("childDeeds", it) }
                webSocket.send(start.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "ready" -> {
                        sessionReady = true
                        onVoiceSelected(
                            message.optString("voiceName"),
                            message.optString("voiceTone"),
                            message.optBoolean("fallbackUsed"),
                        )
                        startListeningTurn()
                    }
                    "transcript" -> {
                        val role = message.optString("role")
                        val textPart = message.optString("text").trim()
                        if (message.optBoolean("finished") && textPart.isNotEmpty()) {
                            synchronized(transcript) {
                                transcript += JSONObject().put("role", role).put("text", textPart)
                            }
                        }
                        if (textPart.isNotEmpty()) onTranscript(role, textPart)
                    }
                    "turn_complete" -> audioQueue.put(endOfAudioTurn)
                    "error" -> onTranscript("error", message.optString("error"))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                audioQueue.put(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onMicStateChanged(false)
                onTranscript("error", t.message ?: "Voice connection failed.")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                sessionReady = false
                onMicStateChanged(false)
            }
        })
    }

    fun finishCall() {
        closed = true
        sessionReady = false
        onMicStateChanged(false)
        socket?.send("""{"type":"end"}""")
        socket?.close(1000, "Call finished")
        audioQueue.offer(endOfAudioTurn)
        audioTrack?.runCatching { stop() }
        audioTrack?.release()
        audioTrack = null
    }

    fun transcriptArray(): JSONArray = synchronized(transcript) { JSONArray(transcript) }

    private suspend fun drainAudioQueue() {
        var turnFramesWritten = 0L
        while (!closed) {
            val chunk = audioQueue.take()
            if (chunk.isEmpty()) {
                if (closed) break
                val track = audioTrack ?: continue
                while (track.playbackHeadPosition.toLong() < turnFramesWritten) {
                    kotlinx.coroutines.delay(10)
                }
                track.pause()
                track.flush()
                turnFramesWritten = 0L
                if (sessionReady) startListeningTurn()
                continue
            }
            val track = audioTrack ?: continue
            if (track.playState != android.media.AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            val written = track.write(chunk, 0, chunk.size, android.media.AudioTrack.WRITE_BLOCKING)
            if (written > 0) turnFramesWritten += written / 2
        }
    }

    private fun startListeningTurn() {
        if (!sessionReady) return
        scope.launch {
            onMicStateChanged(true)
            runCatching { recordUntilSilence() }
                .onFailure {
                    onMicStateChanged(false)
                    onTranscript("error", it.message ?: "Could not record audio.")
                }
        }
    }

    private suspend fun recordUntilSilence() =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val activeSocket = socket ?: error("Voice connection is not ready.")
            val sampleRate = 16_000
            val minimum = android.media.AudioRecord.getMinBufferSize(
                sampleRate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minimum > 0) { "AudioRecord is not supported on this device." }
            val samples = ShortArray(maxOf(minimum / 2, sampleRate / 10))
            val recorder = android.media.AudioRecord(
                android.media.MediaRecorder.AudioSource.MIC,
                sampleRate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
                samples.size * 2,
            )
            var speechStarted = false
            var silenceStartedAt = 0L
            val startedAt = System.currentTimeMillis()
            try {
                check(recorder.state == android.media.AudioRecord.STATE_INITIALIZED)
                recorder.startRecording()
                while (System.currentTimeMillis() - startedAt < 20_000) {
                    val count = recorder.read(
                        samples,
                        0,
                        samples.size,
                        android.media.AudioRecord.READ_BLOCKING,
                    )
                    if (count <= 0) continue
                    val bytes = ByteArray(count * 2)
                    var sumSquares = 0.0
                    for (i in 0 until count) {
                        val value = samples[i].toInt()
                        sumSquares += value.toDouble() * value
                        bytes[i * 2] = (value and 0xff).toByte()
                        bytes[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
                    }
                    check(activeSocket.send(ByteString.of(*bytes))) {
                        "Voice connection was closed."
                    }
                    val rms = kotlin.math.sqrt(sumSquares / count)
                    val now = System.currentTimeMillis()
                    if (rms >= 1_200.0) {
                        speechStarted = true
                        silenceStartedAt = 0L
                    } else if (speechStarted) {
                        if (silenceStartedAt == 0L) silenceStartedAt = now
                        if (now - silenceStartedAt >= 1_200) break
                    }
                }
            } finally {
                if (recorder.recordingState == android.media.AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
                recorder.release()
            }
            check(speechStarted) { "No speech was detected. Please try again." }
            onMicStateChanged(false)
            check(activeSocket.send("""{"type":"audio_end"}""")) {
                "Voice connection was closed."
            }
        }
}
