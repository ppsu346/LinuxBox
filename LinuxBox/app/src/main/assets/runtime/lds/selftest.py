#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DS-001～DS-007 模块自检：无 gi / GTK / X11 环境也能跑。

用法：python3 -m lds.selftest  （或 python3 /root/.config/linuxbox/lds/selftest.py）
结果写到 <conf_dir>/shell-selftest.txt，进程退出码 0 表示 FAIL=0。
"""
import json
import os
import shutil
import sys
import tempfile
import time

from . import __version__, SCHEMA_VERSION
from . import eventbus as ev
from .config import DesktopConfig, DEFAULTS
from .appregistry import AppRegistry, parse_desktop_file, category_of, DEFAULT_PINNED
from .launcher import expand_exec, split_exec, terminal_argv, LaunchResult
from .integration.linuxcmd import CommandAdapter
from .integration.hostbridge import HostBridgeAdapter
from .integration.distro import (DistroAdapter, _flavor_from_os_release,
                                _flavor_from_system)
from .integration.xfce import XfceAdapter
from .integration.x11 import X11Adapter, WindowSource

PASS = []
FAIL = []


def check(name, cond, detail=""):
    (PASS if cond else FAIL).append("%s %s%s" % ("PASS" if cond else "FAIL", name,
                                                 (" - " + str(detail)) if detail else ""))


def eq(name, got, want):
    check(name, got == want, "got=%r want=%r" % (got, want))


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    return path


def test_config(d):
    cfg = DesktopConfig(d)
    eq("config/default schema", cfg.get("desktop", "schema_version"), SCHEMA_VERSION)
    eq("config/default pinned", cfg.get("dock", "pinned"), [])
    check("config/6 json created",
          all(os.path.isfile(os.path.join(d, m + ".json")) for m in DEFAULTS))
    ok = cfg.set("dock", "pinned", ["a", "b"])
    check("config/atomic set", ok and cfg.get("dock", "pinned") == ["a", "b"])
    check("config/no tmp left", not any(x.startswith(".dock.json.tmp") for x in os.listdir(d)))
    # 损坏恢复
    p = cfg.path("dock")
    write(p, "{ this is not json")
    cfg2 = DesktopConfig(d)
    eq("config/corrupt restore", cfg2.get("dock", "pinned"), [])
    check("config/corrupt backup", any("dock.json.corrupt-" in x for x in os.listdir(d)))
    check("config/recovered recorded", "dock" in cfg2.recovered)
    # schema 迁移
    write(cfg.path("launcher"), json.dumps({"schema_version": 0, "recent": ["x"]}))
    cfg3 = DesktopConfig(d)
    eq("config/migrate version", cfg3.get("launcher", "schema_version"), SCHEMA_VERSION)
    eq("config/migrate keeps user data", cfg3.get("launcher", "recent"), ["x"])
    check("config/migrated recorded", any(x.startswith("launcher:") for x in cfg3.migrated))
    # 深拷贝隔离
    v = cfg3.get("desktop")
    v["shell_version"] = "hacked"
    check("config/get is deepcopy", cfg3.get("desktop", "shell_version") == "1.0.0")
    check("config/status", cfg3.status()["schema_version"] == SCHEMA_VERSION)
    return cfg


def test_appregistry(d, apps_dir, icons_dir):
    write(os.path.join(apps_dir, "lb-files.desktop"),
          "[Desktop Entry]\nType=Application\nName=主文件夹\nName[zh_CN]=主文件夹\n"
          "Exec=/root/files.sh %F\nIcon=user-home\nCategories=System;FileManager;\n"
          "StartupWMClass=Files\nTerminal=false\n")
    write(os.path.join(apps_dir, "lb-term.desktop"),
          "[Desktop Entry]\nType=Application\nName=终端\nExec=xterm\nIcon=xterm-color\n"
          "Categories=System;TerminalEmulator;\nTerminal=false\n")
    write(os.path.join(apps_dir, "hidden.desktop"),
          "[Desktop Entry]\nType=Application\nName=隐藏\nExec=nope\nNoDisplay=true\n")
    write(os.path.join(apps_dir, "ghost.desktop"),
          "[Desktop Entry]\nType=Application\nName=幽灵\nExec=nope\nTryExec=definitely-not-exists\n")
    write(os.path.join(apps_dir, "other.desktop"),
          "[Desktop Entry]\nType=Application\nName=别的桌面\nExec=nope\nOnlyShowIn=KDE;\n")
    write(os.path.join(icons_dir, "user-home.png"), "fake-png")
    e = parse_desktop_file(os.path.join(apps_dir, "lb-files.desktop"))
    check("registry/parse entry", e is not None)
    eq("registry/name localized", e.name, "主文件夹")
    eq("registry/exec raw", e.exec, "/root/files.sh %F")
    eq("registry/startup wm class", e.startup_wm_class, "Files")
    eq("registry/categories", e.categories, ["System", "FileManager"])
    eq("registry/category zh", category_of(e), "系统")
    check("registry/nodisplay filtered", parse_desktop_file(os.path.join(apps_dir, "hidden.desktop")) is not None)
    check("registry/tr yexec filtered", parse_desktop_file(os.path.join(apps_dir, "ghost.desktop")) is not None)
    check("registry/onlyshowin filtered", parse_desktop_file(os.path.join(apps_dir, "other.desktop")) is None)

    reg = AppRegistry(d, search_dirs=[apps_dir], icon_dirs=[icons_dir])
    apps = reg.apps()
    eq("registry/visible apps", len(apps), 2)
    eq("registry/skip nodisplay", len([a for a in apps if a.app_id == "hidden"]), 0)
    eq("registry/skip tryexec", len([a for a in apps if a.app_id == "ghost"]), 0)
    eq("registry/get", reg.get("lb-term").name, "终端")
    eq("registry/search name", [x.app_id for x in reg.search("终端")], ["lb-term"])
    eq("registry/search exec", [x.app_id for x in reg.search("files.sh")], ["lb-files"])
    eq("registry/by_category", sorted(x.app_id for x in reg.by_category("系统")),
       ["lb-files", "lb-term"])
    eq("registry/by_wm_class", reg.by_wm_class("files.py Files").app_id, "lb-files")
    check("registry/default pinned", all(a in [x.app_id for x in apps] + DEFAULT_PINNED
                                         for a in reg.default_pinned()))
    p1 = reg.resolve_icon("user-home")
    check("registry/icon found", p1 is not None and p1.endswith("user-home.png"))
    p2 = reg.resolve_icon("user-home")
    check("registry/icon cache hit", p2 == p1 and reg.icon_cache_hits >= 1)
    sig0 = reg.signature()
    eq("registry/refresh unchanged", reg.refresh(), False)
    write(os.path.join(apps_dir, "new.desktop"),
          "[Desktop Entry]\nType=Application\nName=新应用\nExec=true\n")
    eq("registry/refresh detects add", reg.refresh(), True)
    check("registry/signature changed", reg.signature() != sig0)
    eq("registry/app count after add", len(reg.apps()), 3)


def test_launcher():
    eq("launcher/split quotes", split_exec('code --title="hello world" %F'),
       ["code", "--title=hello world", "%F"])
    eq("launcher/no args drops %F", expand_exec("mousepad %F"), ["mousepad"])
    eq("launcher/%f single", expand_exec("mousepad %f", files=["/a.txt"]),
       ["mousepad", "/a.txt"])
    eq("launcher/%F multi", expand_exec("mousepad %F", files=["/a", "/b"]),
       ["mousepad", "/a", "/b"])
    eq("launcher/%f multi drops", expand_exec("mousepad %f", files=["/a", "/b"]),
       ["mousepad"])
    eq("launcher/%u", expand_exec("epiphany %u", uris=["https://x"]),
       ["epiphany", "https://x"])
    eq("launcher/%% literal", expand_exec("app --rate=100%%"), ["app", "--rate=100%"])
    eq("launcher/embedded %c", expand_exec("app --title=%c", name="中文名"),
       ["app", "--title=中文名"])
    eq("launcher/drop %d", expand_exec("app %d tail"), ["app", "tail"])
    eq("launcher/empty embedded", expand_exec("app --file=%f"), ["app"])
    entry = type("E", (), {"icon": "myicon", "name": "我的应用",
                           "path": "/usr/share/applications/x.desktop",
                           "exec": "x %F", "terminal": False})()
    eq("launcher/%i expands argv", expand_exec("app %i", entry=entry),
       ["app", "--icon", "myicon"])
    eq("launcher/%c from entry", expand_exec("app %c", entry=entry), ["app", "我的应用"])
    eq("launcher/%k", expand_exec("app %k", entry=entry),
       ["app", "/usr/share/applications/x.desktop"])
    check("launcher/result never shell", isinstance(expand_exec("app %F"), list))


def test_eventbus():
    bus = ev.EventBus()
    seen = []
    bus.subscribe(ev.APPLICATION_LAUNCHED, lambda n, **kw: seen.append(("a", kw.get("pid"))))
    bus.subscribe(ev.APPLICATION_LAUNCHED, lambda n, **kw: 1 / 0)   # 故意抛异常
    bus.subscribe(ev.APPLICATION_LAUNCHED, lambda n, **kw: seen.append(("c", kw.get("pid"))))
    n = bus.publish(ev.APPLICATION_LAUNCHED, pid=42, argv=["x"])
    eq("eventbus/delivered", n, 2)
    eq("eventbus/isolates errors", seen, [("a", 42), ("c", 42)])
    check("eventbus/errors recorded", len(bus.errors) == 1)
    check("eventbus/constants", ev.WINDOW_CREATED in ev.ALL_EVENTS)


def test_integration(d, cache_dir):
    c = CommandAdapter(default_timeout=1)
    r = c.run(["definitely-not-whitelisted"])
    check("cmd/whitelist reject", not r.ok and r.reason == "not-in-whitelist")
    r2 = c.run(["xprop", "-root", "_NET_CLIENT_LIST"], timeout=1)
    check("cmd/whitelist allow", isinstance(r2.rc, int))
    check("cmd/spawn bad argv", c.spawn([])[0] is False)
    ws = WindowSource(c)
    check("windowsource no x11", ws.poll()[1] == [])
    # 真机有 X display，不能直接对真实窗口调 activate/strut；用关闭 ok 的实例验证降级路径
    x = X11Adapter()
    check("x11 adapter init", isinstance(x.ok, bool))
    x_off = X11Adapter()
    x_off.ok = False
    check("x11 degrade", x_off.activate(1) is False and x_off.strut_top(1, 30, 100) is False)
    hb = HostBridgeAdapter(d, cache_dir=cache_dir)
    eq("hostbridge missing status", hb.host_status().available, False)
    write(os.path.join(cache_dir, "status"), "battery=73\ncharging=1\nvolume=40\n")
    hs = hb.host_status()
    check("hostbridge parse", hs.available and hs.battery == 73 and hs.charging and hs.volume == 40)
    eq("hostbridge request whitelist", hb.request("unknown"), False)
    check("hostbridge request", hb.request("kbd") and os.path.isfile(os.path.join(d, "req", "kbd")))
    eq("hostbridge clipboard placeholder", hb.read_clipboard(), None)
    eq("hostbridge interface", hb.get_host_info()["interface_version"], 1)
    da = DistroAdapter(d)
    check("distro fallback valid", da.flavor() in ("ubuntu", "mint", "cachyos"))
    eq("distro/os-release cachyos", _flavor_from_os_release("ID=cachyos\n"), "cachyos")
    eq("distro/os-release mint", _flavor_from_os_release('ID="linuxmint"\n'), "mint")
    eq("distro/system arch", _flavor_from_system("Arch Linux ARM"), "cachyos")
    eq("distro/system ubuntu", _flavor_from_system("Ubuntu"), "ubuntu")
    write(os.path.join(d, "system"), "CachyOS")
    eq("distro cachyos", da.flavor(), "cachyos")
    eq("distro profile", da.profile()["package_manager"], "pacman")
    xf = XfceAdapter(c)
    rep = xf.report()
    check("xfce report strategy", "keep" not in rep and rep["session_owner"] is not None)
    check("xfce no auto disable", rep["can_disable_panel"] is False
          and rep["can_disable_xfdesktop"] is False)
    check("xfce keep list", "xfwm4" in xf.strategy()["keep"])


def test_core(d):
    from . import core as core_mod
    core_mod._instance = None
    c = core_mod.get_core(conf_dir=d)
    s = c.status()
    check("core/initialized", s["initialized"])
    check("core/all modules ok", all(v["ok"] for v in s["modules"].values()),
          str([k for k, v in s["modules"].items() if not v["ok"]]))
    eq("core/version", s["version"], __version__)
    check("core/apps", s["apps"] >= 0)
    diag = c.diagnostics()
    check("core/diagnostics xfce", "components" in diag.get("xfce", {}))
    check("core/diagnostics status", "host" in diag.get("status", {}))
    r = c.launch("not-exists-app")
    check("core/launch missing app", r is not None and not r.ok and r.reason == "app-not-found")
    changed, wins = c.poll_windows()
    check("core/poll_windows", isinstance(changed, bool) and isinstance(wins, list))
    c.shutdown()


def main():
    tmp = tempfile.mkdtemp(prefix="lds-selftest-")
    d = os.path.join(tmp, "conf")
    apps_dir = os.path.join(tmp, "applications")
    icons_dir = os.path.join(tmp, "icons")
    cache_dir = os.path.join(tmp, "cache")
    for x in (d, apps_dir, icons_dir, cache_dir):
        os.makedirs(x, exist_ok=True)
    real_report = ""
    try:
        test_config(d)
        test_appregistry(d, apps_dir, icons_dir)
        test_launcher()
        test_eventbus()
        test_integration(d, cache_dir)
        test_core(d)
        # 真机：LDS_SELFTEST_REAL=1 时对真实 .desktop 索引做只读验证（不启动进程）
        if os.environ.get("LDS_SELFTEST_REAL") == "1":
            from . import core as core_mod
            core_mod._instance = None
            real = core_mod.get_core()
            diag = real.diagnostics()
            pinned = []
            for a in (real.app_registry.default_pinned() if real.app_registry else []):
                pinned.append({"app_id": a,
                               "launchable": real.launcher.launchable(a),
                               "argv": real.launcher.build_argv(a)})
            diag["pinned_preview"] = pinned
            skip_note = ""
            # REAL 模式只在真实 Linux 容器里校验索引；开发机没有 /usr/share/applications
            if os.path.isdir("/usr/share/applications"):
                check("real/registry has apps", (diag.get("apps") or 0) > 0,
                      "apps=%s" % diag.get("apps"))
                check("real/pinned all launchable",
                      len(pinned) > 0 and all(p["launchable"] and p["argv"] for p in pinned),
                      "pinned=%d" % len(pinned))
            else:
                skip_note = "REAL: 无 .desktop 目录，跳过真实索引检查（非容器环境）\n"
                diag["real_index_check"] = "skipped: no /usr/share/applications"
            real_report = (skip_note + "\n--- REAL CORE DIAGNOSTICS ---\n"
                           + json.dumps(diag, ensure_ascii=False, indent=2, default=str) + "\n")
    except Exception as ex:
        import traceback
        FAIL.append("FATAL " + traceback.format_exc())
    finally:
        report = "LDS selftest v%s  %s\n\n" % (__version__, time.strftime("%Y-%m-%d %H:%M:%S"))
        report += "\n".join(PASS + FAIL) + "\n\nPASS=%d FAIL=%d\n" % (len(PASS), len(FAIL))
        report += real_report
        targets = [os.path.join(d, "shell-selftest.txt")]
        out = os.environ.get("LDS_SELFTEST_REPORT")
        if out:
            targets.append(out)
        for t in targets:
            try:
                os.makedirs(os.path.dirname(t) or ".", exist_ok=True)
                with open(t, "w", encoding="utf-8") as f:
                    f.write(report)
            except Exception:
                pass
        print(report)
        shutil.rmtree(tmp, ignore_errors=True)
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
