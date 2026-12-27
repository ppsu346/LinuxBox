package com.linuxbox.app.runtime;

/**
 * 1.34.0：生命周期动作的进度 / 日志回调。
 * 1.35.0（RT-001）：新增 onFinished；并且 RuntimeManager 保证**所有回调都在主线程派发**，
 * 界面层可以直接更新 View，不需要自己再 post 到主线程。
 *
 * 方法都有空实现，调用方只覆写用得到的那个。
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

    /**
     * 1.35.0（RT-001）：操作结束（成功 / 失败 / 被新操作取代）。
     * 无论结果如何都会回调一次；主线程。
     */
    default void onFinished(RuntimeResult result) {
    }

    RuntimeListener NONE = new RuntimeListener() {
    };
}
