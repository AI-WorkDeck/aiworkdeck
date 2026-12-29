# mobile-sync / 手机预览、文件备份与历史对象

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 手机预览与明确同意的文件备份（dev-board#1208/#1210，2026-10-11）

- 手机列表继续 `GET /api/mobile/catalog/{uid}/files`；LIST、云目录、备份 manifest 都保留
  `isFolder/parentId/path`，包括空文件夹。`id/parentId` 只在来源内有效，跨来源合并按相对 path
  建树。同 uid 的在线桌面条目优先，离线且有权益和同意时可用 `source:backup`。
- 手机下载使用 `POST /api/mobile/preview/pull`（deviceId/projectKey/remoteFileId/requestId），
  文件名和大小从服务端已保存的桌面清单取；支持类型由 `MobilePreviewPolicy` 唯一定义。
  它给传输行/命令加 `previewOnly:true`，桌面再次检查真实本地文件名后才读文件上传。
  通用 `/transfer/pull` 和 `/catalog/.../content` 仍服务桌面/Office用途，不全面套用手机限制。
- 手机云/备份原件入口是 `GET /api/mobile/preview/catalog/{uid}/files/{fileUid}/content`，
  读取目录实际选定来源，要求 `app_users` 上明确备份同意且扩展名支持，**不要求有效订阅**（见下「订阅到期后的备份」）；
  未同意、按量账户被冻结、备份缺失提示需桌面在线。不得把客户端文件名或本机账户权益当云端权限。
- `GET/PUT /api/mobile/backup-consent` 保存账户决定；PUT 必须显式传 enabled 和当前
  `consentVersion:2026-10-11`。旧行 nullable 字段默认关闭/未决定，不替用户同意。
  返回 `enabled/decided/subscriptionActive/consentVersion/cleanupPending`。
  桌面 `MobileBackupConsent.vue` 只在工作台挂载与账户变化（uni 总线 `awd:account-changed`，不是 window 事件）后的那一次查询里、且用户此后没有点击/按键时自动弹出未决定的说明；60 秒后台复查从不自己弹窗，未决定时状态栏显示「文件云端备份 · 待选择」（QA D9，`frontend/tests/mobile-backup/prompt-timing.test.mjs`）。
- 桌面 worker 定期查账户决定和订阅；同意后推 `/backup/manifest` 元数据（含空文件夹），
  仅为支持格式计算 SHA256、读取字节；`GET /backup/files?deviceId=&projectKey=` 对账，
  省略 projectKey 返回此设备全部备份，便于清理已删除项目。`PUT /backup/files` 是 query
  元数据 + multipart 单 file，成功返回裸 TransferFile 元数据（**没有 code:0**）。
  `/backup/manifest` PUT JSON、`/backup/files` DELETE 则返回 code 信封。
- `MobileFileBackup` 是独立于临时中转的持久行。服务端在同一用户锁下检查订阅、同意、项目
  归属、200MiB 单件限制、SHA256/实际长度与持久配额；备份和既有云项目共用 3GiB 池。
  替换先写新对象，旧对象转删除收据，待清理字节仍计占用，故替换需要整份新文件的余量。
- **订阅到期后的备份（dev-board#2265）**：官网承诺「订阅到期后停止新增持久文件，已有文件仍可下载或删除」。到期、免费、配额 0 三种情况一样：
  已有备份（文件与历史对象）照常列出、下载、删除，不因到期清理；新增、覆盖、清单和历史对象分块一律拒绝，回 `NO_CLOUD_SPACE` 与 `storageLimit` 文案。
  读备份只用 `CloudStorageQuotaService.canReadBackups`，写备份只用 `requireBackupWrite`（零字节文件和清单不占配额，光靠 `requireAdditional` 拦不住）；
  `canRead` 仍要有效订阅，留给日历、助理、记忆，不要混用。已接受后付费的账户仍按官网 cloud-state，冻结时不可读；账务查不到时拒绝。
  `backup-consent` 由 `appendBackupState` 给出 `cloudAccess.canRead:true/canWrite:false`，四个手机端都看这个字段决定是否显示云端文件。
  桌面端同意仍在但不能写时不上传、不发清单，只同步删除：本机已删的版本历史，以及 `removeBackupsOfDeletedFiles` 能证实已删的单个文件。
  **云端这份可能是用户仅剩的一份，删了也传不回去，拿不准一律保留**：任何项目列文件失败，整轮不删；项目根目录不在、读不了、为空，或里面既没有 `.awd` 也没有本项目登记过的文件（磁盘没挂上），该项目不删；
  在回收站且 uid 相符才算应用内删除；索引里没有这一行时，还要磁盘确认不存在（`Files.notExists`，另查 iCloud 占位）、备份晚于项目建立（`backedUpAt`，防索引重建后编号重用）、没有同 uid 或同内容而自己没有备份的文件（在 Finder 里移动或改名）。
  本机没有的项目不在这里处理，整项目删除走 `purgeDeletedDirectoryEntries` 的标记。换电脑是新 deviceId，列不到旧电脑的备份。
  旧桌面端（不带 `backupRead`、UA 为 `Java-http-client`）把任何 `cloudAccess` 都当成「未接受条款」，`backup-consent` 给它原来的回包。
- Blob 接缝新增 `putPersistent`：本地 `mobile-backup/`，OSS key `mobile-backup/{user}/{uuid}`。
  **旧 OSS setup 曾有全桶35天生命周期，换前缀并不够**：首次使用新版本前必须将真实桶规则
  限制为 `mobile-relay/` 并授予 GetBucketLifecycle；每次持久写先读取规则，若会过期备份则拒绝。
  临时 ACK/TTL 不管理备份对象。
- 关闭同意立即禁读并将所有备份标为待删；账号注销也保留待删收据。每60秒逐行独立事务删除，
  失败保留行重试。写入散列失败、部分失败或事务回滚也建立独立删除收据，不能只依赖
  deleteQuietly（备份对象没有TTL兜底）。清理重读用户锁下状态，防与重新启用后的替换竞争。
- **桌面端逐个文件发来的删除保留 30 天（dev-board#3025）**：桌面 `syncFileBackups` 对账后，凡本地索引里没有的文件都发
  `DELETE /backup/files`；硬盘没挂上、只拷了一部分、网盘占位文件都会走到这里，所以「桌面来删」不等于「用户删了」。
  `MobileBackupService.delete()` 只把行标成保留（`pendingDeletion=true` + `purgeAfter=30 天后`，`isHeld()`）：不进任何列表、
  不能读、不计占用与计费、不算 `cleanupPending`。同一文件再上传时旧副本立即清，不留两份。
  - **标待删必须写明是哪一种**：`hold()` 只许 `delete()` 用；关闭同意、注销、删整个项目、替换旧字节、上传失败残留一律 `purgeNow()`。
    不要直接 `setPendingDeletion(true)`：`purgeAfter` 为空表示这一列出现之前的旧行，清理时按旧行规则处理
    （像是桌面删除的从那一刻起给 30 天，其余立即清）。
  - 取回：管理员接口 `/api/admin/deleted-backups`，步骤见 `deploy/cloud/README.md`。取回的行带 `keepUntil`，30 天内忽略桌面的删除，
    否则桌面 60 秒后又删一次。
  - 护栏 `DeletedBackupRetentionTest`、`MissingFilesKeepCloudBackupTest`（真实 worker + 真实 HTTP，10 个文件缺 1 / 5 / 10 个）。
  - 大文件历史对象没有这条路：桌面只上传，不因本机缺对象发删除（`MobileRelayClientHttpTest.versionObjectsMissingOnThisComputerAreNeverDeletedFromTheCloud`）。
- 验证：`MobileBackupServiceTest`、`MobileRelayOssBlobStoreTest` 生命周期护栏、
  `MobileApiContractTest.backupConsentPreviewAndFolderContractPreserveBytesAndDenyByDefault`、
  `MobileTransferLoopbackIntegrationTest.realBackupWorkerConsentUploadOfflinePreviewAndRevocationRoundTrip`
  （真实随机端口/控制器/H2/本地blob/worker，外部账单为合成桩，不代表生产或真机验证）。

## 大文件历史对象备份（dev-board#1223）

- `MobileVersionObjectService` / `MobileVersionObject` 是独立不可变历史对象账本；不得与仅保留当前文件的
  `MobileFileBackup` 替换/删除逻辑混用。范围为 `(userId, deviceId, projectKey, objectSha, partIndex)`，
  每块 32MiB，最后一块按实际长度，`partIndex=-1` 是整体验长与 SHA256 通过后的完成收据。
- `/api/mobile/backup/version-objects/{sha}` GET 返回 parts/complete；`/parts/{index}` PUT 原始
  `application/octet-stream`（必须 Content-Length，query: deviceId/projectKey/size/partSha），
  `/complete` POST 验证所有块后才发布，`/parts/{index}` GET 只允许完整对象下载。
  同意和账户目录归属对读写/状态均执行，写入另需有效订阅或按量权限（到期后可读不可写，dev-board#2265），不开放跨用户散列探测。
- 实际 blob 复用 `MobileRelayBlobStore.putPersistent` 的 `mobile-backup/` 前缀及生命周期护栏；
  云对象不随下载、当前文件删除或手机 ACK 删除。关闭备份/注销立即禁读并标待删，60秒清理重试。
  上传失败/事务回滚保留删除收据，待删对象和未完成块仍计入同一持久配额。
- 桌面 `syncVersionObjectBackups` 使用独立 worker，不占用取件/保存线程；云同意未开启时不枚举或
  读取本地对象。开启后保守枚举全部本地对象（包含历史和草稿），服务器已收块按 index 跳过；
  完整对象复核成功才显示 synced。网络失败、旧服务端或空间不足保持 pending，不删除本地对象。
- `backupConsent()` 增量 `objectBackup: {state,pendingObjects,lastError}` 供状态UI；数据带本地账户 scope，
  换账号清除旧状态可见性。`requireVersionObjectCloudConsent()` 供协作分流资格检查，失败关闭。
- 既有 Pro 3GiB 配额不变；大于权益余量的音视频仍可本地保存及版本退回，不能因上传失败回退为 Git blob。
  案件库的对象传输按项目权限独立实现，不能把个人 relay 对象定位符当作协作公共下载地址。
- 验证：`MobileVersionObjectServiceTest`（多块/幂等/校验/范围/撤回/失败清理）、
  `MobileRelayClientHttpTest.versionObject*`（合成随机端口 HTTP、断点重试/同意/配额/旧服务/账户切换）、
  `CloudStorageQuotaServiceTest` 的版本对象计费；无生产 OSS 或真实私人文件验证。
- 明确取回使用 `MobileRelayClientService.restoreVersionObject(projectId, ObjectRef)`：本地项目归属校验→
  当前账户/本设备云项目目录→完整状态→分块下载到临时文件→`importObject` 整体验 hash/长度并原子发布；
  失败不覆盖现有对象、不更改工作区。没有保存/status自动下载；同名列表入口 GET
  `/backup/version-objects?deviceId=&projectKey=` 返回本范围完整对象 SHA/size，不能列其他账号。
- **删除项目离开账户目录（dev-board#2189）**：桌面与服务端的空清单守卫都不推/不收空目录，所以删掉最后一个项目时目录行永远留着，「账户中的项目」仍显示「可获取」。本机删除（`ProjectService` local-mode）写持久标记 `<data>/.mobile-directory-purge/<projectId>`（`MobileDirectoryPurgeMarkers`）；`pushDirectory` 每次推送前（含目录「刷新」）对每个标记发 `DELETE /api/mobile/projects?deviceId=&projectKey=`，200 + code 0 才清标记，本地仍存在的 id 不发也不清（删除尚未提交）。服务端 `MobileRelayStoreService.removeDirectoryEntry` 删该设备该 key 的目录行与文件快照，并把该 key 的文件备份标待删（不看备份同意状态），日志带 `[audit]`；空清单守卫不变。旧云端回 404 时标记保留重试。护栏 `MobileRelayStoreServiceTest.deletedDesktopProjectLeavesTheDirectoryWithItsSnapshotAndBackupsWhateverTheConsent`、`MobileRelayClientHttpTest.deletedLastProjectLeavesTheCloudDirectoryAndAFailedRemovalIsRetried`、`ProjectDeleteCascadeTest.deleteProject_marksTheProjectForRemovalFromTheCloudDirectory`、`MobileTransferLoopbackIntegrationTest`（真实控制器端到端）。
- **没有云空间**：没有有效订阅（额度 0）时服务端抛 `CloudNoSpaceException`（`code:1, reason:"NO_CLOUD_SPACE"`，文案仍是 `storageLimit`），与下面的「已满」分开。
- **云空间已满（dev-board#2240）**：套餐配额满时服务端抛 `CloudQuotaFullException`（`code:1, reason:"QUOTA_FULL", usedBytes, quotaBytes`），
  与「套餐未生效 / 按量安全上限」的 `storageLimit`、账务暂停的 `writesPaused` 分开；`ProjectObjectController` 仍回 409 `STORAGE_LIMIT`。
  桌面端两个备份 worker 收到后共用一次暂停（`objectBackup.state=quota_full`）：最长 1 小时，同意 / 套餐 / 云权限变化、本机删除了版本历史、
  或用户打开备份设置（`GET /api/mobile-receive/backup-consent?retry=true`，**60 秒轮询不许带**）时立即再试；刚清除过云端历史则 90 秒后再问，
  因为云端删字节最多晚一分钟。
- **按项目清除云端历史（dev-board#2028）**：`DELETE /backup/version-objects?deviceId=&projectKey=` → `MobileVersionObjectService.purgeProject`，只动会话本人账号该设备该项目的行，标 pendingDeletion 后由 `cleanDeleted`（60 s）先删字节再删回执；刻意不查备份同意与目录行（关备份后、项目目录镜像已删后仍要能删），日志带 `[audit]`。桌面端：`LocalVersionObjectStore.deleteProject` 先写 `version-objects/.cloud-purge/<projectId>` 标记，`syncVersionObjectBackups` 在上传前逐个 DELETE，200 才清标记；失败保留重试、不阻塞其他上传（误删重新启用项目的新对象会被下一轮补传）。护栏 `MobileVersionObjectServiceTest.purgeProjectDeletesOnlyThatProjectsObjectsAndTheirBytes`、`MobileRelayClientHttpTest.deletedHistoryIsPurgedFromTheCloudAndAFailedPurgeIsRetriedWithoutBlockingUploads`。

### #1703 云按量能力与清理后的备份暂停

原subscriptionActive继续表示真实订阅；客户端功能准入读cloudAccess而非订阅。mobile-v1.yaml含cloud-state/postpaid-accept/resume-cloud、quote报价hash及content expectedHash。所有新增云写带当前epoch；桌面relay会话捕获同一次epoch，旧会话不能跨generation重新发布。

**按账户生效（2026-11-05）**：后付费准入、PERSONAL归属、epoch与下载计费只对已接受政策账户（`CloudStorageQuotaService.postpaidFor`，读cloud-state的`billing.accepted`）生效；未接受账户即使全局开关打开也走订阅配额，与关闭时一致。新增准入点别直接用全局`postpaidEnabled()`判断单个账户。影子计量`CloudPostpaidShadowService`（`storage.postpaid.shadow`）只上报`shadow-*`，实时开关打开时失效，回归`CloudPostpaidShadowServiceTest`。

`BackupConsent.enabled` 在cloudBackupPaused时为false，`backupPaused`明确是清理暂停；User真实备份同意仍保留，不能复用主动撤销同意让手机删除本机缓存。冻结期间不可读；用户resume后剩余非pendingDeletion字节可读，仍须明确开启备份才恢复新增上传。账户resume与开启备份是两步，未决清理claim不能被开启备份绕过。
