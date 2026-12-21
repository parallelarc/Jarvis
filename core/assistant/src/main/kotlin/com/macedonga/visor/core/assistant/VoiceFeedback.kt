package com.macedonga.visor.core.assistant

import java.text.BreakIterator
import java.util.Locale

enum class LensMode { OFF, STATUS, CAPTIONS }

internal val FEEDBACK_STAGES = setOf("command", "edit", "search", "tool", "approval", "waiting")

/** Each view has one heading and at most two body lines. It never contains the turn ID. */
data class VoiceCard(val turn: String, val pages: List<String>, val terminal: Boolean)

private val controls = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\s]+""")
private val privateValue = Regex(
    """(?i)(https?://|www\.|(?:^|\s)[/\\~]|[\w.+-]+@|[A-Za-z0-9_-]{24,}|""" +
        """\d{6,}|密码|验证码|令牌|密钥|私钥|password|passcode|api[_ -]?key|bearer\s|token[:=]|```)""",
)

private fun safeForLens(text: String): String {
    val clean = text.replace(controls, " ").trim()
    return if (privateValue.containsMatchIn(clean)) "请在手机查看" else clean
}

private fun bodyLines(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
    return buildList {
        var start = boundaries.first()
        while (true) {
            val end = boundaries.next()
            if (end == BreakIterator.DONE) break
            add(text.substring(start, end))
            start = end
        }
    }.chunked(12).map { it.joinToString("") }
}

private fun errorHint(code: String) = when (code) {
    "AUTH", "TLS", "NOT_CONFIGURED" -> "请检查手机和 Mac 配置"
    "NO_SPEECH", "NO_AUDIO", "MIC_NO_PACKETS", "MIC_NO_STREAM" -> "没听清，请重新唤醒"
    "CLOSED", "WAKE_UNVERIFIED" -> "唤醒已结束，请重新唤醒"
    "AUDIO_TIMEOUT", "SESSION_TIMEOUT", "TIMEOUT" -> "等待超时，请重试"
    "TTS", "EMPTY_REPLY" -> "播报失败，请看手机"
    "INCOMPLETE" -> "回答中断，请再问一次"
    "UNAVAILABLE", "SERVER" -> "问答服务暂时无响应"
    "USB", "WIFI", "MESH", "LINK_LOST", "DISCONNECTED" -> "请检查与 Mac 的连接"
    "NO_HEADSET", "ROUTE_LOST", "ROUTE_REFUSED" -> "请检查眼镜音频连接"
    else -> "请在手机查看原因"
}

private fun stageLabel(value: String) = when (value) {
    "command" -> "执行命令"
    "edit" -> "修改文件"
    "search" -> "正在搜索"
    "tool" -> "调用工具"
    "approval" -> "请在 Mac 确认"
    else -> "等待回复"
}

/** Render only confirmed state. Do not copy diagnostic events, conversation history or tool payloads. */
fun voiceCard(report: LabReport, mode: LensMode): VoiceCard? {
    if (mode == LensMode.OFF || report.phase == LabPhase.READY) return null
    val button = report.buttonId.isNotEmpty()
    val turn = if (button) report.buttonId else "voice-${report.number}"
    val captions = mode == LensMode.CAPTIONS
    fun card(label: String, content: String = "", terminal: Boolean = false, scroll: Boolean = false): VoiceCard {
        val lines = bodyLines(content)
        val pages = when {
            lines.isEmpty() -> listOf(emptyList())
            scroll -> lines.chunked(2)
            lines.size > 2 -> listOf(listOf(lines[0], lines[1] + "…"))
            else -> listOf(lines)
        }
        return VoiceCard(turn, pages.map { rows ->
            (listOf("Codex  $label") + rows).joinToString("\n")
        }, terminal)
    }
    fun content(text: String) = if (captions) safeForLens(text) else ""
    return when (report.phase) {
        LabPhase.READY -> null
        LabPhase.CONNECT -> card("正在连接")
        LabPhase.UPLOAD -> when {
            report.submitting -> card("正在提交")
            report.inputEnded -> card("收音中断", "已录 ${report.sentMs / 1000} 秒\n请在手机发送或取消")
            button && report.sentMs >= 400 -> card("正在听", "已录 ${report.sentMs / 1000} 秒")
            !button && report.hasSound -> card("正在听")
            else -> card("等待声音")
        }
        LabPhase.THINK -> when {
            report.stage == "approval" -> card(stageLabel(report.stage), "操作等待你的决定")
            !button && (!report.transcriptFinal || report.transcript.isBlank()) -> card("正在识别")
            else -> card(stageLabel(report.stage), if (button) "" else content(report.transcript))
        }
        LabPhase.PLAY -> when {
            report.stage == "approval" -> card(stageLabel(report.stage))
            report.firstFrameMs == null -> card("准备播报", content(report.phrase))
            else -> card("正在播报", content(report.phrase.ifBlank { report.answer }), scroll = true)
        }
        LabPhase.SENT -> {
            val title = when {
                report.followOpen -> "可以追问"
                report.playedMs != null || report.mediaMs != null -> "回答结束"
                else -> "回答"
            }
            card(title, content(report.answer), terminal = !report.followOpen)
        }
        LabPhase.INTERRUPTED -> card("已停止", terminal = true)
        LabPhase.ERROR -> card("未完成", errorHint(report.error), terminal = true)
    }
}
