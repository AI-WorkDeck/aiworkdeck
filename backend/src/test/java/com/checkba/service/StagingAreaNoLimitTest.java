// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.dto.ProjectFileBatchRequest;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 文件暂存区对所有人免费不限量（dev-board#2827）：桌面单机版、没有连接账户、没有任何权益时，
 * 批量移入与单个移入都不看文件数，也不看总大小。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:staging-area-no-limit;MODE=PostgreSQL;"
                + "DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "storage.local.root-path=target/test-storage-staging-no-limit",
        "security.license.dir=target/test-license-staging-no-limit",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
class StagingAreaNoLimitTest {

    private static final long PROJECT = 9401L;
    private static final long GB = 1024L * 1024 * 1024;

    @Autowired
    private ProjectFileService projectFileService;
    @Autowired
    private ProjectFileRepository projectFileRepository;

    private Long save(Long parentId, String name, boolean isFolder, Long size) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(PROJECT);
        f.setParentId(parentId);
        f.setName(name);
        f.setIsFolder(isFolder);
        f.setFileSize(size);
        f.setIsDeleted(false);
        f.setSortOrder(0);
        f.setUserId(1L);
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        return projectFileRepository.save(f).getId();
    }

    @Test
    @DisplayName("31 个文件、共 31 GB，全部进得去")
    void anyNumberAndSizeFits() {
        Long staging = save(null, "__staging_area__", true, null);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) ids.add(save(null, "f" + i + ".txt", false, GB));
        Long single = save(null, "single.txt", false, GB);

        ProjectFileBatchRequest batch = new ProjectFileBatchRequest();
        batch.setFileIds(ids);
        batch.setTargetParentId(staging);
        projectFileService.batchMove(PROJECT, batch, 1L);
        projectFileService.move(single, staging, null, 1L);

        assertEquals(31, projectFileRepository
                .findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(PROJECT, staging).size());
    }
}
