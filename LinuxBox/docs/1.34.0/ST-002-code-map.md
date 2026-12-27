# ST-002 · 1.33.7 代码结构审计

工程根：`D:/知识库/project/linuxos/LinuxBox`（纯手工工具链构建：aapt2 + javac + d8 + zipalign + apksigner，`build.ps1`）。

## 1. 源码规模（`app/src/main/java/com/linuxbox/app/`，包名扁平）

| 文件 | 行数 | 职责 | 关键点 |
| --- | --- | --- | --- |
| MainActivity.java | 1712 | 首页 / 安装页 / 进入桌面的编排 | `enterDesktop()` 自己实现了「停旧桌面→起 proot→等 5901→写 running_flavor/applied_geom」整条启动链 |
| DesktopActivity.java | 3217 | 全屏 VNC 桌面、触控手势、控制条、文件/剪贴板/存储/窗口/声音桥 | `rebuildForOrientation()` 自己实现了另一套「停旧 X→起 proot→等端口→重连」重启链 |
| Installer.java | 2999 | 系统安装、桌面安装、软件安装、应用层铺设 | 内嵌大量 Shell 脚本字符串（XSTARTUP_SH / START_DESKTOP_SH / 3 个 DESKTOP_SCRIPT / REFRESH_ICONS_SH 等） |
| Config.java | 1052 | 路径、偏好、几何、主题、软件目录、安装判定 | `rootfsDir()` / `desktopInstalled()` / `existsInRootfs()` / SharedPreferences |
| VncClient.java | 535 | RFB 客户端（连 127.0.0.1:5901） | 心跳、`looksPainted()` |
| TarGzExtractor.java | 458 | 离线解压（含权限、长路径、硬链接处理） | |
| FileBridge.java | 355 | Android↔Linux 文件互传 | |
| GesturePanel.java / GestureConfig.java | 305 / 167 | 触控手势面板与配置 | |
| LbDialog.java | 288 | 自绘弹窗 | 界面统一组件、不能改 |
| AudioBridge.java | 279 | pulseaudio 管道 → AudioTrack | |
| TerminalActivity.java | 232 | App 内终端 | |
| ProotShell.java | 182 | 拼 proot 命令、同步/后台/捕获输出 | `build()` / `run()` / `startBackground()` / `runForOutput()` |
| OsFlavor.java | 149 | 三套系统定义（id/包管理/镜像/强调色/壁纸） | `ALL = {UBUNTU, MINT, CACHY}` |
| HttpDownloader.java | 148 | 国内镜像下载 + 断点续传 | |
| WindowList.java | 131 | 窗口列表探测 | |
| ClipBridge.java | 130 | 剪贴板桥 | |
| DesktopService.java | 124 | 桌面服务公共动作 | 只有 `portOpen/waitPort/killAll/killOrphans/clearXLock`，**没有状态机、没有启动、没有健康检查** |
| StatusBridge.java | 72 | 状态桥 | |
| Ui.java | 248 | UI 工厂 | |

资源：
- `app/src/main/assets/runtime/`：proot、proot-loader、libtalloc.so.2、libandroid-shmem.so、dock.py、menubar.py、files.py、store.py、audiod.py、startdock.sh、browser.sh、blender.sh、store-catalog.json、壁纸、窗口主题、gdk242.tar.gz 等。
- 系统根文件系统里落地的脚本**不来自 assets**，而是 Installer.java 里的字符串常量，由 `ensureAppLayer()` / `prepareDesktopScripts()` 写入 rootfs：
  - `/root/setup-desktop.sh`（3 份：DESKTOP_SCRIPT / MINT_DESKTOP_SCRIPT / CACHY_DESKTOP_SCRIPT）
  - `/root/start-desktop.sh`（START_DESKTOP_SH，约 950 行 shell 字符串）
  - `/root/.config/tigervnc/xstartup`、`/root/.vnc/xstartup`（XSTARTUP_SH）
  - `/root/linuxbox-refresh-desktop.sh`（REFRESH_ICONS_SH）
  - `/root/linuxbox-clipd.py`、`/root/linuxbox-icongrid.py`、`/root/snap` 兼容层等

## 2. 入口与启动配置

- `AndroidManifest.xml`：`MainActivity` 为 LAUNCHER；`DesktopActivity` 全屏（`adjustResize`、`configChanges` 含 orientation/screenSize）；`TerminalActivity`。
- 实际构建不是 Gradle：`build.ps1` 参数写死 `VERSION=1.33.7`、`VERSION_CODE=59`，用 `aapt2 link --min-sdk-version 26 --target-sdk-version 28`，assets 手动写 zip。
- App 显示版本：`Config.APP_VERSION = "1.33.7"`。

## 3. 重复实现 / 风险点（重构要解决的对象）

| # | 位置 | 问题 |
| --- | --- | --- |
| 1 | `MainActivity.enterDesktop()` L728-882 | 启动、停旧桌面、清 X 锁、等端口、写 `runningFlavor/appliedGeom` 全部内联 |
| 2 | `DesktopActivity.rebuildForOrientation()` L1044-1174 | 第二套几乎相同的「停旧→起→等端口」逻辑，超时参数/进度回调/文案各不相同 |
| 3 | `DesktopService.killAll()` 与 `MainActivity.killDesktopProcesses()` | 进程名列表和 ps+grep 逻辑重复（MainActivity 版多了 `killOtherFlavorSessions("")` 和清 prefs） |
| 4 | `MainActivity.clearXLock()` 与 `DesktopService.clearXLock()` | 两份相同实现 |
| 5 | `MainActivity.vncPortOpen()` 与 `DesktopService.portOpen()` | 两份相同实现，连接超时 800ms vs 500ms |
| 6 | 状态表示 | 只有 `vncPortOpen()` 布尔 + `running_flavor` / `applied_geom` 两个字符串 + 内存变量 `busy`；无枚举、无阶段错误、无超时语义 |
| 7 | 启动失败定位 | 只在「端口 3 分钟没起来」时 `tail -25 /tmp/vnc.log`；中途某一步失败（旧 X 没退、脚本语法错）没有结构化错误 |
| 8 | 日志 | 只有 `files/linux/install.log`；运行期日志散在 rootfs `/tmp/*.log`、`/root/.config/linuxbox/*.log`，无 session 关联、无轮转、无导出 |
| 9 | 发行版差异 | `if ("cachy".equals(id))` / `isApt()` / `command -v apt-get … elif pacman` 分支散落在 Java 与 3 份超长 shell 字符串里 |
| 10 | 健康检查 | `Config.desktopCoreReady()` 只查 3 个文件是否存在；没有进程/端口/XFCE/网络/包管理器状态检查 |
| 11 | 安装状态 | `Installer.install()` 是一次性流程；中断后仅靠「bash 是否存在」判断已安装，半成品目录可能被当成已装（`Config.installed()` L913） |

## 4. 可直接复用、不建议大动的部分

- `VncClient`（画面与心跳）、`GesturePanel/GestureConfig`、`LbDialog`、`Ui`、`AudioBridge`、`ClipBridge`、`FileBridge`、`WindowList`、`TerminalActivity`、`TarGzExtractor`、`HttpDownloader`。
- `LbDialog`、手势、顶栏/Dock 的视觉与交互属于「界面不变」约束，1.34.0 不动。
- `ProotShell` 的 cmd 组装与 `Config` 的路径/偏好可继续用，但生命周期编排要搬到 `runtime` 层。
