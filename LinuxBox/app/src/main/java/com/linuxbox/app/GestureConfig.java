package com.linuxbox.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 触控手势配置（1.12.0）：指针 / 单击 / 双击 / 长按 / 多指手势。
 *
 * 桌面手势引擎（DesktopActivity.DesktopView）和手势面板（GesturePanel）读同一份静态字段，
 * 改动写进 SharedPreferences("linuxbox")，同进程内立即生效，不需要重启桌面。
 * 默认值沿用 Windows 触控屏习惯：直接触控、单击=左键、双击=左键双击、长按=右键。
 */
public final class GestureConfig {

    private static final String PREF = "linuxbox";

    // ---------------- 指针模式 ----------------
    public static final int POINTER_DIRECT = 0;
    public static final int POINTER_TRACKPAD = 1;
    public static final String[] POINTER_MODES = {"直接触控", "触控板"};
    public static final String[] POINTER_MODE_DESC = {
            "手指点哪，指针就到哪；单指滑动直接拖拽窗口 / 选区",
            "手指滑动移动指针（不挡目标）；轻点=单击，长按可设为「按住左键拖拽」"
    };
    public static final String[] SPEED_NAMES = {"慢", "标准", "快"};
    public static final float[] POINTER_SPEED_MULT = {0.8f, 1.2f, 1.8f};

    // ---------------- 单击（轻点） ----------------
    public static final int TAP_LEFT = 0, TAP_MIDDLE = 1, TAP_RIGHT = 2;
    public static final String[] TAP_NAMES = {"左键单击", "中键单击", "右键单击"};
    public static final int[] TAP_MASK = {1, 2, 4};

    // ---------------- 双击 ----------------
    public static final int DOUBLE_LEFT = 0, DOUBLE_RIGHT = 1, DOUBLE_MIDDLE = 2,
            DOUBLE_PANEL = 3, DOUBLE_NONE = 4;
    public static final String[] DOUBLE_NAMES = {"左键双击", "右键单击", "中键单击", "打开手势面板", "不响应"};

    // ---------------- 长按 ----------------
    public static final int LONG_RIGHT = 0, LONG_MIDDLE = 1, LONG_PANEL = 2,
            LONG_DRAG = 3, LONG_NONE = 4;
    public static final String[] LONG_NAMES = {"右键单击", "中键单击", "打开手势面板", "按住左键拖拽", "不响应"};

    // ---------------- 双指轻点 ----------------
    public static final int TWO_RIGHT = 0, TWO_MIDDLE = 1, TWO_PANEL = 2, TWO_NONE = 3;
    public static final String[] TWO_NAMES = {"右键单击", "中键单击", "打开手势面板", "不响应"};

    // ---------------- 三指轻点 ----------------
    public static final int THREE_BAR = 0, THREE_PANEL = 1, THREE_NONE = 2;
    public static final String[] THREE_NAMES = {"呼出控制条", "打开手势面板", "不响应"};

    // ---------------- 延时档位 ----------------
    public static final String[] LONG_DELAY_NAMES = {"0.4 秒", "0.6 秒", "0.8 秒"};
    public static final int[] LONG_DELAY_MS = {400, 600, 800};
    public static final String[] DOUBLE_DELAY_NAMES = {"0.22 秒", "0.28 秒", "0.35 秒"};
    public static final int[] DOUBLE_DELAY_MS = {220, 280, 350};

    // ---------------- 双指滑动（滚动） ----------------
    public static final String[] SCROLL_NAMES = {"慢", "标准", "快"};
    /** 每滚一格需要的滑动距离（dp）：越小越快 */
    public static final int[] SCROLL_STEP_DP = {44, 28, 18};

    // ---------------- 手势识别提示 ----------------
    public static final String[] HUD_NAMES = {"开", "关"};

    // ---------------- 当前值 ----------------
    public static int pointerMode = POINTER_DIRECT;
    public static int pointerSpeed = 1;
    public static int tapAction = TAP_LEFT;
    public static int doubleTapAction = DOUBLE_LEFT;
    public static int longPressAction = LONG_RIGHT;
    public static int longDelayIdx = 1;
    public static int doubleDelayIdx = 1;
    public static int twoFingerAction = TWO_RIGHT;
    public static int threeFingerAction = THREE_BAR;
    public static int scrollSpeed = 1;
    public static boolean hud = true;

    private GestureConfig() {
    }

    public static void load(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        pointerMode = clamp(sp.getInt("g_pointer_mode", POINTER_DIRECT), POINTER_MODES.length);
        pointerSpeed = clamp(sp.getInt("g_pointer_speed", 1), SPEED_NAMES.length);
        tapAction = clamp(sp.getInt("g_tap", TAP_LEFT), TAP_NAMES.length);
        doubleTapAction = clamp(sp.getInt("g_double", DOUBLE_LEFT), DOUBLE_NAMES.length);
        longPressAction = clamp(sp.getInt("g_long", LONG_RIGHT), LONG_NAMES.length);
        longDelayIdx = clamp(sp.getInt("g_long_delay", 1), LONG_DELAY_MS.length);
        doubleDelayIdx = clamp(sp.getInt("g_double_delay", 1), DOUBLE_DELAY_MS.length);
        twoFingerAction = clamp(sp.getInt("g_two", TWO_RIGHT), TWO_NAMES.length);
        threeFingerAction = clamp(sp.getInt("g_three", THREE_BAR), THREE_NAMES.length);
        scrollSpeed = clamp(sp.getInt("g_scroll", 1), SCROLL_NAMES.length);
        hud = sp.getBoolean("g_hud", true);
    }

    public static void save(Context c) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt("g_pointer_mode", pointerMode)
                .putInt("g_pointer_speed", pointerSpeed)
                .putInt("g_tap", tapAction)
                .putInt("g_double", doubleTapAction)
                .putInt("g_long", longPressAction)
                .putInt("g_long_delay", longDelayIdx)
                .putInt("g_double_delay", doubleDelayIdx)
                .putInt("g_two", twoFingerAction)
                .putInt("g_three", threeFingerAction)
                .putInt("g_scroll", scrollSpeed)
                .putBoolean("g_hud", hud)
                .apply();
    }

    /** 恢复出厂设置（不自动保存，调用方随后 save） */
    public static void resetDefaults() {
        pointerMode = POINTER_DIRECT;
        pointerSpeed = 1;
        tapAction = TAP_LEFT;
        doubleTapAction = DOUBLE_LEFT;
        longPressAction = LONG_RIGHT;
        longDelayIdx = 1;
        doubleDelayIdx = 1;
        twoFingerAction = TWO_RIGHT;
        threeFingerAction = THREE_BAR;
        scrollSpeed = 1;
        hud = true;
    }

    private static int clamp(int i, int n) {
        return (i < 0 || i >= n) ? 0 : i;
    }

    // ---------------- 给面板 / 首页用的文字 ----------------
    public static String pointerModeName() {
        return POINTER_MODES[pointerMode];
    }

    public static String doubleTapName() {
        return DOUBLE_NAMES[doubleTapAction];
    }

    public static String longPressName() {
        return LONG_NAMES[longPressAction];
    }

    public static String tapName() {
        return TAP_NAMES[tapAction];
    }

    // ---------------- 给引擎用的数值 ----------------
    public static int tapMask() {
        return TAP_MASK[tapAction];
    }

    public static float pointerSpeedMult() {
        return POINTER_SPEED_MULT[pointerSpeed];
    }

    public static int doubleTapMs() {
        return DOUBLE_DELAY_MS[doubleDelayIdx];
    }

    public static int longPressMs() {
        return LONG_DELAY_MS[longDelayIdx];
    }

    public static int scrollStepDp() {
        return SCROLL_STEP_DP[scrollSpeed];
    }
}