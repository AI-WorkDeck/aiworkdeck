// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 桌面端对手机「待你决定」中转请求的处理器（dev-board#2509 Slice 3）。
 *
 * <p>固定以本机 {@link LocalIdentityService#localUserId()} 身份执行，绝不采信线上传来的任何用户标识；
 * 永不向上抛异常，确保云端等待方立刻得到结构化结果而不是空等超时；不向日志写入正文内容。
 */
@Service
@Slf4j
public class DesktopAssignmentRelayHandler {

    private final MobileAssignmentInboxService inboxService;
    private final LocalIdentityService localIdentityService;

    public DesktopAssignmentRelayHandler(MobileAssignmentInboxService inboxService,
                                         LocalIdentityService localIdentityService) {
        this.inboxService = inboxService;
        this.localIdentityService = localIdentityService;
    }

    private DesktopAssistantRelayService assistants;

    @Autowired(required = false)
    void setAssistants(DesktopAssistantRelayService assistants) {
        this.assistants = assistants;
    }

    /** 本机是否处理手机的助理动作（dev-board#2588）；取件时报给云端，关着时云端不把这些动作发过来。 */
    public boolean assistantsEnabled() {
        return assistants != null && assistants.enabled();
    }

    private RemoteDeviceService remoteDevices;

    @Autowired(required = false)
    void setRemoteDevices(RemoteDeviceService remoteDevices) {
        this.remoteDevices = remoteDevices;
    }

    /** 本机的远程访问（dev-board#1918）：on / off；这个版本没开放时为 null，取件时不报。 */
    public String workbenchCapability() {
        return remoteDevices == null ? null : remoteDevices.capability();
    }

    /** 刚收到、没有耽搁过的请求。 */
    public Map<String, Object> handle(Map<String, Object> request) {
        return handle(request, RelayDeadline.startingNow());
    }

    /**
     * 处理一条中转请求，返回直接回传云端的 body（{ok, data?, error?}）。永不抛异常。
     * 过期的不执行，只读的也不做：手机已经不等了。会改东西的动作在写之前要再 {@link RelayDeadline#check} 一次。
     */
    Map<String, Object> handle(Map<String, Object> request, RelayDeadline deadline) {
        if (request == null) {
            return fail(LangText.of("请求参数无效", "Invalid request"));
        }
        String action = request.get("action") instanceof String s ? s.strip().toUpperCase() : "";
        @SuppressWarnings("unchecked")
        Map<String, Object> params = request.get("params") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        Long localUserId = localIdentityService.localUserId();
        if (localUserId == null) {
            return fail(LangText.of("桌面端尚未初始化本地用户", "Desktop user is not ready"));
        }
        if (deadline.expired()) return DesktopAssistantRelayService.refused(MobileAssistantRelayException.expired());
        // 动作名在签名里，照原样交过去
        if (remoteDevices != null && request.get("action") instanceof String raw && raw.startsWith(RemoteDeviceService.ACTION_PREFIX)) {
            return remoteDevices.handle(raw, params, deadline);
        }
        if (assistants != null && DesktopAssistantRelayService.ACTIONS.contains(action)) {
            return assistants.handle(localUserId, action, params, deadline);
        }
        try {
            Map<String, Object> data = switch (action) {
                case "LIST" -> {
                    Long assistantId = toLong(params.get("assistantId"));
                    if (assistantId != null && assistants != null) assistants.requireOwn(localUserId, assistantId);
                    yield inboxService.listLocal(
                            localUserId,
                            toLong(params.get("projectId")),
                            MobileAssignmentInboxService.normalizeStatusFilter(asString(params.get("status"))),
                            MobileAssignmentInboxService.clampLimit(toInt(params.get("limit"))),
                            assistantId);
                }
                case "DETAIL" -> {
                    Long runId = toLong(params.get("runId"));
                    if (runId == null || runId <= 0) {
                        throw new IllegalArgumentException(LangText.of("这条回报不存在", "This report doesn't exist"));
                    }
                    yield inboxService.getEntryLocal(localUserId, runId);
                }
                case "DECIDE" -> {
                    Long runId = toLong(params.get("runId"));
                    if (runId == null || runId <= 0) {
                        throw new IllegalArgumentException(LangText.of("这条回报不存在", "This report doesn't exist"));
                    }
                    String decision = MobileAssignmentInboxService.normalizeDecision(asString(params.get("decision")));
                    deadline.check();
                    yield inboxService.decideLocal(localUserId, runId, decision);
                }
                default -> null;
            };
            if (data == null) {
                Map<String, Object> unknown = fail(LangText.of("不支持的操作", "Unsupported action"));
                unknown.put("code", MobileAssistantRelayException.UNKNOWN_ACTION);
                return unknown;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("data", data);
            return out;
        } catch (MobileAssistantRelayException e) {
            return DesktopAssistantRelayService.refused(e);
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("桌面端处理手机交办请求失败：action={}, type={}", action, e.getClass().getSimpleName());
            return fail(LangText.of("桌面端处理失败，可稍后重试。", "Desktop failed to handle the request. Try again later."));
        }
    }

    private static Map<String, Object> fail(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message != null && !message.isBlank()
                ? message
                : LangText.of("桌面端处理失败，可稍后重试。", "Desktop failed to handle the request. Try again later."));
        return out;
    }

    private static String asString(Object v) {
        return v instanceof String s ? s : null;
    }

    private static Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(v).strip();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(LangText.of("参数无效", "Invalid parameter"));
        }
    }

    private static Integer toInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            String s = String.valueOf(v).strip();
            return s.isEmpty() ? null : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(LangText.of("参数无效", "Invalid parameter"));
        }
    }
}
