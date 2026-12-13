package com.gts.magicall.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gts.magicall.network.ApiConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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

private val client = OkHttpClient.Builder()
    .pingInterval(20, TimeUnit.SECONDS)
    .build()

class CharacterVoiceSession(
    private val onMicStateChanged: (Boolean) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onVoiceSelected: (String, String, Boolean) -> Unit,
    private val onCallEndedByAI: () -> Unit = {}
) {
    companion object {
        private const val TAG = "CharacterVoiceSession"
        private const val RMS_SPEECH_THRESHOLD = 200.0 // Highly sensitive for quiet or whispering children
        private const val SILENCE_THRESHOLD_MS = 2500L // 2.5 seconds pause allowance for hesitant or mumbling speech
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transcript = mutableListOf<String>()
    private val endOfAudioTurn = ByteArray(0)
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var closed = false
    @Volatile private var sessionReady = false
    @Volatile private var greetingPending = false
    private var socket: WebSocket? = null
    private var audioTrack: AudioTrack? = null
    private var reconnectAttempts = 0
    private val maxReconnectAttempts = 3

    private var currentWsUrl: String = ""
    private var currentCharacterId: String = "santa"
    private var currentChildName: String? = null
    private var currentChildDeeds: String? = null

    init {
        // Failproof Watchdog: Ensures microphone never stays locked if any server signal is missed
        scope.launch {
            while (!closed) {
                delay(5000L)
                if (sessionReady && !greetingPending && audioQueue.isEmpty()) {
                    val track = audioTrack
                    if (track == null || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        startListeningTurn()
                    }
                }
            }
        }
    }

    fun connect(characterId: String, childName: String?, childDeeds: String?) {
        require(
            characterId == "santa" ||
                characterId == "tooth_fairy" ||
                characterId == "easter_bunny" ||
                characterId == "police_officer",
        )
        currentCharacterId = characterId
        currentChildName = childName
        currentChildDeeds = childDeeds
        currentWsUrl = ApiConfig.getWebSocketUrl()

        val outputFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(24_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minOutputBuffer = AudioTrack.getMinBufferSize(
            24_000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minOutputBuffer > 0) { "AudioTrack is not supported on this device." }

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(outputFormat)
            .setBufferSizeInBytes(maxOf(minOutputBuffer, 24_000 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        scope.launch { drainAudioQueue() }
        startWebSocket()
    }

    private fun startWebSocket() {
        Log.i(TAG, "Connecting to WebSocket URL: $currentWsUrl for character: $currentCharacterId")
        val request = Request.Builder().url(currentWsUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket handshake reached HTTP 101 successfully for $currentWsUrl (Response code: ${response.code})")
                reconnectAttempts = 0
                val start = JSONObject()
                    .put("type", "start")
                    .put("characterId", currentCharacterId)
                currentChildName?.takeIf { it.isNotBlank() }?.let { start.put("childName", it) }
                currentChildDeeds?.takeIf { it.isNotBlank() }?.let { start.put("childDeeds", it) }
                webSocket.send(start.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "ready" -> {
                        sessionReady = true
                        greetingPending = message.optBoolean("greetingPending")
                        runOnMain {
                            onVoiceSelected(
                                message.optString("voiceName"),
                                message.optString("voiceTone"),
                                message.optBoolean("fallbackUsed"),
                            )
                        }
                        if (!greetingPending) startListeningTurn()
                    }
                    "transcript" -> {
                        val role = message.optString("role")
                        val textPart = message.optString("text").trim()
                        if (message.optBoolean("finished") && textPart.isNotEmpty()) {
                            val speaker = if (role.equals("child", ignoreCase = true)) {
                                "Child"
                            } else {
                                role.replace('_', ' ')
                            }
                            synchronized(transcript) {
                                transcript += "$speaker: $textPart"
                            }

                            // Check if Character said goodbye/farewell to automatically end call after delay
                            val lowerText = textPart.lowercase()
                            if (!role.equals("child", ignoreCase = true) &&
                                (lowerText.contains("goodbye") || lowerText.contains("bye") || (lowerText.contains("merry christmas") && textPart.length > 25))) {
                                scope.launch {
                                    delay(3000L) // let final audio play out fully
                                    runOnMain {
                                        onCallEndedByAI()
                                    }
                                }
                            }
                        }
                        if (textPart.isNotEmpty()) {
                            runOnMain { onTranscript(role, textPart) }
                        }
                    }
                    "turn_complete" -> audioQueue.put(endOfAudioTurn)
                    "greeting_complete" -> {
                        greetingPending = false
                        if (sessionReady) startListeningTurn()
                    }
                    "greeting_playback_wait" -> {
                        runOnMain {
                            onTranscript("error", "Wait until Santa's greeting has finished playing before recording.")
                        }
                    }
                    "interrupted" -> {
                        audioQueue.clear()
                        audioTrack?.pause()
                        audioTrack?.flush()
                        if (sessionReady && !greetingPending) {
                            startListeningTurn()
                        }
                    }
                    "live_session_closed" -> {
                        sessionReady = false
                        runOnMain {
                            onMicStateChanged(false)
                            onTranscript("error", "Live session closed.")
                        }
                    }
                    "error" -> {
                        val errMsg = message.optString("error")
                        runOnMain { onTranscript("error", errMsg) }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                audioQueue.put(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: -1
                Log.e(TAG, "WebSocket failure for $currentWsUrl. Code: $code, error: ${t.message}", t)
                if (reconnectAttempts < maxReconnectAttempts && !closed) {
                    reconnectAttempts++
                    Log.i(TAG, "Attempting automatic WebSocket reconnection ($reconnectAttempts/$maxReconnectAttempts)...")
                    runOnMain { onTranscript("system", "Reconnecting...") }
                    scope.launch {
                        delay(2000L)
                        if (!closed) {
                            startWebSocket()
                        }
                    }
                } else {
                    runOnMain {
                        onMicStateChanged(false)
                        onTranscript("error", "Connection error (HTTP $code): ${t.message ?: "Voice connection failed."}")
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closed. Code: $code, reason: $reason")
                sessionReady = false
                runOnMain { onMicStateChanged(false) }
            }
        })
    }

    fun finishCall() {
        closed = true
        sessionReady = false
        runOnMain { onMicStateChanged(false) }
        runCatching { socket?.send("""{"type":"end"}""") }
        runCatching { socket?.close(1000, "Call finished") }
        audioQueue.offer(endOfAudioTurn)
        audioTrack?.runCatching { stop() }
        audioTrack?.release()
        audioTrack = null
    }

    fun transcriptArray(): JSONArray = synchronized(transcript) { JSONArray(transcript) }

    private suspend fun drainAudioQueue() {
        while (!closed) {
            val chunk = audioQueue.take()
            if (chunk.isEmpty()) {
                if (closed) break
                val track = audioTrack ?: continue
                delay(150)
                track.pause()
                track.flush()
                if (greetingPending) {
                    runCatching { socket?.send("""{"type":"greeting_playback_complete"}""") }
                    greetingPending = false
                    if (sessionReady) startListeningTurn()
                } else if (sessionReady) {
                    startListeningTurn()
                }
                continue
            }
            val track = audioTrack ?: continue
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    private fun startListeningTurn() {
        if (!sessionReady || greetingPending || closed) return
        scope.launch {
            runOnMain { onMicStateChanged(true) }
            val result = runCatching { recordUntilSilence() }
            if (result.isFailure) {
                runOnMain { onMicStateChanged(false) }
                if (!closed && sessionReady && !greetingPending) {
                    delay(300)
                    startListeningTurn()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun recordUntilSilence() =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val activeSocket = socket ?: error("Voice connection is not ready.")
            val sampleRate = 16_000
            val minimum = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minimum > 0) { "AudioRecord is not supported on this device." }
            val samples = ShortArray(maxOf(minimum / 2, sampleRate / 10))
            
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                samples.size * 2,
            )

            var aec: AcousticEchoCanceler? = null
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(recorder.audioSessionId)
                aec?.enabled = true
            }

            var ns: NoiseSuppressor? = null
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(recorder.audioSessionId)
                ns?.enabled = true
            }

            var speechStarted = false
            var silenceStartedAt = 0L
            val startedAt = System.currentTimeMillis()
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED)
                recorder.startRecording()
                while (System.currentTimeMillis() - startedAt < 30_000 && !closed) {
                    val count = recorder.read(
                        samples,
                        0,
                        samples.size,
                        AudioRecord.READ_BLOCKING,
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
                    val sent = runCatching { activeSocket.send(ByteString.of(*bytes)) }.getOrDefault(false)
                    if (!sent) {
                        break
                    }
                    // Throttle slightly to prevent WebSocket buffer congestion
                    delay(15)

                    val rms = kotlin.math.sqrt(sumSquares / count)
                    val now = System.currentTimeMillis()
                    if (rms >= RMS_SPEECH_THRESHOLD) {
                        speechStarted = true
                        silenceStartedAt = 0L
                    } else if (speechStarted) {
                        if (silenceStartedAt == 0L) silenceStartedAt = now
                        if (now - silenceStartedAt >= SILENCE_THRESHOLD_MS) break
                    }
                }
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
                recorder.release()
            }
            runOnMain { onMicStateChanged(false) }
            runCatching { activeSocket.send("""{"type":"audio_end"}""") }
        }
}
