package com.deepseek.dshstudio.approval;

import com.deepseek.dshstudio.approval.DshApprovalPreview.Preview;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** 一次来自 dsh 写工具的文件改动审批请求（HTTP 反序列化后的纯数据对象）。 */
public final class DshApprovalRequest {

    public final @NotNull String callId;
    public final @NotNull String toolName;
    public final @NotNull String argsJson;
    public final @NotNull String cwd;
    public final long createdAt;
    public final @Nullable Preview preview;

    private DshApprovalRequest(@NotNull String callId, @NotNull String toolName, @NotNull String argsJson,
                               @NotNull String cwd, long createdAt, @Nullable Preview preview) {
        this.callId = callId;
        this.toolName = toolName;
        this.argsJson = argsJson;
        this.cwd = cwd;
        this.createdAt = createdAt;
        this.preview = preview;
    }

    /** 解析审批 POST 的 JSON body；参数不可解析时 preview 为 null（调用方 fail-closed 拒绝）。 */
    public static @NotNull DshApprovalRequest fromJson(@NotNull String json) {
        DshApprovalPreview.JsonObject obj = DshApprovalPreview.JsonObject.parse(json);
        if (obj == null) {
            return new DshApprovalRequest("", "", "", "", 0L, null);
        }
        String callId = str(obj, "callId");
        String toolName = str(obj, "toolName");
        String argsJson = str(obj, "arguments");
        String cwd = str(obj, "cwd");
        Long createdAt = obj.number("createdAt");
        Preview preview = argsJson.isEmpty() ? null
                : DshApprovalPreview.of(toolName, argsJson, cwd);
        return new DshApprovalRequest(callId, toolName, argsJson, cwd,
                createdAt == null ? 0L : createdAt, preview);
    }

    private static @NotNull String str(@NotNull DshApprovalPreview.JsonObject obj, @NotNull String key) {
        String v = obj.string(key);
        return v == null ? "" : v;
    }
}
