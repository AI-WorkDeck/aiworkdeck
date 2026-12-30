// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.TabularTemplate;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularTemplateRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.extraction.ExtractionColumn;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginBridgeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reusable project/team templates for Tabular Review (dev-board#2574, P2-2).
 *
 * <p>Preserves full column specs (title, prompt, type, choices, guidance, dependsOnColumnIds,
 * outputLanguage, dateFormat, amountFormat) together with table-wide {@code tableInstructions}.
 * Strictly enforces project/team membership boundaries — never leaks templates across unrelated
 * users or tenants, and excludes CLIENT members.
 */
@Service
public class TabularTemplateService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    public static final int MAX_NAME = 120;
    public static final int MAX_DESCRIPTION = 500;
    public static final int MAX_TEMPLATES_PER_PROJECT = 100;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TabularTemplateRepository templates;
    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository memberRepository;
    private final ProjectMemberService memberService;
    private final UserRepository userRepository;

    public TabularTemplateService(TabularTemplateRepository templates,
                                  ProjectRepository projectRepository,
                                  ProjectMemberRepository memberRepository,
                                  ProjectMemberService memberService,
                                  UserRepository userRepository) {
        this.templates = templates;
        this.projectRepository = projectRepository;
        this.memberRepository = memberRepository;
        this.memberService = memberService;
        this.userRepository = userRepository;
    }

    /**
     * Lists templates visible in {@code projectId} for {@code userId}:
     * <ul>
     *   <li>all templates scoped to {@code projectId} (both {@code project} and {@code team});</li>
     *   <li>{@code team}-scoped templates from any other project where {@code userId} is currently an active
     *       non-CLIENT owner/member.</li>
     * </ul>
     */
    public Map<String, Object> listTemplates(String pluginId, Long projectId, Long userId) {
        Set<Long> accessibleProjects = accessibleProjectIds(projectId, userId);
        Map<String, TabularTemplate> merged = new LinkedHashMap<>();

        for (TabularTemplate tpl : templates.findByPluginIdAndProjectIdOrderByUpdatedAtDesc(pluginId, projectId)) {
            merged.put(tpl.getId(), tpl);
        }
        if (!accessibleProjects.isEmpty()) {
            for (TabularTemplate tpl : templates.findByPluginIdAndScopeAndProjectIdInOrderByUpdatedAtDesc(
                    pluginId, TabularTemplate.SCOPE_TEAM, accessibleProjects)) {
                merged.putIfAbsent(tpl.getId(), tpl);
            }
        }

        List<TabularTemplate> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparing(TabularTemplate::getUpdatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));

        List<Map<String, Object>> items = new ArrayList<>(sorted.size());
        for (TabularTemplate tpl : sorted) {
            items.add(toView(tpl, projectId, userId));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("templates", items);
        out.put("currentUserId", userId);
        return out;
    }

    /** Creates or updates a reusable template from a table's columns & tableInstructions. */
    @Transactional
    public Map<String, Object> saveTemplate(String pluginId, Long projectId, Long userId, Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String name = cleanText(b.get("name"), MAX_NAME);
        if (name.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("模板名称不能为空", "Template name is required"));
        }
        String description = cleanText(b.get("description"), MAX_DESCRIPTION);
        String scope = normalizeScope(b.get("scope"));
        String tableInstructions = ExtractionColumn.normalizeTableInstructions(b.get("tableInstructions"));

        List<ExtractionColumn> parsedCols = ExtractionColumn.parseAll(b.get("columns"), tableInstructions);
        List<Map<String, Object>> sanitizedCols = sanitizeColumnsForTemplate(parsedCols, scope);

        String existingId = b.get("id") instanceof String s ? s.trim() : "";
        LocalDateTime now = LocalDateTime.now();
        String actorName = resolveDisplayName(userId);
        TabularTemplate entity;

        if (!existingId.isEmpty()) {
            entity = templates.findById(existingId)
                    .filter(t -> pluginId.equals(t.getPluginId()))
                    .orElseThrow(() -> PluginBridgeException.notFound(LangText.of("模板不存在", "Template not found")));
            if (!canManage(entity, userId)) {
                throw PluginBridgeException.denied(LangText.of("无权修改此模板", "You do not have permission to edit this template"));
            }
        } else {
            if (templates.countByPluginIdAndProjectId(pluginId, projectId) >= MAX_TEMPLATES_PER_PROJECT) {
                throw PluginBridgeException.quota(LangText.of("当前项目最多保存 " + MAX_TEMPLATES_PER_PROJECT + " 个模板",
                        "At most " + MAX_TEMPLATES_PER_PROJECT + " templates per project"));
            }
            entity = new TabularTemplate();
            entity.setId(Ulid.next());
            entity.setPluginId(pluginId);
            entity.setProjectId(projectId);
            entity.setCreatedBy(userId);
            entity.setCreatedByName(actorName);
            entity.setCreatedAt(now);
        }

        entity.setScope(scope);
        entity.setName(name);
        entity.setDescription(description.isEmpty() ? null : description);
        entity.setTableInstructions(tableInstructions.isEmpty() ? null : tableInstructions);
        entity.setColumnsJson(writeJson(sanitizedCols));
        entity.setUpdatedBy(userId);
        entity.setUpdatedByName(actorName);
        entity.setUpdatedAt(now);

        TabularTemplate saved = templates.save(entity);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template", toView(saved, projectId, userId));
        return out;
    }

    /** Deletes a saved template (creator or originating project OWNER/ADMIN only). */
    @Transactional
    public Map<String, Object> deleteTemplate(String pluginId, Long userId, String templateId) {
        if (templateId == null || templateId.isBlank()) {
            throw PluginBridgeException.invalid(LangText.of("缺少模板 ID", "Missing template id"));
        }
        TabularTemplate entity = templates.findById(templateId.trim())
                .filter(t -> pluginId.equals(t.getPluginId()))
                .orElseThrow(() -> PluginBridgeException.notFound(LangText.of("模板不存在", "Template not found")));
        if (!canManage(entity, userId)) {
            throw PluginBridgeException.denied(LangText.of("无权删除此模板", "You do not have permission to delete this template"));
        }
        templates.delete(entity);
        return Map.of("deleted", true, "id", entity.getId());
    }

    private List<Map<String, Object>> sanitizeColumnsForTemplate(List<ExtractionColumn> cols, String scope) {
        List<Map<String, Object>> list = new ArrayList<>(cols.size());
        Set<String> ids = new LinkedHashSet<>();
        for (ExtractionColumn c : cols) ids.add(c.id());
        for (int i = 0; i < cols.size(); i++) {
            ExtractionColumn c = cols.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("title", c.title());
            m.put("prompt", c.prompt());
            m.put("type", c.type());
            m.put("order", i);
            if (!c.choices().isEmpty()) m.put("choices", c.choices());
            if (c.guidance() != null && !c.guidance().isEmpty()) m.put("guidance", c.guidance());
            if (!c.dependsOn().isEmpty()) {
                List<String> validDeps = c.dependsOn().stream().filter(ids::contains).toList();
                if (!validDeps.isEmpty()) m.put("dependsOnColumnIds", validDeps);
            }
            // Playbook file IDs are project-local; only keep them for project-scoped templates.
            if (TabularTemplate.SCOPE_PROJECT.equals(scope) && c.playbookFileId() != null) {
                m.put("playbookFileId", String.valueOf(c.playbookFileId()));
            }
            if (c.outputLanguage() != null) m.put("outputLanguage", c.outputLanguage());
            if (c.dateFormat() != null) m.put("dateFormat", c.dateFormat());
            if (c.amountFormat() != null) m.put("amountFormat", c.amountFormat());
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> toView(TabularTemplate tpl, Long currentProjectId, Long userId) {
        List<Map<String, Object>> cols = readColumns(tpl.getColumnsJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", tpl.getId());
        m.put("projectId", tpl.getProjectId());
        m.put("sameProject", Objects.equals(tpl.getProjectId(), currentProjectId));
        m.put("scope", tpl.getScope());
        m.put("name", tpl.getName());
        m.put("description", tpl.getDescription() == null ? "" : tpl.getDescription());
        m.put("tableInstructions", tpl.getTableInstructions() == null ? "" : tpl.getTableInstructions());
        m.put("columns", cols);
        m.put("columnCount", cols.size());
        m.put("createdBy", tpl.getCreatedBy());
        m.put("createdByName", com.checkba.service.account.AccountNames.shown(accountNames, tpl.getCreatedBy(),
                tpl.getCreatedByName() == null ? "" : LocalIdentityService.displayNameOf(tpl.getCreatedByName())));
        m.put("updatedBy", tpl.getUpdatedBy());
        m.put("updatedByName", com.checkba.service.account.AccountNames.shown(accountNames, tpl.getUpdatedBy(),
                tpl.getUpdatedByName() == null ? "" : LocalIdentityService.displayNameOf(tpl.getUpdatedByName())));
        m.put("createdAt", iso(tpl.getCreatedAt()));
        m.put("updatedAt", iso(tpl.getUpdatedAt()));
        m.put("canManage", canManage(tpl, userId));
        return m;
    }

    private boolean canManage(TabularTemplate tpl, Long userId) {
        if (tpl == null || userId == null) return false;
        Long pid = tpl.getProjectId();
        if (pid == null || memberService.isClient(pid, userId)) return false;
        Project p = projectRepository.findById(pid).orElse(null);
        if (p != null && Objects.equals(p.getUserId(), userId)) return true;
        ProjectMember pm = memberRepository.findByProjectIdAndUserId(pid, userId).orElse(null);
        if (pm == null || (pm.getRole() != null && pm.getRole().startsWith("CLIENT"))) return false;
        if ("ADMIN".equals(pm.getRole())) return true;
        return Objects.equals(tpl.getCreatedBy(), userId);
    }

    private Set<Long> accessibleProjectIds(Long currentProjectId, Long userId) {
        Set<Long> ids = new LinkedHashSet<>();
        if (currentProjectId != null) ids.add(currentProjectId);
        if (userId == null) return ids;
        for (Project p : projectRepository.findByUserIdOrderByCreatedAtDesc(userId)) {
            if (p.getId() != null) ids.add(p.getId());
        }
        for (ProjectMember pm : memberRepository.findByUserId(userId)) {
            if (pm.getProjectId() == null) continue;
            if (pm.getRole() != null && pm.getRole().startsWith("CLIENT")) continue;
            ids.add(pm.getProjectId());
        }
        return ids;
    }

    private String resolveDisplayName(Long userId) {
        if (userId == null) return "";
        return userRepository.findById(userId)
                .map(u -> displayNameOf(u, userId))
                .orElseGet(() -> com.checkba.service.account.AccountNames.shown(accountNames, userId, "User #" + userId));
    }

    private static String displayNameOf(User u, Long fallbackId) {
        if (u != null && u.getDisplayName() != null && !u.getDisplayName().isBlank()) {
            return LocalIdentityService.displayNameOf(u.getDisplayName());
        }
        if (u != null && u.getUsername() != null && !u.getUsername().isBlank()) {
            return u.getUsername();
        }
        return fallbackId == null ? "" : "User #" + fallbackId;
    }

    private static String normalizeScope(Object raw) {
        if (raw instanceof String s) {
            String v = s.trim().toLowerCase(Locale.ROOT);
            if (TabularTemplate.SCOPE_PROJECT.equals(v)) return TabularTemplate.SCOPE_PROJECT;
            if (TabularTemplate.SCOPE_TEAM.equals(v)) return TabularTemplate.SCOPE_TEAM;
        }
        return TabularTemplate.SCOPE_TEAM;
    }

    private static String cleanText(Object raw, int max) {
        if (raw == null) return "";
        if (!(raw instanceof String s)) {
            throw PluginBridgeException.invalid(LangText.of("字段必须是字符串", "Field must be a string"));
        }
        String t = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static String writeJson(Object obj) {
        try {
            return JSON.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize template columns", e);
        }
    }

    private static List<Map<String, Object>> readColumns(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String iso(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toString();
    }
}
