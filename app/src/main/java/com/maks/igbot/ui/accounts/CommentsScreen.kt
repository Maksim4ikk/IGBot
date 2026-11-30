package com.maks.igbot.ui.accounts

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maks.igbot.data.CommentsRepository
import com.maks.igbot.data.IgComment
import com.maks.igbot.ui.components.AppCard
import com.maks.igbot.ui.components.ConfirmDialog
import com.maks.igbot.ui.components.InfoNote

/**
 * «Отримані коментарі»: коментарі під постами основного акаунта, на які власник ще не відповів.
 * Біля кожного — «Відповісти» (випадкова відповідь із заготовлених), зверху — «Відповісти на всі» та «Оновити».
 */
@Composable
fun CommentsScreen(context: Context, onBack: () -> Unit) {
    val state by CommentsRepository.state.collectAsState()
    LaunchedEffect(Unit) { CommentsRepository.open(context) }

    var confirmAll by remember { mutableStateOf(false) }
    val n = state.comments.size
    val busy = state.loading || state.batch != null || state.busyIds.isNotEmpty()
    val noReplies = state.repliesCount == 0

    if (confirmAll) {
        ConfirmDialog(
            title = "Відповісти на $n коментарів?",
            text = "Бот по черзі відкриє кожен коментар у профілі й напише випадкову відповідь із ваших заготовок " +
                "(з @нікнеймом автора). Пауза між відповідями ${CommentsRepository.pauseText()}, разом приблизно " +
                "${CommentsRepository.estimateMinutes(n)} хв. Якщо Instagram заблокує дію — зупиниться сам. " +
                "Зупинити можна будь-коли; не закривайте застосунок до завершення.",
            confirmLabel = "Відповісти",
            onConfirm = {
                confirmAll = false
                CommentsRepository.replyAll(context)
            },
            onDismiss = { confirmAll = false },
            destructive = false
        )
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTopBar(
            title = "Отримані коментарі",
            subtitle = subtitleText(n, state.updatedAt),
            onBack = onBack
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { confirmAll = true },
                enabled = !busy && n > 0 && !noReplies,
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(if (n > 0) "Відповісти на всі (${formatCount(n)})" else "Відповісти на всі", maxLines = 1)
            }
            OutlinedButton(
                onClick = { CommentsRepository.refresh(context) },
                enabled = !busy,
                modifier = Modifier.height(48.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Оновити", maxLines = 1)
            }
        }

        if (state.loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                if (state.progress.isNotBlank()) state.progress else "Завантажую пости й коментарі…",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        state.batch?.let { b ->
            AppCard {
                Text("Відповідаю… ${b.done} із ${b.total}", fontWeight = FontWeight.SemiBold)
                LinearProgressIndicator(
                    progress = { if (b.total > 0) b.done.toFloat() / b.total else 0f },
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                )
                Text(
                    (if (b.nextInSec > 0) "Наступна відповідь через ${b.nextInSec} с" else "Пишу відповідь…") +
                        if (b.failed > 0) " · помилок: ${b.failed}" else "",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = { CommentsRepository.stopBatch() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Зупинити", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        if (noReplies) {
            InfoNote(
                "Спершу додайте заготовлені відповіді (кнопка «Заготовлені відповіді» у профілі) — без них відповідати нічим.",
                emoji = "⚠️"
            )
        }
        if (state.warning.isNotBlank()) {
            InfoNote(state.warning, emoji = "⚠️")
        }

        if (state.comments.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    when {
                        state.loading -> "Завантажую…"
                        state.updatedAt == 0L -> "Коментарі ще не завантажено — натисніть «Оновити»"
                        else -> "Немає коментарів без відповіді 🎉"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(state.comments, key = { it.id }) { c ->
                    CommentRow(
                        c = c,
                        busy = c.id in state.busyIds,
                        enabled = !busy && !noReplies,
                        onReply = { CommentsRepository.replyOne(context, c) },
                        onOpenProfile = { openInstagramProfile(context, c.username) },
                        onOpenPost = { openInstagramPost(context, c.code, c.kind, c.id) }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                }
            }
        }
    }
}

@Composable
private fun CommentRow(
    c: IgComment,
    busy: Boolean,
    enabled: Boolean,
    onReply: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenPost: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top) {
        // фото й нікнейм відкривають профіль в Instagram, текст коментаря — пост із цим коментарем
        Box(modifier = Modifier.clickable { onOpenProfile() }) {
            AccountAvatar(
                url = c.picUrl,
                letter = c.username.firstOrNull()?.uppercase() ?: "?",
                size = 40.dp
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                c.username,
                modifier = Modifier.clickable { onOpenProfile() },
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                if (c.text.isBlank()) "(без тексту)" else c.text,
                modifier = Modifier.clickable { onOpenPost() },
                fontSize = 14.sp,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis
            )
            Text(agoText(c.ts), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
        } else {
            OutlinedButton(onClick = onReply, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text("Відповісти", fontSize = 13.sp, maxLines = 1)
            }
        }
    }
}

private fun subtitleText(n: Int, updatedAt: Long): String =
    "Без відповіді: ${formatCount(n)}" + if (updatedAt > 0) " · оновлено ${agoText(updatedAt)}" else ""

private fun agoText(ts: Long): String {
    val s = System.currentTimeMillis() / 1000 - ts
    return when {
        s < 90 -> "щойно"
        s < 3600 -> "${s / 60} хв тому"
        s < 86400 -> "${s / 3600} год тому"
        else -> "${s / 86400} дн тому"
    }
}
