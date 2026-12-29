package com.parallelarc.jarvis.settings

import android.Manifest
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.media.localNetworkAllowed
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.jarvis.JarvisSettingsSection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class AssistantViewModel @Inject constructor(val jarvis: JarvisBridge) : ViewModel()

/** Mac connection status and optional fallback address; all voice & display behaviors stay at their optimal defaults. */
@Composable
fun AssistantSettingsScreen(model: AssistantViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var hearing by rememberOnResume { Need.MIC.granted(context) }
    val askHearing = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hearing = granted
        if (!granted && activity?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == false) openAppPage(context)
    }
    // Android 17 blocks home-network addresses without the local network permission (#184).
    var lanAllowed by rememberOnResume { localNetworkAllowed(context) }
    val askLan = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        lanAllowed = granted
        if (!granted && Build.VERSION.SDK_INT >= 37 && activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK) == false) openAppPage(context)
    }
    val config by model.jarvis.config.collectAsStateWithLifecycle()
    val needsLan = !lanAllowed && isLocalAddress(config.serverUrl)

    SettingsPage(stringResource(R.string.mac_connection_title)) {
        if (!hearing || needsLan) {
            item(key = "main") {
                Rows(
                    if (!hearing) row {
                        RowFrame(stringResource(R.string.access_mic), onClick = null) {
                            ActionPill(stringResource(R.string.allow), { askHearing.launch(Manifest.permission.RECORD_AUDIO) }, modifier = Modifier.padding(start = 12.dp))
                        }
                    } else null,
                    if (needsLan) row {
                        RowFrame(stringResource(R.string.mcp_local_network), onClick = null) {
                            ActionPill(stringResource(R.string.allow), { if (Build.VERSION.SDK_INT >= 37) askLan.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }, modifier = Modifier.padding(start = 12.dp))
                        }
                    } else null,
                )
            }
        }
        item(key = "jarvis_bridge") { JarvisSettingsSection(model.jarvis) }
    }
}
