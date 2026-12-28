#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-015 NotificationCenter：桌面壳层自己的通知模型（Desktop Core 层，纯标准库）。

设计约束（任务书 3.1 / 5.4 / 八 / 十二）：
  - 通知中心独立于 XFCE 通知服务，不依赖 dbus / notify-send，也不起 shell 子进程；
  - 跨进程共享：通知存在 <conf_dir>/notifications.json，各 UI 进程（Dock / 顶栏 /
    通知面板 / 控制中心）都读同一份，用 fcntl.flock 做读改写互斥；
  - 有界：最多 MAX_ITEMS 条、单条文本有上限、自动过期，绝不无限增长；
  - 写入用临时文件 + os.replace 原子替换，损坏时恢复空列表并保留备份；
  - 通知的「动作」只映射到 ShortcutManager 已有的动作白名单，UI 不执行 shell。
"""
import hashlib
import json
import os
import time

from . import eventbus as ev
from .shortcuts import ACTIONS

MAX_ITEMS = 60
MAX_TITLE = 120
MAX_BODY = 1000
DEFAULT_TTL = 3600.0
LEVELS = ("info", "warn", "error")
SOURCES = ("shell", "host", "linux", "plugin", "user")
STORE = "notifications.json"
LOCK = ".notifications.lock"
LIMIT_BYTES = 64 * 1024


def _clip(text, n):
    s = str(text or "")
    return s[:n]


def _key(source, title, body):
    raw = "%s|%s|%s" % (source, title, body)
    return hashlib.sha1(raw.encode("utf-8", "replace")).hexdigest()[:16]


class NotificationCenter(object):
    def __init__(self, core, logger=None):
        self.core = core
        self.conf_dir = core.conf_dir if core is not None else None
        self._log = logger or (lambda *a: None)
        self._stamp = None
        self._last_check = 0.0
        self._items = []
        self.posted = 0
        self.dismissed = 0
        self.rejected = 0
        self.recovered = False
        if self.conf_dir:
            try:
                os.makedirs(self.conf_dir, exist_ok=True)
            except Exception:
                pass
            self._items = self._read()

    # ---------- 持久化（有界 / 原子 / 跨进程互斥） ----------
    def _path(self):
        return os.path.join(self.conf_dir, STORE)

    def _lock_path(self):
        return os.path.join(self.conf_dir, LOCK)

    def _atomic(self, items):
        p = self._path()
        tmp = p + ".tmp-%d" % os.getpid()
        body = {"schema_version": 1, "updated": int(time.time()),
                "items": items[:MAX_ITEMS]}
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(body, f, ensure_ascii=False, indent=1, sort_keys=True)
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        os.replace(tmp, p)
        self._stamp = self._stat()

    @staticmethod
    def _valid_item(it):
        return (isinstance(it, dict) and isinstance(it.get("id"), str)
                and isinstance(it.get("title"), str)
                and isinstance(it.get("ts"), (int, float)))

    def _read(self):
        p = self._path()
        try:
            if not os.path.isfile(p) or os.path.getsize(p) > LIMIT_BYTES:
                if os.path.isfile(p) and os.path.getsize(p) > LIMIT_BYTES:
                    self.recovered = True
                    os.replace(p, p + ".corrupt-%d" % int(time.time()))
                    return []
                self._stamp = self._stat()
                return []
            with open(p, "r", encoding="utf-8") as f:
                data = json.load(f)
            items = data.get("items") if isinstance(data, dict) else None
            if not isinstance(items, list):
                raise ValueError("bad items")
            items = [x for x in items if self._valid_item(x)][:MAX_ITEMS]
            self._stamp = self._stat()
            return items
        except Exception as e:
            self.recovered = True
            try:
                if os.path.isfile(p):
                    os.replace(p, p + ".corrupt-%d" % int(time.time()))
            except Exception:
                pass
            self._log("notification store corrupt", type(e).__name__)
            try:
                self._atomic([])
            except Exception:
                pass
            return []

    def _stat(self):
        try:
            st = os.stat(self._path())
            return (st.st_mtime_ns, st.st_size)
        except Exception:
            return (0, 0)

    def _sync(self, force=False):
        """别的进程改了通知文件时让本进程缓存失效（只做 os.stat，节流 0.4s）。"""
        now = time.time()
        if not force and now - self._last_check < 0.4:
            return False
        self._last_check = now
        stamp = self._stat()
        if stamp == self._stamp:
            return False
        self._items = self._read()
        return True

    def _locked(self, fn):
        """读改写全程持文件锁；fcntl 不可用时退化为无锁（本机 Linux 恒可用）。"""
        import contextlib
        try:
            import fcntl
            f = open(self._lock_path(), "a")
        except Exception:
            f = None

        @contextlib.contextmanager
        def _guard():
            if f is not None:
                fcntl.flock(f.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                if f is not None:
                    try:
                        fcntl.flock(f.fileno(), fcntl.LOCK_UN)
                    except Exception:
                        pass
                    f.close()

        with _guard():
            self._sync(force=True)
            result = fn()
            self._atomic(self._items)
        return result

    # ---------- 读模型 ----------
    def recent(self, limit=MAX_ITEMS):
        self._sync()
        return [dict(x) for x in self._items[:max(0, int(limit))]]

    def unread(self):
        self._sync()
        return sum(1 for x in self._items if not x.get("read"))

    def get(self, nid):
        self._sync()
        for x in self._items:
            if x.get("id") == nid:
                return dict(x)
        return None

    def tick(self):
        """过期清理 + 跨进程同步。

        1.35.0-r1（DS-015-01）：过期筛选与写盘必须和 post/dismiss/mark_read 共用
        同一把文件锁，否则清理进程会用旧缓存覆盖刚发布的新通知。
        """
        state = {"changed": False}

        def _expire():
            if self._sync(force=True):
                state["changed"] = True
            now = time.time()
            keep = [x for x in self._items
                    if now - float(x.get("ts") or 0) < float(x.get("ttl") or DEFAULT_TTL)]
            if len(keep) != len(self._items):
                self._items = keep
                state["changed"] = True

        try:
            self._locked(_expire)
        except Exception:
            return False
        if state["changed"]:
            self._publish(ev.NOTIFICATIONS_CHANGED, reason="tick")
        return state["changed"]

    # ---------- 写模型 ----------
    def post(self, title, body="", source="shell", level="info",
             action=None, ttl=DEFAULT_TTL, dedupe=True):
        """发布通知；标题/正文/来源/级别/动作全部校验，重复通知在窗口内合并。"""
        title = _clip(title, MAX_TITLE).strip()
        body = _clip(body, MAX_BODY).strip()
        cfg = self.core.config if self.core else None
        if cfg and not cfg.get("notifications", "enabled", True):
            self.rejected += 1
            return None
        if cfg and ttl == DEFAULT_TTL:
            try:
                ttl = float(cfg.get("notifications", "ttl", DEFAULT_TTL))
            except Exception:
                ttl = DEFAULT_TTL
        if not title or source not in SOURCES or level not in LEVELS:
            self.rejected += 1
            return None
        if action is not None and action not in ACTIONS:
            self.rejected += 1
            return None
        try:
            ttl = max(10.0, min(86400.0, float(ttl)))
        except Exception:
            ttl = DEFAULT_TTL
        key = _key(source, title, body)
        now = time.time()

        def _write():
            if dedupe:
                for x in self._items:
                    if x.get("key") == key and now - float(x.get("ts") or 0) < ttl:
                        return None
            item = {"id": "%d-%s" % (int(now * 1000), key[:8]),
                    "key": key, "title": title, "body": body,
                    "source": source, "level": level, "action": action,
                    "ts": now, "ttl": ttl, "read": False}
            self._items.insert(0, item)
            del self._items[MAX_ITEMS:]
            return dict(item)

        try:
            item = self._locked(_write)
        except Exception as e:
            self._log("notification post fail", type(e).__name__)
            return None
        if item is None:
            return None
        self.posted += 1
        self._publish(ev.NOTIFICATION_POSTED, notification=item)
        self._publish(ev.NOTIFICATIONS_CHANGED, reason="post")
        self._log("notification", item["id"], level, title)
        return item

    def mark_read(self, nid):
        def _write():
            for x in self._items:
                if x.get("id") == nid and not x.get("read"):
                    x["read"] = True
                    return True
            return False
        try:
            ok = self._locked(_write)
        except Exception:
            return False
        if ok:
            self._publish(ev.NOTIFICATIONS_CHANGED, reason="read")
        return ok

    def dismiss(self, nid):
        def _write():
            n = len(self._items)
            self._items = [x for x in self._items if x.get("id") != nid]
            return len(self._items) != n
        try:
            ok = self._locked(_write)
        except Exception:
            return False
        if ok:
            self.dismissed += 1
            self._publish(ev.NOTIFICATION_DISMISSED, id=nid)
            self._publish(ev.NOTIFICATIONS_CHANGED, reason="dismiss")
        return ok

    def dismiss_all(self):
        def _write():
            n = len(self._items)
            self._items = []
            return n
        try:
            n = self._locked(_write)
        except Exception:
            return 0
        if n:
            self.dismissed += n
            self._publish(ev.NOTIFICATIONS_CHANGED, reason="clear")
        return n

    def _publish(self, name, **payload):
        try:
            self.core.events.publish(name, **payload)
        except Exception:
            pass

    def diagnostics(self):
        return {"store": STORE, "max_items": MAX_ITEMS, "count": len(self._items),
                "unread": self.unread(), "posted": self.posted,
                "dismissed": self.dismissed, "rejected": self.rejected,
                "recovered": self.recovered, "levels": list(LEVELS),
                "actions": len(ACTIONS)}
