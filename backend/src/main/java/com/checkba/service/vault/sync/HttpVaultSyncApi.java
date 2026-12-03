// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 官网 {@code /api/account/vault/*} 的 HTTP 实现（协议见官网仓 docs/vault-sync.md）。
 * 走与 {@code /api/account/memory} 相同的账户连接：同一个官网地址、同一把 awdk_ 账户 Key，
 * 不新增出站目的地。固定 HTTP/1.1（同 HttpAccountTransport：Node 开发服务器不回 h2c 升级）。
 *
 * <p>没连上、超时、5xx、429 都当作离线：本地改动留着，下一轮再试。其余非 2xx 是服务器的明确拒绝。
 */
public final class HttpVaultSyncApi implements VaultSyncApi {

    /** 官网地址与账户 Key（每次请求现取：换账户/断开后立刻生效）。 */
    public record Connection(String baseUrl, String key) {}

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(10);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Supplier<Connection> connection;
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public HttpVaultSyncApi(Supplier<Connection> connection) {
        this.connection = connection;
    }

    // ---------------------------------------------------------------- 读

    @Override
    public List<VaultInfo> vaults() {
        Map<String, Object> data = json("GET", "vaults", null, null, null);
        List<VaultInfo> out = new ArrayList<>();
        for (Map<String, Object> v : list(data.get("vaults"))) {
            out.add(new VaultInfo(str(v.get("id")), str(v.get("scope")), str(v.get("label")), str(v.get("role")),
                    num(v.get("cursor")), num(v.get("usedBytes")), num(v.get("quotaBytes"))));
        }
        return out;
    }

    @Override
    public TreePage tree(String vaultId, String after, int limit) {
        Map<String, Object> d = json("GET", "tree", q("vaultId", vaultId, "after", after, "limit", String.valueOf(limit)), null, null);
        return new TreePage(num(d.get("cursor")), revs(d.get("files")), Boolean.TRUE.equals(d.get("hasMore")), str(d.get("next")));
    }

    @Override
    public ChangePage changes(String vaultId, long since, int limit) {
        Map<String, Object> d = json("GET", "changes", q("vaultId", vaultId, "since", String.valueOf(since), "limit", String.valueOf(limit)), null, null);
        return new ChangePage(revs(d.get("changes")), num(d.get("cursor")), Boolean.TRUE.equals(d.get("hasMore")), locks(d.get("locks")));
    }

    @Override
    public byte[] raw(String vaultId, long revisionId) {
        HttpResponse<byte[]> r = send("GET", "raw", q("vaultId", vaultId, "revision", String.valueOf(revisionId)),
                HttpRequest.BodyPublishers.noBody(), null, null, TIMEOUT);
        if (r.statusCode() / 100 != 2) throw error(r.statusCode(), r.body());
        return r.body();
    }

    @Override
    public HistoryPage history(String vaultId, String path, Long before, int limit) {
        Map<String, Object> d = json("GET", "history", q("vaultId", vaultId, "path", path,
                "before", before == null ? null : String.valueOf(before), "limit", String.valueOf(limit)), null, null);
        return new HistoryPage(revs(d.get("revisions")), Boolean.TRUE.equals(d.get("hasMore")));
    }

    // ---------------------------------------------------------------- 写

    @Override
    public WriteResult putFile(String vaultId, String path, String content, long baseRevision, String key) {
        Map<String, Object> d = json("PUT", "file", null,
                body("vaultId", vaultId, "path", path, "content", content, "baseRevision", baseRevision), key);
        return new WriteResult(written(d), Boolean.TRUE.equals(d.get("unchanged")));
    }

    @Override
    public WriteResult putAttachment(String vaultId, String path, byte[] bytes, long baseRevision, String key) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/octet-stream");
        headers.put("X-Content-SHA256", VaultSyncEngine.sha256(bytes));
        HttpResponse<byte[]> r = send("PUT", "attachment",
                q("vaultId", vaultId, "path", path, "baseRevision", String.valueOf(baseRevision)),
                HttpRequest.BodyPublishers.ofByteArray(bytes), headers, key, UPLOAD_TIMEOUT);
        Map<String, Object> d = data(r);
        return new WriteResult(written(d), Boolean.TRUE.equals(d.get("unchanged")));
    }

    @Override
    public Rev rename(String vaultId, String path, String newPath, long baseRevision, String key) {
        return written(json("POST", "rename", null, body("vaultId", vaultId, "path", path, "newPath", newPath, "baseRevision", baseRevision), key));
    }

    @Override
    public Rev delete(String vaultId, String path, long baseRevision, String key) {
        return written(json("POST", "delete", null, body("vaultId", vaultId, "path", path, "baseRevision", baseRevision), key));
    }

    @Override
    public Rev revert(String vaultId, String fileId, long revision, long baseRevision, String key) {
        return written(json("POST", "revert", null,
                body("vaultId", vaultId, "fileId", fileId, "revision", revision, "baseRevision", baseRevision), key));
    }

    @Override
    public List<Lock> lock(String vaultId, String folder) {
        return locks(json("POST", "lock", null, body("vaultId", vaultId, "folder", folder), null).get("locks"));
    }

    @Override
    public List<Lock> unlock(String vaultId, String folder) {
        return locks(json("POST", "unlock", null, body("vaultId", vaultId, "folder", folder), null).get("locks"));
    }

    // ---------------------------------------------------------------- 传输

    private Map<String, Object> json(String method, String op, String query, Map<String, Object> body, String idemKey) {
        try {
            HttpRequest.BodyPublisher pub = body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8);
            Map<String, String> headers = body == null ? null : Map.of("Content-Type", "application/json");
            return data(send(method, op, query, pub, headers, idemKey, TIMEOUT));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpResponse<byte[]> send(String method, String op, String query, HttpRequest.BodyPublisher body,
                                      Map<String, String> headers, String idemKey, Duration timeout) {
        Connection c = connection.get();
        if (c == null || c.baseUrl() == null || c.key() == null) throw new ApiException(401, "not_connected", null, null);
        String url = c.baseUrl().replaceAll("/+$", "") + "/api/account/vault/" + op + (query == null ? "" : "?" + query);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .header("Authorization", "Bearer " + c.key())
                .method(method, body);
        if (headers != null) headers.forEach(b::header);
        if (idemKey != null) b.header("Idempotency-Key", idemKey);
        HttpResponse<byte[]> r;
        try {
            r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new OfflineException(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OfflineException("interrupted");
        }
        if (r.statusCode() >= 500 || r.statusCode() == 429) throw new OfflineException("HTTP " + r.statusCode());
        return r;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(HttpResponse<byte[]> r) {
        if (r.statusCode() / 100 != 2) throw error(r.statusCode(), r.body());
        try {
            Map<String, Object> m = MAPPER.readValue(r.body(), new TypeReference<>() {});
            Object d = m.get("data");
            return d instanceof Map ? (Map<String, Object>) d : Map.of();
        } catch (IOException e) {
            throw new OfflineException("bad response");
        }
    }

    @SuppressWarnings("unchecked")
    private static ApiException error(int status, byte[] body) {
        String code = "error";
        Rev current = null;
        String folder = null;
        try {
            Map<String, Object> m = MAPPER.readValue(body, new TypeReference<>() {});
            code = str(m.get("message"));
            if (m.get("current") instanceof Map<?, ?> cur) current = rev((Map<String, Object>) cur);
            folder = str(m.get("folder"));
        } catch (IOException | RuntimeException ignored) {
            // 非 JSON 错误体：只有状态码
        }
        return new ApiException(status, code, current, folder);
    }

    // ---------------------------------------------------------------- 解析

    private static List<Map<String, Object>> list(Object o) {
        return o == null ? List.of() : MAPPER.convertValue(o, new TypeReference<>() {});
    }

    private static List<Rev> revs(Object o) {
        List<Rev> out = new ArrayList<>();
        for (Map<String, Object> m : list(o)) out.add(rev(m));
        return out;
    }

    private static List<Lock> locks(Object o) {
        List<Lock> out = new ArrayList<>();
        for (Map<String, Object> m : list(o)) {
            out.add(new Lock(str(m.get("folder")), str(m.get("lockedBy")), str(m.get("lockedByName")), str(m.get("lockedAt"))));
        }
        return out;
    }

    /** 写操作回包是 {@code { revision, unchanged }}（官网 lib/vault.ts WriteResult）；兼容直接给修订的形态。 */
    @SuppressWarnings("unchecked")
    static Rev written(Map<String, Object> d) {
        Object r = d.get("revision");
        return rev(r instanceof Map ? (Map<String, Object>) r : d);
    }

    static Rev rev(Map<String, Object> m) {
        return new Rev(num(m.get("id")), str(m.get("fileId")), num(m.get("seq")),
                m.get("parentId") == null ? null : num(m.get("parentId")), str(m.get("op")), str(m.get("path")),
                str(m.get("prevPath")), str(m.get("kind")), str(m.get("hash")), num(m.get("size")),
                str(m.get("authorId")), str(m.get("authorName")), str(m.get("createdAt")),
                m.get("revertOf") == null ? null : num(m.get("revertOf")), Boolean.TRUE.equals(m.get("deleted")),
                m.get("content") == null ? null : String.valueOf(m.get("content")));
    }

    private static String q(String... kv) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] == null) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(kv[i]).append('=').append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return 0;
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
