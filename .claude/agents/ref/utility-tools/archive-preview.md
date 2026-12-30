# utility-tools / 压缩包内文件预览与拖出

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 压缩包内文件预览与拖出（dev-board#1357/#1358，2026-10-19）

`isEditorOpenableFile` 必须在 wpsFileId 兜底前排除 zip/rar/7z，否则实际工作台把压缩包送进 LOWA。`FilePreview` 保留整包列表与解压入口，`ArchiveEntriesPane.vue` 提供列表/右侧只读预览。
单条目 GET `.../archive/entry?path=...` 只读、128MiB 流式限额；本机 ZIP 直接 seek，按住方向键合并连续选择，避免每次载入整个包。POST `.../archive/import-entry`
收 `{path,parentId}`，同项目写权限、临时文件完整写入后经 `moveNew` 无覆盖发布，事务失败清理；不经 `createFile` 的空模板路径，磁盘尚未索引的同名文件也拒绝覆盖。文件夹及嵌套包需先解压，RAR5/加密限制沿用。
子预览走 `FilePreview.sourceUrl` 的已准备 blob，不伪造项目文件 ID；音视频通过 `MediaPlayer.sourceUrl`，
不出现转写写入入口。选择切换中止旧请求、释放 blob；FilePreview 卸载或换文件也中止旧图片 XHR 并作废代次。

原生拖出先经受限 `host.fs.cacheArchiveEntry({name,bytes})` 生成真实临时文件，主frame限定、128MiB单项/
1GiB总预算，相同文件名+内容复用；临时文件保留到进程退出，不能在 dragend 删除，接收软件可能迟读。
未准备完时内部复制仍可用，向外拖出提示先等待预览准备；缓存失败有重试反馈。
包内拖拽只用 `archiveEntryDrag.js` 专属 MIME/全局兜底及 `archive-drag-end`，**不发普通
`file-drag-start`，不写 `__checkbaDraggedFile`**，否则 LOWA 会为不存在的项目文件挂证据接收层。
FileTree 的节点/根/空白落点先认包内载荷，先同步快照与 claim 再 await 导入；清理复用
`installExternalDragCleanup`，仅安装一套，不再叠 `startExternalFileDrag` 的第二套。
包内条目与普通文件一样，拿到真实同步 dragstart 事件后、原生临时路径准备好时先
`preventDefault()` 再启动 Electron 拖拽，避免两套拖拽竞争宿主输入。原生启动成功不等于结束；
启动失败必须结束本次包内身份并提示，旧请求迟到失败不得清理或提示覆盖新手势。
回归：`archive-entry-preview`、`archive-media-lifecycle`、`file-tree-archive-drop`、desktop `file-drag`。
