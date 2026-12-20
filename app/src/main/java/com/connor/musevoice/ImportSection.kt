package com.connor.musevoice

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.text.font.FontWeight
import com.connor.musevoice.data.AdbImport

/**
 * Settings import: pick (or be handed) a settings bundle from the
 * synced settings folder, see which sections it fills, approve once,
 * and the values land through the same store the settings screen
 * saves with. Values are never displayed: the summary names fields.
 * One approval tap stands between the file and the store, and a
 * bundle addressed to another app is refused outright.
 */
@Composable
fun ImportSection(store: ServerSettings, pendingUri: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var bundle by remember { mutableStateOf<ImportBundle?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var applied by remember { mutableStateOf<List<String>?>(null) }

    fun loadBundle(uri: Uri) {
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.use { it.readText() }
                        ?: throw InvalidBundleException("Could not read the selected file.")
                }
                val parsed = SettingsImport.parse(text)
                error = null
                applied = null
                bundle = parsed
            } catch (e: WrongAppException) {
                bundle = null
                applied = null
                error = e.message
            } catch (e: Exception) {
                bundle = null
                applied = null
                error = e.message ?: e.toString()
            }
        }
    }

    LaunchedEffect(pendingUri) {
        if (!pendingUri.isNullOrBlank()) {
            loadBundle(Uri.parse(pendingUri))
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) loadBundle(uri) }

    Text("Import settings", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "Fill the server settings from a settings file in your synced " +
            "folder. You approve what it changes before anything is written.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))

    // The ADB pairing: when allowed, an adb shell can apply a bundle
    // for this app without the tap (data/AdbImport.kt). Toggled here
    // so it can also be revoked without touching app data.
    var adbAllowed by remember { mutableStateOf(AdbImport.approved(context)) }
    Spacer(Modifier.height(4.dp))
    Row {
        Text(
            "ADB import: " + if (adbAllowed) "always allowed" else "asks every time",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
        )
        Text(
            if (adbAllowed) "Revoke" else "Allow",
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clickable {
                    AdbImport.setApproved(context, !adbAllowed)
                    adbAllowed = !adbAllowed
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

    if (bundle == null && error == null && applied == null) {
        Text(
            "Choose settings file",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable {
                    picker.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream")
                    )
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

    bundle?.let { parsed ->
        Spacer(Modifier.height(4.dp))
        val sections = parsed.fields.mapNotNull { SettingsImport.FIELD_SECTIONS[it.key] }
            .distinct()
        if (sections.isNotEmpty()) {
            Text(
                "Fills: " + sections.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
            )
            val skipped = parsed.fields.keys.filter { it !in SettingsImport.FIELD_SECTIONS }
            if (skipped.isNotEmpty()) {
                Text(
                    "Not used by this app: " + skipped.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                "No fields this app uses.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                if (applied != null) return@Button
                scope.launch {
                    val b = bundle
                    if (b != null) {
                        applied = SettingsImport.apply(b, store)
                        bundle = null
                    }
                }
            },
            enabled = applied == null && sections.isNotEmpty(),
        ) { Text(if (applied != null) "Imported" else "Import") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = {
            bundle = null
            error = null
        }) { Text("Cancel") }
    }

    error?.let { message ->
        Spacer(Modifier.height(4.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    applied?.let { names ->
        Spacer(Modifier.height(8.dp))
        Text(
            if (names.isEmpty()) "Imported. No fields this app uses."
            else "Imported: " + names.joinToString(", "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Choose another settings file",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable {
                    picker.launch(
                        arrayOf("application/json", "text/plain", "application/octet-stream")
                    )
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }
}
