package com.deepseek.dshstudio.approval;

import com.deepseek.dshstudio.approval.DshApprovalPreview.Preview;
import com.deepseek.dshstudio.util.DshUtil;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class DshApprovalTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void jsonObjectHandlesEscapesAndUnicode() {
        DshApprovalPreview.JsonObject obj = DshApprovalPreview.JsonObject.parse(
                "{\"file_path\":\"a/b.txt\",\"content\":\"中文\\n\\\"hi\\\"\\\\x\\u4e2d\","
                        + "\"replace_all\":true,\"insert_line\":3,\"createdAt\":1767040000000}");
        assertNotNull(obj);
        assertEquals("a/b.txt", obj.string("file_path"));
        assertEquals("中文\n\"hi\"\\x中", obj.string("content"));
        assertTrue(obj.bool("replace_all", false));
        assertEquals(Integer.valueOf(3), obj.integer("insert_line"));
        assertEquals(Long.valueOf(1767040000000L), obj.number("createdAt"));
    }

    @Test
    public void resolveInsideRejectsEscapes() {
        Path base = Path.of(temp.getRoot().getAbsolutePath(), "proj").toAbsolutePath().normalize();
        assertEquals(base.resolve("a.txt"), DshApprovalPreview.resolveInside(base, "a.txt"));
        assertNull(DshApprovalPreview.resolveInside(base, "../outside.txt"));
        assertNull(DshApprovalPreview.resolveInside(base, base.getParent().resolve("outside.txt").toString()));
    }

    @Test
    public void writePreviewReadsCurrentFileContent() throws Exception {
        Path base = temp.newFolder("proj").toPath().toAbsolutePath().normalize();
        Path target = base.resolve("a.txt");
        Files.writeString(target, "old\n", StandardCharsets.UTF_8);

        Preview p = DshApprovalPreview.of("write",
                "{\"file_path\":\"a.txt\",\"content\":\"new\\n\"}", base.toString());
        assertNotNull(p);
        assertEquals("a.txt", p.path);
        assertEquals("old\n", p.before);
        assertEquals("new\n", p.after);
        assertTrue(p.editable);
        assertEquals(target, p.targetFile);
    }

    @Test
    public void writePreviewAllowsCreatingNewFile() {
        Path base = temp.getRoot().toPath().toAbsolutePath().normalize();
        Preview p = DshApprovalPreview.of("write",
                "{\"file_path\":\"new.txt\",\"content\":\"hello\"}", base.toString());
        assertNotNull(p);
        assertEquals("", p.before);
        assertEquals("hello", p.after);
    }

    @Test
    public void editPreviewAppliesSingleAndReplaceAll() throws Exception {
        Path base = temp.newFolder("proj").toPath().toAbsolutePath().normalize();
        Files.writeString(base.resolve("a.txt"), "a-b-a\n", StandardCharsets.UTF_8);

        Preview single = DshApprovalPreview.of("edit",
                "{\"file_path\":\"a.txt\",\"old_string\":\"a\",\"new_string\":\"X\"}", base.toString());
        assertNotNull(single);
        assertEquals("X-b-a\n", single.after);

        Preview all = DshApprovalPreview.of("edit",
                "{\"file_path\":\"a.txt\",\"old_string\":\"a\",\"new_string\":\"X\",\"replace_all\":true}",
                base.toString());
        assertNotNull(all);
        assertEquals("X-b-X\n", all.after);

        assertNull(DshApprovalPreview.of("edit",
                "{\"file_path\":\"a.txt\",\"old_string\":\"MISSING\",\"new_string\":\"X\"}", base.toString()));
    }

    @Test
    public void strReplaceEditorPreviewHandlesCreate() {
        Path base = temp.getRoot().toPath().toAbsolutePath().normalize();
        Preview p = DshApprovalPreview.of("str_replace_editor",
                "{\"command\":\"create\",\"path\":\"c.txt\",\"file_text\":\"abc\"}", base.toString());
        assertNotNull(p);
        assertEquals("abc", p.after);
    }

    @Test
    public void applyPatchSingleFileAndMultiFile() throws Exception {
        Path base = temp.newFolder("proj").toPath().toAbsolutePath().normalize();
        Files.writeString(base.resolve("a.txt"), "one\ntwo\n", StandardCharsets.UTF_8);
        String patch = "*** Begin Patch\n*** Update File: a.txt\n@@\n one\n-two\n+TWO\n*** End Patch";
        Preview p = DshApprovalPreview.of("apply_patch",
                DshApprovalPreview.JsonObject.parse("{}") == null ? null
                        : "{\"input\":" + jsonEscape(patch) + "}", base.toString());
        assertNotNull(p);
        assertEquals("a.txt", p.path);
        assertEquals("one\ntwo\n", p.before);
        assertEquals("one\nTWO\n", p.after);
        assertTrue(p.editable);

        String multi = "*** Begin Patch\n*** Add File: a.txt\n+x\n*** Add File: b.txt\n+y\n*** End Patch";
        Preview p2 = DshApprovalPreview.of("apply_patch", "{\"input\":" + jsonEscape(multi) + "}", base.toString());
        assertNotNull(p2);
        assertFalse(p2.editable);
        assertEquals(multi, p2.patchText);
    }

    @Test
    public void unknownOrMalformedArgumentsFailClosed() {
        assertNull(DshApprovalPreview.of("bash", "{\"command\":\"echo hi\"}", temp.getRoot().getAbsolutePath()));
        assertNull(DshApprovalPreview.of("write", "{bad json", temp.getRoot().getAbsolutePath()));
        assertNull(DshApprovalPreview.of("write",
                "{\"file_path\":\"../escape.txt\",\"content\":\"x\"}", temp.getRoot().getAbsolutePath()));
        assertFalse(DshApprovalPreview.isWriteTool("read"));
        assertTrue(DshApprovalPreview.isWriteTool("apply_patch"));
    }

    @Test
    public void approvalRequestParsesAndKeepsPreview() {
        DshApprovalRequest req = DshApprovalRequest.fromJson(
                "{\"callId\":\"c1\",\"toolName\":\"write\",\"arguments\":{\"file_path\":\"x.txt\",\"content\":\"v\"},"
                        + "\"cwd\":" + jsonEscape(temp.getRoot().getAbsolutePath()) + ",\"createdAt\":1767040000000}");
        assertEquals("c1", req.callId);
        assertEquals("write", req.toolName);
        assertNotNull(req.preview);
        assertEquals("v", req.preview.after);
    }

    @Test
    public void responseJsonIsValid() {
        assertEquals("{\"decision\":\"allow\",\"reason\":\"\"}", DshIdeApprovalServer.responseJson("allow", ""));
        assertEquals("{\"decision\":\"deny\",\"reason\":\"line1\\nline2\"}",
                DshIdeApprovalServer.responseJson("deny", "line1\nline2"));
    }

    @Test
    public void bridgeScriptPassesNodeSyntaxCheck() throws Exception {
        String node = DshUtil.resolveNodeExecutable();
        Assume.assumeTrue("node not available", node != null && !node.isBlank());
        Path file = temp.newFile("jetbrains-approval.mjs").toPath();
        Files.writeString(file, DshIdeApprovalBridge.pluginScript(), StandardCharsets.UTF_8);
        Process p = new ProcessBuilder(node, "--check", file.toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("node --check should pass: " + out, 0, p.waitFor());
    }

    @Test
    public void patchYamlEscapesSingleQuotes() {
        String yaml = DshIdeApprovalBridge.patchYaml("C:/it's/a/plugin.mjs");
        assertTrue(yaml.contains("name: 'C:/it''s/a/plugin.mjs'"));
        assertTrue(yaml.startsWith("- insert:\n"));
    }

    @Test
    public void withApprovalPatchPlacesLauncherOptionBeforeWeb() {
        String patch = "C:/tmp/bridge.cordis.yml";
        assertEquals(java.util.List.of("node", "bin.js", "--profile", "web", "--patch", patch,
                        "--host", "127.0.0.1", "--port", "3080", "--no-open"),
                DshIdeApprovalBridge.withApprovalPatch(
                        java.util.List.of("node", "bin.js", "web", "--host", "127.0.0.1", "--port", "3080", "--no-open"),
                        patch));
        assertEquals(java.util.List.of("npx", "--yes", "@deepseek-ai/dsh@0.2.1-rc.5",
                        "--profile", "web", "--patch", patch,
                        "--host", "127.0.0.1", "--port", "3080", "--no-open"),
                DshIdeApprovalBridge.withApprovalPatch(
                        java.util.List.of("npx", "--yes", "@deepseek-ai/dsh@0.2.1-rc.5",
                                "web", "--host", "127.0.0.1", "--port", "3080", "--no-open"),
                        patch));
        // 已有 --profile 时只插 --patch
        assertEquals(java.util.List.of("node", "bin.js", "--profile", "web", "--patch", patch, "--no-open"),
                DshIdeApprovalBridge.withApprovalPatch(
                        java.util.List.of("node", "bin.js", "--profile", "web", "--no-open"), patch));
    }

    private static String jsonEscape(String raw) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
}
