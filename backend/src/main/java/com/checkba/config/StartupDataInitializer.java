// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.skill.SkillRegistry;
import com.checkba.service.platform.ExternalProviderBackfill;
import com.checkba.service.plugin.PluginJobService;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 必要的数据恢复与注册分开于 Bean 构造，让异步 JPA 初始化与普通对象构造重叠。
 * 此阶段仍在 WebServer 接收请求前同步完成；不把迁移或插件禁用状态检查留给首次业务请求。
 */
@Component
public class StartupDataInitializer implements SmartInitializingSingleton {

    private final ExternalProviderBackfill providers;
    private final PluginJobService jobs;
    private final PluginService plugins;
    private final SkillRegistry skills;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.localcore.LocalCoreBootstrap localCore;

    /** 只在 local-mode 下注册（dev-board#2588）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.assistant.AssistantMigration assistants;

    /** dev-board#2908：升级来的库里抽取列 id 字段仍是 varchar(2048)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.extraction.ExtractionColumnTypeRepair extractionColumns;

    /** dev-board#3176：没写原因就消失的云端备份，由数据库自己记一条。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.mobile.CloudBackupDeletionGuard backupDeletions;

    /** dev-board#3044：上次解压到一半被强行结束的，先清掉。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ExtractionStaging extractions;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ConfigurableApplicationContext context;

    public StartupDataInitializer(ExternalProviderBackfill providers, PluginJobService jobs,
                                  PluginService plugins, SkillRegistry skills) {
        this.providers = providers;
        this.jobs = jobs;
        this.plugins = plugins;
        this.skills = skills;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (localCore != null) localCore.beforeJpaBusinessInitialization(context, java.time.Duration.ofSeconds(30));
        providers.onStartup();
        // 插件加载可以提交任务，恢复必须先于插件执行；新任务不能被误认作上轮的孤儿。
        jobs.recoverOrphans();
        // 放在第一次 JPA 查询之后（Hibernate 建表/加列已完成）、接收请求之前；失败只记日志，不挡启动
        if (extractionColumns != null) extractionColumns.repair();
        if (backupDeletions != null) backupDeletions.install();
        // 在文件夹对账和接收请求之前：留下的文件不能先被登记
        if (extractions != null) extractions.recover();
        // 内置插件安装和禁用状态读取先于加载；技能扫描需要已完整加载的插件目录。
        plugins.init();
        skills.init();
        if (assistants != null) assistants.onStartup();
    }
}
