# ST-001 · 1.33.7 真机基线记录

- 采集时间：2026-12-27 10:20 (±08:00)
- 采集人：WorkBuddy（通过 `adb` 实机只读采集）
- 采集方式：`docs/1.34.0/probe-baseline.sh`（adb push 到 `/data/local/tmp/probe.sh`，`run-as com.linuxbox.app sh` 执行）

## 1. 设备与环境

| 项 | 值 |
| --- | --- |
| 型号 | 2405CRPFDC（Redmi Pad Pro，代号 dizi） |
| Android | 16（SDK 36） |
| ABI | arm64-v8a |
| 屏幕 | 物理 1600×2560，密度 320dpi（`wm size` 自然方向 1600×2560） |
| 序列号 | c1108a4d |
| 存储 | /data 222G，已用 85G，可用 137G |

## 2. 已安装 App

| 项 | 值 |
| --- | --- |
| 包名 | `com.linuxbox.app` |
| versionName / versionCode | 1.33.7 / 59 |
| flags | DEBUGGABLE（当前是开发包；正式包为 debuggable=false） |
| firstInstallTime | 2026-12-25 13:46:17 |
| lastUpdateTime | 2026-12-27 09:48:42 |
| 签名 | 与历史版本一致（keystore/linuxbox.jks），可覆盖安装 |

## 3. 用户偏好（shared_prefs/linuxbox.xml）

| 键 | 值 | 说明 |
| --- | --- | --- |
| flavor | mint | 首页当前选中 |
| running_flavor | mint | 上次启动桌面记录的系统 |
| applied_geom | 2560x1600@128 | 上次应用的桌面几何 |
| auto_screen | true | 自动分辨率（原生 1:1） |
| geometry | 2 | 手动档位残留，auto_screen=true 时不生效 |
| desktop_mode_cachy | full | CachyOS 为完整版 |
| desktop_mode_ubuntu / mint | 未写入 | 按 1.12 及以前/精简版处理 |
| fab_hide | true | 浮钮隐藏 |
| autofit | true | 新窗口铺满 |
| theme | 0 | 浅色 |
| ui_scale | 0 | 100% |
| link2symlink / kill_on_exit | true / true | proot 自检通过的组合 |

## 4. 三套发行版实际状态（`files/linux/sys/<id>`）

| 项 | ubuntu | mint | cachy |
| --- | --- | --- | --- |
| 目录存在 | 是 | 是 | 是 |
| 基座 | Ubuntu 26.04.1 LTS | Ubuntu 24.04.5 LTS（Mint 视觉） | Arch Linux ARM |
| 包管理 | apt（dpkg-db 有） | apt（dpkg-db 有） | pacman（pacman.conf 有） |
| `/root/start-desktop.sh` | 有 | 有 | 有 |
| `/root/setup-desktop.sh` | 有 | 有 | 有 |
| XFCE / TigerVNC / xterm | 有 / 有 / 有 | 有 / 有 / 有 | 有 / 有 / 有 |
| Dock / 顶栏脚本 | 有 / 有 | 有 / 有 | 有 / 有 |
| python3 | 有 | 有 | 有 |
| Falkon | 有 | 有 | 无（chromium 有） |
| VS Code (`/opt/vscode`) | 无 | 无 | 有 |
| Blender | 有 | 无 | 无（Arch 源无此包） |
| `linuxbox/geom` | 2560x1600 | 2560x1600 | 2560x1600 |
| `linuxbox/theme` | light | light | light |
| `/etc/resolv.conf` nameserver | 3 条 | 3 条 | 3 条 |
| pacman 锁 db.lck | 无 | 无 | 无 |
| 目录占用（du -sk） | 5,239,737 KB（约 5.0 GB） | 2,169,593 KB（约 2.1 GB） | 11,282,243 KB（约 10.8 GB） |

其它：
- `files/linux/rootfs-2404`（1.6.0 时代遗留镜像）仍存在，占 2,747,157 KB（约 2.6 GB）。
- `files/linux/logs/` 目录不存在（当前只有 `files/linux/install.log`，见 P3 任务 LG-001…）。
- `files/linux/install.log` 最后一次记录是 CachyOS 安装，自检通过（kill-on-exit=true, link2symlink=true）。

## 5. 采集时刻的运行状态（基线快照，非干净态）

`ps -A -o PID,USER,NAME,ARGS` 中与 App/容器相关的进程：

- `com.linuxbox.app` 主进程 1 个（pid 16660）
- **mint 的 proot 会话有 2 份 start-desktop.sh**：
  - pid 14260：`bash -x /root/start-desktop.sh 2560x1600 128 > /tmp/sd.log`（手动调试遗留）
  - pid 16725：`--kill-on-exit ... sh /root/start-desktop.sh 2560x1600 128`（App 正常启动）
  - pid 17487：`bash -x /root/start-desktop.sh 2560x1600 128 > /tmp/sd2.log`（手动调试遗留）
- ubuntu 的 proot 会话：pid 15931（pulseaudio 调试命令）、pid 22613（声音调试命令）——不是桌面会话
- `Xtigervnc :1 ... -rfbport 5901 -geometry 2560x1600 -dpi 128` 1 个（pid 17061）
- `dock.py` / `menubar.py` / `linuxbox-clipd.py` / `audiod.py` 各 1 个
- pulseaudio 进程 1 个（pid 15989）

**结论**：1.33.7 没有统一的运行时收口，实测能同时留下多份 proot 会话与孤儿组件，且 App 侧只看 5901 端口和 SharedPreferences 判断状态 —— 这正是 1.34.0 的 P1（RuntimeManager）与 P3（健康检查）要解决的问题。

## 6. 复现步骤

```bash
ADB=/d/android-build/pt/x/platform-tools/adb.exe
$ADB devices -l
$ADB shell dumpsys package com.linuxbox.app | grep -E "versionName|versionCode"
$ADB push LinuxBox/docs/1.34.0/probe-baseline.sh /data/local/tmp/probe.sh
$ADB shell chmod 644 /data/local/tmp/probe.sh
$ADB shell run-as com.linuxbox.app sh /data/local/tmp/probe.sh
$ADB shell run-as com.linuxbox.app cat shared_prefs/linuxbox.xml
```

## 7. 回归基线口径

- 以本文件第 2~4 节为「功能不退化」的对照基线：三套系统目录、脚本、桌面组件、软件安装状态均保持不变。
- 1.34.0 开发期间使用 `1.34.0-dev` 测试包覆盖安装，**不改动** `files/linux/sys/*`。
- 每次真机验证后需复核：三套系统 `start-desktop.sh` 仍在、`linuxbox/geom` 为 `2560x1600`、5901 只对应一个 Xtigervnc。
