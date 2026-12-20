package com.connor.musevoice

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SubscriptionManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.connor.musevoice.remote.NoAskStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SMS settings — the screen the app never had. Four sections:
 *
 *  - SMS permission state with the re-grant flow entry (the missing-
 *    permission notification lands here);
 *  - calendar permission state, asked for the moment the screen opens
 *    (the calendar_add remote command needs both calendar permissions;
 *    the missing-permission notification from a rejected command lands
 *    here, and after a hard denial the grant button opens the app's
 *    system settings page instead of a dialog Android won't show);
 *  - the active SMS subscription (which SIM a send uses);
 *  - the no-ask list: individual phone numbers that send immediately
 *    without confirmation. Per NUMBER, never per contact — the search
 *    groups results by contact and every number gets its own toggle.
 *    The list starts EMPTY; nothing seeds it.
 *
 * Reached through the launcher long-press shortcut or notification
 * taps: the recording MainActivity starts recording on any open, so
 * there is no in-app entry point.
 */
class SettingsActivity : ComponentActivity() {

    /** A settings bundle opened from the synced settings folder (a
     *  VIEW intent for a JSON file): parked here for the import
     *  section, which offers the one approval tap. */
    private val pendingImportUri = androidx.compose.runtime.mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == android.content.Intent.ACTION_VIEW &&
            intent.type == "application/json"
        ) {
            intent.data?.let { pendingImportUri.value = it.toString() }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            MuseProxyTheme {
                SettingsScreen(pendingImportUri = pendingImportUri.value)
            }
        }
    }
}

/** One phone number row from the contacts search. */
internal data class ContactNumber(
    val contactId: Long,
    val name: String,
    val number: String,
    val label: String?,
)

@Composable
internal fun SettingsScreen(pendingImportUri: String? = null) {
    val context = LocalContext.current

    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var smsGranted by remember { mutableStateOf(granted(Manifest.permission.SEND_SMS)) }
    var contactsGranted by remember { mutableStateOf(granted(Manifest.permission.READ_CONTACTS)) }
    var phoneGranted by remember { mutableStateOf(granted(Manifest.permission.READ_PHONE_STATE)) }
    var calendarGranted by remember {
        mutableStateOf(
            granted(Manifest.permission.READ_CALENDAR) &&
                granted(Manifest.permission.WRITE_CALENDAR)
        )
    }

    val smsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        smsGranted = it
    }
    val contactsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        contactsGranted = it
    }
    // Calendar: asked the moment the screen opens — calendar_add is
    // dead until both permissions are granted, and the missing-
    // permission notification from a rejected command lands here, so
    // the ask must not wait for a button tap. After a denial Android
    // offers no rationale for ("don't ask again"), the system dialog
    // would never show again, so the grant button becomes a shortcut
    // to the app's system settings page instead.
    var calendarHardDenied by remember { mutableStateOf(false) }
    // One dialog at a time: the SIM-name ask waits for the calendar
    // ask to settle — Android drops a permission request that arrives
    // while another dialog is still up. Already true when nothing is
    // missing, so the phone ask is not delayed.
    var calendarAskDone by remember { mutableStateOf(calendarGranted) }

    val phoneLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        phoneGranted = it
    }
    val calendarLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        calendarGranted = (grants[Manifest.permission.READ_CALENDAR] ?: false) &&
            (grants[Manifest.permission.WRITE_CALENDAR] ?: false)
        calendarHardDenied = if (calendarGranted) false else {
            val activity = context as? Activity
            activity != null && (
                !activity.shouldShowRequestPermissionRationale(Manifest.permission.READ_CALENDAR) ||
                    !activity.shouldShowRequestPermissionRationale(Manifest.permission.WRITE_CALENDAR)
                )
        }
        calendarAskDone = true
    }

    LaunchedEffect(Unit) {
        if (!calendarAskDone) {
            calendarLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_CALENDAR,
                    Manifest.permission.WRITE_CALENDAR,
                )
            )
        }
    }
    // The subscription name needs READ_PHONE_STATE; ask once, after
    // the calendar ask has settled.
    LaunchedEffect(calendarAskDone) {
        if (calendarAskDone && !phoneGranted) phoneLauncher.launch(Manifest.permission.READ_PHONE_STATE)
    }
    var subLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(phoneGranted) {
        if (phoneGranted) {
            subLabel = withContext(Dispatchers.IO) { loadSmsSubscriptionLabel(context) }
        } else {
            subLabel = "Grant phone state to see the SIM"
        }
    }

    var entries by remember { mutableStateOf(NoAskStore.entries(context)) }
    fun refreshEntries() {
        entries = NoAskStore.entries(context)
    }

    var query by remember { mutableStateOf("") }
    var contacts by remember { mutableStateOf<List<ContactNumber>>(emptyList()) }
    LaunchedEffect(query, contactsGranted) {
        val q = query.trim()
        if (q.length >= 2 && contactsGranted) {
            contacts = withContext(Dispatchers.IO) { searchContacts(context, q) }
        } else {
            contacts = emptyList()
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
        Text("Settings", style = MaterialTheme.typography.titleLarge, color = Color.White)

        // -- server settings --------------------------------------------
        // Nothing about the servers is baked into the build: the voice
        // upload server and the command-results database are entered
        // here once and stored on-device (the secrets Keystore-encrypted
        // at rest; see ServerSettings).
        val serverSettings = remember { ServerSettings(context) }
        var voiceUrl by remember { mutableStateOf(serverSettings.voiceUrl.value) }
        var voiceToken by remember { mutableStateOf(serverSettings.voiceToken.value) }
        var couchUrl by remember { mutableStateOf(serverSettings.couchUrl.value) }
        var couchDb by remember { mutableStateOf(serverSettings.couchDbName.value) }
        var couchUser by remember { mutableStateOf(serverSettings.couchUser.value) }
        var couchPassword by remember { mutableStateOf(serverSettings.couchPassword.value) }
        val voiceConfigured by serverSettings.voiceConfiguredFlow.collectAsState()
        val couchConfigured by serverSettings.couchConfiguredFlow.collectAsState()

        // -- settings import --------------------------------------------
        // A settings bundle picked from the synced folder (or opened
        // from it, routed here as a VIEW intent): one approval tap.
        ImportSection(store = serverSettings, pendingUri = pendingImportUri)

        SectionTitle("Voice server")
        Text(
            if (voiceConfigured) "Configured — voice notes upload to the server below."
            else "Not configured — voice notes stay on this phone until the server is set.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (voiceConfigured) Color(0xFF81C995) else Color(0xFFF28B82),
        )
        ServerField(voiceUrl, { voiceUrl = it }, "Server base URL")
        ServerField(voiceToken, { voiceToken = it }, "Upload token", secret = true)
        Button(
            onClick = {
                serverSettings.setVoiceUrl(voiceUrl)
                serverSettings.setVoiceToken(voiceToken)
            },
            colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
        ) {
            Text("Save voice server")
        }

        HorizontalDivider(color = Color.White.copy(alpha = 0.15f))

        SectionTitle("Results database")
        Text(
            if (couchConfigured) "Configured — command results publish to the database below."
            else "Not configured — command results queue on this phone until the database is set.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (couchConfigured) Color(0xFF81C995) else Color(0xFFF28B82),
        )
        ServerField(couchUrl, { couchUrl = it }, "Database base URL")
        ServerField(couchDb, { couchDb = it }, "Database name")
        ServerField(couchUser, { couchUser = it }, "Username")
        ServerField(couchPassword, { couchPassword = it }, "Password", secret = true)
        Button(
            onClick = {
                serverSettings.setCouchUrl(couchUrl)
                serverSettings.setCouchDbName(couchDb)
                serverSettings.setCouchUser(couchUser)
                serverSettings.setCouchPassword(couchPassword)
            },
            colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
        ) {
            Text("Save results database")
        }

        HorizontalDivider(color = Color.White.copy(alpha = 0.15f))

        // -- SMS permission --------------------------------------------
        SectionTitle("SMS permission")
        Text(
            if (smsGranted) "Granted — the proxy can send text messages."
            else "Missing — text messages cannot be sent until it is granted.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (smsGranted) Color(0xFF81C995) else Color(0xFFF28B82),
        )
        if (!smsGranted) {
            Button(
                onClick = { smsLauncher.launch(Manifest.permission.SEND_SMS) },
                colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
            ) {
                Text("Grant SMS permission")
            }
        }

        HorizontalDivider(color = Color.White.copy(alpha = 0.15f))

        // -- calendar permission ---------------------------------------
        SectionTitle("Calendar permission")
        Text(
            if (calendarGranted) "Granted — remote commands can add events."
            else "Missing — calendar_add commands cannot insert events until it is granted.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (calendarGranted) Color(0xFF81C995) else Color(0xFFF28B82),
        )
        if (!calendarGranted) {
            Button(
                onClick = {
                    if (calendarHardDenied) {
                        // The system dialog will not show again; the
                        // app's page in system settings is the only
                        // place the toggle still exists.
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    } else {
                        calendarLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_CALENDAR,
                                Manifest.permission.WRITE_CALENDAR,
                            )
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = ProxyRed),
            ) {
                Text(if (calendarHardDenied) "Open app settings" else "Grant calendar permissions")
            }
        }

        HorizontalDivider(color = Color.White.copy(alpha = 0.15f))

        // -- subscription ----------------------------------------------
        SectionTitle("Active SMS subscription")
        Text(
            subLabel ?: "Checking…",
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.8f),
        )

        HorizontalDivider(color = Color.White.copy(alpha = 0.15f))

        // -- no-ask list -------------------------------------------------
        SectionTitle("No-ask list")
        Text(
            "Numbers on this list are sent immediately, without asking, " +
                "even while the phone is locked. It is per phone number: " +
                "a contact with several numbers has each number toggled " +
                "separately. The list starts empty.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.7f),
        )

        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                if (!contactsGranted && it.isNotBlank()) {
                    contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Search contacts to add a number", color = Color.White.copy(alpha = 0.5f)) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = ProxyRed,
                cursorColor = ProxyRed,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
            ),
        )

        // Current list
        if (entries.isEmpty()) {
            Text(
                "Empty — every number asks for confirmation.",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.6f),
            )
        } else {
            entries.forEach { entry ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.contactName, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                        Text(
                            entry.display,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    }
                    OutlinedButton(onClick = {
                        NoAskStore.remove(context, entry.digits)
                        refreshEntries()
                    }) {
                        Text("Remove")
                    }
                }
            }
        }

        // Search results, grouped by contact; every number gets its own
        // toggle.
        if (contacts.isNotEmpty()) {
            Text(
                "Contacts",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.6f),
            )
            contacts.groupBy { it.contactId to it.name }.forEach { (_, numbers) ->
                Column(Modifier.padding(vertical = 4.dp)) {
                    Text(numbers.first().name, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                    numbers.forEach { cn ->
                        val onList = entries.any { NoAskStore.matches(NoAskStore.normalize(cn.number), it.digits) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(cn.number, style = MaterialTheme.typography.bodyMedium, color = Color.White)
                                cn.label?.let {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.6f),
                                    )
                                }
                            }
                            Switch(
                                checked = onList,
                                onCheckedChange = { on ->
                                    if (on) {
                                        NoAskStore.add(
                                            context,
                                            NoAskStore.Entry(
                                                digits = NoAskStore.normalize(cn.number),
                                                display = cn.number,
                                                contactName = cn.name,
                                                addedAt = System.currentTimeMillis(),
                                            ),
                                        )
                                    } else {
                                        NoAskStore.remove(context, NoAskStore.normalize(cn.number))
                                    }
                                    refreshEntries()
                                },
                                colors = SwitchDefaults.colors(checkedTrackColor = ProxyRed),
                            )
                        }
                    }
                }
            }
        } else if (query.trim().length >= 2 && contactsGranted) {
            Text(
                "No contacts match \"${query.trim()}\".",
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.6f),
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ServerField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    secret: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(label, color = Color.White.copy(alpha = 0.5f)) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = ProxyRed,
            cursorColor = ProxyRed,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
        ),
    )
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = Color.White,
    )
}

/** The display label of the default SMS subscription, or a plain note
 *  when the device has none (e.g. no SIM). */
internal fun loadSmsSubscriptionLabel(context: Context): String {
    val id = SubscriptionManager.getDefaultSmsSubscriptionId()
    if (id == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
        return "None (no default SMS subscription)"
    }
    return try {
        val manager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val info = manager.getActiveSubscriptionInfo(id)
        if (info != null) {
            "${info.displayName} (id ${info.subscriptionId})"
        } else {
            "Subscription id $id"
        }
    } catch (_: SecurityException) {
        "Subscription id $id"
    }
}

/** Contacts search for the no-ask editor: matches names and numbers,
 *  returning every phone row so multi-number contacts can expand with a
 *  toggle per number. */
internal fun searchContacts(context: Context, query: String): List<ContactNumber> {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
        != PackageManager.PERMISSION_GRANTED
    ) {
        return emptyList()
    }
    val like = "%${query.trim()}%"
    val projection = arrayOf(
        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
        ContactsContract.CommonDataKinds.Phone.NUMBER,
        ContactsContract.CommonDataKinds.Phone.TYPE,
        ContactsContract.CommonDataKinds.Phone.LABEL,
    )
    val selection =
        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} LIKE ? OR " +
        "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
    val sortOrder =
        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC"
    return try {
        // The Bundle query form is API 26+; below that the classic
        // selection/args/sortOrder form expresses the same query minus
        // the 60-row limit (a superset result, no behavior change on
        // 26+).
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val bundle = android.os.Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(like, like))
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                putString(ContentResolver.QUERY_ARG_LIMIT, "60")
            }
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                bundle,
                null,
            )
        } else {
            @Suppress("DEPRECATION")
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                arrayOf(like, like),
                sortOrder,
            )
        }
        cursor?.use { cursor ->
            val out = mutableListOf<ContactNumber>()
            val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
            val numberIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.LABEL)
            while (cursor.moveToNext()) {
                val number = cursor.getString(numberIdx) ?: continue
                val label = runCatching {
                    ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                        context.resources,
                        cursor.getInt(typeIdx),
                        cursor.getString(labelIdx),
                    ).toString()
                }.getOrNull()
                out.add(
                    ContactNumber(
                        contactId = cursor.getLong(cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)),
                        name = cursor.getString(nameIdx) ?: number,
                        number = number,
                        label = label,
                    ),
                )
            }
            out
        } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}
