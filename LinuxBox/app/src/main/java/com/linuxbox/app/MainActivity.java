package com.linuxbox.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.linuxbox.app.runtime.RuntimeConfig;
import com.linuxbox.app.runtime.RuntimeListener;
import com.linuxbox.app.runtime.RuntimeManager;
import com.linuxbox.app.runtime.RuntimeResult;

import java.io.File;
import java.lang.ref.WeakReference;

/**
 * 首页：选系统 → 装系统 → 进桌面。
 *
 * 1.7.0 的界面按 2026 年的移动端语言重做：
 *   · 顶部是 App 身份与设备信息
 *   · 三张系统卡（Ubuntu / Linux Mint / CachyOS）直接可点，装过的显示"已安装"并可一键切换
 *   · 主操作按钮跟随所选系统的强调色
 *   · 所有弹窗统一走 LbDialog，不再用系统 AlertDialog
 */
public class MainActivity extends Activity implements Installer.Callback {

    private static final int PAGE_HOME = 0;
    private static final int PAGE_SETUP = 1;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private int page = PAGE_HOME;
    private boolean busy = false;
    /** 1.35.0（RT-003）：当前进度页是「进入桌面」而非安装，允许取消并清理子进程 */
    private boolean startInProgress = false;
    private Button cancelStartBtn;
    private boolean softwareTask = false;
    /** 1.13.0：这次装桌面是「精简版升级为完整版」，装完留在首页不再自动跳进桌面 */
    private boolean desktopUpgrade = false;
    private boolean enteredDesktop = false;

    private final StringBuilder logText = new StringBuilder();
    private ProgressBar bar;
    private TextView tvStatus;
    private TextView tvLog;
    private ScrollView logScroll;
    private Installer installer;

    private int accent() {
        return Config.accentColor();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Config.loadPrefs(this);
        GestureConfig.load(this);
        Config.migrateLegacyLayout(this);
        applyWindow();
        // 1.34.0（P2 / IN-003）：上次安装若被打断，把阶段与恢复策略写进 runtime.log（不改界面）
        com.linuxbox.app.installer.InstallRecovery.onAppStart(this);
        // 1.34.0（P3 / LG-001、LG-007）：统一日志（crash.log 兜底 + app.log 记录启动）
        com.linuxbox.app.diagnostics.LogCenter.installCrashHandler(this);
        com.linuxbox.app.diagnostics.LogCenter.app(this, "app start version=" + Config.APP_VERSION
                + " flavor=" + Config.flavorId() + " geom=" + Config.geometryForScreen(this));
        // 1.34.0（P3 / LG-007）：内部诊断入口 —— adb 带 --ez export_diag true 启动即导出诊断包
        // （只写文件与日志，不加任何界面元素）
        if (getIntent() != null && getIntent().getBooleanExtra("export_diag", false)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    java.io.File z = com.linuxbox.app.diagnostics.LogCenter.export(MainActivity.this);
                    com.linuxbox.app.diagnostics.LogCenter.app(MainActivity.this,
                            "diagnostics exported: " + (z == null ? "failed" : z.getAbsolutePath()));
                }
            }, "lb-diag-export").start();
        }

        // 已经装好桌面就直接进桌面：点开图标＝进 Linux，这是这个 App 的核心体验
        if (Config.isInstalled(this) && Config.desktopCoreReady(this) && !enteredDesktop) {
            enteredDesktop = true;
            showHome();
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    enterDesktop(false);
                }
            }, 350);
        } else {
            showHome();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Config.loadPrefs(this);
        GestureConfig.load(this);
        applyWindow();
        if (page == PAGE_HOME && !busy) {
            showHome();
        }
        // 1.35.0（RT-004）：回到首页时按三层实测同步运行状态
        RuntimeManager.get(getApplicationContext()).syncStatusAsync(getApplicationContext());
    }

    /** 1.15.2：平板转过来就别让首页停在旧方向的信息上，直接按新方向重画 */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        Config.loadPrefs(this);
        if (page == PAGE_HOME && !busy) {
            showHome();
        }
    }

    private void applyWindow() {
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(Ui.BG);
        w.setNavigationBarColor(Ui.BG);
        w.getDecorView().setBackgroundColor(Ui.BG);
    }

    // ---------------------------------------------------------------- 首页

    private void showHome() {
        page = PAGE_HOME;
        bar = null;
        tvStatus = null;
        tvLog = null;
        logScroll = null;

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setVerticalScrollBarEnabled(false);
        sv.setFillViewport(true);

        LinearLayout col = Ui.column(this);
        int pad = Ui.dp(this, 18);
        col.setPadding(pad, Ui.dp(this, 22), pad, Ui.dp(this, 30));
        sv.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(header());
        col.addView(systemPicker());
        col.addView(primaryAction());
        col.addView(displayCard());
        col.addView(gestureCard());
        col.addView(softwareCard());
        col.addView(maintainCard());
        col.addView(footer());

        setContentView(sv);
    }

    private View header() {
        LinearLayout box = Ui.rowBox(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = Ui.dp(this, 18);
        box.setLayoutParams(blp);

        LinearLayout texts = Ui.column(this);
        TextView title = Ui.text(this, "掌上 Linux", 27f, Ui.TEXT, true);
        title.setLetterSpacing(-0.01f);
        texts.addView(title);

        OsFlavor f = Config.flavor();
        TextView sub = Ui.text(this, f.title() + " · " + f.desktop + " · " + f.pkg, 12.5f, Ui.SUB, false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(this, 3);
        sub.setLayoutParams(slp);
        texts.addView(sub);

        box.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(Ui.badge(this, "v" + Config.APP_VERSION, accent()));
        return box;
    }

    /** 三张系统卡：点击即切换，未装的提示去安装 */
    private View systemPicker() {
        LinearLayout wrap = Ui.column(this);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.bottomMargin = Ui.dp(this, 6);
        wrap.setLayoutParams(wlp);

        LinearLayout head = Ui.rowBox(this);
        head.addView(Ui.sectionLabel(this, "选择系统"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(Ui.text(this, "三套独立目录，随时切换", 11f, Ui.MUTED, false));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = Ui.dp(this, 8);
        head.setLayoutParams(hlp);
        wrap.addView(head);

        for (final OsFlavor f : OsFlavor.ALL) {
            wrap.addView(flavorCard(f));
        }
        return wrap;
    }

    private View flavorCard(final OsFlavor f) {
        boolean selected = f.id.equals(Config.flavorId());
        boolean installed = Config.installed(this, f);

        LinearLayout card = Ui.column(this);
        int ac = f.accentColor();
        card.setBackground(Ui.roundStroke(this, selected ? 0xFF161E29 : Ui.CARD, 22f,
                selected ? Ui.alpha(ac, 150) : Ui.STROKE));
        int p = Ui.dp(this, 16);
        card.setPadding(p, Ui.dp(this, 14), p, Ui.dp(this, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(this, 10);
        card.setLayoutParams(lp);

        LinearLayout top = Ui.rowBox(this);
        top.addView(Ui.dot(this, ac, 9));
        TextView name = Ui.text(this, f.name, 16.5f, Ui.TEXT, true);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = Ui.dp(this, 9);
        name.setLayoutParams(nlp);
        top.addView(name);

        TextView ver = Ui.text(this, f.version, 12f, Ui.MUTED, false);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = Ui.dp(this, 7);
        ver.setLayoutParams(vlp);
        top.addView(ver);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        if (selected) {
            top.addView(Ui.badge(this, "当前", ac));
        } else if (installed) {
            top.addView(Ui.badge(this, "已安装", Ui.OK));
        } else {
            top.addView(Ui.badge(this, f.pkg, Ui.MUTED));
        }
        // 1.13.0：装了桌面的系统，顺手标出这套是精简版还是完整版
        if (Config.desktopCoreReady(this, f)) {
            String mode = Config.desktopModeShort(this, f);
            TextView mb = Ui.badge(this, mode, "完整版".equals(mode) ? ac : Ui.SUB);
            LinearLayout.LayoutParams mbp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mbp.leftMargin = Ui.dp(this, 6);
            top.addView(mb, mbp);
        }
        card.addView(top);

        TextView tag = Ui.text(this, f.tagline, 12f, Ui.SUB, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(this, 7);
        tag.setLayoutParams(tlp);
        card.addView(tag);

        TextView meta = Ui.text(this, f.sizeText, 11f, Ui.MUTED, false);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Ui.dp(this, 3);
        meta.setLayoutParams(mlp);
        card.addView(meta);

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFlavor(f);
            }
        });
        return card;
    }

    private void pickFlavor(final OsFlavor f) {
        if (busy) {
            return;
        }
        if (f.id.equals(Config.flavorId())) {
            // 已经选中但还没装：点卡片就等于点安装
            if (!Config.installed(this, f)) {
                confirmInstall(f);
            }
            return;
        }
        if (Config.installed(this, f)) {
            // 已装过：直接切过去，不用重装
            LbDialog.confirm(this, f.accentColor(), "切换到 " + f.name,
                    "已检测到装好的 " + f.title() + "，切换后进入桌面就是这套系统。\n"
                            + "原来的系统会保留，随时可以切回来。",
                    "切换", new LbDialog.Result() {
                        @Override
                        public void onResult(int which) {
                            Config.setFlavorId(f.id);
                            Config.savePrefs(MainActivity.this);
                            // 1.35.0（RT-002）：只有确认停干净后才提示「已切换」，
                            // 停止失败由 afterStopListener 弹恢复框，不显示假成功
                            killDesktopProcesses(new Runnable() {
                                @Override
                                public void run() {
                                    enteredDesktop = false;
                                    showHome();
                                    toast("已切换到 " + f.name);
                                }
                            });
                        }
                    });
            return;
        }
        confirmInstall(f);
    }

    /** 确认安装某个系统（镜像说明 + 开始安装） */
    private void confirmInstall(final OsFlavor f) {
        if (busy) {
            return;
        }
        LbDialog.confirm(this, f.accentColor(), "安装 " + f.title(),
                f.tagline + "\n\n" + f.sizeText
                        + (f.bundledAsset != null ? "\n镜像已内置在安装包里，不消耗流量。" : "\n首次安装需要下载基座镜像（走国内镜像源）。")
                        + "\n装好后可以再一键装图形桌面。",
                "开始安装", new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        Config.setFlavorId(f.id);
                        Config.savePrefs(MainActivity.this);
                        startInstall(true, f);
                    }
                });
    }

    /** 主按钮：没装→安装；装了没桌面→装桌面；都好了→进桌面 */
    private View primaryAction() {
        LinearLayout box = Ui.column(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 4);
        blp.bottomMargin = Ui.dp(this, 14);
        box.setLayoutParams(blp);

        final OsFlavor f = Config.flavor();
        final boolean installed = Config.installed(this, f);
        final boolean desktop = Config.desktopCoreReady(this, f);

        String label;
        if (!installed) {
            label = "安装 " + f.name + " 系统";
        } else if (!desktop) {
            label = "安装图形桌面（" + f.name + "）";
        } else {
            label = "进入 " + f.name + " 桌面";
        }

        Button b = Ui.pill(this, label, true, f.accentColor(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!installed) {
                    confirmInstall(f);
                } else if (!desktop) {
                    chooseDesktopMode();
                } else {
                    enterDesktop(true);
                }
            }
        });
        box.addView(b);

        if (installed) {
            LinearLayout row = Ui.rowBox(this);
            Button t = Ui.chip(this, "打开终端", f.accentColor(), false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openTerminal();
                }
            });
            Button r = Ui.chip(this, "重装当前系统", f.accentColor(), false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmReinstall();
                }
            });
            row.addView(t);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
            r.setLayoutParams(rlp);
            row.addView(r);
            box.addView(row);
        }
        return box;
    }

    private View displayCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.sectionLabel(this, "桌面与外观"));

        card.addView(Ui.row(this, "分辨率", Config.geometryLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickGeometry();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "界面缩放", Config.dpiLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickScale();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "外观主题", Config.themeLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickTheme();
            }
        }));
        card.addView(Ui.divider(this));
        // 1.15.6：平板上的窗口尺寸适配——XFCE 默认给的新窗口只有 1074×818，占不满屏
        card.addView(Ui.row(this, "新窗口铺满", Config.autofitLabel(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAutofit();
            }
        }));
        return card;
    }

    /** 新窗口是否自动最大化（默认开；关掉就保持每个应用自己的默认窗口大小） */
    private void pickAutofit() {
        String[] names = {"打开（推荐）", "关闭"};
        LbDialog.builder(this, accent()).title("新窗口铺满")
                .message("打开后，桌面里新出现的应用主窗口会自动最大化铺满屏幕，"
                        + "对话框、计算器这类小窗口不受影响；已经手动还原过的窗口不会再被顶上去。"
                        + "改完回到桌面（或点桌面上方的「桌面」菜单 → 重排）即生效。")
                .singleChoice(names, Config.getAutofit() ? 0 : 1, new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        Config.setAutofit(which == 0);
                        Config.savePrefs(MainActivity.this);
                        Config.writeThemeToRootfs(MainActivity.this);
                        toast("新窗口铺满：" + (Config.getAutofit() ? "开" : "关"));
                        showHome();
                    }
                }).show();
    }

    /**
     * 触控手势卡片（1.12.0）：指针 / 双击 / 长按 三个快捷入口 + 完整的手势面板。
     * 面板内容与桌面里 ✋ 浮钮拉出来的是同一份（GesturePanel），改完写进 SharedPreferences，
     * 进桌面就直接生效。
     */
    private View gestureCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.sectionLabel(this, "触控手势"));

        card.addView(Ui.row(this, "指针模式", GestureConfig.pointerModeName(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickGesture("指针模式", GestureConfig.POINTER_MODES, GestureConfig.pointerMode,
                        new LbDialog.Result() {
                            @Override
                            public void onResult(int which) {
                                GestureConfig.pointerMode = which;
                                GestureConfig.save(MainActivity.this);
                                showHome();
                            }
                        });
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "双击", GestureConfig.doubleTapName(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickGesture("双击手势", GestureConfig.DOUBLE_NAMES, GestureConfig.doubleTapAction,
                        new LbDialog.Result() {
                            @Override
                            public void onResult(int which) {
                                GestureConfig.doubleTapAction = which;
                                GestureConfig.save(MainActivity.this);
                                showHome();
                            }
                        });
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "长按", GestureConfig.longPressName(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickGesture("长按手势", GestureConfig.LONG_NAMES, GestureConfig.longPressAction,
                        new LbDialog.Result() {
                            @Override
                            public void onResult(int which) {
                                GestureConfig.longPressAction = which;
                                GestureConfig.save(MainActivity.this);
                                showHome();
                            }
                        });
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "触控手势面板", "单击 · 双击 · 长按 · 多指",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openGesturePanelDialog();
                    }
                }));
        return card;
    }

    private void pickGesture(String title, String[] names, int current, LbDialog.Result r) {
        LbDialog.builder(this, accent()).title(title).singleChoice(names, current, r).show();
    }

    /** 首页弹窗版手势面板（与桌面浮层同一份 GesturePanel） */
    private void openGesturePanelDialog() {
        final GesturePanel panel = new GesturePanel(this, accent(), null);
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.62f);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxH, Ui.dp(this, 640))));
        sv.addView(panel, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LbDialog.builder(this, accent()).title("触控手势").content(sv)
                .ok("完成", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showHome();
                    }
                }).show();
    }

    private View softwareCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.sectionLabel(this, "软件"));
        final int n = Config.installedSoftwareCount(this);
        final int total = Config.software().length;

        card.addView(Ui.row(this, "桌面套件", Config.desktopSuiteSummary(this), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onDesktopSuiteClick();
            }
        }));
        card.addView(Ui.divider(this));
        // 1.14.0：Blender 3D 建模（Ubuntu / Mint 可装；CachyOS 的 Arch 源没有 → 引导切到 Ubuntu）
        card.addView(Ui.row(this, "Blender 3D 建模", Config.blenderSummary(this), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onBlenderClick();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "软件中心", n + " / " + total + " 已装", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSoftwareCenter();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "snap 说明", Config.flavor().isApt() ? "proot 限制" : "pacman 系统", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSnapInfo();
            }
        }));
        return card;
    }

    private View maintainCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.sectionLabel(this, "维护"));
        card.addView(Ui.row(this, "下载镜像", Config.orderedMirrors()[Config.getPreferredMirror()][0],
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        switchMirror();
                    }
                }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "设成默认桌面", "按 Home 键回 Linux", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openHomeSettings();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "导入本地镜像", "电脑下好拷到平板「下载」", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importArchive();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "导出安装日志", "", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportLog();
            }
        }));
        card.addView(Ui.divider(this));
        card.addView(Ui.row(this, "存储权限", hasStoragePermission() ? "已授权" : "未授权（点这里授权）",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (hasStoragePermission()) {
                            toast("存储权限已授权：导入镜像、导出日志都能用");
                        } else {
                            ensureStorage("存储权限", new Runnable() {
                                @Override
                                public void run() {
                                    showHome();
                                }
                            });
                        }
                    }
                }));
        return card;
    }

    private View footer() {
        TextView foot = Ui.text(this, "掌上Linux " + Config.APP_VERSION + " · " + Config.distroName()
                + "\n" + Build.MANUFACTURER + " " + Build.MODEL
                + " · Android " + Build.VERSION.RELEASE, 11f, 0xFF44505F, false);
        foot.setGravity(Gravity.CENTER);
        foot.setLineSpacing(Ui.dp(this, 3), 1f);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = Ui.dp(this, 10);
        foot.setLayoutParams(flp);
        return foot;
    }

    // ---------------------------------------------------------------- 安装页

    private void showSetup() {
        page = PAGE_SETUP;

        LinearLayout col = Ui.column(this);
        int pad = Ui.dp(this, 18);
        col.setPadding(pad, Ui.dp(this, 22), pad, Ui.dp(this, 20));

        col.addView(Ui.text(this, "正在安装 " + Config.distroName(), 21f, Ui.TEXT, true));
        TextView hint = Ui.text(this, "保持屏幕常亮、不要切到后台。安装过程大约需要几分钟。", 12f, Ui.SUB, false);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 5);
        hlp.bottomMargin = Ui.dp(this, 16);
        hint.setLayoutParams(hlp);
        col.addView(hint);

        LinearLayout pc = Ui.card(this);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 8));
        pc.addView(bar, blp);

        tvStatus = Ui.text(this, "准备中…", 12.5f, accent(), false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(this, 10);
        tvStatus.setLayoutParams(slp);
        pc.addView(tvStatus);
        col.addView(pc);

        // 1.32.0：启动过程默认只给进度条 + 一行状态，不给黑底等宽日志 ——
        // 那块东西看着就是个终端窗口，用户明确要求「启动系统时不要打开终端窗口」。
        // 需要排错时点「查看启动详情」展开，再点收起。
        logScroll = new ScrollView(this);
        logScroll.setBackground(Ui.roundStroke(this, Ui.CARD_SOFT, 18f, Ui.STROKE));
        logScroll.setVerticalScrollBarEnabled(false);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        llp.bottomMargin = Ui.dp(this, 10);
        logScroll.setLayoutParams(llp);
        tvLog = Ui.text(this, logText.toString(), 10.5f, 0xFF8E9BAE, false);
        tvLog.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvLog.setLineSpacing(Ui.dp(this, 2), 1f);
        logScroll.addView(tvLog);
        logScroll.setVisibility(View.GONE);
        col.addView(logScroll);

        final TextView logToggle = Ui.text(this, "查看启动详情", 12f, accent(), false);
        logToggle.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        LinearLayout.LayoutParams tglp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tglp.bottomMargin = Ui.dp(this, 8);
        logToggle.setLayoutParams(tglp);
        logToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = logScroll.getVisibility() != View.VISIBLE;
                logScroll.setVisibility(show ? View.VISIBLE : View.GONE);
                logToggle.setText(show ? "收起启动详情" : "查看启动详情");
                if (show) {
                    logScroll.post(new Runnable() {
                        @Override
                        public void run() {
                            logScroll.fullScroll(View.FOCUS_DOWN);
                        }
                    });
                }
            }
        });
        col.addView(logToggle);

        // 1.35.0（RT-003）：启动桌面时提供明确的用户取消入口（安装流程不显示）
        if (startInProgress) {
            cancelStartBtn = Ui.pill(this, "取消启动", false, accent(), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    cancelStart();
                }
            });
            LinearLayout.LayoutParams cbp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cbp.bottomMargin = Ui.dp(this, 8);
            cancelStartBtn.setLayoutParams(cbp);
            col.addView(cancelStartBtn);
        } else {
            cancelStartBtn = null;
        }

        Button back = Ui.pill(this, "返回", false, accent(), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) {
                    if (startInProgress) {
                        cancelStart();
                    } else {
                        toast("安装进行中，请稍候");
                    }
                    return;
                }
                showHome();
            }
        });
        col.addView(back);

        setContentView(col);
        renderLog();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && page == PAGE_SETUP) {
            if (busy) {
                if (startInProgress) {
                    cancelStart();
                } else {
                    toast("安装进行中，请稍候");
                }
            } else {
                showHome();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** 1.35.0（RT-003）：用户取消启动 —— 由 RuntimeManager 清理子进程后回调 USER_CANCELLED */
    private void cancelStart() {
        if (!busy || !startInProgress) {
            return;
        }
        final Context app = getApplicationContext();
        boolean sent = RuntimeManager.get(app).cancelCurrent(app);
        if (sent) {
            appendLog("正在取消启动，清理已创建的子进程…");
            progress(Math.max(bar == null ? 0 : bar.getProgress(), 10), "正在取消启动…");
            if (cancelStartBtn != null) {
                cancelStartBtn.setEnabled(false);
                cancelStartBtn.setText("正在取消…");
            }
        } else {
            toast("启动已接近完成，请稍候");
        }
    }

    // ---------------------------------------------------------------- 进入桌面

    private void enterDesktop(final boolean fromButton) {
        if (busy) {
            return;
        }
        if (!Config.isInstalled(this)) {
            if (fromButton) {
                toast("请先完成安装");
            }
            showHome();
            return;
        }
        if (!Config.desktopCoreReady(this)) {
            if (fromButton) {
                chooseDesktopMode();
            } else {
                showHome();
            }
            return;
        }
        busy = true;
        startInProgress = true;
        showSetup();
        appendLog("");
        appendLog("=== 进入 " + Config.distroName() + " 桌面（" + Config.geometryForScreen(this) + " / "
                + Config.dpiLabel() + " / 触控适配）===");
        Config.writeThemeToRootfs(this);
        // 已装好的老系统也要拿到最新的桌面脚本（大光标、触控尺寸、文件管理器自愈），
        // 不然升级 App 后只有重装系统才生效
        try {
            Installer.ensureAppLayer(this);
        } catch (Exception ignored) {
        }
        progress(6, "准备桌面环境");

        // 1.34.0（RT-002）：启动 / 复用 / 停旧桌面 / 等端口 / 写运行标记全部交给 RuntimeManager，
        // 首页这里只负责界面日志、进度与失败提示（文案与 1.33.7 保持一致）
        // 1.35.0（RT-001）：生命周期动作只在 RuntimeManager 的后台执行器里跑，这里不再 new Thread；
        // 回调已被切回主线程，监听器用弱引用持有界面，Activity 销毁后后台任务不会拖住它
        final RuntimeConfig cfg = RuntimeConfig.forScreen(this, 175);
        final WeakReference<MainActivity> self = new WeakReference<MainActivity>(this);
        final Context app = getApplicationContext();
        RuntimeManager.get(app).start(app, cfg, enterListener(self));
    }

    /** 1.35.0（RT-001）：静态工厂创建监听器 —— 匿名类不捕获 MainActivity.this，只拿弱引用 */
    private static RuntimeListener enterListener(final WeakReference<MainActivity> self) {
        return new RuntimeListener() {
            @Override
            public void onLog(String line) {
                MainActivity a = self.get();
                if (a != null) {
                    a.appendLog(line);
                }
            }

            @Override
            public void onProgress(int percent, String status) {
                MainActivity a = self.get();
                if (a != null) {
                    a.progress(percent, status);
                }
            }

            @Override
            public void onFinished(RuntimeResult r) {
                MainActivity a = self.get();
                if (a != null) {
                    a.onEnterDesktopResult(r);
                }
            }
        };
    }

    /** 1.35.0（RT-003）：进入桌面的结果（主线程回调；RuntimeManager 已保证线程） */
    private void onEnterDesktopResult(final RuntimeResult r) {
        startInProgress = false;
        if (RuntimeResult.CANCELLED.equals(r.code)) {
            // 被新的操作取代（切换系统 / 停止 / 重新启动）：界面交给新操作，不弹错误
            busy = false;
            if (page == PAGE_SETUP) {
                showHome();
            }
            return;
        }
        if (RuntimeResult.USER_CANCELLED.equals(r.code)) {
            busy = false;
            showHome();
            toast("已取消启动，桌面进程已清理");
            return;
        }
        if (r.ok) {
            busy = false;
            enteredDesktop = true;
            // 先把首页铺回底下，用户从桌面返回时不会停在进度页
            showHome();
            startActivity(new Intent(MainActivity.this, DesktopActivity.class));
            return;
        }
        busy = false;
        if (RuntimeResult.STOP_FAILED.equals(r.code) && r.state != null && r.state.isError()) {
            // RT-003：取消/超时后的残留清理失败，走 RT-002 的恢复入口
            onStopFailed(r);
            return;
        }
        if (RuntimeResult.TIMEOUT.equals(r.code)
                || RuntimeResult.TIMEOUT_LAUNCH.equals(r.code)
                || RuntimeResult.TIMEOUT_VNC.equals(r.code)
                || RuntimeResult.TIMEOUT_DESKTOP.equals(r.code)) {
            // 超时诊断：阶段、阈值、进程现场与容器日志尾已写 start-diagnostics.txt
            startTimeoutDiagnostics(new WeakReference<MainActivity>(this), getApplicationContext(), r);
        } else if (RuntimeResult.STALE_GEOMETRY.equals(r.code)) {
            showHome();
            LbDialog.info(this, accent(), "旧桌面还在运行",
                    "系统没能关掉上一次的桌面进程，所以新的 "
                            + Config.lastGeometry() + " 分辨率没有应用。\n\n"
                            + "再点一次「进入桌面」通常就会重来一遍；\n"
                            + "还不行就长按「打开终端」执行：\n"
                            + "sh /root/start-desktop.sh " + Config.lastGeometry()
                            + " " + Config.dpiValue());
        } else {
            appendLog("✗ 进入桌面失败：" + r.message);
            showHome();
            LbDialog.info(this, accent(), "进入桌面失败", r.message);
        }
    }

    /** 1.35.0（RT-003）：超时诊断（截 VNC 日志尾巴 + 阶段失败原因）在静态方法里起线程，不持有 Activity */
    private static void startTimeoutDiagnostics(final WeakReference<MainActivity> self,
                                                final Context app, final RuntimeResult r) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Handler main = new Handler(Looper.getMainLooper());
                try {
                    ProotShell.run(app,
                            "tail -25 /tmp/vnc.log 2>/dev/null",
                            new ProotShell.LineListener() {
                                @Override
                                public void onLine(final String line) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            MainActivity a = self.get();
                                            if (a != null) {
                                                a.appendLog(line);
                                            }
                                        }
                                    });
                                }
                            });
                } catch (Exception ignored) {
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        MainActivity a = self.get();
                        if (a == null) {
                            return;
                        }
                        a.showHome();
                        LbDialog.info(a, a.accent(), "桌面没起来",
                                (r == null ? "桌面服务在规定时间内没有响应。" : r.message)
                                        + "\n\n诊断已保存到 files/linux/logs/start-diagnostics.txt。\n"
                                        + "可在「打开终端」里执行：\n"
                                        + "sh /root/start-desktop.sh\n查看具体报错。");
                    }
                });
            }
        }, "linuxbox-diag").start();
    }

    /**
     * 1.34.0：保留这个入口给「切换系统 / 重新安装 / Blender 引导切系统」使用。
     * 语义与 1.33.7 一致（收桌面进程 + 三套系统的 proot 会话 + 清 runningFlavor），
     * 但实现统一收到 RuntimeManager.stopAll()，不再在首页维护一份重复的 kill 脚本。
     *
     * 1.35.0（RT-001）：stopAll 改为异步提交到运行时后台执行器，不再在主线程阻塞；
     * 需要等停完再做下一步的调用方用带 after 的版本（after 在主线程回调）。
     */
    private void killDesktopProcesses() {
        killDesktopProcesses(null);
    }

    private void killDesktopProcesses(final Runnable after) {
        final Context app = getApplicationContext();
        RuntimeManager.get(app).stopAll(app, afterStopListener(
                new WeakReference<MainActivity>(this), after));
    }

    /** 1.35.0（RT-001 / RT-002）：静态工厂，不捕获 Activity；停止失败时不执行后续动作 */
    private static RuntimeListener afterStopListener(final WeakReference<MainActivity> self,
                                                     final Runnable after) {
        return new RuntimeListener() {
            @Override
            public void onFinished(RuntimeResult r) {
                MainActivity a = self.get();
                if (a == null || RuntimeResult.CANCELLED.equals(r.code)) {
                    return;
                }
                if (!r.ok) {
                    a.onStopFailed(r);
                    return;
                }
                if (after != null) {
                    after.run();
                }
            }
        };
    }

    /** 1.35.0（RT-002）：停止失败（ERROR）不按「已停止」继续切换 / 安装，提供恢复入口 */
    private void onStopFailed(final RuntimeResult r) {
        busy = false;
        startInProgress = false;
        showHome();
        final WeakReference<MainActivity> self = new WeakReference<MainActivity>(this);
        LbDialog.confirm(this, accent(), "停止未完成",
                "桌面或 proot 进程仍有残留，状态已标记为「状态异常」，不能按已停止继续。\n"
                        + r.message + "\n\n"
                        + "诊断已保存到 stop-diagnostics.txt。点「清理并恢复」将强制清理残留，"
                        + "再按当前系统重新进入桌面。",
                "清理并恢复", new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        MainActivity a = self.get();
                        if (a == null) {
                            return;
                        }
                        Context app = a.getApplicationContext();
                        RuntimeManager.get(app).recover(app,
                                RuntimeConfig.forScreen(a, 175), recoverListener(self));
                    }
                });
    }

    /** 1.35.0（RT-002）：异常恢复结果（主线程，弱引用持有界面） */
    private static RuntimeListener recoverListener(final WeakReference<MainActivity> self) {
        return new RuntimeListener() {
            @Override
            public void onFinished(RuntimeResult r) {
                MainActivity a = self.get();
                if (a == null || RuntimeResult.CANCELLED.equals(r.code)) {
                    return;
                }
                if (r.ok) {
                    a.enteredDesktop = true;
                    a.showHome();
                    a.startActivity(new Intent(a, DesktopActivity.class));
                } else {
                    LbDialog.info(a, a.accent(), "恢复未完成",
                            r.message + "\n\n诊断信息已保存到 files/linux/logs/stop-diagnostics.txt");
                }
            }
        };
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }

    /** 装图形桌面前先选装法（1.13.0）：精简版 / 完整版。 */
    private void chooseDesktopMode() {
        chooseDesktopMode(false);
    }

    /**
     * 精简 / 完整 二选一弹窗（两张选项卡直接就是动作，点哪张就按哪种来，不用再点「确定」）。
     * upgrade=false：还没装桌面，选完开始装；
     * upgrade=true ：已经有精简桌面（或 1.12 及以前装的没有记录），精简卡标「当前」，点完整卡＝补装成完整版。
     */
    private void chooseDesktopMode(final boolean upgrade) {
        if (busy) {
            return;
        }
        final OsFlavor f = Config.flavor();
        final boolean apt = f.isApt();
        final LbDialog[] holder = new LbDialog[1];
        LinearLayout body = Ui.column(this);

        body.addView(modeOption("精简版",
                upgrade ? "当前" : "约 400 MB · 10–20 分钟",
                "XFCE 桌面 + Dock + 文件管理器 + 终端 + 中文环境 + 软件中心 / 软件商城。\n"
                        + "先快速进桌面；浏览器、办公、影音、VS Code 以后要用再在软件商城里按需装。",
                upgrade ? "✓ 正在使用精简版" : "选精简版 →",
                f.accentColor(), !upgrade, new Runnable() {
                    @Override
                    public void run() {
                        if (holder[0] != null) {
                            holder[0].dismiss();
                        }
                        if (upgrade) {
                            // 老系统（1.12 及以前）没有套件记录：点「精简版」就等于确认它，顺手补上记录
                            Config.setDesktopMode(MainActivity.this, f, Config.DESKTOP_MODE_LITE);
                            toast("当前是精简版；要完整版就点「升级为完整版」");
                            showHome();
                        } else {
                            startDesktopInstall(false, false);
                        }
                    }
                }));

        body.addView(modeOption("完整版",
                upgrade ? "补装约 0.6–0.9 GB · 10–40 分钟" : "约 1.0–1.3 GB · 30–60 分钟",
                "精简版全部 + 常用软件一次装齐：\n"
                        + (apt ? "浏览器 Epiphany、LibreOffice 办公（写/表/演示）、GIMP 修图、Inkscape、VLC 播放、"
                        : "Chromium 浏览器、LibreOffice 办公（写/表/演示）、GIMP 修图、Inkscape、VLC 播放、")
                        + "Audacity、截图、计算器、归档、输入法 fcitx5，再装 VS Code（含 Python 扩展与中文包）。\n"
                        + "开箱即用，适合把平板当电脑用。",
                upgrade ? "升级为完整版 →" : "选完整版 →",
                f.accentColor(), upgrade, new Runnable() {
                    @Override
                    public void run() {
                        if (holder[0] != null) {
                            holder[0].dismiss();
                        }
                        startDesktopInstall(true, upgrade);
                    }
                }));

        holder[0] = LbDialog.builder(this, f.accentColor())
                .title(upgrade ? "桌面套件 · " + f.name : "安装图形桌面")
                .message(upgrade
                        ? "当前是精简版（只有桌面本体）。补装成完整版会把常用软件和 VS Code 加上，已有的桌面和文件不会动。"
                        : "同一套 " + f.name + "，两种装法，装完都能进桌面（文件管理器、终端、中文、软件中心都在）。走国内镜像源。")
                .content(body)
                .noOk()
                .cancel("取消")
                .show();
    }

    /** 弹窗里的一张装法选项卡 */
    private View modeOption(String title, String tag, String desc, String action, int accent,
                            boolean highlight, final Runnable onClick) {
        LinearLayout card = Ui.column(this);
        GradientDrawable bg = Ui.round(this, highlight ? Ui.alpha(accent, 22) : 0x0AFFFFFF, 18f);
        bg.setStroke(Ui.dp(this, 1), highlight ? Ui.alpha(accent, 140) : Ui.STROKE);
        card.setBackground(bg);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(this, 10);
        card.setLayoutParams(lp);

        LinearLayout top = Ui.rowBox(this);
        top.addView(Ui.text(this, title, 16f, Ui.TEXT, true));
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        top.addView(Ui.badge(this, tag, accent));
        card.addView(top);

        TextView d = Ui.text(this, desc, 12.5f, Ui.SUB, false);
        d.setLineSpacing(Ui.dp(this, 3), 1f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = Ui.dp(this, 8);
        d.setLayoutParams(dlp);
        card.addView(d);

        TextView a = Ui.text(this, action, 13.5f, accent, true);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = Ui.dp(this, 10);
        a.setLayoutParams(alp);
        card.addView(a);

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onClick.run();
            }
        });
        return card;
    }

    /**
     * 开始装桌面。full=false 精简版；full=true 完整版。
     * upgrade=true 表示系统里已经有精简桌面，这次只是补装成完整版（装完留在首页）。
     */
    private void startDesktopInstall(boolean full, boolean upgrade) {
        if (busy) {
            return;
        }
        busy = true;
        desktopUpgrade = upgrade;
        showSetup();
        installer = new Installer(MainActivity.this, MainActivity.this);
        installer.startDesktop(MainActivity.this, full);
    }

    /** 首页「桌面套件」行：未装桌面→去选装法；精简→升级完整版；完整→告知已齐 */
    private void onDesktopSuiteClick() {
        if (busy) {
            return;
        }
        final OsFlavor f = Config.flavor();
        if (!Config.installed(this, f)) {
            toast("先装系统：装图形桌面时会让你选精简版还是完整版");
            return;
        }
        if (!Config.desktopCoreReady(this, f)) {
            chooseDesktopMode(false);
            return;
        }
        boolean full = Config.DESKTOP_MODE_FULL.equals(Config.desktopModeOf(this, f));
        if (full && Config.vscodeInstalled(this, f)) {
            LbDialog.info(this, f.accentColor(), "已是完整版",
                    "当前 " + f.name + " 装的是完整版：浏览器、LibreOffice 办公、GIMP、Inkscape、VLC、截图、"
                            + "计算器、输入法、Git / Python 与 VS Code 都在。\n"
                            + "还缺什么，可以在「软件中心」或桌面里的「软件商城」单独装。");
            return;
        }
        // 精简版（或 1.12 及以前没有记录的）：打开同一张精简 / 完整弹窗，精简卡标「当前」
        chooseDesktopMode(true);
    }

    private void openTerminal() {
        try {
            startActivity(new Intent(this, TerminalActivity.class));
        } catch (Exception e) {
            toast("终端打不开：" + e.getMessage());
        }
    }

    private void openHomeSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_HOME_SETTINGS));
            toast("把「掌上Linux」设为默认桌面，按 Home 键就会回到 Linux");
        } catch (Exception e) {
            toast("这台设备没有桌面设置入口，可在系统设置 → 应用 → 默认应用里修改");
        }
    }

    // ---------------------------------------------------------------- 安装

    private void startInstall(boolean force, final OsFlavor f) {
        if (busy) {
            return;
        }
        busy = true;
        showSetup();
        // 1.35.0（RT-001）：停止动作异步执行（原先在主线程同步等 8~12 秒），停完再开始安装；
        // 回调里只通过弱引用取界面，不把 Activity 强引用留在后台操作里
        killDesktopProcesses(afterStopInstall(new WeakReference<MainActivity>(this), f, force));
    }

    private static Runnable afterStopInstall(final WeakReference<MainActivity> self,
                                             final OsFlavor f, final boolean force) {
        return new Runnable() {
            @Override
            public void run() {
                MainActivity a = self.get();
                if (a == null) {
                    return;
                }
                a.installer = new Installer(a, a);
                a.installer.start(f, force);
            }
        };
    }

    @Override
    public void log(final String line) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                appendLog(line);
            }
        });
    }

    @Override
    public void progress(final int percent, final String status) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (bar != null) {
                    bar.setProgress(percent);
                }
                if (tvStatus != null) {
                    tvStatus.setText(status + "  " + percent + "%");
                    tvStatus.setTextColor(percent >= 100 ? Ui.OK : accent());
                }
            }
        });
    }

    @Override
    public void done(final boolean ok, final String message) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                busy = false;
                if (ok) {
                    if (softwareTask) {
                        softwareTask = false;
                        toast(message);
                        showHome();
                        return;
                    }
                    // 精简版升级为完整版：桌面本来就在，装完留在首页（刷新「桌面套件」一行）
                    if (desktopUpgrade) {
                        desktopUpgrade = false;
                        toast(message);
                        showHome();
                        return;
                    }
                    // 系统装好但没有桌面 → 直接引导装桌面（选精简 / 完整）；都好了 → 进桌面
                    if (!Config.desktopCoreReady(MainActivity.this)) {
                        showHome();
                        LbDialog.confirm(MainActivity.this, accent(), "系统已就绪",
                                Config.distroName() + " 安装完成。\n要现在安装图形桌面吗？下一步可以选「精简版」或「完整版」。",
                                "选装法装桌面", new LbDialog.Result() {
                                    @Override
                                    public void onResult(int which) {
                                        chooseDesktopMode();
                                    }
                                });
                    } else {
                        toast(message);
                        enterDesktop(false);
                    }
                } else {
                    desktopUpgrade = false;
                    showHome();
                    LbDialog.confirm(MainActivity.this, accent(), "安装没有完成", message
                                    + "\n\n可以换一个下载镜像后重试，具体步骤都在日志里。",
                            "看日志", new LbDialog.Result() {
                                @Override
                                public void onResult(int which) {
                                    showSetup();
                                }
                            });
                }
            }
        });
    }

    /** 安装时保持屏幕不睡，否则后台被杀 */
    @SuppressWarnings("unused")
    private PowerManager.WakeLock lock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "linuxbox:ui");
        wl.acquire(60 * 60 * 1000L);
        return wl;
    }

    // ---------------------------------------------------------------- 软件中心

    private void openSoftwareCenter() {
        if (!Config.isInstalled(this)) {
            toast("请先安装系统");
            return;
        }
        final String[][] table = Config.software();
        final String[] names = new String[table.length];
        final boolean[] picks = new boolean[table.length];
        for (int i = 0; i < table.length; i++) {
            boolean on = Config.isSoftwareInstalled(this, i);
            picks[i] = false;
            names[i] = table[i][0] + (on ? "（已装）" : "");
        }
        final int[] count = {0};
        LbDialog.builder(this, accent())
                .title("软件中心")
                .message("点选要装的软件，再点「安装所选」。全部走国内镜像源的 " + Config.flavor().pkg + " 包。")
                .multiChoice(names, picks, new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        count[0] = 0;
                        for (boolean p : picks) {
                            if (p) {
                                count[0]++;
                            }
                        }
                    }
                })
                .ok("安装所选", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        StringBuilder pkgs = new StringBuilder();
                        StringBuilder labels = new StringBuilder();
                        int n = 0;
                        for (int i = 0; i < table.length; i++) {
                            if (picks[i]) {
                                pkgs.append(table[i][1]).append(' ');
                                labels.append(table[i][0]).append(' ');
                                n++;
                            }
                        }
                        if (n == 0) {
                            toast("没有选中任何软件");
                            return;
                        }
                        installPackages(pkgs.toString().trim(), "安装 " + n + " 个软件");
                    }
                })
                .show();
    }

    /**
     * 首页「Blender 3D 建模」行（1.14.0）。
     * Ubuntu / Mint（apt 源里有 arm64 官方包 5.0.1）→ 没装就问一句再装；
     * CachyOS（Arch Linux ARM 源里没有 blender）→ 说明并引导一键切到装好的 Ubuntu。
     */
    private void onBlenderClick() {
        if (busy) {
            return;
        }
        final OsFlavor f = Config.flavor();
        if (!Config.installed(this, f)) {
            toast("先装系统：装好 Ubuntu 或 Linux Mint 后就能装 Blender");
            return;
        }
        if (Config.blenderInstalled(this)) {
            LbDialog.info(this, accent(), "Blender 已装好",
                    "进入桌面后，桌面上的「Blender 3D」图标、底部 Dock 的橙色 Blender 图标、"
                            + "或者软件商城里的「打开」按钮，都能启动它。\n\n"
                            + "首次打开前已自动设好：中文界面、1.25 倍界面缩放（平板屏幕上字不会太小）、"
                            + "跳过启动画面、开启「模拟三键鼠标」（按住控制条上的 Alt 再拖动 = 中键旋转视图）。\n\n"
                            + "旋转视图也可以在桌面右下角的「手势」面板里把「双指轻点」改成「中键单击」。");
            return;
        }
        if (!Config.blenderSupported()) {
            final OsFlavor ub = OsFlavor.UBUNTU;
            String tail;
            if (Config.installed(this, ub)) {
                tail = "这台平板上已经装好 Ubuntu 26.04，切过去就能装 Blender，CachyOS 原样保留、随时切回。";
            } else {
                tail = "需要先装 Ubuntu 26.04（内置镜像），装好后就能装 Blender。";
            }
            LbDialog.confirm(this, f.accentColor(), "Blender 3D 建模",
                    "CachyOS 用的是 Arch Linux ARM 源，官方仓库里没有 Blender 的 arm64 包，"
                            + "在这套系统里 apt / pacman 都装不到它。\n\n"
                            + "在掌上Linux 里，Blender 5.0.1（arm64 官方包，约 380 MB）装在 Ubuntu / Linux Mint 系统里。\n\n"
                            + tail,
                    Config.installed(this, ub) ? "切到 Ubuntu" : "安装 Ubuntu", new LbDialog.Result() {
                        @Override
                        public void onResult(int which) {
                            if (Config.installed(MainActivity.this, ub)) {
                                Config.setFlavorId(ub.id);
                                Config.savePrefs(MainActivity.this);
                                killDesktopProcesses(new Runnable() {
                                    @Override
                                    public void run() {
                                        enteredDesktop = false;
                                        showHome();
                                        toast("已切到 Ubuntu：再点「Blender 3D 建模」就能装");
                                    }
                                });
                            } else {
                                confirmInstall(ub);
                            }
                        }
                    });
            return;
        }
        LbDialog.confirm(this, f.accentColor(), "安装 Blender 3D 建模",
                "Blender 5.0.1（arm64 官方包，apt 源，阿里云镜像）约 380 MB，安装约 5–10 分钟。\n\n"
                        + "装完桌面会出现「Blender 3D」图标、Dock 多一个橙色 Blender 图标，"
                        + "并自动配好中文界面与平板缩放。\n\n"
                        + "这台平板没有 GPU 直通，Blender 走 Mesa llvmpipe 软件渲染：建模、雕刻、"
                        + "材质节点都能用，复杂场景会慢一些；出图建议用 Cycles（CPU）渲染。",
                "开始安装", new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        installPackages("blender", "安装 Blender 3D 建模");
                    }
                });
    }

    private void installPackages(final String pkgs, final String label) {
        if (busy) {
            return;
        }
        if (!Config.isInstalled(this)) {
            toast("请先安装系统");
            return;
        }
        busy = true;
        softwareTask = true;
        showSetup();
        appendLog("=== " + label + " ===");
        installer = new Installer(this, this);
        installer.installSoftware(pkgs, label, new Installer.Callback() {
            @Override
            public void log(final String line) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        appendLog(line);
                    }
                });
            }

            @Override
            public void progress(final int percent, final String status) {
                MainActivity.this.progress(percent, status);
            }

            @Override
            public void done(final boolean ok, final String message) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        softwareTask = false;
                        toast(ok ? label + "完成" : label + "失败：" + message);
                        showHome();
                    }
                });
            }
        });
    }

    private void showSnapInfo() {
        final OsFlavor f = Config.flavor();
        String msg;
        if (f.isApt()) {
            msg = "snapd 在这套系统里装不了：snap 需要挂载 squashfs 镜像并加载 AppArmor 配置，"
                    + "而 proot 容器没有 mount 权限，装包会停在\n"
                    + "  cannot mount squashfs image / failed to setup loop device\n\n"
                    + "所以 App 里提供了「snap 兼容层」：把常见的 snap 名字（如 firefox、code）映射到同功能的 "
                    + f.pkg + " 包，命令一样用，软件照装。\n普通 Linux 软件请直接用 " + f.pkg + "。";
        } else {
            msg = f.name + " 是 pacman 系。Arch 生态本来就不用 snap，官方软件仓库 + AUR 就够用，"
                    + "所以这条系统上没有 snap 兼容层。\n装软件：pacman -S 包名";
        }
        LbDialog.info(this, accent(), "关于 snap", msg);
    }

    // ---------------------------------------------------------------- 设置

    private void pickGeometry() {
        int n = Config.GEOMETRY_MODES.length;
        String[] names = new String[n + 1];
        names[0] = "自动匹配本机（推荐）";
        for (int i = 0; i < n; i++) {
            names[i + 1] = Config.GEOMETRY_MODES[i][0];
        }
        int sel = Config.isAutoScreen() ? 0 : Config.getGeometryMode() + 1;
        LbDialog.builder(this, accent()).title("桌面分辨率")
                .message("自动模式按这台平板的长边挑分辨率，并让 DPI 等比跟随："
                        + "屏幕越细越清晰、字也不会变小。改完下次进桌面生效。")
                .singleChoice(names, sel, new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        if (which == 0) {
                            Config.setAutoScreen(true);
                        } else {
                            Config.setAutoScreen(false);
                            Config.setGeometryMode(which - 1);
                        }
                        Config.savePrefs(MainActivity.this);
                        toast("分辨率：" + Config.geometryLabel());
                        showHome();
                    }
                }).show();
    }

    private void pickScale() {
        String[] names = new String[Config.UI_SCALES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = Config.UI_SCALES[i][0];
        }
        LbDialog.builder(this, accent()).title("界面缩放")
                .message("默认「自动」会跟着分辨率走（1920 档给 144dpi、1600 档给 120dpi）。"
                        + "手动选一档就会关掉自动，适合觉得字太大或太小时微调。")
                .singleChoice(names, Config.getUiScale(), new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        Config.setAutoScreen(false);
                        Config.setUiScale(which);
                        Config.savePrefs(MainActivity.this);
                        toast("界面缩放：" + Config.uiScaleLabel());
                        showHome();
                    }
                }).show();
    }

    private void pickTheme() {
        String[] names = new String[Config.THEMES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = Config.THEMES[i][0];
        }
        LbDialog.builder(this, accent()).title("外观主题")
                .message("主题会写到桌面环境里，下次进桌面直接生效。")
                .singleChoice(names, Config.getThemeMode(), new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        Config.setThemeMode(which);
                        Config.savePrefs(MainActivity.this);
                        toast("主题：" + Config.themeLabel());
                        showHome();
                    }
                }).show();
    }

    private void switchMirror() {
        final String[][] ms = Config.orderedMirrors();
        String[] names = new String[ms.length];
        for (int i = 0; i < ms.length; i++) {
            names[i] = ms[i][0];
        }
        LbDialog.builder(this, accent()).title("下载镜像")
                .message("系统镜像全部走国内镜像，按顺序尝试；某个源慢就换一个。")
                .singleChoice(names, Config.getPreferredMirror(), new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        Config.setPreferredMirror(which);
                        Config.savePrefs(MainActivity.this);
                        toast("首选镜像：" + ms[which][0]);
                        showHome();
                    }
                }).show();
    }

    /** 从平板「下载」目录导入镜像：配合电脑上的 Motrix / 浏览器下载 */
    private void importArchive() {
        final OsFlavor f = Config.flavor();
        ensureStorage("导入本地镜像", new Runnable() {
            @Override
            public void run() {
                toast("正在查找 " + f.baseFile + " …");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String r = installer.importFromDownload(f);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (r != null) {
                                    toast("导入成功：" + r);
                                    showHome();
                                } else {
                                    toast("没找到 " + f.baseFile + "（放平板的 下载/ 目录下）");
                                }
                            }
                        });
                    }
                }).start();
            }
        });
    }

    // ---------------- 平板存储授权 ----------------

    private static final int REQ_STORAGE = 1001;
    /** 授权通过后要接着做的事 */
    private Runnable pendingAfterStorage;

    /**
     * 读写平板「下载」目录属于共享存储，需要系统授权（Linux 桌面本身跑在 App 私有目录里，
     * 不需要这个权限）。授权只在这两件事上才问，不授权也能正常用桌面。
     */
    private void ensureStorage(final String what, final Runnable then) {
        if (hasStoragePermission()) {
            then.run();
            return;
        }
        LbDialog.builder(this, accent())
                .title("需要平板存储权限")
                .message("「" + what + "」要读写平板的「下载」目录，需要你授权存储权限。\n"
                        + "只有这一项需要它；Linux 桌面本身跑在 App 私有目录里，不需要任何权限。")
                .cancel("暂不")
                .ok("去授权", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pendingAfterStorage = then;
                        if (Build.VERSION.SDK_INT >= 23) {
                            requestPermissions(new String[]{
                                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                    android.Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
                        } else {
                            pendingAfterStorage.run();
                            pendingAfterStorage = null;
                        }
                    }
                })
                .show();
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_STORAGE) {
            return;
        }
        if (hasStoragePermission()) {
            toast("已授权存储权限");
            if (pendingAfterStorage != null) {
                pendingAfterStorage.run();
            }
        } else {
            toast("没有存储权限：这次先跳过，桌面照常能用");
        }
        pendingAfterStorage = null;
    }

    private void exportLog() {
        ensureStorage("导出安装日志", new Runnable() {
            @Override
            public void run() {
                writeLogFile();
            }
        });
    }

    private void writeLogFile() {
        String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?";
        String header = "掌上Linux " + Config.APP_VERSION + " 日志\n"
                + "设备：" + Build.MANUFACTURER + " " + Build.MODEL
                + "  Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + "  ABI " + abi + "\n"
                + "系统：" + Config.distroName() + "  分辨率：" + Config.geometryForScreen(this)
                + "  DPI：" + Config.dpiValue() + "\n"
                + "filesDir：" + getFilesDir().getAbsolutePath() + "\n\n";
        File dir = new File("/storage/emulated/0/Download");
        if (!dir.exists() || !dir.canWrite()) {
            dir = getExternalFilesDir(null);
        }
        if (dir == null) {
            dir = getFilesDir();
        }
        File f = new File(dir, "linuxbox-log.txt");
        try {
            java.io.FileOutputStream os = new java.io.FileOutputStream(f);
            os.write((header + logText).getBytes("UTF-8"));
            os.close();
            toast("日志已导出：" + f.getAbsolutePath());
        } catch (Exception e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    /** 只删当前这套系统的目录，其他系统保留 */
    private void confirmReinstall() {
        final OsFlavor f = Config.flavor();
        LbDialog.confirm(this, Ui.DANGER, "重装 " + f.name,
                "将清空 " + f.name + " 的系统目录和它的镜像包，然后重新安装。\n"
                        + "另外两套系统的数据与平板本身的数据不会动。",
                "删除并重装", new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        busy = true;
                        showSetup();
                        appendLog("正在清理 " + f.name + " 旧环境…");
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    // 1.35.0（INS-001）：路径守卫 + 清空复检；未清空立即中止
                                    Installer.clearRootfsForReinstall(MainActivity.this, f);
                                    File arc = Config.rootfsArchive(MainActivity.this, f);
                                    if (arc != null && arc.exists()) {
                                        //noinspection ResultOfMethodCallIgnored
                                        arc.delete();
                                    }
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            busy = false;
                                            appendLog("清理完成，开始重新安装。");
                                            startInstall(true, f);
                                        }
                                    });
                                } catch (final Exception e) {
                                    final String reason = e.getMessage() == null
                                            ? e.getClass().getSimpleName() : e.getMessage();
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            busy = false;
                                            appendLog("✗ 清理失败，已中止重装：" + reason);
                                            LbDialog.info(MainActivity.this, Ui.DANGER,
                                                    "清理失败，已中止安装",
                                                    "旧系统目录未能清空，为避免新旧文件混合，已停止重装。\n\n" + reason);
                                        }
                                    });
                                }
                            }
                        }).start();
                    }
                });
    }

    // ---------------------------------------------------------------- 日志

    private void renderLog() {
        if (tvLog != null) {
            tvLog.setText(logText.toString());
        }
    }

    private void appendLog(final String line) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    appendLog(line);
                }
            });
            return;
        }
        logText.append(line).append('\n');
        if (logText.length() > 80000) {
            logText.delete(0, logText.length() - 50000);
        }
        if (tvLog != null) {
            tvLog.setText(logText.toString());
        }
        final ScrollView ls = logScroll;
        if (ls != null) {
            ls.post(new Runnable() {
                @Override
                public void run() {
                    ls.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
