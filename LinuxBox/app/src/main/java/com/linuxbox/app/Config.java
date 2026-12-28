package com.linuxbox.app;

import android.content.Context;

import java.io.File;

/**
 * 全局配置：目录布局、镜像地址、apt 源。
 * 所有下载均使用国内镜像，按顺序自动重试。
 */
public final class Config {

    private Config() {
    }

    public static final String APP_VERSION = "1.34.0";

    /** 当前选中的系统 id（ubuntu / mint / cachy），见 {@link OsFlavor} */
    private static String flavorId = OsFlavor.UBUNTU.id;

    /** 正在跑桌面的系统 id（空表示没有桌面在跑）——换系统时要先把旧的 X 杀掉 */
    private static String runningFlavorId = "";

    public static String runningFlavor() {
        return runningFlavorId;
    }

    public static void setRunningFlavor(String id) {
        runningFlavorId = id == null ? "" : id;
    }

    public static OsFlavor flavor() {
        return OsFlavor.byId(flavorId);
    }

    public static String flavorId() {
        return flavorId;
    }

    public static void setFlavorId(String id) {
        flavorId = OsFlavor.byId(id).id;
    }

    /** 系统标题，如 "Ubuntu 26.04 LTS" */
    public static String distroName() {
        return flavor().title();
    }

    /** 内置 VNC 客户端连接的端口（桌面服务只监听 127.0.0.1） */
    public static final int VNC_PORT = 5901;

    /** 桌面启动脚本（相对 rootfs） */
    public static final String DESKTOP_START_SH = "/root/start-desktop.sh";

    /**
     * 发行版显示名。
     * 26.04（resolute）把 GTK 的图片/图标解码整体换成了 glycin：每次解码都要 fork 一个
     * bwrap 沙箱进程，proot 没有真实 namespace，沙箱必然起不来，于是 xfce4-panel /
     * xfdesktop 一加载图标就 abort（桌面只剩黑底 + 一个终端）。
     * 现在的做法是装完系统后把图像栈换成 24.04 的经典 gdk-pixbuf 2.42（同 soname，
     * GTK3 完全兼容，只有 python-gi 的 GdkPixbuf 绑定会受影响），彻底绕开 glycin。
     * 替换件打包在 assets/runtime/gdk242.tar.gz，安装时自动落地，进桌面时还会自愈一次。
     */
    public static final String DISTRO_NAME = "Ubuntu 26.04 LTS (resolute)";

    /** rootfs 压缩包文件名（离线版内置，文件名与官方镜像保持一致便于在线版复用） */
    public static final String ROOTFS_FILE = "ubuntu-base-26.04.1-base-arm64.tar.gz";

    /** 镜像字节数（用于判断已下载完整，实测值） */
    public static final long ROOTFS_SIZE = 35092106L;

    /** apt 套件名（发行版代号） */
    public static final String APT_SUITE = "resolute";

    /** 经典图像栈替换包（24.04 的 gdk-pixbuf 2.42 core + 13 个 loader + 缓存 + libjpeg.so.8） */
    public static final String GDK_ASSET = "runtime/gdk242.tar.gz";

    /** 桌面壁纸（随包装入 rootfs，由启动脚本设为 xfdesktop 背景） */
    public static final String WALLPAPER_ASSET = "runtime/wallpaper.jpg";

    /** 壁纸在 rootfs 内的落地路径 */
    public static final String WALLPAPER_PATH = "/usr/share/backgrounds/linuxbox.jpg";

    /** rootfs 下载镜像（按优先级排列，全部为国内镜像） */
    public static final String[][] ROOTFS_MIRRORS = {
            {"阿里云", "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/26.04/release/" + ROOTFS_FILE},
            {"南京大学", "https://mirrors.nju.edu.cn/ubuntu-cdimage/ubuntu-base/releases/26.04/release/" + ROOTFS_FILE},
            {"清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/26.04/release/" + ROOTFS_FILE},
    };

    /** 桌面分辨率档位：{显示名, 宽, 高}，全部为 16:10，与平板屏幕比例一致 */
    public static final String[][] GEOMETRY_MODES = {
            // 1.15.0：原生分辨率 1:1（2560×1600 这块屏不再被拉伸到 1920 再放大，字才不糊）
            {"原生 2560×1600", "2560", "1600"},
            {"清晰优先 1920×1200", "1920", "1200"},
            {"均衡 1600×1000", "1600", "1000"},
            {"流畅 1280×800", "1280", "800"},
    };

    /** 默认桌面分辨率档位下标（0=原生 1:1） */
    public static final int GEOMETRY_DEFAULT = 0;

    /** 桌面外观主题：{显示名, 主题键}。主题键由 start-desktop.sh 落到 GTK/XFCE 配置里 */
    public static final String[][] THEMES = {
            {"浅色 · Adwaita", "light"},
            {"深色 · Adwaita Dark", "dark"},
            {"深色 + 橙色强调", "accent"},
    };

    /** 默认外观下标 */
    public static final int THEME_DEFAULT = 2;

    /**
     * 软件中心目录：{中文名, apt 包（可多个，空格分隔）, 已装探测路径, 体积与说明}。
     * 这些包在 26.04 (resolute) 主源里都是真实 deb，不走 snap ——
     * 26.04 的 firefox / chromium / thunderbird 是 1snap1 过渡包，proot 里装不了，
     * 所以浏览器给的是 deb 版的 Epiphany（GNOME Web）。
     */
    public static final String[][] SOFTWARE = {
            {"VS Code 代码编辑器", "@vscode", "/opt/vscode/bin/code",
                    "微软官方 arm64 版（约 340 MB，联网安装，含 Python 扩展与中文界面）"},
            {"Python 开发环境", "python3-pip", "/usr/bin/pip3", "Python 3 + pip（已配清华 PyPI 镜像）"},
            {"LibreOffice 办公套件", "libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-gtk3",
                    "/usr/bin/libreoffice", "文档 / 表格 / 演示（约 400 MB）"},
            {"GIMP 图像编辑", "gimp", "/usr/bin/gimp", "修图、抠图、批处理（约 120 MB）"},
            {"Inkscape 矢量绘图", "inkscape", "/usr/bin/inkscape", "SVG 矢量设计（约 90 MB）"},
            // 1.14.0：Blender 只有 apt 系（Ubuntu / Mint）源里有 arm64 官方包，Arch Linux ARM 源里没有，
            // 所以只进 SOFTWARE，不进 SOFTWARE_ARCH
            {"Blender 3D 建模", "blender", "/usr/bin/blender",
                    "3D 建模 / 雕刻 / 动画 / 渲染（约 380 MB，首次启动自动配中文界面与平板缩放）"},
            {"VLC 媒体播放器", "vlc", "/usr/bin/vlc", "本地与网络视频（约 60 MB）"},
            {"Audacity 音频编辑", "audacity", "/usr/bin/audacity", "录音、降噪、剪辑（约 40 MB）"},
            {"Epiphany 网页浏览器", "epiphany-browser", "/usr/bin/epiphany", "deb 版浏览器（Firefox 为 snap 专属，proot 不可用）"},
            {"文档查看器 Evince", "evince", "/usr/bin/evince", "PDF / 漫画 / 文档预览"},
            {"归档管理器", "file-roller", "/usr/bin/file-roller", "zip / 7z / rar 解压"},
            {"截图工具", "xfce4-screenshooter", "/usr/bin/xfce4-screenshooter", "区域截图与延时截图"},
            {"计算器", "galculator", "/usr/bin/galculator", "触控友好的科学计算器"},
            {"Geany 代码编辑器", "geany", "/usr/bin/geany", "轻量 IDE，支持中文与语法高亮"},
            {"Git 与 Python 工具", "git python3-pip", "/usr/bin/git", "开发基础环境"},
            {"Remmina 远程桌面", "remmina", "/usr/bin/remmina", "RDP / VNC 连电脑"},
            {"中文输入法 fcitx5", "fcitx5 fcitx5-chinese-addons", "/usr/bin/fcitx5",
                    "拼音输入（实验：proot 里需手动启动）"},
            {"屏幕虚拟键盘 onboard", "onboard", "/usr/bin/onboard", "平板打字用（实验）"},
    };

    /** pacman 系统的软件目录（Arch 包名，与 CachyOS 官方一致） */
    public static final String[][] SOFTWARE_ARCH = {
            {"VS Code 代码编辑器", "@vscode", "/opt/vscode/bin/code",
                    "微软官方 arm64 版（约 340 MB，联网安装，含 Python 扩展与中文界面）"},
            {"Python 开发环境", "python-pip", "/usr/bin/pip", "Python 3 + pip（已配清华 PyPI 镜像）"},
            {"LibreOffice 办公套件", "libreoffice-fresh", "/usr/bin/libreoffice", "文档 / 表格 / 演示（约 400 MB）"},
            {"GIMP 图像编辑", "gimp", "/usr/bin/gimp", "修图、抠图、批处理（约 120 MB）"},
            {"Inkscape 矢量绘图", "inkscape", "/usr/bin/inkscape", "SVG 矢量设计（约 90 MB）"},
            {"VLC 媒体播放器", "vlc", "/usr/bin/vlc", "本地与网络视频（约 60 MB）"},
            {"Audacity 音频编辑", "audacity", "/usr/bin/audacity", "录音、降噪、剪辑（约 40 MB）"},
            {"Chromium 网页浏览器", "chromium", "/usr/bin/chromium", "上网浏览网页（proot 里需 --no-sandbox，启动器已带）"},
            {"Epiphany 网页浏览器（备用）", "epiphany", "/usr/bin/epiphany", "GNOME Web，Chromium 装不上时的备用浏览器"},
            {"文档查看器 Evince", "evince", "/usr/bin/evince", "PDF / 漫画 / 文档预览"},
            {"归档管理器", "file-roller", "/usr/bin/file-roller", "zip / 7z / rar 解压"},
            {"截图工具", "xfce4-screenshooter", "/usr/bin/xfce4-screenshooter", "区域截图与延时截图"},
            {"计算器", "galculator", "/usr/bin/galculator", "触控友好的科学计算器"},
            {"Geany 代码编辑器", "geany", "/usr/bin/geany", "轻量 IDE，支持中文与语法高亮"},
            {"Git 与 Python 工具", "git python-pip", "/usr/bin/git", "开发基础环境"},
            {"Remmina 远程桌面", "remmina", "/usr/bin/remmina", "RDP / VNC 连电脑"},
            {"中文输入法 fcitx5", "fcitx5 fcitx5-chinese-addons", "/usr/bin/fcitx5",
                    "拼音输入（实验：proot 里需手动启动）"},
            {"屏幕虚拟键盘 onboard", "onboard", "/usr/bin/onboard", "平板打字用（实验）"},
    };

    /** 当前系统的软件目录（apt 系统与 pacman 系统包名不同） */
    public static String[][] software() {
        return flavor().isApt() ? SOFTWARE : SOFTWARE_ARCH;
    }

    /** 「完整版套件」＝ 软件中心里的全部条目 */
    public static String fullSuitePackages() {
        StringBuilder sb = new StringBuilder();
        for (String[] item : software()) {
            // "@vscode" 是特殊安装器标记（走 install-vscode.sh），不进批量包列表
            if (item[1].startsWith("@")) {
                continue;
            }
            sb.append(item[1]).append(' ');
        }
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------- 桌面套件（1.13.0）

    /** 装图形桌面时的两种装法，存 SharedPreferences：desktop_mode_<flavor> = lite / full */
    public static final String DESKTOP_MODE_LITE = "lite";
    public static final String DESKTOP_MODE_FULL = "full";

    /**
     * 「完整版」在精简核心之上追加的软件（apt 系：Ubuntu 26.04 / Mint 22 上游 noble 通用）。
     * 已在真机两套容器的 apt 索引里用 apt-get install -s 校验过包名全部可解析。
     */
    public static final String FULL_APT_PKGS =
            "epiphany-browser libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-gtk3 "
                    + "gimp inkscape vlc audacity evince file-roller xfce4-screenshooter galculator "
                    + "geany git python3-pip remmina fcitx5 fcitx5-chinese-addons onboard";

    /** 「完整版」追加软件（pacman 系：CachyOS / Arch Linux ARM）。已在真机用 pacman -Sp 校验可解析 */
    public static final String FULL_ARCH_PKGS =
            "chromium epiphany libreoffice-fresh gimp inkscape vlc audacity evince file-roller "
                    + "xfce4-screenshooter galculator geany git python-pip remmina fcitx5 "
                    + "fcitx5-chinese-addons onboard";

    /** 当前系统的「完整版」追加包列表 */
    public static String fullDesktopPackages() {
        return flavor().isApt() ? FULL_APT_PKGS : FULL_ARCH_PKGS;
    }

    /** 某个系统装桌面时选的套件：lite / full，空串＝1.12 及以前装的（没有记录，按精简版看） */
    public static String desktopModeOf(Context c, OsFlavor f) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString("desktop_mode_" + f.id, "");
    }

    public static String desktopModeOf(Context c) {
        return desktopModeOf(c, flavor());
    }

    public static void setDesktopMode(Context c, OsFlavor f, String mode) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString("desktop_mode_" + f.id, mode == null ? "" : mode).apply();
    }

    /** 完整版里 VS Code 是单独联网装的，看它有没有真的落地 */
    public static boolean vscodeInstalled(Context c, OsFlavor f) {
        return existsInRootfs(rootfsDir(c, f), "opt/vscode/bin/code");
    }

    /** 系统卡上的短标签：装好桌面才显示 */
    public static String desktopModeShort(Context c, OsFlavor f) {
        return DESKTOP_MODE_FULL.equals(desktopModeOf(c, f)) ? "完整版" : "精简版";
    }

    /** 首页「桌面套件」一行右侧的值 */
    public static String desktopSuiteSummary(Context c) {
        OsFlavor f = flavor();
        if (!installed(c, f)) {
            return "装桌面时选精简 / 完整";
        }
        if (!desktopCoreReady(c, f)) {
            return "尚未安装桌面";
        }
        if (!DESKTOP_MODE_FULL.equals(desktopModeOf(c, f))) {
            return "精简版 · 点此升级";
        }
        return vscodeInstalled(c, f) ? "完整版" : "完整版（缺 VS Code）· 点此补装";
    }

    /** 1.14.0：Blender 3D 建模。只有 apt 系（Ubuntu / Mint）的源里有 arm64 官方包，Arch Linux ARM 没有 */
    public static boolean blenderSupported() {
        return flavor().isApt();
    }

    /** 当前系统的 rootfs 里 Blender 装没装（软链按 rootfs 根解析） */
    public static boolean blenderInstalled(Context c) {
        return existsInRootfs(rootfsDir(c), "usr/bin/blender");
    }

    /** 首页「Blender 3D 建模」一行右侧的值 */
    public static String blenderSummary(Context c) {
        if (blenderInstalled(c)) {
            return "已装 · 桌面里打开";
        }
        if (!blenderSupported()) {
            return "Arch 源没有 · 点此切 Ubuntu 装";
        }
        return "未装 · 约 380 MB";
    }

    /**
     * rootfs 里某个路径是否存在，符号链接按 rootfs 根解析。
     * 1.13.0 修正：Java 的 File.exists() 会把 /usr/bin/libreoffice -> /usr/lib/libreoffice/program/soffice
     * 这种绝对软链解析到安卓系统根，结果把装好的 LibreOffice 误判成“没装”（软件中心显示 17/18）。
     */
    public static boolean existsInRootfs(File rootfs, String relPath) {
        String root = rootfs.getAbsolutePath();
        String cur = relPath.startsWith("/") ? relPath.substring(1) : relPath;
        for (int depth = 0; depth < 10; depth++) {
            String abs = root + "/" + cur;
            try {
                android.system.Os.lstat(abs);
            } catch (Exception e) {
                return false;
            }
            String link;
            try {
                link = android.system.Os.readlink(abs);
            } catch (Exception e) {
                link = null;
            }
            if (link == null) {
                return true; // 普通文件 / 目录，确实在
            }
            if (link.startsWith("/")) {
                cur = link.substring(1);
            } else {
                int slash = cur.lastIndexOf('/');
                cur = (slash >= 0 ? cur.substring(0, slash + 1) : "") + link;
            }
            cur = normalizeRelPath(cur);
        }
        return true;
    }

    private static String normalizeRelPath(String p) {
        String[] parts = p.split("/");
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        for (String s : parts) {
            if (s.isEmpty() || ".".equals(s)) {
                continue;
            }
            if ("..".equals(s)) {
                if (!out.isEmpty()) {
                    out.remove(out.size() - 1);
                }
            } else {
                out.add(s);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    /** 已在 rootfs 里装好的条目数（按探测路径判断，纯本地 IO，不启动容器） */
    public static int installedSoftwareCount(Context c) {
        File r = rootfsDir(c);
        int n = 0;
        for (String[] item : software()) {
            if (existsInRootfs(r, item[2])) {
                n++;
            }
        }
        return n;
    }

    public static boolean isSoftwareInstalled(Context c, int index) {
        String[][] table = software();
        if (index < 0 || index >= table.length) {
            return false;
        }
        return existsInRootfs(rootfsDir(c), table[index][2]);
    }

    /**
     * 界面缩放档位：{显示名, Xft.dpi}。
     * 16:10 的 2560×1600 平板按 160ppi 左右计算，96dpi 的字在高分屏上太小，
     * 默认给 120dpi（相当于桌面 PC 的 125% 缩放），与 Windows 的推荐缩放一致。
     */
    public static final String[][] UI_SCALES = {
            {"100% · 紧凑", "96"},
            {"125% · 推荐", "120"},
            {"150% · 大字", "144"},
            {"175% · 特大", "168"},
    };

    /** 默认界面缩放下标 */
    public static final int SCALE_DEFAULT = 1;

    /** 主题配置在 rootfs 内的路径（App 写、桌面启动脚本读） */
    public static final String THEME_CONF = "/root/.config/linuxbox/theme";

    /**
     * apt 源（arm64 属于 ubuntu-ports）。
     * 用 http 而非 https：ubuntu-base 镜像不含 CP 证书，https 会因证书校验失败无法更新；
     * http 下 apt 仍做 GPG 签名校验，包完整性仍有保障。
     */
    public static final String[][] APT_MIRRORS = {
            {"阿里云", "http://mirrors.aliyun.com/ubuntu-ports/"},
            {"南京大学", "http://mirrors.nju.edu.cn/ubuntu-ports/"},
            {"清华 TUNA", "http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/"},
    };

    /** DNS */
    public static final String DNS_SERVERS = "nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 114.114.114.114\n";

    /** pacman 源（Arch Linux ARM，$arch/$repo 由 pacman 展开） */
    public static final String[][] PACMAN_MIRRORS = {
            // 上海交大 SJTUG 放第一位：实测清华/中科大/阿里云的 archlinuxarm 数据库比较新，
            // 但包池里缺 llvm-libs / python / perl / ffmpeg 等文件（全部 404），只有 SJTUG 齐全
            {"上海交大 SJTUG", "http://mirrors.sjtug.sjtu.edu.cn/archlinuxarm/"},
            {"清华 TUNA", "http://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/"},
            {"中科大 USTC", "http://mirrors.ustc.edu.cn/archlinuxarm/"},
            {"阿里云", "http://mirrors.aliyun.com/archlinuxarm/"},
    };

    /** 用户选择的优先镜像下标（0 表示按默认顺序） */
    private static int preferredMirror = 0;

    /** 桌面分辨率档位下标 */
    private static int geometryMode = GEOMETRY_DEFAULT;

    /** 外观主题下标 */
    private static int themeMode = THEME_DEFAULT;

    /** 界面缩放下标 */
    private static int uiScale = SCALE_DEFAULT;

    /**
     * 「自动匹配本机」：按平板真实屏幕的长边自动选桌面分辨率，并让 DPI 跟着分辨率等比走，
     * 这样 2560×1600 的平板默认就是 1920×1200 / 144dpi（字够大、画面够细），
     * 换一台 1280×800 的机器自动降到 1280 / 96dpi，不需要用户自己算。
     */
    private static boolean autoScreen = true;

    /** 最近一次读到的屏幕长/短边（loadPrefs 时刷新，旋转后由 DesktopActivity 更新） */
    private static int screenLong = 1600;
    private static int screenShort = 1000;

    /** 1.15.2：当前屏幕是否竖着用（平板转过来就是竖屏第二系统，不再只是提示转回去） */
    private static boolean screenPortrait = false;

    /** 最近一次算出的桌面分辨率（含方向），首页/设置页直接显示这个 */
    private static String lastGeometry = "2560x1600";

    /** 正在跑的桌面用的分辨率@DPI（形如 1920x1200@144），用于判断改了设置后要不要重启桌面 */
    private static String appliedGeometry = "";

    /**
     * 1.15.6：新窗口自动铺满。
     * XFCE 给新窗口的默认尺寸约 1074×818，放在 2560×1600 的平板上只占左上角一块，
     * 触控用户还得自己去拉边框。打开这个开关后，桌面里的 Dock 进程会把「第一次出现的
     * 大窗口」直接最大化一次（对话框、计算器这类小工具不动）。
     */
    private static boolean autofit = true;

    /** proot 启动选项（不同设备的 proot 支持的选项不同，安装时自检后自动选定） */
    public static boolean optKillOnExit = true;
    public static boolean optLink2Symlink = true;

    private static final String PREF = "linuxbox";

    public static void loadPrefs(Context c) {
        android.content.SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        optKillOnExit = sp.getBoolean("kill_on_exit", true);
        optLink2Symlink = sp.getBoolean("link2symlink", true);
        flavorId = OsFlavor.byId(sp.getString("flavor", OsFlavor.UBUNTU.id)).id;
        runningFlavorId = sp.getString("running_flavor", "");
        preferredMirror = sp.getInt("mirror", 0);
        geometryMode = sp.getInt("geometry", GEOMETRY_DEFAULT);
        if (geometryMode < 0 || geometryMode >= GEOMETRY_MODES.length) {
            geometryMode = GEOMETRY_DEFAULT;
        }
        themeMode = sp.getInt("theme", THEME_DEFAULT);
        if (themeMode < 0 || themeMode >= THEMES.length) {
            themeMode = THEME_DEFAULT;
        }
        uiScale = sp.getInt("ui_scale", SCALE_DEFAULT);
        if (uiScale < 0 || uiScale >= UI_SCALES.length) {
            uiScale = SCALE_DEFAULT;
        }
        autoScreen = sp.getBoolean("auto_screen", true);
        autofit = sp.getBoolean("autofit", true);
        appliedGeometry = sp.getString("applied_geom", "");
        int[] raw = rawScreenSize(c);
        if (raw != null) {
            updateScreenSize(raw[0], raw[1]);
        } else {
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            updateScreenSize(dm.widthPixels, dm.heightPixels);
        }
    }

    /**
     * 真实屏幕像素（含系统栏所在区域）。getResources() 的 heightPixels 会扣掉状态栏，
     * 算出来是 1920×1176 这种非整数比例，桌面上就会出现一条黑边；
     * 这里用 WindowManager 的 realMetrics 拿 2560×1600，桌面正好按 16:10 满屏。
     */
    @SuppressWarnings("deprecation")
    public static int[] realScreenSize(Context c) {
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null || wm.getDefaultDisplay() == null) {
                return null;
            }
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
                return null;
            }
            return new int[]{Math.max(dm.widthPixels, dm.heightPixels),
                    Math.min(dm.widthPixels, dm.heightPixels)};
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 1.15.2：按当前方向取真实像素（竖屏就是 1600×2560，不归一化长短边），
     * 桌面画布要跟着屏幕方向走，就得保留这个顺序。
     */
    @SuppressWarnings("deprecation")
    public static int[] rawScreenSize(Context c) {
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null || wm.getDefaultDisplay() == null) {
                return null;
            }
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
                return null;
            }
            return new int[]{dm.widthPixels, dm.heightPixels};
        } catch (Exception e) {
            return null;
        }
    }

    public static void savePrefs(Context c) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putBoolean("kill_on_exit", optKillOnExit)
                .putBoolean("link2symlink", optLink2Symlink)
                .putString("flavor", flavorId)
                .putString("running_flavor", runningFlavorId)
                .putInt("mirror", preferredMirror)
                .putInt("geometry", geometryMode)
                .putInt("theme", themeMode)
                .putInt("ui_scale", uiScale)
                .putBoolean("auto_screen", autoScreen)
                .putBoolean("autofit", autofit)
                .putString("applied_geom", appliedGeometry)
                .apply();
    }

    public static int getUiScale() {
        return uiScale;
    }

    public static void setUiScale(int scale) {
        if (scale >= 0 && scale < UI_SCALES.length) {
            uiScale = scale;
        }
    }

    public static String uiScaleLabel() {
        return UI_SCALES[uiScale][0];
    }

    public static boolean getAutofit() {
        return autofit;
    }

    public static void setAutofit(boolean v) {
        autofit = v;
    }

    public static String autofitLabel() {
        return autofit ? "开 · 应用打开即满屏" : "关 · 保持应用默认窗口";
    }

    /** Xft.dpi 数值，供 xsettings / vncserver -dpi 使用 */
    public static String dpiValue() {
        if (autoScreen) {
            return String.valueOf(autoDpi(autoLongEdge()));
        }
        return UI_SCALES[uiScale][1];
    }

    /**
     * 1.15.0：桌面分辨率直接跟屏幕走 1:1，DPI 按「逻辑宽 1920」反推：
     * 2560 宽 → 128 dpi（逻辑 1920，物理字号比 96dpi 再大 33%，且是真实像素，不再糊）。
     * 以前 2560 的屏只给 1920 帧缓冲，再被 App 放大 1.33 倍显示，所以字糊。
     */
    public static int autoDpi(int longEdge) {
        int dpi = (int) Math.round(longEdge * 96.0 / 1920.0);
        if (dpi < 96) {
            dpi = 96;
        }
        if (dpi > 192) {
            dpi = 192;
        }
        return dpi;
    }

    /** 自动模式下按本机屏幕挑桌面长边：≥2200 的屏直接用原生分辨率，1:1 输出 */
    public static int autoLongEdge() {
        if (screenLong >= 2200) {
            return screenLong;
        }
        return screenLong >= 1500 ? 1600 : 1280;
    }

    /** 自动模式当前算出来的短边（保持屏幕原始长宽比，取偶数） */
    public static int autoShortEdge() {
        int longEdge = autoLongEdge();
        int shortEdge = screenLong <= 0 ? 1000
                : (int) Math.round((double) longEdge * screenShort / screenLong);
        shortEdge = (shortEdge / 2) * 2;
        return shortEdge <= 0 ? 1000 : shortEdge;
    }

    public static boolean isAutoScreen() {
        return autoScreen;
    }

    public static void setAutoScreen(boolean auto) {
        autoScreen = auto;
    }

    /** 旋转或换屏后刷新缓存的屏幕尺寸（不写盘） */
    public static void updateScreenSize(int w, int h) {
        if (w > 0 && h > 0) {
            screenLong = Math.max(w, h);
            screenShort = Math.min(w, h);
            screenPortrait = h > w;
        }
    }

    /** 当前是否竖屏。竖屏时桌面同样按 1:1 输出，只是把长短边对调 */
    public static boolean isPortraitNow() {
        return screenPortrait;
    }

    /** 当前是否横屏 */
    public static boolean isLandscapeNow() {
        return !screenPortrait;
    }

    /** 自动模式算出来的桌面分辨率，竖屏时长短边对调（1600x2560） */
    public static String autoGeometry() {
        int l = autoLongEdge(), s = autoShortEdge();
        return screenPortrait ? (s + "x" + l) : (l + "x" + s);
    }

    /** 界面缩放的实际说明（自动模式下显示算出来的数值，方便用户知道发生了什么） */
    public static String dpiLabel() {
        return autoScreen ? ("自动 " + dpiValue() + " dpi") : uiScaleLabel();
    }

    public static int getThemeMode() {
        return themeMode;
    }

    public static void setThemeMode(int mode) {
        if (mode >= 0 && mode < THEMES.length) {
            themeMode = mode;
        }
    }

    public static String themeKey() {
        return THEMES[themeMode][1];
    }

    public static String themeLabel() {
        return THEMES[themeMode][0];
    }

    /** 把主题写进 rootfs，桌面启动脚本每次进桌面时读它应用 */
    public static void writeThemeToRootfs(Context c) {
        File f = new File(rootfsDir(c), "root/.config/linuxbox/theme");
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
            java.io.Writer w = new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(f), "UTF-8");
            w.write(themeKey() + "\n");
            w.close();
        } catch (Exception ignored) {
        }
        // 1.15.6：新窗口铺满开关，Dock 进程（dock.py）每次扫描窗口时读这个文件
        File af = new File(rootfsDir(c), "root/.config/linuxbox/autofit");
        try {
            File p = af.getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
            java.io.Writer w = new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(af), "UTF-8");
            w.write(autofit ? "1\n" : "0\n");
            w.close();
        } catch (Exception ignored) {
        }
    }

    public static int getGeometryMode() {
        return geometryMode;
    }

    public static void setGeometryMode(int mode) {
        if (mode >= 0 && mode < GEOMETRY_MODES.length) {
            geometryMode = mode;
        }
    }

    /** 形如 "1600x1000"，供 vncserver -geometry 使用 */
    public static String geometrySize() {
        String[] g = GEOMETRY_MODES[geometryMode];
        return g[1] + "x" + g[2];
    }

    /**
     * 按本机屏幕比例算出的桌面分辨率：长边取档位值，短边按设备真实长宽比缩，
     * 这样 16:10 平板满屏、4:3 平板也不会被拉变形。高度取偶数（VNC 要求）。
     * 1.15.2：竖屏时把长短边对调，桌面画布跟着屏幕转，不再只提示"转回去"。
     */
    public static String geometryForScreen(Context c) {
        int[] raw = rawScreenSize(c);
        int w1, h1;
        if (raw != null) {
            w1 = raw[0];
            h1 = raw[1];
            updateScreenSize(w1, h1);
        } else {
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            w1 = dm.widthPixels;
            h1 = dm.heightPixels;
            updateScreenSize(w1, h1);
        }
        String result;
        if (autoScreen) {
            result = autoGeometry();
        } else {
            int longS = Math.max(w1, h1), shortS = Math.min(w1, h1);
            if (longS <= 0 || shortS <= 0) {
                result = geometrySize();
            } else {
                String[] g = GEOMETRY_MODES[geometryMode];
                int longEdge = Integer.parseInt(g[1]);
                int shortEdge = (int) Math.round((double) longEdge * shortS / longS);
                shortEdge = (shortEdge / 2) * 2;
                result = screenPortrait ? (shortEdge + "x" + longEdge) : (longEdge + "x" + shortEdge);
            }
        }
        lastGeometry = result;
        return result;
    }

    /** 最近一次算出来的桌面分辨率（形如 1600x2560），给首页/设置页显示用 */
    public static String lastGeometry() {
        return lastGeometry;
    }

    /** 桌面分辨率与设备屏幕的缩放比（用于触控坐标换算提示） */
    public static float desktopScale(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int longS = Math.max(dm.widthPixels, dm.heightPixels);
        if (autoScreen) {
            return longS <= 0 ? 1f : (float) longS / autoLongEdge();
        }
        String[] g = GEOMETRY_MODES[geometryMode];
        int longEdge = Integer.parseInt(g[1]);
        return longS <= 0 ? 1f : (float) longS / longEdge;
    }

    public static String geometryLabel() {
        if (autoScreen) {
            return "自动 " + autoGeometry().replace("x", "×") + " · " + dpiValue() + "dpi"
                    + (screenPortrait ? " · 竖屏" : "");
        }
        String size = lastGeometry == null ? "" : lastGeometry.replace("x", "×");
        return GEOMETRY_MODES[geometryMode][0] + (size.isEmpty() ? "" : " → " + size)
                + (screenPortrait ? " · 竖屏" : "");
    }

    /** 正在跑的桌面实际用的「分辨率@DPI」，空串表示当前没有桌面在跑 */
    public static String appliedGeometry() {
        return appliedGeometry;
    }

    public static void setAppliedGeometry(String value) {
        appliedGeometry = value == null ? "" : value;
    }

    /** 当前设置算出来的目标值，和 appliedGeometry() 不一致就说明要重启桌面才生效 */
    public static String wantedGeometry(Context c) {
        return geometryForScreen(c) + "@" + dpiValue();
    }

    /** 按用户选择重排镜像：优先项置顶，其余保持原顺序作为备份 */
    public static String[][] orderedMirrors() {
        return orderedMirrors(flavor());
    }

    public static void setPreferredMirror(int index) {
        if (index >= 0 && index < flavor().mirrors.length) {
            preferredMirror = index;
        }
    }

    public static int getPreferredMirror() {
        return preferredMirror;
    }

    // ---------- 路径 ----------

    public static File baseDir(Context c) {
        return new File(c.getFilesDir(), "linux");
    }

    public static File runtimeDir(Context c) {
        return new File(baseDir(c), "runtime");
    }

    /** 三个系统各自一套根文件系统，互不覆盖：files/linux/sys/<flavorId> */
    public static File sysDir(Context c) {
        return new File(baseDir(c), "sys");
    }

    /** 当前选中系统的根目录 */
    public static File rootfsDir(Context c) {
        return rootfsDir(c, flavor());
    }

    public static File rootfsDir(Context c, OsFlavor f) {
        return new File(sysDir(c), f.id);
    }

    /**
     * 1.6.x 只有一个 rootfs/ 目录；升级到 1.7.0 时把它整体挪到 sys/ubuntu，
     * 这样用户不用重装就能继续用原来的 Ubuntu。
     */
    public static void migrateLegacyLayout(Context c) {
        try {
            File legacy = new File(baseDir(c), "rootfs");
            File sys = sysDir(c);
            if (!legacy.exists() || !legacy.isDirectory()) {
                return;
            }
            if (new File(sys, OsFlavor.UBUNTU.id + "/usr/bin/bash").exists()
                    || new File(sys, OsFlavor.UBUNTU.id + "/bin/bash").exists()) {
                return;
            }
            if (!sys.exists()) {
                sys.mkdirs();
            }
            File target = new File(sys, OsFlavor.UBUNTU.id);
            if (!target.exists()) {
                legacy.renameTo(target);
            }
        } catch (Exception ignored) {
        }
    }

    public static File downloadDir(Context c) {
        return new File(baseDir(c), "download");
    }

    public static File rootfsArchive(Context c) {
        return new File(downloadDir(c), flavor().baseFile);
    }

    /** 指定系统的归档路径（切换系统时用目标系统，而不是当前选择的） */
    public static File rootfsArchive(Context c, OsFlavor f) {
        return new File(downloadDir(c), f.baseFile);
    }

    /** 下载镜像列表（按用户偏好重排） */
    public static String[][] orderedMirrors(OsFlavor f) {
        String[][] src = f.mirrors;
        int prefer = preferredMirror;
        if (prefer < 0 || prefer >= src.length) {
            prefer = 0;
        }
        String[][] out = new String[src.length][];
        int n = 0;
        out[n++] = src[prefer];
        for (int i = 0; i < src.length; i++) {
            if (i != prefer) {
                out[n++] = src[i];
            }
        }
        return out;
    }

    public static File prootBin(Context c) {
        return new File(runtimeDir(c), "proot");
    }

    /**
     * Termux 版 proot 把 loader 路径编译成了 /data/data/com.termux/files/usr/libexec/proot/loader，
     * 我们的包名不是 com.termux，所以必须自带一份 loader 并用 PROOT_LOADER 指过去。
     */
    public static File prootLoader(Context c) {
        return new File(runtimeDir(c), "proot-loader");
    }

    public static File libDir(Context c) {
        return runtimeDir(c);
    }

    public static File tmpDir(Context c) {
        File f = new File(c.getFilesDir(), "tmp");
        if (!f.exists()) {
            f.mkdirs();
        }
        return f;
    }

    public static File installedFlag(Context c) {
        return new File(baseDir(c), "installed");
    }

    public static File logFile(Context c) {
        return new File(baseDir(c), "install.log");
    }

    /** 某个系统是否已经装好（有这个系统的 bash 就算） */
    public static boolean installed(Context c, OsFlavor f) {
        File r = rootfsDir(c, f);
        return new File(r, "usr/bin/bash").exists() || new File(r, "bin/bash").exists();
    }

    /** 当前选中系统是否已装好 */
    public static boolean isInstalled(Context c) {
        return installed(c, flavor());
    }

    /** 已装好的系统列表 */
    public static java.util.List<OsFlavor> installedFlavors(Context c) {
        java.util.List<OsFlavor> out = new java.util.ArrayList<OsFlavor>();
        for (OsFlavor f : OsFlavor.ALL) {
            if (installed(c, f)) {
                out.add(f);
            }
        }
        return out;
    }

    /** 记录当前装的是哪个镜像（每个系统各有一份 stamp） */
    public static File distroStamp(Context c) {
        return new File(rootfsDir(c), "distro.txt");
    }

    /** 已装系统是否为当前选择的系统（没装 / 不是这个发行版都返回 false） */
    public static boolean isCurrentDistro(Context c) {
        return installed(c, flavor());
    }

    /** 从 stamp 里读出这个目录装的到底是哪个系统 */
    public static String installedFlavorId(Context c) {
        File f = c == null ? null : distroStamp(c);
        if (f == null || !f.exists()) {
            return flavor().id;
        }
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String first = r.readLine();
            String second = r.readLine();
            String third = r.readLine();
            r.close();
            if (third != null && third.trim().length() > 0) {
                return OsFlavor.byId(third.trim()).id;
            }
            String probe = (first == null ? "" : first.trim());
            if (probe.contains("24.04")) {
                return OsFlavor.MINT.id;
            }
            if (probe.contains("26.04")) {
                return OsFlavor.UBUNTU.id;
            }
            if (probe.contains("ArchLinuxARM")) {
                return OsFlavor.CACHY.id;
            }
            if (second != null && second.contains("Mint")) {
                return OsFlavor.MINT.id;
            }
            if (second != null && second.contains("Cachy")) {
                return OsFlavor.CACHY.id;
            }
            return OsFlavor.UBUNTU.id;
        } catch (Exception e) {
            return flavor().id;
        }
    }

    public static void writeDistroStamp(Context c) throws java.io.IOException {
        writeDistroStamp(c, flavor());
    }

    public static void writeDistroStamp(Context c, OsFlavor f) throws java.io.IOException {
        File file = distroStamp(c);
        File p = file.getParentFile();
        if (p != null && !p.exists()) {
            p.mkdirs();
        }
        java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(file), "UTF-8");
        w.write(f.baseFile + "\n" + f.title() + "\n" + f.id + "\n");
        w.close();
    }

    /** 强调色（App 主题色跟随所选系统） */
    public static int accentColor() {
        return flavor().accentColor();
    }

    /** 图形桌面是否已装好（XFCE + TigerVNC 都在才算） */
    public static boolean desktopInstalled(Context c) {
        return desktopInstalled(c, flavor());
    }

    public static boolean desktopInstalled(Context c, OsFlavor f) {
        File r = rootfsDir(c, f);
        boolean vnc = new File(r, "usr/bin/vncserver").exists()
                || new File(r, "usr/bin/Xvnc").exists();
        boolean xfce = new File(r, "usr/bin/startxfce4").exists()
                || new File(r, "usr/bin/xfce4-session").exists()
                || new File(r, "usr/bin/xterm").exists();
        return vnc && xfce;
    }

    /** 桌面主体（XFCE / xterm）是否在；VNC 缺失可交给启动脚本自愈 */
    public static boolean desktopCoreReady(Context c) {
        return desktopCoreReady(c, flavor());
    }

    public static boolean desktopCoreReady(Context c, OsFlavor f) {
        File r = rootfsDir(c, f);
        return existsInRootfs(r, "usr/bin/startxfce4")
                || existsInRootfs(r, "usr/bin/xfce4-session")
                || existsInRootfs(r, "usr/bin/xterm");
    }

    /** 桌面环境探测明细，装/没装都打印出来方便定位 */
    public static String desktopProbe(Context c) {
        File r = rootfsDir(c);
        String[] paths = {
                "usr/bin/vncserver", "usr/bin/Xvnc", "usr/bin/startxfce4",
                "usr/bin/xfce4-session", "usr/bin/xterm", "usr/bin/apt", "root/start-desktop.sh"
        };
        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            File f = new File(r, p);
            sb.append(p).append('=').append(f.exists() ? "有" : "无").append(' ');
        }
        return sb.toString().trim();
    }

    /** 内置运行时文件（assets/runtime 下） */
    public static final String[] RUNTIME_FILES = {"proot", "proot-loader", "libtalloc.so.2", "libandroid-shmem.so"};

    /**
     * DS-001～DS-007：LinuxBox Desktop Shell 的 Python 包（Desktop Core + Integration Layer）。
     * 由 Installer.ensureDock 随 App 升级铺进三套 rootfs 的 /root/.config/linuxbox/lds/，
     * 与 dock.py / menubar.py 同目录，startdock.sh 通过 PYTHONPATH 加载。
     */
    public static final String[] DESKTOP_SHELL_ASSETS = {
            "__init__.py", "eventbus.py", "config.py", "core.py",
            "appregistry.py", "launcher.py", "status.py", "selftest.py",
            "windowtracker.py", "workspaces.py", "dockmanager.py",
            "controlcenter.py", "layout.py", "shortcuts.py",
            "notifications.py", "theme.py", "plugins.py", "supervisor.py",
            "integration/__init__.py", "integration/linuxcmd.py", "integration/x11.py",
            "integration/hostbridge.py", "integration/distro.py", "integration/xfce.py",
    };

    /** DS-010/011/012/015：按需启动的 LDS UI 进程（与 dock.py / menubar.py 同目录，非 lds 包） */
    public static final String[] DESKTOP_SHELL_UI_ASSETS = {
            "launchpad.py", "overview.py", "controlcenter.py", "lds_ui_common.py",
            "notifications.py",
    };

    /** 离线版 APK 内置的系统镜像资产路径（在线版没有这个文件） */
    public static final String OFFLINE_ASSET = "runtime/ubuntu-base.tar.gz";
}



