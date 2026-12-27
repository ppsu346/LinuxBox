#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-003 AppRegistry：应用注册中心。

职责：扫描 .desktop 文件、按 Desktop Entry 规范解析、建立索引、缓存图标、监测增删、搜索。
不执行任何命令；图标查找限定在 XDG 图标目录并带深度/数量上限（禁止无边界扫描文件系统）。
"""
import os
import re
import threading

from . import eventbus as ev

DESKTOP_DIRS = [
    "/usr/share/applications",
    os.path.expanduser("~/.local/share/applications"),
    "/usr/local/share/applications",
]
ICON_DIRS = [
    os.path.expanduser("~/.local/share/icons"),
    "/usr/share/icons",
    "/usr/share/pixmaps",
]
ICON_EXTS = (".png", ".svg", ".xpm", ".svgz")
ICON_CACHE_MAX = 512
FILE_LIMIT = 65536
WALK_MAX_DEPTH = 3
WALK_MAX_DIRS = 256

CATEGORIES = [
    ("Internet", "网络"), ("Network", "网络"), ("WebBrowser", "网络"),
    ("Development", "开发"), ("IDE", "开发"), ("TextEditor", "开发"),
    ("Graphics", "图形"), ("3DGraphics", "图形"),
    ("Multimedia", "影音"), ("AudioVideo", "影音"), ("Player", "影音"),
    ("Office", "办公"), ("Spreadsheet", "办公"), ("WordProcessor", "办公"),
    ("System", "系统"), ("Settings", "系统"), ("PackageManager", "系统"),
    ("Utility", "工具"), ("TerminalEmulator", "工具"), ("FileManager", "工具"),
    ("Education", "教育"), ("Game", "游戏"), ("Science", "科学"),
]

# Dock 默认固定项：顺序沿用 1.34.0 LAUNCHERS，保证界面不因重构而变样；
# 按 app_id 匹配 .desktop，找不到（或不可启动）就跳过，不显示死图标。
DEFAULT_PINNED = [
    "xfce4-appfinder", "lb-web", "lb-code", "lb-blender",
    "lb-files", "lb-term", "lb-store", "lb-settings",
]


def category_of(entry):
    for key, zh in CATEGORIES:
        if key in entry.categories:
            return zh
    return "其他"


class DesktopEntry(object):
    FIELDS = ("app_id", "name", "comment", "exec", "icon", "categories",
              "startup_wm_class", "terminal", "try_exec", "hidden",
              "no_display", "only_show_in", "not_show_in", "source", "path")

    def __init__(self, **kw):
        for k in self.FIELDS:
            setattr(self, k, kw.get(k))
        self.categories = self.categories or []
        self.only_show_in = self.only_show_in or []
        self.not_show_in = self.not_show_in or []
        self.terminal = bool(self.terminal)
        self.hidden = bool(self.hidden)
        self.no_display = bool(self.no_display)

    def as_dict(self):
        return dict((k, getattr(self, k)) for k in self.FIELDS)

    @property
    def visible(self):
        return not (self.hidden or self.no_display)


def _localized(raw, key, locale="zh_CN"):
    """Desktop Entry 本地化键：Name[zh_CN] > Name[zh] > Name。"""
    for suffix in ("[%s]" % locale, "[%s]" % locale.split("_")[0], ""):
        v = raw.get(key + suffix)
        if v:
            return v
    return ""


def _as_bool(v):
    return str(v).strip().lower() == "true"


def _as_list(v):
    return [x.strip() for x in str(v or "").split(";") if x.strip()]


def parse_desktop_file(path, locale="zh_CN", desktop_env="XFCE"):
    """解析 .desktop → DesktopEntry；不合规范/不该显示时返回 None。"""
    try:
        if os.path.getsize(path) > FILE_LIMIT:
            return None
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            lines = f.readlines()
    except Exception:
        return None
    raw = {}
    in_entry = False
    for line in lines:
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        if s.startswith("[") and s.endswith("]"):
            in_entry = (s == "[Desktop Entry]")
            continue
        if not in_entry or "=" not in s:
            continue
        k, _, v = s.partition("=")
        k, v = k.strip(), v.strip()
        if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
            v = v[1:-1]
        raw[k] = v
    if str(raw.get("Type", "Application")).strip() != "Application":
        return None
    exec_str = raw.get("Exec", "")
    if not exec_str:
        return None
    only = _as_list(raw.get("OnlyShowIn"))
    notin = _as_list(raw.get("NotShowIn"))
    if only and desktop_env not in only:
        return None
    if notin and desktop_env in notin:
        return None
    app_id = os.path.splitext(os.path.basename(path))[0]
    return DesktopEntry(
        app_id=app_id,
        name=_localized(raw, "Name", locale) or app_id,
        comment=_localized(raw, "Comment", locale),
        exec=exec_str,
        icon=raw.get("Icon", ""),
        categories=_as_list(raw.get("Categories")),
        startup_wm_class=raw.get("StartupWMClass", ""),
        terminal=_as_bool(raw.get("Terminal", "false")),
        try_exec=raw.get("TryExec", ""),
        hidden=_as_bool(raw.get("Hidden", "false")),
        no_display=_as_bool(raw.get("NoDisplay", "false")),
        only_show_in=only,
        not_show_in=notin,
        source="desktop-entry",
        path=path,
    )


class AppRegistry(object):
    def __init__(self, conf_dir, commands=None, logger=None, search_dirs=None, icon_dirs=None,
                 events=None):
        self.conf_dir = conf_dir
        self.commands = commands
        self._logger = logger
        self.events = events
        self.search_dirs = list(search_dirs if search_dirs is not None else DESKTOP_DIRS)
        self.icon_dirs = list(icon_dirs if icon_dirs is not None else ICON_DIRS)
        # 自带图标目录（dock-*.png / mb-logo.png）优先级最高
        self.icon_dirs.insert(0, os.path.join(conf_dir, "icons"))
        self._lock = threading.RLock()
        self._apps = []
        self._by_id = {}
        self._by_class = {}
        self._signature = ""
        self._icon_cache = {}
        self.icon_cache_hits = 0
        self.scan_count = 0
        try:
            os.makedirs(os.path.join(conf_dir, "icons"), exist_ok=True)
        except Exception:
            pass

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    # ---------- 扫描 / 索引 ----------
    def _index_signature(self):
        parts = []
        for d in self.search_dirs:
            try:
                names = sorted(os.listdir(d))
            except Exception:
                continue
            for n in names:
                if not n.endswith(".desktop"):
                    continue
                p = os.path.join(d, n)
                try:
                    st = os.stat(p)
                    parts.append("%s:%d:%d" % (p, int(st.st_mtime), st.st_size))
                except Exception:
                    pass
        return "|".join(parts)

    @staticmethod
    def try_exec_ok(entry, commands=None):
        if not entry.try_exec:
            return True
        p = entry.try_exec
        if os.path.isabs(p):
            return os.path.isfile(p) and os.access(p, os.X_OK)
        for d in os.environ.get("PATH", "/usr/bin:/bin:/usr/sbin").split(":"):
            q = os.path.join(d, p)
            if os.path.isfile(q) and os.access(q, os.X_OK):
                return True
        return False

    def scan(self, force=False):
        """签名不变就不重解析（避免每次打开 Dock 都扫文件系统）。"""
        with self._lock:
            sig = self._index_signature()
            if not force and sig == self._signature:
                return self._apps
            apps, by_id, by_class = [], {}, {}
            for d in self.search_dirs:
                try:
                    names = sorted(os.listdir(d))
                except Exception:
                    continue
                for n in names:
                    if not n.endswith(".desktop"):
                        continue
                    e = parse_desktop_file(os.path.join(d, n))
                    if e is None or not e.visible:
                        continue
                    if not self.try_exec_ok(e, self.commands):
                        continue
                    apps.append(e)
                    by_id[e.app_id] = e
                    if e.startup_wm_class:
                        by_class[e.startup_wm_class.lower()] = e
            changed = sig != self._signature
            self._apps, self._by_id, self._by_class, self._signature = apps, by_id, by_class, sig
            self.scan_count += 1
            self._log("registry scan", "apps=%d sig_len=%d changed=%s" % (len(apps), len(sig), changed))
        if changed and self.events:
            try:
                self.events.publish(ev.REGISTRY_CHANGED, apps=len(apps))
            except Exception:
                pass
        return self._apps

    def refresh(self):
        """供 Dock 的低频轮询调用：变了返回 True。"""
        before = self._signature
        self.scan()
        return self._signature != before

    # ---------- 查询 ----------
    def apps(self, force=False):
        self.scan(force=force)
        with self._lock:
            return list(self._apps)

    def as_dicts(self):
        return [e.as_dict() for e in self.apps()]

    def get(self, app_id):
        self.scan()
        with self._lock:
            return self._by_id.get(app_id)

    def search(self, query, fields=None):
        q = (query or "").strip().lower()
        if not q:
            return self.apps()
        fields = fields or ("name", "comment", "exec", "categories", "app_id")
        out = []
        for e in self.apps():
            blob = " ".join(str(getattr(e, f, "") or "") for f in fields).lower()
            if q in blob:
                out.append(e)
        return out

    def by_category(self, category=None):
        out = {}
        for e in self.apps():
            out.setdefault(category_of(e), []).append(e)
        return out.get(category, []) if category else out

    def by_wm_class(self, cls):
        """窗口 WM_CLASS → 应用；兼容 1.34.0 的 CLASS_ICONS 片段匹配习惯。"""
        self.scan()
        c = (cls or "").lower()
        with self._lock:
            for key, e in self._by_class.items():
                if key and key in c:
                    return e
        for e in self.apps():
            aid = e.app_id.lower()
            if aid and aid in c:
                return e
        return None

    def default_pinned(self):
        """dock.json pinned 为空时的默认固定项（只返回真实存在的应用）。"""
        self.scan()
        return [a for a in DEFAULT_PINNED if a in self._by_id]

    def signature(self):
        return self._signature

    # ---------- 图标 ----------
    def resolve_icon(self, icon):
        """按 freedesktop 规则在限定目录里找 PNG/SVG/XPM；结果（含未命中）缓存。"""
        if not icon:
            return None
        with self._lock:
            if icon in self._icon_cache:
                self.icon_cache_hits += 1
                return self._icon_cache[icon]
        path = None
        if os.path.isabs(icon):
            path = icon if os.path.isfile(icon) else None
        else:
            name = os.path.splitext(icon)[0] if icon.lower().endswith(ICON_EXTS) else icon
            for d in self.icon_dirs:
                if path:
                    break
                for ext in ICON_EXTS:
                    p = os.path.join(d, name + ext)
                    if os.path.isfile(p):
                        path = p
                        break
                if not path and os.path.isdir(d):
                    path = self._walk_icon(d, name)
        with self._lock:
            if len(self._icon_cache) >= ICON_CACHE_MAX:
                for k in list(self._icon_cache.keys())[:ICON_CACHE_MAX // 2]:
                    self._icon_cache.pop(k, None)
            self._icon_cache[icon] = path
        return path

    @staticmethod
    def _walk_icon(root, name):
        """有边界的浅层遍历（hicolor/48x48/apps 这类子目录）。"""
        dirs = 0
        for cur, subdirs, files in os.walk(root):
            depth = cur[len(root):].count(os.sep)
            if depth > WALK_MAX_DEPTH:
                subdirs[:] = []
                continue
            dirs += 1
            if dirs > WALK_MAX_DIRS:
                break
            subdirs[:] = sorted(subdirs)[:24]
            for ext in ICON_EXTS:
                if name + ext in files:
                    return os.path.join(cur, name + ext)
        return None
