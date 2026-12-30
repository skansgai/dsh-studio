package com.deepseek.dshstudio.diagnostics;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 诊断报告脱敏与内容完整性的回归测试。 */
public class DshDiagnosticReportTest {

    @Test
    public void redactMasksQueryJsonAndKeyValueTokens() {
        String raw = "GET http://127.0.0.1:3080/?token=AbC_123.xY-z\n"
                + "{\"serverAuthToken\":\"secret-json-value\"}\n"
                + "launchToken=plain-kv-secret\n"
                + "serverAuthToken: spaced-kv-secret\n";
        String redacted = DshDiagnosticReport.redact(raw);
        assertTrue(redacted.contains("?token=<REDACTED>"));
        assertTrue(redacted.contains("\"serverAuthToken\":\"<REDACTED>\""));
        assertTrue(redacted.contains("launchToken=<REDACTED>"));
        assertTrue(redacted.contains("serverAuthToken: <REDACTED>"));
        assertFalse(redacted.contains("AbC_123.xY-z"));
        assertFalse(redacted.contains("secret-json-value"));
        assertFalse(redacted.contains("plain-kv-secret"));
        assertFalse(redacted.contains("spaced-kv-secret"));
    }

    @Test
    public void redactMasksLiteralSecretsWithoutTokenPrefix() {
        String raw = "[dsh] 浏览器鉴权已就绪：9f8e7d6c5b4a3210（ab 是普通词）";
        String redacted = DshDiagnosticReport.redact(raw, List.of("9f8e7d6c5b4a3210", "ab"));
        assertTrue(redacted.contains("<REDACTED>"));
        assertFalse(redacted.contains("9f8e7d6c5b4a3210"));
        // 过短的 secret 不替换，避免误伤普通文本
        assertTrue(redacted.contains("ab"));
    }

    @Test
    public void renderIncludesKeySectionsAndNeverLeaksToken() {
        DshDiagnosticReport.Context ctx = new DshDiagnosticReport.Context();
        ctx.generatedAt = "2026-12-30 12:00:00";
        ctx.ideName = "Android Studio 2025.3.4";
        ctx.ideVersion = "253.28294 / API 253";
        ctx.pluginVersion = "0.3.7";
        ctx.os = "Windows 11 (amd64)";
        ctx.javaVersion = "21.0.5";
        ctx.nodeStatus = "Node.js 22.23.4（满足要求）";
        ctx.runtimeMode = "AUTO";
        ctx.runtimeLocation = "TEMP";
        ctx.runtimeEffective = "已下载运行时 · dsh 0.2.1-rc.5";
        ctx.dshHome = "C:/Temp/dshstudio-runtime/.dsh";
        ctx.runtimeNodeReadable = "是（node 可读）";
        ctx.installedHotVersions = "0.2.1-rc.5";
        ctx.serverUrlEffective = "http://127.0.0.1:3080";
        ctx.expectedPort = "3080";
        ctx.allocatedPort = "3080";
        ctx.portOwnerPids = "[14052]";
        ctx.recentLog = "$ dsh web --port 3080\nOpen http://127.0.0.1:3080/?token=TOP_SECRET_LOG_TOKEN\n";
        ctx.secrets.add("TOP_SECRET_PLUGIN_TOKEN");

        String report = DshDiagnosticReport.render(ctx);
        assertTrue(report.contains("Android Studio 2025.3.4"));
        assertTrue(report.contains("0.3.7"));
        assertTrue(report.contains("Node.js 22.23.4"));
        assertTrue(report.contains("C:/Temp/dshstudio-runtime/.dsh"));
        assertTrue(report.contains("已下载运行时 · dsh 0.2.1-rc.5"));
        assertTrue(report.contains("[14052]"));
        assertTrue(report.contains("?token=<REDACTED>"));
        assertFalse(report.contains("TOP_SECRET_LOG_TOKEN"));
        assertFalse(report.contains("TOP_SECRET_PLUGIN_TOKEN"));
    }
}
