#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001 Distro Adapter：把 Ubuntu / Mint / CachyOS 的差异收在集成层。

只读元数据，不执行命令、不改 XFCE 配置。Java 侧已有 DistroAdapter/DistroProfile，
这里提供 Linux 侧壳层需要的同一份视图（当前发行版、包管理器、桌面启动方式）。
"""
import os

PROFILES = {
    "ubuntu": {"title": "Ubuntu", "package_manager": "apt",
               "desktop_launch": "bash /root/start-desktop.sh",
               "icon_theme": "Adwaita", "gdk_stack": "gdk242"},
    "mint": {"title": "Linux Mint", "package_manager": "apt",
             "desktop_launch": "bash /root/start-desktop.sh",
             "icon_theme": "Mint-X", "gdk_stack": "gdk242"},
    "cachyos": {"title": "CachyOS", "package_manager": "pacman",
                "desktop_launch": "bash /root/start-desktop.sh",
                "icon_theme": "Adwaita", "gdk_stack": "gdk242"},
}
DEFAULT_FLAVOR = "ubuntu"

OS_RELEASE_IDS = {
    "ubuntu": "ubuntu", "debian": "ubuntu",
    "linuxmint": "mint", "mint": "mint",
    "cachyos": "cachyos", "arch": "cachyos", "archarm": "cachyos",
    "archlinux": "cachyos",
}


def _flavor_from_os_release(text):
    """解析 /etc/os-release 的 ID=（最可靠，能区分 Mint 与 Ubuntu）。"""
    for line in (text or "").splitlines():
        s = line.strip()
        if s.startswith("ID="):
            v = s[3:].strip().strip('"').lower()
            if v in OS_RELEASE_IDS:
                return OS_RELEASE_IDS[v]
    return None


def _flavor_from_system(text):
    """system 文件存的是 os-release 的 NAME（如 "Arch Linux ARM" / "Ubuntu"）。"""
    v = (text or "").strip().lower()
    if "cachy" in v or "arch" in v:
        return "cachyos"
    if "mint" in v:
        return "mint"
    if "ubuntu" in v or "debian" in v:
        return "ubuntu"
    return None


class DistroAdapter(object):
    def __init__(self, conf_dir, logger=None, os_release_path=None):
        self.conf_dir = conf_dir
        self._logger = logger
        # 1.35.0-r1（INS-003-01）：可注入 os-release 路径，自检不依赖当前主机发行版
        self.os_release_path = os_release_path or "/etc/os-release"
        self.ok = True

    def _log(self, *a):
        if self._logger:
            try:
                self._logger(*a)
            except Exception:
                pass

    def flavor(self):
        """优先 /etc/os-release 的 ID（三套 rootfs 各自真实），再退回 system 文件。

        system 文件存的是 os-release 的 NAME：CachyOS 为 "Arch Linux ARM"、
        Mint 与 Ubuntu 都是 "Ubuntu"，单靠它无法区分三套发行版。
        """
        try:
            with open(self.os_release_path, "r", encoding="utf-8", errors="replace") as f:
                hit = _flavor_from_os_release(f.read(4096))
            if hit:
                return hit
        except Exception:
            pass
        try:
            with open(os.path.join(self.conf_dir, "system"), "r",
                      encoding="utf-8", errors="replace") as f:
                hit = _flavor_from_system(f.read(256))
            if hit:
                return hit
        except Exception:
            pass
        return DEFAULT_FLAVOR

    def profile(self):
        f = self.flavor()
        p = dict(PROFILES.get(f, PROFILES[DEFAULT_FLAVOR]))
        p["flavor"] = f
        return p

    def differences(self):
        """供 UI/控制中心显示：哪些项随发行版变化。"""
        return {"package_manager": True, "desktop_launch": False,
                "icon_theme": True, "gdk_stack": False,
                "xfce_config_paths": False}
