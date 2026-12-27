package com.linuxbox.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class TerminalActivity extends Activity {

    private TextView out;
    private ScrollView scroll;
    private EditText input;
    private Button runBtn;
    private TextView indicator;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        if (!Config.isInstalled(this)) {
            append("尚未安装 Linux，请返回主界面完成安装。\n");
            return;
        }
        append("Ubuntu 已就绪。每条命令在独立进程中执行（需要连续操作请用 `cd /x && cmd`）。\n");
        exec("cat /etc/os-release | head -2; echo; uname -m; df -h / | tail -1", false);
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1117"));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBackgroundColor(Color.parseColor("#161B22"));
        top.setPadding(dp(12), dp(8), dp(8), dp(8));

        indicator = new TextView(this);
        indicator.setText("root@linuxbox");
        indicator.setTextColor(Color.parseColor("#7EE787"));
        indicator.setTypeface(Typeface.MONOSPACE);
        indicator.setTextSize(13f);
        top.addView(indicator, new LinearLayout.LayoutParams(0, -2, 1f));

        Button clear = new Button(this);
        clear.setText("清屏");
        clear.setAllCaps(false);
        clear.setTextSize(12f);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                out.setText("");
            }
        });
        top.addView(clear, new LinearLayout.LayoutParams(-2, dp(36)));
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        out = new TextView(this);
        out.setTextSize(12f);
        out.setTypeface(Typeface.MONOSPACE);
        out.setTextColor(Color.parseColor("#C9D1D9"));
        out.setPadding(dp(10), dp(8), dp(10), dp(8));
        out.setTextIsSelectable(true);

        scroll = new ScrollView(this);
        scroll.addView(out, new ViewGroup.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        HorizontalScrollView quickBar = new HorizontalScrollView(this);
        quickBar.setBackgroundColor(Color.parseColor("#161B22"));
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setPadding(dp(6), dp(6), dp(6), dp(6));
        quickRow.addView(quick("系统信息", "uname -a; cat /etc/os-release | head -3; df -h /"));
        quickRow.addView(quick("apt 更新", "apt-get update"));
        quickRow.addView(quick("装常用工具", "apt-get install -y vim git curl wget python3 python3-pip htop unzip nano tree"));
        quickRow.addView(quick("启动桌面", "bash /root/start-desktop.sh"));
        quickBar.addView(quickRow);
        root.addView(quickBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setBackgroundColor(Color.parseColor("#161B22"));
        bottom.setPadding(dp(8), dp(6), dp(8), dp(6));
        bottom.setGravity(Gravity.CENTER_VERTICAL);

        input = new EditText(this);
        input.setHint("输入 Linux 命令，例如 apt update");
        input.setHintTextColor(Color.parseColor("#586069"));
        input.setTextColor(Color.parseColor("#E6EDF3"));
        input.setTextSize(13f);
        input.setTypeface(Typeface.MONOSPACE);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submit();
                    return true;
                }
                return false;
            }
        });
        bottom.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));

        runBtn = new Button(this);
        runBtn.setText("执行");
        runBtn.setAllCaps(false);
        runBtn.setTextSize(13f);
        runBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                submit();
            }
        });
        bottom.addView(runBtn, new LinearLayout.LayoutParams(-2, dp(40)));
        root.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
    }

    private Button quick(String label, final String cmd) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (running) {
                    Toast.makeText(TerminalActivity.this, "上一条命令还在运行", Toast.LENGTH_SHORT).show();
                    return;
                }
                exec(cmd, true);
            }
        });
        return b;
    }

    private void submit() {
        String cmd = input.getText().toString().trim();
        if (cmd.length() == 0) {
            return;
        }
        if (running) {
            Toast.makeText(this, "上一条命令还在运行", Toast.LENGTH_SHORT).show();
            return;
        }
        input.setText("");
        exec(cmd, true);
    }

    private void exec(final String cmd, boolean echo) {
        if (running) {
            return;
        }
        running = true;
        runBtn.setEnabled(false);
        runBtn.setAlpha(0.5f);
        indicator.setText("root@linuxbox · 运行中");
        if (echo) {
            append("root@linuxbox:~$ " + cmd + "\n");
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ProotShell.run(TerminalActivity.this, cmd, new ProotShell.LineListener() {
                        @Override
                        public void onLine(String line) {
                            append(line + "\n");
                        }
                    });
                } catch (final Exception e) {
                    append("[错误] " + (e.getMessage() == null ? e.toString() : e.getMessage()) + "\n");
                } finally {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            running = false;
                            runBtn.setEnabled(true);
                            runBtn.setAlpha(1f);
                            indicator.setText("root@linuxbox");
                        }
                    });
                }
            }
        }, "linuxbox-cmd").start();
    }

    private void append(final String s) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                CharSequence cur = out.getText();
                String text = (cur == null ? "" : cur.toString()) + s;
                if (text.length() > 120000) {
                    text = text.substring(text.length() - 80000);
                }
                out.setText(text);
                scroll.post(new Runnable() {
                    @Override
                    public void run() {
                        scroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }
}
