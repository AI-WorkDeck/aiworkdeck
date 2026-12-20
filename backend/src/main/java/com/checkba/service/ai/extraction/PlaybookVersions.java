// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import com.checkba.model.entity.ExtractionCell;
import com.checkba.repository.ProjectFileRepository;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** One current-byte check per distinct playbook in a response, shared by internal and public projections. */
public final class PlaybookVersions {
    private PlaybookVersions() {}

    public static Map<Long, String> load(Collection<ExtractionCell> cells, ProjectFileRepository files, DocumentReadService reader) {
        Map<Long, Long> projects = new HashMap<>();
        for (var cell : cells) if (cell.getPlaybookFileId() != null) projects.put(cell.getPlaybookFileId(), cell.getProjectId());
        Map<Long, String> hashes = new HashMap<>();
        if (projects.isEmpty() || reader == null) return hashes;
        for (var file : files.findAllById(projects.keySet())) {
            if (!Objects.equals(projects.get(file.getId()), file.getProjectId())
                    || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())) continue;
            String hash = reader.contentHash(file);
            if (hash != null) hashes.put(file.getId(), hash);
        }
        return hashes;
    }

    public static boolean stale(ExtractionCell cell, Map<Long, String> versions) {
        return cell != null && cell.getPlaybookFileId() != null && (cell.getPlaybookContentHash() == null
                || !Objects.equals(cell.getPlaybookContentHash(), versions.get(cell.getPlaybookFileId())));
    }
}
