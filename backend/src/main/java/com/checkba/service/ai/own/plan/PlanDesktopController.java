// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hand-over of detected subscription plan CLIs ({@code chatgpt-plan}, {@code claude-plan}) from
 * the desktop main process via {@code PUT /api/desktop/own-ai/plans}.
 *
 * <p>Requires the per-child {@code X-AWD-Backend-Control-Token} (same boundary as
 * {@code DesktopOwnAiController}). Never accepts, stores, or logs user email addresses.
 */
@RestController
@RequestMapping("/api/desktop/own-ai")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class PlanDesktopController {

    static final String TOKEN_HEADER = "X-AWD-Backend-Control-Token";

    private final PlanPrograms planPrograms;
    private final byte[] controlToken;

    @Autowired
    public PlanDesktopController(PlanPrograms planPrograms) {
        this(planPrograms, System.getenv("AWD_BACKEND_CONTROL_TOKEN"));
    }

    PlanDesktopController(PlanPrograms planPrograms, String controlToken) {
        this.planPrograms = planPrograms;
        this.controlToken = controlToken == null ? new byte[0] : controlToken.getBytes(StandardCharsets.UTF_8);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlanEntry(
            List<String> command,
            Map<String, String> env,
            Boolean batch,
            String home,
            String version,
            String state,
            String profileId,
            Long loginGeneration,
            Long stateRevision) {

        public PlanEntry(List<String> command, String home, String version, String state) {
            this(command, Map.of(), Boolean.FALSE, home, version, state, null, null, null);
        }

        public PlanEntry(List<String> command,
                         Map<String, String> env,
                         Boolean batch,
                         String home,
                         String version,
                         String state) {
            this(command, env, batch, home, version, state, null, null, null);
        }

        @Override
        public String toString() {
            return "PlanEntry[redacted]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SuspensionRequest(
            String provider,
            String profileId,
            Long loginGeneration,
            Long stateRevision,
            String state,
            String attempt) {

        @Override
        public String toString() {
            return "SuspensionRequest[redacted]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlansRequest(
            Map<String, PlanEntry> plans,
            List<String> restart,
            List<String> rechecked,
            SuspensionRequest suspension) {

        public PlansRequest(Map<String, PlanEntry> plans) {
            this(plans, List.of(), List.of(), null);
        }

        public PlansRequest(Map<String, PlanEntry> plans, List<String> restart) {
            this(plans, restart, List.of(), null);
        }

        public PlansRequest(Map<String, PlanEntry> plans, List<String> restart, List<String> rechecked) {
            this(plans, restart, rechecked, null);
        }

        @Override
        public String toString() {
            return "PlansRequest[redacted]";
        }
    }

    @PutMapping("/plans")
    public ResponseEntity<?> replacePlans(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestBody(required = false) PlansRequest request) {
        if (!isOwner(token)) {
            return ResponseEntity.status(403).build();
        }
        Map<PlanProvider, PlanPrograms.ProgramInfo> next = new EnumMap<>(PlanProvider.class);
        Set<PlanProvider> restart = EnumSet.noneOf(PlanProvider.class);
        Set<PlanProvider> rechecked = EnumSet.noneOf(PlanProvider.class);
        PlanPrograms.SuspensionSpec suspensionSpec = null;
        if (request != null) {
            if (request.plans() != null) {
                for (Map.Entry<String, PlanEntry> entry : request.plans().entrySet()) {
                    PlanProvider.fromId(entry.getKey()).ifPresent(provider -> {
                        PlanEntry raw = entry.getValue();
                        if (raw != null) {
                            next.put(provider, new PlanPrograms.ProgramInfo(
                                    raw.command(),
                                    raw.env(),
                                    Boolean.TRUE.equals(raw.batch()),
                                    raw.home(),
                                    raw.version(),
                                    PlanPrograms.PlanState.fromWire(raw.state()),
                                    raw.profileId(),
                                    raw.loginGeneration(),
                                    raw.stateRevision()
                            ));
                        }
                    });
                }
            }
            if (request.restart() != null) {
                for (String rawProvider : request.restart()) {
                    PlanProvider.fromId(rawProvider).ifPresent(restart::add);
                }
            }
            if (request.rechecked() != null) {
                for (String rawProvider : request.rechecked()) {
                    PlanProvider.fromId(rawProvider).ifPresent(rechecked::add);
                }
            }
            if (request.suspension() != null) {
                SuspensionRequest s = request.suspension();
                PlanProvider provider = PlanProvider.fromId(s.provider()).orElse(null);
                PlanPrograms.PlanState state = s.state() == null ? null : PlanPrograms.PlanState.fromWire(s.state());
                suspensionSpec = new PlanPrograms.SuspensionSpec(
                        provider,
                        s.profileId(),
                        s.loginGeneration(),
                        s.stateRevision(),
                        state,
                        s.attempt());
            }
        }
        if (suspensionSpec != null) {
            PlanPrograms.SuspensionReceipt receipt = planPrograms.replaceAll(next, restart, rechecked, suspensionSpec);
            return ResponseEntity.ok(Map.of("suspensionReceipt", receipt));
        }
        planPrograms.replaceAll(next, restart, rechecked);
        return ResponseEntity.noContent().build();
    }

    private boolean isOwner(String token) {
        return controlToken.length > 0
                && token != null
                && MessageDigest.isEqual(controlToken, token.getBytes(StandardCharsets.UTF_8));
    }
}
