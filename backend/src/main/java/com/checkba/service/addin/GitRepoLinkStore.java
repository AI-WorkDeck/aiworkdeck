// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.addin;

import com.checkba.model.entity.AddinGitRepoLink;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.AddinGitRepoLinkRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 存关联前先锁住账户与项目那两行：去仓库校验要好几秒，期间账户可能注销、项目可能被删，
 * 而那两处已经清过关联——晚到的这一行（连同令牌）就再也没人删。
 */
@Service
@RequiredArgsConstructor
public class GitRepoLinkStore {

    private final AddinGitRepoLinkRepository links;
    private final EntityManager entityManager;

    /** @return 账户或项目已经不在时为 null，什么都没存 */
    @Transactional
    public AddinGitRepoLink save(AddinGitRepoLink link) {
        if (entityManager.find(User.class, link.getUserId(), LockModeType.PESSIMISTIC_WRITE) == null
                || entityManager.find(Project.class, link.getCloudProjectId(), LockModeType.PESSIMISTIC_WRITE) == null) return null;
        return links.save(link);
    }
}
