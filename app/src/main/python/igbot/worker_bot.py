"""Основний виконавець: бере цілі з черги, переглядає сторіс і лайкає пост (через WebView)."""
from __future__ import annotations
import random
import socket
import threading
import time
from .base_bot import BaseBot
from .database import Database
from .errors import ApiError, MediaNotFound, StopWork, UserNotFound
from .rate_limiter import RateLimiter
from .settings import Settings
from .state import log, STOP_WORKER
from .utils import fmt_secs, freshest_code, human_pause, nap, pk_to_shortcode, shortcode_to_pk


class NetworkDown(Exception):
    """WebView не зміг відкрити сторінку через мережу (немає інтернету, обрив, таймаут).
    Ціль у такому разі повертається в чергу, а спроба не рахується."""


class LikeFailed(Exception):
    """Лайк не вдався з причини, яка може минути (кнопку не знайдено, Instagram не підтвердив тощо).
    Ціль отримає ще спробу пізніше."""


# За цими підписами на сторінці видно, що саме пішло не так у WebView.
_NET_MARKS = (
    "webpage not available", "could not be loaded", "net::err", "err_internet", "err_name_not_resolved",
    "err_connection", "err_timed_out", "err_network", "no internet",
    "веб-сторінка недоступна", "не вдалося завантажити",
)
_GONE_MARKS = (
    "page not found", "page isn't available", "page isn’t available", "link you followed may be broken",
    "сторінку не знайдено", "сторінка недоступна", "страница недоступна", "страница не найдена",
)

_WATCHDOG_TICK = 5.0     # як часто сторожовий потік «дивиться на годинник», с
_WATCHDOG_GAP = 120.0    # довша тиша = застосунок «стояв» (звичайна дія в WebView триває до ~1 хв)


def _classify(status: str, detail: str) -> str:
    """network | gone | other — що саме сталося, коли WebView не підтвердив дію."""
    if status in ("network", "timeout"):
        return "network"
    if status == "gone":
        return "gone"
    d = (detail or "").lower()
    if any(m in d for m in _NET_MARKS):
        return "network"
    if any(m in d for m in _GONE_MARKS):
        return "gone"
    return "other"


def _why(res) -> str:
    return "сторінка не завантажилась за 30 с" if res.status == "timeout" else "WebView не зміг завантажити сторінку"


def _internet_ok(timeout: float = 5.0) -> bool:
    """Є інтернет? Пробуємо відкрити з'єднання з Instagram, а якщо не вийшло — ще з одним сайтом."""
    for host in ("www.instagram.com", "www.google.com"):
        try:
            with socket.create_connection((host, 443), timeout=timeout):
                return True
        except OSError:
            continue
    return False


def _battery_restricted():
    """True — для IGBot діє оптимізація батареї (Android може присипляти воркер при вимкненому екрані).
    None — не вдалося перевірити (напр. запуск не на Android)."""
    try:
        from java import jclass  # доступно лише в Chaquopy
        app = jclass("com.chaquo.python.Python").getPlatform().getApplication()
        pm = app.getSystemService("power")
        return not bool(pm.isIgnoringBatteryOptimizations(app.getPackageName()))
    except Exception:
        return None


def _start_watchdog(done: threading.Event) -> None:
    """Сторожовий потік. Якщо Android «заморозив» застосунок (екран вимкнено, економія батареї), то після
    розморожування він пише в журнал, скільки це тривало, — щоб відрізняти це від пауз самого бота."""
    def run() -> None:
        last = time.time()
        while not done.wait(_WATCHDOG_TICK):
            now = time.time()
            gap = now - last
            last = now
            if gap >= _WATCHDOG_GAP:
                log.warning(
                    "[Система] Застосунок «стояв» %s (%s–%s): Android призупинив його при вимкненому екрані. "
                    "Це не пауза бота. Дозвольте IGBot працювати «Без обмежень» (Огляд → «Фон без сну»).",
                    fmt_secs(gap),
                    time.strftime("%H:%M:%S", time.localtime(now - gap)),
                    time.strftime("%H:%M:%S", time.localtime(now)),
                )

    threading.Thread(target=run, name="igbot-watchdog", daemon=True).start()


class MainWorker(BaseBot):
    web_task_id = "worker"

    def __init__(self, cfg: Settings, db: Database):
        uname = cfg.main_username.strip()
        if uname:
            db.set_meta(f"blocked_until:{uname}", "0")
            db.set_meta(f"rate_limit_until:{uname}", "0")
            db.set_meta(f"rate_limit_streak:{uname}", "0")

        super().__init__(
            cfg, db,
            username=cfg.main_username,
            password=cfg.main_password,
            stop_event=STOP_WORKER,
            proxy=cfg.main_proxy,
            sessionid=cfg.main_sessionid,
        )
        self.limiter = RateLimiter(self.db, self.username, self.cfg, STOP_WORKER)
        self.processed = 0
        self.fail_streak = 0      # збої поспіль (кнопку не знайдено, не підтверджено...)
        self.net_streak = 0       # збої мережі поспіль
        self.since_break = 0
        self.next_break = random.randint(self.cfg.break_every_min, self.cfg.break_every_max)

    def _available_kinds(self) -> list[str]:
        kinds = []
        if self.cfg.like_last_post and not self.limiter.exhausted_today("like"):
            kinds.append("like")
        if self.cfg.watch_stories and not self.limiter.exhausted_today("story"):
            kinds.append("story")
        return kinds

    def run_daemon(self) -> None:
        c = self.cfg
        self.db.release_stale(c.stale_processing_minutes * 60)
        log.info("[Воркер] Старт @%s (лайків %d/год, %d/день, пояс %s)",
                 self.username, self.limiter.per_hour("like"), self.limiter.per_day("like"), c.timezone)
        log.info("[Воркер] Паузи: між акаунтами %g–%g с, перерва кожні %d–%d акаунтів на %g–%g хв",
                 c.target_delay_min, c.target_delay_max, c.break_every_min, c.break_every_max,
                 c.break_minutes_min, c.break_minutes_max)
        if _battery_restricted():
            log.warning("[Система] Для IGBot діє оптимізація батареї: при вимкненому екрані Android може призупиняти "
                        "воркер приблизно на 15 хв. Налаштування → Додатки → IGBot → Акумулятор → «Без обмежень» "
                        "(на Samsung ще додайте IGBot у «Ніколи не сплячі»).")
        done = threading.Event()
        _start_watchdog(done)
        try:
            while not self.stop_event.is_set():
                wait = self.limiter.seconds_to_window()
                if wait > 0:
                    log.info("[Воркер] Нічний режим. Сплю %s", fmt_secs(wait))
                    if nap(wait, self.stop_event):
                        break
                    continue
                kinds = self._available_kinds()
                if not kinds:
                    wait = self.limiter.seconds_to_window(force=True)
                    log.info("[Воркер] Денний ліміт виконано! Сплю до ранку (%s)", fmt_secs(wait))
                    if nap(wait, self.stop_event):
                        break
                    continue
                target = self.db.claim_next()
                if not target:
                    log.info("[Воркер] Черга ready порожня. Чекаю %d с...", c.idle_poll_seconds)
                    if nap(c.idle_poll_seconds, self.stop_event):
                        break
                    continue
                if self._handle(target, kinds):
                    self._after_target()
        finally:
            done.set()
            self.save_session()
            log.info("[Воркер] Роботу зупинено.")

    # ── обробка однієї цілі ─────────────────────────────────────────
    def _handle(self, t: dict, kinds: list[str]) -> bool:
        """True — ціль опрацьована (успіх, пропуск чи збій) і можна робити звичайну паузу;
        False — ціль повернено в чергу через мережу (пауза вже була)."""
        uid, uname = t["user_id"], t["username"]
        try:
            did = self._perform(t, kinds)
        except StopWork:
            self.db.release(uid)
            raise
        except NetworkDown as e:
            self.db.release(uid)  # спробу не рахуємо: ціль просто чекає в черзі
            self._network_pause(str(e))
            return False
        except (UserNotFound, MediaNotFound) as e:
            log.info("[Воркер] @%s: акаунт чи пост недоступний (%s) — пропускаю", uname, e)
            self.db.complete(uid, "gone", str(e)[:200])
            self.fail_streak = 0
            self.net_streak = 0
            return True
        except LikeFailed as e:
            self._failed(t, str(e), expected=True)
            return True
        except Exception as e:
            self._failed(t, str(e), expected=False)
            return True
        self.fail_streak = 0
        self.net_streak = 0
        self.db.complete(uid, "interacted" if did else "skipped_nothing")
        return True

    def _failed(self, t: dict, reason: str, expected: bool) -> None:
        """Збій, який може минути: ціль отримає ще спробу (до max_attempts_per_target), далі — error.
        Чим більше збоїв поспіль, тим довша пауза, а після max_fail_streak воркер зупиняється."""
        uid, uname = t["user_id"], t["username"]
        self.net_streak = 0  # сторінка відкрилась, тож мережа є
        self.db.fail(uid, reason, self.cfg.max_attempts_per_target)
        self.fail_streak += 1
        if expected:
            log.warning("[Воркер] @%s: лайк не вдався (%s) — спробую ще раз пізніше [збій %d/%d]",
                        uname, reason, self.fail_streak, self.cfg.max_fail_streak)
        else:
            log.error("[Воркер] @%s: %s", uname, reason)
        if self.fail_streak >= self.cfg.max_fail_streak:
            raise StopWork(f"{self.fail_streak} збоїв поспіль — зупиняю воркер. Перегляньте «Збої» в журналі.")
        pause = min(120.0, 10.0 * self.fail_streak)
        human_pause(pause, pause * 1.5, self.stop_event)

    def _network_pause(self, why: str) -> None:
        """Немає зв'язку: чекаємо дедалі довше (20 с → 5 хв), потім ще й перевіряємо, що інтернет справді є."""
        self.net_streak += 1
        wait = min(300.0, 20.0 * 2 ** (self.net_streak - 1))
        if self.net_streak == 1:
            log.warning("[Воркер] Немає зв'язку з Instagram (%s). Ціль повернуто в чергу, пауза %s",
                        why, fmt_secs(wait))
        else:
            log.info("[Воркер] Зв'язку досі немає (збій мережі №%d), пауза %s", self.net_streak, fmt_secs(wait))
        if nap(wait, self.stop_event):
            return
        while not self.stop_event.is_set() and not _internet_ok():
            if nap(15, self.stop_event):
                return
        if not self.stop_event.is_set():
            log.info("[Воркер] Інтернет є — продовжую")

    def _web(self, fn, *args):
        """Виклик WebView з контролем часу: звичайна дія триває до ~1 хв, довше — ознака завмирання."""
        t0 = time.time()
        res = fn(*args)
        spent = time.time() - t0
        if spent > 120:
            log.warning("[Воркер] Дія в WebView тривала %s (звичайно до хвилини): застосунок могли призупинити "
                        "або WebView був зайнятий іншою задачею", fmt_secs(spent))
        return res

    def _perform(self, t: dict, kinds: list[str]) -> bool:
        c, uid, uname = self.cfg, t["user_id"], t["username"]
        media_id, media_code = t.get("media_id"), t.get("media_code")

        plan = []
        if "story" in kinds:
            plan.append("story")
        if "like" in kinds and random.random() < c.like_probability:
            plan.append("like")
        random.shuffle(plan)

        did_any = False
        for i, action in enumerate(plan):
            if i > 0:
                human_pause(3, 8, self.stop_event)
            if action == "story":
                if not self.limiter.wait_for_slot("story"):
                    continue
                try:
                    stories = self.api(self.cl.user_stories, uid)[: c.max_stories_per_user]
                    if not stories:
                        continue
                    self.api(self.cl.story_seen, stories)
                    self.db.log_action(self.username, "story", len(stories))
                    log.info("[Воркер] 👁 @%s: переглянуто %d сторіс", uname, len(stories))
                    did_any = True
                except (ApiError, UserNotFound, MediaNotFound) as e:
                    log.warning("[Воркер] Пропускаю сторіс @%s (%s)", uname, e)
                    continue
            else:
                if not media_id:
                    res = self._web(self.web.latest_posts, uname)
                    if not res.ok and _classify(res.status, res.detail) == "network":
                        raise NetworkDown(_why(res))
                    if res.status == "not_found":
                        raise UserNotFound("акаунт недоступний (сторінку не знайдено)")
                    if not res.ok and res.status not in ("private", "no_posts"):
                        raise LikeFailed(f"профіль: {res.status} {res.detail[:120]}")
                    code = freshest_code(res.list("codes")) if res.ok else None
                    if not code:
                        log.info("[Воркер] @%s: поста не знайдено (%s) — пропускаю лайк", uname, res.status)
                        continue
                    media_id, media_code = str(shortcode_to_pk(code)), code
                if not self.limiter.wait_for_slot("like"):
                    continue
                try:
                    outcome = self._like_post(media_id, media_code)
                    if outcome == "gone":
                        outcome = self._like_fresh_post(uname, media_code or "")
                    if outcome == "liked":
                        self.db.log_action(self.username, "like")
                        log.info("[Воркер] ❤️ @%s: лайк на %s (%d/%d)",
                                 uname, media_code or media_id, self.limiter.used_today("like"), self.limiter.per_day("like"))
                        did_any = True
                    elif outcome == "already_liked":
                        log.info("[Воркер] @%s: пост уже лайкнутий — пропускаю", uname)
                except (UserNotFound, MediaNotFound):
                    raise  # це не збій лайка: _handle позначить ціль як gone
                except ApiError as e:
                    log.warning("[Воркер] Не вдалося поставити лайк @%s (%s)", uname, e)
                    continue
        return did_any

    def _like_post(self, media_id: str, media_code: str = "") -> str:
        """Лайк через WebView. Повертає: liked | already_liked | gone (пост недоступний) | skipped.
        Збій мережі -> NetworkDown, інший збій -> LikeFailed."""
        code = (media_code or "").strip()
        if not code:
            try:
                code = pk_to_shortcode(int(str(media_id).split("_")[0]))
            except (TypeError, ValueError):
                log.warning("[Воркер] Не вдалося визначити посилання з media_id=%s", media_id)
                return "skipped"
        res = self._web(self.web.like, code)
        if res.status == "liked":
            return "liked"
        if res.status == "already_liked":
            return "already_liked"
        kind = _classify(res.status, res.detail)
        if kind == "network":
            raise NetworkDown(_why(res))
        if kind == "gone":
            return "gone"
        raise LikeFailed(f"{res.status}: {res.detail[:160]}")

    def _like_fresh_post(self, uname: str, stale_code: str) -> str:
        """Збережений пост видалено чи він недоступний — один раз беремо свіжіший пост із профілю."""
        res = self._web(self.web.latest_posts, uname)
        if not res.ok:
            if _classify(res.status, res.detail) == "network":
                raise NetworkDown(_why(res))
            if res.status == "not_found":
                raise UserNotFound("акаунт недоступний (сторінку не знайдено)")
            if res.status in ("private", "no_posts"):
                raise MediaNotFound("пост видалено, інших доступних постів немає")
            raise LikeFailed(f"профіль: {res.status} {res.detail[:120]}")
        codes = [c for c in res.list("codes") if c != stale_code]
        code = freshest_code(codes) if codes else None
        if not code:
            raise MediaNotFound("пост видалено, інших постів немає")
        log.info("[Воркер] @%s: збережений пост недоступний — лайкаю свіжіший (%s)", uname, code)
        outcome = self._like_post(str(shortcode_to_pk(code)), code)
        if outcome == "gone":
            raise MediaNotFound("пости профілю недоступні")
        return outcome

    def _after_target(self) -> None:
        c = self.cfg
        self.processed += 1
        if self.processed % 10 == 0:
            self.save_session()
        self.since_break += 1
        if self.since_break >= self.next_break:
            mins = random.uniform(c.break_minutes_min, c.break_minutes_max)
            log.info("[Воркер] Мікро-перерва %.1f хв", mins)
            nap(mins * 60, self.stop_event)
            self.since_break = 0
            self.next_break = random.randint(c.break_every_min, c.break_every_max)
        else:
            human_pause(c.target_delay_min, c.target_delay_max, self.stop_event)
