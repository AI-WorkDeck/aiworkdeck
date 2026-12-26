# utility-tools / 文件暂存区、存储位置与回收站

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**文件缓存区（左下角「文件暂存区」）**：`FileStagingArea.vue`（纯展示，用量条读 `usage` prop）+ `pages/project-overview/stagingArea.js`（方法组）。`FileStagingArea.onDrop` 第 3 分支（真实 OS 文件 → `drop-files` → 宿主 `onStagingDropFiles` 借 `FileTree.importDroppedLocalFiles` 走 import-local 导入，dev-board#513 起不再有上传通道）读 `dataTransfer` 必须回落到 `window.event`——uni 重建的 `<view>` 事件没有它，详见 ref/sidebar-shell/file-drag-drop.md「drag 系事件是重灾区」。**物理形态是项目内名为 `__staging_area__` 的文件夹**，「加入缓存区」= `batchMoveFiles` 把已有项目文件移进去，没有独立的缓存区目录。
  **免费额度（PR-C）**：`service/quota/StageQuotaService.java`，未拥有 `stage.unlimited` 时上限 20 个文件 / 500MB。**实现是移入时拦截，已有文件一律不动**——`ProjectFileService.batchMove` 在循环前整体准入检查，超额抛 `StageQuotaExceededException` → GlobalExceptionHandler 转 `code=4003 + feature + usage`，前端 api.js 打 `err.quotaExceeded` 标记。移出方向永不拦截（否则用户无法自救）。跨项目 id 不参与计算（防越权探测文件大小）。**文件夹按它装的全部文件递归计数**（准入与用量同一口径）——文件树允许把整个文件夹拖进缓存区，只算 1 个条目 0 字节的话，套一层目录就能让两条额度同时失效。用量端点 `GET /api/projects/{id}/files/stage/usage?folderId=`，**folderId 是全局 id，必须 `checkFileInProject` 校验归属**（只验路径 projectId 的话能枚举他人项目任意目录的文件数与字节数）。与剪贴板同理，额度只在 local-mode 执行。

**文件存储位置（PR-C）**：`service/storage/StorageLocationService.java` + `GET /api/storage/location`、`POST /api/storage/location`（迁移，需 stage.unlimited）、`POST /api/storage/location/reset`（恢复默认，不需权益）。搬的是**全局存储根**（项目文件与缓存区文件的落盘位置），因为缓存区文件就是项目文件。迁移策略：**复制 → 校验文件数与字节数（含源侧复查）→ 落配置 → 换指针，原目录保留为备份绝不删**；任一步失败清掉本次复制的副本并保持原路径。目标必须是空目录或不存在，且与源不互相嵌套——**嵌套判断在 `toRealPath()` 之后做**，纯词法比较挡不住指向源内部的软链（会把源复制进它自己，在数据根里造出几百个垃圾目录）。**源侧要复查**：只比「复制前的源」与「复制后的目标」，迁移期间自动保存进已复制目录的文件两边数字仍相等，会被静默留在旧根。源目录不可访问时拒绝迁移（否则 copyTree 会把源建出来，「0 个文件迁移成功」）。配置落 `~/.aiworkdeck/storage-location.json`（不落 DB：存储根必须在 JPA 起来之前就确定）。`ProjectStorageResolver.globalRoot` 因此改为 volatile + `relocate()`；能热切是因为 DB 存的是逻辑路径、git 的 gitDir/workTree 每次现算。

**回收站「彻底删除」送系统废纸篓（dev-board#1051）**：桌面壳（`host.fs.trashItems` 存在，`FileTree.vue` 计算属性 `trashesToSystem`）下，单个与批量彻底删除（批量即「清空回收站」，没有单独端点）都走 `FileTree.permDeleteOne`：`GET /api/projects/{pid}/files/{id}/permanent/disk-paths`（仅 `security.local-mode`；物理路径经 `ProjectStorageResolver` 解析，与 `local-path` 同源；落在另一路径之下的子路径已折叠掉）→ 主进程 IPC `fs:trashItems`（`desktop/main/file-service.js` 的 `trashItems`，逐个 `shell.trashItem`，本来就不在算成功；只收已规范化的绝对路径，拒绝文件系统根、主目录及其祖先）→ **全部成功才** `DELETE .../permanent?diskHandled=true`（仅 local-mode 认，只清行不碰磁盘）。送废纸篓有一项失败就不清行，行留在回收站。非桌面壳原路（后端 `Files.delete`）。`ProjectFileService` 里磁盘半边（`collectPhysicalTargets`，缓存区目录与被活着的同名行占着的路径不在其中）与行半边（`purgeRows`）拆开，`diskPathsForPurge` 与后端直删共用同一份判定。护栏：`ProjectFileServiceTrashPurgeTest`、`ProjectFileControllerTrashDiskPathsTest`、`desktop/tests/trash-items.test.js`、`frontend/tests/project-home/file-tree-perm-delete-system-trash.test.mjs`。

## 已知地雷（节选）

- **权益失效不等于把人锁在外面**：`applyOnStartup` 无条件应用自选存储根（权益失效后数据照常读写），因此 `GET /api/storage/location` 与「恢复默认位置」都**不设权益闸**——否则 Key 被吊销 + 外置盘拔掉的用户既看不到自己数据在哪，也换不回默认位置。付费闸只加在「改到新的自选位置」这个动作上。
- `StorageException` 默认落到通用异常处理器会被替换成「服务器内部错误」（防路径回显）。存储位置那几条用户语言文案是在 `StorageLocationController` 里转成 `IllegalArgumentException` 才送出去的，新增可回显文案要走同一条路且确保不含路径。
