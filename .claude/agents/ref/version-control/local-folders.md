# version-control / 本地文件夹项目与磁盘对账

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 手机移动恢复目录（dev-board#1607）

`.mobile-moves/` 是手机归档移动的独立恢复区，保留尚未完成清理的原件。项目解析器照常处理本地文件夹项目；现有隐藏文件扫描跳过它，`ProjectRepoService` 的 Git info/exclude 在 init/open 时追加 `.mobile-moves/`，包括嵌套项目。它不能位于关闭版本记录会递归删除的 `.awd/`。删除日志与物理恢复由 `MobileCaptureMoveFiles` 负责，版本模块不能清理该目录。回归 `MobileCaptureMoveFilesTest.pendingQuarantineSurvivesVersionShutdownAndNeverEntersGit` 使用真实 JGit、真实磁盘及关闭版本流程验证。

## 嵌套本地文件夹项目

确认后允许同账号父子文件夹各自作为项目；两项目中的普通文件是同一批磁盘文件，编辑、删除和版本退回相互可见。Git 仓库与数据库文件树仍按 projectId 分开，`WorkSessionService.repoLock` 对全部 localRoot 项目使用同一把稳定可重入锁，避免父项目切稿和子项目存档并发写读同一目录；托管项目仍各自加锁。本机不重叠目录的版本操作也会串行，这是避免动态父子分组时更换锁身份的最小实现。首次分类走 `hasLocalRootForVersionLock` 严格查询，查库失败或项目行尚不存在时不缓存为托管锁；保存变更保留最新作者入队重试，后台失败也释放调度标记，不丢失后续存档。普通文件解析的容错不变。

`ProjectRepoService.ensureExcludes` 排除任意层级子目录的 `.awd/`，当前根 `.awd/` 正常入历史。`stageAll` 还会从索引移除既有误跟踪子元数据（不删除磁盘文件），不能只靠 ignore；子目录 `__staging_area__` 存的是用户文件，仍按共享文件语义跟踪。逐文件恢复永不写/删嵌套 `.awd`；旧本地分支含子元数据时，建工作段/切稿/合并前追加一笔只移除子元数据的迁移提交，并只清当前索引，不触碰磁盘子元数据；因此旧 master 和已有 ACTIVE 工作段都能继续自动存档和正常收尾。原始 SHA 含子元数据时仍拒绝整树恢复并提示另存所需文件，旧提交内容可读且不改写。`NestedProjectVersionTest` 覆盖根清单保留、各层子清单排除、父切稿保留子元数据、旧索引清理与旧历史保护，以及父子版本锁的跨线程互斥。

## 关键文件地图（节选）

- 后端触发点：`ProjectFileService.signalChange()`与 `FileController.signalChange()` 两处调用 `workSessionService.onChangeSignal(...)`，都用 try/catch 包死、绝不阻断文件操作/上传。IDE 化本地文件夹项目（`Project.localRoot` 非空）另有 `LocalRootWatchService`（FSEvents 监听 + 防抖 800ms）触发 `LocalProjectService.reconcileProject` 对账——对账只写数据库、绝不写磁盘，新建/更新/软删除走 ProjectFileService 服务方法，signalChange 因此自带，**Finder 里的增删改同样进版本记录**。对账三条硬规则：无变化不动行（防版本噪声与修改时间失真）、回收站行不复活（软删除不动磁盘）、根目录不可达整体跳过（防外置盘拔出误判成全删）。**对账发的是扫盘信号（`onDiskScanSignal`，QA D10）**：结束工作先切主线再合并，本地文件夹里刚改的文件被改写两次、内容不变但修改时间变新，对账随即报 changed=1；这个信号排在仍持仓库锁的自动上传之后，以前会凭空开出一段新工作（交稿清单退回第 1 步、状态条一直「有改动还没交稿」）。现在没有进行中的工作段时，扫盘信号只在 `pendingChanges` 相对 HEAD 真有（`.awd/` 以外的）改动才开段；排队合并时普通信号不会被后来的扫盘信号降级。保存/上传/AI 等普通信号不变（数据库层的排序、回收站等只进清单的改动仍要开段）。护栏 `WorkSessionServiceTest.diskScanAfterEndSessionDoesNotStartAPhantomSession`。
  - **反过来，应用里对文件夹做的事必须落到磁盘上（dev-board#885）**：对账以磁盘为真相源，「行在库、目录不在盘」就判成律师在 Finder 里删了它。`ProjectFileService` 在本地文件夹项目里：新建/恢复/复制/会话文件夹都 `materializeLocalFolder` 建目录；文件夹改名/移动走 `relocateLocalFolder` 整体搬目录并改写子孙 `filePath`（搬不动就抛错回滚，大小写改名借临时名过渡）。此前这几处只落库——空文件夹在下一次任意磁盘变化（新建文档、保存、写 `.awd/`）触发的对账里必进回收站、恢复后再进；改名被对账撤回并连子孙一起送进回收站；移动在原位置导回幽灵。唯一例外是根下的 `__staging_area__`（`ProjectFileService.isRootStagingFolder`）：不建空目录、对账的删除同步也跳过它。解析器是字段注入（`setStorageResolverForTest`），手工 new 的实例里整段跳过。护栏 `LocalProjectServiceTest` 的五条 #885 用例。
  - **监听状态必须可观测**（2026-08-17）：`ensureWatch` 返回 boolean、另有 `isWatching(projectId)`，两者都以「事件循环还活着」为准。`DirectoryWatcher.watchAsync` 把注册（`registerPaths`）**同步跑在调用线程上**、只把事件循环丢给执行器，注册异常与事件循环中途死亡**都只体现在它返回的 future 上**；早先把这个 future 丢掉，于是 inotify 名额耗尽、权限被拒、目录刚好被移走这类失败全都静默——日志照打「已监听项目文件夹」，用户在 Finder 里的改动从此不再同步且毫无线索。现在 future 的完成会打 WARN 并按实例清除已注册状态（不误伤已重建的新监听），因此下次 `ensureWatch` 能重建。**推论：挂载不需要 sleep 等**——`watchAsync` 返回即已在监听，测试里拿返回值断言就行。
  - **启动注册不阻塞 Ready**（2026-10-25，dev-board#1472）：存量 localRoot 注册是 `watchExecutor` 上唯一可取消的后台任务；不得占用防抖/对账专用单线程，否则一个大目录扫描会阻塞另一项目的 Finder 通知。明确打开同一项目仍等待那一次注册，其他项目不共用扫描锁。stop/shutdown 使迟到注册失效；`ProjectService.ProjectDeletedEvent` 仅在删除事务提交后发出，已删除 ID 的迟到打开不可复活，回滚保持原监听。注册成功后另做本代补偿对账，捕捉排队期间成为监听初始基线的文件变化。权限查库/SSE 发送不持生命周期锁；macOS 注册与关闭共用底层 monitor，未注册完成时只撤代，交由注册 finally 关闭。`LocalRootWatchStartupTest` 与真实 H2/HTTP/文件变动测试覆盖这些竞争；这不代表 JPA 已移出启动链。

## 同一路径只登记一条（dev-board#3044）

病灶：应用的操作先写盘、后提交登记（解压、复制文件夹可长达数秒），对账在中间看到「盘上有、库里没有」，就另建一套行，「不给 AI 看」的标记不在新行上，直到下一次对账才合并。规则：

- **对账让开应用正在用的路径**。应用写盘前经 `claimPath` / `requirePath` / `reserveNewPath` 占住路径到事务结束。对账新建行、认外部改名、出索引之前先问 `ProjectFileService.pathBusy` / `pathHeld`（含上级文件夹）；被占就跳过，并在占用者身上登记，对方提交或回滚后发 `ReconcileDeferred`，`LocalRootWatchService` 再对一次账。**新增「先写盘后登记」的路径，不占住就会重复。**
- **落库前重查**。`saveFilesBatchSafely` / `saveFoldersBatchSafely` 在自己的事务里先占路径再查同一位置的在用行，已有就不建；文件夹用已有那条继续往下走。出索引用五参 `forgetVanished`：先占路径，再读最新的行判一次。
- **文件已写好再来登记**（`createFile` / `createAiBlockedFile` / `registerFile` 带 `filePath`）：对账先登记了的，沿用那一条（编号与标记不变）。只认 `metaJson` 为空、同父同名同路径的行；带着 `metaJson` 的仍按同名报错。
- **已经多出来的旧行**：`healExistingRows` 与 `OrphanParentReconciler` 留**最早那条，编号不变**（对话附件、记忆来源、标签、任务、证据链都按编号指过来，「不给 AI 看」对旧对话的拦截也按编号认）。`DuplicateFileRows.mergeFields` 把其余几条的标记和设置并进来：「不给 AI 看」任一有就有，律师标的压过推测的；标记时间在并之前还有一条 AI 读得到时取现在，否则取最晚的；客户可见要每一条都可见才留（撤回没有留痕；宁可让律师重新打开，也不把撤回的文件再给客户看），不一致时记 WARN；恢复材料、`metaJson` 等留下的为空才继承；由哪些录音和转写稿写成（`transcriptSources`、`transcriptRecordings`）取并集。都不碰磁盘。
- **引用改指**：`DuplicateFileRows.repoint` 与去掉多余行在同一事务。哪些表改指、哪些不改和原因都写在那个类的 `BY_ID` / `ONE_PER_FILE` / `BY_UID` / `ID_LISTS` / `LEFT`；表格审阅插件文档里的 `row:<文件>`、`rv:<文件>:<列>`、撤销用的快照、解析结果里提到的项目文件，以及转写时取过名字的材料（`MeetingTranscriptAttempt.termsJson`，不改的话转写稿会当成材料找不到，一直读不了）一起改。`beforePurge` 在改指之后调：并掉的录音由留下那条接着管。**新实体加了指向文件的字段要登记进去**，`DuplicateFileRowsTest` 对着全部实体核对。活动流水、审计、消息中心、来源快照这类历史记录不改。
- **解压先写暂存处**（`ExtractionStaging`）：字节写进项目内 `.awd/extract-<uuid>.tmp`，校验、登记全部做完，提交前才一次改名移到正式位置，不覆盖不合并；被占用时有限次重试，仍不行就整体退回。从开始到事务结束，两处都对 AI 不可读（`covers`，接在 `aiBlockedOnDisk` / `aiRefusalOnDisk` 里）。
  - 失败只清自己写的：暂存处整棵删；已移过去的按清单，只删大小、修改时间、文件标识都没变的，再删空下来的文件夹。删不掉的先不许登记（`leftover`），之后再清。
  - 被强行结束时，存储目录下 `.awd-extract/` 留着记录，下次启动在对账之前按记录清（`recover`）。**没有记录的暂存目录可能是同步盘上另一台电脑的，不动。**
  - 暂存名必须是 `extract-*.tmp`：版本记录按 `/.awd/*.tmp` 排除。对账、检索、版本记录、知识库同步都跳过 `.awd/`；`list_files`、`search_project_files`、`read_file` 指名去看也当作不存在；关闭版本记录时的清理要绕开它。
  - 官方云照旧直接写正式位置，失败由空间配额那套清理。
- 占用只在本进程内有效。版本操作不是一个事务，`ProjectFileService.holdProject` 期间对账让开整个项目，并集应用清单时先沿用同位置的在用文件和文件夹。官方云没有文件夹对账，占用一律放行。
- **恢复原文**：`SensitiveController.together` 把占路径、定名落盘、登记（含「不给 AI 看」）放进一个事务，失败时盘上和登记都回到之前。

### 版本操作带进来的「不给 AI 看」

合并、切稿、退回、取回都是先写盘后登记，冲突时还要等律师裁决。`version/IncomingFiles` 在**写盘之前**把带标记的路径记进 `<仓库目录>/awd-incoming`（重启后照样有效），记着的路径经 `ProjectFileAccessService.IncomingPlaces` 对 AI 一律不可读，按路径直接读盘的工具也一样；用户自己新放进来的文件不受影响。

- `receive(from, refs)` 用于别人的版本：对方没有清单或清单读不出来，它要写的文件全部先挡住。`receiveOwn(refs)` 用于本机自己的历史：没有清单是正常的，只有读坏了才全部挡住。
- 收尾一条规则：仓库还在合并中就全部留着；否则文件没动过或已不在的划掉，行自己有标记（含律师改回）的划掉，还没人决定过的记成推测的「不给 AI 看」再划掉（律师可以改回）；盘上有、还没有行的继续挡，等下一次对账末尾 `settleIfIdle`。
- 「两份都留」另存的那一份写盘前调 `also`。
- 每次判断 AI 能不能读都会问到它，所以**平时只看 `awd-incoming` 和 `MERGE_HEAD` 在不在，不许打开仓库**：仓库目录属于另一个项目时打开会抛错（dev-board#2204），那时文件必须照常可用。它挂在静态位置上，抛错会连累全部文件操作。
- **新增会改写工作区的版本操作必须包在 `receive` / `receiveOwn` 里**，调用方先持版本锁；body 里不许联网。

回归 `LocalFolderSingleRowTest`（真监听、真库、真磁盘；`-Dsingle.row.rounds=N` 加轮数）、`LocalFolderIncomingFilesTest`、`ExtractArchiveStagingTest`、`ExtractArchiveKilledTest`（真的杀进程再启动）、`DuplicateFileRowsTest`、`OrphanParentReconcilerTest`。

## 本机磁盘对账完成通知（dev-board#1381）

插件文档回传（dev-board#3003）用本服务的 `withReconciliationLock` 与导入/对账串行：目录登记和文件最终发布各为一段，
下载不持锁。顺序为目录锁 → `withFileContentWriteLock`；不能从已持版本锁的路径反向等目录锁。
这样对账看到的文件大小/修改时刻已经登记，不会把接收本身当成 Finder 编辑；真正的外部修改仍经 `onDiskScanSignal` 开段。

`LocalRootWatchService.scheduleReconcile` 等整轮 `LocalProjectService.reconcileProject` 返回且 `changed()>0` 后，由 `LocalProjectFileChangeService` 通知订阅的文件树；对账各项独立事务此时已提交。无变化、不可达根目录与失败不广播，不靠 AI 会话的 `EditorBridgeService` ThreadLocal 发 `refresh_files`。

`GET /api/projects/{projectId}/files/changes` 是本机项目专用 SSE（`LocalProjectFileChangeController`）：仅 local-mode，校验当前身份、项目读取权限、非 CLIENT 角色及 localRoot。事件 `ready` / `files_changed` / `ping` 只携带 projectId，不携带文件名或绝对路径；发事件前重查权限，撤权后关流；15 秒心跳，完成/异常/停止时释放订阅。`OpenEntityManagerInViewConfig` 的排除路径必须包含 `/api/projects/*/files/changes`，不得让长连接占住 JDBC 连接。

前端 `projectFileChanges.js` 用 fetch 流携带既有认证头；ready 与变化重拉列表，ping 只续期，45 秒断流检测，短连接1–30秒退避，401/403/404停止。切项目/卸载abort；重连ready补读断线期间变化。文件树请求序号防止回焦时旧列表覆盖对账后的新列表。窗口focus刷新仍保留为补充，不再是外部移动后的唯一刷新来源。
