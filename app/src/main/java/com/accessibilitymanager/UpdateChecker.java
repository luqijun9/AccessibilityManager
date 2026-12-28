package com.accessibilitymanager;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UpdateChecker {

    private static final String TAG = "UpdateChecker";
    private static final String REPO_OWNER_AND_NAME = "luqijun9/AccessibilityManager";
    private static final String REPO_URL = "https://github.com/" + REPO_OWNER_AND_NAME;
    static final String GITHUB_RELEASE_API_URL =
            "https://api.github.com/repos/" + REPO_OWNER_AND_NAME + "/releases/latest";
    static final String GITHUB_RELEASE_LATEST_WEB_URL = REPO_URL + "/releases/latest";
    static final String GITHUB_RELEASES_ATOM_URL = REPO_URL + "/releases.atom";
    static final String GITHUB_EXPANDED_ASSETS_URL_PREFIX = REPO_URL + "/releases/expanded_assets/";
    static final String GITHUB_RELEASE_TAG_URL_PREFIX = REPO_URL + "/releases/tag/";
    static final String PROXY_DOWNLOAD_PREFIX = "https://gh-proxy.com/";

    /**
     * 显式应用 User-Agent。
     * 1. 解决的场景：GitHub REST API 与部分代理网关要求携带明确 User-Agent，避免因缺失或空 UA 被拒绝。
     * 2. 判断边界：仅用于本项目更新检查的 GET/HEAD 请求，不含任何隐私或设备标识。
     * 3. 兜底策略：下载镜像探测同样携带兼容浏览器标识，若被拒则自动降级 GitHub 直连。
     */
    private static final String APP_USER_AGENT = "AccessibilityManager-Android";
    private static final String PROXY_PROBE_USER_AGENT = "Mozilla/5.0";

    /**
     * 更新检查请求超时（8 秒）与下载代理 HEAD 探测超时（5 秒）。
     * 1. 解决的场景：双通道降级时若主通道在弱网/异常代理下卡死过久，会导致用户感知无响应。
     * 2. 判断边界：单次主通道或降级通道请求均受 8 秒连接/读取超时约束，总等待可控。
     * 3. 兜底策略：主通道超时后自动切换 GitHub Web 降级通道；代理探测超时后自动降级 GitHub 直连。
     */
    private static final int CHECK_CONNECT_TIMEOUT_MS = 8000;
    private static final int CHECK_READ_TIMEOUT_MS = 8000;
    private static final int PROXY_PROBE_TIMEOUT_MS = 5000;

    /**
     * 代理节点瞬时 5xx 网关抖动的重试次数与退避间隔。
     * 1. 解决的场景：实测在共享代理（如 Clash/FlClash HTTP 代理）环境下，代理节点偶发返回瞬时
     *    502 Bad Gateway / 503 / 504，紧接着下一次连接即可正常建立。
     * 2. 判断边界：仅对幂等的 GET 请求且响应码属于 502/503/504 时触发，最多额外重试 1 次。
     * 3. 兜底策略：重试仍失败时向上抛出结果，由外层通道降级或错误回调接管，不无限循环。
     */
    private static final int TRANSIENT_5XX_MAX_RETRIES = 1;
    private static final long TRANSIENT_5XX_RETRY_DELAY_MS = 300L;

    private static final Pattern ATOM_ENTRY_PATTERN =
            Pattern.compile("(?s)<entry\\b[^>]*>(.*?)</entry>");
    private static final Pattern ATOM_LINK_HREF_PATTERN =
            Pattern.compile("<link\\b[^>]*\\bhref\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern ATOM_ID_PATTERN =
            Pattern.compile("(?s)<id\\b[^>]*>(.*?)</id>");
    private static final Pattern ATOM_TITLE_PATTERN =
            Pattern.compile("(?s)<title\\b[^>]*>(.*?)</title>");
    private static final Pattern ATOM_CONTENT_PATTERN =
            Pattern.compile("(?s)<content\\b[^>]*>(.*?)</content>");
    private static final Pattern EXPANDED_ASSET_HREF_PATTERN =
            Pattern.compile("href\\s*=\\s*\"([^\"]*releases/download/[^\"]+)\"");
    private static final Pattern NUMERIC_ENTITY_HEX_PATTERN =
            Pattern.compile("&#[xX]([0-9a-fA-F]+);");
    private static final Pattern NUMERIC_ENTITY_DEC_PATTERN =
            Pattern.compile("&#([0-9]+);");

    private static final AtomicBoolean isChecking = new AtomicBoolean(false);

    public interface UpdateListener {
        void onUpdateAvailable(String versionName, String downloadUrl, String releaseNotes);
        void onNoUpdate();
        void onError(String errorMessage);
    }

    /**
     * 网络请求抽象层（package-private，供单测注入本地桩响应，生产环境走标准 HttpURLConnection）。
     */
    interface HttpFetcher {
        HttpResponse request(String method, String url, Map<String, String> headers,
                             int connectTimeoutMs, int readTimeoutMs, boolean followRedirects)
                throws IOException;
    }

    static final class HttpResponse {
        final int code;
        final String body;
        final String location;

        HttpResponse(int code, String body, String location) {
            this.code = code;
            this.body = body != null ? body : "";
            this.location = location;
        }
    }

    static final class ReleaseInfo {
        final String tagName;
        final String rawReleaseNotes;
        final String rawDownloadUrl;
        final String htmlUrl;

        ReleaseInfo(String tagName, String rawReleaseNotes, String rawDownloadUrl, String htmlUrl) {
            this.tagName = tagName;
            this.rawReleaseNotes = rawReleaseNotes != null ? rawReleaseNotes : "";
            this.rawDownloadUrl = rawDownloadUrl;
            this.htmlUrl = htmlUrl;
        }
    }

    static final class UpdateCheckResult {
        final boolean updateAvailable;
        final String versionName;
        final String downloadUrl;
        final String releaseNotes;
        final String errorMessage;

        private UpdateCheckResult(boolean updateAvailable, String versionName,
                                  String downloadUrl, String releaseNotes, String errorMessage) {
            this.updateAvailable = updateAvailable;
            this.versionName = versionName;
            this.downloadUrl = downloadUrl;
            this.releaseNotes = releaseNotes;
            this.errorMessage = errorMessage;
        }

        static UpdateCheckResult available(String versionName, String downloadUrl, String releaseNotes) {
            return new UpdateCheckResult(true, versionName, downloadUrl, releaseNotes, null);
        }

        static UpdateCheckResult noUpdate() {
            return new UpdateCheckResult(false, null, null, null, null);
        }

        static UpdateCheckResult error(String errorMessage) {
            return new UpdateCheckResult(false, null, null, null, errorMessage);
        }
    }

    private static final HttpFetcher DEFAULT_FETCHER = new HttpFetcher() {
        @Override
        public HttpResponse request(String method, String urlStr, Map<String, String> headers,
                                    int connectTimeoutMs, int readTimeoutMs, boolean followRedirects)
                throws IOException {
            HttpURLConnection connection = null;
            try {
                URL url = new URL(urlStr);
                connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(connectTimeoutMs);
                connection.setReadTimeout(readTimeoutMs);
                connection.setInstanceFollowRedirects(followRedirects);
                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        connection.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }

                int code = connection.getResponseCode();
                String location = connection.getHeaderField("Location");
                String body = "";
                if (!"HEAD".equalsIgnoreCase(method)) {
                    InputStream stream = (code >= 200 && code < 400)
                            ? connection.getInputStream()
                            : connection.getErrorStream();
                    if (stream != null) {
                        body = readStreamUtf8(stream);
                    }
                }
                return new HttpResponse(code, body, location);
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    };

    public static void checkForUpdate(final Context context, final UpdateListener listener) {
        if (context == null || listener == null) {
            return;
        }
        // 使用原子 CAS 防止用户连点或自动检查与手动检查并发重入；
        // 真正结束或异常退出时由 postResult 保证复位，避免永久卡在 checking 状态。
        if (!isChecking.compareAndSet(false, true)) {
            return;
        }

        final Context appContext = context.getApplicationContext();
        final String currentVersion;
        try {
            PackageInfo packageInfo = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            currentVersion = packageInfo.versionName != null ? packageInfo.versionName : "0";
        } catch (final Exception e) {
            postResult(UpdateCheckResult.error(e.getMessage()), listener);
            return;
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                UpdateCheckResult result;
                try {
                    result = executeCheck(currentVersion, DEFAULT_FETCHER, TRANSIENT_5XX_RETRY_DELAY_MS);
                } catch (Throwable t) {
                    String msg = t.getMessage();
                    result = UpdateCheckResult.error(
                            (msg != null && !msg.isEmpty()) ? msg : t.getClass().getSimpleName());
                }
                postResult(result, listener);
            }
        }, "UpdateChecker").start();
    }

    private static void postResult(final UpdateCheckResult result, final UpdateListener listener) {
        Handler mainHandler = new Handler(Looper.getMainLooper());
        boolean posted = mainHandler.post(new Runnable() {
            @Override
            public void run() {
                isChecking.set(false);
                if (result.errorMessage != null) {
                    listener.onError(result.errorMessage);
                } else if (result.updateAvailable) {
                    listener.onUpdateAvailable(
                            result.versionName, result.downloadUrl, result.releaseNotes);
                } else {
                    listener.onNoUpdate();
                }
            }
        });
        // 极端情况下若主线程 Looper 已退出导致 post 失败，立即复位标志位避免死锁。
        if (!posted) {
            isChecking.set(false);
        }
    }

    /**
     * 执行完整的双通道更新检查流程（纯逻辑编排，便于单测验证所有降级分支）。
     *
     * 1. 解决的真实场景：
     *    - 用户开启共享代理/VPN（如 Clash/FlClash 公共机场节点）时，未认证访问
     *      `api.github.com` 共享出口 IP 的 60 次/小时配额极易耗尽，直接返回 HTTP 403
     *      `rate limit exceeded`，导致单通道检查更新必然失败。
     *    - 代理节点偶发瞬时 502/503/504 网关错误导致单次请求中断。
     * 2. 前置假设与判断边界：
     *    - 优先尝试 GitHub REST API（一次请求即可获得 tag、Markdown 更新说明和 APK 链接）；
     *    - 一旦主通道返回非 200（特别是 403/429/5xx）或网络/解析异常，自动降级到不受
     *      API 限流的 GitHub Web 通道（`releases/latest` 302 Location + `releases.atom`）；
     *    - 先比对版本号，确认存在新版本后再解析 `expanded_assets` 与探测 `gh-proxy.com`，
     *      避免已是最新版时发起多余网络请求。
     * 3. 兜底补偿策略：
     *    - 若 Web 通道拿到了版本号但 `releases.atom` 失败，仍继续按空更新说明完成提示；
     *    - 若 `expanded_assets` 未能提取到 APK 直链，降级返回 Release 网页链接；
     *    - 若 `gh-proxy.com` 探测不通，降级返回 GitHub 原始直链；
     *    - 仅当主通道与降级通道均无法获取最新版本号时才回调失败，并附带清晰原因。
     */
    static UpdateCheckResult executeCheck(String currentVersion, HttpFetcher fetcher, long retryDelayMs) {
        String apiFailureReason = null;
        ReleaseInfo releaseInfo = null;

        // ── 通道 1：GitHub REST API（主通道） ──
        try {
            Map<String, String> apiHeaders = new LinkedHashMap<>();
            apiHeaders.put("Accept", "application/vnd.github.v3+json");
            apiHeaders.put("User-Agent", APP_USER_AGENT);
            HttpResponse apiResp = requestWithTransientRetry(
                    fetcher, "GET", GITHUB_RELEASE_API_URL, apiHeaders,
                    CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS, true, retryDelayMs);
            if (apiResp.code == HttpURLConnection.HTTP_OK) {
                releaseInfo = parseReleaseFromApiJson(apiResp.body);
                if (releaseInfo == null || isBlank(releaseInfo.tagName)) {
                    apiFailureReason = "API 响应缺少 tag_name";
                    releaseInfo = null;
                }
            } else {
                apiFailureReason = buildApiErrorSummary(apiResp.code, apiResp.body);
            }
        } catch (Exception e) {
            apiFailureReason = describeException(e);
        }

        // ── 通道 2：GitHub Web 降级通道（不受 api.github.com 60次/小时匿名限流影响） ──
        if (releaseInfo == null) {
            logWarn("GitHub API 通道不可用（" + apiFailureReason + "），降级至 GitHub Web 通道");
            try {
                releaseInfo = fetchReleaseViaWebFallback(fetcher, retryDelayMs);
            } catch (Exception webEx) {
                String webReason = describeException(webEx);
                logWarn("GitHub Web 降级通道也失败: " + webReason);
                return UpdateCheckResult.error(buildCombinedFailureMessage(apiFailureReason, webReason));
            }
        }

        if (releaseInfo == null || isBlank(releaseInfo.tagName)) {
            return UpdateCheckResult.error(
                    apiFailureReason != null ? apiFailureReason : "无法解析最新版本号");
        }

        // 先比对版本号：当前已是最新版时直接结束，避免多余的 expanded_assets 与 gh-proxy HEAD 请求。
        if (compareVersions(releaseInfo.tagName, currentVersion) <= 0) {
            return UpdateCheckResult.noUpdate();
        }

        // 处理云端跳转指令（与原有策略保持一致，同时兼容带变体选择符的 ⭐️）
        String rawNotes = releaseInfo.rawReleaseNotes;
        String finalDownloadUrl;
        String finalNotes;
        if (hasJumpRepoDirective(rawNotes)) {
            finalDownloadUrl = REPO_URL;
            finalNotes = stripJumpRepoDirectives(rawNotes);
        } else {
            finalNotes = rawNotes;
            String rawDownloadUrl = releaseInfo.rawDownloadUrl;
            if (isBlank(rawDownloadUrl)) {
                rawDownloadUrl = fetchApkUrlFromExpandedAssets(fetcher, releaseInfo.tagName, retryDelayMs);
            }
            if (isBlank(rawDownloadUrl)) {
                // 无法获取 APK 直链时兜底跳转到对应版本的 Release 页面，不拼 gh-proxy 前缀
                finalDownloadUrl = !isBlank(releaseInfo.htmlUrl)
                        ? releaseInfo.htmlUrl
                        : GITHUB_RELEASE_TAG_URL_PREFIX + encodePathSegment(releaseInfo.tagName);
            } else {
                String proxyDownloadUrl = PROXY_DOWNLOAD_PREFIX + rawDownloadUrl;
                finalDownloadUrl = testDownloadUrl(fetcher, proxyDownloadUrl, rawDownloadUrl);
            }
        }

        logInfo("最终下载URL: " + finalDownloadUrl);
        return UpdateCheckResult.available(releaseInfo.tagName, finalDownloadUrl, finalNotes);
    }

    /**
     * 通过 GitHub Web 通道获取最新版本与更新说明：
     * 1. 请求 `releases/latest`（关闭自动重定向）从 `302 Location` 快速提取最新 tag；
     * 2. 请求 `releases.atom` 提取该 tag 对应的发布说明（若第 1 步未拿到 tag 也可从 atom 兜底提取）。
     */
    static ReleaseInfo fetchReleaseViaWebFallback(HttpFetcher fetcher, long retryDelayMs)
            throws IOException {
        Map<String, String> webHeaders = new LinkedHashMap<>();
        webHeaders.put("User-Agent", APP_USER_AGENT);

        String latestTag = null;
        String latestProbeError = null;
        try {
            HttpResponse redirectResp = requestWithTransientRetry(
                    fetcher, "GET", GITHUB_RELEASE_LATEST_WEB_URL, webHeaders,
                    CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS, false, retryDelayMs);
            if (redirectResp.code >= 300 && redirectResp.code < 400) {
                latestTag = parseTagFromRedirectLocation(redirectResp.location);
            }
            if (isBlank(latestTag) && redirectResp.code != HttpURLConnection.HTTP_OK) {
                latestProbeError = "releases/latest HTTP " + redirectResp.code;
            }
        } catch (IOException e) {
            latestProbeError = describeException(e);
        }

        ReleaseInfo atomInfo = null;
        String atomError = null;
        try {
            HttpResponse atomResp = requestWithTransientRetry(
                    fetcher, "GET", GITHUB_RELEASES_ATOM_URL, webHeaders,
                    CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS, true, retryDelayMs);
            if (atomResp.code == HttpURLConnection.HTTP_OK) {
                atomInfo = parseAtomFeedForTag(atomResp.body, latestTag);
            } else {
                atomError = "releases.atom HTTP " + atomResp.code;
            }
        } catch (IOException e) {
            atomError = describeException(e);
        }

        String resolvedTag = !isBlank(latestTag)
                ? latestTag
                : (atomInfo != null ? atomInfo.tagName : null);
        if (isBlank(resolvedTag)) {
            String detail = !isBlank(latestProbeError) ? latestProbeError : atomError;
            throw new IOException(detail != null ? detail : "Web 通道未返回有效版本标签");
        }

        String notes = (atomInfo != null) ? atomInfo.rawReleaseNotes : "";
        String htmlUrl = GITHUB_RELEASE_TAG_URL_PREFIX + encodePathSegment(resolvedTag);
        return new ReleaseInfo(resolvedTag, notes, null, htmlUrl);
    }

    /**
     * 仅在 Web 降级通道且确认有新版本时按需拉取 `expanded_assets/<tag>` 页面提取 APK 直链。
     * 失败时返回 null，由外层降级跳转到 Release 网页，不中断更新提示。
     */
    private static String fetchApkUrlFromExpandedAssets(HttpFetcher fetcher, String tagName,
                                                        long retryDelayMs) {
        String url = GITHUB_EXPANDED_ASSETS_URL_PREFIX + encodePathSegment(tagName);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", APP_USER_AGENT);
        try {
            HttpResponse resp = requestWithTransientRetry(
                    fetcher, "GET", url, headers,
                    CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS, true, retryDelayMs);
            if (resp.code == HttpURLConnection.HTTP_OK) {
                return parseApkUrlFromExpandedAssetsHtml(resp.body);
            }
            logWarn("expanded_assets 返回异常状态码 " + resp.code + "，降级跳转 Release 页面");
        } catch (Exception e) {
            logWarn("expanded_assets 获取失败: " + describeException(e) + "，降级跳转 Release 页面");
        }
        return null;
    }

    /**
     * 对幂等 GET 请求提供 1 次瞬时 5xx（502/503/504）轻量重试，应对代理节点瞬时网关抖动。
     */
    static HttpResponse requestWithTransientRetry(HttpFetcher fetcher, String method, String url,
                                                  Map<String, String> headers,
                                                  int connectTimeoutMs, int readTimeoutMs,
                                                  boolean followRedirects, long retryDelayMs)
            throws IOException {
        int attempt = 0;
        while (true) {
            HttpResponse resp = fetcher.request(
                    method, url, headers, connectTimeoutMs, readTimeoutMs, followRedirects);
            boolean isTransientGatewayError =
                    resp.code == 502 || resp.code == 503 || resp.code == 504;
            if (!isTransientGatewayError || attempt >= TRANSIENT_5XX_MAX_RETRIES) {
                return resp;
            }
            attempt++;
            logWarn("请求返回瞬时网关错误 HTTP " + resp.code + "，重试第 " + attempt + " 次: " + url);
            if (retryDelayMs > 0) {
                try {
                    Thread.sleep(retryDelayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return resp;
                }
            }
        }
    }

    /**
     * 测试下载URL连通性：先试镜像代理，不通则降级直连。
     */
    static String testDownloadUrl(HttpFetcher fetcher, String proxyUrl, String directUrl) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", PROXY_PROBE_USER_AGENT);
        try {
            HttpResponse resp = fetcher.request(
                    "HEAD", proxyUrl, headers,
                    PROXY_PROBE_TIMEOUT_MS, PROXY_PROBE_TIMEOUT_MS, true);
            if (resp.code >= 200 && resp.code < 400) {
                logInfo("代理下载可用, HTTP " + resp.code);
                return proxyUrl;
            }
            logWarn("代理返回异常状态码 " + resp.code + "，降级直连");
        } catch (Exception e) {
            logWarn("代理连接失败: " + describeException(e) + "，降级直连");
        }
        return directUrl;
    }

    /**
     * 从 GitHub REST API `/releases/latest` JSON 响应中提取版本、更新说明与 APK 下载地址。
     * 采用纯 Java JSON 解析器，避免 Android `org.json` 在 JVM 单元测试中被 stub 导致行为不一致。
     */
    @SuppressWarnings("unchecked")
    static ReleaseInfo parseReleaseFromApiJson(String jsonBody) {
        if (isBlank(jsonBody)) {
            return null;
        }
        Object parsed;
        try {
            parsed = new MiniJsonParser(jsonBody).parseValue();
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!(parsed instanceof Map)) {
            return null;
        }
        Map<String, Object> root = (Map<String, Object>) parsed;
        String tagName = asString(root.get("tag_name"));
        if (isBlank(tagName)) {
            return null;
        }
        String body = asString(root.get("body"));
        String htmlUrl = asString(root.get("html_url"));
        if (isBlank(htmlUrl)) {
            htmlUrl = GITHUB_RELEASE_TAG_URL_PREFIX + encodePathSegment(tagName);
        }

        String bestDownloadUrl = null;
        Object assetsObj = root.get("assets");
        if (assetsObj instanceof List) {
            List<?> assets = (List<?>) assetsObj;
            String firstUrl = null;
            for (Object item : assets) {
                if (!(item instanceof Map)) {
                    continue;
                }
                String url = asString(((Map<String, Object>) item).get("browser_download_url"));
                if (isBlank(url)) {
                    continue;
                }
                if (firstUrl == null) {
                    firstUrl = url;
                }
                if (url.toLowerCase(Locale.US).endsWith(".apk")) {
                    bestDownloadUrl = url;
                    break;
                }
            }
            if (bestDownloadUrl == null) {
                bestDownloadUrl = firstUrl;
            }
        }
        return new ReleaseInfo(tagName.trim(), body != null ? body : "", bestDownloadUrl, htmlUrl);
    }

    /**
     * 从 `releases/latest` 的 302 `Location` 响应头中提取版本 tag。
     * 示例：`https://github.com/luqijun9/AccessibilityManager/releases/tag/v18.7.7` -> `v18.7.7`
     */
    static String parseTagFromRedirectLocation(String location) {
        if (isBlank(location)) {
            return null;
        }
        String marker = "/releases/tag/";
        int idx = location.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        String tail = location.substring(idx + marker.length());
        int queryIdx = tail.indexOf('?');
        if (queryIdx >= 0) {
            tail = tail.substring(0, queryIdx);
        }
        int hashIdx = tail.indexOf('#');
        if (hashIdx >= 0) {
            tail = tail.substring(0, hashIdx);
        }
        int slashIdx = tail.indexOf('/');
        if (slashIdx >= 0) {
            tail = tail.substring(0, slashIdx);
        }
        tail = tail.trim();
        if (tail.isEmpty()) {
            return null;
        }
        try {
            return URLDecoder.decode(tail, "UTF-8").trim();
        } catch (Exception e) {
            return tail;
        }
    }

    /**
     * 从 `releases.atom` XML 中解析指定 tag（若未指定或未命中则取首条 `<entry>`）的版本和更新说明。
     */
    static ReleaseInfo parseAtomFeedForTag(String atomXml, String expectedTag) {
        if (isBlank(atomXml)) {
            return null;
        }
        Matcher entryMatcher = ATOM_ENTRY_PATTERN.matcher(atomXml);
        ReleaseInfo firstEntry = null;
        while (entryMatcher.find()) {
            String entryXml = entryMatcher.group(1);
            String tag = null;

            Matcher linkMatcher = ATOM_LINK_HREF_PATTERN.matcher(entryXml);
            if (linkMatcher.find()) {
                tag = parseTagFromRedirectLocation(linkMatcher.group(1));
            }
            if (isBlank(tag)) {
                Matcher idMatcher = ATOM_ID_PATTERN.matcher(entryXml);
                if (idMatcher.find()) {
                    String idText = decodeXmlEntities(idMatcher.group(1)).trim();
                    int lastSlash = idText.lastIndexOf('/');
                    if (lastSlash >= 0 && lastSlash + 1 < idText.length()) {
                        tag = idText.substring(lastSlash + 1).trim();
                    }
                }
            }
            if (isBlank(tag)) {
                Matcher titleMatcher = ATOM_TITLE_PATTERN.matcher(entryXml);
                if (titleMatcher.find()) {
                    tag = decodeXmlEntities(titleMatcher.group(1)).trim();
                }
            }
            if (isBlank(tag)) {
                continue;
            }

            String notes = "";
            Matcher contentMatcher = ATOM_CONTENT_PATTERN.matcher(entryXml);
            if (contentMatcher.find()) {
                String decodedHtml = decodeXmlEntities(contentMatcher.group(1));
                notes = htmlToPlainText(decodedHtml);
            }

            String htmlUrl = GITHUB_RELEASE_TAG_URL_PREFIX + encodePathSegment(tag);
            ReleaseInfo info = new ReleaseInfo(tag, notes, null, htmlUrl);
            if (firstEntry == null) {
                firstEntry = info;
            }
            if (isBlank(expectedTag) || expectedTag.equalsIgnoreCase(tag)) {
                return info;
            }
        }
        return firstEntry;
    }

    /**
     * 从 `releases/expanded_assets/<tag>` HTML 片段中提取安装包下载直链（优先 `.apk`）。
     */
    static String parseApkUrlFromExpandedAssetsHtml(String html) {
        if (isBlank(html)) {
            return null;
        }
        Matcher matcher = EXPANDED_ASSET_HREF_PATTERN.matcher(html);
        String firstDownloadUrl = null;
        while (matcher.find()) {
            String rawHref = decodeXmlEntities(matcher.group(1)).trim();
            if (rawHref.isEmpty()) {
                continue;
            }
            String fullUrl;
            if (rawHref.startsWith("http://") || rawHref.startsWith("https://")) {
                fullUrl = rawHref;
            } else if (rawHref.startsWith("/")) {
                fullUrl = "https://github.com" + rawHref;
            } else {
                fullUrl = "https://github.com/" + rawHref;
            }
            if (firstDownloadUrl == null) {
                firstDownloadUrl = fullUrl;
            }
            String lower = fullUrl.toLowerCase(Locale.US);
            int qIdx = lower.indexOf('?');
            String pathPart = qIdx >= 0 ? lower.substring(0, qIdx) : lower;
            if (pathPart.endsWith(".apk")) {
                return fullUrl;
            }
        }
        return firstDownloadUrl;
    }

    /**
     * 将 Atom `<content type="html">` 解码后的 HTML 转为适合对话框展示的纯文本，保留自然分段换行。
     */
    static String htmlToPlainText(String html) {
        if (isBlank(html)) {
            return "";
        }
        String text = html
                .replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</(p|div|h[1-6]|li|tr|ul|ol|blockquote)>", "\n")
                .replaceAll("(?i)<li\\b[^>]*>", "• ")
                .replaceAll("<[^>]+>", "");
        text = decodeXmlEntities(text)
                .replace('\u00A0', ' ')
                .replace("\r\n", "\n")
                .replace('\r', '\n');

        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        boolean lastWasBlank = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                if (sb.length() > 0 && !lastWasBlank) {
                    sb.append('\n');
                    lastWasBlank = true;
                }
            } else {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(trimmed);
                lastWasBlank = false;
            }
        }
        return sb.toString().trim();
    }

    static String decodeXmlEntities(String input) {
        if (input == null || input.indexOf('&') < 0) {
            return input != null ? input : "";
        }
        String result = input;
        Matcher hexMatcher = NUMERIC_ENTITY_HEX_PATTERN.matcher(result);
        StringBuffer hexBuf = new StringBuffer();
        while (hexMatcher.find()) {
            try {
                int cp = Integer.parseInt(hexMatcher.group(1), 16);
                hexMatcher.appendReplacement(hexBuf,
                        Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception ignored) {
                hexMatcher.appendReplacement(hexBuf, Matcher.quoteReplacement(hexMatcher.group(0)));
            }
        }
        hexMatcher.appendTail(hexBuf);
        result = hexBuf.toString();

        Matcher decMatcher = NUMERIC_ENTITY_DEC_PATTERN.matcher(result);
        StringBuffer decBuf = new StringBuffer();
        while (decMatcher.find()) {
            try {
                int cp = Integer.parseInt(decMatcher.group(1), 10);
                decMatcher.appendReplacement(decBuf,
                        Matcher.quoteReplacement(new String(Character.toChars(cp))));
            } catch (Exception ignored) {
                decMatcher.appendReplacement(decBuf, Matcher.quoteReplacement(decMatcher.group(0)));
            }
        }
        decMatcher.appendTail(decBuf);
        result = decBuf.toString();

        return result
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    static boolean hasJumpRepoDirective(String notes) {
        return notes != null
                && (notes.contains("[jump_repo]")
                || notes.contains("★")
                || notes.contains("⭐"));
    }

    static String stripJumpRepoDirectives(String notes) {
        if (notes == null) {
            return "";
        }
        // 先移除带 emoji 变体选择符的 "⭐️" (\u2B50\uFE0F)，再移除单独的 "⭐"，避免残留不可见字符。
        return notes
                .replace("[jump_repo]", "")
                .replace("★", "")
                .replace("⭐️", "")
                .replace("⭐", "")
                .trim();
    }

    static int compareVersions(String v1, String v2) {
        String clean1 = v1 != null ? v1.replaceAll("[^0-9.]", "") : "";
        String clean2 = v2 != null ? v2.replaceAll("[^0-9.]", "") : "";
        String[] parts1 = clean1.isEmpty() ? new String[0] : clean1.split("\\.");
        String[] parts2 = clean2.isEmpty() ? new String[0] : clean2.split("\\.");

        int length = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < length; i++) {
            long p1 = i < parts1.length ? parseVersionPart(parts1[i]) : 0L;
            long p2 = i < parts2.length ? parseVersionPart(parts2[i]) : 0L;
            if (p1 != p2) {
                return Long.compare(p1, p2);
            }
        }
        return 0;
    }

    private static long parseVersionPart(String part) {
        if (part == null || part.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(part);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String buildApiErrorSummary(int code, String body) {
        if (code == 403 && body != null
                && body.toLowerCase(Locale.US).contains("rate limit")) {
            return "HTTP 403 (GitHub API 限流)";
        }
        return "HTTP " + code;
    }

    private static String buildCombinedFailureMessage(String apiReason, String webReason) {
        if (!isBlank(apiReason) && !isBlank(webReason)) {
            return "主通道(" + apiReason + ")与备用通道(" + webReason + ")均不可用";
        }
        return !isBlank(webReason) ? webReason : (!isBlank(apiReason) ? apiReason : "网络请求失败");
    }

    private static String describeException(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String msg = t.getMessage();
        return (msg != null && !msg.trim().isEmpty()) ? msg.trim() : t.getClass().getSimpleName();
    }

    private static String encodePathSegment(String segment) {
        try {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return segment;
        }
    }

    private static String readStreamUtf8(InputStream stream) throws IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            return sb.toString();
        }
    }

    private static String asString(Object obj) {
        return obj instanceof String ? (String) obj : null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static void logInfo(String msg) {
        try {
            android.util.Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            android.util.Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 轻量 RFC 8259 JSON 解析器（无第三方依赖、不受 Android unitTest stub 影响）。
     * 用于稳定解析 GitHub Releases API 的对象、数组与转义字符串。
     */
    private static final class MiniJsonParser {
        private final String src;
        private int pos;

        MiniJsonParser(String src) {
            this.src = src;
        }

        Object parseValue() {
            skipWhitespace();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    expectLiteral("true");
                    return Boolean.TRUE;
                case 'f':
                    expectLiteral("false");
                    return Boolean.FALSE;
                case 'n':
                    expectLiteral("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char: " + c);
            }
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < src.length()) {
                skipWhitespace();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key");
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':'");
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWhitespace();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated object");
                }
                char next = src.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}'");
                }
            }
            throw new IllegalArgumentException("Unterminated object");
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < src.length()) {
                list.add(parseValue());
                skipWhitespace();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated array");
                }
                char next = src.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']'");
                }
            }
            throw new IllegalArgumentException("Unterminated array");
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            sb.append(esc);
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            String hex = src.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("Invalid escape: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Number parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < src.length() && isNumberChar(src.charAt(pos))) {
                pos++;
            }
            String token = src.substring(start, pos);
            try {
                if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
                    return Double.parseDouble(token);
                }
                return Long.parseLong(token);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid number: " + token);
            }
        }

        private boolean isNumberChar(char c) {
            return (c >= '0' && c <= '9')
                    || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-';
        }

        private void expectLiteral(String literal) {
            if (!src.startsWith(literal, pos)) {
                throw new IllegalArgumentException("Expected " + literal);
            }
            pos += literal.length();
        }

        private void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
