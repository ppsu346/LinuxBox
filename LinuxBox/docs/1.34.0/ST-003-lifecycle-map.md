# ST-003 · 运行时生命周期流程图（1.33.7 现状，基于源码）

## 1. 进入桌面（`MainActivity.enterDesktop`，L728-882）

```
首页点击「进入桌面」
  ├─ busy / Config.isInstalled / Config.desktopCoreReady 检查
  ├─ showSetup() 进度页
  ├─ Config.writeThemeToRootfs() + Installer.ensureAppLayer()
  ├─ progress(6, "准备桌面环境")
  └─ 线程 "linuxbox-enter"
       ├─ want = Config.wantedGeometry()      // geometryForScreen@dpi
       ├─ geomChanged = !want.equals(Config.appliedGeometry())
       ├─ if vncPortOpen() && (flavor 变了 || geomChanged):
       │     最多 2 轮：killDesktopProcesses() → 轮询 24×500ms 等端口关闭
       │     clearXLock()
       ├─ staleGeom = geomChanged && vncPortOpen()
       ├─ if !vncPortOpen():
       │     DesktopService.killOrphans()                 // xfdesktop/xfwm4/xcompmgr...
       │     ProotShell.startBackground("sh /root/start-desktop.sh <geom> <dpi>")
       │     循环 175×1s 等 5901：
       │        i%5==0 → progress(8+min(88,i/2), "启动桌面服务 Ns")
       │     失败 → tail -25 /tmp/vnc.log 打日志 → 弹窗「桌面没起来」
       │     成功 → setRunningFlavor(flavor) + setAppliedGeometry(want)
       ├─ else if staleGeom: 弹窗「旧桌面还在运行」
       ├─ else: 复用已在跑的桌面，setAppliedGeometry(want)
       └─ busy=false → startActivity(DesktopActivity)
```

关键阈值：端口探测 800ms（MainActivity）/500ms（DesktopService）；等待上限 175s；停旧 X 每轮 12s×2；`Config.VNC_PORT=5901`、显示号 `:1`。

## 2. 容器内 start-desktop.sh（Installer.START_DESKTOP_SH，L1213-2168）

```
sh /root/start-desktop.sh <GEOM> <DPI>
  ├─ 导出 LANG/LC_ALL=zh_CN.UTF-8、TZ（来自 /root/.config/linuxbox/tz）
  ├─ 修 /etc/machine-id、起 dbus-daemon 会话总线
  ├─ 自愈：xdg-utils / thunar 默认文件管理器 / xfconf single-click
  ├─ gdk-pixbuf 2.42 校正（Ubuntu 26.04）
  ├─ 主题：/root/.config/linuxbox/theme + accent → gtk settings.ini / xfwm4.xml / xfconf-query
  ├─ 壁纸：横/竖版 + linuxbox-refresh-desktop.sh（刷桌面图标、菜单项）
  ├─ xfwm4 / xfdesktop / Dock / menubar / xclip / pulseaudio / bridge 配置
  ├─ 重写 xstartup，vncserver :1 -geometry -dpi -depth 24 -localhost -SecurityTypes None
  │    └─ 失败或没有 Xtigervnc → 直接 Xvnc :1 ... & + DISPLAY=:1 sh xstartup &
  ├─ sleep 5 → 缺 python3-gi 则 apt/pacman 补装 → startdock.sh（Dock + 菜单栏）
  ├─ xrdb -merge /root/.Xresources；算 GDK_DPI_SCALE 写 linuxbox/gdk-scale
  ├─ 重启 xfwm4 / xfdesktop（让 128dpi 生效）；icongrid 重排；startdock 再拉一次
  ├─ /sdcard → /root/平板存储；补 xclip 起 clipd；补 pulseaudio 起 audiod
  ├─ 收掉开机遗留终端窗口（wmctrl 按 WM_CLASS）
  ├─ echo 诊断（PROCS / XSESSION ERR / 日志 tail）
  └─ while true; sleep 20:
       ├─ X（Xtigervnc/Xvnc）没了 → exit
       ├─ xfwm4 / xfdesktop 掉了 → 6s 后确认，拉起
       └─ menubar.py 没了 → startdock.sh
```

注意：脚本内**大量固定 `sleep`**（5s、14s 后台、多个 1~3s），App 侧只能靠轮询 5901 判断「起来了」，无法区分「X 已起但桌面没画完」与「X 根本没起」。

## 3. 转屏 / 重排（`DesktopActivity.rebuildForOrientation`，L1044-1174）

```
onConfigurationChanged → 600ms 后 rebuildForOrientation(portrait)
  ├─ 若 startupPending：记 pendingPortraitRebuild，等首帧
  ├─ rebuilding=true；150s 兜底退回首页
  ├─ 线程 "rebuild-desktop"
  │    ├─ client.stop()
  │    ├─ 最多 2 轮 DesktopService.killAll() + waitPort(false, 12s)
  │    ├─ DesktopService.clearXLock()
  │    ├─ ProotShell.startBackground("sh /root/start-desktop.sh <geom> <dpi>")
  │    └─ waitPort(true, 220s, tick每秒刷「重建中 Ns」)
  ├─ 主线程：成功 → setAppliedGeometry(wanted) → reconnectNow()
  │           showRebuildCard → waitPainted(90s) → showTip
  │           失败 → hideRebuildCard + showTip「重建超时」
  └─ 若期间又转屏 → 1.5s 后再 rebuild
```

另有 `geomWatch` 每 4 秒比较 `rootfs/root/.config/linuxbox/geom` 与 `Config.geometryForScreen()`，不一致触发重建。

## 4. 停止 / 清理（现状只有分散的强制动作）

- `DesktopService.killAll()`：pkill -x `Xtigervnc Xvnc vncserver xfdesktop xfce4-session xfsettingsd xfwm4 xfce4-panel xterm xcompmgr` + ps 列 `menubar.py|dock.py|Xtigervnc|Xvnc :n|vncserver` 按 PID kill -9，最多等 8s。
- `DesktopService.killOrphans()`：pkill -9 桌面组件（不含 X/VNC）。
- `MainActivity.killDesktopProcesses()`：上面 + `killOtherFlavorSessions("")`（扫 `linux/sys/<d>` 杀所有 proot 会话）+ 清 `runningFlavor`。
- `DesktopService.clearXLock()`：删 rootfs `tmp/.X1-lock`、`tmp/.X11-unix/X1(.lock)`。
- 没有面向用户的「停止桌面」入口（保持界面不变），也没有 `stop()` 的统一 API、没有 `recover()`。

## 5. 退出桌面 / 生命周期事件

- `DesktopActivity.onPause`：断开 VNC（省电）；`onResume`：重连。
- `onError` 连续 3 次 → 按当前方向重建（等价于点「重排」）。
- 后台进程被系统收掉 → 重连失败 → 触发同一套重建路径。

## 6. 已识别的生命周期缺口（对应 RT 任务）

| 缺口 | 对应任务 |
| --- | --- |
| 状态只有「端口开/关」，没有 STOPPED/PREPARING/STARTING/RUNNING/DEGRADED/STOPPING/FAILED/RECOVERING | RT-001 |
| 启动入口分散在 MainActivity / DesktopActivity / DesktopService | RT-002 |
| 停止不做会话归属判断，可能误杀其它系统/孤儿会话；旧会话 proot 常驻脚本可能残留（真机已抓到 2 份 mint 会话） | RT-003 |
| 重启路径重复调用、无「先停净再起」的屏障，存在重复 VNC/桌面进程 | RT-004 |
| 启动等待为固定 175s/220s 轮询，无明确阶段与超时错误 | RT-005 |
| 端口可连接 ≠ VNC 真正可用（未握手），没有进程/端口联合判定 | RT-006 |
| 失败后没有「按当前配置重试」的恢复入口与重试边界 | RT-007 |
