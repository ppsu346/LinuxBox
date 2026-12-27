package com.linuxbox.app;

import java.io.File;

/**
 * 可安装的系统（发行版）定义。
 *
 * 三个系统都跑 XFCE4 桌面 —— 这不是妥协，三家官方都有 XFCE 版本：
 *   · Ubuntu 26.04 LTS：官方 arm64 ubuntu-base 根文件系统，apt / deb 生态
 *   · Linux Mint 22（Wilma）：官方只有 amd64 镜像，arm64 用它的上游 Ubuntu 24.04 基座
 *     加 Mint 的绿色视觉与主题包，包管理与 Mint 完全一致（apt，noble 系源）
 *   · CachyOS（Arch 系）：官方只有 x86_64-v3 镜像，arm64 用 Arch Linux ARM 基座，
 *     pacman 生态与 CachyOS 一致，视觉换成 CachyOS 的青蓝配色
 *
 * 每个系统自带：基座归档、下载镜像、软件源、包管理器、强调色、壁纸、桌面安装脚本。
 */
public final class OsFlavor {

    public final String id;
    /** 显示名，如 "Ubuntu" */
    public final String name;
    /** 版本短名，如 "26.04 LTS" */
    public final String version;
    /** 桌面名，如 "XFCE 4" */
    public final String desktop;
    /** 包管理器：apt / pacman */
    public final String pkg;
    /** 基座归档文件名（下载用） */
    public final String baseFile;
    /** 基座归档字节数（校验下载完整性；0 表示不做严格校验） */
    public final long baseSize;
    /** 内置在 APK 里的归档路径（null 表示必须联网下载） */
    public final String bundledAsset;
    /** apt 套件代号（noble / resolute），pacman 系统为 null */
    public final String aptSuite;
    /** 下载镜像：{名称, URL} */
    public final String[][] mirrors;
    /** 强调色（#RRGGBB），落到 gtk.css 与桌面壁纸 */
    public final String accent;
    /** 壁纸在 assets 里的路径 */
    public final String wallpaperAsset;
    /** 一句话说明（首页卡片副标题） */
    public final String tagline;
    /** 体积说明（首页卡片 meta 行） */
    public final String sizeText;

    private OsFlavor(String id, String name, String version, String desktop, String pkg,
                     String baseFile, long baseSize, String bundledAsset, String aptSuite,
                     String[][] mirrors, String accent, String wallpaperAsset,
                     String tagline, String sizeText) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.desktop = desktop;
        this.pkg = pkg;
        this.baseFile = baseFile;
        this.baseSize = baseSize;
        this.bundledAsset = bundledAsset;
        this.aptSuite = aptSuite;
        this.mirrors = mirrors;
        this.accent = accent;
        this.wallpaperAsset = wallpaperAsset;
        this.tagline = tagline;
        this.sizeText = sizeText;
    }

    public static final OsFlavor UBUNTU = new OsFlavor(
            "ubuntu", "Ubuntu", "26.04 LTS", "XFCE 4", "apt",
            "ubuntu-base-26.04.1-base-arm64.tar.gz", 35092106L,
            "runtime/ubuntu-base.tar.gz", "resolute",
            new String[][]{
                    {"阿里云", "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-arm64.tar.gz"},
                    {"南京大学", "https://mirrors.nju.edu.cn/ubuntu-cdimage/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-arm64.tar.gz"},
                    {"清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-arm64.tar.gz"},
            },
            "#F88825", "runtime/wallpaper.jpg",
            "官方 arm64 根文件系统 · LTS 支持到 2031",
            "内置 34 MB · 装完约 3 GB · apt");

    public static final OsFlavor MINT = new OsFlavor(
            "mint", "Linux Mint", "22 · Wilma", "XFCE 4（Mint 视觉）", "apt",
            "ubuntu-base-24.04.5-base-arm64.tar.gz", 29936675L,
            "runtime/ubuntu-base-2404.tar.gz", "noble",
            new String[][]{
                    {"阿里云", "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"},
                    {"南京大学", "https://mirrors.nju.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"},
                    {"清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"},
            },
            "#87CF3E", "runtime/wallpaper-mint.jpg",
            "Mint 上游 24.04 基座 · Mint 绿视觉 · apt",
            "内置 29 MB · 装完约 3 GB · apt");

    public static final OsFlavor CACHY = new OsFlavor(
            "cachy", "CachyOS", "Arch 系 · 性能取向", "XFCE 4（青蓝视觉）", "pacman",
            "ArchLinuxARM-aarch64-latest.tar.gz", 829300000L,
            null, null,
            new String[][]{
                    {"清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"},
                    {"中科大 USTC", "https://mirrors.ustc.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"},
                    {"阿里云", "https://mirrors.aliyun.com/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"},
            },
            "#22D3EE", "runtime/wallpaper-cachy.jpg",
            "Arch Linux ARM 基座 · pacman · 滚动更新",
            "需下载 791 MB · 装完约 2.5 GB · pacman");

    public static final OsFlavor[] ALL = {UBUNTU, MINT, CACHY};

    public static OsFlavor byId(String id) {
        for (OsFlavor f : ALL) {
            if (f.id.equals(id)) {
                return f;
            }
        }
        return UBUNTU;
    }

    public static int indexOf(String id) {
        for (int i = 0; i < ALL.length; i++) {
            if (ALL[i].id.equals(id)) {
                return i;
            }
        }
        return 0;
    }

    /** 完整标题，如 "Ubuntu 26.04 LTS" */
    public String title() {
        return name + " " + version;
    }

    /** 归档在本机的落地文件 */
    public File archive(android.content.Context c) {
        return new File(Config.downloadDir(c), baseFile);
    }

    /** 强调色整型（0xAARRGGBB） */
    public int accentColor() {
        return 0xFF000000 | Integer.parseInt(accent.substring(1), 16);
    }

    public boolean isApt() {
        return "apt".equals(pkg);
    }

    /** 1.15.2：竖屏壁纸（wallpaper.jpg → wallpaper-p.jpg），平板转成竖屏时用 */
    public String wallpaperAssetPortrait() {
        return wallpaperAsset.replace(".jpg", "-p.jpg");
    }
}
