# mobile-sync / 插件归档双镜像

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 插件归档双镜像（dev-board#297/#298/#299，spec：docs/superpowers/specs/2026-08-30-addin-project-binding-and-mirrors-design.md）

Office/WPS 插件里选中远程设备分组的桌面项目 = **归档绑定**（`AddinProjectLink`：
(userId, deviceId, projectKey) → 云端影子容器项目；`POST /api/projects/ensure-addin-link`
find-or-create，影子项目从 `/api/projects/my` 滤掉）。绑定后两条镜像流复用本领域的中转模式：

- **对话镜像**：云端 `AddinConvSyncOutbox`（每消息一行，刷新=删旧插新，30 天 TTL）→
  `GET /api/mobile/conversations/inbox?deviceId=` + `POST /api/mobile/conversations/ack`
  （鉴权/风格同 /api/mobile/*）→ 桌面 `pollConversationSync()`（挂在 pollInbox 的 **finally**，
  与 pollTransferCommands 同款；404 进程内钉死）。项目缺失的行**留置不 ACK**（同 media 地雷 3）；
  content 空白/坏 role 的行导入被拒但照样 ACK（永远导不进去，留着堵队列）。
- **文档镜像**：`mediaType='document'`（storeMediaTx 白名单第四值），走既有 media inbox
  （幂等键/配额 3GB 共池/ACK 即删/TTL 全复用）。桌面落盘**与其它类型语义相反**：
  「插件文档/<原名>」**固定路径覆盖**（无日期层、无 marker——路径唯一是覆盖语义的锚点），
  `landDocumentAndAck`：字节先写同目录临时 key `~$awd-mirror-<UUID>.tmp`（`~$` 开头，监听、磁盘扫描与版本库都忽略）
  → `DocumentMirrorWriter.replace` 持 `withFileContentWriteLock`：留旧内容 → `StorageService.move`
  原子顶替（本地 Files.move，同卷原子；接口新增 default 实现）→ `createOrUpdateFile`。
  写失败旧文件完好、不 ACK、下轮重试；同字节重放无害。**字节先落、库后动的红线不变**。
  **旧内容留底**：`<数据目录>/mirror-previous/<项目号>/<路径哈希>.<扩展名>`，每个文件只留最近一份，开没开版本记录都一样，
  没有界面入口，删项目时一起清。已有的留底只在两种情形下被换掉：桌面又改了一次（旧内容不是上一份快照写入的，一定留）；
  或来了一份距上次留底已满 10 分钟的快照（窗口从上次留底算起，不因连续快照顺延）。新旧内容相同不留。留不成就不顶替、不 ACK。
  **绝不落一份不比已落盘的更新的快照**：收件箱不按文件去重，前一份因锁忙、下载失败或回执没送到而重来时，后一份可能已经落了。
  同一云端的同一账号下发、`createdAt` 与 `id` 都不晚于已落盘最新一份的 → 不下载、不落盘、不动留底，照常 ACK（云端标记已送达、删内容、不再下发），
  收件状态记 saved。`createdAt` 不带时区、`id` 各云端自己数：换了云端（按账户站点有两个）或换了账号
  （本机项目与 deviceId 不随账号变）就当没有记录、照常落盘；
  同一云端也要两者都比，时钟回拨时宁可多落一次。没有 `createdAt` 或 `id` 的照常落盘。
  上一份快照的哈希、上次留底时刻、已落盘最新一份的 `id`、`createdAt` 与来源（云端地址加账号）的哈希记在旁边的 `<路径哈希>-state`，重启后照样有效；
  缺失或损坏时旧内容一定留、收到的快照照常落盘。
  **更新快照不存版、不发 `onChangeSignal`**：两者都会开工作段并排上闲置结束，随后触发自动上传、挡住「取回最新稿」。
  首次收到（建行）照旧由 `createFile` 发信号。等不到写入锁（2 秒，`VERSION_BUSY`）时收件状态回到 pending，下轮再收。
  护栏 `DocumentMirrorLandingTest`、`CloudSyncUpdateTest.anUpdatedDocumentMirrorDoesNotBlockPullingTheLatestDraft`。
  插件端采集在 office-addin 领域（docSnapshot.js：Office getFileAsync(Compressed)/WPS
  FileSystem 探测链，拿不到只提示不硬凑）。
