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
            Map.entry("AssistantAssignmentRun.projectId", "助理交办每次运行花了多少，核对花费要用，没结清的照常结清；回报、文件名和报错在删案卷时清空，只留编号、模型、状态、时间和金额"),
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
            Map.entry("ProjectCleanup.projectId", "这个案卷还有哪些目录和晚到的行要接着清；只有编号和存储键，清完就划掉"),
            // 防重复的回执：没有内容，删了会把同一份东西再收一遍
            Map.entry("DesktopAssistantCopyReceipt.projectId", "对话导入回执，防止同一段对话再导入一次"),
            Map.entry("MobileCloudReceipt.projectId", "手机上传回执，防止同一份文件再收一次"),
            Map.entry("MobileCaptureRemoval.projectId", "手机移动文件的崩溃恢复记录，防止误删后来的同名文件"),
            // 指向别处的对应关系，由那一侧更新
            Map.entry("AddinProjectLink.cloudProjectId", "插件与桌面项目的对应关系，云端项目没了会重建并改指新的"),
            Map.entry("MobileProjectDir.cloudProjectId", "桌面推上来的项目目录，由桌面整批更新或撤下"),
            // 名字像案卷编号，记的是别处的编号，与本库的案卷碰巧同号而已
            Map.entry("ProjectRemote.remoteProjectId", "对端服务器上的项目编号；这一行按 projectId 随案卷删"),
            Map.entry("ImageAssetGeneration.serviceProjectId", "图片服务自己的任务编号；这一行按 projectId 随案卷删"),
            Map.entry("CloudCleanupJob.caseId", "客服工单号，注销账户时用"),
            Map.entry("LawFirmBillingTerms.cloudMatterId", "律所云端事项编号；收费约定是账单的依据"),
            Map.entry("LawFirmCloudTimeEntry.matterId", "律所云端事项编号；同事提交的工时是账单的依据"),
            Map.entry("LawFirmTimeEntry.cloudMatterId", "律所云端事项编号；计费工时是账单的依据"));

    /**
     * 逐表核对看不见的地方，靠人登记（dev-board#3020）：不归 JPA 管的表、用别的名字指向案卷的列、磁盘上的目录。
     * 新加一处而没写进来，{@code ProjectDeleteCoverageTest} 会红；写之前先想清楚删案卷时它怎么办。
     */
    public static final Map<String, String> BY_HAND = Map.ofEntries(
            // 不归 JPA 管的表
            Map.entry("表 memory_embedding_store", "删：ProjectCleanupService 按案卷删向量，本人的留下"),
            Map.entry("表 project_doc_embedding", "空的：建了表，没有任何地方往里写；文档检索用进程内的缓存，删案卷时一起失效"),
            // 用别的名字指向案卷的列
            Map.entry("列 CompletionEntry.scopeKey", "删：p:<编号> 随案卷删，u: 开头的是本人的"),
            Map.entry("列 MemoryDocumentSpace.ownerKey", "删：scope=project 的随案卷删，其余是本人的"),
            Map.entry("列 MemoryRemote.repoKey", "删：按这个案卷的记忆库键删"),
            Map.entry("列 LawFirmMatterIntake.projectUid", "留：立案登记，理由同 KEPT"),
            Map.entry("列 DesktopAssistantCopyReceipt.projectUid", "留：对话导入回执，没有内容，理由同 KEPT"),
            Map.entry("列 MobileCloudReceipt.projectUid", "留：手机上传回执，没有内容，理由同 KEPT"),
            Map.entry("列 ProjectHandoverRequest.projectUid", "删：同一行的 projectId 指向案卷，随案卷删"),
            Map.entry("列 ImAttachment.sourceProjectUid", "留：发进聊天的附件属于那个聊天，这里只记它从哪个案卷来"),
            Map.entry("列 MobileProjectDir.projectUid", "删：桌面删案卷后通知云端撤下这一行（MobileDirectoryPurgeMarkers）"),
            Map.entry("列 ImConversation.agentScopeKey", "删：同一行按 agentProjectId 随案卷删"),
            // 下面这些在云端，projectKey 是那台电脑上的案卷编号，和云端自己的案卷无关
            Map.entry("列 MobileProjectDir.projectKey", "删：同上"),
            Map.entry("列 MobileProjectManifest.projectKey", "删：同上"),
            Map.entry("列 MobileFileBackup.projectKey", "删：同上，文件由云端的清理任务删"),
            Map.entry("列 CloudBackupDeletion.projectKey", "到期删：备份为什么删的凭据，只有编号、存储键和时间；第二份副本凭它删，所以不能随案卷先删。原件和副本都删完、满 60 天后清理"),
            Map.entry("列 MobileProjectSummary.projectKey", "删：同上；日历快照里这个案卷的事项也一起去掉"),
            Map.entry("列 MobileMediaInbox.projectKey", "到期删：中转件，取走就删内容，最多留 30 天"),
            Map.entry("列 AddinConvSyncOutbox.projectKey", "到期删：等电脑取走的对话，取走就删，最多留 30 天"),
            Map.entry("列 MobileTransferRequest.projectKey", "删内容、留费用：没办完的结束并退款，文件名和清单清空，编号、时间、大小和扣退费留着核对；注销账户时删"),
            Map.entry("列 MobileCaptureReceipt.projectKey", "留：手机拍摄的回执，没有内容，注销账户时删"),
            Map.entry("列 MobileCaptureOrganization.projectKey", "删：手机拍摄的命名结果；案卷在云端的随案卷删，在电脑上的由桌面通知云端删"),
            Map.entry("列 MobileVersionObject.projectKey", "删：版本历史的云端备份，桌面删案卷时留清除标记，联网后通知云端删（LocalVersionObjectStore）"),
            Map.entry("列 AddinProjectLink.projectKey", "留：插件与桌面案卷的对应关系，理由同 KEPT"),
            Map.entry("列 MobileAssistantDesktopCopy.targetProjectUid", "留：手机对话存到电脑的交接记录，属于本人"),
            Map.entry("列 MobileAssistantDesktopCopy.targetProjectKey", "留：同上"),
            // 存储根下的目录
            Map.entry("目录 projects", "删：projects/<编号>；用户自己的文件夹不碰"),
            Map.entry("目录 repos", "删：版本库和记忆库"),
            Map.entry("目录 version-objects", "删"),
            Map.entry("目录 retained-originals", "删"),
            Map.entry("目录 mirror-previous", "删"),
            Map.entry("目录 checkpoints", "删：按这个案卷的会话"),
            Map.entry("目录 .mobile-directory-purge", "没有案卷内容：等着通知云端的编号，通知完就删"),
            Map.entry("目录 .awd-extract", "到期删：正在解压的压缩包写了哪些文件，只有名称没有内容；解压一结束就删，被强行结束的下次启动删，案卷已经不在也一样"),
            Map.entry("目录 .ocr-cache", "删：识别过的扫描件文字，没有别的案卷在用的一起删；旧版本留下的认不出案卷，30 天没用过就删"),
            Map.entry("目录 orphaned", "留：别的数据库留下的旧目录，启动时移到一边等用户自己决定"),
            Map.entry("目录 feedback", "留：用户提交的反馈，规定不删"),
            Map.entry("目录 mobile-relay", "到期删：手机传来等电脑取的文件，取走就删，最多留 30 天"),
            Map.entry("目录 mobile-backup", "删：文件备份，桌面删案卷后由云端的清理任务删"),
            Map.entry("目录 favorites", "留：本人的收藏"),
            Map.entry("目录 clipboard", "留：本人的剪贴板"),
            Map.entry("目录 avatars", "没有案卷内容：头像"),
            // 数据目录下的目录
            Map.entry("数据 edit-ledger", "删：按这个案卷的会话"),
            Map.entry("数据 aigc-labels", "删：按这个案卷的会话；不在会话里生成的（会议、尽调）只有编号、时间、哪个功能的第几号任务和用户编号，没有案卷内容，注销账户时删"),
            Map.entry("数据 vault-sync", "留：本人知识库的同步状态"),
            Map.entry("数据 vault-onboarding", "留：本人建知识库的进度"),
            Map.entry("数据 plugin-data", "删：插件按案卷存的材料（PluginCaseFiles）"));
}
