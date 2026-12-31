// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.aigc.VisibleLabelFiles;
import com.checkba.service.aigc.VisibleLabelService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** The visible label on answers and on files the AI makes (dev-board#3062); see {@link VisibleLabelService}. */
@RestController
@RequestMapping("/api/ai/visible-label")
public class VisibleLabelController {

    private final VisibleLabelService labels;
    private final VisibleLabelFiles files;
    private final ProjectMemberService members;

    public VisibleLabelController(VisibleLabelService labels, VisibleLabelFiles files, ProjectMemberService members) {
        this.labels = labels;
        this.files = files;
        this.members = members;
    }

    public record Answer(Boolean off, String termsVersion) {}
    public record Files(Long projectId, Set<Long> fileIds) {}
    public record Copied(String conversationId, Boolean labelled) {}

    @GetMapping
    public ResponseEntity<?> status(@RequestParam(required = false) String conversationId,
                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> ResponseEntity.ok(labels.status(conversationId)));
    }

    @PutMapping
    public ResponseEntity<?> answer(@RequestBody Answer answer, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> answer.off() != null && labels.answer(answer.off(), answer.termsVersion())
                ? ResponseEntity.ok(labels.status(null))
                : ResponseEntity.status(409).body(LangText.of("条款已更新或账户已更换，请再选一次", "The terms or the account changed. Please choose again.")));
    }

    /** Stays on this computer. */
    @PostMapping("/copied")
    public ResponseEntity<?> copied(@RequestBody Copied copied, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> {
            labels.copied(userId, copied.conversationId(), Boolean.TRUE.equals(copied.labelled()));
            return ResponseEntity.noContent().build();
        });
    }

    /** The files the AI made last in this project; see {@link VisibleLabelFiles#made}. */
    @GetMapping("/made")
    public ResponseEntity<?> made(@RequestParam Long projectId, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> members.hasReadPermission(projectId, userId) && !members.isClient(projectId, userId)
                ? ResponseEntity.ok(files.made(projectId, userId)) : forbidden());
    }

    @PostMapping("/made/remove")
    public ResponseEntity<?> removeFromMade(@RequestBody Files chosen, @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return signedIn(sessionId, userId -> chosen.projectId() != null && chosen.fileIds() != null
                && members.hasWritePermission(chosen.projectId(), userId) && !members.isClient(chosen.projectId(), userId)
                ? ResponseEntity.ok(Map.of("files", files.remove(chosen.projectId(), chosen.fileIds(), userId))) : forbidden());
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(403).body(LangText.of("没有这个项目的权限", "No access to this project"));
    }

    private static ResponseEntity<?> signedIn(String sessionId, Function<Long, ResponseEntity<?>> action) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        return userId == null ? ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first")) : action.apply(userId);
    }
}
