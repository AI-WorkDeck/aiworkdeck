// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.MobileProjectDir;
import com.checkba.model.entity.MobileUploadRestriction;
import com.checkba.model.entity.Project;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.MobileUploadRestrictionRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Whether a phone may send a photo or a recording to a project through the cloud (dev-board#484).
 *
 * <p>The computer decides which matters stay with the AI on it and reports that with its project list; this service
 * keeps the last answer. A phone asks for a permit before it sends the file, and every step that would store the file
 * or read it asks again, because the answer may have changed since.
 *
 * <p>A phone of an older version sends no permit. It is refused for a matter known to be restricted, and otherwise only
 * once {@code mobile.upload-permit-required} is on. When the computer has never said anything, such a phone uploads as
 * it always has: the cloud cannot know better.
 */
@Service
public class MobileUploadPolicyService {
    /** Request header that carries the permit. */
    public static final String HEADER = "X-Upload-Permit";
    public static final String RESTRICTED = "UPLOAD_RESTRICTED";
    public static final String UNKNOWN = "UPLOAD_POLICY_UNKNOWN";
    public static final String PERMIT_REQUIRED = "UPLOAD_PERMIT_REQUIRED";
    private static final String CLOUD = "cloud";

    private final MobileUploadRestrictionRepository restrictions;
    private final MobileProjectDirRepository directories;
    private final ProjectRepository projects;
    private final boolean permitRequired;

    public MobileUploadPolicyService(MobileUploadRestrictionRepository restrictions, MobileProjectDirRepository directories,
                                     ProjectRepository projects,
                                     @Value("${mobile.upload-permit-required:false}") boolean permitRequired) {
        this.restrictions = restrictions;
        this.directories = directories;
        this.projects = projects;
        this.permitRequired = permitRequired;
    }

    /** Why a file is not taken. The phone shows the message as it is and keeps the file. */
    public record Refusal(String kind, String message) {
        /** Older phones only show the message when the answer is HTTP 200 with a code other than 0. */
        public Map<String, Object> envelope() {
            return Map.of("code", 1, "kind", kind, "message", message);
        }
    }

    public static class RefusedException extends RuntimeException {
        private final Refusal refusal;
        public RefusedException(Refusal refusal) {
            super(refusal.message(), null, false, false);
            this.refusal = refusal;
        }
        public Refusal refusal() { return refusal; }
    }

    /** What a permit is for. It is not a secret: it only counts for the account it names, and is judged again each time. */
    public record Permit(Long userId, String deviceId, String projectKey, String mediaType, String policy) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    String.join("\n", "1", String.valueOf(userId), deviceId, projectKey, mediaType, policy).getBytes(StandardCharsets.UTF_8));
        }

        static Permit decode(String value) {
            try {
                String[] p = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\n", -1);
                return p.length == 6 && "1".equals(p[0]) ? new Permit(Long.valueOf(p[1]), p[2], p[3], p[4], p[5]) : null;
            } catch (RuntimeException unreadable) {
                return null;
            }
        }
    }

    private record Verdict(String kind, String policy) {}

    /** The computer's answers, part of storing its project list. An entry without an answer changes nothing. */
    @Transactional
    public void record(Long userId, String deviceId, List<MobileRelayStoreService.DirEntry> entries) {
        if (entries.stream().noneMatch(e -> e != null && e.uploadRestricted() != null)) return;
        Map<String, MobileUploadRestriction> known = restrictions.findByUserIdAndDeviceId(userId, deviceId).stream()
                .collect(Collectors.toMap(MobileUploadRestriction::getProjectKey, r -> r));
        Map<String, MobileUploadRestriction> reported = new HashMap<>();
        for (MobileRelayStoreService.DirEntry entry : entries) {
            if (entry == null || entry.uploadRestricted() == null || entry.key() == null || entry.key().isBlank()) continue;
            String key = entry.key().trim();
            if (key.length() > 64) continue; // no phone can name it either
            MobileUploadRestriction row = known.get(key);
            boolean restricted = entry.uploadRestricted();
            String uid = ProjectCatalogService.validUid(entry.projectUid());
            if (row == null) {
                row = new MobileUploadRestriction();
                row.setUserId(userId);
                row.setDeviceId(deviceId);
                row.setProjectKey(key);
                known.put(key, row);
            }
            reported.put(key, row);
            if (row.getId() != null && row.isRestricted() == restricted && !row.isRemoved()
                    && (uid == null || uid.equals(row.getProjectUid()))
                    && (entry.cloudProjectId() == null || entry.cloudProjectId().equals(row.getCloudProjectId()))) continue;
            if (row.getId() == null || row.isRestricted() != restricted) row.setVersion(row.getVersion() + 1);
            row.setRestricted(restricted);
            row.setRemoved(false);
            if (uid != null) row.setProjectUid(uid);
            if (entry.cloudProjectId() != null) row.setCloudProjectId(entry.cloudProjectId());
            row.setUpdatedAt(LocalDateTime.now());
            restrictions.save(row);
        }
        // The matter is on this computer again under another number: the deleted project's answer is out of date.
        for (MobileUploadRestriction old : known.values()) {
            if (old.isRemoved() && reported.values().stream().anyMatch(now -> sameMatter(old, now))) restrictions.delete(old);
        }
    }

    private static boolean sameMatter(MobileUploadRestriction a, MobileUploadRestriction b) {
        return a.getProjectUid() != null && a.getProjectUid().equals(b.getProjectUid())
                || a.getCloudProjectId() != null && a.getCloudProjectId().equals(b.getCloudProjectId());
    }

    /** The project was deleted on that computer. Its last answer stays: the same matter may still lie in the cloud. */
    @Transactional
    public void projectRemoved(Long userId, String deviceId, String projectKey) {
        for (MobileUploadRestriction row : restrictions.findByUserIdAndDeviceId(userId, deviceId)) {
            if (!row.getProjectKey().equals(projectKey)) continue;
            row.setRemoved(true);
            row.setUpdatedAt(LocalDateTime.now());
            restrictions.save(row);
        }
    }

    /** For a phone about to upload: the permit, or why the file stays on the phone. */
    public String permit(Long userId, String deviceId, String projectKey, String mediaType) {
        if (blank(deviceId) || blank(projectKey) || blank(mediaType)) {
            throw new IllegalArgumentException(LangText.of("缺少案卷信息", "Missing matter details"));
        }
        String key = projectKey.trim();
        Verdict verdict = judge(userId, deviceId, key, mediaType);
        if (verdict.kind() != null) throw new RefusedException(refusal(verdict.kind()));
        return new Permit(userId, deviceId, key, mediaType, verdict.policy()).encode();
    }

    /** Before the file is read from the request: only the permit says where it is going. */
    public Refusal beforeReading(Long userId, String permit) {
        if (blank(permit)) return permitRequired ? refusal(PERMIT_REQUIRED) : null;
        Permit p = Permit.decode(permit);
        return p == null || !p.userId().equals(userId) ? refusal(PERMIT_REQUIRED) : judged(p);
    }

    /** With the target known, before the file is stored or handed on. */
    public Refusal beforeStoring(Long userId, String deviceId, String projectKey, String mediaType, String permit) {
        String key = projectKey == null ? "" : projectKey.trim();
        if (blank(permit)) {
            if (permitRequired) return refusal(PERMIT_REQUIRED);
            // An older phone. What the cloud does not know does not stop it.
            return RESTRICTED.equals(judge(userId, deviceId, key, mediaType).kind()) ? refusal(RESTRICTED) : null;
        }
        Permit p = Permit.decode(permit);
        boolean same = p != null && p.userId().equals(userId) && p.deviceId().equals(deviceId)
                && p.projectKey().equals(key) && p.mediaType().equals(mediaType);
        return same ? judged(p) : refusal(PERMIT_REQUIRED);
    }

    /** Whether the target is known to be restricted now, for steps after the permit has been checked. */
    public boolean restricted(Long userId, String deviceId, String projectKey, String mediaType) {
        return RESTRICTED.equals(judge(userId, deviceId, projectKey == null ? "" : projectKey.trim(), mediaType).kind());
    }

    public void requireOpen(Long userId, String deviceId, String projectKey, String mediaType) {
        if (restricted(userId, deviceId, projectKey, mediaType)) throw new RefusedException(refusal(RESTRICTED));
    }

    private Refusal judged(Permit p) {
        Verdict now = judge(p.userId(), p.deviceId(), p.projectKey(), p.mediaType());
        if (now.kind() != null) return refusal(now.kind());
        return now.policy().equals(p.policy()) ? null : refusal(PERMIT_REQUIRED);
    }

    private Verdict judge(Long userId, String deviceId, String key, String mediaType) {
        // The add-in's copy of an open document is not a capture (dev-board#299).
        if ("document".equals(mediaType)) return new Verdict(null, "document");
        List<MobileUploadRestriction> rows;
        boolean open;
        if (CLOUD.equals(deviceId)) {
            String uid = cloudUid(key);
            rows = restrictions.findByUserId(userId).stream()
                    .filter(r -> key.equals(String.valueOf(r.getCloudProjectId())) || uid != null && uid.equals(r.getProjectUid())).toList();
            // A matter that is on no computer has nobody who could restrict it.
            List<MobileProjectDir> linked = directories.findByUserIdOrderByUpdatedAtDesc(userId).stream()
                    .filter(d -> key.equals(String.valueOf(d.getCloudProjectId())) || uid != null && uid.equals(d.getProjectUid())).toList();
            List<MobileUploadRestriction> answers = rows;
            open = linked.stream().allMatch(d -> answers.stream().anyMatch(r ->
                    r.getDeviceId().equals(d.getDeviceId()) && r.getProjectKey().equals(d.getProjectKey())));
        } else {
            List<MobileUploadRestriction> all = restrictions.findByUserId(userId);
            boolean computer = all.stream().anyMatch(r -> r.getDeviceId().equals(deviceId))
                    || !directories.findByUserIdAndDeviceId(userId, deviceId).isEmpty();
            // Some older phones name themselves instead of the computer; then any computer's answer for the number counts.
            rows = all.stream().filter(r -> r.getProjectKey().equals(key) && (!computer || r.getDeviceId().equals(deviceId))).toList();
            open = computer && !rows.isEmpty();
        }
        if (rows.stream().anyMatch(MobileUploadRestriction::isRestricted)) return new Verdict(RESTRICTED, "");
        if (!open) return new Verdict(UNKNOWN, "");
        return new Verdict(null, rows.stream().map(r -> r.getId() + "." + r.getVersion()).sorted().collect(Collectors.joining(",")));
    }

    private String cloudUid(String key) {
        try { return projects.findById(Long.valueOf(key)).map(Project::getUid).orElse(null); }
        catch (NumberFormatException notAProject) { return null; }
    }

    private static Refusal refusal(String kind) {
        return new Refusal(kind, switch (kind) {
            case RESTRICTED -> LangText.of(
                    "这个案卷设为“只用本机 AI”，照片和录音不能经云端上传，仍保留在手机上。需要放进案卷时，请从手机导出后在电脑上导入。",
                    "This matter is set to use only the AI on your computer, so photos and recordings cannot be uploaded through the cloud. They stay on your phone. To add them to the matter, export them from the phone and import them on the computer.");
            case UNKNOWN -> LangText.branded(
                    "还不知道这个案卷能不能从手机上传，文件仍保留在手机上。请在电脑上打开并更新 [[brand]]，等案卷列表同步后再试。",
                    "It is not yet known whether this matter accepts uploads from a phone. The file stays on your phone. Open and update [[brand]] on your computer, wait for the matter list to sync, then try again.");
            default -> LangText.of(
                    "没有上传，文件仍保留在手机上。请重试；如果还是不行，请把手机上的应用更新到最新版。",
                    "The file was not uploaded and stays on your phone. Try again. If that does not help, update the app on your phone.");
        });
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
