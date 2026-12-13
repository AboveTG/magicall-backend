package com.gts.magicall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gts.magicall.audio.CharacterVoiceSession
import com.gts.magicall.network.SessionApiClient
import com.gts.magicall.ui.theme.MagiCallTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

// Keep paid checkout and report recovery active by default.
val isTestingMode = false

sealed class AppScreen {
    object ParentGate : AppScreen()
    object CharacterSelection : AppScreen()
    data class ActiveCall(val characterName: String, val characterId: String) : AppScreen()
    data class TestingSuccess(val childName: String, val parentEmail: String, val dispatchId: String) : AppScreen()
    data class CheckoutWeb(val checkoutUrl: String, val sessionId: String, val childName: String, val parentEmail: String, val childAge: Int, val transcripts: JSONArray) : AppScreen()
}

class MainActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        requestPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.MODIFY_AUDIO_SETTINGS
            )
        )

        val prefs = getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
        val savedChildName = prefs.getString("child_name", "") ?: ""
        val initialScreen = if (savedChildName.isNotBlank()) AppScreen.CharacterSelection else AppScreen.ParentGate

        setContent {
            MagiCallTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MagiCallNavHost(initialScreen = initialScreen)
                }
            }
        }
    }
}

@Composable
fun MagiCallNavHost(initialScreen: AppScreen) {
    var currentScreen by remember { mutableStateOf(initialScreen) }
    val context = LocalContext.current

    when (val screen = currentScreen) {
        is AppScreen.ParentGate -> {
            ParentGateScreen(
                onSaved = { name, age, email ->
                    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
                    prefs.edit()
                        .putString("child_name", name)
                        .putString("child_age", age)
                        .putString("parent_email", email)
                        .apply()
                    currentScreen = AppScreen.CharacterSelection
                }
            )
        }
        is AppScreen.CharacterSelection -> {
            CharacterSelectionScreen(
                onCharacterSelected = { name, id ->
                    currentScreen = AppScreen.ActiveCall(name, id)
                }
            )
        }
        is AppScreen.ActiveCall -> {
            ActiveCallScreen(
                characterName = screen.characterName,
                characterId = screen.characterId,
                onCallEnded = { voiceSession ->
                    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
                    val childName = prefs.getString("child_name", "Child") ?: "Child"
                    val childAge = (prefs.getString("child_age", "5") ?: "5").toIntOrNull() ?: 5
                    val parentEmail = prefs.getString("parent_email", "idkmitchy@gmail.com") ?: "idkmitchy@gmail.com"
                    val transcripts = voiceSession.transcriptArray()

                    if (isTestingMode) {
                        CoroutineScope(Dispatchers.IO).launch {
                            val dispatchId = SessionApiClient.submitPostCallReport(
                                parentEmail = parentEmail,
                                childName = childName,
                                childAge = childAge,
                                checkoutSessionId = "test_session_id",
                                transcripts = transcripts,
                                isTestingMode = true
                            ) ?: "test_dispatch"
                            withContext(Dispatchers.Main) {
                                currentScreen = AppScreen.TestingSuccess(childName, parentEmail, dispatchId)
                            }
                        }
                    } else {
                        CoroutineScope(Dispatchers.IO).launch {
                            val checkout = SessionApiClient.createReportCheckout(parentEmail)
                            withContext(Dispatchers.Main) {
                                if (checkout != null) {
                                        context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
                                            .edit()
                                            .putString("active_paid_report_session_id", checkout.sessionId)
                                            .apply()
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(checkout.url))
                                    context.startActivity(intent)
                                    currentScreen = AppScreen.CheckoutWeb(
                                        checkoutUrl = checkout.url,
                                        sessionId = checkout.sessionId,
                                        childName = childName,
                                        parentEmail = parentEmail,
                                        childAge = childAge,
                                        transcripts = transcripts
                                    )
                                } else {
                                    Toast.makeText(context, "Failed to create checkout session.", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }
            )
        }
        is AppScreen.TestingSuccess -> {
            TestingSuccessScreen(
                childName = screen.childName,
                parentEmail = screen.parentEmail,
                dispatchId = screen.dispatchId,
                onFinished = {
                    currentScreen = AppScreen.CharacterSelection
                }
            )
        }
        is AppScreen.CheckoutWeb -> {
            CheckoutWebScreen(
                sessionId = screen.sessionId,
                childName = screen.childName,
                parentEmail = screen.parentEmail,
                childAge = screen.childAge,
                transcripts = screen.transcripts,
                onFinished = {
                    currentScreen = AppScreen.CharacterSelection
                }
            )
        }
    }
}

@Composable
fun ParentGateScreen(onSaved: (String, String, String) -> Unit) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)

    var childName by remember { mutableStateOf(prefs.getString("child_name", "") ?: "") }
    var childAge by remember { mutableStateOf(prefs.getString("child_age", "") ?: "") }
    var parentEmail by remember { mutableStateOf(prefs.getString("parent_email", "idkmitchy@gmail.com") ?: "idkmitchy@gmail.com") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF1B5E20), Color(0xFF0D3B12))
                )
            )
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "🔒 Parent Gate",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFC62828)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Please enter your child's details to personalize the magic call experience.",
                    fontSize = 14.sp,
                    color = Color.Gray,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(24.dp))

                OutlinedTextField(
                    value = childName,
                    onValueChange = { childName = it },
                    label = { Text("Child's Name") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = childAge,
                    onValueChange = { childAge = it },
                    label = { Text("Child's Age") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = parentEmail,
                    onValueChange = { parentEmail = it },
                    label = { Text("Parent's Email") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(32.dp))

                Button(
                    onClick = {
                        if (childName.isNotBlank() && parentEmail.isNotBlank()) {
                            onSaved(childName, childAge, parentEmail)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text(text = "Save & Continue", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun CharacterSelectionScreen(onCharacterSelected: (String, String) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF8E24AA), Color(0xFF4A148C))
                )
            )
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize()
        ) {
            Spacer(modifier = Modifier.height(48.dp))
            Text(
                text = "✨ Choose Your Magical Friend ✨",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Tap a character to start your live video call!",
                fontSize = 16.sp,
                color = Color(0xFFE1BEE7),
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(32.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                CharacterCard(
                    name = "Santa",
                    emoji = "🎅",
                    color = Color(0xFFEF5350),
                    onClick = { onCharacterSelected("Santa Claus", "santa") }
                )
                CharacterCard(
                    name = "Tooth Fairy",
                    emoji = "🧚",
                    color = Color(0xFFAB47BC),
                    onClick = { onCharacterSelected("Tooth Fairy", "tooth_fairy") }
                )
                CharacterCard(
                    name = "Easter Bunny",
                    emoji = "🐰",
                    color = Color(0xFF66BB6A),
                    onClick = { onCharacterSelected("Easter Bunny", "easter_bunny") }
                )
            }
        }
    }
}

@Composable
fun CharacterCard(name: String, emoji: String, color: Color, onClick: () -> Unit) {
    val infiniteTransition = rememberInfiniteTransition(label = "bounce")
    val scale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scale"
    )

    Card(
        modifier = Modifier
            .size(110.dp, 160.dp)
            .scale(scale)
            .clickable { onClick() },
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = color),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(text = emoji, fontSize = 40.sp)
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = name,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun ActiveCallScreen(
    characterName: String,
    characterId: String,
    onCallEnded: (CharacterVoiceSession) -> Unit
) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
    val childName = prefs.getString("child_name", "Emma") ?: "Emma"

    var isMicHot by remember { mutableStateOf(false) }
    var latestTranscript by remember { mutableStateOf("Connecting to $characterName...") }

    val voiceSession = remember {
        CharacterVoiceSession(
            onMicStateChanged = { micHot ->
                isMicHot = micHot
            },
            onTranscript = { role, text ->
                latestTranscript = "$role: $text"
            },
            onVoiceSelected = { voiceName, voiceTone, _ ->
                Toast.makeText(context, "Connected ($voiceName - $voiceTone)", Toast.LENGTH_SHORT).show()
            }
        )
    }

    DisposableEffect(Unit) {
        voiceSession.connect(characterId, childName, "Helpful and kind child")
        onDispose {
            voiceSession.finishCall()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF263238), Color(0xFF000000)))),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text(
                    text = when (characterId) {
                        "santa" -> "🎅"
                        "tooth_fairy" -> "🧚"
                        else -> "🐰"
                    },
                    fontSize = 100.sp
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "$characterName Live Call",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = latestTranscript,
                    color = Color.LightGray,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Selfie PiP
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(24.dp)
                .size(100.dp, 140.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.DarkGray),
            contentAlignment = Alignment.Center
        ) {
            Text(text = "🤳 Selfie", color = Color.White, fontSize = 12.sp)
        }

        // Bottom Controls & Mic Status Indicator
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .background(Color(0x99000000), RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    text = if (isMicHot) "🔴 Mic Hot (Speaking...)" else "🟢 Character Speaking / Listening...",
                    color = Color.White,
                    fontWeight = FontWeight.Medium
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = {
                    voiceSession.finishCall()
                    onCallEnded(voiceSession)
                },
                modifier = Modifier.size(80.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
            ) {
                Text(text = "📞", fontSize = 32.sp)
            }
        }
    }
}

@Composable
fun TestingSuccessScreen(
    childName: String,
    parentEmail: String,
    dispatchId: String,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        Toast.makeText(context, "🎉 Celebration! Email & Wishlist Sent Successfully! (Dispatch: $dispatchId)", Toast.LENGTH_LONG).show()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xDD000000)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .wrapContentHeight(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "🎉 Success! End-to-End Verified",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF2E7D32),
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "$childName's Secret Wishlist & Nice List Certificate successfully processed via Gemini Live Audio WebSocket and emailed to $parentEmail!",
                    fontSize = 14.sp,
                    color = Color.DarkGray,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = onFinished,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text(text = "Done / Back to Characters", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun CheckoutWebScreen(
    sessionId: String,
    childName: String,
    parentEmail: String,
    childAge: Int,
    transcripts: JSONArray,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val preferences = remember {
        context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
    }
    val scope = rememberCoroutineScope()
    var reportState by remember(sessionId) {
        mutableStateOf<PaidReportState>(PaidReportState.Checking)
    }
    var retryCountdown by remember(sessionId) { mutableStateOf(0) }
    var retryCycle by remember(sessionId) { mutableStateOf(0) }
    val isBusy = reportState is PaidReportState.Checking ||
        reportState is PaidReportState.Submitting

    LaunchedEffect(sessionId, parentEmail) {
        reportState = withContext(Dispatchers.IO) {
            SessionApiClient.checkPaidReport(sessionId, parentEmail)
        }
    }

    LaunchedEffect(reportState, retryCycle) {
        val retryable = reportState as? PaidReportState.Retryable
        if (retryable != null) {
            retryCountdown = retryable.retryAfterSeconds
            while (retryCountdown > 0) {
                kotlinx.coroutines.delay(1_000L)
                retryCountdown -= 1
            }
        } else {
            retryCountdown = 0
        }
    }

    LaunchedEffect(reportState) {
        if (reportState is PaidReportState.Completed &&
            preferences.getString("active_paid_report_session_id", null) == sessionId
        ) {
            preferences.edit().remove("active_paid_report_session_id").apply()
        }
    }

    fun refreshStatus() {
        if (isBusy) return
        reportState = PaidReportState.Checking
        scope.launch {
            reportState = withContext(Dispatchers.IO) {
                SessionApiClient.checkPaidReport(sessionId, parentEmail)
            }
        }
    }

    fun startReport(retry: Boolean) {
        if (isBusy || reportState is PaidReportState.Processing ||
            reportState is PaidReportState.Sending ||
            reportState is PaidReportState.Completed ||
            reportState is PaidReportState.Failed
        ) return
        if (retry && (reportState !is PaidReportState.Retryable || retryCountdown > 0)) return
        if (!retry && reportState !is PaidReportState.Ready) return

        reportState = PaidReportState.Submitting
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                if (retry) {
                    SessionApiClient.retryPaidReport(
                        parentEmail = parentEmail,
                        childName = childName,
                        childAge = childAge,
                        checkoutSessionId = sessionId,
                        transcripts = transcripts,
                    )
                } else {
                    SessionApiClient.startPaidReport(
                        parentEmail = parentEmail,
                        childName = childName,
                        childAge = childAge,
                        checkoutSessionId = sessionId,
                        transcripts = transcripts,
                    )
                }
            }
            if (result is PaidReportState.Retryable) retryCycle += 1
            reportState = result
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xDD000000)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .wrapContentHeight(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = when (reportState) {
                        PaidReportState.Checking -> "Checking report status"
                        PaidReportState.Submitting -> "Your report is being prepared"
                        PaidReportState.Ready -> "Your report is ready to start"
                        PaidReportState.Processing, PaidReportState.Sending -> "Your report is being prepared"
                        is PaidReportState.Retryable -> "Temporary delay"
                        is PaidReportState.Completed -> "Your report has been sent"
                        PaidReportState.Failed -> "Your report needs help"
                        is PaidReportState.Problem -> "We couldn't confirm the report status"
                    },
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (reportState is PaidReportState.Completed) Color(0xFF2E7D32) else Color(0xFFC62828),
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = when (val state = reportState) {
                        PaidReportState.Checking -> "Checking the paid Checkout Session. This may take a moment."
                        PaidReportState.Submitting -> "Your report is being prepared. Please keep this screen open."
                        PaidReportState.Ready -> "Payment is confirmed. Send the report to the parent email on file."
                        PaidReportState.Processing, PaidReportState.Sending ->
                            "Your report is being prepared. You don't need to submit it again."
                        is PaidReportState.Retryable -> if (retryCountdown > 0) {
                            "We hit a temporary delay. You can retry in $retryCountdown seconds."
                        } else {
                            "We hit a temporary delay. The report can now be retried."
                        }
                        is PaidReportState.Completed ->
                            "$childName's report has been sent to $parentEmail. Dispatch: ${state.dispatchId}"
                        PaidReportState.Failed ->
                            "We couldn't complete this report. Please contact support; don't submit it again."
                        is PaidReportState.Problem ->
                            "${state.message} If you just returned from checkout, refresh the status to check payment."
                    },
                    fontSize = 14.sp,
                    color = Color.DarkGray,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(24.dp))

                when (reportState) {
                    PaidReportState.Checking, PaidReportState.Submitting -> {
                        CircularProgressIndicator(color = Color(0xFF2E7D32))
                    }
                    PaidReportState.Ready -> {
                        Button(
                            onClick = { startReport(false) },
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                            shape = RoundedCornerShape(16.dp),
                            enabled = !isBusy,
                        ) {
                            Text("Send my report", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    is PaidReportState.Retryable -> {
                        Button(
                            onClick = { startReport(true) },
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                            shape = RoundedCornerShape(16.dp),
                            enabled = !isBusy && retryCountdown == 0,
                        ) {
                            Text(
                                if (retryCountdown > 0) "Retry in $retryCountdown seconds" else "Retry report",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    is PaidReportState.Completed -> {
                        Button(
                            onClick = onFinished,
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Text("Done", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    else -> Unit
                }

                if (reportState !is PaidReportState.Completed) {
                    TextButton(onClick = { refreshStatus() }, enabled = !isBusy) {
                        Text("Refresh report status")
                    }
                }
            }
        }
    }
}
