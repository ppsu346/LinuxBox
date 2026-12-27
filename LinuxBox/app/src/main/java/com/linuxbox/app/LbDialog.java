package com.linuxbox.app;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 自绘弹窗（替代系统 AlertDialog）。
 * 与 App 同一套设计语言：24dp 圆角面板、细描边、渐变主按钮、胶囊次按钮，
 * 且统一了"标题区 + 内容区 + 底部按钮区"的结构与间距，避免各页面弹窗各长一副样。
 */
public class LbDialog extends Dialog {

    public interface Result {
        /** which：单选/多选返回下标；纯确认返回 -1 */
        void onResult(int which);
    }

    private LbDialog(Context c) {
        super(c, android.R.style.Theme_Dialog);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
    }

    public static Builder builder(Context c, int accent) {
        return new Builder(c, accent);
    }

    /** 一行文字 + 一个「知道了」 */
    public static void info(Context c, int accent, String title, String message) {
        builder(c, accent).title(title).message(message).ok("知道了", null).show();
    }

    /** 二次确认 */
    public static void confirm(Context c, int accent, String title, String message,
                               String okText, final Result ok) {
        builder(c, accent).title(title).message(message)
                .cancel("取消")
                .ok(okText, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (ok != null) {
                            ok.onResult(-1);
                        }
                    }
                })
                .show();
    }

    public static class Builder {
        private final Context ctx;
        private final int accent;
        private final LinearLayout panel;
        private final LinearLayout body;
        private final LinearLayout actions;
        private String titleText = "";
        private String messageText = "";
        private String okText = "确定";
        private String cancelText = null;
        private View.OnClickListener okClick;
        private View customContent;
        private String[] items;
        private boolean[] checks;
        private int checkedIndex = -1;
        private boolean multi;
        private Result result;
        private boolean danger;

        Builder(Context c, int accent) {
            this.ctx = c;
            this.accent = accent;
            panel = Ui.column(c);
            panel.setBackground(Ui.roundStroke(c, Ui.CARD, 26f, Ui.STROKE));
            int p = Ui.dp(c, 20);
            panel.setPadding(p, Ui.dp(c, 18), p, Ui.dp(c, 14));
            body = Ui.column(c);
            actions = Ui.rowBox(c);
        }

        public Builder title(String s) {
            titleText = s;
            return this;
        }

        public Builder message(String s) {
            messageText = s;
            return this;
        }

        public Builder content(View v) {
            customContent = v;
            return this;
        }

        /** 单选列表 */
        public Builder singleChoice(String[] names, int checked, Result r) {
            items = names;
            checkedIndex = checked;
            multi = false;
            result = r;
            return this;
        }

        /** 多选列表 */
        public Builder multiChoice(String[] names, boolean[] states, Result r) {
            items = names;
            checks = states;
            multi = true;
            result = r;
            return this;
        }

        public Builder ok(String text, View.OnClickListener l) {
            okText = text;
            okClick = l;
            return this;
        }

        public Builder cancel(String text) {
            cancelText = text;
            return this;
        }

        public Builder danger(boolean d) {
            danger = d;
            return this;
        }

        /** 不要底部「确定」按钮：内容里的选项卡片自己就是动作（1.13.0 精简 / 完整二选一用） */
        public Builder noOk() {
            okText = null;
            return this;
        }

        public LbDialog show() {
            final LbDialog d = new LbDialog(ctx);

            if (titleText != null && titleText.length() > 0) {
                TextView t = Ui.text(ctx, titleText, 19f, Ui.TEXT, true);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = Ui.dp(ctx, 8);
                t.setLayoutParams(lp);
                panel.addView(t);
            }
            if (messageText != null && messageText.length() > 0) {
                TextView m = Ui.text(ctx, messageText, 13.5f, Ui.SUB, false);
                m.setLineSpacing(Ui.dp(ctx, 4), 1f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = Ui.dp(ctx, 12);
                m.setLayoutParams(lp);
                panel.addView(m);
            }
            if (customContent != null) {
                panel.addView(customContent);
            }
            if (items != null) {
                panel.addView(listView(d));
            }

            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.topMargin = Ui.dp(ctx, 10);
            actions.setLayoutParams(alp);
            panel.addView(actions);

            if (cancelText != null) {
                Button b = Ui.chip(ctx, cancelText, accent, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        d.dismiss();
                    }
                });
                actions.addView(b);
            }
            if (okText != null) {
                Button ok = Ui.chip(ctx, okText, accent, true, null);
                if (cancelText == null) {
                    ok.setLayoutParams(new LinearLayout.LayoutParams(0, Ui.dp(ctx, 46), 1f));
                }
                if (danger) {
                    GradientDrawable g = new GradientDrawable();
                    g.setColor(Ui.alpha(Ui.DANGER, 52));
                    g.setCornerRadius(Ui.dp(ctx, 22));
                    g.setStroke(Ui.dp(ctx, 1), Ui.alpha(Ui.DANGER, 150));
                    ok.setBackground(g);
                    ok.setTextColor(Ui.DANGER);
                }
                ok.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        d.dismiss();
                        if (okClick != null) {
                            okClick.onClick(v);
                        }
                    }
                });
                actions.addView(ok);
            }

            d.setContentView(panel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.62f;
                int width = ctx.getResources().getDisplayMetrics().widthPixels;
                lp.width = Math.min(width - Ui.dp(ctx, 64), Ui.dp(ctx, 560));
                lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                lp.gravity = Gravity.CENTER;
                w.setAttributes(lp);
            }
            d.show();
            return d;
        }

        private View listView(final LbDialog d) {
            ScrollView sv = new ScrollView(ctx);
            int maxH = (int) (ctx.getResources().getDisplayMetrics().heightPixels * 0.52f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxH, Ui.dp(ctx, 460)));
            sv.setLayoutParams(slp);
            sv.setVerticalScrollBarEnabled(false);

            LinearLayout box = Ui.column(ctx);
            sv.addView(box);

            for (int i = 0; i < items.length; i++) {
                final int idx = i;
                LinearLayout row = Ui.rowBox(ctx);
                row.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 13), Ui.dp(ctx, 12), Ui.dp(ctx, 13));
                boolean on = multi ? (checks != null && idx < checks.length && checks[idx]) : (idx == checkedIndex);
                GradientDrawable bg = Ui.round(ctx, on ? Ui.alpha(accent, 26) : 0x0AFFFFFF, 14f);
                if (on) {
                    bg.setStroke(Ui.dp(ctx, 1), Ui.alpha(accent, 110));
                }
                row.setBackground(bg);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = Ui.dp(ctx, 6);
                row.setLayoutParams(rlp);

                TextView t = Ui.text(ctx, items[idx], 13.5f, on ? Ui.TEXT : 0xFFB9C3D0, on);
                row.addView(t, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                if (on) {
                    row.addView(Ui.text(ctx, multi ? "✓" : "●", 13f, accent, true));
                }
                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (multi) {
                            if (checks != null && idx < checks.length) {
                                checks[idx] = !checks[idx];
                            }
                            v.setBackground(Ui.round(ctx, (checks != null && checks[idx])
                                    ? Ui.alpha(accent, 26) : 0x0AFFFFFF, 14f));
                            if (result != null) {
                                result.onResult(idx);
                            }
                        } else {
                            checkedIndex = idx;
                            d.dismiss();
                            if (result != null) {
                                result.onResult(idx);
                            }
                        }
                    }
                });
                box.addView(row);
            }
            return sv;
        }
    }
}
