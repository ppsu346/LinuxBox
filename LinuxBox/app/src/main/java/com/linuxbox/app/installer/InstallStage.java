package com.linuxbox.app.installer;

/**
 * 1.34.0（P2 / IN-001）：安装阶段枚举。
 *
 * 安装不再只是一个布尔（成功/失败），每个阶段都会写进 {@link InstallJournal}，
 * 这样安装被系统回收、断电、内存不足打断后，下次能准确知道停在哪一步。
 */
public enum InstallStage {

    PREPARE("prepare", "准备"),
    DOWNLOAD("download", "下载镜像"),
    EXTRACT("extract", "解压镜像"),
    CONFIGURE("configure", "配置系统"),
    VERIFY("verify", "自检"),
    DONE("done", "完成"),
    FAILED("failed", "失败");

    /** 写入日志/状态文件的英文标识 */
    public final String id;
    /** 界面/日志里的中文名 */
    public final String label;

    InstallStage(String id, String label) {
        this.id = id;
        this.label = label;
    }

    /** 是不是「已经结束」的阶段（完成或失败） */
    public boolean finished() {
        return this == DONE || this == FAILED;
    }

    public static InstallStage byId(String id) {
        for (InstallStage s : values()) {
            if (s.id.equals(id)) {
                return s;
            }
        }
        return null;
    }

    /** 1.35.0（INS-002）：按 id 取中文名，未知 id 原样返回 */
    public static String labelOf(String id) {
        InstallStage s = byId(id);
        return s == null ? (id == null ? "-" : id) : s.label;
    }
}
