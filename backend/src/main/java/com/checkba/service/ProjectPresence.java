// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.repository.ProjectRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * 案卷还在不在（dev-board#3020）。后台任务读完、算完再写库时，案卷可能已经被删；
 * 写之前在同一事务里锁住案卷行，删除要么等这次写完再一起删掉，要么已经删完、这次就不写。
 */
@Service
public class ProjectPresence {

    private final ProjectRepository projects;
    private final TransactionTemplate tx;

    public ProjectPresence(ProjectRepository projects, PlatformTransactionManager transactions) {
        this.projects = projects;
        this.tx = new TransactionTemplate(transactions);
    }

    /** 不锁行，只用来决定要不要接着花时间和费用；能不能写以 {@link #write} 为准。null 表示不属于任何案卷。 */
    public boolean exists(Long projectId) {
        return projectId == null || projects.existsById(projectId);
    }

    /** 调用方已在事务里时用：锁住案卷行直到事务结束。false = 案卷已删。 */
    public boolean lock(Long projectId) {
        return projectId == null || projects.lockForImWrite(projectId).isPresent();
    }

    /** 锁住案卷行再执行 body；案卷已删就不执行，返回 gone。 */
    public <T> T write(Long projectId, T gone, Supplier<T> body) {
        return tx.execute(status -> lock(projectId) ? body.get() : gone);
    }
}
