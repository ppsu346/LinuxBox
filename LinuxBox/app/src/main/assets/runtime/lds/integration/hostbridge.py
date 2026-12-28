#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-016 HostBridge Adapter：Android 宿主 ↔ Linux 桌面互通的 Linux 侧接口（v2）。

沿用 1.25.0 起就稳定的文件通道，不引入新的桥接服务：
  - 宿主 → Linux：StatusBridge 写 ~/.cache/linuxbox/status（电量/充电/音量/宿主网络/设备）；
  - Linux → 宿主：<conf_dir>/req/<key>（信号灯）+ <key>.payload（有界文本），
    DesktopActivity 轮询到即删并执行（剪贴板 / 通知 / 导入 / 导出）；
  - 宿主 → Linux 动作：<conf_dir>/action（DS-014 宿主动作通道）；
  - 剪贴板：Android→Linux 已有 clipd.py（/root/.clipboard/in.txt + in.sig → xclip），
    这里补齐 Linux→Android 的 clipboard 请求与 Android→Linux 的读取入口。

明确区分（任务书 3.1）：
  HostStatus  —— Android 电量 / 充电 / 音量 / 宿主网络 / 设备（由 App 侧提供）
  LinuxStatus —— Linux CPU / 内存 / 磁盘 / 网络（由运行环境采集，见 lds.status）

要求：接口有版本、每个请求有超时语义、通信失败 UI 不卡死、文件有大小上界、
Linux 进程不能任意读取 Android 私有数据（只在白名单根目录下读写）。
"""
import os
import shutil
import time

INTERFACE_VERSION = 2
REQUEST_KEYS = frozenset(["kbd", "gesture", "fab", "clipboard", "notify",
                          "import", "export"])
STATUS_LIMIT = 8192
PAYLOAD_LIMIT = 8192
CLIP_LIMIT = 64 * 1024
FILE_LIMIT = 64 * 1024 * 1024
HOST_STATUS_TIMEOUT = 30.0       # 宿主状态超过 30s 未刷新即视为 stale
REQUEST_TIMEOUT = 5.0            # 请求被消费的预期时间（只做超时语义，不阻塞 UI）
IMPORT_ROOTS = ("/root/传入", "/sdcard")
EXPORT_ROOTS = ("/root", "/home")
EXPORT_TARGET = "/sdcard/Download/LinuxBox"


class HostStatus(object):
    def __init__(self, battery=None, charging=False, volume=None, network="",
                 device="", version=0, timestamp=0, available=False, fresh=False):
        self.battery = battery
        self.charging = charging
        self.volume = volume
        self.network = network       # Android 侧网络类型，与 Linux 网络判定无关
        self.device = device
        self.version = version       # 宿主写状态文件时的接口版本，0 = 旧版
        self.timestamp = timestamp
        self.available = available   # 状态文件是否读到有效内容
        self.fresh = fresh           # 是否在超时窗口内刷新过

    def as_dict(self):
        return {"battery": self.battery, "charging": self.charging,
                "volume": self.volume, "network": self.network,
                "device": self.device, "version": self.version,
                "timestamp": self.timestamp, "available": self.available,
                "fresh": self.fresh}


class HostBridgeAdapter(object):
    def __init__(self, conf_dir, cache_dir=None, logger=None, commands=None):
        self.conf_dir = conf_dir
        self.cache_dir = cache_dir or os.path.expanduser("~/.cache/linuxbox")
        self.clipboard_dir = os.path.join(self.conf_dir, "clipboard")
        self.clip_bridge_dir = os.path.expanduser("~/.clipboard")
        self._commands = commands
        self._logger = logger
        self.interface_version = INTERFACE_VERSION
        self.ok = True
        self.requests_sent = 0
        self.request_errors = 0
        self.clipboard_reads = 0
        self.clipboard_writes = 0
        self.last_clipboard_result = {"android_ok": False, "x_clipboard_ok": False}
        self.file_ops = 0
        self.last_error = ""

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

    @staticmethod
    def _atomic_text(path, text, limit):
        """写有界文本（临时文件 + os.replace），不执行任何命令。"""
        if len(text.encode("utf-8", "replace")) > limit:
            return False
        try:
            os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
            tmp = "%s.tmp-%d" % (path, os.getpid())
            with open(tmp, "w", encoding="utf-8") as f:
                f.write(text)
            os.replace(tmp, path)
            return True
        except Exception:
            return False

    # ---------- 宿主状态 ----------
    def status_path(self):
        return os.path.join(self.cache_dir, "status")

    def host_status(self):
        """解析 StatusBridge 写的小文件；兼容旧的 3 行格式。"""
        body = self._safe_read(self.status_path())
        if not body:
            return HostStatus(available=False)
        values = {}
        for line in body.splitlines():
            k, _, v = line.strip().partition("=")
            k, v = k.strip(), v.strip()
            if k:
                values[k] = v
        pct = None
        try:
            pct = int(values.get("battery", ""))
        except ValueError:
            pass
        if pct is None or pct < 0:
            return HostStatus(available=False)
        try:
            vol = int(values.get("volume", ""))
        except ValueError:
            vol = None
        try:
            ts = int(values.get("timestamp", "") or 0)
        except ValueError:
            ts = 0
        try:
            ver = int(values.get("interface", "") or 0)
        except ValueError:
            ver = 0
        age = max(0.0, time.time() - ts) if ts else 0.0
        return HostStatus(battery=pct, charging=values.get("charging") == "1",
                          volume=vol, network=values.get("network", "")[:32],
                          device=values.get("device", "")[:64], version=ver,
                          timestamp=ts, available=True,
                          fresh=(ts == 0 or age <= HOST_STATUS_TIMEOUT))

    def get_battery_status(self):
        st = self.host_status()
        return {"available": st.available, "battery": st.battery,
                "charging": st.charging, "volume": st.volume, "fresh": st.fresh}

    def get_host_network_status(self):
        st = self.host_status()
        return {"available": st.available, "network": st.network or "未提供",
                "fresh": st.fresh, "note": "Android 宿主网络，不等于 Linux 容器网络"}

    # ---------- 请求通道（Linux → 宿主） ----------
    def request(self, key, payload=None):
        """写请求文件当信号灯，App 轮询到即删并执行。只允许已知 key。"""
        if key not in REQUEST_KEYS:
            return False
        try:
            d = os.path.join(self.conf_dir, "req")
            os.makedirs(d, exist_ok=True)
            if payload is not None:
                if not self._atomic_text(os.path.join(d, key + ".payload"),
                                         str(payload), PAYLOAD_LIMIT):
                    self.request_errors += 1
                    return False
            with open(os.path.join(d, key), "w"):
                pass
            self.requests_sent += 1
            self._log("hostbridge req", key, "payload=", bool(payload))
            return True
        except Exception as e:
            self.request_errors += 1
            self.last_error = type(e).__name__
            self._log("hostbridge req fail", key, type(e).__name__)
            return False

    def take_action(self):
        """DS-014：取走宿主侧写来的动作请求（一次性信号文件），零子进程。"""
        p = os.path.join(self.conf_dir, "action")
        body = self._safe_read(p, 256).strip()
        if not body:
            return None
        try:
            os.remove(p)
        except Exception:
            pass
        return body.split()[0][:64]

    # ---------- 剪贴板互通 ----------
    def read_clipboard(self):
        """读宿主递来的剪贴板文本。

        1.35.0-r1（DS-016-01）：Java ClipBridge.send() 写的是 ~/.clipboard/in.txt，
        优先读 clip_bridge_dir；<conf_dir>/clipboard/in.txt 仅作旧路径兼容回退。
        """
        body = self._safe_read(os.path.join(self.clip_bridge_dir, "in.txt"), CLIP_LIMIT)
        if not body:
            body = self._safe_read(os.path.join(self.clipboard_dir, "in.txt"), CLIP_LIMIT)
        if body:
            self.clipboard_reads += 1
        return body or None

    def write_clipboard(self, text):
        """Linux → 宿主 + Linux 侧 X 剪贴板，两条通道都是文件 IO，无 shell。

        1) <conf_dir>/clipboard/out.txt + req/clipboard：App 轮询后写入 Android ClipboardManager；
        2) ~/.clipboard/in.txt + in.sig：既有 clipd.py 把它灌进 X CLIPBOARD。
        """
        s = str(text or "")[:CLIP_LIMIT]
        if not s:
            return False
        ok_out = self._atomic_text(os.path.join(self.clipboard_dir, "out.txt"),
                                   s, CLIP_LIMIT)
        ok_req = self.request("clipboard", s)
        ok_x = self._atomic_text(os.path.join(self.clip_bridge_dir, "in.txt"),
                                 s, CLIP_LIMIT)
        if ok_x:
            try:
                sig = os.path.join(self.clip_bridge_dir, "in.sig")
                with open(sig, "w", encoding="utf-8") as f:
                    f.write(str(time.time()))
            except Exception:
                ok_x = False
        # 1.35.0-r1（DS-016-02）：X 剪贴板通道失败不能算整体成功；详细状态留诊断
        self.last_clipboard_result = {"android_ok": bool(ok_out and ok_req),
                                      "x_clipboard_ok": bool(ok_x)}
        all_ok = bool(ok_out and ok_req and ok_x)
        self.clipboard_writes += 1 if all_ok else 0
        return all_ok

    # ---------- 文件互通（用户授权范围内） ----------
    @staticmethod
    def _under(path, roots):
        try:
            real = os.path.realpath(path)
            return any(real == r or real.startswith(r + os.sep) for r in roots)
        except Exception:
            return False

    def import_file(self, path):
        """导入：只认 Android 已经授权的共享目录（传入 / sdcard），不触碰私有数据。

        返回可导入文件的信息并给宿主发一次信号；真正的「用户授权」发生在 Android 侧
        把文件放进共享目录（分享 / 文件选择器），Linux 侧不越过这道边界。
        """
        try:
            if not self._under(path, IMPORT_ROOTS) or not os.path.isfile(path):
                return {"ok": False, "reason": "outside-shared-root"}
            size = os.path.getsize(path)
            if size > FILE_LIMIT:
                return {"ok": False, "reason": "too-large"}
            info = {"ok": True, "path": path, "name": os.path.basename(path),
                    "size": size, "root": "shared"}
            self.file_ops += 1
            self.request("import", info["name"][:256])
            return info
        except Exception as e:
            return {"ok": False, "reason": type(e).__name__}

    def export_file(self, path):
        """导出：Linux 侧把文件复制到 Android 可见的下载目录，并发信号让宿主提示用户。"""
        try:
            if not self._under(path, EXPORT_ROOTS) or not os.path.isfile(path):
                return {"ok": False, "reason": "outside-linux-root"}
            size = os.path.getsize(path)
            if size > FILE_LIMIT:
                return {"ok": False, "reason": "too-large"}
            target_dir = EXPORT_TARGET if os.path.isdir("/sdcard") else \
                os.path.join(self.conf_dir, "exports")
            os.makedirs(target_dir, exist_ok=True)
            dst = os.path.join(target_dir, os.path.basename(path))
            shutil.copyfile(path, dst)
            out = {"ok": True, "path": path, "target": dst, "size": size}
            self.file_ops += 1
            self.request("export", os.path.basename(dst)[:256])
            return out
        except Exception as e:
            return {"ok": False, "reason": type(e).__name__}

    # ---------- 通知与信息 ----------
    def send_notification(self, text):
        """请求宿主弹一条提示（App 侧 Toast，不需要通知权限）。"""
        return self.request("notify", str(text or "")[:200])

    def display_info(self):
        """读 start-desktop.sh 落下的 dpi / geom / system / gdk-scale（只读）。"""
        out = {}
        for key in ("dpi", "geom", "system", "gdk-scale"):
            out[key.replace("-", "_")] = self._safe_read(
                os.path.join(self.conf_dir, key), 256).strip()
        return out

    def get_display_info(self):
        return self.display_info()

    def get_host_info(self):
        st = self.host_status()
        return {"interface_version": self.interface_version,
                "host_interface_version": st.version,
                "status_path": self.status_path(),
                "status_timeout": HOST_STATUS_TIMEOUT,
                "request_timeout": REQUEST_TIMEOUT,
                "request_keys": sorted(REQUEST_KEYS),
                "capabilities": ["battery", "host-network", "device", "clipboard",
                                 "notification", "import", "export", "display"],
                "display": self.display_info(),
                "status": st.as_dict(),
                "timestamp": int(time.time())}

    def diagnostics(self):
        return {"interface_version": self.interface_version,
                "request_keys": sorted(REQUEST_KEYS),
                "requests_sent": self.requests_sent,
                "request_errors": self.request_errors,
                "clipboard_reads": self.clipboard_reads,
                "clipboard_writes": self.clipboard_writes,
                "file_ops": self.file_ops,
                "last_clipboard_result": dict(self.last_clipboard_result),
                "last_error": self.last_error,
                "status": self.host_status().as_dict()}
