package io.github.rinceyuan.pilot.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rinceyuan.pilot.ui.GhColors

/** A `<system_notification>` the CLI prepended to the user's message (a background command or agent finished). */
internal data class SystemNotice(val summary: String, val detail: String, val isFailure: Boolean)

internal data class UserTextWithNotices(val notices: List<SystemNotice>, val text: String)

private val NOTICE_BLOCK = Regex("""<system_notification>\s*(.*?)\s*</system_notification>""", RegexOption.DOT_MATCHES_ALL)
private val SHELL_NOTICE = Regex("""Shell command "(.+?)" \(shellId: [^)]*\) (.+)""", RegexOption.DOT_MATCHES_ALL)
private val AGENT_NOTICE = Regex("""Agent "(.+?)"(?: \([^)]*\))? (.+)""", RegexOption.DOT_MATCHES_ALL)
private val FAILURE_HINT = Regex("""fail|error|exit code [1-9]|non-zero|timed out""", RegexOption.IGNORE_CASE)

/**
 * Copilot CLI hands pending system notifications to the model by prepending them to the next user message, so they
 * are part of that message's text. Splits them out so the bubble shows only what the user typed.
 */
internal fun splitSystemNotices(userText: String): UserTextWithNotices {
    if (!userText.contains("<system_notification>")) return UserTextWithNotices(emptyList(), userText)
    val notices = NOTICE_BLOCK.findAll(userText).map { describeSystemNotice(it.groupValues[1]) }.toList()
    return UserTextWithNotices(notices, NOTICE_BLOCK.replace(userText, "").trim())
}

internal fun describeSystemNotice(raw: String): SystemNotice {
    val detail = raw.trim()
    SHELL_NOTICE.matchEntire(detail)?.let { m ->
        val name = m.groupValues[1]
        val outcome = m.groupValues[2]
        val succeeded = outcome.contains("completed successfully", ignoreCase = true)
        val failed = !succeeded && FAILURE_HINT.containsMatchIn(outcome)
        val summary = when {
            succeeded -> "后台命令「$name」已完成"
            failed -> "后台命令「$name」失败"
            else -> "后台命令「$name」已结束"
        }
        return SystemNotice(summary, detail, failed)
    }
    AGENT_NOTICE.matchEntire(detail)?.let { m ->
        val name = m.groupValues[1]
        val outcome = m.groupValues[2]
        val failed = FAILURE_HINT.containsMatchIn(outcome)
        val summary = when {
            failed -> "子 agent「$name」出错"
            outcome.contains("finished", ignoreCase = true) || outcome.contains("idle", ignoreCase = true) ->
                "子 agent「$name」已完成"
            else -> "子 agent「$name」有新状态"
        }
        return SystemNotice(summary, detail, failed)
    }
    val failed = FAILURE_HINT.containsMatchIn(detail)
    return SystemNotice(detail.lineSequence().firstOrNull().orEmpty().take(60), detail, failed)
}

/** Collapsed line above the user's bubble; tap to show the notices' original text. */
@Composable
internal fun SystemNoticesRow(notices: List<SystemNotice>, modifier: Modifier = Modifier) {
    if (notices.isEmpty()) return
    var expanded by rememberSaveable(notices) { mutableStateOf(false) }
    val anyFailure = remember(notices) { notices.any { it.isFailure } }
    val tint = if (anyFailure) GhColors.Yellow else GhColors.TextSecondary
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            color = GhColors.Surface,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clickable { expanded = !expanded }
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                val header = if (notices.size == 1) notices[0].summary else "${notices.size} 条系统通知"
                Text(
                    text = "🔔 $header ${if (expanded) "▴" else "▾"}",
                    fontSize = 11.sp,
                    color = tint,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (expanded) {
                    notices.forEach { notice ->
                        if (notices.size > 1) {
                            Text(
                                text = notice.summary,
                                fontSize = 11.sp,
                                color = if (notice.isFailure) GhColors.Yellow else GhColors.TextSecondary
                            )
                        }
                        Text(
                            text = notice.detail,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = GhColors.TextSecondary
                        )
                    }
                }
            }
        }
    }
}
