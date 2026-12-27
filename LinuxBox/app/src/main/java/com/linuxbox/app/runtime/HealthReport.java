package com.linuxbox.app.runtime;

import java.util.ArrayList;
import java.util.List;

/** 一次健康检查的完整结果（LG-006） */
public final class HealthReport {

    public final List<HealthItem> items = new ArrayList<>();
    public final String flavorId;
    public final String sessionId;
    public final long timeMs;
    /** 1.35.0（RT-004）：Runtime / Display / Desktop 三层实测结论 */
    public RuntimeLayers layers = RuntimeLayers.unknown();

    public HealthReport(String flavorId, String sessionId) {
        this.flavorId = flavorId;
        this.sessionId = sessionId == null ? "-" : sessionId;
        this.timeMs = System.currentTimeMillis();
    }

    public HealthReport add(String id, String title, String severity, String detail) {
        items.add(new HealthItem(id, title, severity, detail));
        return this;
    }

    public int failCount() {
        int n = 0;
        for (HealthItem i : items) {
            if (HealthItem.FAIL.equals(i.severity)) {
                n++;
            }
        }
        return n;
    }

    public int warnCount() {
        int n = 0;
        for (HealthItem i : items) {
            if (HealthItem.WARN.equals(i.severity)) {
                n++;
            }
        }
        return n;
    }

    public boolean healthy() {
        return failCount() == 0;
    }

    /** 汇总成一段可读文本（既写 logs/health.txt，也供诊断包导出） */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("掌上Linux 健康检查 · ").append(flavorId)
                .append(" · session=").append(sessionId)
                .append(" · ").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.US).format(new java.util.Date(timeMs)))
                .append('\n');
        sb.append("结论：").append(healthy() ? (warnCount() == 0 ? "正常" : "可用（有告警）") : "异常")
                .append("（失败 ").append(failCount()).append(" 项，告警 ").append(warnCount()).append(" 项）")
                .append(" 分层：").append(layers.summary()).append('\n');
        sb.append("--- 三层状态（RT-004）---\n").append(layers.toText()).append('\n');
        sb.append("--- 检查明细 ---\n");
        for (HealthItem i : items) {
            sb.append(i.line()).append('\n');
        }
        return sb.toString();
    }

    public String summary() {
        return (healthy() ? (warnCount() == 0 ? "正常" : "可用（" + warnCount() + " 项告警）")
                : "异常（" + failCount() + " 项失败）");
    }
}
