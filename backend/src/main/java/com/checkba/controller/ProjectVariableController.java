// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectVariable;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectVariableService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/variables")
public class ProjectVariableController {

    @Autowired
    private ProjectVariableService service;

    @Autowired
    private ProjectMemberService projectMemberService;

    @Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    // 越权校验：此前 getVariables/deleteVariable 无鉴权、saveVariable 允许匿名。
    private Long requireMember(String sessionId, Long projectId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("请先登录");
        if (projectId == null || !projectMemberService.hasReadPermission(projectId, userId)
                || projectMemberService.isClient(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权访问该资源", "You don't have permission to access this resource"));
        }
        return userId;
    }

    /** 新建、改、删变量是写操作：只读成员与客户不行。 */
    private Long requireWriter(String sessionId, Long projectId) {
        Long userId = requireMember(sessionId, projectId);
        if (!projectMemberService.hasWritePermission(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("无权修改该项目", "You don't have permission to change this project"));
        }
        return userId;
    }

    /**
     * 变量的对外形态。字段与 {@link ProjectVariable} 逐一对应，JSON 形状一字不变。
     *
     * <p>为什么不直接回实体：{@code creatorName} 是**写时快照**——建变量那一刻把
     * {@code User.displayName} 抄了一份存进 project_variables，单机模式下抄到的就是中文
     * 哨兵「本机用户」，英文界面照样显示中文（dev-board#351）。同族的读时本地化那一招
     * （{@code LocalIdentityService.displayNameOf}）要落在这个字段上，而实体在 OSIV 会话里
     * 是受管对象：就地改它一旦被 Hibernate 脏检查刷回库，库里存的就成了「Local user」，
     * 中文界面反过来看到英文，是不可逆的数据污染。多一个只读视图，改动只落在出参上。
     * 同族已修的另外几处（/api/auth/me、项目成员、项目列表 managerName）本来就是往新
     * 对象里 put，天然没有这个问题——这里补齐的是唯一一处直接回实体的。
     */
    public record VariableView(
            Long id,
            Long projectId,
            String name,
            String value,
            String variableGroup,
            String resolvedValue,
            String type,
            Long creatorId,
            String creatorName,
            LocalDateTime createdAt,
            LocalDateTime updatedAt) {

        public static VariableView of(ProjectVariable v) {
            return of(v, null);
        }

        static VariableView of(ProjectVariable v, com.checkba.service.account.AccountNames names) {
            return new VariableView(
                    v.getId(),
                    v.getProjectId(),
                    v.getName(),
                    v.getValue(),
                    v.getVariableGroup(),
                    v.getResolvedValue(),
                    v.getType(),
                    v.getCreatorId(),
                    // 库里恒存中文哨兵，按当前界面语言替换；真实用户名一个字都不动
                    com.checkba.service.account.AccountNames.shown(names, v.getCreatorId(), LocalIdentityService.displayNameOf(v.getCreatorName())),
                    v.getCreatedAt(),
                    v.getUpdatedAt());
        }
    }

    private VariableView view(ProjectVariable v) {
        return VariableView.of(v, accountNames);
    }

    @GetMapping("/project/{projectId}")
    public ResponseEntity<List<VariableView>> getVariables(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireMember(sessionId, projectId);
        return ResponseEntity.ok(service.getVariablesByProject(projectId).stream()
                .map(this::view)
                .toList());
    }

    @PostMapping
    public ResponseEntity<?> saveVariable(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody ProjectVariable variable
    ) {
        Long userId = requireWriter(sessionId, variable.getProjectId());
        // 变量库改名会带上原 id（合法）；但 id 必须属于同一个项目，否则 save 会按 id 合并，
        // 把别的项目的变量覆盖并挪进本项目。id 已不存在时按新建处理。
        if (variable.getId() != null) {
            Long ownerProject = service.getProjectIdById(variable.getId());
            if (ownerProject == null) {
                variable.setId(null);
            } else if (!ownerProject.equals(variable.getProjectId())) {
                throw new IllegalArgumentException(LangText.of("无权访问该资源", "You don't have permission to access this resource"));
            }
        }
        variable.setCreatorId(userId);
        if (variable.getCreatorName() == null) {
            String username = AuthController.getUsernameFromSession(sessionId);
            variable.setCreatorName(username != null ? username : "Unknown");
        }
        return ResponseEntity.ok(view(service.createOrUpdateVariable(variable)));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteVariable(
            @PathVariable Long id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireWriter(sessionId, service.getProjectIdById(id));
        service.deleteVariable(id);
        return ResponseEntity.ok().build();
    }
}
