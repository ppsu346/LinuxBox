# GPT 评审与规划 · 交接说明（1.34.0）

把这份文件连同仓库链接/源码包一起给 GPT，可省掉大量背景介绍。

## 项目一句话

掌上Linux：Android 平板（arm64，minSdk 26）上通过 proot 容器 + XFCE + VNC 运行完整 Linux 桌面。
三套发行版 Ubuntu 26.04（apt）/ Mint（Ubuntu 24.04 基座，apt）/ CachyOS（Arch Linux ARM，pacman），
各自独立 rootfs 在 `files/linux/sys/<id>`。Java 源码在 `LinuxBox/app/src/main/java/com/linuxbox/app/`，
桌面侧脚本在 `assets/runtime/` 与 `Installer.java` 内嵌的 `START_DESKTOP_SH` / `XSTARTUP_SH` 等常量中。

## 1.34.0 已做的改动（评审重点）

| 模块 | 文件 | 说明 |
| --- | --- | --- |
| 生命周期状态机 | `runtime/RuntimeManager.java`、`RuntimeState.java`、`RuntimeResult.java` | `start/stop/restart/recover`，全局 `synchronized(LOCK)` 串行；`Preparing→Starting→Running/Restart` 等 |
| 后端抽象 | `backend/RuntimeBackend.java`、`ProotBackend.java` | 端口探测、launch、waitReady、stopProcesses、clearLocks、killStaleDesktopSessions |
| 健康检查 | `runtime/RuntimeHealthChecker.java`、`HealthReport.java`、`HealthItem.java` | 解析 `ps -A -o NAME,ARGS`；统计 VNC/XFCE/Dock/proot 会话/僵尸/geom/DNS/dpkg/pacman |
| 日志 | `runtime/RuntimeLog.java`、`diagnostics/LogCenter.java` | 分通道日志 + 512KB 轮转 + 诊断包 zip |
| 安装可靠性 | `installer/*`（6 个类）、`Installer.java` | 阶段落盘 `install.state`、镜像完整性、中断识别、dpkg/pacman 检查、修复前确认无包管理进程 |
| 发行版适配 | `distro/*`（6 个类） | 收拢 apt/pacman 差异，命令模板由适配器生成 |
| 调用点 | `MainActivity.enterDesktop`、`DesktopActivity.rebuildForOrientation`、`DesktopService` | 已改为走 RuntimeManager |

## 已知约束（评审时请当作事实，不要建议违反它们）

- proot 内 `kill` 拿的是假 PID，杀进程必须由 App 侧 `ps -A -o NAME,ARGS` 找真 PID 后执行；`[xxx]` 开头行是僵尸需忽略。
- App 与容器同 uid，可 `pkill/ps/kill`。
- 界面与功能入口必须保持 1.33.7 原样（1.34.0 是底层可靠性版本）。
- 修复包管理器状态前必须先确认没有 apt/dpkg/pacman 进程在跑；不允许无条件删 `db.lck`。
- 构建是 Windows 手工链 `LinuxBox/build.ps1`（无 Gradle），Codex 云端跑不了；构建验证在本地做。

## 还没做完 / 待验证（规划输入）

- P5 真机回归：三套系统各自冷启动（cachy 未验）、连续启停重启、横竖屏、覆盖安装、长跑内存、键鼠/剪贴板/文件互通/装包。
- `RuntimeManager.recover()` 尚无调用入口。
- `bridge.log` 尚未从 `StatusBridge`/`ClipBridge` 等迁移到 `LogCenter`。
- 1.34.0 之后的 2.0 方向（见对话中的《掌上Linux 2.0 正式开发蓝图》）：Proot + VM 双后端、distro 适配层继续下沉、桌面体验增强。

## 评审请求模板（复制给 GPT）

```
你是 Android/Java 与 Linux 容器方向的资深评审。读仓库 ppsu346/LinuxBox 的 main 分支：
1) 重点审 LinuxBox/app/src/main/java/com/linuxbox/app/runtime/RuntimeManager.java、
   backend/ProotBackend.java、runtime/RuntimeHealthChecker.java、installer/*；
2) 按严重度列问题（阻塞 / 高 / 中 / 低），每条给文件:行号、触发场景、修复建议；
3) 特别关注：状态机并发与重入、超时与进程清理竞态、ps 解析误判、shell 命令注入/引号、
   rootfs 跨发行版误清、健康检查竞态；
4) 不要提界面改动建议；不要建议违反上面「已知约束」的方案。
```

## 规划请求模板（复制给 GPT）

```
读仓库 ppsu346/LinuxBox（main）与 docs/1.34.0/ 下 ST-001~ST-005、1.34.0-change-list.md、
1.34.0-verification.md。现状：1.34.0 已完成 P0~P4，P5 回归未跑完。
请给出到 1.34.1 / 1.35.0 的迭代计划：按依赖排序的任务表（编号、目标、改动文件、验收方式、风险），
优先补 P5 缺口和真机验证项，再排 2.0 的 Proot+VM 双后端设计；每项控制在可一个小步提交完成的粒度。
```
