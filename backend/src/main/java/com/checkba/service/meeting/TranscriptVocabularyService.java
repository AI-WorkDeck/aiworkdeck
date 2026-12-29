// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectTranscriptVocabulary;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTranscriptVocabularyRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Hidden C+D preparation only. No controller, model call, upload or claim that a term was sent. */
@Service
@RequiredArgsConstructor
public class TranscriptVocabularyService {
    static final int MAX_TERMS = 100;
    private final ProjectTranscriptVocabularyRepository vocabulary;
    private final ProjectRepository projects;
    private final ProjectFileRepository files;
    private final ProjectMemberService members;
    private final ProjectFileAccessService access;
    private final ProjectFileTextExtractor texts;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;

    public enum Source { MANUAL, MATERIAL, LISTED_COMPANY, TARGET_COMPANY }
    /** Offsets refer to the exact saved extraction, in UTF-16, and are never accepted from a client. */
    public record Term(String id, String text, Source source, Long fileId, String sourceVersion,
                       int start, int end, Long enteredBy, boolean excluded) {}
    public record Preview(List<Term> terms, boolean sendingAvailable) {}

    public Preview preview(Long userId, Long projectId) {
        requireAccess(userId, projectId, false);
        Project project = project(projectId);
        List<Term> result = new ArrayList<>();
        for (Term term : stored(projectId)) {
            if (current(term, project, userId)) result.add(term);
        }
        // New company information follows the same source rule, without creating a new consent prompt.
        company(result, project.getListedCompanyName(), Source.LISTED_COMPANY);
        company(result, project.getTargetCompanyName(), Source.TARGET_COMPANY);
        return new Preview(List.copyOf(result.subList(0, Math.min(MAX_TERMS, result.size()))), false);
    }

    /** Separate explicit entry path: it cannot replace the provenance of an existing candidate. */
    public Term addManual(Long userId, Long projectId, String text, boolean confirmedManual) {
        if (!confirmedManual) throw invalidTerm();
        String value = name(text);
        return save(userId, projectId, new Term(UUID.randomUUID().toString(), value, Source.MANUAL,
                null, null, -1, -1, userId, false));
    }

    /** The lawyer selects a name from a chosen material; no automatic whole-case entity extraction. */
    public Term addFromMaterial(Long userId, Long projectId, Long fileId, String selectedText) throws IOException {
        requireAccess(userId, projectId, true);
        String value = name(selectedText);
        ProjectFile file = material(projectId, fileId, userId);
        String text = texts.extractTextWithoutOcr(file);
        int start = text == null ? -1 : text.indexOf(value);
        if (start < 0) throw invalidTerm();
        Term candidate = new Term(UUID.randomUUID().toString(), value, Source.MATERIAL, fileId,
                fingerprint(file, text), start, start + value.length(), userId, false);
        // Re-extraction and ACL check after the project lock reject edits/revocation during preparation.
        return save(userId, projectId, candidate);
    }

    public void exclude(Long userId, Long projectId, String termId, boolean excluded) {
        transactions.executeWithoutResult(tx -> {
            Project project = lock(userId, projectId);
            ProjectTranscriptVocabulary row = row(projectId);
            List<Term> terms = decode(row);
            Term existing = terms.stream().filter(t -> Objects.equals(t.id(), termId)).findFirst().orElse(null);
            if (existing == null) {
                List<Term> companies = new ArrayList<>();
                company(companies, project.getListedCompanyName(), Source.LISTED_COMPANY);
                company(companies, project.getTargetCompanyName(), Source.TARGET_COMPANY);
                existing = companies.stream().filter(t -> t.id().equals(termId)).findFirst().orElseThrow(TranscriptVocabularyService::invalidTerm);
                terms.add(existing);
            }
            if (!current(existing, project, userId)) throw denied();
            Term old = existing;
            terms.replaceAll(t -> t.id().equals(termId) ? new Term(old.id(), old.text(), old.source(), old.fileId(),
                    old.sourceVersion(), old.start(), old.end(), old.enteredBy(), excluded) : t);
            write(row, terms);
        });
    }

    public void remove(Long userId, Long projectId, String termId) {
        transactions.executeWithoutResult(tx -> {
            lock(userId, projectId);
            ProjectTranscriptVocabulary row = row(projectId);
            List<Term> terms = decode(row);
            terms.removeIf(t -> t.id().equals(termId));
            write(row, terms);
        });
    }

    private Term save(Long userId, Long projectId, Term candidate) {
        return transactions.execute(tx -> {
            Project project = lock(userId, projectId);
            if (!current(candidate, project, userId)) throw denied();
            ProjectTranscriptVocabulary row = row(projectId);
            List<Term> terms = decode(row);
            if (candidate.source() == Source.MANUAL) {
                List<Term> companies = new ArrayList<>();
                company(companies, project.getListedCompanyName(), Source.LISTED_COMPANY);
                company(companies, project.getTargetCompanyName(), Source.TARGET_COMPANY);
                Optional<Term> company = companies.stream().filter(t -> t.text().equals(candidate.text())).findFirst();
                if (company.isPresent() && terms.stream().noneMatch(t -> t.text().equals(candidate.text()))) return company.get();
            }
            // Do not allow an already sourced candidate to be relabelled as manual by dropping its source.
            Optional<Term> existing = terms.stream().filter(t -> t.text().equals(candidate.text())).findFirst();
            if (existing.isPresent()) {
                if (!current(existing.get(), project, userId)) throw denied();
                return existing.get();
            }
            if (terms.size() >= MAX_TERMS) throw new IllegalArgumentException(LangText.of(
                    "案卷名单最多保留 100 个词，请先去掉不需要的词。", "The case list holds up to 100 terms. Remove unneeded terms first."));
            terms.add(candidate);
            write(row, terms);
            return candidate;
        });
    }

    private Project lock(Long userId, Long projectId) {
        requireAccess(userId, projectId, true);
        Project project = projects.lockForImWrite(projectId).orElseThrow(TranscriptVocabularyService::denied);
        requireAccess(userId, projectId, true);
        return project;
    }

    private void requireAccess(Long userId, Long projectId, boolean write) {
        if (userId == null || projectId == null || access.isClient(projectId, userId)
                || !(write ? members.hasWritePermission(projectId, userId) : members.hasReadPermission(projectId, userId)))
            throw denied();
    }

    private Project project(Long id) { return projects.findById(id).orElseThrow(TranscriptVocabularyService::denied); }

    private ProjectFile material(Long projectId, Long fileId, Long userId) {
        if (fileId == null) throw denied();
        ProjectFile file = files.findById(fileId).orElseThrow(TranscriptVocabularyService::denied);
        if (!Objects.equals(file.getProjectId(), projectId) || Boolean.TRUE.equals(file.getIsFolder())
                || !access.canRead(file, userId) || access.aiRefusal(file) != null) throw denied();
        return file;
    }

    private boolean current(Term term, Project project, Long userId) {
        if (term.source() == null) return false;
        return switch (term.source()) {
            case MANUAL -> term.fileId() == null && term.enteredBy() != null;
            case LISTED_COMPANY -> project.getListedCompanyName() != null && term.text().equals(project.getListedCompanyName().strip());
            case TARGET_COMPANY -> project.getTargetCompanyName() != null && term.text().equals(project.getTargetCompanyName().strip());
            case MATERIAL -> {
                try {
                    ProjectFile file = material(project.getId(), term.fileId(), userId);
                    String text = texts.extractTextWithoutOcr(file);
                    yield text != null && Objects.equals(term.sourceVersion(), fingerprint(file, text))
                            && term.start() >= 0 && term.end() <= text.length() && term.end() > term.start()
                            && text.substring(term.start(), term.end()).equals(term.text());
                } catch (IOException | IllegalArgumentException unavailable) { yield false; }
            }
        };
    }

    private static void company(List<Term> terms, String text, Source source) {
        if (text == null || text.isBlank()) return;
        String value;
        try { value = name(text); } catch (IllegalArgumentException invalid) { return; }
        if (terms.stream().anyMatch(t -> t.text().equals(value))) return;
        terms.add(new Term(source.name() + ":" + hash(value), value, source, null, hash(value), -1, -1, null, false));
    }

    private ProjectTranscriptVocabulary row(Long projectId) {
        return vocabulary.findByProjectId(projectId).orElseGet(() -> {
            var row = new ProjectTranscriptVocabulary(); row.setProjectId(projectId); return row;
        });
    }
    private List<Term> stored(Long projectId) { return decode(row(projectId)); }
    private List<Term> decode(ProjectTranscriptVocabulary row) {
        try { return new ArrayList<>(mapper.readValue(row.getTermsJson(), new TypeReference<List<Term>>() {})); }
        catch (Exception e) { throw new IllegalStateException(LangText.of("案卷名单暂时无法读取。", "The case list cannot be read right now."), e); }
    }
    private void write(ProjectTranscriptVocabulary row, List<Term> terms) {
        try { row.setTermsJson(mapper.writeValueAsString(terms)); }
        catch (Exception e) { throw new IllegalStateException(LangText.of("案卷名单暂时无法保存。", "The case list cannot be saved right now."), e); }
        vocabulary.saveAndFlush(row);
    }
    private static String name(String text) {
        String value = text == null ? "" : text.strip();
        if (value.isBlank() || value.length() > 128 || value.codePoints().anyMatch(Character::isISOControl)
                || value.contains("@") || value.codePoints().noneMatch(Character::isLetter)
                || value.codePoints().filter(Character::isDigit).count() >= 7
                || value.matches("[零〇一二三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟元圆角分整正人民币]+")) throw invalidTerm();
        return value;
    }
    private static String fingerprint(ProjectFile file, String text) {
        return hash(file.getId() + "\n" + file.getProjectId() + "\n" + file.getFilePath() + "\n"
                + file.getUpdatedAt() + "\n" + text);
    }
    private static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static IllegalArgumentException invalidTerm() {
        return new IllegalArgumentException(LangText.of("请选择或填写材料中的姓名、公司名等专名。", "Select or enter a name, such as a person or company name."));
    }
    private static IllegalArgumentException denied() {
        return new IllegalArgumentException(LangText.of("暂时无法使用这份案卷名单，请确认案卷和来源材料仍可访问。", "This case list is unavailable. Check access to the case and its source materials."));
    }
}
