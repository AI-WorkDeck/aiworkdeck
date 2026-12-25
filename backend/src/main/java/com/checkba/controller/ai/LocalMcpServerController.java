// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.mcpserver.LocalMcpServerSettings;
import com.checkba.service.mcpserver.LocalMcpServerTools;
import com.checkba.service.mcpserver.McpToolProjection;
import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本产品 作为 MCP 服务器（第一期：本机、只读，docs/plans/stella-alignment/mcp-server.md）。
 *
 * <ul>
 *   <li>{@code POST /mcp}：MCP Streamable HTTP 端点，只回 application/json，不开 SSE 流。
 *       仅单机模式（local-mode）存在；默认关闭，关闭时与不存在一样回 404；
 *       每个请求必须带 {@code Authorization: Bearer awdm_...}；带 Origin 头的请求一律拒绝
 *       （防浏览器页面借 DNS 重绑定打本机端口）。</li>
 *   <li>{@code /api/mcp-server/*}：桌面端开关与令牌签发。</li>
 * </ul>
 */
@RestController
@Slf4j
public class LocalMcpServerController {

    /** 单条 JSON-RPC 消息上限：propose_revision 满额（50 条 × 2.25 万字，中文按 3 字节）约 3.4 MB。 */
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");

    static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final int MAX_SESSIONS = 256;

    /**
     * 会话 id → initialize 里的 clientInfo.name。只用来给待审修订署名（"mcp:claude-code"），不做鉴权、不存别的；
     * 内存、有上限，重启即清。不认识的会话 id 照常服务，署名退回 User-Agent。
     */
    private final Map<String, String> sessionClients = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_SESSIONS; }
            });

    private final LocalMcpServerSettings settings;
    private final LocalMcpServerTools tools;
    private final McpToolProjection projection;
    private final LocalIdentityService localIdentity;
    private final ObjectMapper objectMapper;

    public LocalMcpServerController(LocalMcpServerSettings settings, LocalMcpServerTools tools,
                                    McpToolProjection projection,
                                    LocalIdentityService localIdentity, ObjectMapper objectMapper) {
        this.settings = settings;
        this.tools = tools;
        this.projection = projection;
        this.localIdentity = localIdentity;
        this.objectMapper = objectMapper;
    }

    // ---------- 管理接口（桌面端调用） ----------

    @GetMapping("/api/mcp-server/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
        if (!localIdentity.isLocalMode()) return ResponseEntity.notFound().build();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("enabled", settings.isEnabled());
        body.put("endpoint", endpoint(request));
        return ResponseEntity.ok(body);
    }

    /** 开启或轮换令牌。令牌明文只在这里出现一次。 */
    @PostMapping("/api/mcp-server/enable")
    public ResponseEntity<Map<String, Object>> enable(HttpServletRequest request) {
        if (!localIdentity.isLocalMode()) return ResponseEntity.notFound().build();
        String token = settings.enableAndIssueToken();
        String endpoint = endpoint(request);
        log.info("本机 MCP 服务器已开启（令牌已签发/轮换）");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("enabled", true);
        body.put("endpoint", endpoint);
        body.put("token", token);
        body.put("claudeCodeCommand", "claude mcp add --transport http " + com.checkba.brand.BrandConfig.get().id() + " " + endpoint
                + " --header \"Authorization: Bearer " + token + "\"");
        return ResponseEntity.ok(body);
    }

    @PostMapping("/api/mcp-server/disable")
    public ResponseEntity<Map<String, Object>> disable() {
        if (!localIdentity.isLocalMode()) return ResponseEntity.notFound().build();
        settings.disable();
        log.info("本机 MCP 服务器已关闭");
        return ResponseEntity.ok(Map.of("code", 0, "enabled", false));
    }

    private static String endpoint(HttpServletRequest request) {
        return "http://127.0.0.1:" + request.getLocalPort() + "/mcp";
    }

    // ---------- MCP 端点 ----------

    /** 不提供服务端主动推送的 SSE 流，也不维护会话：GET / DELETE 一律 405。 */
    @RequestMapping(value = "/mcp", method = {RequestMethod.GET, RequestMethod.DELETE})
    public ResponseEntity<Void> unsupported() {
        if (!localIdentity.isLocalMode() || !settings.isEnabled()) return ResponseEntity.notFound().build();
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header(HttpHeaders.ALLOW, "POST").build();
    }

    @PostMapping(value = "/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> mcp(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                      @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                      @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent,
                                      @RequestHeader(value = SESSION_HEADER, required = false) String sessionId,
                                      HttpServletRequest request) throws java.io.IOException {
        if (!localIdentity.isLocalMode() || !settings.isEnabled()) return ResponseEntity.notFound().build();
        if (origin != null && !origin.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String token = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
        if (!settings.verify(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"" + com.checkba.brand.BrandConfig.get().id() + "-mcp\"").build();
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        }
        byte[] rawBody = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (rawBody.length > MAX_BODY_BYTES) return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
        JsonNode message;
        try {
            message = objectMapper.readTree(new String(rawBody, java.nio.charset.StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            return ResponseEntity.badRequest().body(error(null, -32700, "Parse error"));
        }
        if (message == null || !message.isObject() || !message.hasNonNull("method")) {
            // 2025-06-18 起协议不再支持批量请求；只回应答消息（无 method）也无需处理
            if (message != null && message.isObject() && !message.has("method")) return ResponseEntity.accepted().build();
            return ResponseEntity.badRequest().body(error(null, -32600, "Invalid Request"));
        }
        JsonNode id = message.get("id");
        String method = message.get("method").asText();
        if (id == null || id.isNull()) {
            // 通知（notifications/initialized 等）：无需应答
            return ResponseEntity.accepted().build();
        }
        Object result;
        String newSession = null;
        switch (method) {
            case "initialize" -> {
                result = initializeResult(message.path("params").path("protocolVersion").asText(""));
                String name = message.path("params").path("clientInfo").path("name").asText("");
                if (!name.isBlank()) {
                    sessionId = java.util.UUID.randomUUID().toString();
                    sessionClients.put(sessionId, name.length() > 100 ? name.substring(0, 100) : name);
                    newSession = sessionId;
                }
            }
            case "ping" -> result = Map.of();
            case "tools/list" -> result = Map.of("tools", toolList());
            case "tools/call" -> result = callTool(message.path("params"),
                    sessionId == null ? userAgent : sessionClients.getOrDefault(sessionId, userAgent), token);
            default -> {
                return ResponseEntity.ok(error(id, -32601, "Method not found: " + method));
            }
        }
        if (result == null) return ResponseEntity.ok(error(id, -32602, "Invalid params"));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("result", result);
        if (newSession != null) return ResponseEntity.ok().header(SESSION_HEADER, newSession).body(response);
        return ResponseEntity.ok(response);
    }

    private Map<String, Object> initializeResult(String requested) {
        String version = SUPPORTED_PROTOCOL_VERSIONS.contains(requested) ? requested : SUPPORTED_PROTOCOL_VERSIONS.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", version);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", com.checkba.brand.BrandConfig.get().id(), "title", ProductIdentity.productName(),
                "version", ProductIdentity.version()));
        result.put("instructions", LangText.en("Local [[brand]] projects. Start with list_projects, then list_project_files or search_project, then read_file. ")
                + "Files are never edited directly: propose_revision queues edits (use read_file's version as baseVersion) "
                + "that the user reviews and accepts as tracked changes.");
        return result;
    }

    private List<Map<String, Object>> toolList() {
        List<Map<String, Object>> list = new java.util.ArrayList<>(LocalMcpServerTools.DEFINITIONS.stream().map(def -> {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", def.name());
            tool.put("description", def.description());
            tool.put("inputSchema", def.inputSchema());
            boolean read = def.access() == com.checkba.service.ai.tools.ToolMeta.Access.READ;
            tool.put("annotations", Map.of("readOnlyHint", read, "destructiveHint", false,
                    "idempotentHint", read, "openWorldHint", false));
            return tool;
        }).toList());
        for (McpToolProjection.Projected p : projection.list()) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", p.name());
            tool.put("description", p.description());
            tool.put("inputSchema", p.inputSchema());
            boolean read = p.access() == com.checkba.service.ai.tools.ToolMeta.Access.READ;
            tool.put("annotations", Map.of("readOnlyHint", read, "destructiveHint", false,
                    "idempotentHint", read, "openWorldHint", false));
            list.add(tool);
        }
        return list;
    }

    /** 工具层错误按 MCP 约定放进 result（isError=true），让调用它的模型看得见、能改参数重试。 */
    private Map<String, Object> callTool(JsonNode params, String clientName, String token) {
        if (!params.path("name").isTextual()) return null;
        String name = params.get("name").asText();
        JsonNode argsNode = params.path("arguments");
        if (!argsNode.isMissingNode() && !argsNode.isNull() && !argsNode.isObject()) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> args = argsNode.isObject() ? objectMapper.convertValue(argsNode, Map.class) : Map.of();
        Long userId = localIdentity.localUserId();
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Object value;
            Optional<McpToolProjection.Projected> projected = LocalMcpServerTools.isCurated(name)
                    ? Optional.empty() : projection.find(name);
            // 三个值都来自外部客户端：工具名认得才写，编号要像编号才写
            log.info("MCP tools/call name={} projectId={} fileId={}", projected.isPresent() || LocalMcpServerTools.isCurated(name) ? name : LogSafe.chars(name),
                    LogSafe.id(args.get("projectId")), LogSafe.id(args.get("fileId")));
            if (projected.isPresent()) {
                value = projection.call(projected.get(), args, userId, "mcp:" + tokenDigest(token));
            } else {
                value = tools.call(name, args, userId, clientName);
            }
            result.put("content", List.of(Map.of("type", "text", "text", value instanceof String text ? text : objectMapper.writeValueAsString(value))));
            result.put("isError", false);
        } catch (LocalMcpServerTools.ToolError e) {
            result.put("content", List.of(Map.of("type", "text", "text", e.getMessage())));
            result.put("isError", true);
        } catch (Exception e) {
            log.warn("MCP tools/call {} failed", name, e);
            result.put("content", List.of(Map.of("type", "text",
                    "text", LangText.of("工具执行失败", "Tool execution failed"))));
            result.put("isError", true);
        }
        return result;
    }

    /** 令牌 SHA-256 前 8 位：只用来区分不同接入的会话标识，不可逆推令牌。 */
    private static String tokenDigest(String token) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((token == null ? "" : token).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d).substring(0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", Map.of("code", code, "message", message));
        return response;
    }
}
