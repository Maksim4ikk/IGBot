package com.maks.igbot.ui.accounts

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maks.igbot.data.CommentsRepository
import com.maks.igbot.ui.components.ConfirmDialog
import com.maks.igbot.ui.components.InfoNote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_REPLY_LEN = 500

/** Один рядок, не довше ліміту; не розрізає емодзі (сурогатну пару) на межі. */
private fun limitReply(s: String): String {
    val flat = s.replace('\n', ' ')
    if (flat.length <= MAX_REPLY_LEN) return flat
    var end = MAX_REPLY_LEN
    if (Character.isHighSurrogate(flat[end - 1])) end--
    return flat.substring(0, end)
}

/**
 * «Заготовлені відповіді»: до 100 фраз, одна фраза — одне поле. Бот обирає з них випадкову, коли відповідає
 * на коментар. Зберігаються кнопкою «Зберегти»; при виході з незбереженими змінами питає підтвердження.
 */
@Composable
fun RepliesScreen(context: Context, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val replies = remember { mutableStateListOf<String>() }
    var saved by remember { mutableStateOf<List<String>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var askDiscard by remember { mutableStateOf(false) }
    val max = CommentsRepository.MAX_REPLIES

    LaunchedEffect(Unit) {
        val list = withContext(Dispatchers.IO) {
            try {
                CommentsRepository.loadReplies(context)
            } catch (e: Exception) {
                emptyList()
            }
        }
        replies.clear()
        replies.addAll(list)
        saved = list
        loaded = true
    }

    val dirty = loaded && replies.toList() != saved
    val filled = replies.count { it.isNotBlank() }

    BackHandler(enabled = dirty) { askDiscard = true }

    if (askDiscard) {
        ConfirmDialog(
            title = "Вийти без збереження?",
            text = "Є незбережені зміни — вони пропадуть.",
            confirmLabel = "Вийти",
            onConfirm = {
                askDiscard = false
                onBack()
            },
            onDismiss = { askDiscard = false }
        )
    }

    fun save() {
        val cleaned = replies.map { it.trim() }.filter { it.isNotEmpty() }.take(max)
        scope.launch {
            saving = true
            val ok = withContext(Dispatchers.IO) {
                try {
                    CommentsRepository.saveReplies(context, cleaned)
                } catch (e: Exception) {
                    false
                }
            }
            saving = false
            if (ok) {
                replies.clear()
                replies.addAll(cleaned)
                saved = cleaned
                Toast.makeText(context, "Збережено: ${cleaned.size}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Не вдалося зберегти", Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTopBar(
            title = "Заготовлені відповіді",
            subtitle = "$filled із $max · бот обирає випадкову",
            onBack = { if (dirty) askDiscard = true else onBack() }
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                onClick = {
                    replies.add(0, "")
                    scope.launch { listState.animateScrollToItem(0) }
                },
                enabled = loaded && replies.size < max,
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Додати", maxLines = 1)
            }
            Button(
                onClick = { save() },
                enabled = loaded && dirty && !saving,
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(if (saving) "Зберігаю…" else "Зберегти", maxLines = 1)
            }
        }

        InfoNote(
            "Бот відповідає випадковою з цих фраз і на початку додає @нікнейм автора коментаря. " +
                "Пишіть різні варіанти: однакові відповіді підряд Instagram вважає спамом."
        )

        if (loaded && replies.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Поки немає жодної відповіді — натисніть «Додати»",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp
                )
            }
        }

        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
            itemsIndexed(replies) { index, value ->
                OutlinedTextField(
                    value = value,
                    onValueChange = { if (index < replies.size) replies[index] = limitReply(it) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    placeholder = { Text("Відповідь ${index + 1}") },
                    trailingIcon = {
                        IconButton(onClick = { if (index < replies.size) replies.removeAt(index) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Видалити")
                        }
                    },
                    maxLines = 4,
                    shape = RoundedCornerShape(14.dp)
                )
            }
        }
    }
}
