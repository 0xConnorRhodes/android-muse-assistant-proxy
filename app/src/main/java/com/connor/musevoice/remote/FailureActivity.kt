package com.connor.musevoice.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.connor.musevoice.MuseProxyTheme
import com.connor.musevoice.ProxyRed

/**
 * Failure screen (opened from the failed-send notification): the
 * recipient, the full attempted message, and the RAW error verbatim —
 * no friendly wrapping, per the standing rule for Connor's own apps.
 * Copy and Open in Messages are the manual retry paths; the app never
 * retries a failed send by itself.
 */
class FailureActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        val commandId = intent?.getStringExtra(EXTRA_COMMAND_ID) ?: ""
        setContent {
            MuseProxyTheme {
                FailureScreen(commandId = commandId, onFinish = { finish() })
            }
        }
    }

    companion object {
        const val EXTRA_COMMAND_ID = "command_id"
    }
}

@Composable
private fun FailureScreen(commandId: String, onFinish: () -> Unit) {
    val context = LocalContext.current
    val record = remember(commandId) { CommandStore.getFailure(context, commandId) }

    if (record == null) {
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
                Text(
                    "No failure record",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "This failure was already cleared.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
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
        Text("SMS not sent", style = MaterialTheme.typography.titleLarge, color = Color.White)
        Text("To", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
        Text(RecipientLabel.of(context, record.to), style = MaterialTheme.typography.bodyLarge, color = Color.White)
        Text("Message", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
        ) {
            Text(
                record.body,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                modifier = Modifier.padding(12.dp),
            )
        }
        Text("Error", style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.6f))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
        ) {
            Text(
                record.reason,
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFF28B82),
                modifier = Modifier.padding(12.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("sms", record.body))
                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
        ) {
            Text("Copy message")
        }
        OutlinedButton(
            onClick = {
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("smsto:" + record.to)
                    putExtra("sms_body", record.body)
                }
                runCatching { context.startActivity(intent) }
                    .onFailure { Toast.makeText(context, "No Messages app found", Toast.LENGTH_SHORT).show() }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Open in Messages", color = Color.White)
        }
        Spacer(Modifier.height(8.dp))
    }
}
