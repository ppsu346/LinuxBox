package com.linuxbox.app.runtime;

/**
 * 1.34.0：生命周期动作的进度 / 日志回调。
 *
 * 三个方法都有空实现，调用方只覆写用得到的那个。
 */
public interface RuntimeListener {

    /** 结构化日志行（App 侧统一日志与界面日志共用） */
    default void onLog(String line) {
    }

    /** 百分比进度（0~100）与状态文案 */
    default void onProgress(int percent, String status) {
    }

    /** 启动等待期间按秒回调（重建卡片走秒用） */
    default void onTick(int seconds) {
    }

    RuntimeListener NONE = new RuntimeListener() {
    };
}
