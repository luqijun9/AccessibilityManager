package com.accessibilitymanager;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UpdateCheckerTest {

    private static final String SAMPLE_API_JSON = "{\n"
            + "  \"tag_name\": \"v18.8.0\",\n"
            + "  \"html_url\": \"https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0\",\n"
            + "  \"author\": { \"login\": \"bot\", \"html_url\": \"https://github.com/bot\" },\n"
            + "  \"body\": \"### 更新日志\\n• 修复代理下检查更新 403 问题\\n• 优化网络降级\",\n"
            + "  \"assets\": [\n"
            + "    { \"name\": \"notes.txt\", \"browser_download_url\": \"https://github.com/luqijun9/AccessibilityManager/releases/download/v18.8.0/notes.txt\" },\n"
            + "    { \"name\": \"v18.8.0.apk\", \"browser_download_url\": \"https://github.com/luqijun9/AccessibilityManager/releases/download/v18.8.0/v18.8.0.apk\" }\n"
            + "  ]\n"
            + "}";

    private static final String SAMPLE_ATOM_XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<feed xmlns=\"http://www.w3.org/2005/Atom\">\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/1229567097/v18.8.0</id>\n"
            + "    <link rel=\"alternate\" type=\"text/html\" href=\"https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0\"/>\n"
            + "    <title>v18.8.0</title>\n"
            + "    <content type=\"html\">&lt;h3&gt;📝 更新日志&lt;/h3&gt; &lt;p&gt;• 修复代理限流&lt;br&gt; • 增加降级通道&lt;/p&gt;</content>\n"
            + "  </entry>\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/1229567097/v18.7.7</id>\n"
            + "    <link rel=\"alternate\" type=\"text/html\" href=\"https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.7.7\"/>\n"
            + "    <title>v18.7.7</title>\n"
            + "    <content type=\"html\">&lt;p&gt;旧版本&lt;/p&gt;</content>\n"
            + "  </entry>\n"
            + "</feed>";

    private static final String SAMPLE_EXPANDED_ASSETS_HTML = "<ul>\n"
            + "  <li><a href=\"/luqijun9/AccessibilityManager/releases/download/v18.8.0/checksum.txt\">checksum.txt</a></li>\n"
            + "  <li><a href=\"/luqijun9/AccessibilityManager/releases/download/v18.8.0/v18.8.0.apk\" rel=\"nofollow\">v18.8.0.apk</a></li>\n"
            + "</ul>";

    @Test
    public void apiSuccess_prefersApkAndProxyWhenReachable() {
        List<String> requestedUrls = new ArrayList<>();
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            requestedUrls.add(method + " " + url);
            assertNotNull(headers.get("User-Agent"));
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_API_JSON, null);
            }
            if ("HEAD".equals(method) && url.startsWith(UpdateChecker.PROXY_DOWNLOAD_PREFIX)) {
                return new UpdateChecker.HttpResponse(200, "", null);
            }
            throw new AssertionError("Unexpected request: " + method + " " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertTrue(result.updateAvailable);
        assertNull(result.errorMessage);
        assertEquals("v18.8.0", result.versionName);
        assertEquals(
                "https://gh-proxy.com/https://github.com/luqijun9/AccessibilityManager/releases/download/v18.8.0/v18.8.0.apk",
                result.downloadUrl);
        assertTrue(result.releaseNotes.contains("修复代理下检查更新 403 问题"));
        assertEquals(2, requestedUrls.size());
    }

    @Test
    public void apiSuccess_alreadyLatest_skipsProxyProbe() {
        List<String> requestedUrls = new ArrayList<>();
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            requestedUrls.add(method + " " + url);
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_API_JSON, null);
            }
            throw new AssertionError("Should not probe download URL when already latest: " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.8.0", fetcher, 0L);

        assertFalse(result.updateAvailable);
        assertNull(result.errorMessage);
        assertEquals(1, requestedUrls.size());
    }

    @Test
    public void api403RateLimit_fallsBackToWebChannelAndSucceeds() {
        List<String> requestedUrls = new ArrayList<>();
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            requestedUrls.add(method + " " + url);
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(
                        403,
                        "{\"message\":\"API rate limit exceeded for 52.198.33.12.\"}",
                        null);
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASE_LATEST_WEB_URL)) {
                assertFalse("releases/latest 应关闭自动重定向以便读取 Location", follow);
                return new UpdateChecker.HttpResponse(
                        302,
                        "",
                        "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASES_ATOM_URL)) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_ATOM_XML, null);
            }
            if (url.equals(UpdateChecker.GITHUB_EXPANDED_ASSETS_URL_PREFIX + "v18.8.0")) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_EXPANDED_ASSETS_HTML, null);
            }
            if ("HEAD".equals(method) && url.startsWith(UpdateChecker.PROXY_DOWNLOAD_PREFIX)) {
                return new UpdateChecker.HttpResponse(503, "", null);
            }
            throw new AssertionError("Unexpected request: " + method + " " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertTrue(result.updateAvailable);
        assertNull(result.errorMessage);
        assertEquals("v18.8.0", result.versionName);
        // gh-proxy 返回 503 时自动降级 GitHub 原始直链
        assertEquals(
                "https://github.com/luqijun9/AccessibilityManager/releases/download/v18.8.0/v18.8.0.apk",
                result.downloadUrl);
        assertEquals("📝 更新日志\n• 修复代理限流\n• 增加降级通道", result.releaseNotes);
        assertEquals(5, requestedUrls.size());
    }

    @Test
    public void api403RateLimit_webFallbackAlreadyLatest_skipsExpandedAssetsAndProxy() {
        List<String> requestedUrls = new ArrayList<>();
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            requestedUrls.add(method + " " + url);
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(403, "{\"message\":\"API rate limit exceeded\"}", null);
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASE_LATEST_WEB_URL)) {
                return new UpdateChecker.HttpResponse(
                        302, "", "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASES_ATOM_URL)) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_ATOM_XML, null);
            }
            throw new AssertionError("Should not request assets or proxy when no update: " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.8.0", fetcher, 0L);

        assertFalse(result.updateAvailable);
        assertNull(result.errorMessage);
        assertEquals(3, requestedUrls.size());
    }

    @Test
    public void apiIoException_fallsBackToWebAndRetriesTransient502() {
        final int[] latestAttempts = {0};
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                throw new IOException("timeout");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASE_LATEST_WEB_URL)) {
                latestAttempts[0]++;
                if (latestAttempts[0] == 1) {
                    return new UpdateChecker.HttpResponse(502, "", null);
                }
                return new UpdateChecker.HttpResponse(
                        302, "", "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASES_ATOM_URL)) {
                throw new IOException("atom unavailable");
            }
            if (url.equals(UpdateChecker.GITHUB_EXPANDED_ASSETS_URL_PREFIX + "v18.8.0")) {
                return new UpdateChecker.HttpResponse(404, "", null);
            }
            throw new AssertionError("Unexpected request: " + method + " " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertEquals(2, latestAttempts[0]);
        assertTrue(result.updateAvailable);
        assertEquals("v18.8.0", result.versionName);
        assertEquals("", result.releaseNotes);
        // expanded_assets 失败时兜底跳转到 Release 网页，不拼 gh-proxy 前缀
        assertEquals(
                "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0",
                result.downloadUrl);
    }

    @Test
    public void webFallback_jumpRepoDirectiveWithStarVariationSelector_cleanedCleanly() {
        String atomWithStar = "<feed><entry>"
                + "<link rel=\"alternate\" href=\"https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0\"/>"
                + "<content type=\"html\">&lt;p&gt;优化体验⭐️&lt;/p&gt;</content>"
                + "</entry></feed>";

        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(403, "rate limit exceeded", null);
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASE_LATEST_WEB_URL)) {
                return new UpdateChecker.HttpResponse(
                        302, "", "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.8.0");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASES_ATOM_URL)) {
                return new UpdateChecker.HttpResponse(200, atomWithStar, null);
            }
            throw new AssertionError("Jump repo directive should not request assets/proxy: " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertTrue(result.updateAvailable);
        assertEquals("https://github.com/luqijun9/AccessibilityManager", result.downloadUrl);
        assertEquals("优化体验", result.releaseNotes);
        assertFalse(result.releaseNotes.contains("\uFE0F"));
    }

    @Test
    public void webFallback_latestRedirectFails_atomStillProvidesTag() {
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(403, "rate limit", null);
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASE_LATEST_WEB_URL)) {
                throw new IOException("reset by peer");
            }
            if (url.equals(UpdateChecker.GITHUB_RELEASES_ATOM_URL)) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_ATOM_XML, null);
            }
            if (url.equals(UpdateChecker.GITHUB_EXPANDED_ASSETS_URL_PREFIX + "v18.8.0")) {
                return new UpdateChecker.HttpResponse(200, SAMPLE_EXPANDED_ASSETS_HTML, null);
            }
            if ("HEAD".equals(method)) {
                return new UpdateChecker.HttpResponse(200, "", null);
            }
            throw new AssertionError("Unexpected request: " + url);
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertTrue(result.updateAvailable);
        assertEquals("v18.8.0", result.versionName);
    }

    @Test
    public void bothChannelsFail_returnsClearCombinedError() {
        UpdateChecker.HttpFetcher fetcher = (method, url, headers, ct, rt, follow) -> {
            if (url.equals(UpdateChecker.GITHUB_RELEASE_API_URL)) {
                return new UpdateChecker.HttpResponse(403, "{\"message\":\"API rate limit exceeded\"}", null);
            }
            throw new IOException("Connection refused");
        };

        UpdateChecker.UpdateCheckResult result = UpdateChecker.executeCheck("18.7.7", fetcher, 0L);

        assertFalse(result.updateAvailable);
        assertNotNull(result.errorMessage);
        assertTrue(result.errorMessage.contains("403"));
        assertTrue(result.errorMessage.contains("Connection refused"));
    }

    @Test
    public void helperParsers_handleEdgeCases() {
        assertEquals("v18.7.7", UpdateChecker.parseTagFromRedirectLocation(
                "https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.7.7?foo=1#bar"));
        assertEquals("v1.0+build1", UpdateChecker.parseTagFromRedirectLocation(
                "/luqijun9/AccessibilityManager/releases/tag/v1.0%2Bbuild1"));
        assertNull(UpdateChecker.parseTagFromRedirectLocation("https://github.com/luqijun9/AccessibilityManager/releases"));

        assertEquals(0, UpdateChecker.compareVersions("v18.7.7", "18.7.7"));
        assertTrue(UpdateChecker.compareVersions("v18.7.8", "18.7.7") > 0);
        assertTrue(UpdateChecker.compareVersions("v18.7", "18.7.1") < 0);
        assertEquals(0, UpdateChecker.compareVersions("", "0.0"));
        assertEquals(0, UpdateChecker.compareVersions(".1", "0.1"));

        assertEquals("A & B <C> \"D\" 'E' 😀",
                UpdateChecker.decodeXmlEntities("A &amp; B &lt;C&gt; &quot;D&quot; &#39;E&#39; &#x1F600;"));
    }
}
