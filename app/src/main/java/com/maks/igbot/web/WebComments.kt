package com.maks.igbot.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Відповідь на коментар під постом основного акаунта у спільному WebView: відкриває сторінку коментарів
 * https://www.instagram.com/p/<код>/comments/, знаходить коментар, натискає «Відповісти», вставляє текст і
 * натискає «Опублікувати» — як людина (так само працюють лайк і підписка).
 *
 * Викликається з Python: request(...) — запит до API зсередини WebView (igbot/instagram_client.py, коли Instagram
 * віддає HTML); reply(...) / listPosts(...) / readComments(...) — запасний шлях igbot/comments.py через сторінки.
 *
 * Повертає JSON {"status": ..., "detail": ...}.
 * status: ok | blocked | login | no_button | not_confirmed | timeout | error
 *   no_button — на сторінці не знайшлося коментаря, кнопки «Відповісти», поля чи «Опублікувати»
 *               (Python тоді пробує HTTP-запит). Підписи кнопок потрапляють у `detail` — журнал «Події».
 *   not_confirmed — «Опублікувати» натиснули, але поле не очистилось: відповідь могла і не з'явитись.
 * Спільний mutex WebSession серіалізує дію з воркером і парсером.
 */
object WebComments {
    private val CODE_RE = Regex("[A-Za-z0-9_-]{8,15}")
    private val ID_RE = Regex("[0-9]{5,25}")
    private val USERNAME_RE = Regex("[A-Za-z0-9._]{1,30}")
    private const val BASE = "https://www.instagram.com"
    private const val MAX_FIND_ROUNDS = 70
    private const val STAGNANT_LIMIT = 6
    private const val MAX_POST_ROUNDS = 120
    private const val MAX_READ_ROUNDS = 90
    private var fetchWv: android.webkit.WebView? = null
    private var fetchSid = ""
    private var fetchMode = ""

    /** Настільний User-Agent: частина REST-маршрутів Instagram (стрічка постів, коментарі, web_profile_info) віддає
     *  JSON лише йому, а мобільному — HTML зі сторінкою 404. Саме тому запити з мобільним UA «не працювали». */
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private val DESKTOP_FIRST = listOf(
        "/api/v1/feed/", "/api/v1/users/web_profile_info", "/api/v1/media/", "/api/v1/web/",
        "/api/v1/accounts/", "/api/v1/discover/"
    )
    private var desktopWorks = false
    private val uaPref = HashMap<String, String>() // ключ маршруту -> "d" | "m": який UA вже віддавав JSON
    private const val SCROLL_DOWN = "window.scrollTo(0, document.documentElement.scrollHeight || document.body.scrollHeight); 'ok'"

    /** kind = "p" | "reel" (від цього залежить адреса сторінки коментарів). Блокує потік Python до кінця. */
    @JvmStatic
    fun reply(
        code: String, kind: String, commentId: String, username: String, commentText: String,
        replyText: String, userAgent: String, cookiesJson: String
    ): String = guarded {
        doReply(code, kind, commentId, username, commentText, replyText, userAgent, cookiesJson)
    }

    /**
     * Усі пости профілю: відкриває сторінку профілю, прокручує її й збирає коди.
     * -> {"status": ok|unknown|login|timeout|error, "detail": ..., "codes": "КОД:p,КОД:reel,...", "complete": true|false}
     * complete — список закінчився (нових постів більше не підвантажується), а не зупинились на ліміті maxPosts.
     */
    @JvmStatic
    fun listPosts(username: String, maxPosts: Int, userAgent: String, cookiesJson: String): String =
        guarded { doListPosts(username, maxPosts, userAgent, cookiesJson) }

    /**
     * Коментарі верхнього рівня під постом зі сторінки коментарів: підвантажує все до кінця, розгортає «переглянути
     * відповіді» й повертає {"status": ok|unknown|login|timeout|error, "detail": ..., "comments": [...], "pending": N}.
     * Коментар: id, user, text, ts, pic, answered (серед відповідей є відповідь `me`), collapsed (відповіді не вдалося
     * розгорнути — невідомо, чи відповідали), own (написав сам `me`). unknown — сторінка не відрисувалась.
     */
    @JvmStatic
    fun readComments(code: String, kind: String, me: String, userAgent: String, cookiesJson: String): String =
        guarded { doRead(code, kind, me, userAgent, cookiesJson) }

    /**
     * HTTP-запит до API Instagram зсередини WebView — справжній браузерний відбиток. Викликається з Python
     * (WebInstaClient._web_req), коли звичайний запит отримав HTML / 404 / 429.
     * Спершу пробує app id, що спрацював минулого разу (prefer), потім знайдений на сторінці, потім обидва відомі
     * (мобільний сайт / настільний). -> {"ok": true, "status": 200, "ctype": ..., "text": ..., "appId": ..., "note": ...}
     * або {"status": "timeout|error", "detail": ...}.
     */
    @JvmStatic
    fun request(
        method: String, path: String, body: String, userAgent: String, cookiesJson: String, uid: String, prefer: String
    ): String = guarded {
        try {
            doRequest(method, path, body, userAgent, cookiesJson, uid, prefer)
        } finally {
            restoreUa(userAgent)
        }
    }

    private fun guarded(block: suspend () -> String): String =
        try {
            runBlocking(Dispatchers.IO) { WebSession.mutex.withLock { block() } }
        } catch (e: Exception) {
            result("error", "${e::class.simpleName}: ${e.message}")
        }

    private suspend fun doReply(
        code: String, kind: String, commentId: String, username: String, commentText: String,
        replyText: String, ua: String, cookiesJson: String
    ): String {
        if (!CODE_RE.matches(code)) return result("error", "невірний код поста: $code")
        if (!ID_RE.matches(commentId)) return result("error", "невірний id коментаря: $commentId")
        val uname = username.trim().trimStart('@')
        if (!USERNAME_RE.matches(uname)) return result("error", "невірний нікнейм: $uname")
        val reply = clean(replyText).trim()
        if (reply.isEmpty()) return result("error", "порожня відповідь")

        val seg = if (kind == "reel") "reel" else "p"
        val wv = WebSession.open("$BASE/$seg/$code/comments/", ua, cookiesJson)
            ?: return result("timeout", "сторінка коментарів не завантажилась за 30 с")

        val cfg = JSONObject().put("id", commentId).put("uname", uname).put("snip", clean(commentText)).put("reply", reply)
            .put("code", code)

        // 1) шукаємо коментар; список підвантажується прокруткою, тому гортаємо, поки він не з'явиться
        val locate = CommentScripts.build(cfg, CommentScripts.LOCATE)
        var st = JSONObject()
        var found = false
        var best = 0
        var stagnant = 0
        for (round in 1..MAX_FIND_ROUNDS) {
            delay(if (round == 1) 2500L else 1400L)
            st = WebSession.evalJson(wv, locate)
            val s = st.optString("status")
            if (s == "login") return result("login", detail(st))
            if (s == "wrong_page") return result("no_button", "відкрилась не та сторінка (очікували пост $code): ${detail(st)}")
            if (s == "found") {
                found = true
                break
            }
            val cnt = st.optInt("count", 0)
            if (cnt > best) {
                best = cnt
                stagnant = 0
            } else if (best > 0) {
                stagnant++
            }
            if (stagnant >= STAGNANT_LIMIT || (best == 0 && round >= 15)) break
            WebSession.evalJs(wv, WebScripts.SCROLL_JS)
        }
        if (!found) return result("no_button", "коментар не знайдено на сторінці (бачу коментарів: $best): ${detail(st)}")

        // 2) «Відповісти» під коментарем
        st = WebSession.evalJson(wv, CommentScripts.build(cfg, CommentScripts.CLICK_REPLY))
        when (st.optString("status")) {
            "clicked" -> Unit
            "login" -> return result("login", detail(st))
            "wrong_page" -> return result("no_button", "відкрилась не та сторінка (очікували пост $code): ${detail(st)}")
            "mismatch" -> return result("no_button", "під цим id інший автор — не відповідаю: ${detail(st)}")
            else -> return result("no_button", "кнопки «Відповісти» не знайдено: ${detail(st)}")
        }
        delay(Random.nextLong(900L, 1700L))

        // 2b) Режим відповіді має ввімкнутись, інакше текст піде ЗВИЧАЙНИМ коментарем під постом, а не відповіддю
        val mode = CommentScripts.build(cfg, CommentScripts.REPLYMODE)
        var engaged = false
        for (attempt in 1..2) {
            for (i in 1..6) {
                delay(450L)
                st = WebSession.evalJson(wv, mode)
                if (st.optBoolean("engaged")) {
                    engaged = true
                    break
                }
            }
            if (engaged) break
            if (attempt == 1) { // другий спосіб натискання: повна послідовність подій вказівника
                val alt = JSONObject(cfg.toString()).put("alt", true)
                st = WebSession.evalJson(wv, CommentScripts.build(alt, CommentScripts.CLICK_REPLY))
                delay(600L)
            }
        }
        if (!engaged) return result("no_button", "режим відповіді не ввімкнувся — звичайний коментар не публікую: ${detail(st)}")

        // 2c) Охоронець: запит на публікацію піде лише якщо містить id цього коментаря (відповідь гілкою),
        // звичайний коментар під постом сторінка не відправить узагалі.
        WebSession.evalJs(wv, CommentScripts.build(cfg, CommentScripts.GUARD))

        // 3) текст у полі коментаря (Instagram сам ставить туди @нік)
        val fill = CommentScripts.build(cfg, CommentScripts.FILL)
        var filled = false
        for (i in 1..6) {
            st = WebSession.evalJson(wv, fill)
            val s = st.optString("status")
            if (s == "login") return result("login", detail(st))
            if (s == "filled") {
                filled = true
                break
            }
            delay(800L)
        }
        if (!filled) return result("no_button", "поле коментаря не знайдено: ${detail(st)}")

        // 4) «Опублікувати» (кнопка активується не одразу — React має побачити текст)
        delay(Random.nextLong(600L, 1300L))
        val submit = CommentScripts.build(cfg, CommentScripts.SUBMIT)
        var clicked = false
        for (i in 1..6) {
            st = WebSession.evalJson(wv, submit)
            if (st.optString("status") == "clicked") {
                clicked = true
                break
            }
            delay(700L)
        }
        if (!clicked) return result("no_button", "кнопку «Опублікувати» не знайдено: ${detail(st)}")

        // 5) успіх — поле очистилось після публікації
        val stateJs = CommentScripts.build(cfg, CommentScripts.STATE)
        val guardJs = CommentScripts.build(cfg, CommentScripts.GUARDLOG)
        for (i in 1..12) {
            delay(1000L)
            val g = WebSession.evalJson(wv, guardJs)
            if (g.optBoolean("blocked")) {
                return result("no_button", "публікацію зупинено: запит не є відповіддю на коментар (${detail(g)})")
            }
            st = WebSession.evalJson(wv, stateJs)
            if (st.optBoolean("done")) {
                delay(Random.nextLong(800L, 1600L))
                return result("ok", "")
            }
        }
        return if (st.optBoolean("blocked")) result("blocked", detail(st)) else result("not_confirmed", detail(st))
    }

    private fun sidOf(cookiesJson: String): String =
        try {
            JSONObject(cookiesJson).optString("sessionid")
        } catch (e: Exception) {
            ""
        }

    private fun routeKey(path: String): String = path.substringBefore('?').replace(Regex("\\d{5,}"), "#")

    private fun looksJson(text: String): Boolean {
        val t = text.trimStart()
        return t.startsWith("{") || t.startsWith("[")
    }

    private fun uaMismatch(text: String): Boolean = text.contains("useragent mismatch", ignoreCase = true)

    /** Один запит у сторінці Instagram із заданим UA; сторінка перевикористовується, поки UA й акаунт збігаються. */
    private suspend fun fetchOnce(
        mode: String, useUa: String, m: String, path: String, body: String,
        cookiesJson: String, uid: String, prefer: String
    ): JSONObject {
        val sid = sidOf(cookiesJson)
        var page = fetchWv
        var ready = false
        if (page != null && sid.isNotEmpty() && sid == fetchSid && fetchMode == mode) {
            val probe = try {
                WebSession.evalJson(
                    page,
                    "JSON.stringify({o: location.origin, c: document.cookie.indexOf('ds_user_id=' + " +
                        JSONObject.quote(uid) + ") >= 0, u: navigator.userAgent})"
                )
            } catch (e: Exception) {
                JSONObject()
            }
            ready = probe.optString("o") == BASE && probe.optBoolean("c") &&
                probe.optString("u").startsWith(useUa.take(30))
        }
        if (!ready) {
            page = WebSession.open("$BASE/", useUa, cookiesJson)
                ?: return fail("timeout", "Instagram не завантажився за 30 с")
            fetchWv = page
            fetchSid = sid
            fetchMode = mode
            delay(2500L) // дати SPA завантажитись: звідти беремо www-claim і налаштування
            // UA мав застосуватись у WebSession.open; якщо ні — виставляємо самі й перезавантажуємо
            val now = try {
                WebSession.evalJson(page, "JSON.stringify({u: navigator.userAgent})").optString("u")
            } catch (e: Exception) {
                ""
            }
            if (!now.startsWith(useUa.take(30))) {
                val wv0 = page
                withContext(Dispatchers.Main) {
                    wv0.settings.userAgentString = useUa
                    wv0.loadUrl("$BASE/")
                }
                delay(4500L)
            }
        }
        val wv = page ?: return fail("timeout", "WebView недоступний")

        val cfg = JSONObject().put("m", m).put("p", path).put("b", body).put("prefer", prefer)
            .put("mobile", mode == "m" && useUa.contains("Mobile", ignoreCase = true))
        WebSession.evalJs(wv, CommentScripts.build(cfg, CommentScripts.FETCH))
        var st = JSONObject()
        var waited = 0
        while (waited < 45_000) {
            delay(300L)
            waited += 300
            st = WebSession.evalJson(wv, "JSON.stringify(window.__igbF || {pending: true})")
            if (!st.optBoolean("pending")) break
        }
        if (st.optBoolean("pending") || st.length() == 0) return fail("timeout", "відповідь на запит не прийшла за 45 с")
        return JSONObject()
            .put("ok", true)
            .put("status", st.optInt("status"))
            .put("ctype", clean(st.optString("ctype")))
            .put("text", clean(st.optString("text")))
            .put("appId", clean(st.optString("appId")))
            .put("note", clean(st.optString("note")))
    }

    private suspend fun doRequest(
        method: String, path: String, body: String, ua: String, cookiesJson: String, uid: String, prefer: String
    ): String {
        val m = method.uppercase()
        if (m != "GET" && m != "POST") return result("error", "метод $m не підтримується")
        if (!path.startsWith("/api/") && !path.startsWith("/graphql/")) return result("error", "шлях має починатись з /api/: $path")

        // Порядок UA: той, що вже віддавав JSON для цього маршруту; інакше — настільний для «настільних» маршрутів
        // (або якщо він хоч раз спрацював), інакше мобільний. Якщо перший не дав JSON — пробуємо другий.
        val key = routeKey(path)
        val pref = uaPref[key]
        val desktopFirst = pref == "d" || (pref != "m" && (desktopWorks || DESKTOP_FIRST.any { path.startsWith(it) }))
        val order = if (desktopFirst) listOf("d", "m") else listOf("m", "d")
        val notes = ArrayList<String>()
        var last = JSONObject()
        for (mode in order) {
            val r = fetchOnce(mode, if (mode == "d") DESKTOP_UA else ua, m, path, body, cookiesJson, uid, prefer)
            if (!r.optBoolean("ok")) {
                notes.add("$mode:${r.optString("status")}")
                last = r
                continue
            }
            val text = r.optString("text")
            val status = r.optInt("status")
            if (looksJson(text) && !(status >= 400 && uaMismatch(text))) {
                uaPref[key] = mode
                if (mode == "d") desktopWorks = true
                return r.put("ua", mode).toString()
            }
            val kind = if (looksJson(text)) "json" else "html"
            notes.add("$mode:$status/$kind")
            last = r
        }
        // жоден UA не дав JSON: короткий підсумок для журналу
        last.put("ua", "")
        last.put("note", notes.joinToString(" | "))
        if (!last.optBoolean("ok")) last.put("detail", notes.joinToString(" | ") + " " + last.optString("detail"))
        return last.toString()
    }

    /** Після настільного запиту повертаємо WebView звичний User-Agent (діє на наступну навігацію) — щоб воркер і парсер
     *  далі відкривали сторінки так, як завжди. */
    private suspend fun restoreUa(ua: String) {
        val w = fetchWv ?: return
        try {
            withContext(Dispatchers.Main) { w.settings.userAgentString = ua }
        } catch (e: Exception) {
            // не критично
        }
    }

    private suspend fun doListPosts(username: String, maxPosts: Int, ua: String, cookiesJson: String): String {
        val uname = username.trim().trimStart('@')
        if (!USERNAME_RE.matches(uname)) return result("error", "невірний нікнейм: $uname")
        val wv = WebSession.open("$BASE/$uname/", ua, cookiesJson)
            ?: return result("timeout", "сторінка профілю не завантажилась за 30 с")
        val script = CommentScripts.build(JSONObject(), CommentScripts.POSTS)
        val want = maxPosts.coerceIn(1, 1000)
        var st = JSONObject()
        var best = 0
        var codes = ""
        var stagnant = 0
        var complete = false
        for (round in 1..MAX_POST_ROUNDS) {
            delay(if (round == 1) 3000L else 1800L)
            st = WebSession.evalJson(wv, script)
            if (st.optString("status") == "login") return result("login", detail(st))
            val cnt = st.optInt("count", 0)
            if (cnt > best) {
                best = cnt
                codes = st.optString("codes")
                stagnant = 0
            } else if (best > 0) {
                stagnant++
            }
            if (best >= want) break
            if (stagnant >= 3) {
                complete = true
                break
            }
            if (best == 0 && round >= 8) break
            WebSession.evalJs(wv, SCROLL_DOWN)
        }
        val ok = codes.isNotBlank()
        return JSONObject()
            .put("status", if (ok) "ok" else "unknown")
            .put("detail", if (ok) "" else clean(detail(st)))
            .put("codes", clean(codes))
            .put("complete", complete)
            .toString()
    }

    private suspend fun doRead(code: String, kind: String, me: String, ua: String, cookiesJson: String): String {
        if (!CODE_RE.matches(code)) return result("error", "невірний код поста: $code")
        val meUser = me.trim().trimStart('@')
        if (meUser.isNotEmpty() && !USERNAME_RE.matches(meUser)) return result("error", "невірний нікнейм: $meUser")
        val cfg = JSONObject().put("me", meUser)
        val expand = CommentScripts.build(cfg, CommentScripts.EXPAND)

        var st = JSONObject()
        var rendered = false
        var rounds = 0
        var clicks = 0
        var wv: android.webkit.WebView? = null
        // для рілсів спершу /reel/…, а якщо така сторінка не відрисувалась — звичайна /p/…
        for (seg in if (kind == "reel") listOf("reel", "p") else listOf("p")) {
            wv = WebSession.open("$BASE/$seg/$code/comments/", ua, cookiesJson)
                ?: return result("timeout", "сторінка коментарів не завантажилась за 30 с")
            var last = -1
            var stagnant = 0
            for (round in 1..MAX_READ_ROUNDS) {
                rounds++
                delay(if (round == 1) 2500L else 1400L)
                st = WebSession.evalJson(wv, expand)
                clicks += st.optInt("clicked", 0)
                if (st.optString("status") == "login") return result("login", detail(st))
                if (st.optBoolean("rendered")) rendered = true
                val count = st.optInt("count", 0)
                if (count > last) {
                    last = count
                    stagnant = 0
                } else {
                    stagnant++
                }
                val settled = st.optInt("clicked", 0) == 0 && stagnant >= 5
                if (settled && (rendered || round >= 8)) break
                if (stagnant >= 12) break
            }
            if (rendered) break
        }
        val page = wv ?: return result("timeout", "сторінка коментарів не завантажилась")
        if (!rendered) return result("unknown", "сторінка коментарів не відрисувалась: ${detail(st)}")
        // є позначки часу (підпис + щось ще), а посилань /c/<id>/ немає — розмітка інша, ніж очікуємо: краще
        // повідомити, ніж мовчки показати «коментарів немає»
        if (st.optInt("count", 0) == 0 && st.optInt("times", 0) >= 2) {
            return result("unknown", "на сторінці є позначки часу, але немає посилань /c/<id>/ — інша розмітка: ${detail(st)}")
        }

        val read = WebSession.evalJson(page, CommentScripts.build(cfg, CommentScripts.READ))
        if (read.optString("status") != "ok") return result(read.optString("status", "unknown"), detail(read))
        val src = read.optJSONArray("comments") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val c = src.optJSONObject(i) ?: continue
            out.put(
                JSONObject()
                    .put("id", clean(c.optString("id")))
                    .put("user", clean(c.optString("user")))
                    .put("text", clean(c.optString("text")))
                    .put("ts", c.optLong("ts"))
                    .put("pic", clean(c.optString("pic")))
                    .put("answered", c.optBoolean("answered"))
                    .put("collapsed", c.optBoolean("collapsed"))
                    .put("own", c.optBoolean("own"))
            )
        }
        return JSONObject()
            .put("status", "ok")
            .put("detail", "")
            .put("comments", out)
            .put("pending", st.optInt("pending", 0))
            .put(
                "diag",
                clean(
                    "rounds=$rounds clicks=$clicks count=${st.optInt("count")} top=${st.optInt("top")} " +
                        "times=${st.optInt("times")} vis=${st.optString("vis")} vp=${st.optString("vp")} " +
                        "sh=${st.optString("sh")} tail=${st.optString("tail")}"
                )
            )
            .toString()
    }

    private fun detail(st: JSONObject): String =
        listOf("status", "how", "title", "path", "count", "top", "times", "rendered", "pending", "hasReply", "hasInput", "engaged", "user", "ph", "seen", "okCount", "url", "keys", "labels", "val", "value", "err")
            .mapNotNull { k -> st.optString(k).takeIf { it.isNotEmpty() }?.let { "$k=$it" } }
            .joinToString(" ")

    private fun fail(status: String, detail: String): JSONObject =
        JSONObject().put("status", status).put("detail", clean(detail))

    private fun result(status: String, detail: String): String =
        JSONObject().put("status", status).put("detail", clean(detail)).toString()

    /** Прибирає «осиротілі» сурогати (емодзі, обрізане посередині), щоб Python не впав на UnicodeError. */
    private fun clean(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
                    sb.append(c).append(s[i + 1])
                    i += 2
                } else {
                    i++
                }
            } else if (Character.isLowSurrogate(c)) {
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}

/**
 * JavaScript для сторінки коментарів: кожен крок — окремий скрипт, що повертає JSON.stringify({status, ...}).
 * Спільна частина (COMMON) шукає блок коментаря за посиланням /c/<id>/ (запасний шлях — за автором і початком
 * тексту), кнопку «Відповісти» й поле коментаря. Підписи кнопок — у словниках REPLY_WORDS / POST_WORDS:
 * якщо Instagram покаже незнайомий підпис, він потрапить у `labels=` журналу «Події» — його досить додати.
 */
internal object CommentScripts {
    /** Обгортка: CFG із параметрами + спільна частина + тіло кроку; будь-яка помилка JS повертається як jserror. */
    fun build(cfg: JSONObject, body: String): String =
        "(function () { try {\nvar CFG = " + cfg.toString() + ";\n" + COMMON + "\n" + body + "\n" + TAIL

    private const val TAIL =
        "} catch (e) { return JSON.stringify({status: 'jserror', err: String(e && e.message || e).slice(0, 160)}); } })();"

    private val COMMON = """
var ID = String(CFG.id || ''), UNAME = String(CFG.uname || ''), SNIP = String(CFG.snip || ''), REPLY = String(CFG.reply || '');
var REPLY_WORDS = ['reply', 'відповісти', 'відповідь', 'ответить', 'responder', 'répondre', 'antworten', 'rispondi', 'yanıtla', 'odpowiedz', 'odpovědět'];
var POST_WORDS = ['post', 'опублікувати', 'надіслати', 'отправить', 'опубликовать', 'publicar', 'publier', 'posten', 'pubblica', 'paylaş', 'opublikuj', 'zveřejnit'];
var BLOCKED = /try again later|action blocked|we restrict certain activity|temporarily blocked|couldn.t post|can.t post|спробуйте пізніше|повторіть спробу пізніше|дію заблоковано|не вдалося опублікувати|попробуйте позже|действие заблокировано|не удалось опубликовать/i;
function txt(e) { var t = e.innerText; if (t === undefined || t === null) t = e.textContent; return t || ''; }
function norm(s) { return String(s || '').replace(/\s+/g, ' ').trim().toLowerCase(); }
function visible(e) { return !!(e.offsetWidth || e.offsetHeight || (e.getClientRects && e.getClientRects().length)); }
function loggedOut() { return location.pathname.indexOf('/accounts/login') === 0 || !!document.querySelector('input[name="username"]'); }
function base() { return {title: (document.title || '').slice(0, 60), path: location.pathname.slice(0, 50)}; }
function cidOf(href) { var m = /\/c\/(\d+)/.exec(href || ''); return m ? m[1] : ''; }
// Скільки різних коментарів згадано (за посиланнями /c/<id>/) усередині елемента.
function distinctIds(root) {
  var seen = {}, n = 0, as = root.querySelectorAll('a[href*="/c/"]');
  for (var i = 0; i < as.length; i++) {
    var c = cidOf(as[i].getAttribute('href'));
    if (c && !seen[c]) { seen[c] = 1; n++; }
  }
  return n;
}
// «Чужа» позначка часу всередині елемента: не з посилання на цей коментар (напр. підпис під постом).
function foreignTime(root, id) {
  var ts = root.querySelectorAll('time');
  for (var i = 0; i < ts.length; i++) {
    var a = ts[i].closest('a'), h = a ? (a.getAttribute('href') || '') : '';
    if (h.indexOf('/c/' + id) < 0) return true;
  }
  return false;
}
// Блок коментаря: піднімаємось від посилання, поки всередині лише один коментар (відповіді мають той самий id)
// і немає чужих позначок часу.
function climb(a, id) {
  var best = a, node = a;
  for (var d = 0; d < 12; d++) {
    var p = node.parentElement;
    if (!p || p === document.body || p === document.documentElement) break;
    if (distinctIds(p) > 1 || foreignTime(p, id)) break;
    node = p; best = p;
  }
  return best;
}
function byId() {
  var as = document.querySelectorAll('a[href*="/c/' + ID + '"]');
  for (var i = 0; i < as.length; i++) {
    var h = as[i].getAttribute('href') || '';
    if (h.indexOf('/r/') >= 0 || cidOf(h) !== ID) continue;
    return {block: climb(as[i], ID), anchor: as[i], how: 'id'};
  }
  return null;
}
// Запасний пошук (як у парсері): автор коментаря — перше посилання на профіль у блоці, далі початок тексту.
var SKIP = ['explore','reels','reel','direct','accounts','p','stories','notifications','about','legal','privacy','terms','directory','developers','api','web','static','emails','challenge','session','login','nametag','settings','create','ads','blog','help','tv','lite','topics','locations','tags','archive','saved','activity','threads','meta','download','oauth'];
function firstUser(root) {
  var as = root.querySelectorAll('a[href]');
  for (var i = 0; i < as.length; i++) {
    if (as[i].closest('nav, header')) continue;
    var m = /^\/([A-Za-z0-9._]{1,30})\/$/.exec(as[i].getAttribute('href') || '');
    if (m && SKIP.indexOf(m[1].toLowerCase()) < 0) return m[1];
  }
  return '';
}
function nearestUser(el) {
  var node = el;
  for (var d = 0; d < 10 && node; d++) {
    var u = firstUser(node);
    if (u) return u;
    node = node.parentElement;
  }
  return '';
}
function byText() {
  var want = norm(SNIP).slice(0, 40), me = UNAME.toLowerCase();
  var times = document.querySelectorAll('time');
  for (var t = 0; t < times.length; t++) {
    var node = times[t].parentElement;
    for (var d = 0; d < 10 && node; d++) {
      var u = firstUser(node);
      if (u) {
        if (u.toLowerCase() === me && (!want || norm(txt(node)).indexOf(want) >= 0)) return {block: node, anchor: times[t], how: 'text'};
        break;
      }
      node = node.parentElement;
    }
  }
  return null;
}
function locate() { return byId() || byText(); }
function replyButton(root) {
  var els = root.querySelectorAll('button, [role="button"]');
  for (var i = 0; i < els.length; i++) {
    if (!visible(els[i])) continue;
    if (REPLY_WORDS.indexOf(norm(txt(els[i]))) >= 0) return els[i];
  }
  var sp = root.querySelectorAll('span');
  for (var j = 0; j < sp.length; j++) {
    if (sp[j].children.length || !visible(sp[j])) continue;
    if (REPLY_WORDS.indexOf(norm(sp[j].textContent)) >= 0) return sp[j];
  }
  return null;
}
// Якщо «Відповісти» лежить поза знайденим блоком — перша така кнопка після позначки часу коментаря.
function replyAfter(anchor) {
  var els = document.querySelectorAll('button, [role="button"]');
  for (var i = 0; i < els.length; i++) {
    var e = els[i];
    if (e === anchor || anchor.contains(e)) continue;
    if (!(anchor.compareDocumentPosition(e) & 4)) continue;
    if (!visible(e)) continue;
    if (REPLY_WORDS.indexOf(norm(txt(e))) >= 0) return e;
  }
  return null;
}
function findReply(loc) { return replyButton(loc.block) || replyAfter(loc.anchor); }
function labelsOf(root) {
  var out = [], els = root.querySelectorAll('button, [role="button"], a');
  for (var i = 0; i < els.length && out.length < 12; i++) {
    var svg = els[i].querySelector('svg[aria-label]');
    var t = (svg && svg.getAttribute('aria-label')) || els[i].getAttribute('aria-label') || txt(els[i]);
    t = norm(t).slice(0, 24);
    if (t) out.push(t);
  }
  return out.join('|');
}
function input() {
  var tas = document.querySelectorAll('textarea');
  for (var i = 0; i < tas.length; i++) { if (visible(tas[i])) return tas[i]; }
  return null;
}
// Текст діалогів / сповіщень і форми коментаря (щоб не плутати зі змістом чужих коментарів).
function alertText() {
  var out = '', els = document.querySelectorAll('[role="dialog"], [role="alert"], [role="alertdialog"]');
  for (var i = 0; i < els.length; i++) out += ' ' + txt(els[i]);
  var ta = input(), f = ta && ta.closest ? ta.closest('form') : null;
  if (f) out += ' ' + txt(f);
  return norm(out);
}
"""

    /** Чи є коментар на сторінці: found | wait | login (+ count = скільки коментарів видно). */
    val LOCATE = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
if (CFG.code && location.pathname.indexOf('/' + CFG.code) < 0) { res.status = 'wrong_page'; return JSON.stringify(res); }
res.count = document.querySelectorAll('time').length;
var loc = locate();
if (!loc) { res.status = 'wait'; return JSON.stringify(res); }
res.status = 'found';
res.how = loc.how;
res.hasReply = !!findReply(loc);
try { loc.anchor.scrollIntoView({block: 'center'}); } catch (e) {}
return JSON.stringify(res);
"""

    /** Натискає «Відповісти» під потрібним коментарем: clicked | no_block | no_button | login. */
    val CLICK_REPLY = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
if (CFG.code && location.pathname.indexOf('/' + CFG.code) < 0) { res.status = 'wrong_page'; return JSON.stringify(res); }
var loc = locate();
if (!loc) { res.status = 'no_block'; return JSON.stringify(res); }
// знайдений за id блок має належати очікуваному автору — інакше відповіли б не тому
var author = loc.how === 'id' ? nearestUser(loc.anchor) : UNAME;
if (author && UNAME && author.toLowerCase() !== UNAME.toLowerCase()) { res.status = 'mismatch'; res.user = author; return JSON.stringify(res); }
var btn = findReply(loc);
if (!btn) { res.status = 'no_button'; res.labels = labelsOf(loc.block); return JSON.stringify(res); }
try { btn.scrollIntoView({block: 'center'}); } catch (e) {}
function fire(el, type) {
  var Ctor = (type.indexOf('pointer') === 0 && window.PointerEvent) ? PointerEvent : MouseEvent;
  try { el.dispatchEvent(new Ctor(type, {bubbles: true, cancelable: true, view: window, pointerType: 'touch', isPrimary: true})); } catch (e) {}
}
if (CFG.alt) {
  ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'].forEach(function (t) { fire(btn, t); });
} else {
  btn.click();
}
res.status = 'clicked';
res.how = loc.how;
return JSON.stringify(res);
"""

    /** Вставляє текст у поле коментаря: filled | no_input | login. */
    val FILL = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
var ta = input();
if (!ta) { res.status = 'no_input'; res.labels = labelsOf(document.body); return JSON.stringify(res); }
try { ta.focus(); } catch (e) {}
// Після «Відповісти» Instagram сам ставить у поле «@нік »; якщо ні — додаємо згадку самі.
var prefix = '@' + UNAME + ' ';
var cur = String(ta.value || '');
var next = (cur.toLowerCase().indexOf(prefix.toLowerCase()) === 0 ? cur : prefix) + REPLY;
// Нативний сеттер value + подія input: так React бачить зміну (звичайне ta.value = ... він ігнорує).
var setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
setter.call(ta, next);
ta.dispatchEvent(new Event('input', {bubbles: true}));
ta.dispatchEvent(new Event('change', {bubbles: true}));
res.status = 'filled';
res.value = String(ta.value || '').slice(0, 40);
return JSON.stringify(res);
"""

    /** Натискає «Опублікувати»: clicked | disabled | no_button | login. */
    val SUBMIT = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
var ta = input();
var node = ta, btn = null, disabled = false;
for (var d = 0; d < 7 && node && !btn; d++) {
  node = node.parentElement;
  if (!node) break;
  var els = node.querySelectorAll('button, [role="button"]');
  for (var i = 0; i < els.length; i++) {
    var e = els[i];
    if (!visible(e) || POST_WORDS.indexOf(norm(txt(e))) < 0) continue;
    if (e.disabled || e.getAttribute('aria-disabled') === 'true') { disabled = true; continue; }
    btn = e;
    break;
  }
}
if (!btn) {
  res.status = disabled ? 'disabled' : 'no_button';
  res.labels = labelsOf(ta ? (ta.closest('form') || ta.parentElement || document.body) : document.body);
  return JSON.stringify(res);
}
btn.click();
res.status = 'clicked';
return JSON.stringify(res);
"""

    /** Підвантажує коментарі й розгортає «переглянути відповіді» (кілька викликів поспіль): clicked, pending, count, rendered. */
    val EXPAND = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
var MORE = /load more|more comments|view more|view replies|view all \d+ replies|більше коментар|додатков\w* коментар|завантажити ще|переглянути відповіді|переглянути ще|показати ще|більше відповід|больше комментар|ещё комментар|еще комментар|загрузить ещё|показать ещё|посмотреть ответы|просмотреть ответы|więcej komentarz|mehr kommentare|más comentarios|plus de commentaires|altri commenti|mais comentários/i;
var clicked = 0, pending = 0, now = Date.now();
var cands = document.querySelectorAll('button, [role="button"], [aria-label]');
for (var j = 0; j < cands.length; j++) {
  var el = cands[j];
  var target = (el.closest && el.closest('button, [role="button"], a')) || el;
  if (!visible(target)) continue;
  var svg = el.querySelector ? el.querySelector('svg[aria-label]') : null;
  var label = (svg && svg.getAttribute('aria-label')) || el.getAttribute('aria-label') || '';
  var t = norm(txt(el));
  if (!((label && MORE.test(label)) || (t && t.length < 50 && MORE.test(t)))) continue;
  if ((target.__igbT && now - target.__igbT < 5000) || clicked >= 6) { pending++; continue; }
  target.__igbT = now;
  try {
    if (typeof target.click === 'function') target.click();
    else target.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true, view: window}));
    clicked++;
  } catch (e) { pending++; }
}
// гортаємо всі контейнери з власною прокруткою, останній коментар у видиму зону й вікно
var boxes = document.querySelectorAll('div, main, section, ul, ol, article');
for (var i = 0; i < boxes.length; i++) {
  var e = boxes[i];
  if (e.scrollHeight <= e.clientHeight + 20) continue;
  var oy = getComputedStyle(e).overflowY;
  if (oy === 'auto' || oy === 'scroll' || oy === 'overlay') e.scrollTop = e.scrollHeight;
}
var links = document.querySelectorAll('a[href*="/c/"]');
if (links.length) { try { links[links.length - 1].scrollIntoView({block: 'end'}); } catch (e2) {} }
window.scrollTo(0, document.documentElement.scrollHeight || document.body.scrollHeight);
// скільки коментарів (разом із відповідями) вже підвантажено
var ids = {}, top = {}, n = 0, nt = 0;
for (var k = 0; k < links.length; k++) {
  var m = /\/c\/(\d+)(?:\/r\/(\d+))?/.exec(links[k].getAttribute('href') || '');
  if (!m) continue;
  var key = m[2] || m[1];
  if (!ids[key]) { ids[key] = 1; n++; }
  if (!m[2] && !top[m[1]]) { top[m[1]] = 1; nt++; }
}
var se = document.scrollingElement || document.documentElement;
var tail = [], allb = document.querySelectorAll('button, [role="button"]');
for (var q = Math.max(0, allb.length - 6); q < allb.length; q++) { var lb = norm(txt(allb[q])).slice(0, 18); if (lb) tail.push(lb); }
res.vis = document.visibilityState;
res.vp = window.innerWidth + 'x' + window.innerHeight;
res.sh = se.scrollHeight + '/' + se.clientHeight;
res.tail = tail.join('|');
res.status = 'ok';
res.clicked = clicked;
res.pending = pending;
res.count = n;
res.top = nt;
res.times = document.querySelectorAll('time').length;
res.rendered = !!document.querySelector('textarea') || res.times > 0 ||
  /no comments yet|ще немає коментарів|comments are turned off|коментування (?:вимкнено|обмежено)|нет комментариев/i.test(norm(txt(document.body)));
return JSON.stringify(res);
"""

    /** Усі коментарі верхнього рівня, що вже є на сторінці: id, user, text, ts, pic, answered, collapsed, own. */
    val READ = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var ME = String(CFG.me || '').toLowerCase();
var res = base();
res.status = 'ok';
res.comments = [];
var COLLAPSED = /view replies|view more repl|view all \d+ replies|view \d+ repl|переглянути відповіді|переглянути ще відповід|посмотреть ответы|просмотреть ответы/i;
var seen = {};
var as = document.querySelectorAll('a[href*="/c/"]');
for (var i = 0; i < as.length; i++) {
  var m = /\/c\/(\d+)(\/r\/\d+)?/.exec(as[i].getAttribute('href') || '');
  if (!m || m[2]) continue;               // лише коментарі верхнього рівня
  var id = m[1];
  if (seen[id]) continue;
  seen[id] = 1;
  var block = climb(as[i], id);
  var host = block;
  if (!firstUser(host)) {                 // блок вийшов надто малим — беремо найближчий елемент із посиланням на профіль
    var up = as[i].parentElement;
    for (var d = 0; d < 10 && up; d++) { if (firstUser(up)) { host = up; break; } up = up.parentElement; }
  }
  var user = firstUser(host);
  if (!user) continue;
  var tm = as[i].querySelector('time') || host.querySelector('time');
  var low = user.toLowerCase();
  // Текст — усе від початку блоку до позначки часу (так у DOM: нік, текст, потім «2 г. · Відповісти»).
  var text = '';
  try {
    var rg = document.createRange();
    rg.setStart(host, 0);
    rg.setEndBefore(as[i]);
    text = rg.toString().replace(/\s+/g, ' ').trim();
  } catch (e) { text = ''; }
  var at = text.toLowerCase().indexOf(low);
  if (at >= 0 && at < 40) text = text.slice(at + user.length).trim();
  text = text.replace(/^(?:•|verified|pinned|підтверджений акаунт|підтверджений|закріплено)\s*/i, '');
  text = Array.from(text).slice(0, 300).join('');
  var img = host.querySelector('img');
  var pic = img && /^https?:/.test(img.src || '') ? img.src : '';
  var ts = 0;
  if (tm && tm.getAttribute('datetime')) {
    var parsed = Date.parse(tm.getAttribute('datetime'));
    if (parsed === parsed) ts = Math.floor(parsed / 1000);
  }
  var answered = false, kids = host.querySelectorAll('a[href*="/c/' + id + '/r/"]');
  for (var q = 0; q < kids.length && !answered && ME; q++) {
    if (nearestUser(kids[q]).toLowerCase() === ME) answered = true;
  }
  var collapsed = false, btns = host.querySelectorAll('button, [role="button"]');
  for (var b = 0; b < btns.length; b++) {
    if (COLLAPSED.test(norm(txt(btns[b])))) { collapsed = true; break; }
  }
  res.comments.push({id: id, user: user, text: text, ts: ts, pic: pic, answered: answered, collapsed: collapsed,
                     own: !!ME && low === ME});
}
res.count = res.comments.length;
return JSON.stringify(res);
"""

    /** Коди постів із сторінки профілю (кожен виклик повертає всі, що вже підвантажені): КОД:p / КОД:reel. */
    val POSTS = """
if (loggedOut()) return JSON.stringify({status: 'login'});
var res = base();
var seen = {}, out = [];
var as = document.querySelectorAll('a[href*="/p/"], a[href*="/reel/"]');
for (var i = 0; i < as.length; i++) {
  if (as[i].closest('nav, header')) continue;
  var m = /\/(p|reel)\/([A-Za-z0-9_-]{8,15})(?:\/|\?|#|$)/.exec(as[i].getAttribute('href') || '');
  if (!m || seen[m[2]]) continue;
  seen[m[2]] = 1;
  out.push(m[2] + ':' + (m[1] === 'reel' ? 'reel' : 'p'));
}
res.status = 'ok';
res.count = out.length;
res.codes = out.join(',');
return JSON.stringify(res);
"""

    /** Запит до API зсередини сторінки (fetch із заголовками SPA; пробує кілька X-IG-App-ID): результат у window.__igbF. */
    val FETCH = """
window.__igbF = null;
var P = CFG;
var html = '';
try { html = document.documentElement.innerHTML; } catch (e) {}
function find(re) { var m = re.exec(html); return m ? m[1] : ''; }
var csrf = ((document.cookie || '').match(/(?:^|; )csrftoken=([^;]+)/) || [])[1] || '';
var claim = '';
try { claim = sessionStorage.getItem('www-claim-v2') || ''; } catch (e) {}
var ajax = find(/"server_revision":\s*(\d{6,})/) || '1';
var ids = [];
function add(v) { if (v && ids.indexOf(v) < 0) ids.push(v); }
add(P.prefer);
add(find(/"(?:app_id|APP_ID|appId)"\s*:\s*"(\d{12,18})"/));
if (P.mobile) { add('1217981644879628'); add('936619743392459'); } else { add('936619743392459'); add('1217981644879628'); }
var out = {status: 0, ctype: '', text: '', appId: '', note: 'no attempt'};
var i = 0;
function finish(o) { window.__igbF = o; }
function attempt() {
  if (i >= ids.length) { finish(out); return; }
  var id = ids[i++];
  var h = {'Accept': '*/*', 'X-Requested-With': 'XMLHttpRequest', 'X-IG-App-ID': id, 'X-ASBD-ID': '129477',
           'X-IG-WWW-Claim': claim || '0', 'X-Instagram-AJAX': ajax, 'X-CSRFToken': csrf};
  var opt = {method: P.m, headers: h, credentials: 'include', referrer: location.href};
  if (P.m === 'POST') { h['Content-Type'] = 'application/x-www-form-urlencoded'; opt.body = P.b || ''; }
  var note = 'try=' + i + '/' + ids.length + ' claim=' + (claim ? 'yes' : 'no') + ' csrf=' + (csrf ? 'yes' : 'no') + ' ajax=' + ajax;
  fetch(P.p, opt).then(function (r) {
    return r.text().then(function (t) {
      var ct = r.headers.get('content-type') || '';
      var h1 = t.replace(/^\s+/, '').slice(0, 1);
      var isJson = /json/i.test(ct) || h1 === '{' || h1 === '[';
      out = {status: r.status, ctype: ct, text: isJson ? t : t.slice(0, 300), appId: id, note: note};
      // JSON-помилка «не той клієнт» (напр. useragent mismatch) — пробуємо наступний app id; справжні відповіді повертаємо одразу
      var again = isJson && r.status >= 400 && i < ids.length &&
        !/login_required|require_login|feedback_required|challenge|checkpoint|please wait|spam|rate/i.test(t.slice(0, 400));
      if (isJson && !again) finish(out); else attempt();
    });
  }).catch(function (e) {
    out = {status: 0, ctype: '', text: '', appId: id, note: note + ' error=' + String(e)};
    attempt();
  });
}
attempt();
return 'started';
"""

    /** Чи ввімкнувся режим відповіді (у полі @нік, плейсхолдер або «Відповідь для…»): engaged. */
    val REPLYMODE = """
var res = base();
var ta = input();
res.hasInput = !!ta;
var low = UNAME.toLowerCase();
var v = ta ? String(ta.value || '') : '';
var ph = ta ? String(ta.getAttribute('placeholder') || ta.getAttribute('aria-label') || '') : '';
var comp = ta ? txt(ta.closest('form') || ta.parentElement || document.body) : '';
res.val = v.slice(0, 40);
res.ph = ph.slice(0, 50);
var byValue = v.toLowerCase().indexOf('@' + low) === 0;
var byPlaceholder = !!low && ph.toLowerCase().indexOf(low) >= 0;
var banner = /replying to|відповідь для|відповідаєте|відповідь користувачу|ответ для|отвечаете/i.test(comp) && norm(comp).indexOf(low) >= 0;
res.engaged = byValue || byPlaceholder || banner;
res.status = 'state';
return JSON.stringify(res);
"""

    /** Охоронець публікації: блокує запит коментаря, що не посилається на id коментаря-адресата. */
    val GUARD = """
var G = window.__igbGuard;
var snip = Array.from(REPLY).slice(0, 12).join('');
if (G) {
  G.target = ID; G.snip = snip; G.log = [];
  return JSON.stringify({status: 'guard', reinstalled: true});
}
G = window.__igbGuard = {target: ID, snip: snip, log: []};
function decode(b) {
  var d = String(b);
  try { d = decodeURIComponent(d.replace(/\+/g, ' ')); } catch (e) {}
  return d.replace(/\\u([0-9a-fA-F]{4})/g, function (m, h) { return String.fromCharCode(parseInt(h, 16)); });
}
function inspect(url, body) {
  var raw = (typeof body === 'string') ? body : ((body && typeof body.toString === 'function') ? body.toString() : '');
  var d = decode(raw);
  if (!G.snip || d.indexOf(G.snip) < 0) return null;
  var ok = raw.indexOf(G.target) >= 0 || d.indexOf(G.target) >= 0;
  var keys = [], re = /(?:^|&)([A-Za-z_]{2,40})=/g, m;
  while ((m = re.exec(raw)) && keys.length < 8) keys.push(m[1]);
  G.log.push({url: String(url).slice(0, 80), ok: ok, keys: keys.join(',')});
  return ok;
}
var origFetch = window.fetch;
window.fetch = function (input, init) {
  try {
    var url = (typeof input === 'string') ? input : ((input && input.url) || '');
    var r = inspect(url, init && init.body);
    if (r === false) return Promise.reject(new TypeError('igb: not a threaded reply'));
  } catch (e) {}
  return origFetch.apply(this, arguments);
};
var xOpen = XMLHttpRequest.prototype.open, xSend = XMLHttpRequest.prototype.send;
XMLHttpRequest.prototype.open = function (method, url) { this.__igbU = url; return xOpen.apply(this, arguments); };
XMLHttpRequest.prototype.send = function (body) {
  try {
    var r = inspect(this.__igbU || '', body);
    if (r === false) {   // публікацію не відправляємо; сторінка отримує звичайну мережеву помилку
      var self = this;
      setTimeout(function () { try { self.dispatchEvent(new ProgressEvent('error')); } catch (e) {} }, 0);
      return;
    }
  } catch (e) {}
  return xSend.apply(this, arguments);
};
return JSON.stringify({status: 'guard', reinstalled: false});
"""

    /** Що охоронець бачив: blocked, seen, okCount, url, keys. */
    val GUARDLOG = """
var G = window.__igbGuard;
var log = (G && G.log) || [];
var bad = 0, good = 0, last = null;
for (var i = 0; i < log.length; i++) { if (log[i].ok) good++; else bad++; last = log[i]; }
return JSON.stringify({status: 'guardlog', installed: !!G, blocked: bad > 0, seen: log.length, okCount: good,
                       url: last ? last.url : '', keys: last ? last.keys : ''});
"""

    /** Стан після публікації: done (поле очистилось) і blocked (діалог «спробуйте пізніше»). */
    val STATE = """
var res = base();
var ta = input();
var v = ta ? String(ta.value || '').trim() : '';
res.hasInput = !!ta;
res.empty = v === '' || v.toLowerCase() === ('@' + UNAME).toLowerCase();
res.val = v.slice(0, 30);
res.blocked = BLOCKED.test(alertText());
res.mine = norm(txt(document.body)).indexOf(norm(REPLY).slice(0, 30)) >= 0;
// Успіх: поле після публікації очистилось (або, якщо поля вже немає, текст відповіді з'явився на сторінці).
res.done = ta ? res.empty : res.mine;
res.status = 'state';
return JSON.stringify(res);
"""
}
