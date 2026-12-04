package com.connor.musevoice.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telephony.SmsManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.connor.musevoice.MuseProxyTheme
import com.connor.musevoice.ProxyRed
import com.connor.musevoice.remote.CommandStore.PendingSend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Confirmation review screen for a pending SMS send (opened from the
 * pending notification): recipient (read-only — the command chose it),
 * editable body, live part count, time remaining before the 1-hour
 * expiry, and Send / Decline / Copy as text / Open in Messages.
 *
 * Editing changes ONLY the body: the recipient cannot change here and
 * an edit does not re-run the no-ask policy (the policy decided this
 * send needs a human, and a human is now looking at it).
 *
 * Approval requires an unlocked phone: Send routes through
 * [SmsCommands.approve], whose keyguard check refuses to send while
 * locked. The activity never sets setShowWhenLocked, so while the
 * device is locked this screen is not even visible.
 */
class ReviewActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        val commandId = intent?.getStringExtra(EXTRA_COMMAND_ID) ?: ""
        setContent {
            MuseProxyTheme {
                ReviewScreen(commandId = commandId, onFinish = { finish() })
            }
        }
    }

    companion object {
        const val EXTRA_COMMAND_ID = "command_id"
    }
}

private enum class ReviewState { Pending, Expired, NotFound }

@Composable
private fun ReviewScreen(commandId: String, onFinish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(ReviewState.Pending) }
    var pending by remember { mutableStateOf<PendingSend?>(null) }
    var bodyText by remember { mutableStateOf("") }
    var remainingMs by remember { mutableStateOf(0L) }
    var lockedMessage by remember { mutableStateOf(false) }
    var recipientLabel by remember { mutableStateOf("") }

    // Load once; a missing pending means it was already handled (or the
    // notification is stale). A due pending is expired on the spot.
    LaunchedEffect(commandId) {
        val loaded = CommandStore.getPending(context, commandId)
        if (loaded == null) {
            state = ReviewState.NotFound
        } else {
            pending = loaded
            recipientLabel = RecipientLabel.of(context, loaded.to)
            bodyText = loaded.body
            remainingMs = (loaded.expiresAt - System.currentTimeMillis()).coerceAtLeast(0)
            if (remainingMs <= 0L) expire(context, commandId) { state = ReviewState.Expired }
        }
    }

    // Countdown ticker; expiry on zero (also sweeps any other due sends).
    LaunchedEffect(pending?.commandId) {
        val id = pending?.commandId ?: return@LaunchedEffect
        while (remainingMs > 0) {
            delay(1000)
            remainingMs = ((pending?.expiresAt ?: 0) - System.currentTimeMillis()).coerceAtLeast(0)
        }
        expire(context, id) { state = ReviewState.Expired }
    }

    when (state) {
        ReviewState.NotFound -> Centered("No pending send", "This request was already approved, declined, or expired.")
        ReviewState.Expired -> Centered("Expired", "The send request expired after one hour. Nothing was sent. Ask again to send this message.")
        ReviewState.Pending -> {
            val p = pending ?: return
            val parts = remember(bodyText) {
                try {
                    SmsManager.getDefault().divideMessage(bodyText.ifBlank { " " }).size.coerceAtLeast(1)
                } catch (_: Exception) {
                    1
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Review SMS", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Text("To", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
                Text(recipientLabel.ifEmpty { p.to }, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                Text("Message", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
                OutlinedTextField(
                    value = bodyText,
                    onValueChange = {
                        bodyText = it
                        // The edit changes only the body; the policy
                        // check is not re-run.
                        lockedMessage = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = ProxyRed,
                        cursorColor = ProxyRed,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                    ),
                )
                Text(
                    "$parts ${if (parts == 1) "part" else "parts"} · expires in ${formatRemaining(remainingMs)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.7f),
                )
                if (lockedMessage) {
                    Text(
                        "Unlock the phone to send",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFF28B82),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        if (Keyguard.isLocked(context)) {
                            // Enforced here AND in approve(); the screen
                            // is not even visible while locked, this is
                            // defense in depth.
                            lockedMessage = true
                        } else {
                            val p2 = pending
                            if (p2 != null) {
                                scope.launch(Dispatchers.IO) {
                                    SmsCommands.approve(context, p2, bodyOverride = bodyText)
                                }
                                onFinish()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
                ) {
                    Text("Send")
                }
                OutlinedButton(
                    onClick = {
                        val p2 = pending
                        if (p2 != null) {
                            scope.launch(Dispatchers.IO) {
                                SmsCommands.decline(context, p2)
                            }
                            onFinish()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Decline", color = Color.White)
                }
                OutlinedButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("sms", bodyText))
                        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Copy as text", color = Color.White)
                }
                OutlinedButton(
                    onClick = {
                        // Escape hatch only: preview and send in
                        // Messages instead. Not tracked by this app.
                        val intent = Intent(Intent.ACTION_SENDTO).apply {
                            data = Uri.parse("smsto:" + p.to)
                            putExtra("sms_body", bodyText)
                        }
                        runCatching { context.startActivity(intent) }
                            .onFailure {
                                Toast.makeText(context, "No Messages app found", Toast.LENGTH_SHORT).show()
                            }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Open in Messages", color = Color.White)
                }
            }
        }
    }
}

/** Runs the expiry transition for one command from the screen. */
private suspend fun expire(context: Context, commandId: String, onDone: () -> Unit) {
    withContext(Dispatchers.IO) {
        SmsCommands.sweepExpired(context)
    }
    onDone()
}

/** Remaining time as "59m" / "12s" for the countdown line. */
internal fun formatRemaining(ms: Long): String {
    if (ms <= 0) return "0s"
    val totalSec = ms / 1000
    return if (totalSec >= 60) "${totalSec / 60}m ${totalSec % 60}s" else "${totalSec}s"
}

@Composable
private fun Centered(headline: String, subline: String) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(headline, style = MaterialTheme.typography.titleLarge, color = Color.White, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(
                subline,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
