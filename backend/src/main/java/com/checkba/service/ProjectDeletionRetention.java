// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import java.util.Map;

/**
 * 删案卷后仍然保留的记录，以及为什么保留（dev-board#3020）。全仓只有这一份名单，别处要用就引用它。
 *
 * 其余带项目编号的表都由 {@link ProjectService} 随案卷删除；{@code ProjectDeleteCoverageTest} 逐表核对两边：
 * 没删又不在这里的会红，已经会删却还列在这里的也会红。
 */
public final class ProjectDeletionRetention {

    private ProjectDeletionRetention() {}

    /** 「实体.字段」→ 保留的理由。 */
    public static final Map<String, String> KEPT = Map.ofEntries(
            // 钱
            Map.entry("TokenUsage.projectId", "AI 花费记录，对账和按人统计要用；只有用量和金额，没有内容"),
            Map.entry("ClientAgentSpend.projectId", "问答助手每位客户每月花了多少：核对花费要用，删案卷也不该把客户当月已用的金额清零；只有编号、月份、金额和提醒时间"),
            Map.entry("ClientAgentHold.projectId", "上面那笔金额逐次调用的依据，没结清的由 ClientAgentBudget.tidy 照常结清或退回；只有编号、模型、时间和金额"),
            Map.entry("ExtractionRun.projectId", "数据抽取的花费记录，核对花费要用；问题、范围、说明和报错在删案卷时清空，只留编号、时间、数量和金额。没有项目编号的 ExtractionRunUsage（运行与 TokenUsage 的编号对应）跟着它留"),
            Map.entry("LawFirmBill.projectId", "律所账单，财务凭据"),
            Map.entry("LawFirmInvoice.projectId", "发票申请，财务凭据"),
            Map.entry("LawFirmTimeEntry.projectId", "计费工时，账单的依据"),
            // 律所管理与审计
            Map.entry("LawFirmMatterIntake.projectId", "立案登记，利益冲突检索要查历史案件"),
            Map.entry("LawFirmConflictClearance.matchedProjectId", "利益冲突审批记录，律所要能事后说明当时怎么批的"),
            Map.entry("FirmAuditEvent.projectId", "律所审计日志，哈希链只增不改，按保留期统一清理；谁在什么时候删了这个案卷也记在这里"),
            Map.entry("UserActivityLog.projectId", "本人的工作时间记录，生成工时用，按保留期清理"),
            // 本人的东西，不属于案卷
            Map.entry("UserFeedback.projectId", "用户提交的反馈，规定不删"),
            Map.entry("UserAssistant.homeProjectId", "助理本身；删助理走 AssistantService"),
            Map.entry("WebFavorite.projectId", "本人的网页收藏，案卷删掉后仍在「我的收藏」里"),
            // 删除自己的登记：清完并过了观察期由 ProjectCleanupService 划掉
            Map.entry("ProjectCleanup.projectId", "这个案卷还有哪些目录和晚到的行要接着清；只有编号，清完就划掉"),
            // 防重复的回执：没有内容，删了会把同一份东西再收一遍
            Map.entry("DesktopAssistantCopyReceipt.projectId", "对话导入回执，防止同一段对话再导入一次"),
            Map.entry("MobileCloudReceipt.projectId", "手机上传回执，防止同一份文件再收一次"),
            Map.entry("MobileCaptureRemoval.projectId", "手机移动文件的崩溃恢复记录，防止误删后来的同名文件"),
            // 指向别处的对应关系，由那一侧更新
            Map.entry("AddinProjectLink.cloudProjectId", "插件与桌面项目的对应关系，云端项目没了会重建并改指新的"),
            Map.entry("MobileProjectDir.cloudProjectId", "桌面推上来的项目目录，由桌面整批更新或撤下"),
            // 该删、还没做：dev-board#3032 做完就从这里去掉
            Map.entry("ImConversation.projectId", "项目群的聊天和附件；要删，由 dev-board#3032 处理"),
            Map.entry("ImConversation.agentProjectId", "绑定到项目的助手会话；要删，由 dev-board#3032 处理"),
            Map.entry("TencentMeetingRecord.projectId", "腾讯会议逐字稿；要删且不能在下次同步时再导回来，由 dev-board#3032 处理"));
}
