// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.DocInsightEntity;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.RememberedAiMark;
import com.checkba.repository.ProjectFileRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 同一位置的重复登记并成一条（dev-board#3044）：留最早那条，编号不变；其余几条的标记和设置并进来，
 * 指向它们的引用改指到留下的那条。哪些表改指、哪些不改，都登记在这里，
 * {@code DuplicateFileRowsTest} 对着全部实体核对，新加的引用字段不登记就过不了。
 * 字段名里看不出来、写在 JSON 里的有四处：表格文档的键和值、{@code TabularBatchSnapshot.beforeJson}、
 * {@code DocInsightEntity.retrievalJson}、{@code MeetingTranscriptAttempt.termsJson}，由下面 moveIn 开头的几个方法改指。
 * 案卷名单（{@code ProjectTranscriptVocabulary.termsJson}）不改：词条的校验值里含文件编号，改了也要律师重新选。
 */
@Slf4j
@Component
public class DuplicateFileRows {
    /** {@code dropped} 并入 {@code kept}。 */
    public record Joined(ProjectFile kept, ProjectFile dropped) {}

    /** 直接改指：实体.字段，存的是 project_file.id（附件那张表存成了字符串）。 */
    static final List<String> BY_ID = List.of(
            "ProjectAiMessageAttachment.fileId", "MemoryEntry.sourceFileId", "ProjectTask.fileId", "EvidenceLink.docFileId",
            "DocInsightFinding.docFileId", "DocInsightRun.docFileId", "DocInsightEntity.docFileId", "ContractReviewRun.docFileId",
            "PendingRevision.fileId", "ProjectFileReview.fileId", "ExtractionCell.playbookFileId", "TabularCellComment.fileId",
            "TabularAuditEvent.fileId", "MeetingRecording.audioFileId", "ShareholderMeetingCheck.noticeFileId",
            "ShareholderMeetingCheck.resolutionFileId", "ShareholderMeetingCheck.templateFileId",
            "ShareholderMeetingCheck.workpaperFolderId", "DdItem.exampleFileId", "DdItem.uploadedFileId",
            "DdMaterialMirror.localFileId", "ConversationFileChange.fileId", "ImageAssetGeneration.outputFileId",
            "ImageAssetGeneration.parentFolderId", "AssistantAssignmentRun.outputFileId", "AssistantAssignmentRun.targetFileId",
            "MobileCloudReceipt.fileId", "RememberedAiMark.redactedFileId", "ProjectFile.aiRedactedFileId",
            "ProjectFile.sensitiveRecoveryFileId", "ProjectFile.parentId");
    /** 一份文件在一处只许有一条：两条都有时留 kept 已有的，去掉另一条。值是唯一键里的其余字段。 */
    static final Map<String, List<String>> ONE_PER_FILE = Map.of(
            "ExtractionCell.fileId", List.of("pluginId", "projectId", "tableRef", "columnId"),
            "ExtractionFile.fileId", List.of("runId"),
            "FileTag.fileId", List.of("tagId"),
            "FileVariable.fileId", List.of("name"),
            "ProjectTaskFile.fileId", List.of("taskId"),
            "TabularRowAssignment.fileId", List.of("pluginId", "projectId", "tableRef"),
            "EvidenceLinkTarget.fileId", List.of("linkId", "locatorHash"));
    /** 按 uid 指过来的。 */
    static final List<String> BY_UID = List.of("ImAttachment.sourceFileUid", "MobileCloudReceipt.fileUid");
    /** 一个字段里存一串 id：「1,2,3」或「[1,2,3]」。 */
    static final List<String> ID_LISTS = List.of("ShareholderMeetingCheck.voteResultFileIds", "ShareholderMeetingCheck.otherFileIds",
            "DdSubmission.fileIdsJson", "DocFileLink.fileIdsJson", "ExtractionFile.groupFileIds",
            "ProjectFile.transcriptRecordings");
    /** 不改的，各有原因。 */
    static final Map<String, String> LEFT = Map.ofEntries(
            Map.entry("ProjectFileTextCache.fileId", "去掉那条的缓存随它删掉，留下那条有自己的"),
            Map.entry("ProjectFile.wpsFileId", "文件自己的编号，由 mergeFields 合并"),
            Map.entry("DocFileLink.docWpsFileId", "存的是 WPS 编号，两条编号不同时另行改指"),
            Map.entry("MobileFileBackup.fileId", "别的设备上的编号"),
            Map.entry("MobileTransferRequest.remoteFileId", "手机端的编号"),
            Map.entry("TencentMeetingRecord.recordFileId", "腾讯会议的编号"),
            Map.entry("TencentMeetingDeletion.recordFileId", "腾讯会议的编号"),
            Map.entry("MobileCaptureRemoval.fileId", "删除流水，崩溃恢复时要与 uid、路径一起核对"),
            Map.entry("MobileCaptureRemoval.fileUid", "同上"),
            Map.entry("MeetingTranscriptOriginal.audioFileId", "只写一次的原始留档"),
            Map.entry("AssistantAssignmentSeenFile.fileUid", "「处理过」的记录，留下那条按内容哈希仍认得"),
            Map.entry("HandDeletedFile.fileUid", "律师亲手删除的记录"),
            Map.entry("RememberedAiMark.fileUid", "退回旧版本时按旧 uid 接回标记"));

    private static final String TABLES_PLUGIN = "tabular-review";
    private static final int CHUNK = 500;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    @PersistenceContext
    private EntityManager em;

    /** 留哪条：最早的。 */
    public static final Comparator<ProjectFile> OLDEST_FIRST = Comparator.comparing(ProjectFile::getId);

    /**
     * 把 {@code dropped} 的标记和设置并进 {@code kept} 并写库。「不给 AI 看」任一条有就有，律师标的压过推测的。
     * 标记时间：并之前有一条 AI 还读得到，对话就可能一直读到现在，按现在算；否则取最晚的那个。
     * 客户可见要每一条都可见才保留：有一条不可见，可能就是律师撤回过，不能替律师重新开给客户。
     */
    public static void mergeFields(ProjectFileRepository files, ProjectFile kept, List<ProjectFile> dropped) {
        List<ProjectFile> all = new ArrayList<>(List.of(kept));
        all.addAll(dropped);
        all.sort(OLDEST_FIRST);
        List<ProjectFile> marked = all.stream().filter(ProjectFileAccessService::isAiMarked)
                .sorted(Comparator.comparing(f -> Boolean.TRUE.equals(f.getAiBlockGuessed()))).toList();
        if (!marked.isEmpty()) {
            LocalDateTime at = marked.size() < all.size() ? LocalDateTime.now()
                    : marked.stream().map(ProjectFile::getAiBlockedAt).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
            Long copy = marked.stream().map(ProjectFile::getAiRedactedFileId).filter(Objects::nonNull).findFirst().orElse(null);
            kept.setAiBlockGuessed(marked.get(0).getAiBlockGuessed());
            kept.setAiBlocked(true);
            kept.setAiBlockedAt(at);
            kept.setAiRedactedFileId(copy);
            ProjectFileAccessService.storeAiBlock(kept, files);
        } else if (kept.getAiBlocked() == null && all.stream().anyMatch(f -> f.getAiBlocked() != null)) {
            kept.setAiBlocked(false); // 律师改回过「可以给 AI 看」，不再推测
            ProjectFileAccessService.storeAiBlock(kept, files);
        }
        ProjectFileAccessService.mergeSources(kept, dropped, files);
        long visible = all.stream().filter(ProjectFile::getClientVisible).count();
        if (visible > 0 && visible < all.size()) {
            kept.setClientVisible(false);
            log.warn("重复登记的「给客户看」不一致，已按不可见处理: projectId={}, fileId={}", kept.getProjectId(), kept.getId());
        }
        for (ProjectFile f : all) {
            if (Boolean.TRUE.equals(f.getSensitiveMapping())) kept.setSensitiveMapping(true);
            if (kept.getSensitiveRecoveryFileId() == null) kept.setSensitiveRecoveryFileId(f.getSensitiveRecoveryFileId());
            if (kept.getMetaJson() == null || kept.getMetaJson().isBlank()) kept.setMetaJson(f.getMetaJson());
            if (kept.getWpsFileId() == null || kept.getWpsFileId().isBlank()) kept.setWpsFileId(f.getWpsFileId());
        }
        files.save(kept);
    }

    /** 已经读进内存的行里，指向被去掉那条的也改过来，免得之后保存时又写回去。 */
    static void repointLoaded(Collection<ProjectFile> rows, List<Joined> joined) {
        Map<Long, Long> to = ids(joined);
        for (ProjectFile f : rows) {
            f.setParentId(to.getOrDefault(f.getParentId(), f.getParentId()));
            f.setAiRedactedFileId(to.getOrDefault(f.getAiRedactedFileId(), f.getAiRedactedFileId()));
            f.setSensitiveRecoveryFileId(to.getOrDefault(f.getSensitiveRecoveryFileId(), f.getSensitiveRecoveryFileId()));
            if (f.getTranscriptRecordings() != null) f.setTranscriptRecordings(mapIds(f.getTranscriptRecordings(), to));
        }
    }

    /** 并进去的那条自己后来又并给了别的行：直接指到最后留下的。 */
    private static List<Joined> settled(List<Joined> joined) {
        Map<Long, ProjectFile> to = new HashMap<>();
        for (Joined j : joined) to.put(j.dropped().getId(), j.kept());
        return joined.stream().map(j -> {
            ProjectFile kept = j.kept();
            while (to.containsKey(kept.getId())) kept = to.get(kept.getId());
            return new Joined(kept, j.dropped());
        }).toList();
    }

    private static Map<Long, Long> ids(List<Joined> joined) {
        Map<Long, Long> to = new LinkedHashMap<>();
        for (Joined j : joined) to.put(j.dropped().getId(), j.kept().getId());
        return to;
    }

    /** 把指向被去掉那几条的引用全部改指到留下的那条。与去掉它们在同一事务里做。 */
    @Transactional
    public void repoint(List<Joined> pairs) {
        if (pairs.isEmpty()) return;
        List<Joined> joined = settled(pairs);
        em.flush();
        Map<Long, Long> to = ids(joined);
        for (String ref : BY_ID) {
            if (ref.equals("ProjectAiMessageAttachment.fileId")) {
                Map<Object, Object> text = new LinkedHashMap<>();
                to.forEach((from, kept) -> text.put(from.toString(), kept.toString()));
                move(ref, text);
            } else move(ref, new LinkedHashMap<>(to));
        }
        ONE_PER_FILE.forEach((ref, key) -> moveOnePerFile(ref, key, to));
        Map<Object, Object> uids = new LinkedHashMap<>();
        for (Joined j : joined) {
            if (j.dropped().getUid() != null && j.kept().getUid() != null) uids.put(j.dropped().getUid(), j.kept().getUid());
        }
        for (String ref : BY_UID) move(ref, uids);
        for (String ref : ID_LISTS) moveInLists(ref, to);
        for (List<Long> some : chunks(to.keySet())) {
            em.createQuery("delete from ProjectFileTextCache c where c.fileId in :ids").setParameter("ids", some).executeUpdate();
        }
        Set<Long> projects = new LinkedHashSet<>();
        for (Joined j : joined) projects.add(j.kept().getProjectId());
        moveInTables(projects, to);
        moveInTableSnapshots(projects, to);
        moveInRetrievals(projects, to);
        moveInTranscriptNames(projects, to);
        for (Joined j : joined) {
            String from = j.dropped().getWpsFileId();
            String kept = j.kept().getWpsFileId();
            if (from != null && !from.isBlank() && kept != null && !kept.equals(from)) {
                em.createQuery("update DocFileLink l set l.docWpsFileId = :kept where l.docWpsFileId = :from and l.projectId = :project")
                        .setParameter("kept", kept).setParameter("from", from)
                        .setParameter("project", j.kept().getProjectId()).executeUpdate();
            }
        }
    }

    /** 物理删掉的行在旧版本里还有：退回那个版本时按 uid 把标记接回来。 */
    @Transactional
    public void rememberMarks(List<Joined> joined) {
        for (Joined j : joined) {
            ProjectFile gone = j.dropped();
            if (gone.getUid() == null || Boolean.TRUE.equals(gone.getIsFolder()) || gone.getFilePath() == null
                    || !ProjectFileAccessService.isKeptFromAi(j.kept())) continue;
            RememberedAiMark mark = new RememberedAiMark();
            mark.setProjectId(gone.getProjectId());
            mark.setFilePath(gone.getFilePath());
            mark.setFileUid(gone.getUid());
            mark.setBlockedAt(j.kept().getAiBlockedAt());
            mark.setRedactedFileId(j.kept().getAiRedactedFileId());
            em.persist(mark);
        }
    }

    private static String entity(String ref) { return ref.substring(0, ref.indexOf('.')); }

    private static String field(String ref) { return ref.substring(ref.indexOf('.') + 1); }

    private static <T> List<List<T>> chunks(Collection<T> values) {
        List<T> all = new ArrayList<>(values);
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i += CHUNK) out.add(all.subList(i, Math.min(i + CHUNK, all.size())));
        return out;
    }

    /** 被去掉的那几条里，这个字段真的指着的。先查一次，免得上千条重复时逐条空跑。 */
    private List<Object> hit(String ref, Collection<?> from) {
        List<Object> out = new ArrayList<>();
        for (List<?> some : chunks(from)) {
            out.addAll(em.createQuery("select distinct e." + field(ref) + " from " + entity(ref) + " e where e." + field(ref) + " in :ids", Object.class)
                    .setParameter("ids", some).getResultList());
        }
        return out;
    }

    private void move(String ref, Map<Object, Object> to) {
        for (Object from : hit(ref, to.keySet())) {
            em.createQuery("update " + entity(ref) + " e set e." + field(ref) + " = :kept where e." + field(ref) + " = :from")
                    .setParameter("kept", to.get(from)).setParameter("from", from).executeUpdate();
        }
    }

    private void moveOnePerFile(String ref, List<String> key, Map<Long, Long> to) {
        boolean cells = ref.equals("ExtractionCell.fileId");
        String columns = String.join(", ", key.stream().map(k -> "e." + k).toList()) + (cells ? ", e.verified" : "");
        for (Object from : hit(ref, to.keySet())) {
            Map<List<Object>, Object[]> there = new HashMap<>();
            for (Object[] row : rowsOf(ref, columns, to.get(from))) there.put(key(row, key.size()), row);
            for (Object[] row : rowsOf(ref, columns, from)) {
                Object[] twin = there.get(key(row, key.size()));
                Object surplus = twin == null ? null : row[0];
                // 律师核对过的单元格不能让给没核对过的
                if (twin != null && cells && Boolean.TRUE.equals(row[row.length - 1]) && !Boolean.TRUE.equals(twin[twin.length - 1])) surplus = twin[0];
                if (surplus != null) {
                    em.createQuery("delete from " + entity(ref) + " e where e.id = :id").setParameter("id", surplus).executeUpdate();
                }
                if (row[0].equals(surplus)) continue;
                em.createQuery("update " + entity(ref) + " e set e." + field(ref) + " = :kept where e.id = :id")
                        .setParameter("kept", to.get(from)).setParameter("id", row[0]).executeUpdate();
                there.put(key(row, key.size()), row);
            }
        }
    }

    private List<Object[]> rowsOf(String ref, String columns, Object fileId) {
        return em.createQuery("select e.id, " + columns + " from " + entity(ref) + " e where e." + field(ref) + " = :id order by e.id", Object[].class)
                .setParameter("id", fileId).getResultList();
    }

    private static List<Object> key(Object[] row, int size) { return Arrays.asList(row).subList(1, 1 + size); }

    private void moveInLists(String ref, Map<Long, Long> to) {
        for (Object[] row : em.createQuery("select e.id, e." + field(ref) + " from " + entity(ref) + " e where e." + field(ref) + " is not null", Object[].class).getResultList()) {
            String moved = mapIds((String) row[1], to);
            if (moved.equals(row[1])) continue;
            em.createQuery("update " + entity(ref) + " e set e." + field(ref) + " = :ids where e.id = :id")
                    .setParameter("ids", moved).setParameter("id", row[0]).executeUpdate();
        }
    }

    static String mapIds(String list, Map<Long, Long> to) {
        Set<String> out = new LinkedHashSet<>();
        boolean changed = false;
        Matcher number = NUMBER.matcher(list);
        while (number.find()) {
            Long kept = number.group().length() > 18 ? null : to.get(Long.parseLong(number.group()));
            changed |= kept != null;
            out.add(kept == null ? number.group() : kept.toString());
        }
        if (!changed) return list;
        String joined = String.join(",", out);
        return list.strip().startsWith("[") ? "[" + joined + "]" : joined;
    }

    /** 表格审阅的行、列与律师改过的格子存在插件文档里，键是 row:&lt;文件&gt; 和 rv:&lt;文件&gt;:&lt;列&gt;。 */
    private void moveInTables(Set<Long> projects, Map<Long, Long> to) {
        List<String> docs = em.createQuery("select d.id from PluginDoc d where d.pluginId = :plugin and d.projectId in :projects", String.class)
                .setParameter("plugin", TABLES_PLUGIN).setParameter("projects", projects).getResultList();
        for (String doc : docs) moveInTable(doc, to);
    }

    private void moveInTable(String doc, Map<Long, Long> to) {
        List<Object[]> entries = em.createQuery("select e.id, e.entryKey, e.entryValue from PluginDocEntry e where e.docId = :doc order by e.id", Object[].class)
                .setParameter("doc", doc).getResultList();
        Set<String> keys = new HashSet<>();
        for (Object[] e : entries) keys.add((String) e[1]);
        int removed = 0;
        long size = 0;
        boolean changed = false;
        for (Object[] e : entries) {
            String key = (String) e[1];
            String value = (String) e[2];
            String newKey = tableKey(key, to);
            long before = key.length() + (value == null ? 0 : value.length());
            if (!newKey.equals(key) && !keys.add(newKey)) {
                em.createQuery("delete from PluginDocEntry e where e.id = :id").setParameter("id", e[0]).executeUpdate();
                removed++;
                size -= before;
                changed = true;
                continue;
            }
            String newValue = tableValue(value, to);
            if (newKey.equals(key) && Objects.equals(newValue, value)) continue;
            em.createQuery("update PluginDocEntry e set e.entryKey = :key, e.entryValue = :value, e.version = e.version + 1 where e.id = :id")
                    .setParameter("key", newKey).setParameter("value", newValue).setParameter("id", e[0]).executeUpdate();
            size += newKey.length() + (newValue == null ? 0 : newValue.length()) - before;
            changed = true;
        }
        if (!changed) return;
        em.createQuery("update PluginDoc d set d.version = d.version + 1, d.entryCount = d.entryCount - :removed, d.sizeChars = d.sizeChars + :size where d.id = :doc")
                .setParameter("removed", removed).setParameter("size", size).setParameter("doc", doc).executeUpdate();
    }

    /** 表格批量操作的「变更前」：撤销时按键 rv:&lt;文件&gt;:&lt;列&gt; 写回，键不改指就会写到已经去掉的那一行。 */
    private void moveInTableSnapshots(Set<Long> projects, Map<Long, Long> to) {
        List<String> ids = em.createQuery("select s.id from TabularBatchSnapshot s where s.pluginId = :plugin and s.projectId in :projects", String.class)
                .setParameter("plugin", TABLES_PLUGIN).setParameter("projects", projects).getResultList();
        for (String id : ids) {
            String before = em.createQuery("select s.beforeJson from TabularBatchSnapshot s where s.id = :id", String.class)
                    .setParameter("id", id).getSingleResult();
            String now = snapshotCells(before, to);
            if (now.equals(before)) continue;
            em.createQuery("update TabularBatchSnapshot s set s.beforeJson = :now where s.id = :id")
                    .setParameter("now", now).setParameter("id", id).executeUpdate();
        }
    }

    private static String snapshotCells(String json, Map<Long, Long> to) {
        try {
            if (!(JSON.readTree(json) instanceof ObjectNode cells)) return json;
            Set<String> own = new HashSet<>();
            cells.fieldNames().forEachRemaining(own::add);
            ObjectNode out = JSON.createObjectNode();
            boolean changed = false;
            for (Map.Entry<String, JsonNode> cell : cells.properties()) {
                String key = tableKey(cell.getKey(), to);
                boolean moved = !key.equals(cell.getKey());
                changed |= moved;
                if (moved && (own.contains(key) || out.has(key))) continue; // 与 moveInTable 一致：留下的那行已有的为准
                JsonNode value = cell.getValue();
                String text = value.isObject() ? value.toString() : null;
                String now = tableValue(text, to);
                if (!Objects.equals(text, now)) {
                    value = JSON.readTree(now);
                    changed = true;
                }
                out.set(key, value);
            }
            return changed ? JSON.writeValueAsString(out) : json;
        } catch (JsonProcessingException notJson) {
            return json;
        }
    }

    /** 「解析」里提到的本项目另一份文件：窗格按 retrievalJson 里的 fileId 打开它。 */
    private void moveInRetrievals(Set<Long> projects, Map<Long, Long> to) {
        List<Object[]> rows = em.createQuery("select e.id, e.retrievalJson from DocInsightEntity e where e.projectId in :projects and e.kind = :kind and e.retrievalJson is not null", Object[].class)
                .setParameter("projects", projects).setParameter("kind", DocInsightEntity.KIND_DOC).getResultList();
        for (Object[] row : rows) {
            String now = tableValue((String) row[1], to);
            if (now.equals(row[1])) continue;
            em.createQuery("update DocInsightEntity e set e.retrievalJson = :now where e.id = :id")
                    .setParameter("now", now).setParameter("id", row[0]).executeUpdate();
        }
    }

    /** 转写时用过哪些材料里的名字：材料的编号找不到，转写稿和由它写成的文件就一直不给 AI 和客户看。 */
    private void moveInTranscriptNames(Set<Long> projects, Map<Long, Long> to) {
        List<Object[]> rows = em.createQuery("select a.id, a.termsJson from MeetingTranscriptAttempt a where a.projectId in :projects and a.termsJson <> '[]'", Object[].class)
                .setParameter("projects", projects).getResultList();
        for (Object[] row : rows) {
            String now = termFiles((String) row[1], to);
            if (now.equals(row[1])) continue;
            em.createQuery("update MeetingTranscriptAttempt a set a.termsJson = :now where a.id = :id")
                    .setParameter("now", now).setParameter("id", row[0]).executeUpdate();
        }
    }

    private static String termFiles(String json, Map<Long, Long> to) {
        try {
            if (!(JSON.readTree(json) instanceof ArrayNode terms)) return json;
            boolean changed = false;
            for (JsonNode term : terms) {
                Long kept = keptId(term.get("fileId"), to);
                if (kept == null) continue;
                ((ObjectNode) term).put("fileId", kept);
                changed = true;
            }
            return changed ? JSON.writeValueAsString(terms) : json;
        } catch (JsonProcessingException notJson) {
            return json;
        }
    }

    private static String tableKey(String key, Map<Long, Long> to) {
        String[] parts = key.split(":", 3);
        if (parts.length < 2 || !(parts[0].equals("row") || parts[0].equals("rv")) || !parts[1].matches("\\d{1,18}")) return key;
        Long kept = to.get(Long.parseLong(parts[1]));
        if (kept == null) return key;
        parts[1] = kept.toString();
        return String.join(":", parts);
    }

    private static String tableValue(String value, Map<Long, Long> to) {
        if (value == null || !(value.contains("\"fileId\"") || value.contains("\"groupFileIds\"") || value.contains("\"playbookFileId\""))) return value;
        try {
            if (!(JSON.readTree(value) instanceof ObjectNode node)) return value;
            boolean changed = false;
            for (String name : List.of("fileId", "playbookFileId")) {
                Long kept = keptId(node.get(name), to);
                if (kept == null) continue;
                if (node.get(name).isTextual()) node.put(name, kept.toString()); else node.put(name, kept);
                changed = true;
            }
            if (node.get("groupFileIds") instanceof ArrayNode group) {
                Map<String, JsonNode> out = new LinkedHashMap<>();
                boolean moved = false;
                for (JsonNode id : group) {
                    Long kept = keptId(id, to);
                    moved |= kept != null;
                    JsonNode now = kept == null ? id : id.isTextual() ? group.textNode(kept.toString()) : group.numberNode(kept);
                    out.putIfAbsent(now.asText(), now);
                }
                if (moved) {
                    group.removeAll();
                    out.values().forEach(group::add);
                    changed = true;
                }
            }
            return changed ? JSON.writeValueAsString(node) : value;
        } catch (JsonProcessingException notJson) {
            return value;
        }
    }

    private static Long keptId(JsonNode id, Map<Long, Long> to) {
        return id == null || !id.asText().matches("\\d{1,18}") ? null : to.get(Long.parseLong(id.asText()));
    }
}
