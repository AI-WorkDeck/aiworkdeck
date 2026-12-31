# sidebar-shell / 文件存储、回收站与本地文件夹

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **`parent_id` 的 `0` 与 `NULL` 在前后端不是一回事，归一只有服务层一个出处**
  （dev-board#457）。前端 `utils/fileTreeBuild.js` 的 `normalizeParentId` 把
  `null/undefined/0` 一律当「根」画；后端的同名查重却是
  `(:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId)`——`0` 与 `NULL`
  是两个不同的父节点，根下同名的那个不算冲突。Agent 的 `create_folder` 把「放根目录」
  写成 `parentFolderId=0`（LLM 的惯用写法）就会落一批 `parent_id=0` 的孤儿行：
  资源管理器顶部看着多出一个「空的」重复文件夹，刷新重启都在（孤儿那条的物理路径在
  缺失的父节点处断链、正好落回根，目录确实存在，本地对账的删除同步就判它「还在」，
  永不清理），而没能落到磁盘的那几个孤儿会在几十秒后被同一次对账静默软删除。
  归一与校验现在只有 `ProjectFileService.resolveParentId` 一处（`createFolder` /
  `createFile` / `move` 三个入口首行调用，`0`/`null` → 根，其余必须是本项目里一个活着的
  文件夹）；`ProjectFileController.checkParentFolder` 只是 HTTP 路径上更早的一道，
  AI 工具、插件宿主、内部落盘服务都不经过它。**新写「读了 parentId 再自己查同级」的
  代码，先过一遍 `resolveParentId`**（`LitigationVisualTools.createFolderTolerant`
  就是这么栽的：不归一的话兜底查同级永远查空，本该复用同名文件夹变成硬报错）。
  存量脏行由启动期对账 `service/maintenance/OrphanParentReconciler` 一次性修复
  （归位 / 并进根下同名文件夹 / 去掉指向同一份字节的重复行，只动数据库不碰磁盘）。
- **回收站只收应用内亲手删的东西（v0.49.0 BUG-02/03）**：本地文件夹项目对账
  （`LocalProjectService.reconcileProject`）发现「行在库、盘上没了」走
  `ProjectFileService.forgetVanished`——连子孙（含其中回收站行）直接出索引、不碰磁盘、照发版本信号，
  **不再**软删进回收站（此前 Finder 一次删 100 个文件，回收站多 100 条还原不了的幽灵）。
  彻底删除对「记录已不在」幂等成功：`permDelete` 服务层与控制器 `/{fileId}/permanent` 都先查
  `findFile`，不存在直接回 `code:0`。前端批量彻底删除先用 `fileTreeRecycle.collapseToTopmostSelected`
  折叠掉被勾选祖先覆盖的子孙，删完从服务端重拉回收站。别再写「按 HTTP 404 判已不存在」——
  全站 HTTP 恒 200，那个分支永远不会走到。
- **回收站标题计数 = 可见行数（dev-board#1019）**：回收站视图的 `displayFiles` 走
  `fileTreeRecycle.computeDisplayFiles`，**不套**文件视图的系统文件夹名 / 暂存区 id 两道过滤——
  标题按 `recycleBin.length` 计数，藏掉的行就是「回收站 (2)、列表空」、用户删不掉的幽灵。
  后端 `getRecycleBinFiles` 不列根级 `__staging_area__` 空壳（`isRootStagingFolder` 且
  `countByParentId==0`，v0.49.0 前对账攒下的，一个项目几十个）；装着文件的缓存区照常列出，
  前端 `displayName` 显示成「文件暂存区」。彻底删除根级缓存区**不删目录**（与活着的缓存区同一个
  物理目录），子文件按各自 `filePath` 删。护栏 `ProjectFileServiceRecycleBinGhostTest`、
  `tests/project-home/file-tree-recycle.test.mjs`。
- **彻底删除不碰被活着的同名行占用的物理路径（dev-board#1020）**：软删除不动磁盘，
  `createFolder` 的同名查重只看活着的行（`createFile(FAIL)` 遇到名字只被旧内容占着时加编号，见 `NewFileHeldPlaceTest`），于是「删 A → 再建 A」后回收站里的旧 A
  与新 A 是同一个目录，两边同名子文件的 `filePath` 逐字相同。`purgeRecursive` 删磁盘前过
  `physicalPathUsedByOtherRow`：文件看有无别的登记指着同一个磁盘文件，文件夹看有无别的文件夹算出同一目录、
  或别的登记的文件放在这个目录里；路径不分大小写、不分 Unicode 写法比较（`foldPath`，与系统语言无关，不用 SQL 的 LOWER），再用 `StorageService.isSameFile` 向磁盘核对；一次彻底删除只取一遍登记（`otherRows`）。
  回收站里的登记也算占用，这次一起删掉的不算。占用就只删行不删磁盘（本地存储的目录删除本身不递归，新 A 里不同名的文件原本就撞不上；
  撞上的是同名子文件被删字节、空的新 A 目录被删后对账把它判成已删除）。护栏 `ProjectFileServicePurgeSameNameTest`、`ProjectFileNameCaseTest`。
- **文件名只差大小写**（Mac / Windows 的磁盘不分大小写）：改名与移动走 `StorageService.move` 一步完成，
  不拆成「写新、删旧」；磁盘改名失败整笔不改，事务回滚时搬回原名（`onRollback`，后登记的先撤销）。
  本机导入（`importLocalPath`，含文件夹）只有活着的完全同名项报错，其余位置被占的情形（只差大小写或 Unicode 写法、
  回收站里的、磁盘上没登记的）一律加序号另存，前端用 `editor.copySavedPlain` 说清实际名字。判断「目录名变没变」要比字符串：
  Windows 的 `Path.equals` 不分大小写。`ConflictPolicy.RENAME` 的查重在登记层面同样不分大小写。
  上传、新建文件、移动、改名、复制、解压先按精确名字查重（那条查询不动），再由 `diskNameUsedByLiveRow` 向磁盘问一句：
  那个位置已有文件（夹）、而且另一条活着的登记指着同一个，就按各自的同名规矩办（报错或加序号），不替换。
  只被回收站里的登记或没登记的文件占着的情形不在这里管。对账（`LocalProjectService`）自己成批建行，不走这些入口。
  护栏 `ProjectFileNameCaseTest`（自己探测所在的盘；`desktop-build.yml` 在 Windows 与 macOS 上也跑它）。
  版本退回 / 切线也不再把活着的缓存区软删进回收站（#1021，见 version-control.md）。

## 独立文件工作区（dev-board#1212）

系统打开方式与文件菜单共用 `utils/ideOpen.js` / `localOpenCoordinator.js`，单文件调用 `POST /api/projects/open-local-file {path}`；返回隐藏的每用户 `projectType=LOOSE_FILES` 工作区和 `file`。单文件不再切父目录项目；不同目录的文件进入同一工作区标签，重复打开聚焦已有标签。`hasProject` 保留编辑/AI上下文，`hasNamedProject` 控制项目管理入口；内部工作区不进最近项目/项目列表，不初始化暂存区、协作、版本和成员面板。

工作台 mounted + restoreTabSnapshot 完成后注册打开接收器；只在 unload/销毁注销，不能在最小化的 onHide 注销。切工作区先等 `leaveWorkbench` 保存和导航回执，失败留原页；目标就绪超时从导航完成后计算，不把旧文档保存时间算进去。

后端 `LocalProjectService.openLocalFile` 只登记明确选中的真实文件，`ProjectFile.externalPath` 不出 JSON。`ProjectStorageResolver` 按精确 key 映射外部文件，不授予父目录/兄弟文件访问；原文件保存先完整写同目录临时文件再替换，缺失或符号链接重绑失败，不重建原件。独立文件不启用 Git 项目版本，也不参与自动手机目录/备份；结构改动（删除/移动/改名）由 Finder/资源管理器处理。后端回归 `LooseFileWorkspaceTest`，前端 `loose-files-workspace.test.mjs`、`local-open-coordinator.test.mjs`。

## 嵌套文件夹打开（dev-board#1305）

`LocalProjectService.openLocalFolder` 在新项目与已有同账号项目有父子目录关系时，先抛 `NestedFolderConfirmationRequired`；`ProjectController` 返回 `code:0`、`data.requiresNestedConfirmation` 与 `overlappingProjectNames`，此时没有创建目录、项目或导入文件。共用入口 `ideOpen.launchProject` 展示「继续打开 / 取消」，确认后带 `allowNested:true` 重试同一路径，创建/打开所选目录的独立项目。已登记的相同目录照常复用，不重复提示；精确查询与列表查询之间并发登记的同一路径也须排除出嵌套判断，复用权限仍由锁内 `resolveProject` 校验（dev-board#1466，确定性 H2 时序回归覆盖所有者、授权协作者与无权限账号）；跨账号重叠仍拒绝且不泄漏项目名；案件库 clone 的非空与嵌套限制未放开。

父子项目引用同一批真实文件，编辑、删除、退回版本彼此可见；数据库文件行和根 `.awd` 清单分别属于各项目。版本层排除子目录 `.awd` 并保护旧历史，详见 version-control.md。验证覆盖取消不落盘、两个方向、重开幂等、各项目独立索引与对账、前端系统打开/新建/菜单共用流程。

## 存储写入与还原契约（隐藏缺陷 B1）

- `LocalFileStorageService.save()` 托管文件改为同目录 `~$awd-save-*.tmp` + 原子替换，写入失败原文件不变。
- 分块上传 `ProjectFileContentService.publishUpload`：offset>0 时 `当前大小==offset` 才追加；已经写过那一段的**比对内容**：相同视为重试、幂等成功，不同回 409 `UPLOAD_CONTENT_MISMATCH`；中间缺一截回 409 `UPLOAD_OFFSET_MISMATCH`。
  显式 `offset=0` 的第一段晚到时，文件已够长且开头一致就当作已存过，**不截短**；不带位置的老写法照旧整份覆盖。
  重复的那一段不再多一条版本记录、不重跑索引和自动打标签；最后一段（带 `X-File-Total-Size`）齐了才做一次收尾（dev-board#3198，`UploadRepeatTest`）。
- `ProjectFileService.restore` 原位置有同名活行时抛 `IllegalArgumentException`（前端沿用通用还原失败提示），不做自动改名。
