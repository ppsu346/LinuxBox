# 1.35.0 / DS-001：桌面壳层现状分析与 DS-001～DS-007 实施计划

来源：《LinuxBox 自研桌面壳层：完整设计与开发方案》第十一节「给本地模型的完整开发任务书」。
本轮用户指令为「先做 DS-001～DS-007」（第一阶段：基础桌面壳层）。
本文先完成现状分析（分析完成前不修改代码），再给出 7 个任务的落地计划。

---

## 1. 当前桌面架构

**结论：已经存在一套自研桌面壳层，但它是「两个单体 GTK3 脚本 + 一个 Java 拼接出来的巨型 shell 脚本」，没有分层。**
任务书要求的「渐进式重构、不要另起一套技术栈」完全适用。

### 1.1 三层现状

```plaintext
Android App (Java, 56 个 .java)
  MainActivity / DesktopActivity ── 宿主 UI、VNC 客户端、请求文件轮询
  RuntimeManager ── 唯一生命周期入口（start/stop/restart/recover）
  ProotBackend ── sh /root/start-desktop.sh <geom> <dpi>，端口 5901
  Installer ── ensureAppLayer/ensureAppLayerFor/ensureDock 把 assets 铺进三套 rootfs
  StatusBridge ── 电量/音量 → rootfs 内 ~/.cache/linuxbox/status
  DistroAdapter* ── Ubuntu / Mint / CachyOS 差异
        │  proot (--kill-on-exit) + Xvnc/:1 + 文件/请求文件/状态文件
        ▼
Linux 运行时（容器，XFCE 基础设施）
  /root/start-desktop.sh（Installer.java 里 START_DESKTOP_SH 字符串拼接生成）
    ├─ vncserver/Xvnc :1、xstartup、Xft.dpi/GDK_DPI_SCALE
    ├─ xfwm4 / xfdesktop / xfsettingsd（看门狗 20s 补起）
    ├─ sh /root/startdock.sh → dock.py + menubar.py
    ├─ 剪贴板桥 clipd.py、声音桥 audiod.py、桌面图标网格 icongrid.py
    └─ while true 常驻看门狗（检查 X、xfwm4、xfdesktop、menubar.py）
  /root/.config/linuxbox/
    ├─ dock.py (754 行)    —— Dock UI + X11 ctypes + xprop 轮询 + PNG 解码 + autofit
    ├─ menubar.py (846 行) —— 顶栏 UI + X11 ctypes + 窗口菜单 + 网络/电池/时钟 + 请求文件
    ├─ files.py / store.py / audiod.py / store-catalog.json / mac-theme/
    ├─ icons/*.png（9 张自绘 Dock 图标 + mb-logo.png）
    ├─ dpi / geom / system / gdk-scale / theme / accent / autofit / status 等纯文本文件
    └─ dock.pid / menubar.pid / dock.log / menubar.log / req/{kbd,gesture,fab}
```

### 1.2 启动链路（点击 Dock 图标的真实路径）

```plaintext
用户点 Dock 图标
  → dock.py: Dock.launch(cmds) 直接 subprocess.Popen([exe])（硬编码 LAUNCHERS 候选命令）
  → XFCE/Linux 起进程
  → dock.py 每 800ms/2s 用 xprop 轮询 _NET_CLIENT_LIST / WM_CLASS / _NET_ACTIVE_WINDOW
  → rebuild_windows() 重建窗口按钮；autofit() 调 wmctrl 最大化新窗口
```

顶栏同理：`menubar.py` 每 1s 自己 `list_windows()` / `net_state()` / `battery_state()`，
并直接 `subprocess.Popen` 启动 `/root/startdock.sh` 等命令，写 `req/<key>` 请求文件给 App。

### 1.3 与任务书架构的差距

| 任务书层 | 现状 | 差距 |
|---|---|---|
| UI Layer | dock.py / menubar.py 两个单体脚本 | UI 与 X11、命令执行、状态采集混在一起 |
| Desktop Core | 无 | 无 AppRegistry、WindowTracker、DockManager、EventBus、DesktopConfig、StatusProvider |
| Integration Layer | 散落在两个脚本里的 ctypes + subprocess | 无 XFCE/X11/Command/HostBridge/Distro Adapter，无白名单与超时统一管控 |
| 配置 | 一堆无版本的纯文本键值文件 | 无 JSON schema version、原子写、备份、迁移、损坏恢复 |
| 应用索引 | 硬编码 `LAUNCHERS` + `CLASS_ICONS` + `APP_NAMES` | 未读 `.desktop`；装新软件靠 8s 可用性签名重建 |
| 启动方式 | 命令候选列表 + 可执行路径探测 | 未按 Desktop Entry 规范解析 Exec 占位符、TryExec、Terminal、OnlyShowIn 等 |

---

## 2. 已有功能清单

| 能力 | 位置 | 状态 |
|---|---|---|
| 底部居中半透明圆角 Dock、固定应用图标 | dock.py | 已有（8 个候选启动器，按装没装过滤） |
| Dock 运行窗口按钮、激活/右键关闭 | dock.py `X11.activate/close` | 已有（X11 ClientMessage，ctypes） |
| `_NET_WM_STRUT_PARTIAL` 顶/底预留，避免窗口被遮挡 | dock.py/menubar.py | 已有 |
| 纯 Python PNG 解码（绕开 glycin/bwrap 沙箱） | dock.py `_raw_png` | 已有，必须保留 |
| 新窗口自动最大化、小工具窗口排除 | dock.py `autofit` | 已有 |
| 装完软件自动出现图标（8s 签名） | dock.py `rescan_launchers` | 已有 |
| 竖屏 Dock 图标收一号 | dock.py `__init__` 屏宽判断 | 已有（横竖屏适配雏形） |
| 全局菜单栏、logo 系统菜单、应用菜单、窗口菜单 | menubar.py | 已有 |
| 网络状态（/sys/class/net）、时钟、电池（宿主状态文件） | menubar.py | 已有 |
| 窗口排列（左右/上下/铺满） | menubar.py `_arrange` | 已有（分屏布局雏形） |
| 剪贴板/软键盘/手势/浮钮的 App 请求文件通道 | menubar.py `_req` ↔ DesktopActivity | 已有 |
| 自绘 xfwm4 macOS 风格窗口主题、壁纸、图标网格 | Installer.java 拼接脚本 | 已有 |
| 三套发行版适配、健康检查三层分级、20s 看门狗 | Java 侧 RuntimeLayers / START_DESKTOP_SH | 已有，不得破坏 |
| 壳层进程独立重启 | startdock.sh（按 pid 文件 kill 后重起） | 已有雏形 |

---

## 3. 可以复用的模块（不重写）

1. `dock.py` 的 `X11` ctypes 封装（activate / close / strut_bottom）——抽到 `lds/integration/x11.py`。
2. `menubar.py` 的 `X11`（含 iconify / strut）——同一份 adapter 合并。
3. 两个脚本的 `list_windows()`（xprop 枚举 + IGNORE_TYPES + SKIP_TASKBAR 过滤）——抽到
   `lds/integration/x11.py` 的 `WindowSource`，UI 只消费结果。
4. `dock.py::_raw_png` / `_png_image` 与 `menubar.py::_raw_png` ——保留在 UI 层，不进 Core。
5. `dock.py::autofit`、`reposition`、`strut_bottom` 调用——保留在 UI 层，命令执行改走 adapter。
6. `menubar.py::net_state` / `battery_state` / `_req` ——迁移到 `StatusProvider` + `HostBridgeAdapter`。
7. `startdock.sh` 的 pid 文件、`dock.log`/`menubar.log`、`LB_DPI/LB_GEOM/LB_SYSTEM/GDK_DPI_SCALE` 环境约定。
8. `Installer.ensureAppLayer()`：每次进首页给三套 rootfs 铺资源 ——新包部署直接挂这里。
9. Java 侧 `StatusBridge`、`RuntimeLayers`、`SystemIntegrity`、看门狗 `pgrep -f 'linuxbox/menubar[.]py'`。

**硬约束**：`dock.py`、`menubar.py` 的文件名与 pid 文件名不能改（看门狗与健康检查按名字探测）；
`start-desktop.sh` 的 `sh /root/startdock.sh` 调用点不能改；健康检查 Desktop 基线
（`xfwm4=1 & dock=1 & menubar=1`）不能变。

---

## 4. 需要新建的模块

新建 Python 包 `lds/`（LinuxBox Desktop Shell），部署到 `/root/.config/linuxbox/lds/`：

| 文件 | 对应任务 | 职责 |
|---|---|---|
| `lds/__init__.py` | DS-001 | 包名、版本、模块边界说明 |
| `lds/eventbus.py` | DS-001 | EventBus：订阅/发布、异常隔离、弱引用、事件名常量 |
| `lds/config.py` | DS-002 | DesktopConfig：6 份 JSON、schema version、默认值、迁移、原子写、备份、损坏恢复 |
| `lds/core.py` | DS-001 | DesktopShellCore：单例装配、initialize/status/shutdown、模块健康 |
| `lds/appregistry.py` | DS-003 | `.desktop` 扫描、Desktop Entry 解析、图标解析与缓存、索引签名、搜索/分类 |
| `lds/launcher.py` | DS-004 | ApplicationLauncher：Exec 规范 → argv（shell=False）、Terminal 包装、发事件 |
| `lds/integration/__init__.py` | DS-001 | 集成层边界 |
| `lds/integration/linuxcmd.py` | DS-001 | CommandAdapter：唯一子进程入口，命令白名单 + 超时 + 日志 + 结果封装 |
| `lds/integration/x11.py` | DS-001 | X11/EWMH Adapter + WindowSource（低频轮询，带签名缓存） |
| `lds/integration/hostbridge.py` | DS-001 | HostBridge Adapter：宿主状态、请求文件、HostStatus/LinuxStatus 区分 |
| `lds/integration/distro.py` | DS-001 | Distro Adapter：读 system 文件，三套发行版元数据 |
| `lds/integration/xfce.py` | DS-007 | XFCE Adapter：组件探测、托盘/会话/工作区依赖报告、渐进替换策略 |
| `lds/status.py` | DS-006 | StatusProvider：Linux 侧 CPU/内存/磁盘/网络 + 宿主侧状态，事件驱动刷新 |
| `lds/selftest.py` | 测试 | 无 GTK/X11 依赖的模块自检，输出 PASS/FAIL 与报告文件 |

**不新建**：窗口管理器、Android 原生桌面 UI、新的桥接服务、新的技术栈（仍 Python3 + GTK3）。

---

## 5. 文件修改清单

### 新增（assets/runtime/lds/ 与 docs）
- `app/src/main/assets/runtime/lds/` 下 13 个 `.py`（同步一份到 `assets/runtime/lds/` 便于本地自检与打包对照）
- `docs/1.35.0/DS-001-analysis.md`（本文）、`DS-001-007.md`（实现与验证记录）

### 修改
| 文件 | 改动 |
|---|---|
| `app/src/main/assets/runtime/dock.py` | UI 层改造：删除内置 X11/list_windows/LAUNCHERS 可用性探测/直接 Popen，改调 `lds.core`；保留 PNG 解码、autofit、reposition、CSS、菜单逻辑 |
| `app/src/main/assets/runtime/menubar.py` | UI 层改造：删除内置 X11/list_windows/net_state/battery_state/_launch，改调 `StatusProvider`/`HostBridgeAdapter`/`ApplicationLauncher`；保留窗口排列与菜单 |
| `app/src/main/assets/runtime/startdock.sh` | 加 `PYTHONPATH`、`python3 -m lds.selftest` 自检落盘、core 不可用时的降级处理；保持 pid 文件、进程名、日志名不变 |
| `app/src/main/java/com/linuxbox/app/Installer.java` | `ensureDock()` 增加 lds 包与默认配置部署；`START_DESKTOP_SH` 不新增关闭 XFCE 组件的行为 |
| `app/src/main/java/com/linuxbox/app/Config.java` | 增加 `DESKTOP_SHELL_ASSETS` 清单常量（可选，供部署与完整性检查复用） |
| `.workbuddy/skills/linuxbox-dev-workflow/SKILL.md` | 代码地图补 DS 段 |

**不动**：`RuntimeManager` / `RuntimeLayers` / `ProotBackend` / `StatusBridge` / `DesktopActivity` /
`xfwm4` / `xfce4-session` / `xfdesktop` / `Thunar` 相关逻辑。

---

## 6. 与 XFCE 的潜在冲突（逐条对策）

| 风险 | 现状 | 第一阶段对策 |
|---|---|---|
| 两个顶部栏 | 顶栏自研，`xfce4-panel` 已被 `startdock.sh` 与 `start-desktop.sh` 停掉（既有行为） | 不新增关闭动作；`XfceAdapter` 只报告 panel 状态与托盘依赖 |
| 两个 Dock | XFCE 面板已停，Dock 只有自研一份 | 保持；看门狗 `pgrep -f 'linuxbox/menubar[.]py'` 防止重复拉起 |
| 桌面图标层冲突 | `xfdesktop` 保留且由看门狗守护 | 不关闭、不替换；图标网格脚本不动 |
| 窗口被面板/Dock 遮挡 | 顶栏与 Dock 各自写 `_NET_WM_STRUT_PARTIAL` | 保留 strut 逻辑，数值仍按实际屏幕计算，不硬编码分辨率 |
| 窗口焦点混乱 | UI 窗口设了 `set_accept_focus(False)`、`skip_taskbar` | 保持；X11 激活仍走 `_NET_ACTIVE_WINDOW` ClientMessage |
| 启动重复创建组件 | `startdock.sh` 按 pid 文件先 kill 再起；看门狗 20s 检查 | 保持 pid 文件语义；自检只读不启动组件 |
| 关闭 panel 后托盘/会话依赖 | 现状已无 panel 托盘 | `XfceAdapter.report()` 输出「可否安全替换」结论，第一阶段不据此自动关闭 |
| 三套发行版启动配置不一致 | DistroAdapter + 统一 start-desktop.sh | 新包由 `ensureAppLayer` 给三套 rootfs 同步铺，行为一致 |
| 健康检查误判 | RuntimeLayers 按进程名探测 dock/menubar | 文件名与进程命令行保持不变，基线不变 |
| 壳层异常拖垮 Runtime | proot `--kill-on-exit` 由 start-desktop.sh 常驻托管 | UI 异常只写日志并退出自身进程；看门狗会重起；Runtime 不受影响 |

---

## 7. DS-001～DS-007 具体实施步骤

严格按编号顺序，每次只做一个任务的主体，完成即做语法检查：

1. **DS-001 DesktopShellCore**：`eventbus.py` → `integration/linuxcmd.py` → `integration/x11.py`
   → `core.py`（装配/initialize/status/shutdown）→ `integration/hostbridge.py`、`distro.py`。
   Core 不 import gi，纯标准库，可在任意 Python3 环境自检。
2. **DS-002 DesktopConfig**：6 份 JSON（desktop/dock/appearance/launcher/shortcuts/workspaces）
   的 schema、默认值、`SCHEMA_VERSION`、迁移函数、临时文件 + `os.replace` 原子写、
   损坏时备份为 `.corrupt-<ts>` 并恢复默认；core 持有唯一实例。
3. **DS-003 AppRegistry**：扫描 `/usr/share/applications`、`~/.local/share/applications`；
   解析 `Name[locale]`/`Exec`/`Icon`/`Categories`/`StartupWMClass`/`TryExec`/`Terminal`/
   `Hidden`/`NoDisplay`/`OnlyShowIn`/`NotShowIn`；图标按 freedesktop 规则找 PNG/SVG/XPM
   并做内存缓存；索引签名监测增删；`search()` / `by_category()` / `by_wm_class()`。
4. **DS-004 ApplicationLauncher**：`Exec` → argv（`shlex.split` + field code `%f %F %u %U %i %c %k %d %D %n %N %v %m`、
   `%%`），`shell=False`；`Terminal=true` 经 adapter 包 xterm；`Popen` 唯一走 `CommandAdapter.spawn`；
   发布 `ApplicationLaunched` / `ApplicationLaunchFailed`。
5. **DS-005 Dock**：就地改造 `dock.py`，固定应用从 `dock.json` 的 pinned 列表 + AppRegistry 解析，
   UI 不再 import subprocess；窗口列表消费 `WindowSource` 结果；保留 autofit/strut/PNG 解码。
6. **DS-006 TopBar**：就地改造 `menubar.py`，状态展示走 `StatusProvider`（区分 HostStatus/LinuxStatus），
   `_launch` 走 `ApplicationLauncher`，`_req` 走 `HostBridgeAdapter`；保留菜单与窗口排列。
7. **DS-007 XFCE 集成**：`XfceAdapter` 探测 + 依赖报告 + 替换策略；`startdock.sh` 接入自检与
   `PYTHONPATH`；`Installer.ensureDock` 部署 lds 包；不改 XFCE 组件启停策略。

**开发纪律**：不改 Java 生命周期代码、不改健康检查基线、不硬编码分辨率、不新增高频 shell 轮询
（现有 800ms/1s/2s 轮询只迁移到 adapter，不新增）、不模拟窗口状态。

---

## 8. 测试方案

### 8.1 本地（Windows，Python 3.13，无 gi/X11）
- `python -m py_compile` 遍历所有新增/修改的 `.py`，必须 0 错误。
- `python -m lds.selftest`：用临时目录构造 `.desktop` 样本（含中文 Name、Exec 占位符、
  NoDisplay/Hidden/OnlyShowIn、TryExec 缺失、图标路径），覆盖：
  - 配置：默认值、原子写、损坏恢复备份、schema 迁移、并发读一致性；
  - AppRegistry：字段解析、分类、搜索、`wm_class` 匹配、索引签名变化、图标缓存命中；
  - Launcher：Exec 占位符展开结果为 **argv 列表**（不是 shell 字符串）、`%%`、引号、Terminal 包装；
  - EventBus：订阅者异常隔离、弱引用、事件顺序；
  - CommandAdapter：白名单拒绝、超时返回值封装；
  - HostBridge/XFCE/Distro：文件缺失时的降级不抛异常。
- 输出 `PASS=n FAIL=n` 与逐项明细，FAIL 必须为 0。

### 8.2 构建与真机（adb c1108a4d）
- `build.ps1 -Offline -Version 1.35.0-dev -VersionCode 73`（PowerShell，UTF-8 BOM 不变）。
- `adb install -r` 保留三套 rootfs；进首页触发 `Installer.ensureAppLayer` 把 lds 铺进三套系统。
- 进桌面后检查：
  - `~/.config/linuxbox/shell-selftest.txt` 与 `shell.log`：自检 PASS/FAIL、core 装配状态；
  - `dock.log` / `menubar.log`：无 FATAL / Traceback，Dock 与顶栏正常起；
  - `health.txt` 三层仍为 OK（RUNNING），`RuntimeLayers` Desktop 基线未破；
  - 点 Dock 图标能启动应用、窗口按钮能激活/关闭、顶栏网络/电池/时钟正常；
  - 转屏（`settings put system user_rotation 1|0`）后 Dock/顶栏自适应且 Linux 未重启；
  - Ubuntu / Mint / CachyOS 各进一次桌面验证资源同步与一致性；
  - 20s 看门狗仍能补起 menubar（不出现两个 Dock）。
- 收尾：恢复 `accelerometer_rotation 1`，确认 `STOPPED` 无残留、FATAL 0、调试键清除。

### 8.3 未验证项（需如实记录）
- 事件驱动的 X11 属性监听（DS-008 范围，第一阶段仍为低频轮询）；
- 24 小时稳定性、空闲 CPU/内存指标实测；
- HELD 锁等与 DS 无关的既有未验证项沿用 1.35.0 文档。
