# ST-004 · 三套发行版差异表（1.33.7 现状）

来源：`OsFlavor.java`、`Config.java`、`Installer.java`（`DESKTOP_SCRIPT` / `MINT_DESKTOP_SCRIPT` / `CACHY_DESKTOP_SCRIPT` / `START_DESKTOP_SH` / `REFRESH_ICONS_SH`）、真机 `docs/1.34.0/probe-baseline.sh` 采集结果。

## 1. 基础定义（OsFlavor）

| 项 | ubuntu | mint | cachy |
| --- | --- | --- | --- |
| id | `ubuntu` | `mint` | `cachy` |
| 显示名 | Ubuntu 26.04 LTS | Linux Mint 22 · Wilma | CachyOS · Arch 系 |
| 基座归档 | `ubuntu-base-26.04.1-base-arm64.tar.gz`（内置 asset） | `ubuntu-base-24.04.5-base-arm64.tar.gz`（内置 asset） | `ArchLinuxARM-aarch64-latest.tar.gz`（联网/导入） |
| 基底版本 | Ubuntu 26.04.1 LTS（resolute） | Ubuntu 24.04.5 LTS（noble，Mint 视觉） | Arch Linux ARM |
| 包管理器 | apt | apt | pacman |
| 镜像（优先序） | 阿里云 → 南大 → 清华 | 阿里云 → 南大 → 清华 | 清华 TUNA → 中科大 USTC → 阿里云（sjtug 已停用） |
| 强调色 | `#F88825` 橙 | `#87CF3E` 绿 | `#22D3EE` 青蓝 |
| 壁纸 asset | wallpaper(.jpg/-p.jpg) | wallpaper-mint(.jpg/-p.jpg) | wallpaper-cachy(.jpg/-p.jpg) |
| rootfs 目录 | `files/linux/sys/ubuntu` | `files/linux/sys/mint` | `files/linux/sys/cachy` |

## 2. 安装期差异（Installer.install + setup-desktop.sh）

| 环节 | ubuntu | mint | cachy |
| --- | --- | --- | --- |
| 图像栈 | 额外替换 glycin → gdk-pixbuf 2.42（`applyClassicPixbuf`） | 无 | 无 |
| configure() | apt 源 → 阿里云/南大/清华 + hosts + resolv.conf | 同左（noble） | pacman.conf 去沙箱（DisableSandbox 三档）+ mirrorlist 清华/中科大/阿里云 + hosts + resolv.conf |
| 装系统后处理 | 删 mkinitcpio 钩子（仅 cachy 相关） | — | 删 `usr/share/libalpm/hooks/*mkinitcpio*.hook` |
| 自检 | `echo LINUXBOX_OK; uname -m; cat /etc/os-release` 依次试 3 组 proot 选项 | 同 | 同 |
| setup-desktop 核心 | apt-get update + `xfce4 xfce4-session xfce4-terminal tigervnc-standalone-server tigervnc-common dbus-x11 thunar thunar-volman gvfs gvfs-backends xdg-utils shared-mime-info desktop-file-utils xfonts-base x11-xserver-utils xterm locales fonts-wqy-microhei fonts-wqy-zenhei fontconfig language-pack-zh-hans* fonts-noto-cjk curl wget ca-certificates iputils-ping synaptic python3-gi gir1.2-gtk-3.0 libx11-6` | 同上 + `mint-y-icons mint-themes mint-artwork mint-x-icons`（有就装） | `pacman -Syu --ignore linux-aarch64,linux-firmware` 后 `pacman -S xfce4 xfce4-goodies thunar thunar-volman gvfs xdg-utils shared-mime-info desktop-file-utils tigervnc xterm dbus noto-fonts-cjk ttf-dejavu xorg-xrdb xorg-xsetroot xorg-xrandr glib2 gtk3 adwaita-icon-theme hicolor-icon-theme` |
| 文件缺失自愈 | dpkg 认为已装但 `/usr/bin/vncserver` 或 `/usr/bin/Xvnc` 不存在 → `apt-get install --reinstall tigervnc-standalone-server tigervnc-common`；XFCE 同理 | 同左 | 仅检查 VNC：缺则 `pacman -S --noconfirm tigervnc`；无 XFCE 文件缺失自愈 |
| 完整版追加包 | `Config.FULL_APT_PKGS`（epiphany-browser、libreoffice-*、gimp、inkscape、vlc、audacity、evince、file-roller、xfce4-screenshooter、galculator、python3-pip、fcitx5…） | 同 ubuntu | `Config.FULL_ARCH_PKGS`（chromium、epiphany、libreoffice-fresh、gimp、inkscape、vlc、audacity、evince、file-roller、xfce4-screenshooter、galculator、python-pip、fcitx5…） |
| 完整版失败回退 | 整包失败 → 逐个 `apt-get install`（每个重试 2 次） | 同 | 先 `pacman -Sw` 预下载（最多 3 次、清 `.part`）→ 整包 `pacman -S` → 逐个重试 3 次，第 2/3 次加 `--overwrite '*'` |
| 中断残渣处理 | 无专门处理（靠 `--reinstall`） | 无专门处理 | 装桌面开头：无 pacman 进程时清 `/var/lib/pacman/db.lck`；清 `/var/cache/pacman/pkg/*.part`；注释 sjtug 源 |
| 中文环境 | `locale-gen zh_CN.UTF-8` + `/etc/default/locale` + `settings.ini`（Adwaita + WenQuanYi） | 同 ubuntu，`settings.ini` 用 Mint-Y-Aqua / Mint-Y / Noto Sans CJK | `locale-gen zh_CN.UTF-8` + `/etc/locale.conf` + `settings.ini`（Adwaita-dark / Noto Sans CJK） |
| 完成标记 | `echo DESKTOP_OK` | 同 | 同 |

## 3. 运行期差异（start-desktop.sh / ensureAppLayer / 启动自愈）

| 项 | ubuntu | mint | cachy |
| --- | --- | --- | --- |
| `ensureAppLayer` 写 snap 兼容层 | 是 | 是 | 否 |
| 主题校正 | glycin→gdk-pixbuf 2.42 每次进桌面自愈 | 否 | 否 |
| 主题检测 | `Yaru` 主题存在则用 Yaru / Yaru-dark，Mint-Y-Aqua 覆盖，最后 macOS 窗口主题 `LinuxBox-mac` 统一 | 同 | 同（无 Yaru → Adwaita:dark） |
| VNC 启动 | `vncserver :1 …` 优先；失败/无 Xtigervnc → 直接 `Xvnc :1 … -rfbport 5901 -localhost=1 -SecurityTypes None` + `DISPLAY=:1 sh xstartup` | 同 | 同（实测多走 Xvnc 直启） |
| 缺 `python3-gi` 补装 | `apt-get install python3-gi gir1.2-gtk-3.0 gir1.2-gdkpixbuf-2.0` | 同 | `pacman -S python-gobject` |
| 缺 `xdg-utils` 补装 | apt | apt | pacman |
| 缺 `xclip` 补装 | apt | apt | pacman |
| 缺 `pulseaudio` 补装 | apt `pulseaudio pulseaudio-utils` | 同 | `pacman -S pulseaudio` |
| 桌面脚本 3 份 | `DESKTOP_SCRIPT` | `MINT_DESKTOP_SCRIPT`（与 ubuntu 仅 Mint 视觉/主题两处差别） | `CACHY_DESKTOP_SCRIPT` |
| `start-desktop.sh` | **三套共用同一份**（START_DESKTOP_SH），内部用 `command -v apt-get / pacman` 分支 | 同 | 同 |
| 实测软件状态 | falkon、blender、无 vscode | falkon、无 vscode/blender | chromium、vscode、无 falkon/blender |

## 4. 差异点集中位置（P4 DistroAdapter 要收拢的）

Java 侧：
- `OsFlavor.isApt()` / `flavor.id` 判断：`Config.software()/fullDesktopPackages()/blenderSupported()`、`Installer.desktopScriptFor()`、`Installer.ensureAppLayerFor()`（snap）、`Installer.applyClassicPixbuf()`（`"ubuntu".equals(flavor.id)`）、`Installer.configure()`、`Installer.configureApt()/configurePacman()`。
- `MainActivity` / `DesktopActivity` 里 `killOtherFlavorSessions` 硬编码 `for d in ubuntu mint cachy`。
- `Installer` 中三份 desktop 脚本字符串（每种约 60 行、大量重复）。

Shell 侧（StartDesktop 内）：
- 5 处 `command -v apt-get … elif command -v pacman` 补装分支（xdg-utils、python3-gi、xclip、pulseaudio、pip）。
- 主题检测（Yaru / Mint-Y）。
- VNC 启动链（Debian vncserver 包装 vs 非 Debian 直接 Xvnc）。

## 5. 测试覆盖现状提醒

- 使用说明记录：1.14~1.15 多轮只在 Ubuntu 真机验证；1.13/1.16~1.20 多在 CachyOS 验证；Mint 长期只作为「共用脚本」处理，本次基线采集确认 Mint 已装桌面与组件（falkon、start-desktop.sh、dock/menubar、geom），但**没有独立回归记录**。
- 1.34.0 的 QA 必须三套系统各跑一遍关键链路（启动/停止/重启/切系统/包管理状态），不能以「脚本共用」视为通过。
