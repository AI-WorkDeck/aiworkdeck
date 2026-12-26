// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectProfileField;
import com.checkba.model.entity.ProjectTask;
import com.checkba.service.task.ProjectTaskService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 手填的「下一步」标为完成 / 撤销（dev-board#2641）：动档案字段与任务两张表，各在一个事务里做完。
 *
 * 同一个 taskUid 重发安全：任务已在就是完成过了，任务不在且原文已在就是撤销过了。
 * 已知限制：撤销之后若网络层把更早的完成请求再放一遍，服务器分不出来，会再完成一次。
 */
@Service
public class ProjectNextStepService {

    private static final String KEY = "nextStep";

    private final ProjectProfileService profiles;
    private final ProjectTaskService tasks;
    private final TransactionTemplate transaction;

    public ProjectNextStepService(ProjectProfileService profiles, ProjectTaskService tasks,
                                  PlatformTransactionManager transactionManager) {
        this.profiles = profiles;
        this.tasks = tasks;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 下一步仍是 expected 才做：记一条已完成的任务、清空这一句。返回 {field, task}。 */
    public Map<String, Object> complete(Long projectId, Long userId, String expected, String taskUid) {
        String uid = ProjectTaskService.requireUid(taskUid);
        return inNewTransaction(() -> {
            Project project = profiles.lockProject(projectId);
            ProjectTask task = tasks.lockByUid(projectId, uid);
            ProjectProfileField row = profiles.lockField(projectId, KEY);
            Map<String, Object> field;
            if (task != null) {
                field = profiles.render(KEY, row, project);
            } else {
                String current = ProjectProfileService.currentValue(row);
                if (!ProjectProfileService.sameValue(current, expected)) {
                    throw new ProfileChangedException(profiles.render(KEY, row, project));
                }
                if (current == null) {
                    throw new IllegalArgumentException(LangText.of("没有可以完成的下一步", "There is no next step to complete"));
                }
                field = profiles.writeLocked(row, projectId, KEY, null, project);
                task = tasks.recordDoneNextStep(projectId, uid, current, userId);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("field", field);
            out.put("task", tasks.toResponseMap(task));
            return out;
        });
    }

    /** 下一步是空的（或已经是原文）才做：写回原文、删掉记下的那条任务；任务被人改过就留着，taskKept=true。返回 {field, taskKept}。 */
    public Map<String, Object> restore(Long projectId, String taskUid, String value) {
        String uid = ProjectTaskService.requireUid(taskUid);
        String text = ProjectProfileService.normalizeValue(value);
        if (text == null) {
            throw new IllegalArgumentException(LangText.of("要写回的内容不能为空", "The text to restore must not be empty"));
        }
        return inNewTransaction(() -> {
            Project project = profiles.lockProject(projectId);
            ProjectTask task = tasks.lockByUid(projectId, uid);
            ProjectProfileField row = profiles.lockField(projectId, KEY);
            String current = ProjectProfileService.currentValue(row);
            if (current != null && !current.equals(text)) {
                throw new ProfileChangedException(profiles.render(KEY, row, project));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("field", current == null ? profiles.writeLocked(row, projectId, KEY, text, project)
                    : profiles.render(KEY, row, project));
            out.put("taskKept", task != null && !tasks.deleteIfUntouchedNextStep(task));
            return out;
        });
    }

    /** 不带 expected 的旧写法不锁项目行，可能抢先插入同一字段：撞唯一约束后在新事务里重来一次，按那时的值重新判断。 */
    private <T> T inNewTransaction(Supplier<T> work) {
        try {
            return transaction.execute(status -> work.get());
        } catch (DataIntegrityViolationException | UnexpectedRollbackException e) {
            return transaction.execute(status -> work.get());
        }
    }
}
