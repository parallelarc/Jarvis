package com.parallelarc.jarvis.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.AppLanguage
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.ui.JarvisIcons

@Composable
fun AppLanguageRow() {
    val context = LocalContext.current
    val current by AppLanguage.choice.collectAsStateWithLifecycle()
    val locale by AppLanguage.locale.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    val options = listOf(
        Triple(AppLanguage.SYSTEM, stringResource(R.string.app_language_system), null),
        Triple(AppLanguage.CHINESE, stringResource(R.string.app_language_chinese), null),
        Triple(AppLanguage.ENGLISH, stringResource(R.string.app_language_english), null),
    )
    // Older installations can have a different language set in Android Settings.
    val summary = options.firstOrNull { it.first == current }?.second ?: locale.getDisplayName(locale)
    val title = stringResource(R.string.app_language)
    NavRow(JarvisIcons.Globe, title, summary, onClick = { picking = true })
    if (picking) {
        ChoiceSheet(
            title, options, current,
            onPick = { AppLanguage.select(context, it) },
            onDismiss = { picking = false },
            sub = stringResource(R.string.app_language_lens),
        )
    }
}
