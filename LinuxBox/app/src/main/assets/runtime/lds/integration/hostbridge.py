#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 HostBridge Adapter：Android 宿主 ↔ Linux 桌面互通的 Linux 侧接口。

沿用 1.25.0 起就稳定的文件通道（StatusBridge 写 ~/.cache/linuxbox/status，
DesktopActivity 轮询 ~/.config/linuxbox/req/<key>），不引入新的桥接服务。

状态模型明确区分（任务书 3.1）：
  HostStatus  —— Android 电量 / 充电 / 音量 / 宿主网络（由 App 侧提供）
  LinuxStatus —— Linux CPU / 内存 / 磁盘 / 网络（由运行环境采集，见 lds.status）
"""
import os
import time

INTERFACE_VERSION = 1
REQUEST_KEYS = frozenset(["kbd", "gesture", "fab"])
STATUS_LIMIT = 8192          # 读文件最大字节，避免异常文件拖住 UI


class HostStatus(object):
    def __init__(self, battery=None, charging=False, volume=None, available=False):
        self.battery = battery
        self.charging = charging
        self.volume = volume
        self.available = available     # 宿主状态文件是否读到有效内容

    def as_dict(self):
        return {"battery": self.battery, "charging": self.charging,
                "volume": self.volume, "available": self.available}


class HostBridgeAdapter(object):
    def __init__(self, conf_dir, cache_dir=None, logger=None):
        self.conf_dir = conf_dir
        self.cache_dir = cache_dir or os.path.expanduser("~/.cache/linuxbox")
        self._logger = logger
        self.interface_version = INTERFACE_VERSION
        self.ok = True

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    @staticmethod
    def _safe_read(path, limit=STATUS_LIMIT):
        """有上界的读；文件不存在/过大/异常一律返回空串，不抛异常、不阻塞。"""
        try:
            if not os.path.isfile(path):
                return ""
            if os.path.getsize(path) > limit:
                return ""
            with open(path, "r", encoding="utf-8", errors="replace") as f:
                return f.read(limit)
        except Exception:
            return ""

    def status_path(self):
        return os.path.join(self.cache_dir, "status")

    def host_status(self):
        """解析 App 侧 StatusBridge 写的小文件（battery/charging/volume）。"""
        body = self._safe_read(self.status_path())
        if not body:
            return HostStatus(available=False)
        pct, chg, vol = None, False, None
        for line in body.splitlines():
            k, _, v = line.strip().partition("=")
            try:
                if k == "battery":
                    pct = int(v)
                elif k == "charging":
                    chg = v.strip() == "1"
                elif k == "volume":
                    vol = int(v)
            except ValueError:
                pass
        if pct is None or pct < 0:
            return HostStatus(available=False)
        return HostStatus(battery=pct, charging=chg, volume=vol, available=True)

    def request(self, key):
        """写请求文件当信号灯，App 轮询到即删并执行。只允许已知 key。"""
        if key not in REQUEST_KEYS:
            return False
        try:
            d = os.path.join(self.conf_dir, "req")
            os.makedirs(d, exist_ok=True)
            with open(os.path.join(d, key), "w"):
                pass
            self._log("hostbridge req", key)
            return True
        except Exception:
            self._log("hostbridge req fail", key)
            return False

    def take_action(self):
        """DS-014：取走宿主侧写来的动作请求（一次性信号文件），零子进程。

        Android 侧手势/外接键盘识别出动作后写 <conf_dir>/action（纯文本动作名），
        App 侧轮询通道的对称实现；读后立即删除，避免重复执行。文件有大小上界，
        动作名是否合法由 ShortcutManager.execute 的白名单判定。
        """
        p = os.path.join(self.conf_dir, "action")
        body = self._safe_read(p, 256).strip()
        if not body:
            return None
        try:
            os.remove(p)
        except Exception:
            pass
        return body.split()[0][:64]

    def display_info(self):
        """读 start-desktop.sh 落下的 dpi / geom / system / gdk-scale（只读）。"""
        out = {}
        for key in ("dpi", "geom", "system", "gdk-scale"):
            out[key.replace("-", "_")] = self._safe_read(
                os.path.join(self.conf_dir, key), 256).strip()
        return out

    def get_host_info(self):
        return {"interface_version": self.interface_version,
                "status_path": self.status_path(),
                "request_keys": sorted(REQUEST_KEYS),
                "display": self.display_info(),
                "timestamp": int(time.time())}

    # 以下接口在 DS-016 才落地；第一阶段明确保留并降级，不伪造状态。
    def read_clipboard(self):
        return None

    def write_clipboard(self, text):
        return False

    def import_file(self, path):
        return False

    def export_file(self, path):
        return False

    def send_notification(self, text):
        return False
