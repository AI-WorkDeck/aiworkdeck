# office-addin / 项目目录、归档绑定、传输与文档镜像

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 核心契约（节选）

- **跨设备文件传输面板**（dev-board#251）：`lib/transfer.js`（模块级 store + `/api/mobile/transfer/*` API 封装 + pollUntil 轮询辅助，requestId=crypto.randomUUID）+ `components/TransferPanel.vue`（全局 overlay，z-index 45，已加进 i18n.test.js 的 SCAN_FILES）。两个入口：项目下拉选中 remote:: 项（预选设备/项目）与 ChatView「+」菜单「跨设备文件」。拉取成功后可经 chatSession.toggleAttachedFile 附进对话；投送只支持云项目既有文件（投当前 Word 文档未做）。等待文案要如实说明 B 机约 1 分钟一轮轮询、首个响应通常 1-3 分钟。选中文件后先定下要存进的项目（`resolvePullTarget`），报价和拉取都带 `saveProjectId`；存不进时报价那一步就被拒，只显示原因（没有云空间、空间满了分开写），不出「确认拉取」。正在传或正在存时（`pullBusy`）锁住电脑、项目、刷新清单和文件列表；建拉取和存进项目没拿到答复（断网、5xx）时用同一个编号自动重发两次，服务端明确拒绝的不重发。传输契约与计费红线见 ref/mobile-sync/file-transfer.md「跨设备文件传输」节。
- **项目下拉的远程设备分组 = 归档绑定入口**（dev-board#250 → #297 语义升级，2026-08-30）：`refreshProjects` 顺带拉 `fetchMobileDevices` 渲染 `<optgroup>`，远程项目 option 的 value 是哨兵 `remote::<deviceId>::<key>`。**选中即绑定**（不再是打开传输面板——传输面板入口只剩「+」菜单）：`bindRemoteProject` 调 `POST /api/projects/ensure-addin-link` 拿云端影子容器项目 id，`projectId` 切到影子项目（会话/附件/上下文链路零改动），绑定映射存 `awd_addin_archive_links`（localStorage+OfficeRuntime 镜像，权威源是 `GET /api/projects/addin-links`，refreshProjects 先 merge 它——**否则「记住的项目已不存在」判定会误清绑定的影子项目**，那条判定已加豁免）。select 显示值走 `selectValue` computed（有绑定时落到远程条目；设备离线/目录被顶时 `boundOrphanOption` 补一个兜底选项防显示空白）。绑定项目的对话经云端 outbox 镜像进桌面项目 AI 历史（来源标注靠 chat 请求新字段 `officeFamily: 'office'|'wps'`），文档经 media inbox `document` 类型镜像落「插件文档/」（见 ref/mobile-sync/addin-mirror.md「插件归档双镜像」）。
- **文档镜像采集（dev-board#299，`lib/docSnapshot.js`）**：轮次终态（finishStreaming 单点）且本轮有成功**写入类** office_command（`isReadOnlyCommand` 名单外都算写）且项目有绑定 → `captureDocumentBytes()`：Office 面 `getFileAsync(Compressed)` 4MB 分片（**网页版 Word/Excel 拿不到**；取到的是内存态还是上次保存态官方无断言，按「镜像可滞后」接受）；WPS 面 `FullName + Application.FileSystem.readAsBinaryString` 探测链（**真机未验证**，产物必过 ZIP 头校验）。SHA-256 去重（哈希上传成功才提交）、50MB 上限、失败静默下轮重试；**拿不到字节只提示一次不硬凑**（维护者拍板）。上传走 `uploadRelayDocument`（POST /api/mobile/media multipart，clientMediaId=UUID）。新增写入类命令不用动这里；新增**只读**命令要进 `READ_ONLY_COMMANDS` 名单（漏加只是多拍无害，加错会漏归档）。

## 统一项目目录（dev-board#1188，2026-10-11）

`App.refreshProjects` 读取 `/api/mobile/catalog`，`lib/projectCatalog.js` 按 projectUid 生成一条选择项；
已有普通云项目保留其云 id，桌面项目选在线位置并走既有 ensure-addin-link 归档绑定。
同名不同项目不合并；影子容器属于同一项目的云位置，不能与完整桌面原件混同。
目录接口仅 404 兼容旧设备列表，连接失败显示原有重试入口；护栏 `projectCatalog.test.js`。
