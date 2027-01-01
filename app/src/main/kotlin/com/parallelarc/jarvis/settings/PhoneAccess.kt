package com.parallelarc.jarvis.settings

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.media.wifiDirectAllowed
import com.parallelarc.jarvis.core.media.wifiDirectPermissions
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.jarvis.photoPermission
import com.parallelarc.jarvis.notify.MirrorListener
import com.parallelarc.jarvis.notify.NotifyChoice
import com.parallelarc.jarvis.phone.companionAssociated
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.allows
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Something Jarvis asks of the phone, why, and how to grant it. */
enum class Need(val title: Int, val why: Int) {
    NEARBY(R.string.access_nearby, R.string.access_nearby_why),
    LISTENER(R.string.access_listener, R.string.access_listener_why),
    NOTIFY(R.string.access_notify, R.string.access_notify_why),
    MIC(R.string.access_mic, R.string.access_mic_why),
    CONTACTS(R.string.access_contacts, R.string.access_contacts_why),
    SMS(R.string.access_sms, R.string.access_sms_why),
    CALLS(R.string.access_calls, R.string.access_calls_why),
    CALL_CONTROL(R.string.access_call_control, R.string.access_call_control_why),
    CALENDAR(R.string.access_calendar, R.string.access_calendar_why),
    LOCATION(R.string.access_location, R.string.access_location_why),

    /** Location while Jarvis is in the background: Android asks it on its own, once [LOCATION] is given. */
    LOCATION_ALWAYS(R.string.access_location_always, R.string.access_location_always_why),
    FILES(R.string.access_files, R.string.access_files_why),
    PHOTOS(R.string.access_photos, R.string.access_photos_why),
    WIFI(R.string.access_wifi, R.string.access_wifi_why),

    /** The glasses as Jarvis's companion device, granted in Android's own dialog. */
    COMPANION(R.string.access_companion, R.string.access_companion_why),
    ;

    fun granted(context: Context): Boolean = when (this) {
        NEARBY -> context.allows(Manifest.permission.BLUETOOTH_CONNECT) && context.allows(Manifest.permission.BLUETOOTH_SCAN)
        LISTENER -> context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        NOTIFY -> Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || context.allows(Manifest.permission.POST_NOTIFICATIONS)
        MIC -> context.allows(Manifest.permission.RECORD_AUDIO)
        CONTACTS -> context.allows(Manifest.permission.READ_CONTACTS)
        SMS -> context.allows(Manifest.permission.READ_SMS) && context.allows(Manifest.permission.SEND_SMS)
        CALLS -> context.allows(Manifest.permission.READ_CALL_LOG)
        CALL_CONTROL -> context.allows(Manifest.permission.CALL_PHONE) && context.allows(Manifest.permission.ANSWER_PHONE_CALLS) &&
            context.allows(Manifest.permission.READ_PHONE_STATE)
        LOCATION -> context.allows(Manifest.permission.ACCESS_FINE_LOCATION)
        CALENDAR -> context.allows(Manifest.permission.READ_CALENDAR)
        LOCATION_ALWAYS -> context.allows(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        FILES -> Environment.isExternalStorageManager()
        PHOTOS -> context.allows(photoPermission)
        WIFI -> wifiDirectAllowed(context)
        COMPANION -> !context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) || companionAssociated(context)
    }

    /** Android withholds it from an app installed from a file until App info allows restricted settings (#88). */
    fun restricted(context: Context): Boolean = when (this) {
        SMS -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
        LISTENER -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        else -> false
    } && installedFromFile(context)

    /** The runtime permissions to ask for next, or empty when only a system page can grant it. */
    fun ask(context: Context): Array<String> = when (this) {
        NEARBY -> arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        LISTENER -> emptyArray()
        NOTIFY -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        MIC -> arrayOf(Manifest.permission.RECORD_AUDIO)
        CONTACTS -> arrayOf(Manifest.permission.READ_CONTACTS)
        SMS -> arrayOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS)
        CALLS -> arrayOf(Manifest.permission.READ_CALL_LOG)
        CALL_CONTROL -> arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_PHONE_STATE)
        LOCATION -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        CALENDAR -> arrayOf(Manifest.permission.READ_CALENDAR)
        // Android grants it only after the foreground one, so that one comes first when it is missing.
        LOCATION_ALWAYS -> if (context.allows(Manifest.permission.ACCESS_FINE_LOCATION)) arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        else LOCATION.ask(context)
        // On Android 17 Wi-Fi Direct also wants the local network.
        WIFI -> wifiDirectPermissions
        FILES -> emptyArray()
        PHOTOS -> arrayOf(photoPermission)
        COMPANION -> emptyArray()
    }
}

/** Keep the permission list and the missing count in sync. Notification mirroring is locked off. */
internal fun phoneNeeds(mirrorNotifications: Boolean = false): List<Need> = buildList {
    add(Need.NEARBY)
    add(Need.MIC)
    add(Need.NOTIFY)
    add(Need.WIFI)
    if (mirrorNotifications) add(Need.LISTENER)
}

// A browser or a file manager installed it, not a store or adb.
private fun installedFromFile(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
    runCatching { context.packageManager.getInstallSourceInfo(context.packageName).packageSource }.getOrNull()
        .let { it == PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE || it == PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE }

@HiltViewModel
class PhoneAccessModel @Inject constructor(val notifyChoice: NotifyChoice) : ViewModel()

@Composable
fun PhoneAccessScreen(model: PhoneAccessModel = hiltViewModel()) {
    val context = LocalContext.current
    val offerSettings = rememberPermissionSettings()
    var tick by remember { mutableIntStateOf(0) }
    var asked by remember { mutableStateOf<Need?>(null) }
    val mirrorNotifications by model.notifyChoice.enabled.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val need = asked
        asked = null
        if (need != null && !need.granted(context)) offerSettings(it)
        tick++
    }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }

    SettingsPage(stringResource(R.string.topic_phone), light = 0.35f) {
        item(key = "needs") {
            Rows(
                *(phoneNeeds(mirrorNotifications) + Need.PHOTOS + Need.FILES).map { need ->
                    @Composable {
                        val granted = remember(tick) { need.granted(context) }
                        val restricted = remember(tick) { !granted && need.restricted(context) }
                        val why = stringResource(need.why)
                        val steps = stringResource(R.string.access_restricted)
                        val manageFiles: (() -> Unit)? = if (need == Need.FILES) ({ openFileAccess(context) }) else null
                        RowFrame(stringResource(need.title), onClick = manageFiles, sub = when {
                            manageFiles != null -> why
                            granted -> null
                            restricted -> "$why\n$steps"
                            else -> why
                        }) {
                            if (granted) {
                                Icon(JarvisIcons.Check, stringResource(R.string.access_allowed), Modifier.padding(start = 12.dp).size(20.dp), tint = Jarvis.colors.textSecondary)
                            } else {
                                ActionPill(stringResource(R.string.allow), {
                                    asked = need
                                    if (manageFiles != null) manageFiles()
                                    else if (need == Need.LISTENER) openListenerPage(context)
                                    else launcher.launch(need.ask(context))
                                }, modifier = Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                }.toTypedArray(),
            )
        }
    }
}

internal fun needsPermissionSettings(
    result: Map<String, Boolean>,
    canAskAgain: (String) -> Boolean,
): Boolean = result.any { (permission, granted) -> !granted && !canAskAgain(permission) }

/** Cancellation returns an empty result. Only an explicit choice can open another app. */
@Composable
internal fun rememberPermissionSettings(): (Map<String, Boolean>) -> Unit {
    val activity = LocalActivity.current
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    if (show) {
        ConfirmSheet(
            stringResource(R.string.permission_open_settings),
            stringResource(R.string.permission_settings_hint),
            stringResource(R.string.permission_open_settings),
            onConfirm = { openAppPage(context) },
            onDismiss = { show = false },
        )
    }
    return { result ->
        if (activity != null && needsPermissionSettings(result, activity::shouldShowRequestPermissionRationale)) show = true
    }
}

internal fun openAppPage(context: Context, packageName: String = context.packageName) {
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun openFileAccess(context: Context) {
    val uri = Uri.fromParts("package", context.packageName, null)
    runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri)) }
        .onFailure { openAppPage(context) }
}

internal fun openListenerPage(context: Context) {
    val component = ComponentName(context, MirrorListener::class.java).flattenToString()
    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
