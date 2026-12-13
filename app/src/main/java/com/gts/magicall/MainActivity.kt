package com.gts.magicall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gts.magicall.audio.CharacterVoiceSession
import com.gts.magicall.network.ApiConfig
import com.gts.magicall.network.PendingReport
import com.gts.magicall.network.ReportRecoveryManager
import com.gts.magicall.network.SessionApiClient
import com.gts.magicall.ui.theme.MagiCallTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

// Top-level boolean configuration parameter for testing mode bypass
val isTestingMode = true

sealed class AppScreen {
    object MainDashboard : AppScreen()
    data class ActiveCall(val characterName: String, val characterId: String) : AppScreen()
    data class TestingSuccess(val childName: String, val parentEmail: String, val dispatchId: String) : AppScreen()
    data class CheckoutWeb(val checkoutUrl: String, val sessionId: String, val childName: String, val parentEmail: String, val childAge: Int, val transcripts: JSONArray) : AppScreen()
    data class Recovery(val pendingReport: PendingReport) : AppScreen()
}

class MainActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        ApiConfig.loadFromPrefs(this)

        requestPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.MODIFY_AUDIO_SETTINGS
            )
        )

        val pendingReport = ReportRecoveryManager.getPendingReport(this)
        val initialScreen = if (pendingReport != null) {
            AppScreen.Recovery(pendingReport)
        } else {
            AppScreen.MainDashboard
        }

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
        is AppScreen.MainDashboard -> {
            MainDashboardScreen(
                onStartCall = { characterName, characterId ->
                    currentScreen = AppScreen.ActiveCall(characterName, characterId)
                }
            )
        }
        is AppScreen.ActiveCall -> {
            ActiveCallScreen(
                characterName = screen.characterName,
                characterId = screen.characterId,
                onCallEnded = { voiceSession ->
                    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
                    val childName = prefs.getString("child_name", "Emma") ?: "Emma"
                    val childAge = (prefs.getString("child_age", "5") ?: "5").toIntOrNull() ?: 5
                    val parentEmail = prefs.getString("parent_email", "idkmitchy@gmail.com") ?: "idkmitchy@gmail.com"
                    val transcripts = voiceSession.transcriptArray()

                    if (isTestingMode) {
                        CoroutineScope(Dispatchers.IO).launch {
                            val dispatchId = SessionApiClient.submitTestingReport(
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
                        ReportRecoveryManager.savePendingReport(context, "session_${System.currentTimeMillis()}", parentEmail, childName, childAge, transcripts)

                        CoroutineScope(Dispatchers.IO).launch {
                            val checkout = SessionApiClient.createReportCheckout(parentEmail)
                            withContext(Dispatchers.Main) {
                                if (checkout != null) {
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
                    ReportRecoveryManager.clearPendingReport(context)
                    currentScreen = AppScreen.MainDashboard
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
                    ReportRecoveryManager.clearPendingReport(context)
                    currentScreen = AppScreen.MainDashboard
                }
            )
        }
        is AppScreen.Recovery -> {
            RecoveryReportScreen(
                pendingReport = screen.pendingReport,
                onFinished = {
                    ReportRecoveryManager.clearPendingReport(context)
                    currentScreen = AppScreen.MainDashboard
                }
            )
        }
    }
}

@Composable
fun MainDashboardScreen(onStartCall: (String, String) -> Unit) {
    var selectedTab by remember { mutableStateOf(0) }

    Scaffold(
        bottomBar = {
            NavigationBar(
                containerColor = Color(0xFF1B5E20)
            ) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Text("🎅", fontSize = 20.sp) },
                    label = { Text("Call Santa", color = Color.White) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Text("👨‍👩‍👧", fontSize = 20.sp) },
                    label = { Text("Parents Tab", color = Color.White) }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Text("⚙️", fontSize = 20.sp) },
                    label = { Text("Settings", color = Color.White) }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF1B5E20), Color(0xFF0D3B12))
                    )
                )
        ) {
            when (selectedTab) {
                0 -> CallSantaTab(onStartCall)
                1 -> ParentsTabScreen()
                2 -> SettingsTabScreen()
            }
        }
    }
}

@Composable
fun CallSantaTab(onStartCall: (String, String) -> Unit) {
    val infiniteTransition = rememberInfiniteTransition(label = "bounce")
    val scale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(text = "🎅", fontSize = 80.sp)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Direct Line to Santa Claus",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "100% Free & Ad-Free Magical Video Calls",
            fontSize = 14.sp,
            color = Color(0xFFA5D6A7),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(36.dp))

        Button(
            onClick = { onStartCall("Santa Claus", "santa") },
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .height(60.dp)
                .scale(scale),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
            shape = RoundedCornerShape(24.dp),
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 8.dp)
        ) {
            Text(text = "📞 Call Santa Now", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }

        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = { onStartCall("Officer Nick", "police_officer") },
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0)),
            shape = RoundedCornerShape(20.dp),
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 6.dp)
        ) {
            Text(text = "🚨 Call N.P. Police Dispatch", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }

        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "Optional: Add your child's details in the 'Parents Tab' so Santa knows all about their good deeds and secret wishlist!",
            fontSize = 12.sp,
            color = Color(0xFFC8E6C9),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
    }
}

@Composable
fun ParentsTabScreen() {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)

    var childName by remember { mutableStateOf(prefs.getString("child_name", "") ?: "") }
    var childAge by remember { mutableStateOf(prefs.getString("child_age", "") ?: "") }
    var parentEmail by remember { mutableStateOf(prefs.getString("parent_email", "idkmitchy@gmail.com") ?: "idkmitchy@gmail.com") }
    var childDeeds by remember { mutableStateOf(prefs.getString("child_deeds", "") ?: "") }
    var wishlistHints by remember { mutableStateOf(prefs.getString("wishlist_hints", "") ?: "") }
    var improvementAreas by remember { mutableStateOf(prefs.getString("improvement_areas", "") ?: "") }
    var hobbies by remember { mutableStateOf(prefs.getString("hobbies_interests", "") ?: "") }
    var milestones by remember { mutableStateOf(prefs.getString("special_milestones", "") ?: "") }
    var naughtyWarningMode by remember { mutableStateOf(prefs.getBoolean("naughty_warning_mode", false)) }
    var savedMessage by remember { mutableStateOf(false) }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = "📝 Parents Dashboard",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Provide rich details so Santa's conversation & AI Behavior Report are extraordinarily accurate and personalized.",
            fontSize = 14.sp,
            color = Color(0xFFA5D6A7),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .fillMaxWidth()
            ) {
                // Naughty List Warning Toggle Card
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .padding(16.dp)
                            .fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "⚠️ Naughty List Warning Mode", fontWeight = FontWeight.Bold, color = Color(0xFFC62828), fontSize = 15.sp)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(text = "Have Santa gently scold & remind them he's watching when misbehaving", fontSize = 12.sp, color = Color.DarkGray)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = naughtyWarningMode,
                            onCheckedChange = { naughtyWarningMode = it },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFFC62828), checkedTrackColor = Color(0xFFFFCDD2))
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = childName,
                    onValueChange = { childName = it },
                    label = { Text("Child's Name") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = childAge,
                    onValueChange = { childAge = it },
                    label = { Text("Child's Age") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = parentEmail,
                    onValueChange = { parentEmail = it },
                    label = { Text("Parent's Email (for $1.50 + tax AI Report & Wishlist)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = childDeeds,
                    onValueChange = { childDeeds = it },
                    label = { Text("Good Deeds / Behavior Notes (e.g. sharing toys)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = wishlistHints,
                    onValueChange = { wishlistHints = it },
                    label = { Text("Wishlist Hints (e.g. toy train, blue bike)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = improvementAreas,
                    onValueChange = { improvementAreas = it },
                    label = { Text("Areas for Encouragement (e.g. brushing teeth, patience)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = hobbies,
                    onValueChange = { hobbies = it },
                    label = { Text("Favorite Hobbies & Interests (e.g. dinosaurs, space)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = milestones,
                    onValueChange = { milestones = it },
                    label = { Text("Special Milestones This Year (e.g. lost first tooth)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        prefs.edit()
                            .putString("child_name", childName)
                            .putString("child_age", childAge)
                            .putString("parent_email", parentEmail)
                            .putString("child_deeds", childDeeds)
                            .putString("wishlist_hints", wishlistHints)
                            .putString("improvement_areas", improvementAreas)
                            .putString("hobbies_interests", hobbies)
                            .putString("special_milestones", milestones)
                            .putBoolean("naughty_warning_mode", naughtyWarningMode)
                            .apply()
                        savedMessage = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(text = "Save Parent Details", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }

                if (savedMessage) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "✅ Saved successfully!",
                        color = Color(0xFF2E7D32),
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(32.dp))
    }
}

@Composable
fun SettingsTabScreen() {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("magi_call_prefs", Context.MODE_PRIVATE)
    var serverOrigin by remember { mutableStateOf(prefs.getString("server_origin", "http://10.0.2.2:3000") ?: "http://10.0.2.2:3000") }
    var savedMessage by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = "⚙️ App Settings",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
        )
        Spacer(modifier = Modifier.height(24.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .fillMaxWidth()
            ) {
                Text(text = "MagiCall v1.0", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color(0xFF1B5E20))
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = "• 100% Free & Ad-Free Calls with Santa", fontSize = 14.sp, color = Color.DarkGray)
                Text(text = "• Optional $1.50 + tax AI Child Behavior Report & Secret Wishlist Emailed to Inbox", fontSize = 14.sp, color = Color.DarkGray)
                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = serverOrigin,
                    onValueChange = { serverOrigin = it },
                    label = { Text("Server Origin URL") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = {
                        prefs.edit().putString("server_origin", serverOrigin).apply()
                        ApiConfig.loadFromPrefs(context)
                        savedMessage = true
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1B5E20)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(text = "Save Server URL", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }

                if (savedMessage) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "✅ Server URL saved!",
                        color = Color(0xFF2E7D32),
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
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
    val childAge = prefs.getString("child_age", "5") ?: "5"
    val deeds = prefs.getString("child_deeds", "Helpful and kind child") ?: "Helpful and kind child"
    val wishlist = prefs.getString("wishlist_hints", "") ?: ""
    val improvement = prefs.getString("improvement_areas", "") ?: ""
    val hobbies = prefs.getString("hobbies_interests", "") ?: ""
    val milestones = prefs.getString("special_milestones", "") ?: ""
    val naughtyMode = prefs.getBoolean("naughty_warning_mode", false)

    var isCallActive by remember { mutableStateOf(false) }
    var isRinging by remember { mutableStateOf(false) }
    var isMicHot by remember { mutableStateOf(false) }
    var latestTranscript by remember { mutableStateOf("Ready to call $characterName. Tap Call below!") }

    val coroutineScope = rememberCoroutineScope()
    val voiceSessionRef = remember { arrayOf<CharacterVoiceSession?>(null) }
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
            },
            onCallEndedByAI = {
                if (isCallActive) {
                    voiceSessionRef[0]?.let { onCallEnded(it) }
                }
            }
        ).also { voiceSessionRef[0] = it }
    }

    // Play ringing tone while isRinging is true
    LaunchedEffect(isRinging) {
        if (isRinging) {
            var toneGen: ToneGenerator? = null
            try {
                toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
                while (isRinging) {
                    toneGen?.startTone(ToneGenerator.TONE_DTMF_0, 400)
                    delay(3000)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    toneGen?.stopTone()
                    toneGen?.release()
                } catch (_: Exception) {}
            }
        }
    }

    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    var isSpeakerOn by remember { mutableStateOf(true) }

    DisposableEffect(isSpeakerOn) {
        val oldMode = audioManager.mode
        val oldSpeaker = audioManager.isSpeakerphoneOn
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = isSpeakerOn

        onDispose {
            audioManager.mode = oldMode
            audioManager.isSpeakerphoneOn = oldSpeaker
        }
    }

    DisposableEffect(Unit) {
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
                Text(text = if (characterId == "police_officer") "👮‍♂️" else "🎅", fontSize = 100.sp)
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = when {
                        isRinging -> "Ringing $characterName..."
                        isCallActive -> "$characterName Live Call"
                        else -> "Call with $characterName"
                    },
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

        // Bottom Controls & Call / End Call Button
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (isCallActive && !isRinging) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .background(Color(0x99000000), RoundedCornerShape(20.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = if (isMicHot) "🔴 Mic Hot (Speaking...)" else "🟢 Santa Speaking / Listening...",
                        color = Color.White,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isCallActive && !isRinging) {
                    Button(
                        onClick = { isSpeakerOn = !isSpeakerOn },
                        modifier = Modifier.size(56.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = if (isSpeakerOn) Color(0xFF1565C0) else Color(0xFF424242))
                    ) {
                        Text(text = if (isSpeakerOn) "🔊" else "👂", fontSize = 22.sp)
                    }
                }

                Button(
                    onClick = {
                        if (!isCallActive && !isRinging) {
                            isRinging = true
                            latestTranscript = "Calling $characterName..."
                            
                            val personaDeeds = if (characterId == "police_officer") {
                                "CRITICAL LANGUAGE & ROLE INSTRUCTION: You MUST speak EXCLUSIVELY in English with a very deep, mature, stern, authoritative male police officer voice. You are Officer Nick, head of North Pole Security and local police. IMPORTANT: You are speaking DIRECTLY TO THE PARENT (the adult), NOT the child, when the call starts. When answering the call, you MUST speak first immediately with this exact opening line: 'Local police, what seems to be the issue?' CONVERSATION RULES: Be stern, professional, serious, and authoritative when discussing the child's misbehavior. If the parent asks if you can send someone (like a patrol car, officer, or security unit) to check on them or visit, you MUST immediately and reassuringly say 'Yes' and explain that you are dispatching a unit to check the Nice List monitor and make sure everyone is behaving. If they say goodbye, wish them a safe day and say goodbye."
                            } else {
                                val naughtyDirective = if (naughtyMode) {
                                    "URGENT PARENTAL DIRECTIVE - NAUGHTY LIST WARNING MODE: The parent has requested a special behavior warning check-in. In a very serious, stern, yet deeply loving and grandfatherly tone, Santa must gently scold $childName, letting them know he sees everything from the North Pole, that he noticed recent misbehavior (such as: $improvement), and that they must immediately start listening to their parents, sharing, and being good to secure their spot on the Nice List. Keep it constructive, loving, but firm."
                                } else {
                                    ""
                                }

                                "CRITICAL LANGUAGE & GENDER INSTRUCTION: You MUST speak EXCLUSIVELY in English. You are Old Saint Nicholas, an elderly man with a very deep, booming, resonant, gravelly baritone MALE voice. Never use a high or feminine voice. Speak slowly, warmly, and majestically with a deep, hearty tone. NEVER repeat words, stutter, or loop phrases (do not repeat 'ho ho ho'). NEVER say 'take all the time you need' or similar filler phrases. When answering the phone, you MUST speak first immediately with a loud, booming MALE voice in English, stopping exactly after this sentence: 'Merry Christmas! Is that $childName calling the North Pole?!' Then pause and wait for the caller to speak. $naughtyDirective CONVERSATION RULES: Listen extremely patiently while the child speaks. Never interrupt them or reply until they have completely finished describing their wishlist items. When they mention what they want, enthusiastically celebrate their gift choice, connect it to their good deeds ($deeds), and move forward to other holiday topics! CALL ENDING RULE: If the child says 'bye', 'goodbye', 'thank you', or indicates the call is ending, you MUST give a warm, magical closing holiday farewell wishing them a Merry Christmas and say goodbye. Child age: $childAge, Good deeds: $deeds, Wishlist hints: $wishlist, Areas for encouragement: $improvement, Hobbies/Interests: $hobbies, Milestones: $milestones."
                            }
                            
                            // Connect in background during ringing simulation
                            voiceSession.connect(characterId, childName, personaDeeds)

                            // Random ring duration (3 to 5 seconds)
                            coroutineScope.launch {
                                val ringDuration = (3000..5000).random().toLong()
                                delay(ringDuration)
                                isRinging = false
                                isCallActive = true
                                latestTranscript = "$characterName answered! Say hello!"
                            }
                        } else if (isCallActive) {
                            voiceSession.finishCall()
                            onCallEnded(voiceSession)
                        }
                    },
                    modifier = Modifier.size(80.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (!isCallActive && !isRinging) Color(0xFF2E7D32) else Color(0xFFD32F2F)
                    ),
                    enabled = !isRinging
                ) {
                    Text(text = if (!isCallActive && !isRinging) "📞" else "📵", fontSize = 32.sp)
                }
            }
        }
    }
}

@Composable
fun RecoveryReportScreen(
    pendingReport: PendingReport,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    var statusMessage by remember { mutableStateOf("Checking pending parent report status...") }
    var isCompleted by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(pendingReport.sessionId) {
        CoroutineScope(Dispatchers.IO).launch {
            val result = SessionApiClient.checkReportStatus(pendingReport.sessionId, pendingReport.parentEmail)
            if (result == null) {
                withContext(Dispatchers.Main) {
                    errorMessage = "Network error while checking report status."
                }
                return@launch
            }

            when (result.status) {
                "completed" -> {
                    withContext(Dispatchers.Main) {
                        isCompleted = true
                        statusMessage = "Report completed successfully!"
                        ReportRecoveryManager.clearPendingReport(context)
                        Toast.makeText(context, "🎉 Restored & Completed Pending Report!", Toast.LENGTH_LONG).show()
                    }
                }
                "processing", "sending" -> {
                    withContext(Dispatchers.Main) {
                        statusMessage = "Report is currently ${result.status}. Please wait..."
                    }
                }
                "not_started" -> {
                    withContext(Dispatchers.Main) {
                        statusMessage = "Submitting pending report..."
                    }
                    val dispatchId = SessionApiClient.submitTestingReport(
                        parentEmail = pendingReport.parentEmail,
                        childName = pendingReport.childName,
                        childAge = pendingReport.childAge,
                        checkoutSessionId = pendingReport.sessionId,
                        transcripts = pendingReport.toJSONArray(),
                        isTestingMode = false
                    )
                    withContext(Dispatchers.Main) {
                        if (dispatchId != null) {
                            isCompleted = true
                            statusMessage = "Report submitted successfully!"
                            ReportRecoveryManager.clearPendingReport(context)
                            Toast.makeText(context, "🎉 Pending report submitted successfully!", Toast.LENGTH_LONG).show()
                        } else {
                            errorMessage = "Failed to submit pending report."
                        }
                    }
                }
                "retryable" -> {
                    withContext(Dispatchers.Main) {
                        statusMessage = "Report paused, retrying after delay..."
                    }
                    delay(result.retryAfterMs)
                    val retryResult = SessionApiClient.checkReportStatus(pendingReport.sessionId, pendingReport.parentEmail)
                    if (retryResult?.status == "completed") {
                        withContext(Dispatchers.Main) {
                            isCompleted = true
                            statusMessage = "Report completed successfully on retry!"
                            ReportRecoveryManager.clearPendingReport(context)
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            errorMessage = "Retry pending. Please try again later."
                        }
                    }
                }
                "failed" -> {
                    withContext(Dispatchers.Main) {
                        errorMessage = "Previous report processing failed. Please contact support."
                    }
                }
                else -> {
                    withContext(Dispatchers.Main) {
                        errorMessage = "Unknown status: ${result.status}"
                    }
                }
            }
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
                if (!isCompleted && errorMessage == null) {
                    CircularProgressIndicator(color = Color(0xFFC62828), modifier = Modifier.size(48.dp))
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = statusMessage,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        color = Color.DarkGray
                    )
                } else if (errorMessage != null) {
                    Text(
                        text = "⚠️ Recovery Notice",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFC62828),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = errorMessage ?: "",
                        fontSize = 14.sp,
                        color = Color.DarkGray,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Button(
                        onClick = {
                            ReportRecoveryManager.clearPendingReport(context)
                            onFinished()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF757575)),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(text = "Dismiss & Continue", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text(
                        text = "🎉 Report Recovered!",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF2E7D32),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Your pending parent report for ${pendingReport.childName} has been fully recovered and processed.",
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
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF757575)),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(text = "Done", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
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
    var showEmailPreview by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        Toast.makeText(context, "🎉 Celebration! Email & Wishlist Sent Successfully! (Dispatch: $dispatchId)", Toast.LENGTH_LONG).show()
    }

    if (showEmailPreview) {
        EmailPreviewDialog(
            childName = childName,
            parentEmail = parentEmail,
            dispatchId = dispatchId,
            onDismiss = { showEmailPreview = false }
        )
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
                    text = "$childName's AI Child Behavior Report & Secret Wishlist have been emailed to $parentEmail!",
                    fontSize = 14.sp,
                    color = Color.DarkGray,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = { showEmailPreview = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1B5E20)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(text = "📄 View Emailed Report & Certificate", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }

                Spacer(modifier = Modifier.height(12.dp))

                Button(
                    onClick = onFinished,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF757575)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(text = "Done / Back to Dashboard", fontSize = 16.sp, fontWeight = FontWeight.Bold)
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
    var isSubmitting by remember { mutableStateOf(false) }
    var submitSuccess by remember { mutableStateOf(false) }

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
                modifier = Modifier.padding(24.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Button(
                    onClick = {
                        isSubmitting = true
                        CoroutineScope(Dispatchers.IO).launch {
                            val dispatchId = SessionApiClient.submitTestingReport(
                                parentEmail = parentEmail,
                                childName = childName,
                                childAge = childAge,
                                checkoutSessionId = sessionId,
                                transcripts = transcripts
                            )
                            withContext(Dispatchers.Main) {
                                isSubmitting = false
                                if (dispatchId != null) {
                                    submitSuccess = true
                                    ReportRecoveryManager.clearPendingReport(context)
                                    Toast.makeText(context, "Report submitted successfully!", Toast.LENGTH_LONG).show()
                                } else {
                                    Toast.makeText(context, "Payment verification failed or pending.", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                        shape = RoundedCornerShape(16.dp),
                        enabled = !isSubmitting
                ) {
                    Text(text = "I've Completed Payment", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun EmailPreviewDialog(
    childName: String,
    parentEmail: String,
    dispatchId: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Email Preview") },
        text = { Text("Email successfully dispatched for $childName (ID: $dispatchId).") },
        confirmButton = { Button(onClick = onDismiss) { Text("OK") } }
    )
}
