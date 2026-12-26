// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Per-conversation token and session registry for the internal plan MCP bridge
 * ({@code POST /internal/ai-plan/mcp}).
 *
 * <p>Each active plan session receives a fresh random Bearer token bound strictly to one
 * {@code (conversationId, userId, projectId)} tuple and its offered {@link ToolSpecification} list.
 * Tokens are verified in constant time and revoked immediately when a session ends; revoking a
 * session cancels every in-flight MCP tool wait so no CLI or HTTP worker thread stays blocked.
 */
@Component
public class PlanMcpRegistry {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String TOKEN_PREFIX = "awdp_";

    public record PlanToolResult(String text, boolean isError) {
        public PlanToolResult {
            text = text == null ? "" : text;
        }

        @Override
        public String toString() {
            return "PlanToolResult[isError=" + isError + ", chars=" + text.length() + "]";
        }
    }

    public record PlanToolInvocation(
            String sessionId,
            String conversationId,
            Long userId,
            Long projectId,
            String toolName,
            String argumentsJson,
            String callerToolUseId,
            CompletableFuture<PlanToolResult> future
    ) {
        @Override
        public String toString() {
            return "PlanToolInvocation[sessionId=" + sessionId + ", toolName=" + toolName + "]";
        }
    }

    public static final class Session {
        private final String sessionId;
        private final String mcpSessionId;
        private final String token;
        private final byte[] tokenBytes;
        private final String conversationId;
        private final Long userId;
        private final Long projectId;
        private final List<ToolSpecification> offeredTools;
        private final Map<String, ToolSpecification> offeredByName;
        private final Consumer<PlanToolInvocation> onToolCall;
        private final AtomicBoolean revoked = new AtomicBoolean(false);
        private final Set<CompletableFuture<PlanToolResult>> inFlight = ConcurrentHashMap.newKeySet();

        Session(String token, String conversationId, Long userId, Long projectId,
                List<ToolSpecification> offeredTools, Consumer<PlanToolInvocation> onToolCall) {
            this.sessionId = UUID.randomUUID().toString();
            this.mcpSessionId = UUID.randomUUID().toString();
            this.token = token;
            this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
            this.conversationId = Objects.requireNonNull(conversationId, "conversationId");
            this.userId = userId;
            this.projectId = projectId;
            List<ToolSpecification> safeList = offeredTools == null
                    ? List.of()
                    : offeredTools.stream().filter(Objects::nonNull).toList();
            this.offeredTools = List.copyOf(safeList);
            Map<String, ToolSpecification> byName = new LinkedHashMap<>();
            for (ToolSpecification spec : this.offeredTools) {
                if (spec.name() != null && !spec.name().isBlank()) {
                    byName.putIfAbsent(spec.name(), spec);
                }
            }
            this.offeredByName = Collections.unmodifiableMap(byName);
            this.onToolCall = Objects.requireNonNull(onToolCall, "onToolCall");
        }

        public String sessionId() {
            return sessionId;
        }

        public String mcpSessionId() {
            return mcpSessionId;
        }

        public String token() {
            return token;
        }

        public String conversationId() {
            return conversationId;
        }

        public Long userId() {
            return userId;
        }

        public Long projectId() {
            return projectId;
        }

        public List<ToolSpecification> offeredTools() {
            return offeredTools;
        }

        public boolean offersTool(String name) {
            return name != null && offeredByName.containsKey(name);
        }

        public boolean isRevoked() {
            return revoked.get();
        }

        boolean matchesToken(byte[] presented) {
            return !revoked.get() && presented != null && MessageDigest.isEqual(tokenBytes, presented);
        }

        CompletableFuture<PlanToolResult> dispatchToBridge(String toolName, String argumentsJson,
                                                           String callerToolUseId) {
            CompletableFuture<PlanToolResult> future = new CompletableFuture<>();
            if (revoked.get()) {
                future.complete(new PlanToolResult("Session closed", true));
                return future;
            }
            inFlight.add(future);
            future.whenComplete((r, e) -> inFlight.remove(future));
            if (revoked.get()) {
                future.complete(new PlanToolResult("Session closed", true));
                return future;
            }
            try {
                onToolCall.accept(new PlanToolInvocation(
                        sessionId, conversationId, userId, projectId,
                        toolName, argumentsJson, callerToolUseId, future));
            } catch (RuntimeException ex) {
                future.complete(new PlanToolResult("Tool call could not be queued", true));
            }
            return future;
        }

        void revoke() {
            if (revoked.compareAndSet(false, true)) {
                for (CompletableFuture<PlanToolResult> f : inFlight) {
                    f.complete(new PlanToolResult("Session closed", true));
                }
                inFlight.clear();
            }
        }

        @Override
        public String toString() {
            return "PlanMcpSession[sessionId=" + sessionId + ", conversationId=" + conversationId
                    + ", tools=" + offeredTools.size() + ", revoked=" + revoked.get() + "]";
        }
    }

    private final CopyOnWriteArrayList<Session> activeSessions = new CopyOnWriteArrayList<>();

    public Session registerSession(String conversationId, Long userId, Long projectId,
                                   List<ToolSpecification> offeredTools,
                                   Consumer<PlanToolInvocation> onToolCall) {
        Session session = new Session(generateToken(), conversationId, userId, projectId, offeredTools, onToolCall);
        activeSessions.add(session);
        return session;
    }

    /**
     * Constant-time token verification suitable for {@code LocalModeAccessFilter}.
     */
    public boolean verifyToken(String token) {
        return authenticate(token).isPresent();
    }

    /**
     * Authenticates a Bearer token in constant time across all active sessions so token lookup does
     * not short-circuit on mismatch.
     */
    public Optional<Session> authenticate(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        byte[] presented = token.trim().getBytes(StandardCharsets.UTF_8);
        Session matched = null;
        for (Session candidate : activeSessions) {
            if (candidate.matchesToken(presented)) {
                matched = candidate;
            }
        }
        if (matched == null || matched.isRevoked()) {
            return Optional.empty();
        }
        return Optional.of(matched);
    }

    public void revokeSession(Session session) {
        if (session == null) return;
        activeSessions.remove(session);
        session.revoke();
    }

    public void revokeConversation(Long userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return;
        for (Session session : activeSessions) {
            if (conversationId.equals(session.conversationId()) && Objects.equals(session.userId(), userId)) {
                activeSessions.remove(session);
                session.revoke();
            }
        }
    }

    public void revokeConversation(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return;
        for (Session session : activeSessions) {
            if (conversationId.equals(session.conversationId())) {
                activeSessions.remove(session);
                session.revoke();
            }
        }
    }

    public void revokeAll() {
        for (Session session : activeSessions) {
            activeSessions.remove(session);
            session.revoke();
        }
    }

    public int activeCount() {
        return activeSessions.size();
    }

    private static String generateToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
