package com.deepseek.dshstudio.approval;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把 dsh 文件修改工具的调用参数转成 IDE 原生 diff 所需的 before/after 文本（纯逻辑，可无 IDE 环境单测）。
 * <p>
 * 只处理 dsh 0.2.x 真实存在的写工具：{@code write}、{@code edit}、{@code apply_patch}、{@code str_replace_editor}。
 * 解析不出来时返回 {@code null}，由调用方 fail-closed 拒绝，绝不「看不懂就放行」。
 */
public final class DshApprovalPreview {

    public static final String TOOL_WRITE = "write";
    public static final String TOOL_EDIT = "edit";
    public static final String TOOL_APPLY_PATCH = "apply_patch";
    public static final String TOOL_STR_REPLACE_EDITOR = "str_replace_editor";

    public static final List<String> WRITE_TOOLS = List.of(
            TOOL_WRITE, TOOL_EDIT, TOOL_APPLY_PATCH, TOOL_STR_REPLACE_EDITOR);

    /** 一次待审批改动的预览数据。 */
    public static final class Preview {
        /** 相对展示路径（可能为空，表示补丁级预览）。 */
        public final @NotNull String path;
        /** 改动前的文本内容；新建文件为空串。 */
        public final @NotNull String before;
        /** 拟写入的文本内容。 */
        public final @NotNull String after;
        /** 是否允许 IDE 侧「仅应用左侧」（单文件、且可按文本写回）。 */
        public final boolean editable;
        /** 目标绝对路径（仅 editable=true 时非空，用于 IDE 侧部分应用写盘）。 */
        public final @Nullable Path targetFile;
        /** 无法拆成单文件 diff 时的原始补丁文本（用于展示）。 */
        public final @Nullable String patchText;

        Preview(@NotNull String path, @NotNull String before, @NotNull String after,
                boolean editable, @Nullable Path targetFile, @Nullable String patchText) {
            this.path = path;
            this.before = before;
            this.after = after;
            this.editable = editable;
            this.targetFile = targetFile;
            this.patchText = patchText;
        }
    }

    private DshApprovalPreview() {
    }

    public static boolean isWriteTool(@Nullable String toolName) {
        return toolName != null && WRITE_TOOLS.contains(toolName);
    }

    /**
     * 构造审批预览。
     *
     * @param toolName dsh 工具名
     * @param argsJson 工具参数（顶层 JSON 对象）
     * @param cwd      dsh 进程工作目录，用于把相对路径解析为绝对路径
     * @return 预览；解析失败或路径越界时返回 {@code null}（调用方应 deny）
     */
    public static @Nullable Preview of(@Nullable String toolName, @Nullable String argsJson,
                                       @Nullable String cwd) {
        if (toolName == null || argsJson == null) return null;
        JsonObject args = JsonObject.parse(argsJson);
        if (args == null) return null;
        Path base = cwd == null || cwd.isBlank() ? Path.of("").toAbsolutePath() : Path.of(cwd).toAbsolutePath().normalize();

        switch (toolName) {
            case TOOL_WRITE: {
                String raw = args.string("file_path");
                String content = args.string("content");
                if (raw == null || raw.isBlank() || content == null) return null;
                Path target = resolveInside(base, raw);
                if (target == null) return null;
                String before = readText(target);
                if (before == null) return null;
                return new Preview(raw, before, content, true, target, null);
            }
            case TOOL_EDIT: {
                String raw = args.string("file_path");
                String oldText = args.string("old_string");
                String newText = args.string("new_string");
                if (raw == null || raw.isBlank() || oldText == null || oldText.isEmpty() || newText == null) return null;
                Path target = resolveInside(base, raw);
                if (target == null) return null;
                String before = readText(target);
                if (before == null) return null;
                boolean replaceAll = args.bool("replace_all", false);
                String after;
                if (replaceAll) {
                    after = before.replace(oldText, newText);
                } else {
                    int idx = before.indexOf(oldText);
                    if (idx < 0) return null;
                    after = before.substring(0, idx) + newText + before.substring(idx + oldText.length());
                }
                if (before.equals(after)) return null;
                return new Preview(raw, before, after, true, target, null);
            }
            case TOOL_STR_REPLACE_EDITOR: {
                String command = args.string("command");
                String raw = args.string("path");
                if (command == null || raw == null || raw.isBlank()) return null;
                Path target = resolveInside(base, raw);
                if (target == null) return null;
                String before = readText(target);
                if (before == null) return null;
                String after;
                if ("create".equals(command)) {
                    after = args.string("file_text");
                } else if ("str_replace".equals(command)) {
                    String oldText = args.string("old_str");
                    String newText = args.string("new_str");
                    if (oldText == null || oldText.isEmpty() || newText == null) return null;
                    int idx = before.indexOf(oldText);
                    if (idx < 0) return null;
                    after = before.substring(0, idx) + newText + before.substring(idx + oldText.length());
                } else if ("insert".equals(command)) {
                    String text = args.string("new_str");
                    Integer line = args.integer("insert_line");
                    if (text == null || line == null || line < 0) return null;
                    String[] lines = before.split("\n", -1);
                    if (line > lines.length) return null;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < lines.length; i++) {
                        if (i > 0) sb.append('\n');
                        if (i == line) sb.append(text).append('\n');
                        sb.append(lines[i]);
                    }
                    if (line == lines.length) sb.append('\n').append(text);
                    after = sb.toString();
                } else {
                    return null;
                }
                if (after == null || before.equals(after)) return null;
                return new Preview(raw, before, after, true, target, null);
            }
            case TOOL_APPLY_PATCH: {
                String patch = args.string("input");
                if (patch == null || patch.isBlank()) return null;
                PatchFile single = singleFilePatch(patch);
                if (single == null) {
                    // 多文件或非标准补丁：以补丁文本本身作为 diff 右侧展示，不提供部分应用
                    return new Preview("apply_patch", "", patch, false, null, patch);
                }
                Path target = resolveInside(base, single.path);
                if (target == null) return null;
                String before = readText(target);
                if (before == null) return null;
                String after = applyUnifiedHunks(before, single.hunks);
                if (after == null || before.equals(after)) return null;
                return new Preview(single.path, before, after, true, target, null);
            }
            default:
                return null;
        }
    }

    /** 相对路径必须落在 cwd 内；绝对路径也必须在 cwd 内（防止越权写工作区外文件）。 */
    public static @Nullable Path resolveInside(@NotNull Path base, @NotNull String raw) {
        try {
            Path p = Path.of(raw);
            Path resolved = (p.isAbsolute() ? p : base.resolve(p)).normalize();
            if (!resolved.startsWith(base)) return null;
            return resolved;
        } catch (Exception e) {
            return null;
        }
    }

    private static @Nullable String readText(@NotNull Path file) {
        try {
            if (!Files.exists(file)) return "";
            if (!Files.isRegularFile(file)) return null;
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // ── 极简 JSON 顶层字段提取（无第三方依赖，便于纯逻辑单测）──────────────

    /** 只解析顶层对象的字符串 / 数字 / 布尔字段，足以覆盖 dsh 写工具参数。 */
    public static final class JsonObject {
        private final java.util.Map<String, Object> fields = new java.util.HashMap<>();

        public @Nullable String string(@NotNull String key) {
            Object v = fields.get(key);
            return v instanceof String ? (String) v : null;
        }

        public @Nullable Integer integer(@NotNull String key) {
            Long v = number(key);
            return v == null ? null : v.intValue();
        }

        public @Nullable Long number(@NotNull String key) {
            Object v = fields.get(key);
            if (v instanceof Number) return ((Number) v).longValue();
            return null;
        }

        public boolean bool(@NotNull String key, boolean fallback) {
            Object v = fields.get(key);
            return v instanceof Boolean ? (Boolean) v : fallback;
        }

        public static @Nullable JsonObject parse(@NotNull String text) {
            int i = skipWs(text, 0);
            if (i >= text.length() || text.charAt(i) != '{') return null;
            JsonObject out = new JsonObject();
            i = skipWs(text, i + 1);
            if (i < text.length() && text.charAt(i) == '}') return out;
            while (i < text.length()) {
                if (text.charAt(i) != '"') return null;
                StringWriter key = new StringWriter();
                i = readString(text, i, key);
                if (i < 0) return null;
                i = skipWs(text, i);
                if (i >= text.length() || text.charAt(i) != ':') return null;
                i = skipWs(text, i + 1);
                if (i >= text.length()) return null;
                char c = text.charAt(i);
                if (c == '"') {
                    StringWriter val = new StringWriter();
                    i = readString(text, i, val);
                    if (i < 0) return null;
                    out.fields.put(key.toString(), val.toString());
                } else if (c == 't' && text.startsWith("true", i)) {
                    out.fields.put(key.toString(), Boolean.TRUE);
                    i += 4;
                } else if (c == 'f' && text.startsWith("false", i)) {
                    out.fields.put(key.toString(), Boolean.FALSE);
                    i += 5;
                } else if (c == 'n' && text.startsWith("null", i)) {
                    i += 4;
                } else if (c == '-' || (c >= '0' && c <= '9')) {
                    int end = i + 1;
                    while (end < text.length() && (Character.isDigit(text.charAt(end)) || text.charAt(end) == '.')) end++;
                    try {
                        out.fields.put(key.toString(), Long.parseLong(text.substring(i, end)));
                    } catch (NumberFormatException ignored) {
                        out.fields.put(key.toString(), 0L);
                    }
                    i = end;
                } else if (c == '{' || c == '[') {
                    int end = skipNested(text, i);
                    if (end < 0) return null;
                    // 保留嵌套对象的原始 JSON 文本（例如 arguments），供二次解析
                    out.fields.put(key.toString(), text.substring(i, end));
                    i = end;
                } else {
                    return null;
                }
                i = skipWs(text, i);
                if (i < text.length() && text.charAt(i) == ',') {
                    i = skipWs(text, i + 1);
                    continue;
                }
                if (i < text.length() && text.charAt(i) == '}') return out;
                return null;
            }
            return null;
        }

        private static int skipWs(String s, int i) {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            return i;
        }

        /** 跳过一个嵌套的 JSON 对象/数组，返回结束后的下标；失败返回 -1。 */
        private static int skipNested(String s, int i) {
            int depth = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '"') {
                    StringWriter ignored = new StringWriter();
                    i = readString(s, i, ignored);
                    if (i < 0) return -1;
                    continue;
                }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') {
                    depth--;
                    if (depth == 0) return i + 1;
                }
                i++;
            }
            return -1;
        }

        /** 从位置 i（必须是引号）读入 JSON 字符串并返回结束后的下标；失败返回 -1。 */
        private static int readString(String s, int i, StringWriter out) {
            if (i >= s.length() || s.charAt(i) != '"') return -1;
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return i;
                if (c != '\\') {
                    out.write(c);
                    continue;
                }
                if (i >= s.length()) return -1;
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': out.write('"'); break;
                    case '\\': out.write('\\'); break;
                    case '/': out.write('/'); break;
                    case 'n': out.write('\n'); break;
                    case 'r': out.write('\r'); break;
                    case 't': out.write('\t'); break;
                    case 'b': out.write('\b'); break;
                    case 'f': out.write('\f'); break;
                    case 'u': {
                        if (i + 4 > s.length()) return -1;
                        try {
                            out.write((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (NumberFormatException e) {
                            return -1;
                        }
                        i += 4;
                        break;
                    }
                    default:
                        return -1;
                }
            }
            return -1;
        }
    }

    private static final class StringWriter {
        private final StringBuilder sb = new StringBuilder();
        void write(char c) { sb.append(c); }
        @Override public String toString() { return sb.toString(); }
    }

    // ── apply_patch 单文件简化解析 ─────────────────────────────────────────

    private static final class Hunk {
        final int start;
        final List<String> lines = new ArrayList<>();
        Hunk(int start) { this.start = start; }
    }

    private static final class PatchFile {
        final String path;
        final List<Hunk> hunks = new ArrayList<>();
        PatchFile(String path) { this.path = path; }
    }

    /** 仅当补丁只涉及单个 Add/Update File 且无 Move/Delete 时返回可逐处应用的结构。 */
    private static @Nullable PatchFile singleFilePatch(@NotNull String input) {
        String[] lines = input.split("\r?\n", -1);
        String path = null;
        boolean add = false;
        Hunk current = null;
        PatchFile result = null;
        for (String line : lines) {
            if (line.startsWith("*** Begin Patch")) continue;
            if (line.startsWith("*** End Patch")) break;
            if (line.startsWith("*** Add File: ")) {
                if (result != null) return null;
                path = line.substring("*** Add File: ".length()).trim();
                add = true;
                result = new PatchFile(path);
                current = new Hunk(0);
                result.hunks.add(current);
                continue;
            }
            if (line.startsWith("*** Update File: ")) {
                if (result != null) return null;
                path = line.substring("*** Update File: ".length()).trim();
                add = false;
                result = new PatchFile(path);
                continue;
            }
            if (line.startsWith("*** Delete File:") || line.startsWith("*** Move to:")) return null;
            if (line.startsWith("@@")) {
                if (result == null) return null;
                int start = 0;
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("@@ -(\\d+)").matcher(line);
                if (m.find()) {
                    start = Math.max(0, Integer.parseInt(m.group(1)) - 1);
                } else if (line.toLowerCase(Locale.ROOT).contains("end of file") && !result.hunks.isEmpty()) {
                    start = Integer.MAX_VALUE;
                }
                current = new Hunk(start);
                result.hunks.add(current);
                continue;
            }
            if (current == null) {
                if (add && line.startsWith("+")) current = result.hunks.get(0);
                else continue;
            }
            if (add) {
                if (line.startsWith("+")) current.lines.add(line.substring(1));
                else if (!line.isEmpty() && !line.startsWith("***")) return null;
            } else {
                if (line.startsWith(" ")) current.lines.add(line.substring(1));
                else if (line.startsWith("+")) current.lines.add("+" + line.substring(1));
                else if (line.startsWith("-")) current.lines.add("-" + line.substring(1));
            }
        }
        if (result == null || result.path == null || result.path.isEmpty()) return null;
        return result;
    }

    /** 按统一补丁行序列应用单文件 hunk（行首 '+' 新增，'-' 删除，' ' 上下文）。 */
    private static @Nullable String applyUnifiedHunks(@NotNull String before, @NotNull List<Hunk> hunks) {
        List<String> src = new ArrayList<>(List.of(before.split("\n", -1)));
        // 尾部 split 的空串表示文件末尾换行，应用时先剥离，处理完再按原规则拼回
        boolean trailingNewline = !src.isEmpty() && src.get(src.size() - 1).isEmpty();
        if (trailingNewline) src.remove(src.size() - 1);
        if (src.size() == 1 && src.get(0).isEmpty()) src.clear();
        List<String> out = new ArrayList<>();
        int cursor = 0;
        for (Hunk hunk : hunks) {
            int start = Math.min(hunk.start == Integer.MAX_VALUE ? src.size() : hunk.start, src.size());
            while (cursor < start) out.add(src.get(cursor++));
            for (String line : hunk.lines) {
                if (line.startsWith("+")) {
                    out.add(line.substring(1));
                } else if (line.startsWith("-")) {
                    if (cursor >= src.size()) return null;
                    String expected = line.substring(1);
                    if (!src.get(cursor).equals(expected)) return null;
                    cursor++;
                } else {
                    if (cursor >= src.size()) return null;
                    String expected = line.startsWith(" ") ? line.substring(1) : line;
                    if (!src.get(cursor).equals(expected)) return null;
                    out.add(expected);
                    cursor++;
                }
            }
        }
        while (cursor < src.size()) out.add(src.get(cursor++));
        return String.join("\n", out) + (trailingNewline ? "\n" : "");
    }
}
