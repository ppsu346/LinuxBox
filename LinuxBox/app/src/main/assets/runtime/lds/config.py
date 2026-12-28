#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-002 DesktopConfig：按模块独立的 JSON 配置系统。

要求：有 schema version、默认值、配置迁移、临时文件 + 原子替换、损坏时恢复默认并保留备份；
不把用户的 Dock 配置与系统发行版配置混在一起（全部放在 ~/.config/linuxbox/*.json）。
"""
import copy
import json
import os
import threading
import time

from . import SCHEMA_VERSION

MODULES = ("desktop", "dock", "appearance", "launcher", "shortcuts", "workspaces",
           "notifications", "plugins")

DEFAULTS = {
    "desktop": {
        "schema_version": SCHEMA_VERSION,
        "shell_version": "1.0.0",
        "layout": "auto",            # auto / landscape / portrait
        "modules": {
            "dock": True, "topbar": True, "launcher": True,
            "window_overview": False, "control_center": False,
        },
        "autofit": True,
    },
    "dock": {
        "schema_version": SCHEMA_VERSION,
        "pinned": [],                 # app_id 列表；空 = 由 AppRegistry 给默认固定项
        "icon_size": 44,
        "position": "bottom",
        "autohide": False,
        "show_running": True,
        "rescan_seconds": 8,
    },
    "appearance": {
        "schema_version": SCHEMA_VERSION,
        "theme": "accent",            # 只读镜像：真正落 GTK/XFCE 由 start-desktop.sh 负责
        "dark": True,
        "accent": "",
        "preset": "dark",             # DS-017 LDS 主题预设（dark/light/contrast）
    },
    "launcher": {
        "schema_version": SCHEMA_VERSION,
        "recent": [],
        "favorites": [],
        "search_fields": ["name", "comment", "exec", "categories"],
    },
    "shortcuts": {
        "schema_version": SCHEMA_VERSION,
        "gestures": True,            # DS-014：触控手势总开关（关闭后不消费任何动作）
        "bindings": {
            "Super": "launcher",
            "Super+space": "search",
            "Super+Tab": "switch-window",
            "Super+d": "show-desktop",
            "Super+comma": "control-center",
            "Super+n": "notifications",
            "Alt+Tab": "switch-window",
            "Ctrl+Alt+t": "terminal",
        },
    },
    "workspaces": {
        "schema_version": SCHEMA_VERSION,
        "count": 1,
        "names": ["主桌面"],
    },
    # DS-015：通知中心开关（通知实体存在 notifications.json，受 DesktopConfig 原子写保护）
    "notifications": {
        "schema_version": SCHEMA_VERSION,
        "enabled": True,
        "show_badge": True,
        "ttl": 3600,
    },
    # DS-017：插件系统开关（清单独立在 plugins/*.json，异常隔离由 PluginManager 负责）
    "plugins": {
        "schema_version": SCHEMA_VERSION,
        "enabled": True,
        "allow_startup": True,
    },
}

# 迁移链：从 version N 升到 N+1。当前只有 v1，保留框架供后续版本追加。
MIGRATIONS = {}


class ConfigError(Exception):
    pass


def _deep_merge(default, data):
    """1.35.0-r1（DS-002-02）：嵌套字典也补默认键，用户自定义值优先。"""
    out = copy.deepcopy(default)
    for k, v in (data or {}).items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = copy.deepcopy(v)
    return out


class DesktopConfig(object):
    def __init__(self, conf_dir, logger=None):
        self.conf_dir = conf_dir
        self._logger = logger
        self._lock = threading.RLock()
        self._cache = {}
        self._stamps = {}         # module -> (mtime_ns, size)，检测别的进程改了配置
        self._last_check = 0.0
        self.recovered = []       # 本轮发生损坏恢复的模块
        self.migrated = []        # 本轮发生迁移的模块
        try:
            os.makedirs(conf_dir, exist_ok=True)
        except Exception:
            pass
        for m in MODULES:
            self._cache[m] = self._load(m)
            self._stamps[m] = self._stamp(m)

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def path(self, module):
        return os.path.join(self.conf_dir, module + ".json")

    @staticmethod
    def _atomic_write(path, data):
        """临时文件 + fsync + os.replace：写一半崩溃也不会留下半份配置。"""
        d = os.path.dirname(path) or "."
        tmp = os.path.join(d, ".%s.tmp-%d" % (os.path.basename(path), os.getpid()))
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2, sort_keys=True)
            f.write("\n")
            f.flush()
            try:
                os.fsync(f.fileno())
            except OSError:
                pass
        os.replace(tmp, path)
        return True

    def _backup_corrupt(self, module, path):
        try:
            dst = "%s.corrupt-%s" % (path, time.strftime("%Y%m%d-%H%M%S"))
            os.replace(path, dst)
            return dst
        except Exception:
            return None

    def _load(self, module):
        if module not in DEFAULTS:
            raise ConfigError("unknown module: %s" % module)
        default = copy.deepcopy(DEFAULTS[module])
        path = self.path(module)
        if not os.path.isfile(path):
            try:
                self._atomic_write(path, default)
            except Exception as e:
                self._log("config init fail", module, str(e))
            return default
        try:
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict):
                raise ValueError("root is not object")
        except Exception as e:
            backup = self._backup_corrupt(module, path)
            self.recovered.append(module)
            self._log("config corrupt", module, str(e), "backup=", backup)
            try:
                self._atomic_write(path, default)
            except Exception:
                pass
            return default
        ver = data.get("schema_version", 0)
        try:
            ver = int(ver)
        except Exception:
            ver = 0
        if ver != SCHEMA_VERSION:
            data = self._migrate(module, data, ver)
            self.migrated.append("%s:%s->%s" % (module, ver, SCHEMA_VERSION))
            data["schema_version"] = SCHEMA_VERSION
            try:
                self._atomic_write(path, data)
            except Exception:
                pass
        # 1.35.0-r1（DS-002-02）：嵌套默认值（如 shortcuts.bindings）也要升级补齐
        return _deep_merge(default, data)

    def _migrate(self, module, data, from_version):
        v = from_version
        while v < SCHEMA_VERSION:
            fn = MIGRATIONS.get(v)
            if fn:
                try:
                    data = fn(module, data) or data
                except Exception as e:
                    self._log("config migrate fail", module, v, str(e))
                    break
            v += 1
        return data

    # ---------- 读 ----------
    def _stamp(self, module):
        try:
            st = os.stat(self.path(module))
            return (st.st_mtime_ns, st.st_size)
        except Exception:
            return (0, 0)

    def _externally_changed(self, module):
        """别的进程（Launchpad / 控制中心）改了 JSON 时让本进程缓存失效。

        只做 os.stat（无子进程），且 0.4s 内不重复 stat；Dock 的 8s 重扫足够感知。
        """
        now = time.time()
        if now - self._last_check < 0.4:
            return False
        self._last_check = now
        stamp = self._stamp(module)
        changed = stamp != self._stamps.get(module)
        if changed:
            self._stamps[module] = stamp
        return changed

    def get(self, module, key=None, default=None):
        with self._lock:
            data = self._cache.get(module)
            if data is None or self._externally_changed(module):
                data = self._load(module)
                self._cache[module] = data
            if key is None:
                return copy.deepcopy(data)
            return copy.deepcopy(data.get(key, default))

    def all(self):
        with self._lock:
            return dict((m, copy.deepcopy(self._cache.get(m) or self._load(m)))
                        for m in MODULES)

    # ---------- 写 ----------
    @staticmethod
    def _cross_process_lock(path):
        """1.35.0-r1（DS-002-01）：读改写全程持 flock，避免多进程互相覆盖。"""
        import contextlib

        @contextlib.contextmanager
        def _guard():
            f = None
            fcntl = None
            try:
                import fcntl as _fcntl
                fcntl = _fcntl
                f = open(path + ".lock", "a")
            except Exception:
                pass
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
        return _guard()

    def set(self, module, key, value, publish=None):
        if module not in DEFAULTS:
            return False
        with self._lock, self._cross_process_lock(self.path(module)):
            # 锁内重读最新文件，不能拿本进程旧缓存做读改写
            data = copy.deepcopy(self._load(module))
            if data.get(key) == value:
                return True
            data[key] = value
            try:
                self._atomic_write(self.path(module), data)
            except Exception as e:
                self._log("config write fail", module, str(e))
                return False
            self._cache[module] = data
            self._stamps[module] = self._stamp(module)
        if publish:
            try:
                publish(module=module, key=key, value=value)
            except Exception:
                pass
        return True

    def replace(self, module, data, publish=None):
        if module not in DEFAULTS or not isinstance(data, dict):
            return False
        with self._lock, self._cross_process_lock(self.path(module)):
            merged = _deep_merge(DEFAULTS[module], data)
            merged["schema_version"] = SCHEMA_VERSION
            try:
                self._atomic_write(self.path(module), merged)
            except Exception as e:
                self._log("config replace fail", module, str(e))
                return False
            self._cache[module] = merged
            self._stamps[module] = self._stamp(module)
        if publish:
            try:
                publish(module=module, key=None, value=None)
            except Exception:
                pass
        return True

    def reset(self, module):
        return self.replace(module, copy.deepcopy(DEFAULTS[module]))

    def status(self):
        with self._lock:
            return {
                "schema_version": SCHEMA_VERSION,
                "conf_dir": self.conf_dir,
                "modules": dict((m, os.path.isfile(self.path(m))) for m in MODULES),
                "recovered": list(self.recovered),
                "migrated": list(self.migrated),
            }
