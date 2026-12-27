# 掌上Linux（LinuxBox）

在 Android 平板上通过 proot 容器 + XFCE + VNC 运行完整 Linux 桌面的单应用方案。
支持三套发行版：

| 系统 | 包管理 | 说明 |
| --- | --- | --- |
| Ubuntu 26.04 LTS（resolute） | apt | 内置基础镜像，可离线安装 |
| Linux Mint（Ubuntu 24.04 基座 + Mint 视觉） | apt | 轻量桌面体验 |
| CachyOS（Arch Linux ARM 基座） | pacman | 完整版含 VS Code / Chromium 等 |

当前版本：**1.34.0**（底层可靠性版本，界面与功能入口与 1.33.7 保持一致）。
开发线：**1.35.0**（运行时稳定性与系统体验升级），已完成 RT-001 运行时线程安全重构，见
`LinuxBox/docs/1.35.0/RT-001.md`。

## 目录结构

```
LinuxBox/
├─ app/src/main/
│  ├─ AndroidManifest.xml
│  ├─ java/com/linuxbox/app/    Java 源码（无 Kotlin）
│  │  ├─ *.java                 主界面 / 桌面 / VNC / 安装器 / 桥接
│  │  ├─ runtime/               RuntimeManager、状态机、健康检查、RuntimeLog
│  │  ├─ backend/               RuntimeBackend 接口 + ProotBackend
│  │  ├─ installer/             安装阶段记录、中断恢复、包管理器检查、系统完整性
│  │  ├─ diagnostics/           LogCenter：分通道日志、轮转、crash、诊断包导出
│  │  └─ distro/                DistroAdapter + Ubuntu/Mint/CachyOS 适配器
│  ├─ res/                      图标与主题资源
│  └─ assets/runtime/           运行时、Shell 脚本、桌面组件、主题、基础镜像
├─ build.ps1                    构建脚本（手工 Android 构建链）
├─ docs/1.34.0/                 基线、架构审计、修改清单、验证记录
├─ keystore/linuxbox.jks        签名密钥（升级安装需沿用同一把）
└─ dist/                        构建产物（不入库）
```

根目录的 `掌上Linux-使用说明.md` 为面向使用者的完整说明。

## 构建

工程不使用 Gradle，构建链为：
`aapt2 compile → aapt2 link → javac → d8 → zip(classes.dex + assets) → zipalign → apksigner`。

前置：Windows + Android 构建工具链目录（默认 `D:\android-build`，可用 `-SdkRoot` 指定，
需包含 jdk-17、build-tools、android-34 平台的 `android.jar`）。

```powershell
.\build.ps1                                        # 在线版，默认 1.34.0 / 64
.\build.ps1 -Offline -Version 1.34.0 -VersionCode 65   # 离线版（内置 ubuntu 基础镜像）
```

离线构建需额外准备 `LinuxBox/build/test/ubuntu-base-26.04.1.tar.gz`（约 30 MB，未入库）。
产物输出至 `LinuxBox/dist/掌上Linux-<版本>[-offline].apk`。

## 1.34.0 主要改动

- **RuntimeManager 统一生命周期**：`install/start/stop/restart/getStatus/checkHealth/recover`，
  状态机 `STOPPED → PREPARING → STARTING → RUNNING → STOPPING → STOPPED`，失败进 `FAILED → RECOVERING`；
  启动/停止/重启经统一入口，不再产生重复 VNC 与桌面进程。
- **ProotBackend / RuntimeBackend**：底层操作收口到 Backend 接口，为未来 VM 后端预留位置。
- **启动就绪判据**：端口 5901 真实可连 + 进程检查，超时给出明确错误阶段与日志。
- **安装可靠性**：安装阶段状态落盘、镜像完整性校验、中断识别与恢复策略、dpkg 半配置 /
  二进制缺失检测、pacman 锁与 `.part` 处理（修复前必先确认无包管理进程）。
- **日志中心**：`app / runtime / installer / desktop / bridge / shell / crash` 分通道，
  512 KB 轮转，诊断包导出。
- **发行版适配层**：发行版差异集中到 `distro` 包，未重写既有 Shell 脚本。
- **健康检查**：rootfs、VNC 端口与进程、XFCE 会话、Dock/顶栏、重复进程、僵尸进程、
  几何一致性、DNS、包管理器状态，输出 `logs/health.txt`。

详细改动见 `LinuxBox/docs/1.34.0/1.34.0-change-list.md`，真机验证记录见
`LinuxBox/docs/1.34.0/1.34.0-verification.md`。

## 文档（docs/1.34.0）

| 文件 | 内容 |
| --- | --- |
| `ST-001-baseline.md` | 1.33.7 真机基线（设备、prefs、三套 rootfs 现状） |
| `ST-002-code-map.md` | 源码结构图、真实调用链、重复实现与风险点 |
| `ST-003-lifecycle-map.md` | 生命周期流程图与缺口分析 |
| `ST-004-distro-matrix.md` | 三套发行版差异对照 |
| `ST-005-regression-checklist.md` | QA-001~QA-014 回归矩阵 |
| `1.34.0-change-list.md` | 具体到类/方法的修改清单 |
| `1.34.0-verification.md` | 1.34.0 真机验证记录 |
| `源码包说明.md` | 源码包结构与资源说明 |
