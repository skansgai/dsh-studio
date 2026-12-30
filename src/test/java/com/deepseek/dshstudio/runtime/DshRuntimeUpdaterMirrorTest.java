package com.deepseek.dshstudio.runtime;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 国内外双通道与 Node 兼容性判断的回归测试。 */
public class DshRuntimeUpdaterMirrorTest {

    @Test
    public void mirrorUrlsKeepsOfficialFirstAndOnlyRewritesGithubReleases() {
        String official = "https://github.com/skansgai/dsh-studio/releases/download/runtime-0.3.0-rc.1/dsh-runtime-win32-x64.zip";
        List<String> urls = DshRuntimeUpdater.mirrorUrls(official);
        assertEquals(4, urls.size());
        assertEquals(official, urls.get(0));
        assertTrue(urls.get(1).startsWith("https://gh-proxy.com/" + official));
        assertTrue(urls.get(2).startsWith("https://cdn.gh-proxy.com/" + official));
        assertTrue(urls.get(3).startsWith("https://ghproxy.net/" + official));

        String cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/123";
        assertEquals(List.of(cdn), DshRuntimeUpdater.mirrorUrls(cdn));
    }

    @Test
    public void nodeSatisfiesHandlesEnginesNodeRanges() {
        assertTrue(DshRuntimeUpdater.nodeSatisfies(null, "22.23.4"));
        assertTrue(DshRuntimeUpdater.nodeSatisfies(">=24.9.0", "24.9.0"));
        assertFalse(DshRuntimeUpdater.nodeSatisfies(">=24.9.0", "22.23.4"));
        assertTrue(DshRuntimeUpdater.nodeSatisfies("^24.22.3 || >=26.13.1", "24.22.3"));
        assertFalse(DshRuntimeUpdater.nodeSatisfies("^24.22.3 || >=26.13.1", "22.23.4"));
        assertTrue(DshRuntimeUpdater.nodeSatisfies("^24.22.3 || >=26.13.1", "26.13.1"));
        assertFalse(DshRuntimeUpdater.nodeSatisfies("^24.22.3 || >=26.13.1", "25.0.0"));
    }

    @Test
    public void systemDshPrefixPinsExplicitVersion() {
        assertEquals(List.of("npx", "--yes", "@deepseek-ai/dsh@0.2.1-rc.5"),
                DshRuntimeManager.systemDshPrefix());
    }

    @Test
    public void selectSystemDshVersionRespectsNodeAndSkipsAlphaAndDriftedOldVersions() {
        String packument = "{\"versions\":{"
                + "\"0.1.2-rc.1\":{},"
                + "\"0.2.1-rc.5\":{},"
                + "\"0.2.2-rc.5\":{\"engines\":{\"node\":\">=24.9.0\"}},"
                + "\"0.3.0-rc.5\":{\"engines\":{\"node\":\"^24.22.3 || >=26.13.1\"}},"
                + "\"0.4.0-rc.2\":{\"engines\":{\"node\":\"^24.22.3 || >=26.13.1\"}},"
                + "\"0.4.1-alpha.1\":{\"engines\":{\"node\":\"^24.22.3 || >=26.13.1\"}}"
                + "}}";
        assertEquals("0.2.1-rc.5", DshRuntimeUpdater.selectSystemDshVersion(packument, "22.23.4"));
        assertEquals("0.4.0-rc.2", DshRuntimeUpdater.selectSystemDshVersion(packument, "24.22.3"));
        assertEquals("0.4.0-rc.2", DshRuntimeUpdater.selectSystemDshVersion(packument, "26.13.1"));
        assertNull(DshRuntimeUpdater.selectSystemDshVersion("not-json", "22.23.4"));
    }
}
