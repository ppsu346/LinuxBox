# LinuxBox Desktop 2.0 设计基线（Design Baseline v1.0）

| 项目 | 值 |
| --- | --- |
| 文档状态 | **设计定稿，未进入编码** |
| 代码基准 | `c2df99bb72a7d89d0007e3cfcb1876b8b1253f91`（1.35.0-r1，GitHub `main`） |
| 上游输入 | GPT《LinuxBox 自研桌面壳层：完整设计与开发方案》(Desktop Shell 2.0) |
| 可视化原型 | `docs/2.0/desktop-shell-2.0-concept.html`（交互式概念原型，**非实现**） |
| 首个实现版本 | 1.36.0 Desktop Visual 1.0（阶段 A：LDS-201~210） |
| 权威代码来源 | `https://github.com/ppsu346/LinuxBox`，本地 `LinuxBox/` |

**定位**：本文件是后续所有 LDS-2xx 任务的唯一设计依据。它回答"每个界面最终长什么样、交互怎么走、对应现有哪段代码、怎么验收"，而不是重复 DS-001~018 的模块清单。GPT 方案第十节的判断被采纳：**先定稿设计，再开始 LDS-201**；本轮不改动任何运行时代码。

---

## 0. 结论与裁决摘要

对 `4cb7fbd` / `c2df99b` 与 `docs/1.35.0/` 复核后，确认 GPT 对现状的判断成立：`lds/` 已有 Core、Config、AppRegistry、WindowTracker、DockManager、HostBridge、Theme、Supervisor；`dock.py` / `menubar.py` 仍是旧 GTK3 结构；Launchpad / Overview / ControlCenter / Notifications 是后加的独立全屏面板；主题只覆盖自研面板；插件是声明式 JSON；Java `DesktopActivity` 是宿主与 VNC 层而非桌面 UI。

因此 2.0 的工作不是"把 Dock 改漂亮"，而是建立统一设计系统 + 统一交互协议 + 完整实现标准。以下三项是**必须先裁决的冲突**，否则后续每个任务都会返工：

| # | 冲突 | 现状 | 定稿裁决 |
| --- | --- | --- | --- |
| C1 | 颜色 Token | `lds/theme.py` dark = `#0E1016/#171B24/#1D222D`，demo = `#101116/#1F222B/#20232B/#292D37`，GPT 方案 = `#101116/#20232B/#292D37` | **以 GPT 方案 Token 为准**（§3.1），demo 仅作视觉参考；`theme.py` 三套 preset 在 LDS-201 对齐 |
| C2 | 控制中心分类 | `lds/controlcenter.py` 9 类（含 `linux`/`interop`）；demo 设置窗口 8 类；GPT 方案 10 类（新增网络、声音） | **10 类定稿**（§2.6）；`linux` 并入 `system` 但保留 section id 作兼容别名，`interop` 保留为「互通」的 id |
| C3 | 样式来源 | `core.theme_css()` 生成 `theme.css`，各 UI **窗口创建时**加载一次；`lds_ui_common.py` 无统一 CSS 入口；DS-017-01 已知跨进程刷新未接 | **单一来源**：`lds/appearance/tokens.py` → `theme.css` 唯一产物 → 所有 UI 经 `lds_ui_common.apply_theme(win)` 挂载，并订阅文件版本变化热更新（§3.4） |

**其余定稿原则**：保留 `xfwm4` / `xfce4-session` / `xfdesktop` / `Thunar` / `Xvnc` / `ProotBackend`；继续 GTK3 + Python + Java，不引入 Qt / Electron / Flutter；不建立第二套 Core，升级现有 `lds/core.py`；目标目录结构（§5.4）是演进目标，不一次性搬迁。

---

## 1. 桌面主界面设计（定稿）

### 1.1 五区布局与层叠

| 层 | 区域 | 归属 | z 序（对应 demo） |
| --- | --- | --- | --- |
| 0 | 壁纸 / 桌面画布 | `lds/desktop/wallpaper.py` + 初期 `xfdesktop` | 0 |
| 1 | 桌面图标（右上网格） | `lds/desktop/icons.py` + 初期 `xfdesktop` | 2 |
| 2 | 应用窗口 | `xfwm4` + X11/EWMH | 12 |
| 3 | Dock（底部居中胶囊） | `runtime/ui/dock.py` | 15 |
| 4 | TopBar（全局菜单栏） | `runtime/ui/menubar.py` | 20 |
| 5 | 系统面板（Launchpad / Overview / 控制中心 / 通知中心） | `runtime/ui/*` | 30/31 |
| 6 | Toast / 浮层菜单 | 统一 `lds_ui_common` | 60 |

**TopBar 三段**（高度 34dp，半透明 + blur 22px）：

- 左：LinuxBox 菜单、当前应用菜单、文件、编辑、窗口、帮助
- 中：当前应用名 / 窗口标题（超长截断）/ 工作区信息
- 右：Linux 连接状态点、网络、音量、蓝牙、电池、控制中心触发、通知、时钟（tabular-nums）

**Dock**（高 72dp，圆角 21dp，胶囊，backdrop-blur 28px）：`[Launchpad] [固定应用…] │ [运行/最小化窗口预览] [废纸篓]`。悬停放大 1.08 / 上移 8px，160ms。

**桌面图标**：右上 2 列网格，图标 42dp、圆角 12dp、文字 11dp，选中态 `#FFFFFF22`。

### 1.2 尺寸与栅格

| 场景 | 基准分辨率 | 关键适配 |
| --- | --- | --- |
| 平板横屏 | 2560×1600 | TopBar 34dp；Dock 72dp；图标网格 82dp 列宽；面板最大宽度 980dp |
| 平板竖屏 | 1600×2560 | 顶栏菜单折叠（≥3 项隐藏）；Dock 64dp；图标 70dp；面板 `calc(100vw - 24px)` |
| 窄屏 / 低 DPI | <700dp | Dock 项 43dp；Launchpad 4 列；设置导航 105dp |
| DPI | `WINIT_X11_SCALE_FACTOR` 与 `lds/layout.py` 三档 | 全部控件按 token 缩放，触控目标不随 DPI 缩小 |

`lds/layout.py` 的 `PRESETS` 三档继续作为布局来源，2.0 只补"方向变化后重新布局"与"多工作区独立桌面配置"，不改运行时生命周期（DS-013-01 未闭环项见 §5.5）。

### 1.3 状态定义（唯一约定）

| 对象 | 状态 | 视觉 | 操作 |
| --- | --- | --- | --- |
| Dock 项 | 固定未运行 | 正常图标 | 点击启动 |
| Dock 项 | 正在运行 | 图标下方 4dp 指示点 | 点击激活 |
| Dock 项 | 当前活动 | 背景高亮 + 指示点 | 点击切换 |
| Dock 项 | 多窗口 | 多窗口标记 | 弹出窗口列表 |
| Dock 项 | 最小化 | 缩略预览 | 点击恢复 |
| 顶栏 | 通知未读 | `通知 (N)` | 展开通知中心 |
| 桌面图标 | 选中 | `#FFFFFF22` + 1dp 边框 | 右键菜单 |

### 1.4 与 demo 的裁定

demo 的**布局、层级、交互节奏**被采纳为定稿参考；以下内容**不得照抄进实现**：emoji 图标、假开关、假窗口内容、静态壁纸渐变、写死的演示数据、`Ctrl+Space` 打开启动台、单页 HTML 状态机。详见 §5.3。

---

## 2. 全部面板 UI 设计（定稿）

统一规则：面板 = `surface`（圆角 18dp、`#20232BEE`、1dp `#FFFFFF1C` 边框、blur 28px、阴影 `0 18px 55px #0008`）；标题 20px/700，副标题 12px `--muted`；关闭按钮 30dp 圆角 9dp；所有面板互斥呈现，Esc 关闭。

### 2.1 Launchpad（启动台）

`min(780dp,94vw) × min(650dp,86vh)`，内边距 25dp。

1. 顶部：标题「启动台」+ 副标题「搜索并打开 Linux 应用」+ 关闭
2. 搜索框：44dp，圆角 12dp，占位「搜索应用、功能或命令…」
3. 分类导航：全部 / 开发工具 / 网络 / 图形设计 / 办公 / 多媒体 / 系统工具 / 游戏
4. 应用网格：`repeat(auto-fill, minmax(105dp,1fr))`，图标 56dp 圆角 16dp，名称 12dp + 分类 10dp
5. 分区：最近使用 / 收藏 / 全部应用
6. 长按应用 → 菜单（打开、固定到 Dock、应用详情、卸载入口）
7. 拖拽应用 → Dock 固定
8. 图标必须取 `.desktop` 真实 `Icon`（`AppRegistry.resolve_icon`），禁止文字方块

**性能硬要求**：跨进程应用索引缓存（`lds/applications/cache.py`），禁止每次打开重新扫描 83 个应用并解码图标；冷启动 ≤3s（现状约 30s，见 §5.5）。

### 2.2 Window Overview（窗口总览）

`min(980dp,96vw) × min(640dp,86vh)`，窗口卡片 `minmax(230dp,1fr)`、高 190dp、圆角 15dp。

- 卡片：窗口标题栏（3 个 7dp 圆点）、应用图标、窗口标题、内容摘要
- 点击切换 / 关闭按钮 / 工作区缩略图条 / 触控滑动
- 第二版才引入 X Composite 缩略图；第一版用应用图标 + 窗口信息卡片（避免 Xvnc 下不稳定截图）

### 2.3 Control Center（控制中心，右侧滑出）

`min(370dp, calc(100vw - 24px))`，`top:43dp; right:12dp`，内边距 17dp。

- 快捷开关 2×2 网格：Wi-Fi / 蓝牙 / 飞行模式 / 夜间模式（每项 13dp 内边距、圆角 13dp、active 态 `#F8882530` + `#F8882570` 边框）
- 亮度 / 音量滑块，`accent-color: var(--accent)`，实时数值
- 底部「打开系统设置」入口
- 从右侧滑出（120~220ms），点击状态图标可展开对应分区

**每个可见开关必须有真实执行路径或明确标注「不可用」**，禁止只切 CSS 类（demo 的 `toggle active` 是原型行为）。

### 2.4 Notification Center（通知中心，右侧滑出）

- 从屏幕右侧滑出，不是全屏独立应用
- 卡片：来源图标、来源名、时间、级别色标（ok/warn/error）、正文、动作按钮
- 分组：Linux 通知 / Android 宿主通知；未读圆点；单条删除 / 全部已读 / 全部清除
- 通知设置（保留策略、是否显示徽标）与 `lds/notifications.py` 的 `notifications.json` 模型对接
- 动作执行只走 `Core.run_notification_action(nid)`，UI 不执行 shell

### 2.5 File Manager（文件管理器）

窗口 `min(780dp,86vw) × min(500dp,72vh)`，圆角 17dp；标题栏 43dp 含三色窗口按钮；左侧栏 170dp（主文件夹/最近/收藏/文档/下载/图片/视频/其他位置）；顶部路径栏 + 搜索；图标视图 / 列表视图；多标签页；复制/移动/重命名/删除/拖放/压缩解压；宿主文件互通与传输进度。

**第一阶段继续使用 Thunar 作为文件操作后端**，LinuxBox 负责入口、视觉与宿主互通入口，不重写文件操作语义。

### 2.6 系统设置（10 类，每类独立内容区）

| id | 显示名 | 主要内容 | 现状 |
| --- | --- | --- | --- |
| `appearance` | 外观 | 深/浅/高对比、强调色、壁纸、字体、动画 | 已有，需补壁纸与字体 |
| `dock` | Dock | 位置、大小、自动隐藏、图标放大、运行指示 | 已有 |
| `desktop` | 桌面 | 图标、排列方式、显示方式、右键菜单 | 已有（部分只读） |
| `display` | 显示 | 分辨率、DPI、旋转、缩放 | 已有（只读） |
| `network` | 网络 | Linux 网络、宿主网络状态 | **新增** |
| `sound` | 声音 | 音量、输出设备 | **新增** |
| `input` | 输入 | 键盘、触控、快捷键、手势 | 已有 |
| `system` | 系统 | 发行版、存储、资源占用、诊断 | 已有 `system` + `linux` 合并 |
| `interop` | 互通 | 剪贴板、文件、Android 通知 | 已有（`interop`） |
| `about` | 关于 | 版本、诊断、壳层状态 | 已有 |

外观页示例定稿（每项必须有真实效果）：

```
外观
外观模式      ● 深色   ○ 浅色   ○ 高对比
强调色        ● 橙色   ○ 蓝色   ○ 紫色   ○ 绿色   ○ 自定义
桌面壁纸      [预览]  更换壁纸
Dock 图标大小 ━━━━━━━●━━  自动隐藏 [开关]
字体          系统字体 / 字体大小
```

`lds/controlcenter.py` 的 `SECTIONS` / `WRITABLE` 模型保留；**新增可写项必须同时提供执行适配**（`apply_xfce()` 目前返回 deferred，是 C 阶段要闭环的重点）。

### 2.7 弹窗、菜单与上下文菜单

统一 `lds_ui_common` 提供 `popup_menu` / `toast` / `dialog`：圆角 12~18dp、`#20232B` 背景、1dp 边框、160ms 淡入、点击外部关闭、Esc 关闭。

桌面右键菜单定稿：

```
刷新桌面
──────────────
新建文件夹 / 新建文本文档
──────────────
排列方式 >  名称 / 类型 / 修改日期 / 手动排列
显示方式 >  小图标 / 中图标 / 大图标
──────────────
更换壁纸 / 显示桌面设置
```

---

## 3. 统一视觉规范（Design Token 定稿）

### 3.1 Token 表（唯一取值，不再用范围）

| Token | 值 | 说明 |
| --- | --- | --- |
| `--bg` | `#101116` | 主背景 |
| `--panel` | `#20232B` | 面板背景（半透明时 `#20232BEE` 或 `rgba(32,35,43,.94)`） |
| `--panel2` | `#292D37` | 次级背景 / 卡片 |
| `--line` | `rgba(255,255,255,.10)` ≈ `#2A3140` | 分隔线 / 边框 |
| `--text` | `#F5F6F8` | 主文字 |
| `--muted` | `#A4A9B4` | 次级文字 |
| `--accent` | `#F88825` | LinuxBox 橙 |
| `--ok` | `#35B779` | 成功 |
| `--warn` | `#E5A23A` | 警告 |
| `--error` | `#E65D62` | 错误 |
| `--radius-panel` | `18dp` | 面板圆角（范围 14~20 定稿值） |
| `--radius-btn` | `10dp` | 按钮圆角（范围 8~12 定稿值） |
| `--radius-dock` | `21dp` | Dock 胶囊 |
| `--dur` | `160ms` | 动画（范围 120~220 定稿值） |
| `--touch` | `48dp` | 最小触控目标（范围 44~48 定稿值） |
| `--font` | `Noto Sans CJK SC` / 系统 Sans | 默认字体 |
| `--shadow` | `0 18px 55px #0008` | 面板阴影 |

### 3.2 三套主题

沿用 `lds/theme.py` 的 `dark` / `light` / `contrast` 三 preset 与 `accent` 覆盖机制，但**把数值对齐 §3.1**：

| preset | bg | panel | card | text | dim | accent |
| --- | --- | --- | --- | --- | --- | --- |
| dark | `#101116` | `#20232B` | `#292D37` | `#F5F6F8` | `#A4A9B4` | `#F88825` |
| light | `#F2F4F8` | `#FFFFFF` | `#FFFFFF` | `#1B2030` | `#5D6675` | `#E2700F` |
| contrast | `#000000` | `#0A0A0A` | `#111827` | `#FFFFFF` | `#D6DEEA` | `#FFB020` |

`ok/warn/error` 在每套主题内保持可辨识度（light 需加深、contrast 需提亮），由 `tokens.py` 统一给出，不由 UI 各自决定。

### 3.3 字体、图标、间距、动画、触控

1. 所有界面只用 §3.1 一套 Token，禁止任何 Python 文件自带 CSS 常量。
2. 图标统一风格：优先 `.desktop` 真实 Icon，缺失时 `application-x-executable`，禁止 emoji 作为正式 UI 图标。
3. 间距阶梯 `4/8/12/16/24dp`；圆角阶梯 `10/13/18/21dp`。
4. 动画统一 `160ms` 缓动，仅位移/透明度/背景色，不做布局抖动动画。
5. 触控优先：所有可点击元素 ≥48dp；长按 500ms 触发上下文菜单；拖动阈值 8dp。
6. `theme.css` 不改 XFCE `xfconf`、不替换系统 GTK 主题（沿用 DS-017 边界）；对 XFCE 窗口的视觉覆盖列为 C/D 阶段渐进目标。

### 3.4 单一来源与热更新

```
lds/appearance/tokens.py   （唯一 Token 来源，导出 dict + GTK CSS 生成）
        ↓
lds/theme.py  ThemeManager （读配置 + accent 覆盖，原子写 theme.css）
        ↓
<conf_dir>/theme.css        （唯一 CSS 产物，带版本号注释）
        ↓
lds_ui_common.apply_theme(win)  （所有 UI 唯一挂载入口）
        ↓
文件 mtime/version 监听 → 重新挂载 Gtk.CssProvider（解决 DS-017-01）
```

`Core.theme_css()` 继续作为 UI 取 CSS 路径的唯一接口；`THEME_CHANGED` 仍在本进程 EventBus 发布，但**跨进程刷新一律靠 theme.css 文件监听**，不依赖 EventBus。

---

## 4. 交互流程设计

### 4.1 输入矩阵

| 输入 | 触发 | 目标 |
| --- | --- | --- |
| 单击 | Dock 图标、桌面图标、应用卡片 | 启动 / 激活 / 切换 |
| 长按（500ms） | Dock 项、Launchpad 应用 | 应用名称 + 窗口菜单 / 应用菜单 |
| 拖动（8dp 阈值） | Dock 排序、Launchpad→Dock、Dock→拖出、图标排列、窗口→工作区 | 布局变更 |
| 右键 | 桌面画布、图标、Dock | 上下文菜单（§2.7） |
| 三指手势 | 上滑 Overview、左右滑工作区、捏合 Launchpad | 由 Java 写 action 通道 |
| 键盘 | `Super+n` 通知中心、`Super+Space`/`Super` Launchpad、`Super+comma` 设置、Esc 关闭面板 | `ShortcutManager.handle_key()` |
| 状态图标点击 | 顶栏右侧 | 展开对应控制中心分区 / 通知中心 |

### 4.2 六条必须闭环的调用链

```
① Dock 点击 VS Code
Dock UI → Core.launch("lb-code") → ApplicationLauncher → AppRegistry.get()
        → CommandAdapter.spawn(argv, shell=False) → X11 WindowTracker 检测新窗口
        → DockManager 更新运行状态 → Dock UI 更新指示点

② Launchpad 搜索并打开
UI 输入 → Core.app_search(q)（新增）→ AppRegistry.search() + 缓存索引
        → 点击 → 同 ①

③ 外观切换主题
ControlCenter UI → Core.set_theme_preset("light") → ThemeManager 原子写 theme.css
        → THEME_CHANGED（本进程）→ theme.css version 变化
        → 所有 UI apply_theme 重新挂载 → 已打开窗口同步变色

④ 通知动作
NotificationCenter UI → Core.run_notification_action(nid)
        → ShortcutManager.ACTIONS 白名单校验 → Core.open_ui/launch → NOTIFICATIONS_CHANGED

⑤ 剪贴板双向
Android ClipBridge.send → ~/.clipboard/in.txt + in.sig
        → HostBridge.read_clipboard()（r1 已统一路径）→ Core.clipboard_read()
反向：UI → Core.clipboard_write(text) → 结构化结果（android_ok / x_clipboard_ok）
        → req/clipboard[.payload] → DesktopActivity 设置 Android 剪贴板

⑥ 窗口切换
Overview UI → Core.window_activate(wid)（新增）→ Integration/X11 EWMH
        → xfwm4 激活 → WindowTracker 同步 → 顶栏当前应用/标题更新
```

**协议约束**：所有 UI 只允许「展示 Core 数据 / 接收交互 / 调 Core 公开接口」；命令执行唯一入口是 `CommandAdapter`（`run()` 白名单只读、`spawn()` 只接 argv 且 `shell=False`）；UI 禁止自己改系统配置、管理应用列表、维护窗口状态、创建第二套配置文件、启动重复系统服务。

### 4.3 消费、去重、失败反馈

- 动作通道 `<conf_dir>/action` 由 `Core.action_tick()` 单消费者读取，写入方必须带 seq 并去重。
- HostBridge 请求需请求 ID + ACK + 超时 + 失败反馈（DS-016-03 未闭环）。
- 任何操作 3s 内无结果必须给出 Toast/日志，不允许静默成功或只切 CSS 类。

---

## 5. 现有代码映射（1.35.0-r1 → 2.0）

### 5.1 现状接口清单（核验结果）

| 层 | 文件 | 关键接口 |
| --- | --- | --- |
| Core | `lds/core.py` | `initialize` / `open_ui` / `launch` / `dock_state` / `theme_css` / `set_theme_preset` / `notify` / `notification_tick` / `clipboard_*` / `host_status` / `linux_status` / `diagnostics` / `supervisor_diagnostics` |
| Core | `lds/core.py` | `UI_SCRIPTS` = launchpad / overview / controlcenter / notifications；`UI_EVENTS` 对应 4 个 EventBus 事件 |
| Config | `lds/config.py` | `MODULES` 8 个、`DEFAULTS`、`SCHEMA_VERSION`、跨进程 `flock`、`_deep_merge`（r1 新增）、`_cross_process_lock`（r1 新增） |
| 事件 | `lds/eventbus.py` | 事件名常量 + `publish(name, **payload)` |
| 应用 | `lds/appregistry.py` | `scan/refresh/apps/search/by_category/by_wm_class/default_pinned/resolve_icon/signature`；`ICON_CACHE_MAX=512`、`_index_signature()`（**进程内**缓存） |
| 启动 | `lds/launcher.py` | `ApplicationLauncher` |
| 窗口 | `lds/windowtracker.py`、`lds/workspaces.py` | EWMH 轮询、工作区模型 |
| Dock | `lds/dockmanager.py` | 状态核心（保留） |
| 布局 | `lds/layout.py` | `PRESETS` 三档、`params()`、`tick()` |
| 设置 | `lds/controlcenter.py` | `SECTIONS` 9 类、`WRITABLE` 10 项、`sections/items/info/set/apply_xfce/diagnostics` |
| 主题 | `lds/theme.py` | `PRESETS` 3 套、`PRESET_LABELS`、`theme.css` 原子生成 |
| 通知 | `lds/notifications.py` | `post/dismiss/mark_read/tick` + `flock` + 原子写（r1 起 tick 走统一锁） |
| 插件 | `lds/plugins.py` | 声明式 JSON 清单、能力白名单、内容签名（r1） |
| 监控 | `lds/supervisor.py` | 只重启 `dock.py` / `menubar.py`，`supervisor.json` 诊断 |
| 集成 | `lds/integration/*` | `linuxcmd / x11 / hostbridge(v2) / distro / xfce` |
| UI | `runtime/*.py` | `dock.py`、`menubar.py`、`launchpad.py`、`overview.py`、`controlcenter.py`、`notifications.py`、`files.py`、`store.py`、`lds_ui_common.py` |
| 部署 | `Config.java` | `DESKTOP_SHELL_ASSETS` 24 个 lds .py、`DESKTOP_SHELL_UI_ASSETS` 5 个 UI .py |
| 宿主 | `DesktopActivity.java` / `StatusBridge.java` / `ClipBridge.java` | VNC 显示、输入、状态文件、剪贴板桥 |

### 5.2 设计功能 → 文件 / 接口 → 改动点 → 任务编号

| 设计功能 | 现有依托 | 2.0 改动点 | 任务 |
| --- | --- | --- | --- |
| 统一 Token | `lds/theme.py` PRESETS | 新增 `lds/appearance/tokens.py`，三 preset 对齐 §3.1，`theme.css` 带版本 | LDS-201 |
| 统一 CSS/字体/图标/控件 | `lds_ui_common.py`、`core.theme_css()` | `apply_theme(win)`、`popup_menu/toast/dialog`，移除各 UI 自带 CSS | LDS-202 |
| TopBar 三段 + 应用菜单 | `runtime/menubar.py` | 重构；新增 `lds/menumodel.py`、`lds/appmenu.py`、`lds/status.py` 扩展 | LDS-203 |
| Dock 状态/拖拽/多窗口 | `lds/dockmanager.py`、`runtime/dock.py` | 重构 UI；新增 `lds/dock/layout.py`、`interaction.py` | LDS-204 / 216 / 230 |
| Launchpad 搜索/分类/缓存 | `lds/appregistry.py`、`runtime/launchpad.py` | 重构 UI；新增 `lds/applications/cache.py`、`categories.py`；冷启动 ≤3s | LDS-205 / 238 |
| ControlCenter 10 分类 | `lds/controlcenter.py`、`runtime/controlcenter.py` | 新增 `network`/`sound` section；每可写项真实执行；独立内容区 | LDS-206 / 221~224 |
| NotificationCenter 滑出/分组 | `lds/notifications.py`、`runtime/notifications.py` | 重构为右侧滑出；分组、来源图标、保留策略 | LDS-207 / 231 |
| 统一弹窗/上下文菜单 | `lds_ui_common.py` | `popup_menu` 与桌面右键菜单（§2.7） | LDS-208 / 213 |
| 三套主题 | `lds/theme.py` | 对齐 Token、热更新、高对比可辨识度 | LDS-209 / 228 |
| 平板触控与响应式 | `lds/layout.py` | 三分辨率 + DPI 适配，触控 ≥48dp | LDS-210 |
| 桌面画布/图标/壁纸 | `xfdesktop`、`lds/layout.py`、`lds/config.py` | 新增 `lds/desktop/{manager,icons,wallpaper}.py`、`runtime/ui/desktop.py` | LDS-211 / 212 |
| Overview 缩略图/工作区 | `lds/windowtracker.py`、`workspaces.py`、`runtime/overview.py` | 窗口卡片→预览、工作区条、拖动 | LDS-214 / 215 / 217 |
| 全局快捷键/手势接入 | `lds/shortcuts.py`、`lds/integration/hostbridge.py`、`DesktopActivity.java` | 生产接线：`handle_key/handle_gesture` + action 通道 | LDS-220 / 229 |
| 文件管理器视觉 | `runtime/files.py`、Thunar | 侧栏/路径栏/多标签/宿主互通入口 | LDS-225 / 226 |
| 剪贴板双向同步 | `hostbridge.py`（v2，r1 已修路径）、`ClipBridge.java` | 请求 ID/ACK/超时（DS-016-03） | LDS-227 |
| 跨进程状态同步 | `Core` 各进程独立实例 | 统一状态快照 + 变更订阅 | LDS-237 |
| UI 生命周期 / Supervisor | `core.open_ui()`、`lds/supervisor.py` | 组件健康状态与恢复策略 | LDS-239 / 240 |
| 配置迁移与恢复 | `lds/config.py` | schema 迁移、损坏备份、三发行版 | LDS-241 / 244 |
| 动画与小组件/插件 API | `lds/plugins.py` | 动画 160ms 统一；声明式插件 API 扩展 | LDS-234 / 235 / 236 |

### 5.3 demo 与真实实现的差异清单（禁止照抄）

| demo 行为 | 实现必须替换成 |
| --- | --- |
| emoji 图标（🚀🌐📁…） | `.desktop` 真实 `Icon`，`resolve_icon()` + `load_pixbuf()` |
| `toggle('active')` 假开关 | `ControlCenter.set()` → 真实执行 + 失败反馈 |
| 静态渐变壁纸 | `lds/desktop/wallpaper.py` 管理，可更换 |
| 假窗口内容 / `openWindows` Set | `xfwm4` + `WindowTracker` + EWMH |
| `Ctrl+Space` 打开启动台 | `ShortcutManager` 绑定（现行 `Super+n` 等） |
| 单页 HTML 状态机 | 多进程 GTK3，UI 只调 Core 接口 |
| 写死的电池/网络/时间演示数据 | `StatusBridge` / `HostBridge` / `lds/status.py` 真实状态 |
| 设置页「原型说明」段落 | 真实可用设置或明确「不可用」标注 |

### 5.4 部署清单与目录演进

**目标结构**（GPT 方案 §4.2）是逻辑目标，不一次性搬迁。原因：`Config.java` 两个资产清单、`startdock.sh`、`lds/selftest.py`、各 UI 的 `import lds.*` 全部依赖当前平铺路径；一次性移动会让 `DESKTOP_SHELL_ASSETS` 与真机部署集体失效。

演进方式：
1. 阶段 A 保持 `lds/*.py` 平铺，新模块先落在现有包下（如 `lds/tokens.py`），通过 `lds/appearance/__init__.py` 做兼容导出。
2. 每个新增文件**必须同步** `Config.java` 的 `DESKTOP_SHELL_ASSETS` / `DESKTOP_SHELL_UI_ASSETS`，并跑 `lds/selftest` 的资产完整性检查，否则真机不生效。
3. 分阶段搬迁时保留旧路径 shim，直到所有 import 与部署清单切换完成。

### 5.5 继承的未闭环项（来自 `docs/1.35.0/REVIEW-FIX-r1.md`）

以下不作为"设计新功能"，而是 2.0 必须偿还的技术债，已在 §5.2 映射到具体 LDS 编号：

- DS-016-03 请求通道无 ACK / 超时 / 请求 ID → LDS-227
- DS-016-04 Android 授权导入（SAF）未完成 → LDS-226
- DS-014-01 快捷键与手势未接生产输入事件 → LDS-220 / 229
- DS-013-01 转屏仍重启 Linux 会话 → LDS-210（明确列为未完成验收项，不宣称已实现）
- DS-017-01 主题 CSS 更新后现有窗口不刷新 → §3.4 热更新 / LDS-201
- Launchpad 冷启动约 30s（目标 ≤3s）→ LDS-238
- Supervisor 只监控 Dock / 顶栏 → LDS-240
- 三发行版（Ubuntu / Mint / CachyOS）未分别进桌面验证 → LDS-244
- 四节点崩溃注入验证（INS-001 事务）未做 → 仍属 1.35.x 稳定性收尾，重装入口保持谨慎

---

## 6. 本地模型实施任务书

### 6.1 阶段 A：LDS-201~210 逐任务定义

每个任务的固定四段：**目标 / 文件范围 / 接口 / 验收 / 禁止事项**。开工前先读现有代码并提交"现状分析 + 改动计划"，再给完整布局与交互设计，最后才编码。

**LDS-201 建立统一 Design Token**
- 目标：C1 裁决落地，三套主题数值对齐 §3.1。
- 文件：`lds/tokens.py`（新，后续兼容导出到 `lds/appearance/tokens.py`）、`lds/theme.py`、`Config.java`（资产清单）、`lds/selftest.py`。
- 接口：`tokens.css_dict(preset, accent=None)`、`ThemeManager` 保持 `theme_css()` / `set_theme_preset()` 签名不变。
- 验收：`theme.css` 含版本注释；dark/light/contrast 各生成一次且与 Token 表逐值一致；本地自检 + 真机自检无回归；控制中心切换主题后 CSS 立即变化。
- 禁止：不改 XFCE `xfconf`；不在 UI 文件里写颜色常量。

**LDS-202 统一 GTK CSS、字体、图标和控件**
- 目标：C3 裁决落地，`apply_theme` 成为唯一挂载入口。
- 文件：`runtime/lds_ui_common.py`、5 个 UI 脚本、`runtime/dock.py`、`runtime/menubar.py`。
- 接口：`apply_theme(win)`、`popup_menu(...)`、`toast(...)`、`dialog(...)`；`Core.theme_css()` 不变。
- 验收：所有 UI 只调 `apply_theme`；`grep` 检查 UI 中无硬编码颜色；三分辨率截图。
- 禁止：不引入第二套 CSS 产物；不新增 UI 进程。

**LDS-203 重构 TopBar**
- 目标：三段式菜单（§1.1），当前应用/标题/通知数实时更新。
- 文件：`runtime/menubar.py`、`lds/menumodel.py`（新）、`lds/appmenu.py`（新）、`lds/status.py`、`lds/core.py`。
- 接口：`MenuModel.current(app_id, title)`、`Core.status()` 已有可复用。
- 验收：切换应用时菜单与标题变化；窗口标题超长截断；通知数从 `Core.notification_unread()` 实时刷新；触控目标 ≥48dp。
- 禁止：不假装能抽取 GTK/Qt 应用原生菜单到顶栏；不改 `xfce4-panel`。

**LDS-204 重构 Dock**
- 目标：§1.3 五态 + §1.1 胶囊视觉 + 悬停放大。
- 文件：`runtime/dock.py`、`lds/dockmanager.py`（状态核心保留）、`lds/dock/layout.py`（新，先平铺 shim）。
- 接口：`Core.dock_state()` 不变。
- 验收：五态在真机可区分；点击启动/激活/切换走 `Core.launch()`；无双 Dock；Supervisor 仍能只重启 Dock。
- 禁止：不改 `CommandAdapter` 边界；不自己执行 shell。

**LDS-205 重构 Launchpad**
- 目标：§2.1 全功能 + 真实图标。
- 文件：`runtime/launchpad.py`、`lds/appregistry.py`、`lds/applications/categories.py`（新）。
- 接口：`AppRegistry.search()` / `by_category()` / `resolve_icon()` 已有；新增分类映射。
- 验收：83 个应用真实图标；搜索/分类/最近/收藏可用；无文字方块图标。
- 禁止：不阻塞 UI 线程同步扫描；不改 `.desktop` 源目录。

**LDS-206 重构 ControlCenter**
- 目标：C2 裁决落地，10 分类独立内容区（§2.6）。
- 文件：`lds/controlcenter.py`、`runtime/controlcenter.py`、`lds/status.py`。
- 接口：`sections()/items()/info()/set()` 保持；新增 section 需同步 `WRITABLE` 与自检断言。
- 验收：10 分类均可打开；每个可写项有真实效果或明确不可用标注；`apply_xfce` 不谎称成功。
- 禁止：不把只读信息页伪装成可操作开关；不直接改 `xfconf`（走 XfceAdapter）。

**LDS-207 重构 NotificationCenter**
- 目标：§2.4 右侧滑出、分组、来源图标、级别、动作。
- 文件：`runtime/notifications.py`、`lds/notifications.py`（模型保留）。
- 接口：`Core.run_notification_action()`、`CORE.notification_tick()` 已有。
- 验收：Linux / 宿主通知分组；单条删除/全部已读/全部清除；动作走白名单。
- 禁止：UI 不执行 shell；不新建通知存储文件。

**LDS-208 统一弹窗、菜单、上下文菜单**
- 目标：§2.7 统一组件。
- 文件：`lds_ui_common.py`、`runtime/files.py`、`runtime/dock.py`。
- 验收：桌面右键菜单 7 组齐全；Esc/点击外部关闭；160ms 动画。
- 禁止：各 UI 不自建菜单样式。

**LDS-209 深色、浅色、高对比三套主题**
- 目标：§3.2 三套在全部 8 个界面一致。
- 文件：`lds/theme.py`、`lds/tokens.py`、全部 UI。
- 验收：三套主题 × 8 界面截图；高对比下文字/边框可辨识；`accent` 覆盖生效。
- 禁止：不改系统 GTK 主题。

**LDS-210 平板触控尺寸与响应式适配**
- 目标：§1.2 三分辨率 + DPI，触控 ≥48dp。
- 文件：`lds/layout.py`、全部 UI。
- 验收：2560×1600 / 1600×2560 / 低 DPI 三套截图；方向变化后重新布局。
- 禁止：**不宣称 DS-013-01 已解决**，转屏仍重启 Linux 会话须明确标记为未完成验收项；不改 `RuntimeManager` 生命周期。

### 6.2 阶段 B~E 纲要

- **B（LDS-211~220）**：Desktop Workspace、桌面图标、右键菜单、Overview、窗口缩略图、Dock 多窗口、工作区、窗口拖动分屏、最小化恢复、全局快捷键。验收：不打开 XFCE 原生应用菜单即可完成启动/切换/工作区/基本窗口管理。
- **C（LDS-221~228）**：新版 ControlCenter、显示 DPI、网络、声音、文件管理器视觉、Android 文件互通、剪贴板双向、壁纸外观。验收：所有可见设置真实生效且有失败反馈。
- **D（LDS-229~236）**：手势、Dock 自动隐藏与拖拽、动态通知、桌面搜索、最近使用/文件搜索、小组件框架、插件扩展 API、动画过渡。
- **E（LDS-237~244）**：Core 跨进程状态同步、应用索引缓存、UI 统一生命周期、Supervisor 组件监控、配置迁移恢复、空闲资源优化、长稳测试、三发行版适配。

### 6.3 版本规划（不塞进 1.35.0）

| 版本 | 目标 | 主要交付 |
| --- | --- | --- |
| 1.35.x | 稳定性收尾 | Runtime、安装恢复、HostBridge（当前 r1 已修 P0/P1） |
| 1.36.0 | Desktop Visual 1.0 | 阶段 A：统一视觉、顶栏、Dock、启动台 |
| 1.37.0 | Desktop Experience 1.0 | 阶段 B：Overview、桌面、工作区、文件体验 |
| 1.38.0 | Desktop System 1.0 | 阶段 C：控制中心、通知、宿主互通 |
| 1.39.0 | Desktop Polish | 阶段 D+E：手势、动画、性能、插件 |
| 2.0.0 | LinuxBox Desktop 2.0 | 完整自研桌面壳层正式版 |

### 6.4 开发纪律（落地为可执行检查项）

1. 每次只实现一个 LDS 任务，独立提交与回归。
2. 开工前先读现有代码，提交现状分析 + 改动计划。
3. 先提供新界面完整布局与交互设计，再进入编码。
4. 复用 `lds/core.py` / `config.py` / `eventbus.py`，不建第二套 Core。
5. 每个界面提供真实运行截图，不能只给自检 PASS（截图存 `docs/2.0/screens/<LDS-xxx>/`）。
6. 所有界面在 2560×1600、1600×2560 与不同 DPI 下验证。
7. Ubuntu / Mint / CachyOS 至少完成资源与功能兼容测试。
8. 任何视觉设置必须真实生效，不能只改 JSON。
9. 不破坏现有 Proot / XFCE / RuntimeManager 生命周期；**红线：不关闭 `xfwm4`、`xfce4-session`、Thunar**。
10. 每个任务有独立回归测试与失败恢复方式；新增文件同步 `Config.java` 资产清单并跑 `lds/selftest`。

### 6.5 回归基线

- `PYTHONPATH=... python3 -m lds.selftest`：现状本地 298 PASS / 0 FAIL，真机 298（真实探测 318）/ 0 FAIL，任何任务结束不得低于此。
- `python -m compileall`、`bash -n startdock.sh`、`git diff --check`、`build.ps1 -Offline -Release` 全通过。
- 真机链：`adb install -r` → `MainActivity` → 进桌面 → `health.txt` 三层正常 → `shell-selftest.txt` → 截图。
- 心跳、`supervisor.json`、无重复桌面组件为固定观察项。

---

## 附录 A：给 GPT 复审的要点

1. 三项裁决（C1/C2/C3）是否与方案一致，Token 单一取值是否合理。
2. §5.2 映射是否遗漏现有关键接口；新模块命名与 `Config.java` 清单演进是否安全。
3. §6.1 每个任务的验收是否可证伪、禁止事项是否覆盖红线。
4. §5.3 是否足以防止把 demo 的假交互当成实现。
5. §5.5 技术债是否全部映射到 LDS 编号，1.35.x 与 1.36.0 边界是否清晰。

## 附录 B：原型与文档

- `docs/2.0/desktop-shell-2.0-concept.html`：交互式概念原型（30 KB，桌面/顶栏/Dock/Launchpad/Overview/控制中心/通知中心/文件管理器/系统设置/终端/浏览器/软件中心），仅用于视觉与交互节奏定稿，**不参与构建、不入库 assets**。
- `docs/1.35.0/`：DS-001~018 与 RT/INS 系列实现记录、`REVIEW-FIX-r1.md` 审查修复记录。
- `docs/2.0/DESIGN-BASELINE.md`：本文件，2.0 唯一设计依据。
