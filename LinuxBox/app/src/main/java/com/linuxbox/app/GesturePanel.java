package com.linuxbox.app;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 触控手势面板（1.12.0）：指针 / 单击 / 双击 / 长按 / 多指 一页设置。
 *
 * 同一份面板用在两个地方：
 *   · 首页 →「触控手势」卡片 /「打开触控手势面板」→ 弹窗里
 *   · 桌面 → 右下角 ✋ 浮钮 / 三指轻点 / 控制条「手势」→ 右侧抽屉浮层里
 * 每改一项立刻写盘并回调 onChanged()，桌面手势引擎读同一份 GestureConfig，立刻生效。
 */
public class GesturePanel extends LinearLayout {

    public interface Listener {
        void onChanged();
    }

    public interface IntPick {
        void onPick(int index);
    }

    private static final int VALUE_COLOR = 0xFFF88825;
    private static final int ARROW = 0xFF4C5768;

    private final Context ctx;
    private final int accent;
    private final Listener listener;

    public GesturePanel(Context c, int accent, Listener l) {
        super(c);
        this.ctx = c;
        this.accent = accent;
        this.listener = l;
        setOrientation(VERTICAL);
        setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rebuild();
    }

    private int dp(float v) {
        return Ui.dp(ctx, v);
    }

    /** 重新读一遍 GestureConfig 并重画（外部改了配置，或点了「恢复默认」） */
    public void refresh() {
        rebuild();
    }

    private void rebuild() {
        removeAllViews();
        addPointerSection();
        addSingleSection();
        addMultiSection();
        addFeedbackSection();
        addResetButton();
    }

    /** 任何一项改动：落盘 + 重画面板 + 通知外部（桌面引擎同进程直接读新值） */
    private void apply() {
        GestureConfig.save(ctx);
        rebuild();
        if (listener != null) {
            listener.onChanged();
        }
    }

    // ---------------- 区块 ----------------

    private void addPointerSection() {
        addView(label("指针"));
        addView(segBlock("指针模式", GestureConfig.POINTER_MODES, GestureConfig.pointerMode,
                new IntPick() {
                    @Override
                    public void onPick(int i) {
                        GestureConfig.pointerMode = i;
                        apply();
                    }
                }));
        addView(hint(GestureConfig.POINTER_MODE_DESC[GestureConfig.pointerMode]));
        addView(segBlock("指针速度（触控板模式）", GestureConfig.SPEED_NAMES, GestureConfig.pointerSpeed,
                new IntPick() {
                    @Override
                    public void onPick(int i) {
                        GestureConfig.pointerSpeed = i;
                        apply();
                    }
                }));
        addView(Ui.divider(ctx));
    }

    private void addSingleSection() {
        addView(label("单指手势"));
        addView(pickRow("单击", GestureConfig.TAP_NAMES, GestureConfig.tapAction, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.tapAction = i;
                apply();
            }
        }));
        addView(Ui.divider(ctx));
        addView(pickRow("双击", GestureConfig.DOUBLE_NAMES, GestureConfig.doubleTapAction, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.doubleTapAction = i;
                apply();
            }
        }));
        addView(Ui.divider(ctx));
        addView(pickRow("长按", GestureConfig.LONG_NAMES, GestureConfig.longPressAction, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.longPressAction = i;
                apply();
            }
        }));
        if (GestureConfig.doubleTapAction == GestureConfig.DOUBLE_LEFT) {
            addView(hint("单击立即生效；两次轻点间隔在「双击间隔」内、位置相近，就按双击处理。"));
        } else {
            addView(hint("双击已是自定义动作：单击会等「双击间隔」"
                    + GestureConfig.DOUBLE_DELAY_NAMES[GestureConfig.doubleDelayIdx]
                    + "过后才生效，避免和双击抢。"));
        }
        addView(segBlock("长按延时", GestureConfig.LONG_DELAY_NAMES, GestureConfig.longDelayIdx, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.longDelayIdx = i;
                apply();
            }
        }));
        addView(segBlock("双击间隔", GestureConfig.DOUBLE_DELAY_NAMES, GestureConfig.doubleDelayIdx, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.doubleDelayIdx = i;
                apply();
            }
        }));
        if (GestureConfig.pointerMode == GestureConfig.POINTER_DIRECT) {
            addView(hint("单指滑动（超过 10dp）= 按住左键拖拽，可拖窗口、框选文字。"));
        } else {
            addView(hint("触控板模式：单指滑动只移动指针；要拖窗口 / 选区，长按选「按住左键拖拽」。"));
        }
        addView(Ui.divider(ctx));
    }

    private void addMultiSection() {
        addView(label("多指手势"));
        addView(pickRow("双指轻点", GestureConfig.TWO_NAMES, GestureConfig.twoFingerAction, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.twoFingerAction = i;
                apply();
            }
        }));
        addView(Ui.divider(ctx));
        addView(pickRow("三指轻点", GestureConfig.THREE_NAMES, GestureConfig.threeFingerAction, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.threeFingerAction = i;
                apply();
            }
        }));
        addView(Ui.divider(ctx));
        addView(segBlock("双指滑动 · 滚动速度", GestureConfig.SCROLL_NAMES, GestureConfig.scrollSpeed, new IntPick() {
            @Override
            public void onPick(int i) {
                GestureConfig.scrollSpeed = i;
                apply();
            }
        }));
        addView(hint("双指在屏幕上滑 = 内容上滚（滚轮向下），左右滑 = 横向滚动。"));
        addView(Ui.divider(ctx));
    }

    private void addFeedbackSection() {
        addView(label("反馈"));
        addView(segBlock("手势识别提示（在桌面顶部显示一行识别结果）", GestureConfig.HUD_NAMES,
                GestureConfig.hud ? 0 : 1, new IntPick() {
                    @Override
                    public void onPick(int i) {
                        GestureConfig.hud = (i == 0);
                        apply();
                    }
                }));
    }

    private void addResetButton() {
        Button b = Ui.pill(ctx, "恢复默认手势", false, accent, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GestureConfig.resetDefaults();
                apply();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        lp.topMargin = dp(10);
        lp.bottomMargin = dp(2);
        b.setLayoutParams(lp);
        addView(b);
    }

    // ---------------- 视觉基元 ----------------

    private TextView label(String s) {
        TextView t = Ui.sectionLabel(ctx, s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(2);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView hint(String s) {
        TextView t = Ui.text(ctx, s, 11.5f, Ui.MUTED, false);
        t.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    /** 一行标题 + 当前值 + › ，点开单选弹窗 */
    private View pickRow(final String title, final String[] names, final int current, final IntPick cb) {
        LinearLayout box = Ui.rowBox(ctx);
        box.setPadding(0, dp(12), 0, dp(12));
        box.addView(Ui.text(ctx, title, 14f, Ui.TEXT, false), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView val = Ui.text(ctx, names[current], 13f, accent, false);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.rightMargin = dp(6);
        box.addView(val, vlp);
        box.addView(Ui.text(ctx, "›", 17f, ARROW, false));
        box.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                LbDialog.builder(ctx, accent).title(title)
                        .singleChoice(names, current, new LbDialog.Result() {
                            @Override
                            public void onResult(int which) {
                                cb.onPick(which);
                            }
                        }).show();
            }
        });
        return box;
    }

    /** 标题在上、分段选择器在下的整块 */
    private View segBlock(String title, String[] labels, int selected, final IntPick cb) {
        LinearLayout box = Ui.column(ctx);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(2);
        blp.bottomMargin = dp(8);
        box.setLayoutParams(blp);

        TextView t = Ui.text(ctx, title, 12.5f, Ui.SUB, false);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(6);
        t.setLayoutParams(tlp);
        box.addView(t);

        LinearLayout seg = Ui.rowBox(ctx);
        seg.setBackground(Ui.roundStroke(ctx, Ui.CARD_SOFT, 14f, Ui.STROKE));
        int p = dp(3);
        seg.setPadding(p, p, p, p);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            boolean on = i == selected;
            TextView chip = Ui.text(ctx, labels[i], 12.5f, on ? 0xFFFFFFFF : Ui.SUB, on);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(4), dp(8), dp(4), dp(8));
            chip.setSingleLine(true);
            chip.setBackground(on
                    ? Ui.roundStroke(ctx, Ui.alpha(accent, 80), 11f, Ui.alpha(accent, 170))
                    : null);
            if (on) {
                chip.setTypeface(Typeface.DEFAULT_BOLD);
            }
            chip.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    cb.onPick(idx);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            seg.addView(chip, lp);
        }
        box.addView(seg, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return box;
    }
}