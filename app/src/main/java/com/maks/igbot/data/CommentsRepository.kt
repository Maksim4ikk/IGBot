package com.maks.igbot.data

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/** Коментар під постом основного акаунта, на який власник ще не відповів. */
data class IgComment(
    val id: String,
    val mediaPk: String,
    val code: String,
    /** "p" | "reel" — від цього залежить адреса сторінки коментарів. */
    val kind: String,
    val username: String,
    val picUrl: String,
    val text: String,
    /** Секунди Unix. */
    val ts: Long
)

data class ReplyBatchState(val total: Int, val done: Int, val failed: Int, val nextInSec: Int = 0)

data class CommentsUiState(
    val comments: List<IgComment> = emptyList(),
    val username: String = "",
    val updatedAt: Long = 0L,
    val loading: Boolean = false,
    val progress: String = "",
    val warning: String = "",
    /** Скільки заготовлених відповідей збережено (-1 — ще не читали). */
    val repliesCount: Int = -1,
    val busyIds: Set<String> = emptySet(),
    val batch: ReplyBatchState? = null
)

/**
 * Єдине місце, що тримає дані екрана «Отримані коментарі» (як FriendsRepository для підписників): власний scope,
 * тому оновлення чи «Відповісти на всі» не обриваються при перемиканні вкладок. Усі виклики Python — з Dispatchers.IO.
 */
object CommentsRepository {
    const val MAX_REPLIES = 100

    /** Пауза між відповідями при «Відповісти на всі»: багато однакових дій підряд Instagram вважає спамом. */
    private const val BATCH_PAUSE_MIN_MS = 35_000L
    private const val BATCH_PAUSE_MAX_MS = 75_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(CommentsUiState())
    val state: StateFlow<CommentsUiState> = _state.asStateFlow()

    /** Одноразові повідомлення для Toast. */
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    /** Відповіді пишуться строго по одній. */
    private val replyMutex = Mutex()

    @Volatile
    private var refreshJob: Job? = null

    @Volatile
    private var batchJob: Job? = null

    private fun emit(text: String) {
        _events.tryEmit(text)
    }

    private fun py(app: Context): PyObject {
        BotEngine.ensureInit(app)
        return Python.getInstance().getModule("igbot_engine")
    }

    /** Для тексту підтвердження: «35–75 с». */
    fun pauseText(): String = "${BATCH_PAUSE_MIN_MS / 1000}–${BATCH_PAUSE_MAX_MS / 1000} с"

    /** Орієнтовно хвилин на n відповідей (пауза + ~15 с на саму відповідь). */
    fun estimateMinutes(n: Int): Int {
        val avgSec = (BATCH_PAUSE_MIN_MS + BATCH_PAUSE_MAX_MS) / 2000 + 15
        return (n * avgSec / 60).toInt().coerceAtLeast(1)
    }

    // ── завантаження ────────────────────────────────────────────────
    /** Показати збережений список; якщо його ще немає — завантажити з Instagram. */
    fun open(context: Context) {
        val app = context.applicationContext
        scope.launch {
            try {
                refreshReplyCount(app)
            } catch (_: Exception) {
            }
            if (refreshJob?.isActive == true || batchJob?.isActive == true) return@launch
            val cached = try {
                cachedJson(app)
            } catch (e: Exception) {
                null
            }
            if (cached == null) {
                refresh(app)
            } else {
                val snap = parse(cached)
                val cur = _state.value
                if (cur.username != snap.username || cur.updatedAt != snap.updatedAt) apply(snap)
            }
        }
    }

    /** Повне оновлення: пости акаунта → коментарі → ті, на які ще не відповіли. Кілька хвилин на великих акаунтах. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        if (refreshJob?.isActive == true || batchJob?.isActive == true) return
        refreshJob = scope.launch {
            _state.update { it.copy(loading = true, progress = "Підключаюсь…", warning = "") }
            val poll = launch {
                while (isActive) {
                    delay(1000)
                    try {
                        val p = JSONObject(py(app).callAttr("comments_progress").toString())
                        val done = p.optInt("done")
                        val total = p.optInt("total")
                        val text = buildString {
                            append(p.optString("phase"))
                            if (done > 0) {
                                append(": ").append(done)
                                if (total > 0) append(" / ").append(total)
                            }
                        }
                        _state.update { it.copy(progress = text) }
                    } catch (_: Exception) {
                    }
                }
            }
            try {
                val res = JSONObject(py(app).callAttr("comments_refresh").toString())
                if (res.optBoolean("ok")) {
                    cachedJson(app)?.let { apply(parse(it)) }
                } else {
                    emit(res.optString("error", "Не вдалося оновити"))
                }
            } catch (e: Exception) {
                emit("Помилка: ${e.message}")
            } finally {
                poll.cancel()
                _state.update { it.copy(loading = false, progress = "") }
            }
        }
    }

    private class Snapshot(
        val username: String,
        val updatedAt: Long,
        val warning: String,
        val comments: List<IgComment>
    )

    private fun cachedJson(app: Context): JSONObject? {
        val raw = py(app).callAttr("comments_get_cached").toString()
        return if (raw.isBlank()) null else JSONObject(raw)
    }

    private fun parse(o: JSONObject): Snapshot {
        val arr = o.optJSONArray("comments") ?: JSONArray()
        val list = List(arr.length()) { i ->
            val c = arr.getJSONObject(i)
            IgComment(
                id = c.optString("id"),
                mediaPk = c.optString("pk"),
                code = c.optString("code"),
                kind = c.optString("k", "p"),
                username = c.optString("user"),
                picUrl = c.optString("pic"),
                text = c.optString("text"),
                ts = c.optLong("ts")
            )
        }
        return Snapshot(o.optString("username"), o.optLong("updated_at"), o.optString("warning"), list.distinctBy { it.id })
    }

    private fun apply(s: Snapshot) {
        _state.update {
            it.copy(comments = s.comments, username = s.username, updatedAt = s.updatedAt, warning = s.warning)
        }
    }

    // ── заготовлені відповіді (блокуючі виклики — з Dispatchers.IO) ──
    fun loadReplies(context: Context): List<String> {
        val o = JSONObject(py(context.applicationContext).callAttr("replies_get").toString())
        val a = o.optJSONArray("replies") ?: return emptyList()
        return List(a.length()) { a.optString(it) }
    }

    fun saveReplies(context: Context, replies: List<String>): Boolean {
        val arr = JSONArray()
        for (r in replies) arr.put(r)
        val payload = JSONObject().put("replies", arr).toString()
        val res = JSONObject(py(context.applicationContext).callAttr("replies_save", payload).toString())
        val ok = res.optBoolean("ok")
        if (ok) _state.update { it.copy(repliesCount = res.optInt("count")) }
        return ok
    }

    private fun refreshReplyCount(app: Context) {
        val n = loadReplies(app).size
        _state.update { it.copy(repliesCount = n) }
    }

    // ── відповіді ───────────────────────────────────────────────────
    /** Один коментар: випадкова заготовка, відповідь пише WebView. Успішний коментар зникає зі списку. */
    fun replyOne(context: Context, c: IgComment) {
        val app = context.applicationContext
        val st = _state.value
        if (st.loading || st.batch != null || st.busyIds.isNotEmpty()) return
        if (st.repliesCount == 0) {
            emit("Спершу додайте заготовлені відповіді")
            return
        }
        _state.update { it.copy(busyIds = it.busyIds + c.id) }
        scope.launch {
            try {
                val res = replyMutex.withLock { act(app, c) }
                val status = res.optString("status")
                if (status != "ok") emit(failText(status, res.optString("detail")))
            } finally {
                _state.update { it.copy(busyIds = it.busyIds - c.id) }
            }
        }
    }

    private fun act(app: Context, c: IgComment): JSONObject {
        val res = try {
            JSONObject(
                py(app).callAttr("comment_reply", c.id, c.mediaPk, c.code, c.kind, c.username, c.text).toString()
            )
        } catch (e: Exception) {
            JSONObject().put("status", "error").put("detail", e.message ?: "помилка")
        }
        if (res.optString("status") == "ok") {
            _state.update { s -> s.copy(comments = s.comments.filterNot { it.id == c.id }) }
        }
        return res
    }

    /**
     * Відповісти на всі коментарі зі списку (від нових до старих). Між відповідями випадкова пауза; зупиняється сама
     * при блокуванні Instagram, 429, виході з сесії, непідтвердженій публікації або 3 помилках поспіль.
     */
    fun replyAll(context: Context) {
        val app = context.applicationContext
        val st = _state.value
        if (batchJob?.isActive == true || st.loading || st.busyIds.isNotEmpty()) return
        if (st.repliesCount == 0) {
            emit("Спершу додайте заготовлені відповіді")
            return
        }
        val queue = st.comments.toList()
        if (queue.isEmpty()) {
            emit("Немає коментарів без відповіді")
            return
        }
        batchJob = scope.launch {
            var done = 0
            var failed = 0
            var streak = 0
            var note = ""
            _state.update { it.copy(batch = ReplyBatchState(queue.size, 0, 0)) }
            try {
                for ((i, c) in queue.withIndex()) {
                    ensureActive()
                    _state.update { it.copy(busyIds = it.busyIds + c.id) }
                    val res = replyMutex.withLock { act(app, c) }
                    _state.update { it.copy(busyIds = it.busyIds - c.id) }
                    when (val s = res.optString("status")) {
                        "ok" -> {
                            done++
                            streak = 0
                        }
                        "blocked", "rate_limited", "login", "no_replies", "unconfirmed" -> {
                            note = stopReason(s)
                            break
                        }
                        else -> {
                            failed++
                            streak++
                            if (streak >= 3) {
                                note = "3 помилки поспіль: ${res.optString("detail")}"
                                break
                            }
                        }
                    }
                    _state.update { it.copy(batch = ReplyBatchState(queue.size, done, failed)) }
                    if (i < queue.lastIndex) pause(Random.nextLong(BATCH_PAUSE_MIN_MS, BATCH_PAUSE_MAX_MS))
                }
            } catch (e: CancellationException) {
                note = "Зупинено вами."
                throw e
            } finally {
                _state.update { it.copy(batch = null, busyIds = emptySet()) }
                emit(
                    "Відповідей надіслано: $done" +
                        (if (failed > 0) ", помилок: $failed" else "") +
                        (if (note.isNotEmpty()) ". $note" else "")
                )
            }
        }
    }

    fun stopBatch() {
        batchJob?.cancel()
    }

    /** Пауза з відліком у стані (щоб було видно, що застосунок не завис). */
    private suspend fun pause(ms: Long) {
        var left = ms
        while (left > 0) {
            val sec = ((left + 999) / 1000).toInt()
            _state.update { s -> s.batch?.let { s.copy(batch = it.copy(nextInSec = sec)) } ?: s }
            val step = minOf(1000L, left)
            delay(step)
            left -= step
        }
        _state.update { s -> s.batch?.let { s.copy(batch = it.copy(nextInSec = 0)) } ?: s }
    }

    private fun failText(status: String, detail: String): String = when (status) {
        "blocked" -> "Instagram заблокував дію (Action Block). Зачекайте кілька годин."
        "rate_limited" -> "Забагато запитів (429). Спробуйте пізніше."
        "login" -> "Сесія недійсна — увійдіть в акаунт знову."
        "no_replies" -> "Спершу додайте заготовлені відповіді"
        "unconfirmed" -> "Не вдалося підтвердити, чи опубліковано відповідь. Натисніть «Оновити» — список покаже, як є насправді."
        else -> "Не вдалося відповісти: $detail"
    }

    private fun stopReason(status: String): String = when (status) {
        "blocked" -> "Instagram заблокував дію (Action Block) — зупинено. Зачекайте кілька годин."
        "rate_limited" -> "Забагато запитів (429) — зупинено. Спробуйте пізніше."
        "no_replies" -> "Немає заготовлених відповідей."
        "unconfirmed" -> "Не вдалося підтвердити публікацію — зупинено. Натисніть «Оновити» й перевірте список."
        else -> "Сесія недійсна — увійдіть в акаунт знову."
    }
}
