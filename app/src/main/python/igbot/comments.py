"""Коментарі основного акаунта: список без відповіді, заготовлені відповіді, відповідь на коментар.

Читання: пости, коментарі та відповіді під коментарями беремо з API через HTTP-клієнт основного акаунта
(WebInstaClient._req сам пробує інший X-IG-App-ID і, якщо Instagram віддає HTML, той самий запит усередині WebView).
Якщо JSON усе одно не вдалось отримати — читаємо сторінки у WebView (com.maks.igbot.web.WebComments): сторінку
профілю з прокруткою й сторінку коментарів кожного поста з розгортанням «переглянути відповіді».
Відповідь: POST /web/comments/<media>/add/ із replied_to_comment_id — це гілка саме під цим коментарем. Лише якщо
API недоступний, відповідь пише WebView: натискає «Відповісти» під коментарем і публікує тільки після того, як
Instagram увімкнув режим відповіді (інакше вийшов би звичайний коментар під постом).

Усі публічні функції повертають JSON-рядок — їх викликає Kotlin через CommentsRepository.
"""
from __future__ import annotations

import json
import random
import re
import threading
import time
from urllib.parse import quote

from . import state
from .errors import (
    ApiError, ChallengeRequired, FeedbackRequired, LoginRequired,
    PleaseWaitFewMinutes, StopWork, UserNotFound,
)
from .friends import _client, _explain, _j
from .settings import Settings
from .state import log
from .utils import shortcode_to_pk

WEB_COMMENTS_CLASS = "com.maks.igbot.web.WebComments"
REPLIES_FILE = "comment_replies.json"
CACHE_FILE = "comments_cache.json"
MAX_REPLIES = 100
MAX_REPLY_LEN = 500
FEED_PAGE = 12            # скільки постів просить за раз сайт Instagram
MAX_POST_PAGES = 400      # запобіжники від нескінченного циклу
MAX_COMMENT_PAGES = 300
REPLIED_KEEP = 20000      # скільки id відповідених коментарів пам'ятати
SNIPPET_LEN = 60          # початок тексту коментаря для пошуку на сторінці
HTTP_RETRY_AFTER = 6 * 3600   # після невдачі HTTP-читання стільки секунд одразу читаємо через WebView
MAX_WEB_POSTS = 400           # скільки постів максимум збирає WebView зі сторінки профілю
WEB_READ_PAUSE = (1.0, 3.0)   # пауза між сторінками постів у WebView
# Відповідь «через сторінку» (коли API недоступний) за замовчуванням вимкнена: без API сторінка могла опублікувати
# звичайний коментар під постом замість відповіді. Вмикайте, лише якщо в журналі видно, що охоронець (guard.js)
# працює: рядок «публікацію зупинено» замість звичайного коментаря.
ALLOW_PAGE_REPLY = False

_LOCK = threading.Lock()           # короткий захист файлів
_REFRESH_LOCK = threading.Lock()   # одне оновлення за раз
_BAG_LOCK = threading.Lock()
PROGRESS = {"running": False, "phase": "", "done": 0, "total": 0}


# ── файли ───────────────────────────────────────────────────────────
def _read_json(path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def _write_json(path, data) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    tmp.replace(path)


def _replies_path():
    return state.APP_DIR / REPLIES_FILE


def _cache_path():
    return state.APP_DIR / CACHE_FILE


# ── заготовлені відповіді ───────────────────────────────────────────
def _clean_reply(x) -> str:
    return re.sub(r"\s+", " ", str(x)).strip()[:MAX_REPLY_LEN]


def _load_replies() -> list[str]:
    data = _read_json(_replies_path())
    items = data.get("replies") if isinstance(data, dict) else data
    if not isinstance(items, list):
        return []
    return [s for s in (_clean_reply(x) for x in items) if s][:MAX_REPLIES]


def replies_get() -> str:
    """{"replies": [...], "max": 100}"""
    with _LOCK:
        return _j({"replies": _load_replies(), "max": MAX_REPLIES})


def replies_save(raw_json: str) -> str:
    """Вхід {"replies": [...]}. Порожні рядки відкидаємо, зайве понад 100 обрізаємо. -> {"ok": true, "count": N}"""
    try:
        data = json.loads(raw_json)
        items = data.get("replies") if isinstance(data, dict) else data
        if not isinstance(items, list):
            raise ValueError("очікується список відповідей")
        clean = [s for s in (_clean_reply(x) for x in items) if s][:MAX_REPLIES]
        with _LOCK:
            _write_json(_replies_path(), {"replies": clean})
        log.info("[Коментарі] Заготовлені відповіді збережено: %d", len(clean))
        return _j({"ok": True, "count": len(clean)})
    except Exception as e:
        log.error("[Коментарі] Не вдалося зберегти відповіді: %s", e)
        return _j({"ok": False, "error": f"{type(e).__name__}: {e}"})


_BAG: list[str] = []
_BAG_SRC: tuple = ()
_LAST_REPLY = ""


def _next_reply(replies: list[str]) -> str:
    """Випадкова відповідь без повторів поспіль: спершу використовуємо всі, потім нове перемішане коло
    (однакові коментарі підряд виглядають як спам)."""
    global _BAG, _BAG_SRC, _LAST_REPLY
    with _BAG_LOCK:
        src = tuple(replies)
        if src != _BAG_SRC:
            _BAG_SRC, _BAG = src, []
        if not _BAG:
            _BAG = list(replies)
            random.shuffle(_BAG)
            if len(_BAG) > 1 and _BAG[-1] == _LAST_REPLY:  # pop() бере останню — не починаємо з тієї ж
                _BAG[0], _BAG[-1] = _BAG[-1], _BAG[0]
        _LAST_REPLY = _BAG.pop()
        return _LAST_REPLY


# ── пости акаунта ───────────────────────────────────────────────────
def _ua(cfg: Settings) -> str:
    return (cfg.web_user_agent or "").strip()


def _cookies_json(cl) -> str:
    return json.dumps({c.name: c.value for c in cl.session.cookies if c.value})


def _web_call(fn: str, *args) -> dict:
    """Виклик com.maks.igbot.web.WebComments.<fn>(...) -> розібраний JSON {"status": ..., "detail": ..., ...}."""
    try:
        from java import jclass  # доступно лише в Chaquopy (Android)
    except ImportError as e:
        raise StopWork("Ця функція працює лише в Android-застосунку") from e
    try:
        raw = getattr(jclass(WEB_COMMENTS_CLASS), fn)(*args)
    except UnicodeError as e:  # напр. обрізаний посередині емодзі в тексті сторінки
        return {"status": "error", "detail": f"некоректний текст від WebView: {e}"}
    try:
        data = json.loads(str(raw))
        return data if isinstance(data, dict) else {"status": "error", "detail": "несподівана відповідь"}
    except ValueError:
        return {"status": "error", "detail": "некоректна відповідь WebView"}


def _pk_of(code: str) -> int:
    try:
        return shortcode_to_pk(code)
    except Exception:
        return -1


def _web_posts(cl, cfg: Settings, username: str):
    """Усі пости зі сторінки профілю (WebView прокручує її до кінця): (пости, повний_список)."""
    res = _web_call("listPosts", username, MAX_WEB_POSTS, _ua(cfg), _cookies_json(cl))
    status = str(res.get("status", "error"))
    if status == "login":
        raise StopWork("Сесія недійсна — увійдіть в акаунт знову.")
    posts = []
    for item in str(res.get("codes") or "").split(","):
        code, _, kind = item.partition(":")
        pk = _pk_of(code)
        if code and pk > 0:
            posts.append({"pk": str(pk), "code": code, "k": "reel" if kind == "reel" else "p", "cc": -1})
    if not posts:
        raise StopWork(f"Не вдалося отримати пости зі сторінки профілю: {status} {str(res.get('detail', ''))[:120]}")
    posts.sort(key=lambda p: int(p["pk"]), reverse=True)
    return posts, bool(res.get("complete"))


def _feed_posts(cl, base_url: str, posts: list) -> None:
    """Додає в posts усі пости за адресою стрічки (сторінками). Кидає ApiError / UserNotFound / PleaseWaitFewMinutes;
    те, що встигли прочитати, лишається в posts."""
    max_id = ""
    for _ in range(MAX_POST_PAGES):
        url = base_url + (f"&max_id={quote(str(max_id), safe='')}" if max_id else "")
        data = cl._req("GET", url, context="мої пости", quiet_html=True)
        items = data.get("items") or []
        for it in items:
            if not isinstance(it, dict):
                continue
            code = str(it.get("code") or "")
            pk = str(it.get("pk") or str(it.get("id") or "").split("_")[0])
            if not code or not pk.isdigit():
                continue
            posts.append({
                "pk": pk, "code": code,
                "k": "reel" if it.get("product_type") == "clips" else "p",
                "cc": int(it.get("comment_count") or 0),
            })
        PROGRESS.update(phase="Пости", done=len(posts), total=0)
        max_id = data.get("next_max_id") or ""
        if not items or not max_id or data.get("more_available") is False:
            break


def _list_posts(cl, uid: str, username: str, cfg: Settings, use_http: bool = True):
    """Пости акаунта, нові першими: (список [{"pk","code","k","cc"}], повний_список, примітка, http_не_спрацював).
    cc — лічильник коментарів (-1, якщо невідомий). Спершу API-стрічка (дає лічильники, тож незмінені пости
    не перечитуємо): за id, потім за нікнеймом; якщо Instagram її не віддає — сторінка профілю у WebView."""
    http_failed = False
    if use_http:
        errs: list[str] = []
        for base in (f"{cl.API}/feed/user/{uid}/?count={FEED_PAGE}",
                     f"{cl.API}/feed/user/{username}/username/?count={FEED_PAGE}"):
            posts: list[dict] = []
            try:
                _feed_posts(cl, base, posts)
                return posts, True, "", False
            except (ApiError, UserNotFound, PleaseWaitFewMinutes) as e:
                errs.append(str(e)[:110])
                if posts:  # частину стрічки отримали — працюємо з нею, але список вважаємо неповним
                    log.info("[Коментарі] Стрічку постів отримано частково (%d): %s", len(posts), errs[-1])
                    return posts, False, f"список постів неповний ({errs[-1]})", True
                if isinstance(e, PleaseWaitFewMinutes):
                    break  # 429 — другий варіант адреси не пробуємо
        http_failed = True
        log.info("[Коментарі] Стрічку постів через API не отримано (%s) — читаю сторінку профілю у WebView",
                 "; ".join(errs))
    PROGRESS.update(phase="Пости (сторінка профілю)", done=0, total=0)
    posts, complete = _web_posts(cl, cfg, username)
    note = "" if complete else "Instagram підвантажив не всі пости зі сторінки профілю — решта перевіриться пізніше"
    return posts, complete, note, http_failed


# ── коментарі посту ─────────────────────────────────────────────────
def _fetch_comments(cl, media_pk: str) -> list[dict]:
    """Усі коментарі верхнього рівня поста (сторінками, курсор next_min_id / next_max_id)."""
    out: list[dict] = []
    cursor_param, cursor = "", ""
    for _ in range(MAX_COMMENT_PAGES):
        query = "can_support_threading=true&permalink_enabled=false"
        if cursor:
            query += f"&{cursor_param}={quote(cursor, safe='')}"
        data = cl._req("GET", f"{cl.API}/media/{media_pk}/comments/?{query}",
                       context="коментарі мого поста", quiet_html=True)
        out.extend(c for c in (data.get("comments") or []) if isinstance(c, dict))
        nxt, param = data.get("next_min_id"), "min_id"
        if not nxt:
            nxt, param = data.get("next_max_id"), "max_id"
        if not nxt or data.get("has_more_comments") is False:
            break
        cursor_param = param
        cursor = nxt if isinstance(nxt, str) else json.dumps(nxt)
    return out


def _uid_of(c: dict) -> str:
    u = c.get("user") if isinstance(c.get("user"), dict) else {}
    return str(u.get("pk") or u.get("pk_id") or c.get("user_id") or "")


def _has_my_reply(cl, media_pk: str, c: dict, my_uid: str) -> bool:
    """Чи є під коментарем відповідь власника акаунта (False й для коментарів без жодних відповідей)."""
    total = int(c.get("child_comment_count") or 0)
    if total <= 0:
        return False
    previews = [x for x in (c.get("preview_child_comments") or []) if isinstance(x, dict)]
    if any(_uid_of(x) == my_uid for x in previews):
        return True
    if total <= len(previews):
        return False
    cid = str(c.get("pk") or c.get("id"))
    data = cl._req("GET", f"{cl.API}/media/{media_pk}/comments/{cid}/child_comments/",
                   context="відповіді на коментар", quiet_html=True)
    return any(_uid_of(x) == my_uid for x in (data.get("child_comments") or []) if isinstance(x, dict))


_MENTION_RE = re.compile(r"^\s*@([A-Za-z0-9._]{1,30})")


def _mention_of(text: str) -> str:
    m = _MENTION_RE.match(text or "")
    return m.group(1).lower() if m else ""


def _scan_post(cl, my_uid: str, post: dict, replied: set):
    """Коментарі верхнього рівня одного поста, на які власник ще не відповів.
    Повертає (записи, скільки коментарів не вдалося перевірити).
    Відповіддю вважаємо і звичайний коментар власника під постом, що починається з @нік автора (так виглядають
    відповіді, надіслані не гілкою) і новіший за коментар."""
    out, unknown = [], 0
    raw = _fetch_comments(cl, post["pk"])
    soft: dict = {}
    for c in raw:
        if _uid_of(c) == my_uid:
            who = _mention_of(str(c.get("text") or ""))
            if who:
                soft[who] = max(soft.get(who, 0), int(c.get("created_at_utc") or c.get("created_at") or 0))
    for c in raw:
        cid = str(c.get("pk") or c.get("id") or "")
        u = c.get("user") if isinstance(c.get("user"), dict) else {}
        uname = str(u.get("username") or "")
        if not cid or not uname or _uid_of(c) == my_uid or cid in replied:
            continue
        ts = int(c.get("created_at_utc") or c.get("created_at") or 0)
        if soft.get(uname.lower(), -1) >= ts:
            continue
        try:
            answered = _has_my_reply(cl, post["pk"], c, my_uid)
        except (ApiError, UserNotFound):
            unknown += 1  # не знаємо, чи вже відповідали, — краще пропустити, ніж відповісти двічі
            continue
        if answered:
            continue
        out.append({
            "id": cid, "pk": post["pk"], "code": post["code"], "k": post["k"],
            "user": uname, "pic": str(u.get("profile_pic_url") or ""),
            "text": str(c.get("text") or ""), "ts": ts,
        })
    return out, unknown


def _scan_post_web(cl, cfg: Settings, me: str, post: dict, replied: set):
    """Те саме, що _scan_post, але читає сторінку коментарів у WebView (коли API не віддає JSON).
    Повертає (записи, скільки коментарів не вдалося перевірити, діагностика). ApiError — сторінка не відрисувалась."""
    res = _web_call("readComments", post["code"], post["k"], me, _ua(cfg), _cookies_json(cl))
    status = str(res.get("status", "error"))
    if status == "login":
        raise StopWork("Сесія недійсна — увійдіть в акаунт знову.")
    if status != "ok":
        raise ApiError(f"WebView: {status} {str(res.get('detail', ''))[:140]}")
    out, unknown = [], 0
    comments = [c for c in (res.get("comments") or []) if isinstance(c, dict)]
    soft: dict = {}
    for c in comments:  # власні звичайні коментарі з @нік — теж відповіді
        if c.get("own"):
            who = _mention_of(str(c.get("text") or ""))
            if who:
                soft[who] = max(soft.get(who, 0), int(c.get("ts") or 0))
    for c in comments:
        cid, user = str(c.get("id") or ""), str(c.get("user") or "")
        if not cid or not user or c.get("own") or c.get("answered") or cid in replied:
            continue
        ts = int(c.get("ts") or 0)
        if soft.get(user.lower(), -1) >= ts > 0:
            continue
        if c.get("collapsed"):
            unknown += 1  # відповіді не вдалося розгорнути — не знаємо, чи відповідали
            continue
        out.append({
            "id": cid, "pk": post["pk"], "code": post["code"], "k": post["k"],
            "user": user, "pic": str(c.get("pic") or ""), "text": str(c.get("text") or ""), "ts": ts,
        })
    return out, unknown, "WebView: " + str(res.get("diag") or f"{len(comments)} коментарів на сторінці")


# ── список без відповіді (кеш) ───────────────────────────────────────
def comments_progress() -> str:
    return _j(PROGRESS)


def comments_get_cached() -> str:
    """Збережений список для поточного основного акаунта або порожній рядок."""
    cfg = Settings.load()
    with _LOCK:
        data = _read_json(_cache_path())
    if not isinstance(data, dict) or data.get("username") != cfg.main_username.strip():
        return ""
    return _j({
        "username": data.get("username", ""),
        "updated_at": int(data.get("updated_at") or 0),
        "warning": data.get("warning", ""),
        "comments": data.get("comments") or [],
    })


def comments_refresh() -> str:
    """Оновлює список: пости акаунта -> їхні коментарі -> лишаємо ті, на які власник ще не відповів.
    Пости, у яких лічильник коментарів не змінився з минулого разу, не перечитуємо.
    {"ok": true} або {"ok": false, "error": ...}"""
    if not _REFRESH_LOCK.acquire(blocking=False):
        return _j({"ok": False, "error": "Оновлення вже виконується"})
    try:
        PROGRESS.update(running=True, phase="Пости", done=0, total=0)
        cfg = Settings.load()
        cl, username, uid = _client(cfg)
        log.info("[Коментарі] Оновлюю коментарі @%s...", username)

        with _LOCK:
            cache = _read_json(_cache_path())
        if not isinstance(cache, dict) or cache.get("username") != username:
            cache = {}
        replied = [str(x) for x in (cache.get("replied") or [])]
        replied_set = set(replied)
        old_posts = cache.get("posts") if isinstance(cache.get("posts"), dict) else {}
        old_by_post: dict[str, list] = {}
        for c in cache.get("comments") or []:
            old_by_post.setdefault(str(c.get("pk")), []).append(c)

        now = time.time()
        old_feed_dead = float(cache.get("feed_dead_until") or 0)
        old_comments_dead = float(cache.get("comments_dead_until") or 0)
        feed_skipped = old_feed_dead > now        # стрічка нещодавно не віддалась — одразу беремо сторінку профілю
        comments_skipped = old_comments_dead > now  # коментарі нещодавно не віддались — одразу читаємо сторінки постів
        posts, full, note, feed_failed = _list_posts(cl, uid, username, cfg, use_http=not feed_skipped)
        use_http = not comments_skipped
        comments_failed = False
        comments_http_ok = False
        warnings = [note] if note else []

        new_posts: dict = {}
        new_comments: list = []
        todo: list = []

        def keep_old(pk: str) -> None:
            new_comments.extend(c for c in old_by_post.get(pk, []) if str(c.get("id")) not in replied_set)

        for p in posts:
            known = old_posts.get(p["pk"])
            if p["cc"] == 0:
                new_posts[p["pk"]] = {"code": p["code"], "k": p["k"], "cc": 0}
            elif p["cc"] > 0 and isinstance(known, dict) and known.get("cc") == p["cc"]:
                new_posts[p["pk"]] = known  # лічильник не змінився — беремо збережене
                keep_old(p["pk"])
            else:
                todo.append(p)
        if not full:  # список постів неповний — те, що в нього не потрапило, лишаємо як було
            listed = {p["pk"] for p in posts}
            for pk in set(old_posts) | set(old_by_post):  # коментарі могли лишитись і без запису про пост
                if pk not in listed:
                    if pk in old_posts:
                        new_posts[pk] = old_posts[pk]
                    keep_old(pk)

        log.info("[Коментарі] Постів: %d, перечитую коментарі під %d%s", len(posts), len(todo),
                 "" if use_http else " (через WebView)")
        PROGRESS.update(phase="Коментарі", done=0, total=len(todo))
        failed, unknown_total = 0, 0
        for i, p in enumerate(todo, 1):
            try:
                found = None
                if use_http:
                    try:
                        found, unknown = _scan_post(cl, uid, p, replied_set)
                        diag = "API"
                        comments_http_ok = True
                    except (ApiError, UserNotFound, PleaseWaitFewMinutes) as e:
                        use_http, comments_failed = False, True
                        log.info("[Коментарі] API коментарів не віддає (%s) — далі читаю сторінки постів у WebView",
                                 str(e)[:110])
                if found is None:
                    found, unknown, diag = _scan_post_web(cl, cfg, username, p, replied_set)
                    if i < len(todo):
                        time.sleep(random.uniform(*WEB_READ_PAUSE))
            except (ApiError, UserNotFound) as e:  # у т.ч. сторінка коментарів не відрисувалась
                failed += 1
                log.warning("[Коментарі] Пост %s: коментарі не отримано (%s)", p["code"], str(e)[:160])
                keep_old(p["pk"])
                continue
            new_posts[p["pk"]] = {"code": p["code"], "k": p["k"], "cc": p["cc"]}
            new_comments.extend(found)
            unknown_total += unknown
            PROGRESS.update(done=i)
            log.info("[Коментарі] Пост %d/%d (%s): без відповіді %d (%s)", i, len(todo), p["code"], len(found), diag)
        if failed:
            warnings.append(f"не вдалося прочитати коментарі під {failed} постами")
        if unknown_total:
            warnings.append(f"{unknown_total} коментарів пропущено — не вдалося перевірити, чи є під ними ваші відповіді")

        uniq, seen_ids = [], set()
        for c in sorted(new_comments, key=lambda x: x.get("ts", 0), reverse=True):
            cid = str(c.get("id"))
            if cid not in seen_ids:
                seen_ids.add(cid)
                uniq.append(c)
        with _LOCK:
            fresh = _read_json(_cache_path())  # відповіді, надіслані під час оновлення
            if isinstance(fresh, dict) and fresh.get("username") == username:
                for rid in fresh.get("replied") or []:
                    if str(rid) not in replied_set:
                        replied.append(str(rid))
                        replied_set.add(str(rid))
            _write_json(_cache_path(), {
                "username": username,
                "updated_at": int(time.time()),
                "posts": new_posts,
                "comments": [c for c in uniq if str(c.get("id")) not in replied_set],
                "replied": replied[-REPLIED_KEEP:],
                "warning": "; ".join(warnings),
                "feed_dead_until": (now + HTTP_RETRY_AFTER) if feed_failed else (old_feed_dead if feed_skipped else 0),
                "comments_dead_until": (now + HTTP_RETRY_AFTER) if comments_failed else (
                    old_comments_dead if (comments_skipped and not comments_http_ok) else 0),
            })
        log.info("[Коментарі] @%s: коментарів без відповіді %d%s", username, len(uniq),
                 f" (увага: {'; '.join(warnings)})" if warnings else "")
        return _j({"ok": True})
    except Exception as e:
        msg = _explain(e)
        log.error("[Коментарі] Не вдалося оновити: %s", msg)
        return _j({"ok": False, "error": msg})
    finally:
        PROGRESS.update(running=False, phase="", done=0, total=0)
        _REFRESH_LOCK.release()


# ── відповідь на коментар ───────────────────────────────────────────
def _web_reply(cl, cfg: Settings, code: str, kind: str, comment_id: str, username: str,
               snippet: str, reply: str) -> dict:
    """Відповідь через WebView. Повертає {"status": ok|blocked|login|no_button|not_confirmed|timeout|error, "detail": ...}."""
    return _web_call("reply", code, kind, comment_id, username, snippet, reply, _ua(cfg), _cookies_json(cl))


def _api_reply(cl, media_pk: str, comment_id: str, full_text: str, who: str) -> dict:
    """Відповідь гілкою під коментарем: той самий запит, що робить сайт (replied_to_comment_id = id коментаря).
    Повертає {"status": ok | rate_limited | blocked | login | unavailable | error, "detail": ...}."""
    try:
        data = cl._req(
            "POST", f"{cl.API}/web/comments/{media_pk}/add/",
            delay=(0.3, 0.8), context=f"відповідь {who}",
            headers={"X-Instagram-AJAX": "1", "Content-Type": "application/x-www-form-urlencoded"},
            data={"comment_text": full_text, "replied_to_comment_id": str(comment_id)},
        )
        if data.get("status") == "ok":
            return {"status": "ok", "detail": "api"}
        return {"status": "error", "detail": str(data)[:160]}
    except PleaseWaitFewMinutes as e:
        return {"status": "rate_limited", "detail": str(e)}
    except (FeedbackRequired, ChallengeRequired) as e:
        return {"status": "blocked", "detail": str(e)}
    except LoginRequired as e:
        return {"status": "login", "detail": str(e)}
    except (ApiError, UserNotFound) as e:
        msg = str(e)
        # HTML / 404 маршруту — нічого не опубліковано, можна пробувати інший шлях; решта — остаточна помилка
        return {"status": "unavailable" if (isinstance(e, UserNotFound) or "Не-JSON" in msg) else "error",
                "detail": msg}


def _mark_replied(username: str, comment_id: str, media_pk: str) -> None:
    """Запам'ятати відповідь і прибрати коментар зі збереженого списку."""
    with _LOCK:
        data = _read_json(_cache_path())
        if not isinstance(data, dict) or data.get("username") != username:
            return
        replied = [str(x) for x in (data.get("replied") or [])]
        if comment_id not in replied:
            replied.append(comment_id)
        data["replied"] = replied[-REPLIED_KEEP:]
        data["comments"] = [c for c in (data.get("comments") or []) if str(c.get("id")) != comment_id]
        info = (data.get("posts") or {}).get(media_pk)
        if isinstance(info, dict) and int(info.get("cc", -1)) >= 0:
            info["cc"] = int(info["cc"]) + 1  # наша відповідь теж збільшила лічильник коментарів поста
        _write_json(_cache_path(), data)


def comment_reply(comment_id: str, media_pk: str, code: str, kind: str, username: str, text: str = "") -> str:
    """Відповісти на ОДИН коментар випадковою заготовкою.
    Повертає {"status": ok | no_replies | blocked | rate_limited | login | unconfirmed | error, "detail": ..., "reply": ...}.
    Спершу API (відповідь гілкою під цим коментарем); лише якщо API недоступний — сторінка у WebView."""
    who = f"@{(username or '').strip().lstrip('@')}"
    try:
        replies = _load_replies()
        if not replies:
            return _j({"status": "no_replies", "detail": "Спершу додайте заготовлені відповіді"})
        comment_id, media_pk = str(comment_id).strip(), str(media_pk).strip()
        username = (username or "").strip().lstrip("@")
        cfg = Settings.load()
        cl, me, _uid = _client(cfg)
        reply = _next_reply(replies)
        snippet = re.sub(r"\s+", " ", text or "").strip()[:SNIPPET_LEN]

        out = _api_reply(cl, media_pk, comment_id, f"@{username} {reply}", who)
        if out["status"] == "unavailable" and not ALLOW_PAGE_REPLY:
            out = {"status": "error", "detail": f"API відповіді недоступний ({out['detail'][:110]}). Відповідь через "
                                                 "сторінку вимкнена: без API вона могла б вийти звичайним коментарем "
                                                 "під постом (comments.py: ALLOW_PAGE_REPLY)"}
        elif out["status"] == "unavailable":
            log.info("[Коментарі] %s: API відповіді недоступний (%s) — пробую через сторінку у WebView",
                     who, out["detail"][:160])
            res = _web_reply(cl, cfg, code, kind, comment_id, username, snippet, reply)
            status, detail = str(res.get("status", "error")), str(res.get("detail", ""))
            if status == "ok":
                out = {"status": "ok", "detail": "web"}
            elif status in ("blocked", "login"):
                out = {"status": status, "detail": detail}
            elif status == "not_confirmed":  # клікнули «Опублікувати», але публікацію не підтверджено — не повторюємо
                out = {"status": "unconfirmed", "detail": detail}
            else:
                out = {"status": "error", "detail": f"API: {out['detail'][:90]}; сторінка: {status}: {detail}"[:320]}

        if out["status"] == "ok":
            _mark_replied(me, comment_id, media_pk)
            log.info("[Коментарі] Відповідь %s: «%s» (%s)", who, reply[:80],
                     "гілкою через API" if out["detail"] == "api" else "через сторінку")
        else:
            log.warning("[Коментарі] Відповідь %s: %s (%s)", who, out["status"], out["detail"])
        out["reply"] = reply
        return _j(out)
    except StopWork as e:
        return _j({"status": "login", "detail": str(e)})
    except Exception as e:
        return _j({"status": "error", "detail": _explain(e)})
