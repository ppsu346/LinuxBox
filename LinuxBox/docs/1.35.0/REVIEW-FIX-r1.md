# 1.35.0-r1：GPT Bundle 审查问题修复（第一批 P0/P1 + 低风险项）

基准：Commit SHA `4cb7fbd322aee74d2f974ba4d4bf116f8e5c634c`（GPT 审查的 Bundle/Patch 来源）。
本批产物：`1.35.0-r1`（versionCode 80，Release）/ `1.35.0-r1-dev`（Debug 验证包），签名证书
SHA-256 `f2f7942d…` 与上一版一致，可覆盖安装。

## 一、审查结论核验

| 项 | 核验结果 |
| --- | --- |
| Bundle HEAD/refs、91 文件 +13918/-1059、`git diff --stat` | 一致（用户侧已核验） |
| LDS 自检（Windows 本地） | 290 PASS / 0 FAIL |
| GPT 的 288 PASS / 2 FAIL（`distro cachyos`、`distro profile`） | 成立，属 Ubuntu 环境 fixture 被真实 `/etc/os-release` 覆盖（INS-003-01） |
| 真机 LDS 自检（Debug 包，容器内） | 298 PASS / 0 FAIL；`LDS_SELFTEST_REAL=1` 真实探测 318 PASS / 0 FAIL |
| INS-001 事务顺序 | 成立：`cleanOrThrow(tx.backup)` 在自检之前，`finally` 无条件 `finishTx()` |
| DS-002-01 配置跨进程覆盖 | 成立，已用两独立实例复现并修复 |
| DS-016-01 剪贴板路径 | 成立：`ClipBridge.send()` 写 `~/.clipboard/in.txt`，HostBridge 却读 `<conf>/clipboard/in.txt` |

## 二、已修复问题

### P0 / P1（发布门槛）

- **INS-001-01（严重）安装事务可能丢失旧 rootfs**
  - `Installer.extractConfigureAndVerify()`：删除「配置完成后即清理 backup」，改为**新 rootfs 通过容器自检后**才清理 `tx.backup`；清理失败只记诊断、保留事务目录，不回滚已验证的新系统。
  - `rollbackTx()` 改为返回 `boolean`（现场是否安全）：`committed` 时先把新 rootfs 移入 `tx.stage`，再 `tx.backup → rootfs`；`txSafe=false` 时 `finally` 不再调用 `finishTx()`，并把 tx 名写回 Journal。
  - `RootfsTransaction.recoverLeftovers()` 不再一律删除事务目录：按 Journal + 目录实际状态分支——
    `backup` 存在且 rootfs 不存在 → 恢复旧 rootfs；Journal 明确 `DONE && tx 空` → 清理残留备份；
    否则（已提交但未验证）→ 把新 rootfs 移入 `<tx>/unverified`，再恢复 backup，然后清理事务目录；
    任何一步失败抛异常中止安装，绝不静默删除旧系统。
  - `isTxPath()` 增加 `unverified` 以便路径守卫识别。
- **INS-002-01** `InstallRecovery.recoveryFlavor()` 纳入 `FAILED && tx 非空`，强制按 Journal 发行版恢复。
- **RT-001-01** 操作代次竞态：
  - `setState()` 与 `submit()` 共用 `LOCK`，代次检查 + 状态写在临界区内；
  - `startInternal` / `restartInternal` 的最终 `runningFlavor`、`appliedGeometry` 写入同样在 `LOCK` 内并复查代次；
  - `syncFromActual()` 状态推导与提交整体进入 `LOCK`；
  - `finish()` 对已过期操作把成功结果降级为 `CANCELLED`，不再派发成功回调、不启动同步心跳。
- **RT-003-01** 新增 `recoverCancel()`：恢复取消时清理复检通过 → `STOPPED` + `USER_CANCELLED`，否则 `stopFailure()` → `ERROR` 并落诊断；不再停留在 `RECOVERING`。
- **BUILD-002** `build.ps1` 增加 `-Release`：Release 生成清单强制 `android:debuggable="false"`（实测 APK xmltree 为 false），Debug 保持 true 供 `run-as` 验证；签名口令改为 `LINUXBOX_KS_PASS` 环境变量或本地 `keystore/keystore.pass`（`.gitignore` 已忽略 `LinuxBox/keystore/`），脚本不再出现口令字面量，构建日志不输出口令。

### 低风险 / 顺带修复

- **INS-002-02** 新增 `InstallRecovery.archiveComplete()`：完成标记 `.ok`（记录长度）+ 长度一致 + gzip 头 + 95% 下限；`skippableStages`、解压前校验、复用判断统一走它；`markArchiveComplete()` 仅在内置释放 / 导入 / 下载（含 HTTP 416 已完整）正常结束后写入，重新写镜像前先删除标记。
- **INS-002-03** `planForStage()` 对未知/缺失 flavor 返回安全文案，损坏 Journal 不再让首页恢复入口抛异常。
- **INS-004-01** `PackageManagerCheck.checkLocks()` 改用 `busyFor(apt|pacman)`，不再跨发行版误判。
- **INS-003-01** `DistroAdapter(os_release_path=...)` 可注入；自检用临时 fixture，Ubuntu/Mint/CachyOS 结果一致。
- **RT-004-01** `RuntimeHealthChecker.check(c)` 优先按 `Config.runningFlavor()`；rootfs 缺失时仍采样进程并计算三层（Runtime=FAILED，Display/Desktop 按实际探测），不再留全 `UNKNOWN`。
- **DS-002-01** `DesktopConfig` 增加 `_cross_process_lock()`（fcntl.flock），`set()`/`replace()` 在锁内重读最新 JSON 再合并写回。
- **DS-002-02** `_deep_merge()` 深层合并嵌套默认值，旧 `shortcuts.json` 自动补 `Super+n` 且保留用户自定义绑定。
- **DS-005-01** `open_ui()` 只以 `_ui_alive()` 判断实例存活，PID 文件时间戳仅作诊断。
- **DS-015-01** `NotificationCenter.tick()` 的过期筛选与写盘移入 `_locked()` 临界区。
- **DS-016-01/02** `read_clipboard()` 优先读 `clip_bridge_dir`（Java 实际写入路径）、旧路径回退；`write_clipboard()` 要求 X 通道也成功才返回 True，并新增 `last_clipboard_result` 诊断字段。
- **DS-017-02** 插件 `_stat()` 改为每个 JSON 的 `(mtime_ns, size)` 签名，原地修改可触发重载。
- **DS-018-01** Supervisor 用 `finally` 删除仅属于自己的 PID 文件，单实例检查核对 `/proc/<pid>/cmdline`；`startdock.sh` kill 前按 `dock.py`/`menubar.py`/`lds.supervisor` 校验命令行。
- **JAVA-001** `StatusBridge.publish()` 临时文件 + rename 原子替换。
- **BUILD-001** `build.ps1` 打包 assets 过滤 `__pycache__` 与 `*.pyc`（实测 APK 内 0 条）。
- **BUILD-003** 两处 ArtCraft 快捷方式脚本补 `else rm -f`。

## 三、验证结果

- 静态：Python `compileall` 通过；`bash -n startdock.sh` 通过；`git diff --check` 通过。
- 本地 LDS 自检：**298 PASS / 0 FAIL**（新增 8 项：剪贴板 X 通道失败、剪贴板旧路径回退、distro fixture、配置跨进程合并、嵌套默认合并、诊断字段等）。
- 构建：`-Offline -Release -Version 1.35.0-r1 -VersionCode 80`，61.7 MB，证书 `f2f7942d…`；APK 检查 `debuggable=false`、pyc 0 条、lds 24 个文件齐全。
- 真机（Redmi Pad Pro / Android 16，`adb install -r` 保留数据）：
  - Debug 验证包 `1.35.0-r1-dev`（versionCode 80）；容器内自检 298 PASS / 0 FAIL，真实探测 318 PASS / 0 FAIL；`shell-selftest.rc=0`。
  - 针对性脚本 5/5 PASS：宿主剪贴板真实路径读取、X 通道失败返回 False、跨进程配置合并、嵌套默认值补齐、20 条并发 post 与 tick 无通知丢失。
  - 进桌面正常：proot / Xtigervnc / dock.py / menubar.py / `lds.supervisor` 均在跑，`health.txt` 全 ✓，rt 日志心跳每 15s 正常，无 Blacklisted。
- 测试残留已清理（验证脚本、剪贴板内容恢复）。

## 四、本批未修（下一轮）

按 GPT 建议顺序，剩余需要在桌面体验验收前完成：

- **DS-016-03** 请求通道 ACK / 请求 ID / 超时（目前 `REQUEST_TIMEOUT` 仅为元数据，连续请求可覆盖 payload）。
- **DS-016-04** 文件导入的 Android 授权工作流（`ACTION_OPEN_DOCUMENT` / SAF），当前只是共享目录读取 + Toast。
- **DS-014-01** 快捷键 / 手势端到端接线（X11 侧未注册按键事件，Java 侧未写入具体动作）。
- **DS-013-01** 旋转屏幕仍走 `RuntimeManager.restart()`，需与 Linux Runtime 生命周期解耦。
- **DS-017-01** 主题 CSS 更新后已有窗口不刷新（缺跨进程主题变更通知）。
- **DS-002-01 后续**：本批已加文件锁，但 UI 进程仍需确认全部写入路径都走 `DesktopConfig.set()`。
- 崩溃注入式验证（GPT 建议的四个节点强杀/失败注入）本批未做，仅做代码路径与目录状态推理 + 并发验证；真机重装入口在 INS-001 恢复逻辑充分验证前仍建议谨慎使用。
