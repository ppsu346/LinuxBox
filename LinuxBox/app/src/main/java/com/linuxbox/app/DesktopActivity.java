package com.linuxbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import java.io.File;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.linuxbox.app.runtime.RuntimeConfig;
import com.linuxbox.app.runtime.RuntimeListener;
import com.linuxbox.app.runtime.RuntimeManager;
import com.linuxbox.app.runtime.RuntimeResult;

import java.io.File;
import java.lang.ref.WeakReference;

/**
 * Ubuntu 桌面本体：全屏显示 XFCE，控件默认全部隐藏，看起来就是一台 Linux 平板。
 *
 * 操作：
 *   单指拖动 = 移动鼠标，轻点 = 左键，长按 = 右键
 *   双指轻点 = 呼出/收起控制条
 *   从屏幕最顶部下滑 = 呼出控制条
 */
public class DesktopActivity extends Activity implements VncClient.Listener {

    private static final int KEY_ESC = 0xFF1B;
    private static final int KEY_TAB = 0xFF09;
    private static final int KEY_RETURN = 0xFF0D;
    private static final int KEY_BACKSPACE = 0xFF08;
    private static final int KEY_DELETE = 0xFFFF;
    private static final int KEY_HOME = 0xFF50;
    private static final int KEY_LEFT = 0xFF51;
    private static final int KEY_UP = 0xFF52;
    private static final int KEY_RIGHT = 0xFF53;
    private static final int KEY_DOWN = 0xFF54;
    private static final int KEY_PAGE_UP = 0xFF55;
    private static final int KEY_PAGE_DOWN = 0xFF56;
    private static final int KEY_END = 0xFF57;
    private static final int KEY_CTRL_L = 0xFFE3;
    private static final int KEY_INSERT = 0xFF63;
    private static final int KEY_SHIFT_L = 0xFFE1;
    private static final int KEY_ALT_L = 0xFFE9;

    private static final int BG = 0xFF0B0E13;
    private static final int ACCENT = 0xFFF88825;

    private VncClient client;
    private DesktopView view;
    private FlowRow bar;
    private TextView tip;
    private TextView kbButton;
    private TextView gestureButton;
    private TextView gestureHud;
    /** 1.20.0：桌面声音是否开（控制条「声音」切换） */
    private boolean soundOn = true;
    private View imeView;
    private FrameLayout rootView;
    private View gestureOverlay;
    private GesturePanel desktopGesturePanel;
    private boolean gesturePanelVisible = false;
    private InputMethodManager imm;

    private boolean ctrlDown = false;
    private boolean altDown = false;
    private boolean reconnecting = false;
    private boolean destroyed = false;
    private boolean barVisible = false;
    private boolean sizeTipShown = false;
    /** 平板软键盘是否正在显示（IME 直通模式） */
    private boolean keyboardOn = false;
    /** 1.15.5：上一次看到的屏幕方向，用来判断是不是真的转了屏 */
    private boolean lastPortrait = false;
    /** 1.15.5：正在按新方向重建桌面——期间屏蔽断线自动重连，免得两个 VNC 会话互相顶 */
    private boolean rebuilding = false;
    /** 1.25.0：返回键第一次按下时"上膛"，4 秒内再按一次才真的退回首页 */
    private long backArmedAt = 0;
    /** 1.25.1：首帧还没铺开（桌面正在启动），转屏请求先排队 */
    private transient boolean startupPending = true;
    private Boolean pendingPortraitRebuild = null;
    /** 1.25.1：重建已等到端口、进入"铺开画面"阶段（兜底计时器据此判断要不要救） */
    private volatile boolean paintPhase = false;
    private View rebuildCard;
    private TextView rebuildTitle;
    private TextView rebuildSub;
    /** 1.16.0：平板日常是「切走看一眼别的 App 再回来」，回来黑屏等于白干 */
    private long pausedAt = 0;
    private int errCount = 0;
    private int stallHits = 0;
    /** 1.17.0：上次看到的「平板存储」授权状态，用来识别用户刚从设置页打开开关 */
    private boolean storageWasOk = false;
    /** 1.25.3：本次启动的时刻，用来给 startupPending 上到期时间，别让它永远挂着 */
    private long startupAt = 0;

    /**
     * 1.25.3：方向巡检。
     * 平板上实测过两次「转了屏但桌面还是竖屏画布、左右两条大黑边」：
     * 一次是启动中立刻转屏（转屏请求排队后没被补做），一次是转屏事件被吞。
     * 与其继续猜事件为什么丢，这里直接拿事实对齐：容器里记录的 geom（桌面真正用的分辨率）
     * 和当前该有的分辨率不一致，就自己重建一次。
     */
    private final Runnable geomWatch = new Runnable() {
        @Override
        public void run() {
            ensureGeometryMatches();
            if (!destroyed) {
                bg.postDelayed(this, 4000);
            }
        }
    };

    private final android.os.Handler bg =
            new android.os.Handler(android.os.Looper.getMainLooper());

    private final Runnable hideTip = new Runnable() {
        @Override
        public void run() {
            if (tip != null) {
                tip.animate().alpha(0f).setDuration(220).start();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        applyImmersive(true);

        GestureConfig.load(this);
        rootView = new FrameLayout(this);
        FrameLayout root = rootView;
        root.setBackgroundColor(BG);

        // 桌面画布满屏，不再让出工具条高度
        view = new DesktopView();
        root.addView(view, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 底部提示胶囊：短暂显示后自动淡出
        tip = new TextView(this);
        tip.setTextColor(0xFFFFFFFF);
        tip.setTextSize(13f);
        tip.setPadding(dp(16), dp(9), dp(16), dp(9));
        android.graphics.drawable.GradientDrawable tipBg =
                new android.graphics.drawable.GradientDrawable();
        tipBg.setColor(0xE61B2029);
        tipBg.setCornerRadius(dp(20));
        tip.setBackground(tipBg);
        tip.setAlpha(0f);
        tip.setVisibility(View.GONE);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tipLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        // 1.31.0：原来 bottomMargin 只有 28dp，提示胶囊正好压在 Dock 上（横屏 Dock 85px、
        // 竖屏 92px，加上它申报的 121px / 108px 底部占位），文字和图标糊在一起看不清。
        // 抬到 Dock 上沿再往上一点，任何方向读起来都是独立的胶囊。
        tipLp.bottomMargin = dp(74);
        root.addView(tip, tipLp);

        // 悬浮控制条（默认隐藏）
        bar = buildBar();
        // 1.21.0：竖屏只有 800dp 宽，十五颗按钮排一行会被屏边切掉（「收起」点不到）。
        // 换成会自己换行的 FlowRow：横屏还是一行居中，竖屏自动折成两行，
        // 并且左右各留 10dp，不再贴着屏边。
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        // 平板底部没有系统导航条（已沉浸），控制条放底部就不会压住桌面的顶部面板；
        // 再抬高一点，避开 XFCE 底部 dock（1920×1200 上约 60px 高）
        barLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        barLp.bottomMargin = dp(38);
        barLp.leftMargin = dp(10);
        barLp.rightMargin = dp(10);
        root.addView(bar, barLp);
        bar.setVisibility(View.GONE);
        bar.setAlpha(0f);

        // 1.15.5：转屏重建桌面的进度浮层（只在重建时出现，样式与 App 其它弹窗一致）
        rebuildCard = buildRebuildCard();
        FrameLayout.LayoutParams rcLp = new FrameLayout.LayoutParams(
                Math.min(dp(340),
                        getResources().getDisplayMetrics().widthPixels - dp(56)),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        rcLp.gravity = Gravity.CENTER;
        root.addView(rebuildCard, rcLp);
        rebuildCard.setVisibility(View.GONE);

        // 隐藏的输入捕获视图：IME 的每一次提交都从这里直接变成远端按键，
        // 等于把平板的软键盘"接进"了 Linux 桌面（不再弹「发送键盘输入」对话框）
        imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        imeView = new ImeView(this);
        // 这块区域必须“看起来像正常的输入框”：给成 4x4 像素时，讯飞/搜狗会判定为
        // 无法正常输入而切到“全屏输入/悬浮”模式，只剩一个「拼/En」小气泡，键盘本体不出现。
        // 铺成屏幕下部一条（透明、不吃触摸），输入法就按普通横屏键盘渲染。
        FrameLayout.LayoutParams imeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(220));
        imeLp.gravity = Gravity.BOTTOM;
        root.addView(imeView, imeLp);

        // 常驻的键盘按钮：一点就出软键盘，再点收起
        // 1.29.0：两个浮钮不再是「钉死在右下角」的两个坐标，而是一组可以整组拖动、
        // 拖完记住位置（按屏幕百分比存，转屏也不会跑到屏幕外）。
        // 起因很具体：窗口铺满后，右下角那两个圆钮正好压住商城每行的「安装」按钮和
        // 文件管理器右下角的状态文字，点不到。现在想让开就让开。
        fabSize = dp(46);
        fabGap = dp(10);
        loadFabPos();

        kbButton = new TextView(this);
        kbButton.setText("⌨");
        kbButton.setTextSize(19f);
        kbButton.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable fab =
                new android.graphics.drawable.GradientDrawable();
        fab.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        fab.setColor(0xD9F88825);
        kbButton.setBackground(fab);
        kbButton.setTextColor(0xFFFFFFFF);
        kbButton.setAlpha(0.6f);
        FrameLayout.LayoutParams kbLp = new FrameLayout.LayoutParams(fabSize, fabSize);
        kbLp.gravity = Gravity.TOP | Gravity.START;
        root.addView(kbButton, kbLp);

        // 触控手势面板浮钮：拖在键盘钮上方那一格，点一下从右侧拉出「触控手势」面板
        gestureButton = new TextView(this);
        gestureButton.setText("✋");
        gestureButton.setTextSize(19f);
        gestureButton.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable gfab =
                new android.graphics.drawable.GradientDrawable();
        gfab.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        gfab.setColor(0xCC1B2029);
        gfab.setStroke(dp(1), 0x99F88825);
        gestureButton.setBackground(gfab);
        gestureButton.setTextColor(0xFFFFFFFF);
        gestureButton.setAlpha(0.62f);
        FrameLayout.LayoutParams gbpLp = new FrameLayout.LayoutParams(fabSize, fabSize);
        gbpLp.gravity = Gravity.TOP | Gravity.START;
        root.addView(gestureButton, gbpLp);

        attachFabDrag(kbButton, true);
        attachFabDrag(gestureButton, false);
        applyFabVisibility();

        // 手势识别提示（HUD）：顶部居中一行小胶囊，识别到什么手势就显示 1 秒
        gestureHud = new TextView(this);
        gestureHud.setTextColor(0xFFFFFFFF);
        gestureHud.setTextSize(13f);
        gestureHud.setPadding(dp(16), dp(8), dp(16), dp(8));
        android.graphics.drawable.GradientDrawable hudBg =
                new android.graphics.drawable.GradientDrawable();
        hudBg.setColor(0xF21B2029);
        hudBg.setCornerRadius(dp(18));
        hudBg.setStroke(dp(1), 0x80F88825);
        gestureHud.setBackground(hudBg);
        gestureHud.setAlpha(0f);
        gestureHud.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hudLp.topMargin = dp(14);
        root.addView(gestureHud, hudLp);

        // 手势面板浮层（默认隐藏）：右侧抽屉卡片 + 半透明遮罩
        gestureOverlay = buildGestureOverlay();
        root.addView(gestureOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        gestureOverlay.setVisibility(View.GONE);

        // 输入法自己收起（点它自带的收起键）时，也要把桌面还原成整屏
        root.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (view == null) {
                            return;
                        }
                        view.post(new Runnable() {
                            @Override
                            public void run() {
                                applyKeyboardInset();
                            }
                        });
                    }
                });

        setContentView(root);

        // 1.29.0：浮钮按记住的位置摆；屏幕尺寸变了（转屏 / 分屏 / 换分辨率）再摆一次
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View vv, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                // 只在宽度变了（转屏 / 分屏 / 换分辨率）时重摆；
                // 键盘升起会让根布局高度临时变小，按比例重摆会把浮钮弹得到处跳
                if (r - l != or - ol) {
                    placeFabs();
                }
            }
        });
        root.post(new Runnable() {
            @Override
            public void run() {
                placeFabs();
            }
        });
        // 1.30.0：顶栏「软键盘 / 触控手势 / 浮钮」请求轮询
        bg.postDelayed(reqPoller, 1500);

        lastPortrait = Config.isPortraitNow();
        // 1.17.0：记下进桌面时的存储授权状态，onResume 里才有"刚授权"可比
        storageWasOk = ClipBridge.storageOk();
        client = new VncClient("127.0.0.1", Config.VNC_PORT, this);
        new Thread(client, "vnc").start();
        // 1.24.0：进桌面不再黑着脸干等 —— 卡片直接告诉你在启动哪套系统、等了多久，
        // 壁纸与图标真的画出来才收（之前只有左上角一行小字，画面一黑就是半分钟）
        showRebuildCard("正在启动 " + Config.flavor().title(), "正在拉起 X 桌面，第一帧马上到");
        startupAt = android.os.SystemClock.uptimeMillis();
        waitPainted(Config.flavor().name, 150, new Runnable() {
            @Override
            public void run() {
                startupPending = false;
                showTip(Config.flavor().name + " 桌面已就绪");
                // 1.25.1：启动期间被压下来的转屏请求，现在补上
                if (pendingPortraitRebuild != null) {
                    pendingPortraitRebuild = null;
                    bg.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed && !isFinishing()) {
                                rebuildForOrientation(Config.isPortraitNow());
                            }
                        }
                    }, 1200);
                }
                // 1.25.3：启动完成后再拿事实对齐一次 —— 转屏请求有可能压根没排上队
                //（实测：启动中立刻转屏，桌面起来后仍是竖屏画布居中、左右两条黑边），
                // 这里不看事件，只看容器里实际用的分辨率和现在该有的差多少。
                bg.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        ensureGeometryMatches();
                    }
                }, 2500);
            }
        });
        // 1.25.0：顶栏要显示平板电量，第一次立刻写，之后每 30 秒更新
        bg.post(statusTick);
    }

    /** 1.15.5：转屏重建用的浮层卡片（深色圆角 + 强调色标题，和 LbDialog 一套观感） */
    private View buildRebuildCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(18), dp(22), dp(18));
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(0xF21B2029);
        g.setCornerRadius(dp(18));
        g.setStroke(dp(1), 0x33FFFFFF);
        card.setBackground(g);

        rebuildTitle = new TextView(this);
        rebuildTitle.setTextColor(ACCENT);
        rebuildTitle.setTextSize(16f);
        rebuildTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        card.addView(rebuildTitle);

        rebuildSub = new TextView(this);
        rebuildSub.setTextColor(0xFFAEB8C6);
        rebuildSub.setTextSize(12.5f);
        rebuildSub.setLineSpacing(dp(3), 1f);
        rebuildSub.setPadding(0, dp(9), 0, 0);
        card.addView(rebuildSub);
        return card;
    }

    private FlowRow buildBar() {
        FlowRow b = new FlowRow(this);
        b.setGap(dp(4), dp(4));
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(0xF21B2029);
        g.setCornerRadius(dp(24));
        g.setStroke(dp(1), 0x33FFFFFF);
        b.setBackground(g);
        b.setPadding(dp(8), dp(6), dp(8), dp(6));

        b.addView(toolButton("返回", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        }));
        b.addView(toolButton("键盘", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleKeyboard();
            }
        }));
        b.addView(toolButton("手势", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setGesturePanelVisible(true);
            }
        }));
        b.addView(toolButton("Esc", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tapKey(KEY_ESC);
            }
        }));
        b.addView(toolButton("Tab", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tapKey(KEY_TAB);
            }
        }));
        b.addView(toolButton("Enter", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tapKey(KEY_RETURN);
            }
        }));
        b.addView(toolButton("Ctrl", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ctrlDown = !ctrlDown;
                ((Button) v).setText(ctrlDown ? "Ctrl ✓" : "Ctrl");
            }
        }));
        b.addView(toolButton("Alt", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                altDown = !altDown;
                ((Button) v).setText(altDown ? "Alt ✓" : "Alt");
            }
        }));
        // 1.17.0：原来的「粘贴」只能把 ASCII 送进 VNC（RFB 只认 Latin-1，中文进去是问号），
        // 换成一个双向的剪贴板面板：发到 Linux / 从 Linux 取回，全程 UTF-8
        b.addView(toolButton("剪贴板", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showClipboardDialog();
            }
        }));
        // 1.17.0：平板存储（/sdcard）的授权入口 —— 没授权时桌面里的「平板存储」是空的
        b.addView(toolButton("存储", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStorageDialog();
            }
        }));
        // 1.20.0：声音 —— 容器里的声音走管道喂给平板扬声器，这里给个静音开关
        b.addView(toolButton("声音", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                soundOn = !soundOn;
                AudioBridge.start(DesktopActivity.this);
                AudioBridge.setPlaying(soundOn);
                ((Button) v).setText(soundOn ? "声音 ✓" : "声音");
                showTip(soundOn ? "Linux 的声音已开到平板扬声器" : "已静音（Linux 里的程序照常在跑）");
            }
        }));
        // 1.19.0：窗口切换器 —— 窗口铺满后桌面被压住，靠这个面板切窗 / 关窗
        b.addView(toolButton("窗口", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showWindowsDialog();
            }
        }));
        // 1.18.0：文件过桥 —— 平板选的文件传进 /root/传入，Linux 里的文件存到平板「下载」
        b.addView(toolButton("文件", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showFilesDialog();
            }
        }));
        // 1.15.5：万一自动重建被打断（或用户觉得画布没铺满），给一个手动重排入口
        b.addView(toolButton("重排", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rebuildForOrientation(Config.isPortraitNow());
            }
        }));
        b.addView(toolButton("收起", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setBarVisible(false);
            }
        }));
        return b;
    }

    /**
     * 1.21.0：会自己换行的控制条容器。
     * 宽度够（横屏 1280dp）时全部排一行，跟以前的 LinearLayout 没区别；
     * 宽度不够（竖屏 800dp）时自动折成两行，每行居中，不再把按钮顶到屏幕外。
     */
    private static final class FlowRow extends android.view.ViewGroup {
        private int gapH;
        private int gapV;

        FlowRow(android.content.Context c) {
            super(c);
        }

        void setGap(int h, int v) {
            gapH = h;
            gapV = v;
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int mode = android.view.View.MeasureSpec.getMode(wSpec);
            int widthLimit = android.view.View.MeasureSpec.getSize(wSpec)
                    - getPaddingLeft() - getPaddingRight();
            if (mode != android.view.View.MeasureSpec.EXACTLY
                    && mode != android.view.View.MeasureSpec.AT_MOST) {
                widthLimit = Integer.MAX_VALUE;
            }
            int rowW = 0;
            int rowH = 0;
            int totalH = 0;
            int widestRow = 0;
            int childWSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                    widthLimit, android.view.View.MeasureSpec.AT_MOST);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == View.GONE) continue;
                measureChild(ch, childWSpec, hSpec);
                int w = ch.getMeasuredWidth();
                int h = ch.getMeasuredHeight();
                if (rowW > 0 && rowW + gapH + w > widthLimit) {
                    totalH += rowH + gapV;
                    widestRow = Math.max(widestRow, rowW);
                    rowW = 0;
                    rowH = 0;
                }
                rowW = (rowW == 0) ? w : rowW + gapH + w;
                rowH = Math.max(rowH, h);
            }
            totalH += rowH;
            widestRow = Math.max(widestRow, rowW);
            setMeasuredDimension(
                    resolveSize(widestRow + getPaddingLeft() + getPaddingRight(), wSpec),
                    resolveSize(totalH + getPaddingTop() + getPaddingBottom(), hSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int widthLimit = r - l - getPaddingLeft() - getPaddingRight();
            int y = getPaddingTop();
            int i = 0;
            int n = getChildCount();
            while (i < n) {
                // 先量一遍这一行能塞下哪些按钮
                int rowW = 0;
                int rowH = 0;
                int start = i;
                while (i < n) {
                    View ch = getChildAt(i);
                    if (ch.getVisibility() == View.GONE) {
                        i++;
                        continue;
                    }
                    int w = ch.getMeasuredWidth();
                    if (rowW > 0 && rowW + gapH + w > widthLimit) break;
                    rowW = (rowW == 0) ? w : rowW + gapH + w;
                    rowH = Math.max(rowH, ch.getMeasuredHeight());
                    i++;
                }
                // 这一行整体居中
                int x = getPaddingLeft() + Math.max(0, (widthLimit - rowW) / 2);
                for (int k = start; k < i; k++) {
                    View ch = getChildAt(k);
                    if (ch.getVisibility() == View.GONE) continue;
                    int w = ch.getMeasuredWidth();
                    int h = ch.getMeasuredHeight();
                    int top = y + (rowH - h) / 2;
                    ch.layout(x, top, x + w, top + h);
                    x += w + gapH;
                }
                y += rowH + gapV;
            }
        }
    }

    private Button toolButton(String text, boolean primary, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13f);
        b.setAllCaps(false);
        b.setTextColor(primary ? 0xFFFFFFFF : 0xFFE6ECF5);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(14), 0, dp(14), 0);
        if (primary) {
            android.graphics.drawable.GradientDrawable g =
                    new android.graphics.drawable.GradientDrawable();
            g.setColor(ACCENT);
            g.setCornerRadius(dp(18));
            b.setBackground(g);
        } else {
            b.setBackgroundColor(Color.TRANSPARENT);
        }
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(36));
        b.setLayoutParams(lp);
        return b;
    }

    // ================= 1.29.0：浮钮可拖动、位置记住 =================
    private int fabSize;
    private int fabGap;
    private float fabXPct = 1f;   // 0..1：组左上角 x 占「屏宽 - 钮宽 - 边距」的比例
    private float fabYPct = 1f;   // 0..1：组左上角 y 占「屏高 - 组高 - 边距」的比例

    private int fabGroupH() {
        return fabSize * 2 + fabGap;
    }

    private void loadFabPos() {
        android.content.SharedPreferences sp =
                getSharedPreferences("linuxbox", MODE_PRIVATE);
        fabXPct = sp.getFloat("fab_xp", 1f);
        fabYPct = sp.getFloat("fab_yp", 1f);
        fabHidden = sp.getBoolean("fab_hide", false);
    }

    /** 拖动松手时才算比例并存盘（避免键盘弹出/收起引起的临时布局变化污染记忆） */
    private void saveFabPos() {
        if (rootView == null || fabSize <= 0) {
            return;
        }
        int w = rootView.getWidth();
        int h = rootView.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        fabXPct = (float) fabX() / Math.max(1, w - fabSize - dp(8));
        fabYPct = (float) fabY() / Math.max(1, h - fabGroupH() - dp(8));
        getSharedPreferences("linuxbox", MODE_PRIVATE).edit()
                .putFloat("fab_xp", fabXPct).putFloat("fab_yp", fabYPct).apply();
    }

    /** 按当前屏幕尺寸，把两个浮钮摆回记住的位置 */
    private void placeFabs() {
        if (rootView == null || kbButton == null || gestureButton == null || fabSize <= 0) {
            return;
        }
        int w = rootView.getWidth();
        int h = rootView.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        int x = Math.round(fabXPct * (w - fabSize - dp(8)));
        int y = Math.round(fabYPct * (h - fabGroupH() - dp(8)));
        applyFabs(x, y);
    }

    /** 摆位（带边界收口）并把当前比例记到 fabXPct / fabYPct */
    private void applyFabs(int x, int y) {
        if (rootView == null || kbButton == null || gestureButton == null) {
            return;
        }
        int w = rootView.getWidth();
        int h = rootView.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        // 上边界让开 43px 的顶栏，右边界留 8dp，别贴到屏幕边上看不见
        int minX = dp(8);
        int minY = dp(48);
        int maxX = Math.max(minX, w - fabSize - dp(8));
        int maxY = Math.max(minY, h - fabGroupH() - dp(8));
        x = Math.max(minX, Math.min(maxX, x));
        y = Math.max(minY, Math.min(maxY, y));
        FrameLayout.LayoutParams glp =
                (FrameLayout.LayoutParams) gestureButton.getLayoutParams();
        glp.leftMargin = x;
        glp.topMargin = y;
        gestureButton.setLayoutParams(glp);
        FrameLayout.LayoutParams klp = (FrameLayout.LayoutParams) kbButton.getLayoutParams();
        klp.leftMargin = x;
        klp.topMargin = y + fabSize + fabGap;
        kbButton.setLayoutParams(klp);
    }

    private int fabX() {
        return gestureButton == null ? 0
                : ((FrameLayout.LayoutParams) gestureButton.getLayoutParams()).leftMargin;
    }

    private int fabY() {
        return gestureButton == null ? 0
                : ((FrameLayout.LayoutParams) gestureButton.getLayoutParams()).topMargin;
    }

    /**
     * 浮钮的触摸：轻点＝原来的动作，拖过 8dp＝整组搬家，松手记住。
     * 用 onTouch 统一处理（不再挂 OnClickListener），拖动过的那一下不会误触发点击。
     */
    private void attachFabDrag(final View v, final boolean isKb) {
        v.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX, downRawY;
            private int startX, startY;
            private boolean dragging;

            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = fabX();
                        startY = fabY();
                        dragging = false;
                        view.setAlpha(0.95f);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downRawX;
                        float dy = e.getRawY() - downRawY;
                        if (!dragging && Math.sqrt(dx * dx + dy * dy) > dp(8)) {
                            dragging = true;
                        }
                        if (dragging) {
                            applyFabs(startX + (int) dx, startY + (int) dy);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (dragging) {
                            saveFabPos();
                            showTip("浮钮位置已记住");
                        } else if (isKb) {
                            toggleKeyboard();
                        } else {
                            toggleGesturePanel();
                        }
                        view.setAlpha(isKb ? 0.6f : 0.62f);
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        view.setAlpha(isKb ? 0.6f : 0.62f);
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    // ================= 1.30.0：顶栏发来的「软键盘 / 手势 / 浮钮」请求 =================
    // 顶栏是容器里的 menubar.py，跟 App 不在一个进程空间，所以用「请求文件」当信号灯：
    // menubar 往 /root/.config/linuxbox/req/<key> 写一个空文件，这里轮询到就删掉并执行。
    // DS-016：新增 clipboard / notify / import / export，附带 <key>.payload 有界文本，
    // 全部走 HostBridgeAdapter.request(key, payload)，Linux 侧不读 Android 私有目录。
    private boolean fabHidden;
    private static final String[] REQ_KEYS = {"kbd", "gesture", "fab",
            "clipboard", "notify", "import", "export"};

    private final Runnable reqPoller = new Runnable() {
        @Override
        public void run() {
            pollContainerReq();
        }
    };

    private File reqDir() {
        return new File(Config.rootfsDir(this, Config.flavor()),
                "root/.config/linuxbox/req");
    }

    private void pollContainerReq() {
        if (destroyed || isFinishing()) {
            return;
        }
        try {
            File d = reqDir();
            if (d.isDirectory()) {
                for (String k : REQ_KEYS) {
                    File f = new File(d, k);
                    if (!f.exists()) {
                        continue;
                    }
                    if (!f.delete()) {
                        continue;   // 删不掉就等下一轮，别重复触发
                    }
                    if ("kbd".equals(k)) {
                        toggleKeyboard();
                    } else if ("gesture".equals(k)) {
                        toggleGesturePanel();
                    } else if ("fab".equals(k)) {
                        toggleFabs();
                    } else {
                        handleHostRequest(k);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 容器还没起来时目录不存在是常态，静默
        }
        bg.postDelayed(reqPoller, 700);
    }

    /** DS-016：读并删掉请求附带的有界文本（上限 8KB，读不到就返回空串）。 */
    private String readReqPayload(String key) {
        File p = new File(reqDir(), key + ".payload");
        try {
            if (!p.isFile() || p.length() > 8192) {
                return "";
            }
            java.io.FileInputStream in = new java.io.FileInputStream(p);
            try {
                byte[] buf = new byte[(int) p.length()];
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
            } finally {
                in.close();
            }
        } catch (Throwable ignored) {
            return "";
        } finally {
            try {
                p.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    /** DS-016：宿主侧执行 Linux 请求；都在主线程（reqPoller 挂在主 Looper），无阻塞 IO。 */
    private void handleHostRequest(String key) {
        String payload = readReqPayload(key);
        if (payload.length() > 200) {
            payload = payload.substring(0, 200);
        }
        try {
            if ("clipboard".equals(key) && payload.length() > 0) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("LinuxBox", payload));
                }
                Toast.makeText(this, "已同步 Linux 剪贴板", Toast.LENGTH_SHORT).show();
            } else if ("notify".equals(key)) {
                Toast.makeText(this, "LinuxBox：" + payload, Toast.LENGTH_SHORT).show();
            } else if ("export".equals(key)) {
                Toast.makeText(this, "已导出到下载目录：" + payload, Toast.LENGTH_SHORT).show();
            } else if ("import".equals(key)) {
                Toast.makeText(this, "已收到共享文件：" + payload, Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    private void toggleFabs() {
        fabHidden = !fabHidden;
        getSharedPreferences("linuxbox", MODE_PRIVATE).edit()
                .putBoolean("fab_hide", fabHidden).apply();
        applyFabVisibility();
        showTip(fabHidden ? "浮钮已收起，输入法与手势在左上角苹果菜单里" : "浮钮已显示");
    }

    private void applyFabVisibility() {
        int v = fabHidden ? View.GONE : View.VISIBLE;
        if (kbButton != null) {
            kbButton.setVisibility(v);
        }
        if (gestureButton != null) {
            gestureButton.setVisibility(v);
        }
    }

    private int dp(float v) {        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onPause() {
        pausedAt = System.currentTimeMillis();
        // 切到别的 App / 息屏时先松开这条 VNC 连接：桌面进程照旧在跑，
        // 但 App 不再每秒发增量请求，平板后台不白耗电量与发热
        if (client != null) {
            client.stop();
            client = null;
        }
        bg.removeCallbacks(stallWatch);
        bg.removeCallbacks(geomWatch);
        // 1.24.0：切走时把"正在铺开桌面"的卡片收起来，别让它压着别的地方
        if (!rebuilding) {
            hideRebuildCard();
        }
        // 1.20.0：切走就静音（但读线程继续读、丢弃），不然 pulse 会把管道写爆
        AudioBridge.setPlaying(false);
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (destroyed || isFinishing()) {
            return;
        }
        // 首次进入时 onCreate 已经连好了；这里只处理「从后台回来」
        if (client == null) {
            if (pausedAt > 0) {
                showTip(System.currentTimeMillis() - pausedAt > 60000
                        ? "回来了，正在接上桌面…" : "正在恢复桌面画面…");
            }
            reconnectNow();
        }
        // 1.35.0（RT-004）：回到桌面时按三层实测同步运行状态
        RuntimeManager.get(getApplicationContext()).syncStatusAsync(getApplicationContext());
        bg.removeCallbacks(stallWatch);
        bg.postDelayed(stallWatch, 8000);
        bg.removeCallbacks(geomWatch);
        bg.postDelayed(geomWatch, 3000);
        // 1.20.0：Linux 的声音从平板扬声器出来（管道 → AudioTrack）
        AudioBridge.start(this);
        AudioBridge.setPlaying(soundOn);
        // 1.17.0：从系统设置页回来时若刚打开「所有文件访问」，重建一次桌面：
        // /sdcard 的绑定是起 proot 时决定的，老会话里还看不到，重建后才接上
        boolean st = ClipBridge.storageOk();
        if (st && !storageWasOk) {
            storageWasOk = true;
            showTip("已接上平板存储，正在重排桌面…");
            bg.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && !isFinishing()) {
                        rebuildForOrientation(Config.isPortraitNow());
                    }
                }
            }, 800);
        } else {
            storageWasOk = st;
        }
    }

    /**
     * 1.16.0：画面卡死看门狗。桌面静止时服务端本来就不发帧，所以客户端每 6 秒要一块
     * 1×1 的非增量区域当心跳（见 VncClient.startHeartbeat），18 秒连着三次都要不到，
     * 才是真的卡住；这时重连一次，比让用户对着静止画面干瞪眼强。
     */
    private final Runnable stallWatch = new Runnable() {
        @Override
        public void run() {
            if (destroyed || isFinishing()) {
                return;
            }
            VncClient c = client;
            if (c != null && !rebuilding && !reconnecting && c.lastMsgAt > 0 && hasWindowFocus()) {
                long age = System.currentTimeMillis() - c.lastMsgAt;
                if (age > 18000) {
                    stallHits++;
                    if (stallHits <= 2) {
                        showTip("画面卡住了，正在重新接上桌面…");
                        reconnectNow();
                    }
                } else {
                    stallHits = 0;
                }
            }
            bg.postDelayed(this, 6000);
        }
    };

    /**
     * 1.25.0：每 30 秒把平板电量 / 充电状态递给容器里的顶栏。
     * 插拔充电器、掉电都会在 30 秒内反映到 Linux 顶栏上。
     */
    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            StatusBridge.publish(DesktopActivity.this);
            bg.postDelayed(this, 30000);
        }
    };

    @Override
    protected void onDestroy() {
        destroyed = true;
        bg.removeCallbacks(stallWatch);
        bg.removeCallbacks(geomWatch);
        bg.removeCallbacks(statusTick);
        bg.removeCallbacks(reqPoller);
        if (client != null) {
            client.stop();
        }
        AudioBridge.stop();
        super.onDestroy();
    }

    // ---------------- 控制条与提示 ----------------

    private void toggleBar() {
        setBarVisible(!barVisible);
    }

    private void setBarVisible(boolean visible) {
        barVisible = visible;
        bg.removeCallbacks(hideBarLater);
        // 1.21.0：竖屏控制条折成两行后会一直排到右下角，正好被 ✋ / ⌨ 两颗浮钮压住一半，
        // 所以控制条出来时把浮钮淡出并让开点击，收起后再回来。
        fadeFabs(visible ? 0f : 1f);
        if (visible) {
            bar.setVisibility(View.VISIBLE);
            bar.animate().alpha(1f).setDuration(160).start();
            // 8 秒不动就自动收起，避免一直压在桌面内容上
            bg.postDelayed(hideBarLater, 8000);
        } else {
            bar.animate().alpha(0f).setDuration(160).withEndAction(new Runnable() {
                @Override
                public void run() {
                    if (!barVisible) {
                        bar.setVisibility(View.GONE);
                    }
                }
            }).start();
        }
    }

    private final Runnable hideBarLater = new Runnable() {
        @Override
        public void run() {
            if (barVisible) {
                setBarVisible(false);
            }
        }
    };

    /** 1.21.0：控制条出现时把右下角两颗浮钮淡出并停止接收点击，避免压住「文件 / 重排」等按钮 */
    private void fadeFabs(float alpha) {
        float a = Math.max(0f, Math.min(1f, alpha));
        if (gestureButton != null) {
            gestureButton.animate().alpha(a).setDuration(140).start();
            gestureButton.setClickable(a > 0.05f);
        }
        if (kbButton != null) {
            // 键盘浮钮本来就有 0.6 / 0.95 的常态透明度，这里只做淡出，恢复时交回 updateKbButton
            kbButton.animate().alpha(a).setDuration(140).start();
            kbButton.setClickable(a > 0.05f);
            if (a > 0.5f) {
                updateKbButton();
            }
        }
    }

    /** 旋转屏幕：刷新缓存的屏幕尺寸，并按新方向就地重建桌面画布 */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        Config.updateScreenSize(dm.widthPixels, dm.heightPixels);
        int[] raw = Config.rawScreenSize(this);
        if (raw != null) {
            Config.updateScreenSize(raw[0], raw[1]);
        }
        boolean portrait = Config.isPortraitNow();
        android.util.Log.i("LinuxBox", "configChanged: portrait=" + portrait
                + " lastPortrait=" + lastPortrait);
        if (portrait == lastPortrait || destroyed) {
            return;
        }
        lastPortrait = portrait;
        // 1.15.5：以前这里只弹一句「回 App 再进桌面」，等于把重建的活推给用户。
        // 现在等窗口按新方向排完版（600ms）后直接重建，用户什么都不用做。
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                rebuildForOrientation(Config.isPortraitNow());
            }
        }, 600);
    }

    /** 按当前方向把桌面重建一遍：收旧 X → 按新分辨率重新拉起 → 重连画面 */
    private void rebuildForOrientation(final boolean portrait) {
        android.util.Log.i("LinuxBox", "rebuild: portrait=" + portrait + " startupPending="
                + startupPending + " rebuilding=" + rebuilding);
        if (rebuilding || destroyed || isFinishing()) {
            return;
        }
        // 1.25.1：桌面还在首帧启动时就转屏，会把两个 proot 会话怼在一起 ——
        // 重建线程卡在起会话那一步（实测：卡片停在「按 1600×2560 重建桌面」再也不动，
        // 画面还是旧横屏被压成一条）。这种情况先记下来，等首帧铺开再自动转。
        if (startupPending) {
            pendingPortraitRebuild = Boolean.valueOf(portrait);
            showTip("桌面还在启动，等它出来就自动转屏…");
            return;
        }
        rebuilding = true;
        paintPhase = false;
        // 1.25.1：兜底。重建线程万一又卡在起 proot 会话那一步（卡片不动、画面还是旧的），
        // 150 秒后主动退回应用首页 —— 用户一键重进即可，不至于被一张不动的卡片钉死在桌面上。
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!rebuilding || destroyed || isFinishing() || paintPhase) {
                    return;
                }
                hideRebuildCard();
                showTip("重建没起来，先退回首页，点「进入桌面」再来一次");
                bg.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed && !isFinishing()) {
                            finish();
                        }
                    }
                }, 1500);
            }
        }, 150000);
        final String pretty = Config.geometryForScreen(this).replace("x", "×");
        final RuntimeConfig cfg = RuntimeConfig.forScreen(this, 220);
        showRebuildCard(portrait ? "正在切换到竖屏" : "正在切换到横屏",
                "按 " + pretty + " 重建桌面，约 1 分钟\n期间画面会短暂断开");
        // 1.34.0（RT-004）：转屏重建统一走 RuntimeManager.restart ——
        // 先停旧 X / 清锁、再按新几何启动、最后等端口（与首页流程同一套实现）
        // 1.35.0（RT-001）：restart 放到 RuntimeManager 的后台执行器串行执行，这里不自建线程；
        // 回调已切回主线程，监听器用弱引用持有界面，避免重建期间 Activity 销毁后泄漏
        if (client != null) {
            client.stop();
            client = null;
        }
        final WeakReference<DesktopActivity> self = new WeakReference<DesktopActivity>(this);
        final Context app = getApplicationContext();
        RuntimeManager.get(app).restart(app, cfg, rebuildListener(self, portrait, pretty));
    }

    /** 1.35.0（RT-001）：静态工厂创建监听器 —— 匿名类不捕获 DesktopActivity.this，只拿弱引用 */
    private static RuntimeListener rebuildListener(final WeakReference<DesktopActivity> self,
                                                    final boolean portrait, final String pretty) {
        return new RuntimeListener() {
            @Override
            public void onTick(int seconds) {
                DesktopActivity a = self.get();
                if (a != null) {
                    a.tickRebuildCard("重建中 " + seconds + "s · " + pretty);
                }
            }

            @Override
            public void onFinished(RuntimeResult rr) {
                DesktopActivity a = self.get();
                if (a != null) {
                    a.onRebuildFinished(rr.ok, portrait, pretty);
                }
            }
        };
    }

    /** 1.35.0（RT-001）：转屏重建的结果（主线程回调；重建卡片收尾与重连画面都在这里） */
    private void onRebuildFinished(final boolean ok, final boolean portrait, final String pretty) {
        if (destroyed || isFinishing()) {
            return;
        }
        rebuilding = false;
        paintPhase = true;
        if (ok) {
            Config.setAppliedGeometry(Config.wantedGeometry(DesktopActivity.this));
            Config.savePrefs(DesktopActivity.this);
            sizeTipShown = false;
        }
        reconnectNow();
        if (ok) {
            // 1.24.0：端口通了≠桌面画好了。以前这里立刻收卡片，
            // 用户接下来 20–30 秒只能看到一整块死灰，以为转屏把系统搞坏了。
            // 现在卡片一直留在屏幕中央（带秒数），直到壁纸/顶栏/图标真的画出来。
            showRebuildCard(portrait ? "正在切换到竖屏" : "正在切换到横屏",
                    "按 " + pretty + " 已重建，正在铺开桌面");
            waitPainted(portrait ? "竖屏 " + pretty : "横屏 " + pretty, 90,
                    new Runnable() {
                        @Override
                        public void run() {
                            showTip((portrait ? "竖屏 " : "横屏 ") + pretty + " 已生效");
                        }
                    });
        } else {
            hideRebuildCard();
            showTip("重建超时，桌面可能还是旧尺寸");
        }
        // 重建期间又转了一次屏：按最新方向再来一遍
        if (Config.isPortraitNow() != portrait) {
            bg.postDelayed(new Runnable() {
                @Override
                public void run() {
                    rebuildForOrientation(Config.isPortraitNow());
                }
            }, 1500);
        }
    }

    /**
     * 1.25.3：桌面分辨率与当前屏幕方向的自愈巡检。
     * 只看事实：容器里 geom 记的是桌面真正跑起来的分辨率；和"现在该是多少"不一致就重建。
     */
    private void ensureGeometryMatches() {
        if (destroyed || isFinishing() || rebuilding) {
            return;
        }
        // 启动中先别插队（会把两个 proot 会话怼在一起），但给它一个到期时间，
        // 免得 waitPainted 半路被打断时 startupPending 永远是 true、之后所有转屏都被吞掉。
        if (startupPending) {
            if (startupAt > 0 && android.os.SystemClock.uptimeMillis() - startupAt < 200000) {
                return;
            }
            startupPending = false;
            pendingPortraitRebuild = null;
        }
        String want = Config.geometryForScreen(this);
        String have = readDesktopGeometry();
        if (have == null || have.length() == 0) {
            return;
        }
        if (want.equals(have)) {
            return;
        }
        android.util.Log.i("LinuxBox", "geomWatch: 桌面 " + have + "，应为 " + want + "，自动重建");
        showTip("画面尺寸和屏幕方向对不上，正在按 " + want.replace("x", "×") + " 重排…");
        rebuildForOrientation(Config.isPortraitNow());
    }

    /** 读容器里记录的桌面分辨率（start-desktop.sh 每次启动时写进去的） */
    private String readDesktopGeometry() {
        java.io.FileInputStream in = null;
        try {
            java.io.File f = new java.io.File(Config.rootfsDir(this), "root/.config/linuxbox/geom");
            if (!f.exists() || f.length() <= 0 || f.length() > 64) {
                return null;
            }
            byte[] buf = new byte[(int) f.length()];
            in = new java.io.FileInputStream(f);
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r <= 0) {
                    break;
                }
                n += r;
            }
            return new String(buf, 0, n, "UTF-8").trim();
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void showRebuildCard(String title, String sub) {
        if (rebuildCard == null) {
            return;
        }
        rebuildTitle.setText(title);
        rebuildSub.setText(sub);
        rebuildCard.setVisibility(View.VISIBLE);
        rebuildCard.setAlpha(1f);
        // 重建时先把控制条收起来，别让两颗浮层叠在中间
        setBarVisible(false);
    }

    private void tickRebuildCard(String sub) {
        if (rebuildSub != null) {
            rebuildSub.setText(sub);
        }
    }

    private void hideRebuildCard() {
        if (rebuildCard != null) {
            rebuildCard.setVisibility(View.GONE);
        }
    }

    /**
     * 1.24.0：盯着画面等它真的画出来（壁纸 / 顶栏 / 图标）。
     *
     * 只靠"VNC 端口通了"会让用户对着纯色画布干等 20–30 秒。这里每 0.7 秒采样一次帧缓冲，
     * 直到 {@link VncClient#looksPainted()} 为真（或超时 maxSeconds），期间卡片上会走秒，
     * 用户能看见"它在动"，而不是怀疑平板卡死。
     */
    private void waitPainted(final String label, final int maxSeconds, final Runnable done) {
        final long t0 = System.currentTimeMillis();
        final Runnable[] step = new Runnable[1];
        step[0] = new Runnable() {
            @Override
            public void run() {
                if (destroyed || isFinishing()) {
                    return;
                }
                int s = (int) ((System.currentTimeMillis() - t0) / 1000);
                VncClient c = client;
                boolean painted = c != null && c.looksPainted();
                if (painted || s >= maxSeconds) {
                    hideRebuildCard();
                    if (done != null) {
                        done.run();
                    }
                    return;
                }
                tickRebuildCard("正在铺开桌面 " + s + "s · " + label);
                bg.postDelayed(step[0], 700);
            }
        };
        bg.postDelayed(step[0], 500);
    }

    /** 立刻重连（重建完用，不走 reconnect() 的 1.5 秒延迟） */
    private void reconnectNow() {
        if (destroyed || isFinishing()) {
            return;
        }
        if (client != null) {
            client.stop();
        }
        client = new VncClient("127.0.0.1", Config.VNC_PORT, this);
        new Thread(client, "vnc-rebuild").start();
    }

    /** 短暂弹出提示（连接状态、重连等），2 秒后自动淡出，不长期占屏 */
    private void showTip(String text) {
        if (tip == null) {
            return;
        }
        tip.setText(text);
        tip.setVisibility(View.VISIBLE);
        tip.setAlpha(1f);
        bg.removeCallbacks(hideTip);
        bg.postDelayed(hideTip, 2000);
    }

    // ---------------- VncClient.Listener ----------------

    @Override
    public void onConnected(final int width, final int height) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (view != null) {
                    view.onDesktopConnected();
                }
                errCount = 0;
                stallHits = 0;
                if (!sizeTipShown) {
                    sizeTipShown = true;
                    showTip(width + "×" + height);
                }
            }
        });
    }

    @Override
    public void onFrame() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                view.invalidate();
            }
        });
    }

    @Override
    public void onError(final String message) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (rebuilding || destroyed || isFinishing()) {
                    return;
                }
                errCount++;
                // 1.16.0：连续三次都连不上，基本就是桌面进程被系统收掉了（内存紧时会发生），
                // 与其让用户对着黑屏，不如自己把桌面重新拉起来
                if (errCount >= 3) {
                    errCount = 0;
                    stallHits = 0;
                    showTip("桌面没在跑，正在重新启动…");
                    rebuildForOrientation(Config.isPortraitNow());
                    return;
                }
                if (!reconnecting) {
                    showTip("正在恢复桌面连接…");
                    reconnect();
                }
            }
        });
    }

    /** 断线自动重连：桌面进程还在，重连就能恢复画面 */
    private void reconnect() {
        reconnecting = true;
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || destroyed) {
                    return;
                }
                if (client != null) {
                    client.stop();
                }
                client = new VncClient("127.0.0.1", Config.VNC_PORT, DesktopActivity.this);
                new Thread(client, "vnc-reconnect").start();
                reconnecting = false;
            }
        }, 1500);
    }

    // ---------------- 输入 ----------------

    private void tapKey(int keysym) {
        if (client == null) {
            return;
        }
        if (ctrlDown) {
            client.sendKey(KEY_CTRL_L, true);
        }
        if (altDown) {
            client.sendKey(KEY_ALT_L, true);
        }
        client.sendKey(keysym, true);
        client.sendKey(keysym, false);
        if (altDown) {
            client.sendKey(KEY_ALT_L, false);
            altDown = false;
        }
        if (ctrlDown) {
            client.sendKey(KEY_CTRL_L, false);
            ctrlDown = false;
        }
    }

    // ================= 1.19.0：窗口切换器 =================

    /**
     * 1.19.0：窗口列表。窗口一铺满整屏，桌面和 Dock 就被压在最下面，
     * 平板上又没有好按的 Alt+Tab —— 这一个面板把「切过去」「关掉」变成一次点击。
     */
    private void showWindowsDialog() {
        showTip("正在读窗口列表…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final java.util.List<WindowList.Win> wins = WindowList.list(DesktopActivity.this);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        buildWindowsDialog(wins);
                    }
                });
            }
        }, "win-list").start();
    }

    private void buildWindowsDialog(final java.util.List<WindowList.Win> wins) {
        if (wins.isEmpty()) {
            LbDialog.info(this, ACCENT, "桌面上没有窗口",
                    "桌面、菜单栏和 Dock 不算窗口。先在 Linux 里打开个终端或文件管理器，再回来切。");
            return;
        }
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.52f);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.min(maxH, dp(430))));
        LinearLayout box = Ui.column(this);
        sv.addView(box);

        for (int i = 0; i < wins.size(); i++) {
            final WindowList.Win w = wins.get(i);
            LinearLayout row = Ui.rowBox(this);
            row.setPadding(dp(12), dp(11), dp(10), dp(11));
            android.graphics.drawable.GradientDrawable bg = Ui.round(this,
                    w.active ? Ui.alpha(ACCENT, 24) : 0x0AFFFFFF, 14f);
            if (w.active) {
                bg.setStroke(dp(1), Ui.alpha(ACCENT, 110));
            }
            row.setBackground(bg);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(6);
            row.setLayoutParams(rlp);

            LinearLayout col = Ui.column(this);
            TextView name = Ui.text(this, w.title, 13.5f, Ui.TEXT, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            col.addView(name);
            String sub = w.sizeLabel() + (w.active ? "  ·  当前窗口" : "");
            TextView subT = Ui.text(this, sub, 11.5f, w.active ? ACCENT : Ui.SUB, false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(2);
            subT.setLayoutParams(slp);
            col.addView(subT);
            row.addView(col, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            final Button kill = toolButton("关", false, null);
            kill.setTextSize(12.5f);
            kill.setMinimumWidth(dp(52));
            kill.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    kill.setEnabled(false);
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            final boolean ok = WindowList.close(DesktopActivity.this, w.id);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (!ok) {
                                        kill.setEnabled(true);
                                        showTip("关不掉，可能没权限或窗口已经没了");
                                        return;
                                    }
                                    dismissWinDialog();
                                    showTip("已关闭：" + w.title);
                                    showWindowsDialog();
                                }
                            });
                        }
                    }, "win-close").start();
                }
            });
            row.addView(kill);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(final View v) {
                    v.setEnabled(false);
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            final boolean ok = WindowList.activate(DesktopActivity.this, w.id);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    v.setEnabled(true);
                                    if (ok) {
                                        // 切过去就把面板收掉，别继续挡在窗口上面
                                        dismissWinDialog();
                                        showTip("已切到：" + w.title);
                                    } else {
                                        showTip("切不过去，窗口可能已经关了");
                                    }
                                }
                            });
                        }
                    }, "win-act").start();
                }
            });
            box.addView(row);
        }

        winDialog = LbDialog.builder(this, ACCENT)
                .title("窗口 · " + wins.size() + " 个")
                .message("点一行切过去；右边「关」等于点它标题栏的关闭（程序自己会问要不要保存）。")
                .content(sv)
                .noOk()
                .cancel("关闭")
                .show();
    }

    private void dismissWinDialog() {
        if (winDialog != null && winDialog.isShowing()) {
            winDialog.dismiss();
        }
        winDialog = null;
    }

    // ================= 1.18.0：文件过桥 =================

    private static final int REQ_PICK_FILE = 0x1801;

    /** 1.19.0：当前的窗口面板，切窗 / 关窗后要能把它收掉 */
    private LbDialog winDialog;

    /**
     * 1.18.0：文件面板。两个方向各一个入口：
     * 平板 → Linux 走系统文件选择器（SAF，不需要存储授权也能读），落到 /root/传入；
     * Linux → 平板 把最近动过的文件列出来，选中后拷到平板「下载」。
     */
    private void showFilesDialog() {
        LinearLayout box = Ui.column(this);

        LinearLayout inRow = Ui.card(this);
        inRow.addView(Ui.text(this, "平板 → Linux", 14f, Ui.TEXT, true));
        TextView inSub = Ui.text(this, "选照片、文档、压缩包都行，进 Linux 后放在「传入」里", 12.5f, Ui.SUB, false);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(3);
        sp.bottomMargin = dp(10);
        inSub.setLayoutParams(sp);
        inRow.addView(inSub);
        inRow.addView(toolButton("选择平板文件…", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFromTablet();
            }
        }));
        box.addView(inRow);

        LinearLayout outRow = Ui.card(this);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        olp.topMargin = dp(10);
        outRow.setLayoutParams(olp);
        outRow.addView(Ui.text(this, "Linux → 平板", 14f, Ui.TEXT, true));
        TextView outSub = Ui.text(this, "把 Linux 里最近改过的文件存到平板的「下载」",
                12.5f, Ui.SUB, false);
        outSub.setLayoutParams(sp);
        outRow.addView(outSub);
        outRow.addView(toolButton("挑一个存出去…", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showExportList();
            }
        }));
        box.addView(outRow);

        LbDialog.builder(this, ACCENT)
                .title("文件")
                .message("两个系统之间搬文件，不用在 App 和平板文件管理器之间来回找。")
                .content(box)
                .noOk()
                .cancel("关闭")
                .show();
    }

    /** 系统文件选择器（SAF）：能读，不需要「所有文件访问权限」 */
    private void pickFromTablet() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_PICK_FILE);
        } catch (Exception e) {
            showTip("这台设备没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK_FILE) {
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final android.net.Uri uri = data.getData();
        final String name = FileBridge.displayName(this, uri, "传入文件");
        final long size = FileBridge.sizeOf(this, uri);
        final LbDialog[] dlg = new LbDialog[1];
        final TextView[] label = new TextView[1];

        LinearLayout box = Ui.column(this);
        android.widget.ProgressBar pb = new android.widget.ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        pb.setMax(1000);
        pb.setProgress(0);
        box.addView(pb, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)));
        TextView t = Ui.text(this, size > 0 ? ("0 / " + FileBridge.human(size)) : "准备中…",
                12.5f, Ui.SUB, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        t.setLayoutParams(tlp);
        box.addView(t);
        label[0] = t;
        final android.widget.ProgressBar bar = pb;

        dlg[0] = LbDialog.builder(this, ACCENT)
                .title("传入中：" + name)
                .content(box)
                .noOk()
                .show();
        dlg[0].setCancelable(false);

        new Thread(new Runnable() {
            @Override
            public void run() {
                File out = FileBridge.importUri(DesktopActivity.this, uri, name,
                        new FileBridge.Progress() {
                            @Override
                            public void onProgress(final long done, final long total) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (total > 0) {
                                            bar.setProgress((int) (done * 1000 / total));
                                            label[0].setText(FileBridge.human(done) + " / "
                                                    + FileBridge.human(total));
                                        } else {
                                            label[0].setText(FileBridge.human(done));
                                        }
                                    }
                                });
                            }
                        });
                final File res2 = out;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (dlg[0] != null && dlg[0].isShowing()) {
                            dlg[0].dismiss();
                        }
                        if (res2 == null) {
                            LbDialog.info(DesktopActivity.this, ACCENT, "没传成",
                                    "读不到这个文件，换一个再试（有些网盘/相册给的是链接，不是文件本体）。");
                            return;
                        }
                        LbDialog.info(DesktopActivity.this, ACCENT, "已传进 Linux",
                                "文件到了 " + FileBridge.linuxPath(DesktopActivity.this, res2)
                                        + "（" + FileBridge.human(res2.length()) + "）\n"
                                        + "回到桌面点「传入」图标就能看到它。");
                    }
                });
            }
        }, "file-import").start();
    }

    /** Linux 侧最近文件列表 → 选中后存到平板「下载」 */
    private void showExportList() {
        final java.util.List<File> fs = FileBridge.recent(this, 24);
        if (fs.isEmpty()) {
            LbDialog.info(this, ACCENT, "Linux 里还没有文件",
                    "先在 Linux 里存点东西，或者用「平板 → Linux」传一个进去。");
            return;
        }
        String[] names = new String[fs.size()];
        for (int i = 0; i < fs.size(); i++) {
            File f = fs.get(i);
            names[i] = f.getName() + "  ·  " + FileBridge.human(f.length())
                    + "  ·  " + FileBridge.linuxPath(this, f);
        }
        LbDialog.builder(this, ACCENT)
                .title("存到平板「下载」")
                .message(ClipBridge.storageOk()
                        ? "选一个文件，拷到平板「下载」目录。"
                        : "还没开存储授权，拷出去可能会失败 —— 可以先到控制条「存储」里授权。")
                .singleChoice(names, -1, new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        if (which >= 0 && which < fs.size()) {
                            exportOne(fs.get(which));
                        }
                    }
                })
                .show();
    }

    private void exportOne(final File src) {
        final LbDialog[] dlg = new LbDialog[1];
        final TextView[] label = new TextView[1];
        LinearLayout box = Ui.column(this);
        android.widget.ProgressBar pb = new android.widget.ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        pb.setMax(1000);
        pb.setProgress(0);
        box.addView(pb, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)));
        TextView t = Ui.text(this, "准备中…", 12.5f, Ui.SUB, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        t.setLayoutParams(tlp);
        box.addView(t);
        label[0] = t;
        final android.widget.ProgressBar bar = pb;

        dlg[0] = LbDialog.builder(this, ACCENT)
                .title("存出中：" + src.getName())
                .content(box)
                .noOk()
                .show();
        dlg[0].setCancelable(false);

        new Thread(new Runnable() {
            @Override
            public void run() {
                File out = FileBridge.exportFile(DesktopActivity.this, src,
                        new FileBridge.Progress() {
                            @Override
                            public void onProgress(final long done, final long total) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (total > 0) {
                                            bar.setProgress((int) (done * 1000 / total));
                                        }
                                        label[0].setText(FileBridge.human(done) + " / "
                                                + FileBridge.human(total));
                                    }
                                });
                            }
                        });
                final File res = out;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (dlg[0] != null && dlg[0].isShowing()) {
                            dlg[0].dismiss();
                        }
                        if (res == null) {
                            LbDialog.info(DesktopActivity.this, ACCENT, "没存成",
                                    "写不进平板的「下载」目录。到控制条点「存储」，把「所有文件访问权限」打开再试。");
                            return;
                        }
                        LbDialog.info(DesktopActivity.this, ACCENT, "已存到平板",
                                res.getAbsolutePath() + "\n（" + FileBridge.human(res.length()) + "）"
                                        + "\n在平板的文件管理器「下载」里就能找到。");
                    }
                });
            }
        }, "file-export").start();
    }

    /**
     * 1.17.0：剪贴板面板（双向、支持中文）。
     * 老版本走 VNC 的 ClientCutText，只认 Latin-1，中文送进去变成问号；
     * 现在平板 → Linux 走「写文件 + clipd 持有 X 选区」，Linux → 平板走 xclip -o，
     * 两头都是 UTF-8，粘出来就是原文。
     */
    private void showClipboardDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setTextColor(0xFFE6ECF5);
        input.setHintTextColor(0xFF7C8798);
        input.setHint("这里会带出平板剪贴板的文字，也可以直接改");
        input.setTextSize(14f);
        input.setMinLines(3);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        android.graphics.drawable.GradientDrawable ig =
                new android.graphics.drawable.GradientDrawable();
        ig.setColor(0xFF141922);
        ig.setCornerRadius(dp(12));
        ig.setStroke(dp(1), 0x33FFFFFF);
        input.setBackground(ig);
        input.setText(ClipBridge.androidGet(this));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        row.setLayoutParams(rlp);

        final LbDialog[] holder = new LbDialog[1];

        row.addView(toolButton("发到 Linux", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String text = input.getText().toString();
                if (text.trim().length() == 0) {
                    showTip("先输入，或先「从 Linux 取回」一段文字");
                    return;
                }
                final Button btn = (Button) v;
                btn.setEnabled(false);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final boolean ok = ClipBridge.send(DesktopActivity.this, text);
                        // 等 clipd 接手再读回来验证一次，成功与否都给个准话
                        try {
                            Thread.sleep(1200);
                        } catch (InterruptedException ignored) {
                        }
                        final String back = ClipBridge.read(DesktopActivity.this);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                btn.setEnabled(true);
                                if (!ok) {
                                    showTip("写入失败，桌面可能没在跑");
                                } else if (back.trim().equals(text.trim())) {
                                    showTip("已送到 Linux 剪贴板，桌面里 Ctrl+V 粘贴");
                                } else {
                                    showTip("已发出，但没读回来 —— 确认桌面在线后再试");
                                }
                            }
                        });
                    }
                }, "clip-send").start();
            }
        }));
        row.addView(toolButton("从 Linux 取回", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final Button btn = (Button) v;
                btn.setEnabled(false);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String s = ClipBridge.read(DesktopActivity.this);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                btn.setEnabled(true);
                                if (s.length() == 0) {
                                    showTip("Linux 剪贴板里现在是空的");
                                    return;
                                }
                                input.setText(s);
                                ClipBridge.androidSet(DesktopActivity.this, s);
                                showTip("已取回，并放进平板剪贴板（" + s.length() + " 字）");
                            }
                        });
                    }
                }, "clip-get").start();
            }
        }));
        box.addView(row);

        holder[0] = LbDialog.builder(this, ACCENT)
                .title("剪贴板")
                .message("两个系统共用一段文字：发到 Linux 后到桌面里按 Ctrl+V；从 Linux 取回会同时放进平板剪贴板。中文和表情都能过去。")
                .content(box)
                .noOk()
                .cancel("关闭")
                .show();
    }

    /**
     * 1.17.0：平板存储授权。targetSdk 还是 28，但 HyperOS 上 /storage/emulated/0 走的是
     * 「所有文件访问」开关，没打开时容器里的 /sdcard 是空的（读写都 Permission denied）。
     * 这里一键跳到系统那个开关页，回来时检测到已授权就顺手把桌面重建一遍，
     * 让新会话按已授权的路径重新绑定 /sdcard。
     */
    private void showStorageDialog() {
        if (ClipBridge.storageOk()) {
            LbDialog.info(this, ACCENT, "平板存储已可用",
                    "桌面上的「平板存储」图标打开的就是平板的存储（下载、文档、图片都在里面），"
                            + "在 Linux 里存的文件也能在平板的文件管理器里看到。");
            return;
        }
        LbDialog.confirm(this, ACCENT, "打开平板存储",
                "Linux 桌面需要读写平板的公共存储（下载 / 文档 / 图片）。请在接下来的页面里打开"
                        + "「授予管理所有文件的权限」，回来会看到「已接上平板存储」。",
                "去授权", new LbDialog.Result() {
                    @Override
                    public void onResult(int which) {
                        openAllFilesSettings();
                    }
                });
    }

    private void openAllFilesSettings() {
        try {
            Intent i = new Intent("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION");
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION"));
            } catch (Throwable t2) {
                showTip("这台机器没有这个设置页，改用 adb 授权");
            }
        }
    }

    // ---------------- 平板软键盘直通 ----------------

    /**
     * 这块平板（Redmi Pad Pro / HyperOS）在系统里被当成“接了实体键盘”，
     * secure 设置 show_ime_with_hard_keyboard=0 时输入法拒绝弹软键盘，
     * 只留一个「拼 / En」小气泡（实测 sogou 日志 onWindowShown 但输入视图高度 0）。
     * 这里把它改成 1：需要 WRITE_SECURE_SETTINGS（adb 授权一次的开发级权限）。
     */
    private void ensureImeWithHardKeyboard() {
        final String KEY = "show_ime_with_hard_keyboard"; // Settings.Secure 里是 @hide 常量
        try {
            int v = android.provider.Settings.Secure.getInt(getContentResolver(), KEY, 0);
            if (v != 1) {
                android.provider.Settings.Secure.putInt(getContentResolver(), KEY, 1);
            }
        } catch (Throwable ignored) {
            // 没权限就算了：系统设置里手动打开「显示虚拟键盘」也能达到同样效果
        }
    }

    private void applyImmersive(boolean immersive) {
        int flags = View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (immersive) {
            flags |= View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    /** 出/收平板软键盘。显示后，每一次输入都经 ImeView 直接落到 Linux 桌面 */
    private void toggleKeyboard() {
        if (imm == null || imeView == null) {
            return;
        }
        if (keyboardOn) {
            imm.hideSoftInputFromWindow(imeView.getWindowToken(), 0);
            keyboardOn = false;
            applyImmersive(true);
        } else {
            // 先退出沉浸模式再弹键盘，否则输入法会被系统立刻收起
            applyImmersive(false);
            ensureImeWithHardKeyboard();
            imeView.requestFocus();
            keyboardOn = imm.showSoftInput(imeView, InputMethodManager.SHOW_IMPLICIT);
            if (!keyboardOn) {
                // 少数 ROM 上首次 showSoftInput 会被忽略，toggle 一次兜底
                imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
                keyboardOn = true;
            }
            // 等窗口 insets 稳定后再确认一次，避免个别 ROM 首帧吞掉请求
            imeView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (keyboardOn && imm != null && imeView != null) {
                        imm.showSoftInput(imeView, InputMethodManager.SHOW_IMPLICIT);
                    }
                }
            }, 250);
        }
        updateKbButton();
        // MIUI/HyperOS 上 adjustResize 不一定会缩窗口，这里自己量一次键盘高度，
        // 把桌面等比缩到键盘上方，避免窗口下半截被键盘压住看不见
        view.postDelayed(new Runnable() {
            @Override
            public void run() {
                applyKeyboardInset();
            }
        }, 450);
        view.postDelayed(new Runnable() {
            @Override
            public void run() {
                applyKeyboardInset();
            }
        }, 900);
    }

    /** 量出软键盘遮住的高度，交给 DesktopView 做等比缩放 + 把键盘按钮抬到键盘上方 */
    private int lastKbInset = -1;

    private void applyKeyboardInset() {
        if (view == null) {
            return;
        }
        int kb = 0;
        if (keyboardOn) {
            View decor = getWindow().getDecorView();
            int decorH = decor.getHeight();
            if (decorH <= 0) {
                decorH = getResources().getDisplayMetrics().heightPixels;
            }
            Rect r = new Rect();
            decor.getWindowVisibleDisplayFrame(r);
            int covered = decorH - r.bottom;
            if (covered > decorH / 4 && covered < decorH * 9 / 10) {
                kb = covered;
            }
        }
        if (kb == lastKbInset) {
            return;
        }
        lastKbInset = kb;
        view.setBottomInset(kb);
        layoutFabs(kb);
    }

    /** 右下角两个浮钮（✋ 手势 / ⌨ 键盘）跟着软键盘一起抬高，键盘收起时落回原位 */
    private void layoutFabs(int kb) {
        int base = dp(24) + (kb > 0 ? kb + dp(8) : 0);
        if (kbButton != null) {
            ViewGroup.MarginLayoutParams lp =
                    (ViewGroup.MarginLayoutParams) kbButton.getLayoutParams();
            if (lp.bottomMargin != base) {
                lp.bottomMargin = base;
                kbButton.setLayoutParams(lp);
            }
        }
        if (gestureButton != null) {
            ViewGroup.MarginLayoutParams lp =
                    (ViewGroup.MarginLayoutParams) gestureButton.getLayoutParams();
            int gb = base + dp(46) + dp(10);
            if (lp.bottomMargin != gb) {
                lp.bottomMargin = gb;
                gestureButton.setLayoutParams(lp);
            }
        }
    }

    private void updateKbButton() {
        if (kbButton == null) {
            return;
        }
        kbButton.setAlpha(keyboardOn ? 0.95f : 0.6f);
        kbButton.setText(keyboardOn ? "⌨✓" : "⌨");
    }

    // ---------------- 触控手势面板（桌面浮层） ----------------

    private View buildGestureOverlay() {
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(0x8C000000);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setGesturePanelVisible(false);
            }
        });

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.roundStroke(this, 0xFF141A23, 24f, Ui.STROKE));
        card.setPadding(dp(16), dp(14), dp(16), dp(12));
        card.setClickable(true); // 吃掉卡片内的点击，别穿透到遮罩把面板关了

        LinearLayout head = Ui.rowBox(this);
        head.addView(Ui.text(this, "触控手势", 19f, Ui.TEXT, true), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = Ui.text(this, "✕", 17f, Ui.SUB, true);
        close.setPadding(dp(12), dp(6), dp(6), dp(6));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setGesturePanelVisible(false);
            }
        });
        head.addView(close);
        card.addView(head);

        TextView sub = Ui.text(this, "指针 · 双击 · 长按 · 多指｜改完立即生效，不用重启桌面", 11.5f, Ui.MUTED, false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(4);
        sub.setLayoutParams(slp);
        card.addView(sub);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        desktopGesturePanel = new GesturePanel(this, ACCENT, new GesturePanel.Listener() {
            @Override
            public void onChanged() {
                showGestureHud("手势设置已保存，立即生效");
            }
        });
        sv.addView(desktopGesturePanel, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button done = Ui.pill(this, "完成", true, ACCENT, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setGesturePanelVisible(false);
            }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        dlp.topMargin = dp(8);
        done.setLayoutParams(dlp);
        card.addView(done);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(420),
                FrameLayout.LayoutParams.MATCH_PARENT);
        clp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        clp.rightMargin = dp(14);
        clp.topMargin = dp(14);
        clp.bottomMargin = dp(14);
        scrim.addView(card, clp);
        return scrim;
    }

    private void toggleGesturePanel() {
        setGesturePanelVisible(!gesturePanelVisible);
    }

    private void setGesturePanelVisible(boolean show) {
        if (gestureOverlay == null) {
            return;
        }
        gesturePanelVisible = show;
        if (show) {
            if (desktopGesturePanel != null) {
                desktopGesturePanel.refresh();
            }
            gestureOverlay.setVisibility(View.VISIBLE);
            gestureOverlay.setAlpha(0f);
            gestureOverlay.animate().alpha(1f).setDuration(160).start();
        } else {
            gestureOverlay.animate().alpha(0f).setDuration(130).withEndAction(new Runnable() {
                @Override
                public void run() {
                    if (!gesturePanelVisible && gestureOverlay != null) {
                        gestureOverlay.setVisibility(View.GONE);
                    }
                }
            }).start();
        }
    }

    // ---------------- 手势识别提示（HUD） ----------------

    private final Runnable hideHudLater = new Runnable() {
        @Override
        public void run() {
            if (gestureHud != null) {
                gestureHud.animate().alpha(0f).setDuration(200).start();
            }
        }
    };

    /** 手势引擎识别出一个手势后，顶部显示一行结果；在面板里关掉「手势提示」就不显示 */
    private void showGestureHud(String msg) {
        if (gestureHud == null || msg == null) {
            return;
        }
        if (!GestureConfig.hud) {
            android.util.Log.i("LinuxBox", "gesture " + msg);
            return;
        }
        android.util.Log.i("LinuxBox", "gesture " + msg);
        gestureHud.setText(msg);
        gestureHud.setVisibility(View.VISIBLE);
        gestureHud.setAlpha(1f);
        bg.removeCallbacks(hideHudLater);
        bg.postDelayed(hideHudLater, 1200);
    }

    /**
     * IME 的输入捕获视图：一个极小的透明 View，只负责拿焦点接收输入法事件。
     * 不是 EditText，所以不会在平板上弹出一块白色输入框，屏幕上看到的只有软键盘本身。
     */
    private class ImeView extends View {
        ImeView(Context c) {
            super(c);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setAlpha(0.035f);
            setBackgroundColor(0x00000000);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo out) {
            out.inputType = InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            return new BaseInputConnection(this, true) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (text != null) {
                        sendTextLive(text.toString());
                    }
                    return true;
                }

                /** 拼音候选阶段不发，等用户选定后 commitText 一次性送出 */
                @Override
                public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    return true;
                }

                @Override
                public boolean finishComposingText() {
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    for (int i = 0; i < beforeLength; i++) {
                        tapKey(KEY_BACKSPACE);
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        handleImeKey(event);
                    }
                    return true;
                }
            };
        }
    }

    /** 软键盘上的功能键（退格/回车等有时以 KeyEvent 形式送进来） */
    private void handleImeKey(KeyEvent e) {
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DEL:
                tapKey(KEY_BACKSPACE);
                break;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                tapKey(KEY_RETURN);
                break;
            case KeyEvent.KEYCODE_TAB:
                tapKey(KEY_TAB);
                break;
            case KeyEvent.KEYCODE_ESCAPE:
                tapKey(KEY_ESC);
                break;
            default:
                int c = e.getUnicodeChar();
                if (c >= 0x20 && c <= 0x7E) {
                    sendAscii((char) c);
                }
                break;
        }
    }

    /**
     * 把输入法提交的文本送到远端：
     * ASCII 走 keysym 逐个敲（跟真键盘一致，终端/编辑器立刻响应）；
     * 中文等非 ASCII 先塞进远端剪贴板，再自动按 Ctrl+V 粘贴
     * （Xvnc 的键盘只有 ASCII 有键码，Unicode keysym 映射不到任何键，实测 keycode=0）。
     */
    private void sendTextLive(String text) {
        if (client == null || text == null || text.isEmpty()) {
            return;
        }
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                flushCjk(cjk);
                tapKey(KEY_RETURN);
            } else if (c == '\t') {
                flushCjk(cjk);
                tapKey(KEY_TAB);
            } else if (c == 8) {
                flushCjk(cjk);
                tapKey(KEY_BACKSPACE);
            } else if (c >= 0x20 && c <= 0x7E) {
                flushCjk(cjk);
                sendAscii(c);
            } else {
                cjk.append(c);
            }
        }
        flushCjk(cjk);
    }

    /** 把攒下来的中文一次送进远端剪贴板，再触发粘贴 */
    private void flushCjk(StringBuilder buf) {
        if (buf == null || buf.length() == 0) {
            return;
        }
        final String s = buf.toString();
        buf.setLength(0);
        client.sendClientCutText(s);
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (client == null) {
                    return;
                }
                // Shift+Insert 比 Ctrl+V 通用：xterm 只认 Shift+Insert，
                // GTK / Qt / Chromium(VS Code) 两种都认，而 VNC 的剪贴板同时写 PRIMARY 和 CLIPBOARD
                client.sendKey(KEY_SHIFT_L, true);
                client.sendKey(KEY_INSERT, true);
                client.sendKey(KEY_INSERT, false);
                client.sendKey(KEY_SHIFT_L, false);
            }
        }, 220);
    }

    /** 单个可打印 ASCII：按 keysym 发送，需要时补 Shift */
    private void sendAscii(char c) {
        if (client == null) {
            return;
        }
        boolean shift = Character.isUpperCase(c) || "~!@#$%^&*()_+{}|:\"<>?".indexOf(c) >= 0;
        if (shift) {
            client.sendKey(KEY_SHIFT_L, true);
        }
        client.sendKey(c, true);
        client.sendKey(c, false);
        if (shift) {
            client.sendKey(KEY_SHIFT_L, false);
        }
    }

    /**
     * 硬件键盘（蓝牙键盘 / 平板自带的实体键）也照桌面习惯转发到 Linux。
     * 返回 true 表示这条按键已被远端消费。
     *
     * 1.25.0：安卓的"返回"（手势返回 / 实体返回键）以前在这个页面上等于"退出整个桌面"，
     * 可这是平板上最常按的一下 —— 想关掉一个窗口、想回桌面，结果整个 Linux 被退掉。
     * 现在改成三段：键盘开着先收键盘；否则先把窗口收起到桌面；4 秒内再按一次才退回应用首页。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (keyboardOn) {
                    toggleKeyboard();
                } else {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (backArmedAt > 0 && now - backArmedAt <= 4000) {
                        backArmedAt = 0;
                        finish();
                    } else {
                        backArmedAt = now;
                        // Ctrl+Alt+D：XFCE 的「显示桌面」，把窗口全部收起（不关，数据不丢）
                        if (client != null) {
                            client.sendKey(KEY_CTRL_L, true);
                            client.sendKey(KEY_ALT_L, true);
                            client.sendKey(0x64, true);   // d
                            client.sendKey(0x64, false);
                            client.sendKey(KEY_ALT_L, false);
                            client.sendKey(KEY_CTRL_L, false);
                        }
                        showTip("窗口已收起到桌面 · 4 秒内再按一次返回应用首页");
                    }
                }
            }
            return true;
        }
        if (client == null) {
            return super.dispatchKeyEvent(e);
        }
        int keysym = 0;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DEL: keysym = KEY_BACKSPACE; break;
            case KeyEvent.KEYCODE_FORWARD_DEL: keysym = KEY_DELETE; break;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: keysym = KEY_RETURN; break;
            case KeyEvent.KEYCODE_TAB: keysym = KEY_TAB; break;
            case KeyEvent.KEYCODE_ESCAPE: keysym = KEY_ESC; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: keysym = KEY_LEFT; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: keysym = KEY_RIGHT; break;
            case KeyEvent.KEYCODE_DPAD_UP: keysym = KEY_UP; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: keysym = KEY_DOWN; break;
            case KeyEvent.KEYCODE_MOVE_HOME: keysym = KEY_HOME; break;
            case KeyEvent.KEYCODE_MOVE_END: keysym = KEY_END; break;
            case KeyEvent.KEYCODE_PAGE_UP: keysym = KEY_PAGE_UP; break;
            case KeyEvent.KEYCODE_PAGE_DOWN: keysym = KEY_PAGE_DOWN; break;
            default: break;
        }
        if (keysym == 0) {
            // 字母/数字/符号：交给 unicodeChar，有 Ctrl/Alt 组合时补上修饰键
            int c = e.getUnicodeChar(e.getMetaState() & ~KeyEvent.META_SHIFT_ON);
            if (c >= 0x20 && c <= 0x7E) {
                if (e.getAction() != KeyEvent.ACTION_DOWN) {
                    return true;
                }
                if (e.isCtrlPressed()) {
                    client.sendKey(KEY_CTRL_L, true);
                }
                if (e.isAltPressed()) {
                    client.sendKey(KEY_ALT_L, true);
                }
                sendAscii((char) c);
                if (e.isAltPressed()) {
                    client.sendKey(KEY_ALT_L, false);
                }
                if (e.isCtrlPressed()) {
                    client.sendKey(KEY_CTRL_L, false);
                }
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getRepeatCount() == 0) {
                tapKey(keysym);
            }
        }
        return true;
    }

/**
     * 负责把远端画面等比缩放绘制，并把触摸换算成远端坐标。
     *
     * 1.12.0 起触控全部走「手势引擎」，动作由 GestureConfig 决定（桌面 ✋ 手势面板里可改）：
     *   · 指针：直接触控（点哪到哪）或 触控板（滑动移指针，像笔记本触控板）
     *   · 单击 / 双击 / 长按 / 双指轻点 / 三指轻点 / 双指滑动滚动，均可配置
     *   · 识别结果顶部 HUD 提示一行，方便对照面板
     */
    private class DesktopView extends View {

        private static final int SLOP_DP = 10;

        private final Paint paint = new Paint();
        private final Rect dst = new Rect();

        // ---- 远端指针当前位置（直接触控跟着手指走；触控板靠它做相对移动） ----
        private int curRx = -1;
        private int curRy = -1;

        // ---- 单指手势状态 ----
        private float downRawX;
        private float downRawY;
        private float curTouchX;
        private float curTouchY;
        private float lastMoveX;
        private float lastMoveY;
        private long downTime;
        private boolean moved;            // 本次按下是否已超过拖动阈值
        private boolean dragging;         // 左键按下拖动中
        private boolean dragHeld;         // 长按「按住左键拖拽」中
        private boolean longPressFired;
        private boolean doubleCandidate;  // 当前这次按下是双击里的第二下
        private boolean gestureConsumed;  // 顶部边缘下滑等被 App 吞掉的手势
        private boolean edgeCandidate;
        private boolean edgeFired;
        private Runnable longPressChecker;
        private Runnable pendingTapRunner;
        private Runnable releaseRunner;
        private long lastTapUpTime;
        private float lastTapX;
        private float lastTapY;

        // ---- 多指手势状态 ----
        private boolean inMulti;
        private boolean multiTouchConsumed;
        private int maxPointerCount;
        private float scrollAccX;
        private float scrollAccY;
        private final float[] lastPtrX = new float[4];
        private final float[] lastPtrY = new float[4];

        // ---- 触控板模式累计位移（不足 1 个远端像素的零头留到下次） ----
        private float tpAccX;
        private float tpAccY;

        DesktopView() {
            super(DesktopActivity.this);
            setBackgroundColor(Color.BLACK);
        }

        /** 底部被软键盘遮住的高度（像素）：桌面只在它上面这块区域里等比显示 */
        private int bottomInset = 0;

        void setBottomInset(int px) {
            if (px < 0) {
                px = 0;
            }
            if (bottomInset != px) {
                bottomInset = px;
                invalidate();
            }
        }

        private int usableHeight() {
            int h = getHeight() - bottomInset;
            return h > 32 ? h : 32;
        }

        /** VNC 重连后远端指针位置未知：回到屏幕中心重新开始 */
        void onDesktopConnected() {
            curRx = -1;
            curRy = -1;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Bitmap bmp;
            int w;
            int h;
            synchronized (client.lock) {
                bmp = client.getFrame();
                w = client.getWidth();
                h = client.getHeight();
            }
            if (bmp == null || w <= 0 || h <= 0) {
                paint.setColor(0xFF8794A6);
                paint.setTextSize(dp(14));
                canvas.drawText("正在启动 " + Config.flavor().name + " 桌面…", dp(28), dp(64), paint);
                return;
            }
            float scale = Math.min((float) getWidth() / w, (float) usableHeight() / h);
            int dw = (int) (w * scale);
            int dh = (int) (h * scale);
            int left = (getWidth() - dw) / 2;
            int top = (usableHeight() - dh) / 2;
            dst.set(left, top, left + dw, top + dh);
            synchronized (client.lock) {
                canvas.drawBitmap(bmp, null, dst, paint);
            }
        }

        /** 屏幕坐标 -> 远端坐标，画面外的点夹到边界 */
        private int[] toRemote(float x, float y) {
            int w = client.getWidth();
            int h = client.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            float scale = Math.min((float) getWidth() / w, (float) usableHeight() / h);
            int dw = (int) (w * scale);
            int dh = (int) (h * scale);
            int left = (getWidth() - dw) / 2;
            int top = (usableHeight() - dh) / 2;
            int rx = (int) ((x - left) / scale);
            int ry = (int) ((y - top) / scale);
            if (rx < 0) rx = 0;
            if (ry < 0) ry = 0;
            if (rx >= w) rx = w - 1;
            if (ry >= h) ry = h - 1;
            return new int[]{rx, ry};
        }

        // ================= 指针与点击基元 =================

        private void ensurePtr() {
            if (curRx < 0 || curRy < 0) {
                int w = client.getWidth();
                int h = client.getHeight();
                if (w > 0 && h > 0) {
                    curRx = w / 2;
                    curRy = h / 2;
                }
            }
        }

        private void sendPtr(int mask) {
            if (client == null || curRx < 0 || curRy < 0) {
                return;
            }
            client.sendPointer(curRx, curRy, mask);
        }

        /**
         * 1.21.0：手势被我们"截走"时（下拉呼出控制条等），
         * 把可能已经按下去的左键补一个抬起 —— 否则 X 里那只键会永远按着，
         * 桌面上就留下一个再也消不掉的框选框。
         */
        private void releaseHeldPointer() {
            cancelPendingRelease();
            if (dragging || dragHeld) {
                dragging = false;
                dragHeld = false;
                sendPtr(0);
            }
        }

        private void cancelPendingRelease() {
            if (releaseRunner != null) {
                removeCallbacks(releaseRunner);
                releaseRunner = null;
            }
        }

        /** 在指针当前位置按下再抬起（60ms 间隔，X 端才认得出是一次点击） */
        private void clickMask(int mask) {
            ensurePtr();
            if (client == null || curRx < 0) {
                return;
            }
            final int px = curRx;
            final int py = curRy;
            if (releaseRunner != null) {
                // 上一次点击的抬起还没发：先把手抬起来，保证按下/抬起成对
                removeCallbacks(releaseRunner);
                releaseRunner = null;
                client.sendPointer(px, py, 0);
            }
            client.sendPointer(px, py, mask);
            releaseRunner = new Runnable() {
                @Override
                public void run() {
                    releaseRunner = null;
                    if (client != null) {
                        client.sendPointer(px, py, 0);
                    }
                }
            };
            postDelayed(releaseRunner, 60);
        }

        /** 屏幕 1px 对应多少远端像素（等比缩放，横竖一致） */
        private float remotePerScreen() {
            int w = client.getWidth();
            int h = client.getHeight();
            if (w <= 0 || h <= 0) {
                return 1f;
            }
            float scale = Math.min((float) getWidth() / w, (float) usableHeight() / h);
            return scale > 0f ? 1f / scale : 1f;
        }

        private int clampVal(int v, int hi) {
            if (v < 0) return 0;
            if (v > hi) return hi;
            return v;
        }

        private float slop() {
            return dp(SLOP_DP);
        }

        // ================= 触摸总入口 =================

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (client == null) {
                return true;
            }
            final int action = e.getActionMasked();

            if (action == MotionEvent.ACTION_POINTER_DOWN && !inMulti) {
                enterMulti(e);
                return true;
            }
            if (inMulti) {
                return handleMulti(e);
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    return onDown(e);
                case MotionEvent.ACTION_MOVE:
                    return onMove(e);
                case MotionEvent.ACTION_UP:
                    return onUp(e);
                case MotionEvent.ACTION_CANCEL:
                    cancelLongPressCheck();
                    cancelPendingTap();
                    cancelPendingRelease();
                    if (dragging || dragHeld) {
                        dragging = false;
                        dragHeld = false;
                        sendPtr(0);
                    }
                    longPressFired = false;
                    moved = false;
                    doubleCandidate = false;
                    edgeCandidate = false;
                    edgeFired = false;
                    gestureConsumed = false;
                    lastTapUpTime = 0;
                    return true;
                default:
                    return true;
            }
        }

        // ================= 单指 =================

        private boolean onDown(MotionEvent e) {
            ensurePtr();
            final int mode = GestureConfig.pointerMode;
            gestureConsumed = false;
            moved = false;
            dragging = false;
            dragHeld = false;
            longPressFired = false;
            doubleCandidate = false;
            edgeFired = false;
            downRawX = e.getX();
            downRawY = e.getY();
            curTouchX = downRawX;
            curTouchY = downRawY;
            lastMoveX = downRawX;
            lastMoveY = downRawY;
            downTime = System.currentTimeMillis();
            edgeCandidate = (mode == GestureConfig.POINTER_DIRECT) && e.getY() < dp(28);

            long now = android.os.SystemClock.uptimeMillis();
            boolean nearLast = lastTapUpTime > 0
                    && (now - lastTapUpTime) <= GestureConfig.doubleTapMs()
                    && Math.abs(downRawX - lastTapX) <= dp(28)
                    && Math.abs(downRawY - lastTapY) <= dp(28);
            if (nearLast) {
                // 第二下落在双击窗口内：之前挂起的「延迟单击」不发了，等抬手执行双击动作
                doubleCandidate = true;
                cancelPendingTap();
            } else {
                // 上一次的延迟单击还没发就先补发，再开始新手势
                flushPendingTap();
                lastTapUpTime = 0;
                if (mode == GestureConfig.POINTER_DIRECT && !edgeCandidate) {
                    int[] p = toRemote(downRawX, downRawY);
                    if (p != null) {
                        curRx = p[0];
                        curRy = p[1];
                        client.sendPointer(curRx, curRy, 0); // 先把指针挪到位
                    }
                }
            }
            scheduleLongPress();
            return true;
        }

        private boolean onMove(MotionEvent e) {
            curTouchX = e.getX();
            curTouchY = e.getY();

            // 从顶部边缘下滑 -> 呼出控制条（不打扰远端）
            if (edgeCandidate && !edgeFired && curTouchY - downRawY > dp(40)) {
                edgeFired = true;
                gestureConsumed = true;
                cancelPendingTap();
                // 1.21.0：呼出控制条之前，先把可能已经按下去的左键松开。
                // 下拉过程中先越过拖动阈值（8dp）就已经发过一次 press，
                // 这一下如果不松开，X 里那只左键会一直按着 ——
                // 表现就是桌面上留着一个再也消不掉的框选框。
                releaseHeldPointer();
                setBarVisible(true);
                return true;
            }
            if (gestureConsumed) {
                return true;
            }

            float dx = curTouchX - downRawX;
            float dy = curTouchY - downRawY;
            // 1.21.0：从顶部边缘"往下拉"是在唤控制条，别把它当成拖动左键
            // （以前这里会先发一次 press，框选框就是这么来的）
            boolean edgePull = edgeCandidate && Math.abs(dy) > Math.abs(dx);
            if (!moved && !longPressFired && !dragHeld && !edgePull) {
                if (dx * dx + dy * dy > slop() * slop()) {
                    moved = true;
                    cancelLongPressCheck();
                    cancelPendingTap();
                    cancelPendingRelease();
                    if (GestureConfig.pointerMode == GestureConfig.POINTER_DIRECT) {
                        // Windows 式：一拖动就是「按住左键拖着走」，可拖窗口、框选文字
                        dragging = true;
                        sendPtr(1);
                    }
                    tpAccX = 0;
                    tpAccY = 0;
                    lastMoveX = curTouchX;
                    lastMoveY = curTouchY;
                }
            }
            if (!moved && !longPressFired && !dragHeld) {
                return true; // 还没过拖动阈值，先不动指针
            }

            int mask = (dragging || dragHeld) ? 1 : 0;
            if (GestureConfig.pointerMode == GestureConfig.POINTER_TRACKPAD) {
                // 触控板：手指位移 × 屏幕/远端比例 × 指针速度 = 远端指针位移
                float k = remotePerScreen() * GestureConfig.pointerSpeedMult();
                tpAccX += (curTouchX - lastMoveX) * k;
                tpAccY += (curTouchY - lastMoveY) * k;
                lastMoveX = curTouchX;
                lastMoveY = curTouchY;
                int sx = (int) tpAccX;
                int sy = (int) tpAccY;
                if (sx != 0 || sy != 0) {
                    tpAccX -= sx;
                    tpAccY -= sy;
                    curRx = clampVal(curRx + sx, client.getWidth() - 1);
                    curRy = clampVal(curRy + sy, client.getHeight() - 1);
                    client.sendPointer(curRx, curRy, mask);
                }
            } else {
                int[] p = toRemote(curTouchX, curTouchY);
                if (p != null) {
                    curRx = p[0];
                    curRy = p[1];
                    client.sendPointer(curRx, curRy, mask);
                }
            }
            return true;
        }

        private boolean onUp(MotionEvent e) {
            cancelLongPressCheck();

            if (gestureConsumed || edgeFired) {
                gestureConsumed = false;
                edgeFired = false;
                edgeCandidate = false;
                releaseHeldPointer();
                lastTapUpTime = 0;
                return true;
            }
            if (dragging || dragHeld) {
                dragging = false;
                dragHeld = false;
                cancelPendingRelease();
                sendPtr(0);
                lastTapUpTime = 0;
                return true;
            }
            if (longPressFired) {
                longPressFired = false;
                lastTapUpTime = 0;
                return true;
            }
            // 1.23.0：顶部边缘"拉了一下但没拉够"（未到 40dp 呼出控制条）时，
            // 以前会落到下面的"轻点"分支，把这次下拉当成一次桌面单击 —— 顺手选中/误开一个图标。
            // 从顶栏往下拉本来就是系统手势，只要手离出发点超过 10dp 就整段吞掉，不算点击。
            if (edgeCandidate && Math.abs(e.getY() - downRawY) > dp(10)) {
                edgeCandidate = false;
                lastTapUpTime = 0;
                return true;
            }
            // 1.28.1：顶部 28dp 是「下拉呼出控制条」的边缘区，onDown 里故意不挪指针。
            // 可这一条正是 macOS 风格顶栏，轻点顶栏上的按钮/图标时必须先把指针挪到按下的位置，
            // 否则点击会落在上一次的旧坐标上（表现为点顶栏没反应、反而把别的窗口提到前台）。
            if (edgeCandidate) {
                int[] ep = toRemote(downRawX, downRawY);
                if (ep != null) {
                    curRx = ep[0];
                    curRy = ep[1];
                    client.sendPointer(curRx, curRy, 0);
                }
            }
            edgeCandidate = false;
            if (moved) {
                lastTapUpTime = 0;
                return true;
            }

            // ---- 轻点 ----
            if (doubleCandidate) {
                doubleCandidate = false;
                lastTapUpTime = 0;
                performDoubleTap();
                return true;
            }
            lastTapX = e.getX();
            lastTapY = e.getY();
            lastTapUpTime = android.os.SystemClock.uptimeMillis();
            if (GestureConfig.doubleTapAction == GestureConfig.DOUBLE_LEFT) {
                // 双击就是「左键双击」：第一下立刻点，零延迟；
                // 第二下再点一次，X 在双击时间内收到两次点击就识别成双击
                hud("单击 → " + GestureConfig.tapName());
                clickMask(GestureConfig.tapMask());
            } else {
                // 双击被改成了别的动作：单击要等双击窗口过去才能确定，先挂起
                schedulePendingTap();
            }
            return true;
        }

        // ================= 单击挂起 / 双击 / 长按 =================

        private void schedulePendingTap() {
            cancelPendingTap();
            pendingTapRunner = new Runnable() {
                @Override
                public void run() {
                    pendingTapRunner = null;
                    hud("单击 → " + GestureConfig.tapName());
                    clickMask(GestureConfig.tapMask());
                }
            };
            postDelayed(pendingTapRunner, GestureConfig.doubleTapMs());
        }

        private void cancelPendingTap() {
            if (pendingTapRunner != null) {
                removeCallbacks(pendingTapRunner);
                pendingTapRunner = null;
            }
        }

        private void flushPendingTap() {
            if (pendingTapRunner != null) {
                removeCallbacks(pendingTapRunner);
                pendingTapRunner = null;
                hud("单击 → " + GestureConfig.tapName());
                clickMask(GestureConfig.tapMask());
            }
        }

        private void performDoubleTap() {
            switch (GestureConfig.doubleTapAction) {
                case GestureConfig.DOUBLE_LEFT:
                    hud("双击 → 左键双击");
                    clickMask(1);
                    break;
                case GestureConfig.DOUBLE_RIGHT:
                    hud("双击 → 右键单击");
                    clickMask(4);
                    break;
                case GestureConfig.DOUBLE_MIDDLE:
                    hud("双击 → 中键单击");
                    clickMask(2);
                    break;
                case GestureConfig.DOUBLE_PANEL:
                    hud("双击 → 手势面板");
                    toggleGesturePanel();
                    break;
                default:
                    hud("双击 → 不响应");
                    break;
            }
        }

        private void scheduleLongPress() {
            cancelLongPressCheck();
            longPressChecker = new Runnable() {
                @Override
                public void run() {
                    if (moved || longPressFired) {
                        return;
                    }
                    longPressFired = true;
                    doubleCandidate = false;
                    cancelPendingTap();
                    lastTapUpTime = 0;
                    switch (GestureConfig.longPressAction) {
                        case GestureConfig.LONG_RIGHT:
                            hud("长按 → 右键单击");
                            clickMask(4);
                            break;
                        case GestureConfig.LONG_MIDDLE:
                            hud("长按 → 中键单击");
                            clickMask(2);
                            break;
                        case GestureConfig.LONG_PANEL:
                            hud("长按 → 手势面板");
                            toggleGesturePanel();
                            break;
                        case GestureConfig.LONG_DRAG:
                            hud("长按 → 按住左键拖拽");
                            cancelPendingRelease();
                            dragHeld = true;
                            sendPtr(1);
                            lastMoveX = curTouchX;
                            lastMoveY = curTouchY;
                            tpAccX = 0;
                            tpAccY = 0;
                            break;
                        default:
                            hud("长按 → 不响应");
                            break;
                    }
                }
            };
            postDelayed(longPressChecker, GestureConfig.longPressMs());
        }

        private void cancelLongPressCheck() {
            if (longPressChecker != null) {
                removeCallbacks(longPressChecker);
                longPressChecker = null;
            }
        }

        // ================= 多指 =================

        private void enterMulti(MotionEvent e) {
            inMulti = true;
            maxPointerCount = Math.max(2, e.getPointerCount());
            if (dragging || dragHeld) {
                dragging = false;
                dragHeld = false;
                cancelPendingRelease();
                sendPtr(0);
            }
            cancelLongPressCheck();
            cancelPendingTap();
            doubleCandidate = false;
            moved = false;
            longPressFired = false;
            gestureConsumed = false;
            edgeCandidate = false;
            edgeFired = false;
            multiTouchConsumed = false;
            scrollAccX = 0;
            scrollAccY = 0;
            downTime = System.currentTimeMillis();
            lastTapUpTime = 0;
            int n = Math.min(e.getPointerCount(), 4);
            for (int i = 0; i < n; i++) {
                lastPtrX[i] = e.getX(i);
                lastPtrY[i] = e.getY(i);
            }
        }

        private boolean handleMulti(MotionEvent e) {
            final int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                maxPointerCount = Math.max(maxPointerCount, e.getPointerCount());
                int n = Math.min(e.getPointerCount(), 4);
                for (int i = 0; i < n; i++) {
                    lastPtrX[i] = e.getX(i);
                    lastPtrY[i] = e.getY(i);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (maxPointerCount >= 3) {
                    return true; // 三指只认轻点，不做滚动
                }
                if (e.getPointerCount() >= 2) {
                    // 双指：用两指中心点位移换算滚轮（Windows 触控板式滚动）
                    float cx = (e.getX(0) + e.getX(1)) / 2f;
                    float cy = (e.getY(0) + e.getY(1)) / 2f;
                    float px = (lastPtrX[0] + lastPtrX[1]) / 2f;
                    float py = (lastPtrY[0] + lastPtrY[1]) / 2f;
                    scrollAccY += (cy - py);
                    scrollAccX += (cx - px);
                    lastPtrX[0] = e.getX(0);
                    lastPtrY[0] = e.getY(0);
                    lastPtrX[1] = e.getX(1);
                    lastPtrY[1] = e.getY(1);
                    int sx;
                    int sy;
                    if (GestureConfig.pointerMode == GestureConfig.POINTER_TRACKPAD) {
                        ensurePtr();
                        sx = curRx;
                        sy = curRy;
                    } else {
                        int[] p = toRemote(cx, cy);
                        if (p == null) {
                            return true;
                        }
                        sx = p[0];
                        sy = p[1];
                        curRx = sx;
                        curRy = sy;
                    }
                    int step = dp(GestureConfig.scrollStepDp());
                    while (Math.abs(scrollAccY) >= step) {
                        // 手指上滑 -> 内容上移 -> 滚轮向下（button 5 = 16）
                        boolean down = scrollAccY < 0;
                        client.sendPointer(sx, sy, down ? 16 : 8);
                        client.sendPointer(sx, sy, 0);
                        scrollAccY += down ? step : -step;
                        multiTouchConsumed = true;
                    }
                    while (Math.abs(scrollAccX) >= step) {
                        boolean right = scrollAccX < 0;
                        client.sendPointer(sx, sy, right ? 64 : 32);
                        client.sendPointer(sx, sy, 0);
                        scrollAccX += right ? step : -step;
                        multiTouchConsumed = true;
                    }
                }
                return true;
            }
            if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP) {
                long dur = System.currentTimeMillis() - downTime;
                if (action == MotionEvent.ACTION_POINTER_UP && e.getPointerCount() == 3
                        && maxPointerCount >= 3) {
                    // 第三根手指抬起 = 三指轻点（不等最后一根手指，抬手即响应）
                    if (!multiTouchConsumed && dur < 450) {
                        performThreeFinger();
                    }
                    multiTouchConsumed = true; // 余下两指抬起时不要再触发双指轻点
                    return true;
                }
                if (action == MotionEvent.ACTION_UP) {
                    // 最后一根手指抬起：两指都在 320ms 内按完又抬起 = 双指轻点
                    if (!multiTouchConsumed && dur < 320 && maxPointerCount == 2) {
                        performTwoFingerTap(e);
                    }
                    resetMulti();
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                resetMulti();
                return true;
            }
            return true;
        }

        private void resetMulti() {
            inMulti = false;
            multiTouchConsumed = false;
            maxPointerCount = 0;
            lastTapUpTime = 0;
        }

        private void performTwoFingerTap(MotionEvent e) {
            int act = GestureConfig.twoFingerAction;
            if (act == GestureConfig.TWO_NONE) {
                hud("双指轻点 → 不响应");
                return;
            }
            if (GestureConfig.pointerMode == GestureConfig.POINTER_DIRECT) {
                int[] p = toRemote(e.getX(0), e.getY(0));
                if (p != null) {
                    curRx = p[0];
                    curRy = p[1];
                }
            }
            switch (act) {
                case GestureConfig.TWO_RIGHT:
                    hud("双指轻点 → 右键单击");
                    clickMask(4);
                    break;
                case GestureConfig.TWO_MIDDLE:
                    hud("双指轻点 → 中键单击");
                    clickMask(2);
                    break;
                case GestureConfig.TWO_PANEL:
                    hud("双指轻点 → 手势面板");
                    toggleGesturePanel();
                    break;
                default:
                    break;
            }
        }

        private void performThreeFinger() {
            switch (GestureConfig.threeFingerAction) {
                case GestureConfig.THREE_BAR:
                    hud("三指轻点 → 控制条");
                    toggleBar();
                    break;
                case GestureConfig.THREE_PANEL:
                    hud("三指轻点 → 手势面板");
                    toggleGesturePanel();
                    break;
                default:
                    hud("三指轻点 → 不响应");
                    break;
            }
        }

        private void hud(String msg) {
            showGestureHud(msg);
        }
    }
}