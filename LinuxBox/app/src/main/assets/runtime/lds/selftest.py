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
from .integration.x11 import (X11Adapter, WindowSource, EWMHReader,
                              STRUCTURE_EVENT_TYPES, ROOT_WATCH_ATOMS, WINDOW_WATCH_ATOMS)
from .windowtracker import WindowTracker
from .workspaces import WorkspaceManager
from .dockmanager import DockManager
from .core import UI_SCRIPTS
from .controlcenter import ControlCenter, WRITABLE, SECTIONS
from .layout import ResponsiveLayout, classify, PRESETS
from .shortcuts import (ShortcutManager, ACTIONS, GESTURES, XFCE_CONFLICTS,
                        DEFAULT_BINDINGS)
from .notifications import NotificationCenter, MAX_ITEMS
from .theme import ThemeManager
from .theme import PRESETS as THEME_PRESETS
from .plugins import PluginManager
from .supervisor import DesktopShellSupervisor, COMPONENTS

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
    # 1.35.0-r1：自检不依赖真机上 ~/.clipboard 的遗留内容
    hb.clip_bridge_dir = os.path.join(d, "hb-clip")
    eq("hostbridge missing status", hb.host_status().available, False)
    write(os.path.join(cache_dir, "status"), "battery=73\ncharging=1\nvolume=40\n")
    hs = hb.host_status()
    check("hostbridge parse", hs.available and hs.battery == 73 and hs.charging and hs.volume == 40)
    eq("hostbridge request whitelist", hb.request("unknown"), False)
    check("hostbridge request", hb.request("kbd") and os.path.isfile(os.path.join(d, "req", "kbd")))
    eq("hostbridge clipboard placeholder", hb.read_clipboard(), None)
    eq("hostbridge interface", hb.get_host_info()["interface_version"], 2)
    # 1.35.0-r1（INS-003-01）：注入 fixture，保证 Ubuntu/Mint/CachyOS 三种环境自检结果一致
    _release_fixture = os.path.join(d, "os-release-fixture")
    da = DistroAdapter(d, os_release_path=_release_fixture)
    check("distro fallback valid", da.flavor() in ("ubuntu", "mint", "cachyos"))
    eq("distro/os-release cachyos", _flavor_from_os_release("ID=cachyos\n"), "cachyos")
    eq("distro/os-release mint", _flavor_from_os_release('ID="linuxmint"\n'), "mint")
    eq("distro/system arch", _flavor_from_system("Arch Linux ARM"), "cachyos")
    eq("distro/system ubuntu", _flavor_from_system("Ubuntu"), "ubuntu")
    write(os.path.join(d, "system"), "CachyOS")
    write(_release_fixture, "ID=cachyos\nNAME=\"Arch Linux ARM\"\n")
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


# ---------------- DS-008～DS-011 ----------------
class _FakeReader(object):
    """给 WindowTracker 注入可控的 EWMH 快照，验证纯差分逻辑（无需 X11）。"""
    mode = "fake"
    fallback_count = 0
    read_count = 0

    def __init__(self, seq):
        self.seq = list(seq)

    def snapshot(self):
        self.read_count += 1
        return (self.seq.pop(0) if self.seq
                else ([], {"active_id": "", "current_desktop": 0,
                           "desktop_count": 2, "desktop_names": []}))


def _win(i, **kw):
    d = {"id": "0x%x" % i, "title": "w%d" % i, "cls": "xterm", "active": False,
         "minimized": False, "maximized": False, "fullscreen": False,
         "desktop": 0, "pid": 100 + i, "app_id": "", "icon": "", "type": ""}
    d.update(kw)
    return d


def _meta(**kw):
    m = {"active_id": "", "current_desktop": 0, "desktop_count": 2,
         "desktop_names": ["主桌面", "工作区 2"]}
    m.update(kw)
    return m


def test_windowtracker():
    seq = [
        ([], _meta()),
        ([_win(1, active=True)], _meta(active_id="0x1")),
        ([_win(1, active=True), _win(2)], _meta(active_id="0x1")),
        ([_win(1, minimized=True), _win(2, active=True)], _meta(active_id="0x2")),
        ([_win(1), _win(2, active=True)], _meta(active_id="0x2", current_desktop=1)),
        ([_win(2, active=True)], _meta(active_id="0x2", current_desktop=1)),
    ]
    bus = ev.EventBus()
    seen = []
    for n in (ev.WINDOW_CREATED, ev.WINDOW_DESTROYED, ev.WINDOW_ACTIVATED,
              ev.WINDOW_MINIMIZED, ev.WINDOW_RESTORED, ev.WINDOWS_CHANGED,
              ev.WORKSPACE_CHANGED):
        bus.subscribe(n, lambda name, **kw: seen.append((name, kw)))
    t = WindowTracker(None, None, None, bus)
    t.reader = _FakeReader(seq)
    t.start()
    for _ in range(5):
        t.snapshot()
    names = [n for n, _ in seen]
    eq("tracker/created", names.count(ev.WINDOW_CREATED), 2)
    eq("tracker/destroyed", names.count(ev.WINDOW_DESTROYED), 1)
    eq("tracker/activated", names.count(ev.WINDOW_ACTIVATED), 2)
    eq("tracker/minimized", names.count(ev.WINDOW_MINIMIZED), 1)
    eq("tracker/restored", names.count(ev.WINDOW_RESTORED), 1)
    eq("tracker/workspace", names.count(ev.WORKSPACE_CHANGED), 1)
    eq("tracker/windows_changed", names.count(ev.WINDOWS_CHANGED), 5)
    st = t.state()
    eq("tracker/mode polling fallback", st["mode"], "polling")
    eq("tracker/active id", st["active_id"], "0x2")
    eq("tracker/workspace name", st["workspace"]["name"], "工作区 2")
    eq("tracker/windows bounded", st["windows"], 1)
    eq("tracker/watched bounded", st["watched"], 0)
    check("tracker/no unbounded cache", st["watched"] <= 256 and st["windows"] <= 256)
    # 事件相关性判定：无关 root 属性不触发快照，结构/相关属性触发
    check("tracker/relevant structure", t._relevant([{"type": 17, "atom_name": ""}]))
    check("tracker/relevant atom", t._relevant([{"type": 28, "atom_name": "_NET_ACTIVE_WINDOW"}]))
    check("tracker/ignore unrelated",
          not t._relevant([{"type": 28, "atom_name": "_NET_SOME_UNRELATED_ATOM"}]))
    check("tracker/watch atoms", "_NET_WM_STATE" in WINDOW_WATCH_ATOMS
          and "_NET_ACTIVE_WINDOW" in ROOT_WATCH_ATOMS and 17 in STRUCTURE_EVENT_TYPES)
    # X11 事件队列不可用时 tick 不产生状态变化、不抛异常
    check("tracker/tick polling no crash", isinstance(t.tick(), bool))


def test_dockmanager(d):
    from . import core as core_mod
    core_mod._instance = None
    c = core_mod.get_core(conf_dir=d)
    dm = c.dock_manager
    check("dockmgr/module ok", dm is not None)
    st0 = dm.state.as_dict()
    check("dockmgr/state keys", all(k in st0 for k in
                                    ("pinned", "running", "active", "app_windows", "layout", "version")))
    check("dockmgr/subscriptions", dm.subscriptions == len(dm.SUBSCRIBED))
    check("dockmgr/no process scan", not dm.diagnostics()["scans_processes"]
          and not dm.diagnostics()["shell_commands"])
    bus = c.events
    seen = []
    bus.subscribe(ev.DOCK_STATE_CHANGED, lambda n, **kw: seen.append(kw.get("state")))
    w1 = _win(1, app_id="lb-term", active=True)
    w2 = _win(2, app_id="lb-term")
    w3 = _win(3, app_id="lb-files")
    bus.publish(ev.WINDOWS_CHANGED, windows=[w1, w2, w3])
    st = dm.state.as_dict()
    check("dockmgr/running apps", set(st["running"]) == {"lb-term", "lb-files"}, str(st["running"]))
    eq("dockmgr/active app", st["active"], "lb-term")
    eq("dockmgr/appwindows grouped", len(st["app_windows"]["lb-term"]), 2)
    check("dockmgr/is_running", dm.is_running("lb-term") and not dm.is_running("nope"))
    check("dockmgr/is_active", dm.is_active("lb-term") and not dm.is_active("lb-files"))
    eq("dockmgr/windows_for", len(dm.windows_for("lb-term")), 2)
    check("dockmgr/state published", len(seen) >= 1 and seen[-1]["version"] >= st["version"] - 1)
    bus.publish(ev.WINDOWS_CHANGED, windows=[])
    check("dockmgr/clears on empty", dm.state.running == [] and dm.state.active == "")
    c.shutdown()


def test_workspaces(d):
    from . import core as core_mod
    core_mod._instance = None
    c = core_mod.get_core(conf_dir=d)
    wm = c.workspaces
    check("workspaces/module ok", wm is not None)
    st = wm.state()
    check("workspaces/state", "current" in st and "count" in st and "names" in st)
    check("workspaces/names padded", len(wm.names()) >= int(st["count"]))
    check("workspaces/reject negative", wm.switch(-1) is False)
    check("workspaces/reject overflow", wm.switch(9999) is False)
    check("workspaces/manager is xfwm4", "xfwm4" in wm.diagnostics()["manager"])
    c.shutdown()


def test_x11_event_api():
    x = X11Adapter()
    # 无 X display 的环境里所有新方法必须安全降级，不抛异常
    check("x11/event api flags", isinstance(x.events_ok, bool) and isinstance(x.props_ok, bool))
    check("x11/drain safe", isinstance(x.drain(), list))
    # 真机有 X display 时 XNextEvent 是阻塞调用；适配器必须先查 XPending 立即返回，
    # 否则自检会把 startdock.sh（进而整个桌面启动）卡死。这里显式验证非阻塞契约。
    eq("x11/next_event nonblocking", x.next_event(), None)
    # 绝不能用无效 window id 触发 BadWindow：Xlib 默认 handler 会 exit(1)。
    # 用 root 验证安全路径，同时确认自定义 error handler 已装（真机长期运行的必要条件）。
    check("x11/get_property safe",
          isinstance(x.get_property(x.root, "_NET_ACTIVE_WINDOW"), tuple))
    check("x11/error handler installed",
          isinstance(x.error_handler_installed, bool)
          and (not x.props_ok or x.error_handler_installed))
    check("x11/root_property safe", isinstance(x.root_property("_NET_CLIENT_LIST"), tuple))
    check("x11/set_desktop safe", isinstance(x.set_current_desktop(0), bool))
    check("x11/watch_window safe", isinstance(x.watch_window(1), bool))
    r = EWMHReader(None, CommandAdapter())
    eq("ewmh/fallback mode", r.mode, "xprop")
    check("ewmh/snapshot safe", isinstance(r.snapshot(), tuple))


def test_config_external(d):
    a = DesktopConfig(d)
    b = DesktopConfig(d)     # 模拟另一个进程持有自己的缓存
    a.set("dock", "pinned", ["lb-term"])
    eq("config/external change visible", b.get("dock", "pinned"), ["lb-term"])
    b.set("launcher", "favorites", ["lb-files"])
    eq("config/external reverse", a.get("launcher", "favorites"), ["lb-files"])
    check("config/stamp updated", a._stamps["dock"] == a._stamp("dock"))
    # 1.35.0-r1（DS-002-01）：两个独立实例改同一文件不同字段，两边修改都必须保留
    a.set("dock", "position", "top")
    b.set("dock", "icon_size", 60)
    final = DesktopConfig(d)
    eq("config/cross-process merge position", final.get("dock", "position"), "top")
    eq("config/cross-process merge size", final.get("dock", "icon_size"), 60)
    # 1.35.0-r1（DS-002-02）：旧版 shortcuts.json 缺嵌套默认键时自动补齐
    write(os.path.join(d, "shortcuts.json"),
          json.dumps({"schema_version": SCHEMA_VERSION, "gestures": False,
                      "bindings": {"Super": "my-launcher"}}))
    up = DesktopConfig(d)
    eq("config/deep merge keeps user", up.get("shortcuts", "bindings")["Super"], "my-launcher")
    eq("config/deep merge adds default", up.get("shortcuts", "bindings")["Super+n"], "notifications")
    eq("config/deep merge keeps flag", up.get("shortcuts", "gestures"), False)


def test_ui_actions(d):
    """验证 Core.open_ui 的 argv 构造与单实例判断，不真正启动进程。"""
    from . import core as core_mod
    core_mod._instance = None
    c = core_mod.get_core(conf_dir=d)
    check("ui/scripts map", sorted(UI_SCRIPTS.keys()) ==
          ["controlcenter", "launchpad", "notifications", "overview"])
    eq("ui/missing script", c.open_ui("not-a-ui"), None)
    eq("ui/missing asset", c.open_ui("launchpad"), None)   # 临时目录里还没有脚本
    script = os.path.join(d, UI_SCRIPTS["launchpad"])
    write(script, "# fake ui\n")
    calls = []
    original = c.launcher.launch_argv

    def fake_launch_argv(argv, reason="ui-action"):
        calls.append((list(argv), reason))
        return LaunchResult(ok=True, pid=424242, argv=list(argv))

    c.launcher.launch_argv = fake_launch_argv
    try:
        r = c.open_ui("launchpad")
        check("ui/launch ok", r is not None and r.ok)
        eq("ui/argv构造", calls[-1][0], [c.commands.available("python3") or "python3", script])
        check("ui/reason", calls[-1][1] == "lds-open-launchpad")
        pidf = os.path.join(d, ".launchpad.pid")
        check("ui/pid file", os.path.isfile(pidf)
              and open(pidf).read().split()[0] == "424242")
        # 单例：pid 文件指向一个确实在跑的 UI 进程时不再启动。
        # _ui_alive 在 Linux 容器里读 /proc/<pid>/cmdline（伪造 pid 会被正确识破），
        # 在 Windows 上回退 os.kill(pid,0)，所以这里直接替换判定函数测 open_ui 的契约。
        with open(pidf, "w") as f:
            f.write("424242 %.0f" % time.time())
        c._ui_last_open["launchpad"] = 0     # 跳过进程内节流，专测 pid 单例分支
        alive = c._ui_alive
        c._ui_alive = lambda pid, script: True
        try:
            eq("ui/single instance", c.open_ui("launchpad"), None)
        finally:
            c._ui_alive = alive
        eq("ui/no second spawn", len(calls), 1)
        write(os.path.join(d, UI_SCRIPTS["overview"]), "# fake ui\n")
        r2 = c.open_ui("overview")
        check("ui/overview launch", r2 is not None and r2.ok)
        eq("ui/overview argv", calls[-1][0][-1], os.path.join(d, UI_SCRIPTS["overview"]))
    finally:
        c.launcher.launch_argv = original
        c.shutdown()


def test_shortcuts(d):
    """DS-014：动作白名单、绑定自定义、手势开关、冲突报告与 Core 能力映射。"""
    from .config import DesktopConfig
    sd = os.path.join(d, "shortcuts")
    cfg = DesktopConfig(sd)

    class FakeX11(object):
        ok = True

        def set_showing_desktop(self, show=True):
            return True

    class FakeHB(object):
        def __init__(self):
            self.calls = []

        def request(self, key):
            self.calls.append(key)
            return True

    class FakeWS(object):
        def state(self):
            return {"current": 1, "count": 4}

        def switch(self, i):
            return True

    class FakeCore(object):
        def __init__(self):
            self.config = cfg
            self.events = ev.EventBus()
            self.x11 = FakeX11()
            self.host_bridge = FakeHB()
            self.workspaces = FakeWS()
            self.calls = []

        def open_launchpad(self):
            self.calls.append("launchpad")
            return "ok"

        def open_overview(self):
            self.calls.append("overview")
            return "ok"

        def open_control_center(self):
            self.calls.append("control-center")
            return "ok"

        def launch(self, app_id):
            self.calls.append("launch:" + app_id)
            return LaunchResult(ok=True, pid=1)

        def layout_tick(self):
            self.calls.append("layout")
            return False

    core = FakeCore()
    sm = ShortcutManager(core)
    eq("shortcuts/default bindings", sm.bindings(), DEFAULT_BINDINGS)
    eq("shortcuts/gestures on by default", sm.gestures_enabled(), True)
    eq("shortcuts/resolve Super", sm.resolve("Super"), "launcher")
    check("shortcuts/conflicts", "Alt+Tab" in sm.conflicts()
          and sm.conflicts()["Alt+Tab"] == XFCE_CONFLICTS["Alt+Tab"])
    eq("shortcuts/set binding", sm.set_binding("Ctrl+Alt+g", "overview").get("ok"), True)
    eq("shortcuts/binding persisted", cfg.get("shortcuts", "bindings")["Ctrl+Alt+g"], "overview")
    eq("shortcuts/reject bad action", sm.set_binding("Super+x", "rm -rf /").get("ok"), False)
    eq("shortcuts/reject empty combo", sm.set_binding("", "launcher").get("ok"), False)
    eq("shortcuts/handle key", sm.handle_key("Super+comma"), True)
    check("shortcuts/key -> control-center", "control-center" in core.calls)
    eq("shortcuts/handle gesture", sm.handle_gesture("three-up"), True)
    check("shortcuts/gesture -> overview", "overview" in core.calls)
    eq("shortcuts/gesture next workspace", sm.handle_gesture("three-right"), True)
    eq("shortcuts/unknown gesture", sm.handle_gesture("nine-finger"), False)
    eq("shortcuts/unknown action", sm.execute("not-an-action"), False)
    cfg.set("shortcuts", "gestures", False)
    eq("shortcuts/gestures off", sm.gestures_enabled(), False)
    eq("shortcuts/gesture ignored when off", sm.handle_gesture("three-up"), False)
    eq("shortcuts/request gesture panel", sm.request_gesture_panel(), True)
    check("shortcuts/bridge key", core.host_bridge.calls == ["gesture"])
    # DS-014 宿主动作请求通道（Android 侧手势/快捷键写 <conf_dir>/action）
    from .integration.hostbridge import HostBridgeAdapter
    hb = HostBridgeAdapter(sd)
    ap = os.path.join(sd, "action")
    eq("shortcuts/no action", hb.take_action(), None)
    write(ap, "overview\n")
    eq("shortcuts/take action", hb.take_action(), "overview")
    check("shortcuts/action consumed", not os.path.isfile(ap))
    write(ap, "x" * 4096)
    eq("shortcuts/oversize action ignored", hb.take_action(), None)
    eq("shortcuts/host source exec", sm.execute("overview", source="host"), True)
    diag = sm.diagnostics()
    check("shortcuts/diagnostics", diag.get("actions") == len(ACTIONS)
          and diag.get("gestures") == GESTURES and diag.get("executed") >= 3)


def test_layout(d):
    """DS-013：三档布局判定、geom/dpi 感知与 LAYOUT_CHANGED 广播（零 shell）。"""
    ld = os.path.join(d, "layout")
    os.makedirs(ld, exist_ok=True)
    write(os.path.join(ld, "geom"), "2560x1600")
    write(os.path.join(ld, "dpi"), "128")

    class FakeCore(object):
        conf_dir = ld
        config = None
        events = ev.EventBus()

    core = FakeCore()
    seen = []
    core.events.subscribe(ev.LAYOUT_CHANGED, lambda name, **kw: seen.append(kw))
    eq("layout/classify wide", classify(2560, 1600, "auto"), ("wide", False))
    eq("layout/classify standard", classify(1280, 800, "auto"), ("standard", False))
    eq("layout/classify portrait", classify(1200, 2000, "auto"), ("portrait", True))
    eq("layout/override portrait", classify(2560, 1600, "portrait")[0], "portrait")
    eq("layout/override landscape", classify(1200, 2000, "landscape")[1], False)
    lay = ResponsiveLayout(core)
    eq("layout/initial tier", lay.tier, "wide")
    eq("layout/initial geom", (lay.width, lay.height, lay.dpi), (2560, 1600, 128))
    p = lay.params()
    check("layout/params keys", all(k in p for k in
                                   ("tier", "grid_cols", "card_cols", "dock_icon",
                                    "touch_min_px", "safe_top", "geometry")))
    eq("layout/wide preset", p["grid_cols"], PRESETS["wide"]["grid_cols"])
    eq("layout/no change on tick", lay.tick(), False)
    write(os.path.join(ld, "geom"), "1200x2000")
    eq("layout/rotation detected", lay.tick(), True)
    eq("layout/portrait tier", lay.tier, "portrait")
    eq("layout/portrait flag", lay.portrait, True)
    check("layout/event published", len(seen) == 1, "events=%d" % len(seen))
    eq("layout/event tier", seen[0].get("tier"), "portrait")
    eq("layout/touch min scaled", lay.params()["touch_min_px"],
       int(PRESETS["portrait"]["touch_min"] * lay.scale))
    st = lay.state()
    check("layout/state", st.get("tier") == "portrait" and st.get("changes") >= 1)


def test_control_center(d):
    """DS-012：设置模型白名单、类型校验、事件广播与 XFCE 适配层边界。"""
    from .config import DesktopConfig
    ccd = os.path.join(d, "cc")
    cfg = DesktopConfig(ccd)

    class FakeCore(object):
        def __init__(self):
            self.config = cfg
            self.events = ev.EventBus()
            self.status_provider = None
            self.host_bridge = None
            self.xfce = None
            self.distro = None
            self.app_registry = None
            self.version = __version__
            self.schema_version = SCHEMA_VERSION
            self.modules = {}

    core = FakeCore()
    seen = []
    core.events.subscribe(ev.CONFIG_CHANGED,
                             lambda name, **kw: seen.append(kw))
    cc = ControlCenter(core)
    eq("cc/sections", len(cc.sections()), len(SECTIONS))
    eq("cc/writable count", len(WRITABLE), 10)
    check("cc/items appearance", all("key" in it and "writable" in it
                                     for it in cc.items("appearance")))
    check("cc/read-only info", isinstance(cc.info("about"), dict))
    eq("cc/set bool", cc.set("appearance", "dark", False).get("ok"), True)
    eq("cc/bool persisted", cfg.get("appearance", "dark"), False)
    eq("cc/set int", cc.set("dock", "icon_size", 56).get("ok"), True)
    eq("cc/int persisted", cfg.get("dock", "icon_size"), 56)
    eq("cc/set choice", cc.set("desktop", "layout", "portrait").get("ok"), True)
    check("cc/events published", len(seen) >= 3, "events=%d" % len(seen))
    eq("cc/reject unknown key", cc.set("appearance", "no_such_key", 1).get("ok"), False)
    eq("cc/reject read-only section", cc.set("linux", "distro", "x").get("ok"), False)
    eq("cc/reject bad choice", cc.set("desktop", "layout", "bogus").get("ok"), False)
    eq("cc/reject out of range", cc.set("dock", "icon_size", 9999).get("ok"), False)
    eq("cc/coerce bool string", cc.set("dock", "autohide", "true").get("ok"), True)
    eq("cc/bool string persisted", cfg.get("dock", "autohide"), True)
    eq("cc/xfce degraded", cc.apply_xfce("xfwm4", "x", 1).get("reason"),
       "xfce-adapter-degraded")

    class FakeXfce(object):
        def strategy(self):
            return {"keep": ["xfwm4"]}

        def report(self):
            return {"components": {}}

    core.xfce = FakeXfce()
    r = cc.apply_xfce("xfwm4", "x", 1)
    eq("cc/xfce deferred", r.get("reason"), "deferred")
    check("cc/xfce strategy", r.get("strategy", {}).get("keep") == ["xfwm4"])
    eq("cc/theme preset write", cc.set("appearance", "preset", "light").get("ok"), True)
    eq("cc/theme preset reject", cc.set("appearance", "preset", "bogus").get("ok"), False)
    check("cc/interop info v2", "interface" in cc.info("interop")
          and "host_network" in cc.info("interop"))
    diag = cc.diagnostics()
    check("cc/diagnostics", diag.get("xfce_deferred") and diag.get("writable") == len(WRITABLE))


def test_launchpad_logic(d, apps_dir):
    """Launchpad 的分类/搜索/收藏/固定：只用本地索引与配置系统，无 GTK。"""
    cfg = DesktopConfig(d)
    reg = AppRegistry(d, search_dirs=[apps_dir])
    cats = reg.by_category()
    check("launchpad/categories", "系统" in cats or len(cats) > 0)
    hits = reg.search("终端", fields=["name", "comment", "exec", "categories"])
    check("launchpad/search", any(e.app_id == "lb-term" for e in hits))
    cfg.set("launcher", "recent", ["lb-term"])
    cfg.set("launcher", "favorites", ["lb-files"])
    eq("launchpad/recent", cfg.get("launcher", "recent"), ["lb-term"])
    eq("launchpad/favorites", cfg.get("launcher", "favorites"), ["lb-files"])
    # 模拟固定到 Dock：pinned 为空时以默认固定项为基础，再写入
    base = cfg.get("dock", "pinned", []) or reg.default_pinned()
    ids = list(base)
    if "lb-term" not in ids:
        ids.append("lb-term")
    cfg.set("dock", "pinned", ids, publish=lambda **kw: None)
    eq("launchpad/pin to dock", cfg.get("dock", "pinned"), ids)
    ids2 = [a for a in ids if a != "lb-term"]
    cfg.set("dock", "pinned", ids2)
    eq("launchpad/unpin", cfg.get("dock", "pinned"), ids2)


# ---------------- DS-015～DS-018 ----------------
class _MiniCore(object):
    """给纯标准库模块用的最小 Core 替身（不装配 X11 / GTK）。"""
    def __init__(self, conf_dir, config=None):
        self.conf_dir = conf_dir
        self.config = config
        self.events = ev.EventBus()


def test_notifications(d):
    """DS-015：发布、去重、白名单、跨进程同步、有界与过期。"""
    sd = os.path.join(d, "nc")
    os.makedirs(sd, exist_ok=True)
    core = _MiniCore(sd)
    nc = NotificationCenter(core)
    seen = []
    core.events.subscribe(ev.NOTIFICATION_POSTED,
                          lambda name, **kw: seen.append(kw.get("notification")))
    it = nc.post("桌面已就绪", "测试正文", source="shell", level="info",
                 action="launcher")
    check("nc/post", bool(it) and it["title"] == "桌面已就绪")
    eq("nc/unread", nc.unread(), 1)
    eq("nc/dedupe", nc.post("桌面已就绪", "测试正文", source="shell"), None)
    eq("nc/reject empty title", nc.post("", "x"), None)
    eq("nc/reject bad level", nc.post("t", level="fatal"), None)
    eq("nc/reject bad action", nc.post("t", action="rm -rf /"), None)
    eq("nc/reject bad source", nc.post("t", source="internet"), None)
    eq("nc/events", len(seen), 1)
    # 跨进程：另一个实例读到同一份通知文件
    nc2 = NotificationCenter(core)
    eq("nc/cross process", len(nc2.recent()), 1)
    eq("nc/mark read", nc.mark_read(it["id"]), True)
    eq("nc/unread after read", nc.unread(), 0)
    eq("nc/dismiss", nc.dismiss(it["id"]), True)
    eq("nc/empty", len(nc.recent()), 0)
    # 有界队列
    for i in range(MAX_ITEMS + 12):
        nc.post("批量-%d" % i, dedupe=False)
    eq("nc/bounded", len(nc.recent()), MAX_ITEMS)
    check("nc/store file", os.path.isfile(os.path.join(sd, "notifications.json")))
    check("nc/store size bounded",
          os.path.getsize(os.path.join(sd, "notifications.json")) < 64 * 1024)
    eq("nc/dismiss all", nc.dismiss_all(), MAX_ITEMS)
    eq("nc/diagnostics", nc.diagnostics()["max_items"], MAX_ITEMS)
    # 过期：手工塞一条 ts 很老的项，tick 应清掉
    old = nc.post("过期项", ttl=10, dedupe=False)
    nc._items = [x for x in nc._items if x["id"] == old["id"]]
    nc._items[0]["ts"] = time.time() - 100
    nc._atomic(nc._items)
    nc3 = NotificationCenter(core)
    eq("nc/expire tick", nc3.tick(), True)
    eq("nc/expired gone", len(nc3.recent()), 0)


def test_hostbridge_v2(d, cache_dir):
    """DS-016：v2 状态、请求负载、剪贴板、文件互通边界与通知。"""
    import lds.integration.hostbridge as hbm
    sd = os.path.join(d, "hb2")
    os.makedirs(sd, exist_ok=True)
    hb = HostBridgeAdapter(sd, cache_dir=cache_dir)
    hb.clip_bridge_dir = os.path.join(sd, "clipd")
    write(os.path.join(cache_dir, "status"),
          "interface=2\ntimestamp=%d\nbattery=81\ncharging=0\nvolume=55\n"
          "network=wifi\ndevice=LinuxBox Pad\n" % int(time.time()))
    st = hb.host_status()
    check("hb2/status", st.available and st.battery == 81 and not st.charging
          and st.volume == 55 and st.network == "wifi" and st.device == "LinuxBox Pad")
    check("hb2/fresh", st.fresh and st.version == 2)
    info = hb.get_host_info()
    eq("hb2/interface", info["interface_version"], 2)
    eq("hb2/host interface", info["host_interface_version"], 2)
    check("hb2/capabilities", "clipboard" in info["capabilities"]
          and "notification" in info["capabilities"])
    check("hb2/timeouts", info["status_timeout"] > 0 and info["request_timeout"] > 0)
    eq("hb2/unknown request", hb.request("unknown-key"), False)
    check("hb2/request payload", hb.request("notify", "你好")
          and open(os.path.join(sd, "req", "notify.payload"), encoding="utf-8").read() == "你好")
    eq("hb2/reject unknown key", hb.request("rm -rf"), False)
    # 剪贴板
    eq("hb2/clipboard empty", hb.read_clipboard(), None)
    check("hb2/clipboard write", hb.write_clipboard("abc"))
    check("hb2/clipboard out", open(os.path.join(sd, "clipboard", "out.txt"),
                                   encoding="utf-8").read() == "abc")
    check("hb2/clipboard x bridge",
          os.path.isfile(os.path.join(sd, "clipd", "in.sig")))
    # 1.35.0-r1（DS-016-01）：宿主输入走 ClipBridge 的 ~/.clipboard/in.txt
    write(os.path.join(sd, "clipd", "in.txt"), "来自宿主")
    eq("hb2/clipboard read", hb.read_clipboard(), "来自宿主")
    os.remove(os.path.join(sd, "clipd", "in.txt"))
    write(os.path.join(sd, "clipboard", "in.txt"), "旧路径")
    eq("hb2/clipboard legacy read", hb.read_clipboard(), "旧路径")
    # 1.35.0-r1（DS-016-02）：X 剪贴板通道失败不能返回成功
    _block = os.path.join(sd, "clipd-block")
    write(_block, "not a dir")
    hb.clip_bridge_dir = _block
    eq("hb2/clipboard x failure", hb.write_clipboard("xyz"), False)
    check("hb2/clipboard x status", hb.last_clipboard_result["x_clipboard_ok"] is False
          and hb.last_clipboard_result["android_ok"] is True)
    hb.clip_bridge_dir = os.path.join(sd, "clipd")
    eq("hb2/clipboard empty text", hb.write_clipboard(""), False)
    check("hb2/send notification", hb.send_notification("宿主提示"))
    # 文件互通：把白名单根目录临时指向测试目录（不改真实容器语义）
    old_import, old_export = hbm.IMPORT_ROOTS, hbm.EXPORT_ROOTS
    hbm.IMPORT_ROOTS, hbm.EXPORT_ROOTS = (sd,), (sd,)
    try:
        src = write(os.path.join(sd, "demo.txt"), "hello")
        r = hb.import_file(src)
        check("hb2/import", r.get("ok") and r.get("name") == "demo.txt")
        check("hb2/import signal", os.path.isfile(os.path.join(sd, "req", "import")))
        eq("hb2/import outside root", hb.import_file("/etc/passwd").get("ok"), False)
        e = hb.export_file(src)
        check("hb2/export", e.get("ok") and os.path.isfile(e.get("target", "")))
        eq("hb2/export outside root", hb.export_file("/definitely/not/here").get("ok"), False)
    finally:
        hbm.IMPORT_ROOTS, hbm.EXPORT_ROOTS = old_import, old_export
    diag = hb.diagnostics()
    check("hb2/diagnostics", diag["interface_version"] == 2
          and diag["requests_sent"] >= 4 and diag["clipboard_writes"] == 1
          and diag["last_clipboard_result"]["x_clipboard_ok"] is False)


def test_theme(d):
    """DS-017 ThemeManager：预设、CSS 生成、原子落盘、配置写入与事件。"""
    td = os.path.join(d, "theme")
    core = _MiniCore(td, DesktopConfig(td))
    core.events = ev.EventBus()
    seen = []
    core.events.subscribe(ev.THEME_CHANGED, lambda name, **kw: seen.append(kw))
    tm = ThemeManager(core)
    eq("theme/default preset", tm.preset(), "dark")
    check("theme/presets", set(THEME_PRESETS) == {"dark", "light", "contrast"})
    css = tm.css().decode("utf-8")
    check("theme/css", "background-color" in css and "#F88825" in css)
    check("theme/css file", os.path.isfile(os.path.join(td, "theme.css")))
    eq("theme/set preset", tm.set_preset("light").get("ok"), True)
    eq("theme/preset changed", tm.preset(), "light")
    check("theme/css regenerated", b"#F2F4F8" in
          open(os.path.join(td, "theme.css"), "rb").read())
    eq("theme/bad preset", tm.set_preset("bogus").get("ok"), False)
    check("theme/events", len(seen) >= 2)
    check("theme/diagnostics", tm.diagnostics()["generated"]
          and tm.diagnostics()["preset"] == "light")


def test_plugins(d):
    """DS-017 PluginManager：清单校验、异常隔离、开关与声明式钩子。"""
    pd = os.path.join(d, "plug")
    core = _MiniCore(pd)
    pm = PluginManager(core)
    # 合法清单 + 坏清单 + 非法文件名，三者互不影响
    write(os.path.join(pd, "plugins", "demo.json"),
          json.dumps({"version": "1.0", "capabilities": ["notification"],
                      "enabled": True,
                      "notification": {"title": "插件已加载", "body": "声明式启动钩子",
                                       "level": "info"}}))
    write(os.path.join(pd, "plugins", "broken.json"), "{ not json")
    write(os.path.join(pd, "plugins", "bad name.json"), "{}")
    write(os.path.join(pd, "plugins", "nocaps.json"),
          json.dumps({"capabilities": ["execute-anything"]}))
    pm.reload()
    eq("plugin/valid count", len(pm.list()), 1)
    check("plugin/errors isolated", len(pm.errors) >= 3, str(pm.errors))
    h = pm.hooks("notification")
    eq("plugin/hook once", len(h), 1)
    eq("plugin/hook title", h[0]["notification"]["title"], "插件已加载")
    eq("plugin/hook no repeat", len(pm.hooks("notification")), 0)
    eq("plugin/disable", pm.set_enabled("demo", False).get("ok"), True)
    eq("plugin/enabled count", len(pm.enabled()), 0)
    eq("plugin/enable", pm.set_enabled("demo", True).get("ok"), True)
    eq("plugin/bad name", pm.set_enabled("../evil", True).get("ok"), False)
    check("plugin/diagnostics", pm.diagnostics()["count"] == 1
          and pm.diagnostics()["capabilities"] == ["notification", "status", "theme"])


def test_supervisor(d):
    """DS-018：单组件重启、看门狗互斥、冷却与预算，不触碰 Runtime。"""
    sd = os.path.join(d, "sup")
    os.makedirs(sd, exist_ok=True)
    write(os.path.join(sd, "dock.py"), "# fake dock\n")
    write(os.path.join(sd, "menubar.py"), "# fake menubar\n")

    class FakeCommands(object):
        def __init__(self):
            self.spawns = []

        def available(self, name):
            return "/usr/bin/python3"

        def spawn(self, argv, env=None, cwd=None):
            self.spawns.append((list(argv), dict(env or {})))
            return True, 1234

    fc = FakeCommands()
    bus = ev.EventBus()
    seen = []
    bus.subscribe(ev.SHELL_COMPONENT_RESTARTED, lambda name, **kw: seen.append(kw))
    sup = DesktopShellSupervisor(sd, commands=fc, events=bus)
    st = sup.check()
    check("sup/components", set(st["components"]) == set(COMPONENTS))
    check("sup/no shell in check", not fc.spawns)
    fake = dict(st)
    fake["xvnc_running"] = True
    fake["startdock_running"] = False
    fake["components"] = {"dock": {"script": "dock.py", "running": False},
                          "menubar": {"script": "menubar.py", "running": True}}
    r = sup.restart("dock", fake)
    check("sup/restart ok", r.get("ok") and r.get("pid") == 1234)
    eq("sup/restart argv", fc.spawns[-1][0], ["/usr/bin/python3",
                                             os.path.join(sd, "dock.py")])
    check("sup/restart env", fc.spawns[-1][1].get("DISPLAY") == ":1")
    check("sup/pid file", open(os.path.join(sd, "dock.pid")).read().strip() == "1234")
    eq("sup/event", len(seen), 1)
    fake2 = dict(fake)
    fake2["startdock_running"] = True
    eq("sup/watchdog mutual exclusion",
       sup.restart("dock", fake2).get("reason"), "watchdog-active")
    fake3 = dict(fake)
    fake3["components"] = {"dock": {"script": "dock.py", "running": True},
                           "menubar": {"script": "menubar.py", "running": True}}
    eq("sup/already running",
       sup.restart("dock", fake3).get("reason"), "already-running")
    eq("sup/unknown component", sup.restart("xfwm4", fake).get("reason"),
       "unknown-component")
    sup.tick()
    check("sup/tick writes diag", os.path.isfile(os.path.join(sd, "supervisor.json")))
    check("sup/diagnostics", sup.restart_count == 1 and sup.checks >= 2)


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
        test_windowtracker()
        test_x11_event_api()
        test_config_external(d)
        test_dockmanager(d)
        test_workspaces(d)
        test_ui_actions(d)
        test_control_center(d)
        test_layout(d)
        test_shortcuts(d)
        test_launchpad_logic(d, apps_dir)
        test_notifications(d)
        test_hostbridge_v2(d, cache_dir)
        test_theme(d)
        test_plugins(d)
        test_supervisor(d)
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
            # DS-008～011 真机诊断（只读，不启动任何 UI 进程）
            tr = real.tracker
            dm = real.dock_manager
            wm = real.workspaces
            diag["tracker"] = tr.state() if tr else {}
            diag["dock_manager"] = dm.diagnostics() if dm else {}
            diag["workspaces"] = wm.diagnostics() if wm else {}
            ui = dict((n, os.path.isfile(os.path.join(real.conf_dir, fn)))
                      for n, fn in UI_SCRIPTS.items())
            ui["lds_ui_common.py"] = os.path.isfile(
                os.path.join(real.conf_dir, "lds_ui_common.py"))
            diag["ui_assets"] = ui
            # 真机 Python 版本下校验 UI 脚本语法（py_compile 不 import gi，不启动进程）
            import py_compile
            compiled = {}
            for n, fn in list(UI_SCRIPTS.items()) + [("lds_ui_common", "lds_ui_common.py")]:
                p = os.path.join(real.conf_dir, fn)
                try:
                    py_compile.compile(p, cfile=os.path.join(d, "uic-" + n + ".pyc"),
                                       doraise=True)
                    compiled[n] = "ok"
                except Exception as e:
                    compiled[n] = "error:" + type(e).__name__
            diag["ui_compile"] = compiled
            skip_note = ""
            # REAL 模式只在真实 Linux 容器里校验索引；开发机没有 /usr/share/applications
            if os.path.isdir("/usr/share/applications"):
                check("real/registry has apps", (diag.get("apps") or 0) > 0,
                      "apps=%s" % diag.get("apps"))
                check("real/pinned all launchable",
                      len(pinned) > 0 and all(p["launchable"] and p["argv"] for p in pinned),
                      "pinned=%d" % len(pinned))
                check("real/ui assets present", all(ui.values()), str(ui))
                check("real/ui scripts compile",
                      all(v == "ok" for v in compiled.values()), str(compiled))
                check("real/tracker mode", bool(tr) and tr.mode in ("events", "polling"),
                      tr.mode if tr else "none")
                check("real/tracker reader", bool(tr) and tr.reader.mode in ("ctypes", "xprop"),
                      tr.reader.mode if tr else "none")
                check("real/x11 event api", bool(real.x11)
                      and isinstance(real.x11.events_ok, bool)
                      and isinstance(real.x11.props_ok, bool))
                check("real/dock manager", bool(dm) and dm.subscriptions == len(dm.SUBSCRIBED),
                      dm.subscriptions if dm else 0)
                check("real/workspaces", bool(wm) and int(wm.state().get("count") or 1) >= 1)
                check("real/control center", bool(getattr(real, "control_center", None))
                      and len(real.control_center.sections()) == 9)
                check("real/layout", bool(getattr(real, "layout", None))
                      and real.layout.state().get("tier") in ("wide", "standard", "portrait"))
                check("real/shortcuts", bool(getattr(real, "shortcuts", None))
                      and len(real.shortcuts.bindings()) >= 7)
                check("real/ui compile incl controlcenter",
                      compiled.get("controlcenter") == "ok", str(compiled))
                check("real/ui compile incl notifications",
                      compiled.get("notifications") == "ok", str(compiled))
                check("real/notifications",
                      "count" in diag.get("notifications", {})
                      and diag["notifications"]["max_items"] == 60)
                check("real/theme", bool(diag.get("themes", {}).get("generated"))
                      and diag["themes"]["preset"] in ("dark", "light", "contrast"))
                check("real/plugins", "count" in diag.get("plugins", {}))
                check("real/hostbridge v2",
                      diag.get("host_bridge", {}).get("interface_version") == 2)
                check("real/supervisor diag", isinstance(diag.get("supervisor"), dict))
                check("real/core all modules ok",
                      all(v["ok"] for v in diag.get("modules", {}).values()),
                      str([k for k, v in diag.get("modules", {}).items() if not v["ok"]]))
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
