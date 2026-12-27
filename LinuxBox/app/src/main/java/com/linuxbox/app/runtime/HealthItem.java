package com.linuxbox.app.runtime;

/** 健康检查的单项结果 */
public final class HealthItem {

    public static final String OK = "ok";
    public static final String WARN = "warn";
    public static final String FAIL = "fail";

    public final String id;
    public final String title;
    public final String severity;
    public final String detail;

    public HealthItem(String id, String title, String severity, String detail) {
        this.id = id;
        this.title = title;
        this.severity = severity;
        this.detail = detail == null ? "" : detail;
    }

    public boolean ok() {
        return OK.equals(severity);
    }

    public String line() {
        String mark = OK.equals(severity) ? "✓" : (WARN.equals(severity) ? "!" : "✗");
        return mark + " " + title + "：" + detail;
    }
}
