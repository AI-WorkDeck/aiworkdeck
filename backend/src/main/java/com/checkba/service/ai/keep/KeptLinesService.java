// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryDocumentService.KeptPage;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.util.LogSafe;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 「AI 记住的」那一页（dev-board#2816 第四步）：一条一句，改、删、在本案与所有案件之间挪。带着本案名称的不出本案；个人笔记改进了本案的名称，问过律师才挪进本案。 */
@Service
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class KeptLinesService {

    private static final String ALL = "user";
    private static final String HERE = "project";

    private final MemoryDocumentService memory;
    private final KeepAskService asks;
    private final ProjectRepository projects;
    private final ProjectMemberService members;

    public record Line(String space, String path, long revision, String text, LocalDateTime date, boolean writable) {}

    /** matter：开着一个案件，可以有「本案」这一组。 */
    public record Page(boolean matter, List<Line> lines) {}

    /** 哪一条。text、to、date 只在改、挪、撤销删除时用。 */
    public record Target(Long projectId, String space, String path, long revision, String text, String to, LocalDateTime date) {}

    /**
     * here：这句说的是本案，所以留在本案（挪到所有案件时）。
     * askMove：个人笔记里新写进了本案的人和事，还在个人笔记；问律师要不要移到本案（项目成员都能看到），同意了再挪。
     */
    public record Changed(Line line, boolean here, boolean askMove) {
        Changed(Line line, boolean here) {
            this(line, here, false);
        }
    }

    public Page page(Long userId, Long projectId) {
        Long matter = matter(userId, projectId);
        List<MemorySpaceView> spaces = memory.localSpaces(userId, matter);
        return new Page(spaces.stream().anyMatch(s -> HERE.equals(s.scope()) && s.id() != null),
                memory.keptPages(userId, matter).stream().map(KeptLinesService::line).toList());
    }

    public Changed edit(Long userId, Target target) {
        Long matter = matter(userId, target.projectId());
        KeptPage old = find(userId, matter, target);
        String text = target.text() == null ? "" : target.text().replaceAll("\\s+", " ").strip();
        if (text.isEmpty() || text.length() > Math.max(KeepAskService.MAX_LINE, old.text().length())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (text.equals(old.text())) return new Changed(line(old), false);
        Line now = line(old, old.scope(), memory.write(userId, old.spaceId(), old.path(), "# " + text + "\n", old.revision()), text);
        // 个人笔记里新写进本案的人和事：留在个人笔记，不自动移到本案（项目成员都能看到）。问律师，同意了再由「只用在本案」挪过去。
        // 只有自己一个人的案件不问：没人看得到，问了只是多一步；它留在个人笔记，以后加了人也不会被看到。
        boolean ask = matter != null && ALL.equals(old.scope()) && othersIn(userId, matter)
                && writable(userId, matter, HERE).isPresent() && looksHere(userId, matter, text, old.text());
        return new Changed(now, false, ask);
    }

    public Changed move(Long userId, Target target) {
        Long matter = matter(userId, target.projectId());
        KeptPage old = find(userId, matter, target);
        if (matter == null || !ALL.equals(target.to()) && !HERE.equals(target.to())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (target.to().equals(old.scope())) return new Changed(line(old), false);
        if (ALL.equals(target.to()) && onlyHere(userId, matter, old.text(), "")) return new Changed(line(old), true);
        String space = writable(userId, matter, target.to()).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        Optional<KeptPage> there = memory.keptPages(userId, matter).stream().filter(p -> p.spaceId().equals(space) && sameWords(p.text(), old.text())).findFirst();
        if (there.isPresent()) { // 那边已经有这一句
            memory.delete(userId, old.spaceId(), old.path(), old.revision());
            return new Changed(line(there.get()), false);
        }
        return new Changed(line(old, target.to(), memory.moveKept(userId, old, space, "# " + old.text().replaceAll("\\s+", " ") + "\n", old.date()), old.text()), false);
    }

    /** 回撤销时要带回来的版本。 */
    public long delete(Long userId, Target target) {
        KeptPage old = find(userId, matter(userId, target.projectId()), target);
        memory.delete(userId, old.spaceId(), old.path(), old.revision());
        return old.revision() + 1;
    }

    public Line restore(Long userId, Target target) {
        Long matter = matter(userId, target.projectId());
        String space = writable(userId, matter, target.space()).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        memory.restoreKept(userId, space, target.path(), target.revision(), target.date());
        return memory.keptPages(userId, matter).stream().filter(p -> p.spaceId().equals(space) && p.path().equals(target.path())).findFirst()
                .map(KeptLinesService::line).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    /** 只差空白、引号的样子、句末句号才算同一句：这里会删掉一条，别的差别都可能是意思上的。 */
    private static boolean sameWords(String a, String b) {
        return plain(a).equals(plain(b));
    }

    private static String plain(String s) {
        return s.replaceAll("[\\s“”\"「」『』]+", "").replaceAll("[。.]$", "");
    }

    private boolean onlyHere(Long userId, Long matter, String text, String before) {
        try {
            return asks.onlyHereAsked(userId, matter, text.replaceAll("\\s+", " "), before);
        } catch (RuntimeException e) {
            log.warn("The line could not be checked, it stays in the matter: {}", LogSafe.why(e));
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    /** 只是为了要不要问：看不成就不问，字照样改好、留在个人笔记。 */
    private boolean looksHere(Long userId, Long matter, String text, String before) {
        try {
            return asks.onlyHereAsked(userId, matter, text.replaceAll("\\s+", " "), before);
        } catch (RuntimeException e) {
            log.warn("The line could not be checked, it stays personal and nothing is asked: {}", LogSafe.why(e));
            return false;
        }
    }

    /** 案件里除了自己还有别人（所有者或成员）。 */
    private boolean othersIn(Long userId, Long matter) {
        Long owner = projects.findById(matter).map(Project::getUserId).orElse(null);
        return owner != null && !owner.equals(userId)
                || members.getProjectMembers(matter).stream().anyMatch(m -> !userId.equals(m.getUserId()));
    }

    /** 随手对话、独立文件、助理工作区不是案件：只有「所有案件」。 */
    private Long matter(Long userId, Long projectId) {
        if (userId == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return projectId == null || projects.findById(projectId).map(p -> p.isHiddenWorkspace()).orElse(true) ? null : projectId;
    }

    /** 页面上看到的那一版；别处已经改过、删了就是 409，不盖掉别处的字。 */
    private KeptPage find(Long userId, Long matter, Target target) {
        return memory.keptPages(userId, matter).stream()
                .filter(p -> p.scope().equals(target.space()) && p.path().equals(target.path()) && p.revision() == target.revision())
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    private Optional<String> writable(Long userId, Long matter, String scope) {
        return memory.localSpaces(userId, matter).stream().filter(s -> s.scope().equals(scope) && s.id() != null && s.writable()).map(MemorySpaceView::id).findFirst();
    }

    private static Line line(KeptPage p) {
        return new Line(p.scope(), p.path(), p.revision(), p.text(), p.date(), p.writable());
    }

    private static Line line(KeptPage old, String scope, MemoryFileView now, String text) {
        return new Line(scope, now.path(), now.revision(), text, now.updatedAt(), true);
    }
}
