// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.service.CompanyNetworkBlock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 设置里的「检查连接」（dev-board#1918）：从这台电脑试连本产品自己的服务器，说明每个地址的结果。
 * 走与平时相同的代理和证书校验；请求不带账户、设备等任何身份信息。
 */
public final class ConnectionCheck {

    private static final Duration LIMIT = Duration.ofSeconds(10);

    private ConnectionCheck() {
    }

    /** 每个地址一项：{@code address}（主机:端口）与 {@code result}，后者是前端词条 {@code connectionCheck.<result>} 的名字。 */
    public static List<Map<String, String>> run(List<String> baseUrls) {
        // 每次新建：沿用已有连接的话，换了网络或刚改完代理也看不出来
        HttpClient http = HttpClient.newBuilder().connectTimeout(LIMIT).build();
        List<CompletableFuture<Map<String, String>>> asked = baseUrls.stream().map(base -> {
            URI uri = URI.create(base + "/");
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(LIMIT).GET().build();
            return http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .handle((response, e) -> Map.of("address", address(uri),
                            "result", e == null ? resultOf(response.statusCode()) : resultOf(e)));
        }).toList();
        return asked.stream().map(CompletableFuture::join).toList();
    }

    private static String address(URI uri) {
        int port = uri.getPort() != -1 ? uri.getPort() : "http".equals(uri.getScheme()) ? 80 : 443;
        return uri.getHost() + ":" + port;
    }

    /** 证书已经核对过，能答话的就是我们的服务器：404 之类也算连上了。 */
    private static String resultOf(int status) {
        CompanyNetworkBlock block = CompanyNetworkBlock.of(status);
        if (block != null) return block.code;
        return status >= 500 ? "serverTrouble" : "ok";
    }

    private static String resultOf(Throwable e) {
        CompanyNetworkBlock block = CompanyNetworkBlock.of(e);
        if (block != null) return block.code;
        for (Throwable t = e; t != null; t = t.getCause()) {
            // JDK 对「代理答了话但不肯转接」没有专门的异常，只有这句话；护栏在 ConnectionCheckTest
            if (t.getMessage() != null && t.getMessage().startsWith("Tunnel failed")) return "blocked";
        }
        // 断网、解析不了、被直接丢包，从这台电脑看都一样，不猜
        return "unreachable";
    }
}
