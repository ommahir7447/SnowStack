package org.snowstack.winterlink

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Ink = Color(0xFF133748)
private val Muted = Color(0xFF486474)
private val Ocean = Color(0xFF006D65)
private val Ice = Color(0xFFF5F9FB)
private val Mint = Color(0xFFD9F3ED)
private val Soft = Color(0xFFE4EDF2)
private val Corners = RoundedCornerShape(18.dp)

class MainActivity : ComponentActivity() {
    private val vm by viewModels<TripViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(0, 0),
            navigationBarStyle = SystemBarStyle.light(0, 0))
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Ocean, onPrimary = Color.White, secondary = Ink,
                surface = Color.White, background = Ice, onSurface = Ink, onBackground = Ink
            )) {
                Surface(Modifier.fillMaxSize(), color = Ice) {
                    Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                        WinterLink(vm)
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !vm.practicing && vm.state.phase != Phase.IDLE) {
            vm.close()
            vm.report("Nearby session ended when you left the app. Pair again to continue.")
        }
    }
}

private fun permissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.NEARBY_WIFI_DEVICES
    )
    Build.VERSION.SDK_INT >= 31 -> arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION
    )
    Build.VERSION.SDK_INT >= 29 -> arrayOf(
        Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION
    )
    else -> arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)
}

@Composable
private fun WinterLink(vm: TripViewModel) {
    val context = LocalContext.current
    val state = vm.state
    var host by rememberSaveable { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val talking = vm.practicing || state.phase == Phase.CONNECTED
    fun granted() = permissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted()) vm.start(host)
        else vm.report("Nearby permission is needed for pairing. Allow it in app settings or use practice mode.")
    }
    fun begin(asHost: Boolean) {
        host = asHost
        if (granted()) vm.start(host) else ask.launch(permissions())
    }
    fun leave() {
        if (talking && vm.messages.isNotEmpty()) leaving = true else vm.close()
    }
    BackHandler(enabled = talking || state.phase != Phase.IDLE) { leave() }
    Column(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_link), null, Modifier.size(37.dp).clip(RoundedCornerShape(12.dp)))
            Spacer(Modifier.width(10.dp))
            Text("WinterLink", fontWeight = FontWeight.Bold, fontSize = 22.sp, letterSpacing = (-0.7).sp)
            Spacer(Modifier.weight(1f))
            if (talking) TextButton(onClick = { leave() }) { Text("Leave") }
            else Tag("SNOWSTACK", Soft, Muted)
        }
        if (talking) {
            Conversation(vm)
        } else {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
                Spacer(Modifier.height(10.dp))
                Image(painterResource(R.drawable.winter_pass), null,
                    Modifier.fillMaxWidth().aspectRatio(360f / 165).clip(RoundedCornerShape(24.dp)))
                Spacer(Modifier.height(22.dp))
                if (state.phase == Phase.IDLE) {
                    Text("Chat without internet", fontWeight = FontWeight.Bold, fontSize = 28.sp,
                        lineHeight = 34.sp, letterSpacing = (-0.8).sp)
                    Spacer(Modifier.height(8.dp))
                    Text("Keep Bluetooth and Wi-Fi on. One rider hosts and the other joins from a nearby phone.",
                        color = Muted, fontSize = 16.sp, lineHeight = 23.sp)
                    Spacer(Modifier.height(19.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { begin(true) }, Modifier.weight(1f).heightIn(min = 56.dp),
                            shape = Corners, colors = ButtonDefaults.buttonColors(containerColor = Ink)) {
                            Text("Host", fontSize = 17.sp)
                        }
                        Button(onClick = { begin(false) }, Modifier.weight(1f).heightIn(min = 56.dp), shape = Corners) {
                            Text("Join", fontSize = 17.sp)
                        }
                    }
                    Feedback(vm)
                    Spacer(Modifier.height(18.dp))
                    Surface(onClick = { vm.practice() }, shape = Corners, color = Mint, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Try a practice chat", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                                Text("Simulate two riders on this phone.", fontSize = 14.sp, color = Muted)
                            }
                            Text("→", fontSize = 23.sp, color = Ocean)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("Session only  ·  Messages clear when you leave. Keep both apps open during pairing and chat.",
                        style = MaterialTheme.typography.bodySmall, color = Muted)
                } else {
                    Text(when(state.phase) {
                        Phase.HOSTING -> "Waiting for a rider"
                        Phase.SEARCHING -> if (state.peers.isEmpty()) "Looking for riders" else "Choose a rider"
                        Phase.VERIFYING -> "Check the pairing code"
                        else -> "Connecting…"
                    }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                    Text(when(state.phase) {
                        Phase.HOSTING -> "You’re Rider A. On the other phone, tap Join and choose Rider A."
                        Phase.SEARCHING -> "You’re Rider B. Ask the other rider to tap Host."
                        else -> "Both riders need to confirm the same code."
                    }, color = Muted)
                    if (state.peers.isEmpty()) {
                        Spacer(Modifier.height(22.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    state.peers.forEach { peer ->
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { vm.connect(peer.id) }, modifier = Modifier.fillMaxWidth(), shape = Corners) {
                            Text(peer.name + "  ·  " + peer.id.takeLast(4))
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    OutlinedButton(onClick = { vm.close() }, modifier = Modifier.fillMaxWidth(), shape = Corners) {
                        Text("Cancel")
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
    if (state.phase == Phase.VERIFYING) {
        AlertDialog(onDismissRequest = { vm.confirm(false) },
            title = { Text("Do the codes match?") },
            text = {
                Column {
                    Text("Compare this code with the one on the other phone. Only connect if they match.")
                    Spacer(Modifier.height(16.dp))
                    Text(state.code, fontSize = 32.sp, fontWeight = FontWeight.Bold,
                        color = Ocean, letterSpacing = 4.sp)
                }
            },
            confirmButton = { Button(onClick = { vm.confirm(true) }) { Text("Codes match") } },
            dismissButton = { TextButton(onClick = { vm.confirm(false) }) { Text("Reject") } })
    }
    if (leaving && talking) {
        AlertDialog(onDismissRequest = { leaving = false }, title = { Text("Leave this chat?") },
            text = { Text("This clears the current conversation on this phone.") },
            confirmButton = { TextButton(onClick = { leaving = false; vm.close() }) { Text("Leave chat") } },
            dismissButton = { TextButton(onClick = { leaving = false }) { Text("Stay") } })
    }
}

@Composable
private fun Tag(label: String, bg: Color, fg: Color) {
    Text(label, Modifier.background(bg, CircleShape).padding(horizontal = 11.dp, vertical = 6.dp),
        fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 0.8.sp, color = fg)
}

@Composable
private fun Feedback(vm: TripViewModel) {
    vm.error?.let { reason ->
        Text(reason, Modifier.fillMaxWidth().padding(top = 10.dp).background(Color(0xFFFFE5D6), Corners)
            .padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = Color(0xFF853B14))
    }
}

@Composable
private fun ColumnScope.Conversation(vm: TripViewModel) {
    val practicing = vm.practicing
    val list = rememberLazyListState()
    val rows = vm.messages
    var draft by remember(vm.me) { mutableStateOf("") }
    val peer = if (vm.me == "A") "B" else "A"
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    fun submit() { if (draft.isNotBlank() && vm.send(draft)) draft = "" }
    LaunchedEffect(rows.size, vm.me) { if (rows.isNotEmpty()) list.scrollToItem(rows.lastIndex) }
    Surface(color = if (practicing) Color(0xFFFFEBCF) else Mint,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = Corners) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (practicing) "Practice · Rider ${vm.me}" else "Connected · Rider $peer",
                    fontWeight = FontWeight.Bold, color = Ink, fontSize = 16.sp)
                Text(if (practicing) "Simulation on one phone" else "Nearby  ·  You’re Rider ${vm.me}",
                    style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            if (practicing) TextButton(onClick = { vm.swap() }, enabled = draft.isBlank()) {
                Text("Switch to $peer", color = if (draft.isBlank()) Ocean else Muted)
            }
        }
    }
    if (rows.isEmpty()) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (practicing) "Test a handoff" else "You’re connected", fontWeight = FontWeight.Bold, fontSize = 22.sp)
                Spacer(Modifier.height(6.dp))
                Text(if (practicing) "Send a message, then switch riders to reply." else "Messages stay on these two phones.",
                    color = Muted, fontSize = 15.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                OutlinedButton(onClick = { draft = "Fog delay. Meet inside Gate 2." }) {
                    Text("Use a sample message")
                }
            }
        }
    } else {
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(rows, key = { it.id }) { msg ->
                val mine = msg.author == vm.me
                Column(Modifier.fillMaxWidth(),
                    horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    Surface(shape = RoundedCornerShape(18.dp,18.dp,if (mine) 4.dp else 18.dp,if (mine) 18.dp else 4.dp),
                        color = if (mine) Ink else Soft, modifier = Modifier.widthIn(max = 285.dp)) {
                        Text(msg.text, Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                            color = if (mine) Color.White else Ink, lineHeight = 22.sp)
                    }
                    val info = when {
                        !mine -> "Rider $peer"
                        !msg.confirmed -> "Awaiting receipt"
                        practicing -> "Simulated receipt"
                        else -> "Received by $peer"
                    }
                    Text(clock.format(Date(msg.createdAtMs)) + "  ·  " + info,
                        Modifier.padding(top = 3.dp), color = Muted, fontSize = 12.sp)
                    if (mine && !msg.confirmed) {
                        TextButton(onClick = { vm.resend(msg.id) }) { Text("Retry") }
                    }
                }
            }
        }
    }
    Box(Modifier.padding(horizontal = 16.dp)) { Feedback(vm) }
    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value = draft, onValueChange = { if (it.length <= 240) draft = it },
            modifier = Modifier.weight(1f), shape = Corners, singleLine = true,
            placeholder = { Text("Message as ${vm.me}") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }))
        Spacer(Modifier.width(8.dp))
        Button(onClick = { submit() }, enabled = draft.isNotBlank(), modifier = Modifier.height(54.dp), shape = Corners) {
            Text("Send")
        }
    }
}
