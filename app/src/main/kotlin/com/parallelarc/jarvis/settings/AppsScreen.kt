package com.parallelarc.jarvis.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.connection.isDisplayProduct
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.home.LastSeen
import com.macedonga.visor.kit.protocol.Scope
import com.parallelarc.jarvis.outside.DeveloperMode
import com.parallelarc.jarvis.outside.KitConsentActivity
import com.parallelarc.jarvis.outside.KitGrants
import com.parallelarc.jarvis.outside.NetworkClients
import com.parallelarc.jarvis.ui.JarvisIcons
import com.parallelarc.jarvis.ui.asHeading
import com.parallelarc.jarvis.ui.lineLimit
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Retained for device tooling, separate from the companion settings and their navigation. */
@HiltViewModel
class AppsViewModel @Inject constructor(
    val settings: GlassesSettings,
    val lastSeen: LastSeen,
    val kitGrants: KitGrants,
    val networkClients: NetworkClients,
    val developer: DeveloperMode,
) : ViewModel()

@Composable
internal fun AppsScreen(model: AppsViewModel = hiltViewModel()) {
    val grants by model.kitGrants.all.collectAsStateWithLifecycle()
    val display = isDisplayProduct(rememberProduct(model.settings, model.lastSeen))
    var shown by remember { mutableStateOf<String?>(null) }
    val apps = grants.keys.sortedBy { model.kitGrants.labelOf(it).lowercase() }

    SettingsPage(
        stringResource(R.string.apps_title),
        light = 0.45f,
        sheet = { shown?.let { app -> AppSheet(app, model.kitGrants, onDismiss = { shown = null }) } },
    ) {
        if (display) item(key = "webapps") { WebAppsSection() }
        if (apps.isNotEmpty() || !display) item(key = "phone") {
            Column {
                SectionLabel(stringResource(R.string.apps_on_phone))
                if (apps.isEmpty()) {
                    EmptyApps()
                } else {
                    Rows(apps) { app -> AppRow(app, model.kitGrants.labelOf(app), scopeNames(grants.getValue(app).scopes)) { shown = app } }
                }
            }
        }
        item(key = "access") { ExistingAccess(model.networkClients, model.developer) }
    }
}

/** No app yet. */
@Composable
private fun EmptyApps() {
    val colors = Jarvis.colors
    Card {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(colors.control), contentAlignment = Alignment.Center) {
                Icon(JarvisIcons.Apps, null, Modifier.size(26.dp), tint = colors.textPrimary)
            }
            Text(stringResource(R.string.apps_empty_title), style = Jarvis.type.body, color = colors.textPrimary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 14.dp))
        }
    }
}

/** An app with access: its own icon, its name and what it may use. */
@Composable
private fun AppRow(app: String, name: String, scopes: String, onClick: () -> Unit) {
    val colors = Jarvis.colors
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(app, 40.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(name, style = Jarvis.type.body, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(scopes, style = Jarvis.type.label, color = colors.textSecondary, maxLines = lineLimit(2), overflow = TextOverflow.Ellipsis)
        }
        Icon(JarvisIcons.Chevron, null, Modifier.padding(start = 8.dp).size(16.dp), tint = colors.textTertiary)
    }
}

/** The app's launcher icon, or the apps glyph when Jarvis cannot see the app any more. */
@Composable
private fun AppIcon(app: String, size: Dp) {
    val context = LocalContext.current
    val icon: ImageBitmap? = remember(app) {
        runCatching { context.packageManager.getApplicationIcon(app).toBitmap(192, 192).asImageBitmap() }.getOrNull()
    }
    if (icon != null) {
        Image(icon, null, Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)))
    } else {
        Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(Jarvis.colors.control), contentAlignment = Alignment.Center) {
            Icon(JarvisIcons.Apps, null, Modifier.size(size / 2), tint = Jarvis.colors.textPrimary)
        }
    }
}

/** One app: each thing it may do, to take back one by one, or all at once. */
@Composable
private fun AppSheet(app: String, grants: KitGrants, onDismiss: () -> Unit) {
    val all by grants.all.collectAsStateWithLifecycle()
    val scopes = all[app]?.scopes.orEmpty()
    val colors = Jarvis.colors
    JarvisSheet(onDismiss) {
        Row(Modifier.padding(horizontal = SIDE).padding(top = 6.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(app, 52.dp)
            Column(Modifier.padding(start = 16.dp)) {
                Text(grants.labelOf(app), style = Jarvis.type.heading, color = colors.textPrimary, modifier = Modifier.asHeading())
                Text(app, style = MONO, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        SheetBody {
            if (scopes.isEmpty()) {
                Text(stringResource(R.string.apps_sheet_none), style = Jarvis.type.body, color = colors.textSecondary, modifier = Modifier.padding(horizontal = SIDE).padding(bottom = 8.dp))
            }
            for (scope in KitConsentActivity.KNOWN.filter { it in scopes }) {
                ToggleRow(scopeName(scope), true, { grants.set(app, scopes - scope) })
            }
            Spacer(Modifier.height(8.dp))
        }
        SheetAnswers(
            stringResource(R.string.settings_kit_remove),
            {
                onDismiss()
                grants.set(app, emptySet())
            },
            stringResource(R.string.apps_done),
            onDismiss,
            enabled = scopes.isNotEmpty(),
        )
    }
}

/** Keep existing grants revocable, including those restored from a backup. */
@Composable
private fun ExistingAccess(clients: NetworkClients, developer: DeveloperMode) {
    val networkOn by clients.on.collectAsStateWithLifecycle()
    val lanOn by clients.lan.collectAsStateWithLifecycle()
    val developerOn by developer.on.collectAsStateWithLifecycle()
    val programs by clients.all.collectAsStateWithLifecycle()
    if (!networkOn && !developerOn && programs.isEmpty()) return

    val remove = stringResource(R.string.settings_kit_remove)
    Column {
        SectionLabel(stringResource(R.string.settings_kit_network))
        if (networkOn || developerOn) {
            Rows(
                if (networkOn) row {
                    ToggleRow(stringResource(R.string.settings_kit_network_on), true, { clients.setOn(false) })
                } else null,
                if (networkOn && lanOn) row {
                    ToggleRow(stringResource(R.string.settings_kit_network_lan), true, { clients.setLan(false) })
                } else null,
                if (developerOn) row {
                    ToggleRow(stringResource(R.string.settings_developer), true, { developer.set(false) })
                } else null,
            )
            if (programs.isNotEmpty()) Spacer(Modifier.height(12.dp))
        }
        if (programs.isNotEmpty()) {
            Rows(programs) { client ->
                val posts = client.webhook?.let { " · " + stringResource(R.string.settings_kit_client_posts, it) }.orEmpty()
                RowFrame(client.name, onClick = null, sub = scopeNames(client.scopes) + posts) {
                    RoundIcon(JarvisIcons.Close, remove, { clients.remove(client.name) }, size = 40.dp)
                }
            }
        }
    }
}

@Composable
private fun scopeName(scope: Scope): String = KitConsentActivity.SCOPE_NAME[scope]?.let { stringResource(it) } ?: scope.id

@Composable
private fun scopeNames(scopes: Set<Scope>): String = KitConsentActivity.KNOWN.filter { it in scopes }.map { scopeName(it) }.joinToString(", ")
