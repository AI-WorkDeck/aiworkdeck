// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.account.AccountService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队知识库首页与「已核 / 待核」（dev-board#2472，知识库方案 A）。
 *
 * <p>谁能标已核（GM 2026-12-17 确认）：团队知识库里团队 OWNER/ADMIN 可以标，但永远不能标自己存入的；
 * 个人知识库只有本人，本人可以标。核稿人设置与通知见 dev-board#2470。
 */
@Service
public class VaultReviewService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VaultReviewService.class);
    private static final long TEAM_TTL_MS = 60_000;

    /** 团队范围：成员数、名称、本人角色与账户 id。拿不到时字段为空，界面只写「团队可见」。 */
    public record Team(boolean team, String name, String firmName, int members, String myRole, String me, String myName) {}

    public record NoteMeta(String path, String title, String category, boolean checked, String savedBy,
                           String savedByName, String savedAt, String checkedByName, String checkedAt,
                           String source, Long sourceFileId, Long sourceProjectId, boolean namesReplaced,
                           boolean canCheck, boolean savedByMe, String format) {}

    public record Home(Team team, int total, List<NoteMeta> notes) {}

    private final VaultService vault;
    private final ObjectProvider<AccountService> account;
    private volatile Team cachedTeam;
    private volatile String cachedScope;
    private volatile long cachedAt;
    private volatile Team teamOverride;

    public VaultReviewService(VaultService vault, ObjectProvider<AccountService> account) {
        this.vault = vault;
        this.account = account;
    }

    public Team team() {
        return team(false);
    }

    /** 知识库问答用：上次知道的，不等官网。 */
    Team lastKnownTeam() {
        return team(true);
    }

    private Team team(boolean known) {
        if (teamOverride != null) return teamOverride;
        String scope = vault.scope();
        boolean teamVault = scope.startsWith("team:");
        AccountService acc = account.getIfAvailable();
        String me = acc == null ? null : acc.currentAccountIdOrNull();
        String myName = acc == null ? null : acc.currentDisplayNameOrNull();
        if (!teamVault) return new Team(false, "", "", 1, null, me, myName);
        Team c = scope.equals(cachedScope) ? cachedTeam : null;
        if (c != null && same(c.me(), me) && (known || System.currentTimeMillis() - cachedAt < TEAM_TTL_MS)) return c;
        if (known) return new Team(true, "", "", 0, null, me, myName);
        String name = "";
        String firm = "";
        int members = 0;
        String role = null;
        try {
            long asked = vault.askTeam();
            Map<String, Object> body = acc == null ? null : acc.fetchTeam();
            vault.teamAnswered(asked, TeamAnswer.ofAccount(body), false);
            if (!scope.equals(vault.scope())) return team(false);
            if (body != null) {
                if (body.get("team") instanceof Map<?, ?> t && t.get("name") != null) name = String.valueOf(t.get("name"));
                if (body.get("firm") instanceof Map<?, ?> f && f.get("name") != null) firm = String.valueOf(f.get("name"));
                if (body.get("members") instanceof List<?> l) members = l.size();
                if (body.get("myRole") != null) role = String.valueOf(body.get("myRole"));
            }
        } catch (Exception e) {
            // 离线或未连接：沿用上次的；从没拿到过就只显示「团队可见」，没人能标已核
            log.debug("vault review: team lookup failed: {}", LogSafe.why(e));
            if (c != null && same(c.me(), me)) return c;
        }
        Team t = new Team(true, name, firm, members, role, me, myName);
        cachedTeam = t;
        cachedScope = scope;
        cachedAt = System.currentTimeMillis();
        return t;
    }

    /** 首页：全部笔记及可编辑 Word 范本的分类与状态（按修改时间新到旧）。 */
    public Home home() throws IOException {
        for (int tried = 1; ; tried++) {
            long chosen = vault.selectionNumber();
            Team team = team();
            List<NoteMeta> out = new ArrayList<>();
            List<VaultService.Entry> entries = new ArrayList<>(vault.tree());
            entries.sort((a, b) -> Long.compare(b.modified(), a.modified()));
            for (VaultService.Entry e : entries) {
                if (e.dir()) continue;
                if (VaultLinkIndex.isNote(e.path())) {
                    try {
                        out.add(meta(e.path(), vault.read(e.path()).content(), team));
                    } catch (IOException | RuntimeException ignored) {
                        // 刚被删掉或读不了：这篇不上首页（左栏目录照样有）
                    }
                } else if (isWordDocument(e.path())) {
                    out.add(wordDocMeta(e.path()));
                }
            }
            if (vault.isSelected(chosen)) return new Home(team, out.size(), out);
            if (tried >= VaultService.SELECTION_TRIES) throw VaultService.changed(); // 一直在换：不再重读
        }
    }

    private static boolean isWordDocument(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".docx") || lower.endsWith(".doc");
    }

    private static NoteMeta wordDocMeta(String path) {
        String base = VaultLinkIndex.baseName(path);
        String title = base.replaceFirst("(?i)\\.docx?$", "");
        String format = base.toLowerCase(java.util.Locale.ROOT).endsWith(".docx") ? "docx" : "doc";
        return new NoteMeta(path, title, VaultReview.category(path, Map.of()), false,
                null, null, null, null, null, null, null, null, false, false, false, format);
    }

    public NoteMeta meta(String path) throws IOException {
        return meta(path, vault.read(path).content(), team());
    }

    NoteMeta meta(String path, String content, Team team) {
        Map<String, String> p = VaultReview.props(content);
        String title = VaultLinkIndex.baseName(path).replaceFirst("(?i)\\.md$", "");
        Long fileId = longOrNull(p.get(VaultReview.SOURCE_FILE));
        Long projectId = longOrNull(p.get(VaultReview.SOURCE_PROJECT));
        String savedBy = p.get(VaultReview.SAVED_BY);
        return new NoteMeta(path, title, VaultReview.category(path, p), VaultReview.isChecked(p), savedBy,
                p.get(VaultReview.SAVED_BY_NAME), p.get(VaultReview.SAVED_AT), p.get(VaultReview.CHECKED_BY_NAME),
                p.get(VaultReview.CHECKED_AT), p.get(VaultReview.SOURCE), fileId, projectId,
                "true".equals(p.get(VaultReview.NAMES_REPLACED)),
                VaultReview.canCheck(team.team(), team.myRole(), team.me(), p),
                savedBy != null && savedBy.equals(team.me()), "md");
    }

    /** 标为已核。不允许时抛 forbidden（存入人自己、非管理员、已核过）。 */
    public NoteMeta markChecked(String path) throws IOException {
        long chosen = vault.selectionNumber();
        Team team = team();
        return vault.whileSelected(chosen, () -> markChecked(path, team));
    }

    private NoteMeta markChecked(String path, Team team) throws IOException {
        VaultService.NoteView note = vault.read(path);
        Map<String, String> p = VaultReview.props(note.content());
        if (!VaultReview.canCheck(team.team(), team.myRole(), team.me(), p)) {
            String savedBy = p.get(VaultReview.SAVED_BY);
            boolean self = team.team() && savedBy != null && savedBy.equals(team.me());
            throw new VaultService.VaultException(self ? "self_check" : "forbidden", self
                    ? LangText.of("存入的人不能自己标为已核", "The person who saved a note cannot mark it checked")
                    : LangText.of("只有团队管理员能标为已核", "Only team admins can mark a note checked"));
        }
        Map<String, String> set = new LinkedHashMap<>();
        set.put(VaultReview.REVIEW, VaultReview.CHECKED);
        set.put(VaultReview.CHECKED_BY, team.me());
        set.put(VaultReview.CHECKED_BY_NAME, team.myName());
        set.put(VaultReview.CHECKED_AT, Instant.now().toString());
        String next = VaultReview.withProps(note.content(), set);
        vault.write(note.path(), next, note.revision());
        return meta(note.path(), next, team);
    }

    /** 存入时写上的属性：分类、待核、存入人与时间、来源。 */
    public Map<String, String> savedProps(String category, String source, Long sourceFileId, Long sourceProjectId, String sourceUid,
                                          boolean namesReplaced) {
        Team team = team();
        Map<String, String> set = new LinkedHashMap<>();
        if (category != null && !category.isBlank()) set.put(VaultReview.CATEGORY, category);
        set.put(VaultReview.REVIEW, VaultReview.PENDING);
        if (team.me() != null) set.put(VaultReview.SAVED_BY, team.me());
        if (team.myName() != null) set.put(VaultReview.SAVED_BY_NAME, team.myName());
        set.put(VaultReview.SAVED_AT, Instant.now().toString());
        if (source != null && !source.isBlank()) set.put(VaultReview.SOURCE, source);
        if (sourceFileId != null) set.put(VaultReview.SOURCE_FILE, String.valueOf(sourceFileId));
        if (sourceProjectId != null) set.put(VaultReview.SOURCE_PROJECT, String.valueOf(sourceProjectId));
        if (sourceUid != null) set.put(VaultReview.SOURCE_UID, sourceUid);
        if (namesReplaced) set.put(VaultReview.NAMES_REPLACED, "true");
        return set;
    }

    /** 测试用：换掉团队查询结果。 */
    void setTeamForTest(Team t) {
        teamOverride = t;
    }

    static Long longOrNull(String v) {
        try {
            return v == null || v.isBlank() ? null : Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
