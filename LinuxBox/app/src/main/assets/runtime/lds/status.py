#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-006 StatusProvider：Linux 侧真实状态 + 宿主侧状态，明确区分两者。

LinuxStatus 从 /proc、statvfs、/sys/class/net 采集，不起 shell 子进程；
HostStatus 由 HostBridgeAdapter 从 App 写的文件读取。
"""
import os

from . import eventbus


class LinuxStatus(object):
    def __init__(self, cpu_percent=None, mem_total=0, mem_available=0,
                 disk_total=0, disk_free=0, net_state="网络", net_color="#B3B3B3"):
        self.cpu_percent = cpu_percent
        self.mem_total = mem_total
        self.mem_available = mem_available
        self.disk_total = disk_total
        self.disk_free = disk_free
        self.net_state = net_state
        self.net_color = net_color

    def as_dict(self):
        return {"cpu_percent": self.cpu_percent, "mem_total": self.mem_total,
                "mem_available": self.mem_available, "disk_total": self.disk_total,
                "disk_free": self.disk_free, "net_state": self.net_state,
                "net_color": self.net_color}


def read_cpu_percent():
    """一次采样返回粗略 CPU 占用（两次 /proc/stat 间隔太短会失真，用差值法）。"""
    try:
        with open("/proc/stat", "r", encoding="utf-8", errors="replace") as f:
            parts = f.readline().split()
        if len(parts) < 5 or parts[0] != "cpu":
            return None
        vals = [int(x) for x in parts[1:5]]
        total = sum(vals) + sum(int(x) for x in parts[5:8] if x.isdigit())
        idle = vals[3]
        return (total, idle)
    except Exception:
        return None


def sample_cpu(prev=None):
    cur = read_cpu_percent()
    if cur is None:
        return None, None
    if prev is None:
        return cur, None
    dt = cur[0] - prev[0]
    di = cur[1] - prev[1]
    if dt <= 0:
        return cur, None
    return cur, max(0.0, min(100.0, (1.0 - float(di) / dt) * 100.0))


def read_memory():
    total = avail = 0
    try:
        with open("/proc/meminfo", "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    total = int(line.split()[1]) * 1024
                elif line.startswith("MemAvailable:"):
                    avail = int(line.split()[1]) * 1024
    except Exception:
        pass
    return total, avail


def read_disk(path="/"):
    try:
        st = os.statvfs(path)
        return st.f_blocks * st.f_frsize, st.f_bavail * st.f_frsize
    except Exception:
        return 0, 0


def net_state():
    """复用 1.25.0 顶栏的真实网络状态判定；颜色必须是 #RRGGBB（Pango 不认 rgba）。"""
    best = ""
    try:
        for n in sorted(os.listdir("/sys/class/net")):
            if n == "lo":
                continue
            try:
                with open("/sys/class/net/%s/operstate" % n,
                          "r", encoding="utf-8", errors="replace") as f:
                    st = f.read().strip()
            except Exception:
                continue
            if st == "up":
                if n.startswith("wl"):
                    best = "无线"
                elif n.startswith("eth") or n.startswith("en"):
                    best = best or "有线"
                else:
                    best = best or "已连接"
        if not best:
            return "未连接", "#8C8C8C"
    except Exception:
        return "网络", "#B3B3B3"
    return best, "#50DC8C"


class StatusProvider(object):
    def __init__(self, core, logger=None):
        self.core = core
        self._logger = logger
        self._cpu_prev = read_cpu_percent()
        self._last = None

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def linux_status(self):
        self._cpu_prev, cpu = sample_cpu(self._cpu_prev)
        mt, ma = read_memory()
        dt, df = read_disk()
        st, color = net_state()
        return LinuxStatus(cpu_percent=cpu, mem_total=mt, mem_available=ma,
                           disk_total=dt, disk_free=df, net_state=st, net_color=color)

    def host_status(self):
        try:
            return self.core.host_bridge.host_status()
        except Exception:
            from .integration.hostbridge import HostStatus
            return HostStatus(available=False)

    def snapshot(self):
        snap = {"host": self.host_status().as_dict(),
                "linux": self.linux_status().as_dict()}
        self._last = snap
        return snap

    def refresh(self):
        snap = self.snapshot()
        try:
            self.core.events.publish(eventbus.STATUS_UPDATED, snapshot=snap)
        except Exception:
            pass
        return snap
