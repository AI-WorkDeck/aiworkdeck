// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.util.DeadlineInputStream;
import com.checkba.util.ExactLengthInputStream;
import com.checkba.util.LogSafe;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 桌面端凭短时签名地址直接从对象存储取字节（dev-board#2939），各处统一走这里。
 *
 * <p>地址本身就是凭证：任何异常说明与日志都不带它。用单独的 HttpClient，不带本产品的会话与任何凭据、不跟随跳转，
 * 只连品牌清单里的域名。取不到一律由调用方退回经服务器下载，所以这里另记着「哪个站点暂时别再试」。
 */
class DirectDownloader {

    static final int MAX_FAILURES = 3;
    static final long PAUSE_MS = Duration.ofMinutes(30).toMillis();
    private static final Duration HEADERS_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration BODY_TIMEOUT = Duration.ofSeconds(90);

    private static final class Site {
        boolean unsupported;
        int failures;
        long pausedUntil;
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final LongSupplier clock;
    private final Map<String, Site> sites = new HashMap<>();

    DirectDownloader() {
        this(System::currentTimeMillis);
    }

    DirectDownloader(LongSupplier clock) {
        this.clock = clock;
    }

    /** false = 这个站点没有直连接口（重启后再问），或刚连续失败过、还在停用期内。 */
    synchronized boolean mayTry(String site) {
        Site state = sites.get(site);
        return state == null || !state.unsupported && clock.getAsLong() >= state.pausedUntil;
    }

    /** 旧服务器没有取地址的接口（404）。 */
    synchronized void unsupported(String site) {
        sites.computeIfAbsent(site, key -> new Site()).unsupported = true;
    }

    synchronized void failed(String site) {
        Site state = sites.computeIfAbsent(site, key -> new Site());
        if (++state.failures < MAX_FAILURES) return;
        state.failures = 0;
        state.pausedUntil = clock.getAsLong() + PAUSE_MS;
    }

    synchronized void succeeded(String site) {
        Site state = sites.get(site);
        if (state != null) state.failures = 0;
    }

    /**
     * 下载到 target。正常返回即长度与 SHA-256 都已核对；抛出时 target 的内容不可用，由调用方删除。
     *
     * @param stillAllowed 每读一段调用一次（例如核对账户没有换），它抛出的异常原样传出
     */
    void fetch(String url, Collection<String> allowedHosts, Path target, long size, String sha256, Runnable stillAllowed)
            throws IOException {
        HttpRequest request = HttpRequest.newBuilder(address(url, allowedHosts)).timeout(HEADERS_TIMEOUT).GET().build();
        HttpResponse<InputStream> response;
        try {
            response = send(request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Direct download interrupted");
        } catch (IOException e) {
            throw withoutAddress(e);
        }
        MessageDigest digest = sha256();
        try (InputStream body = new ExactLengthInputStream(new DeadlineInputStream(response.body(), BODY_TIMEOUT), size)) {
            if (response.statusCode() != 200
                    || !response.headers().firstValue("Content-Type").orElse("").startsWith("application/octet-stream")
                    || response.headers().firstValueAsLong("Content-Length").orElse(-1) != size) {
                throw new IOException("Direct download rejected (HTTP " + response.statusCode() + ")");
            }
            try (OutputStream output = Files.newOutputStream(target)) {
                byte[] buffer = new byte[65536];
                int n;
                while ((n = read(body, buffer)) != -1) {
                    stillAllowed.run();
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                }
            }
        }
        if (!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(sha256)) {
            throw new IOException("Direct download does not match its checksum");
        }
    }

    private static int read(InputStream body, byte[] buffer) throws IOException {
        try {
            return body.read(buffer);
        } catch (IOException e) {
            throw withoutAddress(e);
        }
    }

    /** 网络库的报错可能带着地址，只留类型与固定说法。 */
    private static IOException withoutAddress(IOException e) {
        return new IOException("Direct download failed", LogSafe.trace(e));
    }

    HttpResponse<InputStream> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** 一块的临时文件，由调用方删除。 */
    Path newPart() throws IOException {
        return Files.createTempFile("awd-version-part-", ".part");
    }

    /** 只认 https、清单里的域名（精确相等）、默认端口。解析失败的异常自带原文，所以不作为 cause 带出去。 */
    URI address(String url, Collection<String> allowedHosts) throws IOException {
        if (url == null || url.isBlank()) throw new IOException("Direct download address is missing");
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IOException("Direct download address is not usable");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null
                || uri.getPort() != -1 && uri.getPort() != 443
                || !allowedHosts.contains(uri.getHost().toLowerCase(java.util.Locale.ROOT))) {
            throw new IOException("Direct download address is not allowed");
        }
        return uri;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
