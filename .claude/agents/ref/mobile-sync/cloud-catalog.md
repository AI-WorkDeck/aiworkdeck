# mobile-sync / 账户统一目录与云项目

从 `.claude/agents/mobile-sync.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 账户统一目录与持久云归档（dev-board#1188，2026-10-11）

- `GET /api/mobile/catalog` 是账户级统一目录：`{projectUid,name,locations[]}`；位置为
  `desktop(deviceId,key,deviceName,online)` 或 `cloud(deviceId="cloud",key,cloudProjectId,online=true)`。
  项目名称不是身份。Project.uid 新建即赋 UUID，存量用 CAS 回填；桌面目录推 `projectUid`，
  老桌面缺字段时使用用户/设备/本地键的确定性 UUID，旧 `/mobile/projects` 不变。
- `ProjectRemote` 只有连接地址匹配当前 relay 站点且本地连接属当前用户才上报 `cloudProjectId`；
  云端再次验证云项目属当前账户。`AddinProjectLink` 影子容器折叠进同一目录条目，云位置带
  `archiveOnly:true`；它仅有插件归档内容，不能当桌面全部原件的替代来源。
- 文件身份复用 `ProjectFile.uid`（新建生成、存量 CAS 回填），LIST 的 `id` 仍是本地路由，
  增量 `uid` 是跨端身份。成功 LIST 的元数据存 `MobileProjectManifest`；
  `GET /catalog/{uid}/files` 合并云文件与最后一次桌面快照，每文件带 `source/deviceId/projectKey`，
  同 uid 优先云副本，无 uid 按位置+id区分。缺桌面快照或任一清单截断时 `truncated:true`。
  缓存只含相对路径与元数据，不含字节；桌面实时列表仍走 LIST。
- 云原件下载 `GET /catalog/{uid}/files/{fileUid}/content`：校验账号/项目归属，裸字节、
  `application/octet-stream` 与实际长度；持久原件不 ACK、不随下载删除。
- 采集仍用 `POST /mobile/media`，`deviceId=cloud` 与目录中的云 key 表示持久归档。
  `MobileCloudCaptureService` 在同一用户行锁事务下做幂等收据、订阅额度、临时字节落盘→move→
  文件元数据→`MobileCloudReceipt`。收据不走临时 TTL，重试原样返回身份，换项目重用 UUID 拒绝；
  `UploadResult` 和 `MediaStatus` 返回 `projectUid/fileUid/fileId`。回滚（含提交失败）删除新 blob。
- 临时中转池是 **200MiB 同时占用**，媒体与传输一起计算，ACK 即释放；Pro 持久池 **3GiB**
  独立计量。具体权益与通用云写入闸由 `CloudStorageQuotaService` 实施，不能退回机器级账户。
- 桌面 `AccountProjectCatalog` 挂左栏项目面板，所有位置可见，既有本地项目也能看云附件；
  本机代理 `/api/mobile-receive/catalog/*` 只在 local-mode 注册，持有设备令牌，渲染层拿不到令牌。
  请求与导入必须带当前账户二次哈希 `accountScope`，换账户立即拒旧面板操作；PULL UUID
  在用户确认报价后按账户/项目/来源持久化，重试不重复扣费；字节核长→move→建库后才 ACK。
- 插件优先用统一目录生成一条项目选项，普通云项目保持旧云 id，桌面项目仍走归档绑定。
  只有目录端点 404 才回旧 `/projects/my` + `/mobile/devices`，网络失败不可误报空目录。
- 验证：`ProjectCatalogServiceTest`、`ProjectCatalogIdentityRepositoryTest`、
  `MobileCloudCaptureServiceTest`、`MobileApiContractTest.unifiedCatalogAndCloudCaptureMatchSpecAndPreserveBytes`、
  `MobileRelayClientHttpTest.catalog*`。手机端以 OpenAPI 钉版文件为唯一接口来源。

## 2026-11-03 临时项目、转存与订阅接口（dev-board#1655/#1656）

`POST /api/mobile/catalog/default` 在用户行锁下复用同一 SCRATCH，返回 catalog project envelope；目录仅本人云项目可标 `isDefault/projectType`，不把桌面本地项目自动绑定云端。插件 ensure-addin-default 同样复用 SCRATCH，旧 BLANK 插件项目保留身份。

`POST /api/projects/scratch/copy-to-project` 复制选定文件/对话到本人可写正式项目，原件保留，新文件/会话 ID 映射返回；对话附件一并复制，临时附件须先落为项目文件。会话锁、项目锁、额度锁与事务保护复制；字节经哈希验证，无覆盖发布，失败仅清理本次生成文件。最多 500 文件、50 对话。`POST /api/mobile/assistant/conversations/{id}/copy-to-project` 是个人助理完整历史的独立入口，校验授权及运行状态，只复制记录及来源说明，`filesCopied:false`，目标成员可看副本。

验证：后端 9 类 131 测试通过，包括事务回滚/文件竞争、25轮完整个人助理导出、越权/运行中拒绝及 OpenAPI。
