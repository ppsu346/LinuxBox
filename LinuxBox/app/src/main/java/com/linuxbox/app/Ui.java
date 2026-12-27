package com.linuxbox.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 统一的视觉基元（2026 版设计语言）：
 *  · 深色底 + 28dp 圆角卡片 + 1dp 细描边
 *  · 主按钮＝所选系统的强调色渐变胶囊；次按钮＝半透明描边胶囊
 *  · 信息层级靠字号与颜色区分，不用阴影、不用花哨图标
 * 界面里的卡片、按钮、行、徽章全部走这里，弹窗也复用它，保证"哪里都长一个样"。
 */
public final class Ui {

    public static final int BG = 0xFF0B0E13;
    public static final int CARD = 0xFF141A23;
    public static final int CARD_SOFT = 0xFF10161E;
    public static final int STROKE = 0xFF232D3B;
    public static final int TEXT = 0xFFF3F6FA;
    public static final int SUB = 0xFF8794A6;
    public static final int MUTED = 0xFF5E6B7E;
    public static final int OK = 0xFF3DD68C;
    public static final int DANGER = 0xFFE5484D;

    private Ui() {
    }

    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static GradientDrawable round(Context c, int fill, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable roundStroke(Context c, int fill, float radiusDp, int stroke) {
        GradientDrawable d = round(c, fill, radiusDp);
        d.setStroke(dp(c, 1), stroke);
        return d;
    }

    public static GradientDrawable accentGradient(Context c, int accent) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{lighten(accent, 0.22f), darken(accent, 0.14f)});
        g.setCornerRadius(dp(c, 28));
        return g;
    }

    public static int lighten(int color, float f) {
        int r = Math.min(255, (int) (Color.red(color) + 255 * f));
        int g = Math.min(255, (int) (Color.green(color) + 255 * f));
        int b = Math.min(255, (int) (Color.blue(color) + 255 * f));
        return Color.rgb(r, g, b);
    }

    public static int darken(int color, float f) {
        return Color.rgb((int) (Color.red(color) * (1 - f)),
                (int) (Color.green(color) * (1 - f)),
                (int) (Color.blue(color) * (1 - f)));
    }

    /** 带透明度的强调色，做浅色底块 / 选中态用 */
    public static int alpha(int color, int a) {
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s == null ? "" : s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout rowBox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** 标准卡片：28dp 圆角 + 细描边 + 上下 14dp 间距 */
    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(roundStroke(c, CARD, 24f, STROKE));
        l.setPadding(dp(c, 18), dp(c, 16), dp(c, 18), dp(c, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        l.setLayoutParams(lp);
        return l;
    }

    /** 分组标题（卡片内的小灰字） */
    public static TextView sectionLabel(Context c, String s) {
        TextView t = text(c, s, 11.5f, MUTED, true);
        t.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 4);
        t.setLayoutParams(lp);
        return t;
    }

    /** 主按钮 / 次按钮 */
    public static Button pill(Context c, String s, boolean primary, int accent, View.OnClickListener l) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(primary ? 16f : 14.5f);
        b.setTextColor(primary ? 0xFFFFFFFF : TEXT);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(c, 18), 0, dp(c, 18), 0);
        if (Build.VERSION.SDK_INT >= 21) {
            b.setStateListAnimator(null);
        }
        if (primary) {
            b.setBackground(accentGradient(c, accent));
            b.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            b.setBackground(roundStroke(c, 0x14FFFFFF, 28f, STROKE));
        }
        if (l != null) {
            b.setOnClickListener(l);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, primary ? 54 : 46));
        lp.topMargin = dp(c, primary ? 4 : 0);
        lp.bottomMargin = dp(c, primary ? 12 : 8);
        b.setLayoutParams(lp);
        return b;
    }

    /** 小号胶囊按钮（并排放两个用） */
    public static Button chip(Context c, String s, int accent, boolean filled, View.OnClickListener l) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTextColor(filled ? 0xFFFFFFFF : SUB);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        if (Build.VERSION.SDK_INT >= 21) {
            b.setStateListAnimator(null);
        }
        if (filled) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(alpha(accent, 46));
            g.setCornerRadius(dp(c, 22));
            g.setStroke(dp(c, 1), alpha(accent, 130));
            b.setBackground(g);
            b.setTextColor(accent);
        } else {
            b.setBackground(roundStroke(c, 0x0DFFFFFF, 22f, STROKE));
        }
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(c, 42), 1f);
        lp.rightMargin = dp(c, 8);
        b.setLayoutParams(lp);
        return b;
    }

    /** 徽章：小圆角标签 */
    public static TextView badge(Context c, String s, int color) {
        TextView t = text(c, s, 10.5f, color, true);
        t.setPadding(dp(c, 8), dp(c, 3), dp(c, 8), dp(c, 3));
        GradientDrawable g = new GradientDrawable();
        g.setColor(alpha(color, 38));
        g.setCornerRadius(dp(c, 9));
        t.setBackground(g);
        return t;
    }

    /** 设置行：左标题（可带副标题），右值 + › */
    public static LinearLayout row(Context c, String title, String value, View.OnClickListener l) {
        LinearLayout box = rowBox(c);
        box.setPadding(0, dp(c, 13), 0, dp(c, 13));
        box.setBackgroundColor(Color.TRANSPARENT);

        TextView t = text(c, title, 14f, TEXT, false);
        box.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (value != null && value.length() > 0) {
            TextView v = text(c, value, 13f, SUB, false);
            box.addView(v);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.rightMargin = dp(c, 6);
            v.setLayoutParams(vlp);
        }
        box.addView(text(c, "›", 17f, 0xFF4C5768, false));
        box.setOnClickListener(l);
        return box;
    }

    /** 行间发丝线 */
    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(0xFF1C2530);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)));
        return v;
    }

    /** 系统色点 */
    public static View dot(Context c, int color, int sizeDp) {
        View v = new View(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp));
        v.setLayoutParams(lp);
        return v;
    }
}
