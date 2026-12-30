package com.deepseek.dshstudio.ui;

import com.deepseek.dshstudio.util.DshUtil;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class DshUiPluginTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void packageJsonDeclaresClientEntry() {
        String pkg = DshUiPluginBridge.packageJson();
        assertTrue(pkg.contains("\"name\": \"dsh-studio-ui\""));
        assertTrue(pkg.contains("\"./client\": \"./client.js\""));
        assertTrue(pkg.contains("\"platform\": \"web\""));
        assertTrue(pkg.contains("\"main\": \"index.js\""));
        // 与探针实测一致的模块类型与入口字段
        assertTrue(pkg.contains("\"type\": \"module\""));
        assertTrue(pkg.contains("\"dsh\""));
    }

    @Test
    public void patchYamlPointsAtHostEntryAndEscapesQuotes() {
        String yaml = DshUiPluginBridge.patchYaml("C:/it's/ui-plugin/index.js");
        assertTrue(yaml.startsWith("- insert:\n"));
        assertTrue(yaml.contains("- id: dsh-studio-ui-row"));
        assertTrue(yaml.contains("name: 'C:/it''s/ui-plugin/index.js'"));
    }

    @Test
    public void clientScriptIsLazyModuleAndRegistersOfficialSlots() {
        String js = DshUiPluginBridge.clientScript();
        // lazy-CJS 工厂格式（client-modules 的加载契约）
        assertTrue(js.contains("window.__ModuleLoader__.load({id:`dsh-studio-ui`,factory:require=>{"));
        assertTrue(js.contains("return module.exports;"));
        assertTrue(js.contains("exports.apply=apply;"));
        // 两个官方插槽
        assertTrue(js.contains("'shell.overlay'"));
        assertTrue(js.contains("'settings.general.item'"));
        assertTrue(js.contains("ctx.slots.inject"));
        assertTrue(js.contains("ctx.slots.register"));
        // 与 Java 端约定的通道
        assertTrue(js.contains("DSHSTUDIO_SYNC:"));
        assertTrue(js.contains("__dshStudioSeed"));
        assertTrue(js.contains("dshstudio-seed"));
        assertTrue(js.contains("data-dshstudio"));
        // 不再有旧方案的 DOM 轮询 / 弹窗探测
        assertFalse(js.contains("MutationObserver"));
        assertFalse(js.contains("findSettingsDialog"));
        assertFalse(js.contains("setInterval"));
    }

    @Test
    public void clientScriptPassesNodeSyntaxCheck() throws Exception {
        String node = DshUtil.resolveNodeExecutable();
        Assume.assumeTrue("node not available", node != null && !node.isBlank());
        Path file = temp.newFile("client.js").toPath();
        // 必须由 node 自己写盘：本机 DLP 会把 Java 写出的 .js 透明加密，node 读到的是密文
        String inline = "const fs=require('fs');let s='';process.stdin.on('data',d=>s+=d);"
                + "process.stdin.on('end',()=>fs.writeFileSync(process.argv[1],s,'utf8'));";
        Process w = new ProcessBuilder(node, "-e", inline, file.toString())
                .redirectErrorStream(true).start();
        try (var os = w.getOutputStream()) {
            os.write(DshUiPluginBridge.clientScript().getBytes(StandardCharsets.UTF_8));
        }
        String wOut = new String(w.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("node write should pass: " + wOut, 0, w.waitFor());
        Process p = new ProcessBuilder(node, "--check", file.toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("node --check should pass: " + out, 0, p.waitFor());
    }

    @Test
    public void hostScriptPassesNodeSyntaxCheck() throws Exception {
        String node = DshUtil.resolveNodeExecutable();
        Assume.assumeTrue("node not available", node != null && !node.isBlank());
        Path file = temp.newFile("index.mjs").toPath();
        Files.writeString(file, DshUiPluginBridge.hostScript(), StandardCharsets.UTF_8);
        Process p = new ProcessBuilder(node, "--check", file.toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("node --check should pass: " + out, 0, p.waitFor());
    }

    @Test
    public void ensurePluginWritesReadableFilesViaNode() throws Exception {
        String node = DshUtil.resolveNodeExecutable();
        Assume.assumeTrue("node not available", node != null && !node.isBlank());
        Path patch = DshUiPluginBridge.ensurePlugin();
        assertTrue(Files.isRegularFile(patch));
        Path dir = patch.getParent();
        for (String f : new String[]{"package.json", "index.js", "client.js"}) {
            assertTrue(f + " should exist", Files.isRegularFile(dir.resolve(f)));
        }
        // node 读回来必须是明文（Java 写出的 .js/.json 会被 DLP 加密）
        String check = "const fs=require('fs');const d=process.argv[1];"
                + "const p=JSON.parse(fs.readFileSync(d+'/package.json','utf8'));"
                + "const c=fs.readFileSync(d+'/client.js','utf8');"
                + "console.log(JSON.stringify({name:p.name,platform:p.dsh&&p.dsh.client&&p.dsh.client.platform,"
                + "loader:c.includes('__ModuleLoader__'),len:c.length}));";
        Process p = new ProcessBuilder(node, "-e", check, dir.toString())
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals("node readback failed: " + out, 0, p.waitFor());
        assertTrue(out, out.contains("\"name\":\"dsh-studio-ui\""));
        assertTrue(out, out.contains("\"platform\":\"web\""));
        assertTrue(out, out.contains("\"loader\":true"));
        String yml = Files.readString(patch, StandardCharsets.UTF_8);
        assertTrue(yml.contains(dir.resolve("index.js").toString().replace('\\', '/')));
    }

    @Test
    public void patchCanBeAppendedAlongsideApprovalPatch() {
        List<String> base = List.of("node", "bin.js", "web", "--host", "127.0.0.1", "--no-open");
        List<String> withApproval = com.deepseek.dshstudio.approval.DshIdeApprovalBridge
                .withApprovalPatch(base, "C:/tmp/jetbrains-approval.cordis.yml");
        List<String> withBoth = com.deepseek.dshstudio.approval.DshIdeApprovalBridge
                .withApprovalPatch(withApproval, "C:/tmp/dsh-studio-ui.cordis.yml");
        assertEquals(List.of("node", "bin.js", "--profile", "web",
                        "--patch", "C:/tmp/dsh-studio-ui.cordis.yml",
                        "--patch", "C:/tmp/jetbrains-approval.cordis.yml",
                        "--host", "127.0.0.1", "--no-open"),
                withBoth);
    }
}
