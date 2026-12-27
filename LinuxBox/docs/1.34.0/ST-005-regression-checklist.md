# ST-005 · 1.34.0 真机回归用例清单（QA-001 ~ QA-014）

设备：Redmi Pad Pro 2405CRPFDC（Android 16，1600×2560，arm64）
基线：`docs/1.34.0/ST-001-baseline.md`（1.33.7 / versionCode 59）
执行要求：每个用例标注 系统（ubuntu / mint / cachy）、方向（横/竖）、结果（通过/失败/阻塞）与截图文件名（`docs/shots/` 或 `LinuxBox/docs/1.34.0/shots/`）。

## 执行矩阵

| 用例 | 内容 | ubuntu | mint | cachy | 关键判定 |
| --- | --- | --- | --- | --- | --- |
| QA-001 | 首次启动（冷启动 App → 首页） | ☐ | ☐ | ☐ | 首页正常渲染；所选系统卡片状态正确；无崩溃 |
| QA-002 | 桌面正常进入 | ☐ | ☐ | ☐ | 顶栏/Dock/壁纸/桌面图标齐全；无残留开机终端窗口；5901 仅 1 个 Xtigervnc |
| QA-003 | 连续启动、停止、重启（≥3 轮） | ☐ | ☐ | ☐ | 每轮 5901 只对应 1 个 Xtigervnc；无双份 dock/menubar/xfwm4/xfdesktop；停止后 5901 关闭 |
| QA-004 | 三系统切换（ubuntu↔mint↔cachy） | ☐ | ☐ | ☐ | 切到哪套就是哪套的画面/壁纸/强调色；旧系统 proot 会话被清理 |
| QA-005 | 横屏 / 竖屏 / 转屏 | ☐ | ☐ | ☐ | 画面 1:1 满屏；`linuxbox/geom` 随方向更新；转屏不丢窗口管理器与 Dock；无残留旧 X |
| QA-006 | 后台切换、息屏、恢复 | ☐ | ☐ | ☐ | 切走省电断流；回来画面接续；不触发误重连（TigerVNC 连接计数不增） |
| QA-007 | 键盘、鼠标、触控板 | ☐ | ☐ | ☐ | 软键盘进出、手势面板、指针模式点击落点正确 |
| QA-008 | 双向剪贴板 | ☐ | ☐ | ☐ | 中文/emoji 经 App 弹窗写入 Linux 并读回一致 |
| QA-009 | Android/Linux 文件互通 | ☐ | ☐ | ☐ | `/root/平板存储` 指向 `/sdcard`；传入/导出可用 |
| QA-010 | apt / pacman 安装与卸载 | ☐ | ☐ | ☐ | 软件商城或命令行安装/卸载成功；状态检测与真实文件一致 |
| QA-011 | 网络和浏览器 | ☐ | ☐ | ☐ | DNS 3 条 nameserver；Falkon(CHromium) 打开百度；curl 可解析 |
| QA-012 | 长时间运行和内存观察 | ☐ | ☐ | ☐ | 静置 10 分钟无组件重复、无明显内存增长；无僵尸组件新增 |
| QA-013 | 覆盖安装升级 | ☐ | ☐ | ☐ | `adb install -r` 后三套 rootfs 完整、快捷方式/图标正常、偏好保留 |
| QA-014 | 安装中断和异常恢复 | ☐ | ☐ | ☐ | 中断后重进能识别未完成状态；不误删正在使用的锁/进程；可安全重试 |

## 专项检查（每次发版前）

1. **UI 不变量**：首页布局、卡片、弹窗、桌面 Dock 图标数量与位置、顶栏行为、控制条 11 键 —— 与 1.33.7 截图逐项对照，无非计划变化。
2. **进程卫生**：`adb shell ps -A -o PID,NAME,ARGS | grep -E "Xtigervnc|dock.py|menubar.py|start-desktop"` 中同一类进程 ≤ 1 个；proot 会话仅当前系统 1 份桌面会话。
3. **状态与日志**：`files/linux/logs/runtime.log` 有本次 session ID、阶段与结果；健康检查输出可读结论。
4. **数据不丢**：`files/linux/sys/*` 下用户目录、`/root/.config/linuxbox/*`、输入设置、已装软件均在。

## 自动化辅助命令（adb）

```bash
ADB=/d/android-build/pt/x/platform-tools/adb.exe
# 当前包与版本
$ADB shell dumpsys package com.linuxbox.app | grep -E "versionName|versionCode"
# 运行中进程
$ADB shell ps -A -o PID,PPID,NAME,ARGS | grep -E "Xtigervnc|dock\.py|menubar\.py|start-desktop|proot"
# 运行日志（App 侧统一日志，P3 落地后）
$ADB shell run-as com.linuxbox.app tail -80 files/linux/logs/runtime.log
# 健康状态文件（P3 落地后）
$ADB shell run-as com.linuxbox.app cat files/linux/health.json
```
