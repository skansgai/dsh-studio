package com.deepseek.dshstudio.runtime;

import org.jetbrains.annotations.NotNull;

/**
 * dsh 运行时的来源选择。
 * <p>
 * 对应设置页「运行时」区块的下拉框，持久化为 {@code runtimeMode} 字符串。
 */
public enum DshRuntimeMode {

    /**
     * 自动（默认）：优先用已下载的（热更新）运行时；首次启动自动下载当前平台包；
     * 下载不到（无网络 / 访问不了 GitHub Release）时回退系统 dsh（npx）。
     * <p>
     * 既保证「装上就能用」，又能在后台热更新到更新的 dsh 后自动用上新版。
     */
    AUTO("auto", "自动（优先已下载运行时）"),

    /** 仅系统 dsh：用 {@code npx --yes @deepseek-ai/dsh@<显式版本>} 启动（见 {@link DshRuntimeManager#SYSTEM_DSH_PACKAGE}）。 */
    SYSTEM("system", "仅系统 dsh（npx）");

    public final String id;
    public final String label;

    DshRuntimeMode(String id, String label) {
        this.id = id;
        this.label = label;
    }

    @NotNull
    public static DshRuntimeMode fromId(String id) {
        if (id != null) {
            for (DshRuntimeMode mode : values()) {
                if (mode.id.equals(id.trim())) {
                    return mode;
                }
            }
        }
        return AUTO;
    }

    @Override
    public String toString() {
        return label;
    }
}
