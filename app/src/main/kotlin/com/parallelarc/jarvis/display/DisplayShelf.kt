package com.parallelarc.jarvis.display

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.connection.PrompterPhase
import com.parallelarc.jarvis.core.connection.Teleprompter
import com.parallelarc.jarvis.core.design.Jarvis
import com.parallelarc.jarvis.settings.CARD_RADIUS
import com.parallelarc.jarvis.ui.JarvisIcons
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class ShelfModel @Inject constructor(
    val script: PrompterScript,
    val prompter: Teleprompter,
) : ViewModel()

@Composable
fun DisplayShelf(onOpen: () -> Unit, modifier: Modifier = Modifier, model: ShelfModel = hiltViewModel()) {
    val text by model.script.text.collectAsStateWithLifecycle()
    val prompter by model.prompter.state.collectAsStateWithLifecycle()
    val words = remember(text) { wordCount(text) }
    ToolCard(
        JarvisIcons.Lines,
        stringResource(R.string.prompter_title),
        when {
            prompter.phase == PrompterPhase.SHOWING -> stringResource(R.string.prompter_on_glasses)
            words == 0 -> stringResource(R.string.prompter_card_empty)
            else -> pluralStringResource(R.plurals.prompter_words, words, words)
        },
        onClick = onOpen,
        modifier = modifier.padding(horizontal = 16.dp),
    )
}

@Composable
private fun ToolCard(icon: ImageVector, title: String, status: String, onClick: () -> Unit, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(CARD_RADIUS))
            .background(Jarvis.colors.raised)
            .clickable(onClick = onClick)
            .padding(18.dp),
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = Jarvis.colors.textPrimary)
        Spacer(Modifier.height(28.dp))
        BasicText(
            title,
            style = Jarvis.type.heading.copy(color = Jarvis.colors.textPrimary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            autoSize = TextAutoSize.StepBased(minFontSize = 15.sp, maxFontSize = Jarvis.type.heading.fontSize, stepSize = 1.sp),
        )
        Spacer(Modifier.height(2.dp))
        Text(status, style = Jarvis.type.label, color = Jarvis.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
