# version-control / 存盘、版本锁、增量存档与大文件

从 `.claude/agents/version-control.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 本地项目保存与版本锁范围（dev-board#1529）

`WorkSessionService.repoLock` 的本地项目使用 `PathScopedRepoLock`：每次外层获取按当前物理根目录（解析符号链接，包括尚不存在路径的最近已存在祖先）与活动范围比较，仅相同或祖先/后代目录互斥；独立目录与兄弟目录可并行。不能退回所有本地目录一把锁，也不能仅按首次打开时的父子分组：后来打开的父目录仍必须等待已活动子目录。根解析在注册表锁外，解析失败不作无冲突降级；同项目重入沿用外层范围。现有业务只在同项目嵌套；跨项目扩大范围遇到其他线程持锁直接失败，不能形成两方升级死锁。只读轮询不得插队到已等待的重叠保存之前。

上传仍只等待真实相交版本操作两秒，超时回 `423 VERSION_BUSY/writeState=not_started`，未写文件。编辑器仅对这个精确回执重试原导出字节，最多三次、每次间隔一秒；持有原保存 lease 并在重试前核对文件/项目/世代/重载与恢复屏障。持续忙碌保留未保存提示和手动重试；网络失败、未知保存回执及 local-content 协议不套用该重试。回归：`PathScopedRepoLockTest`、`NestedProjectVersionTest`、`FileContentCoordinationTest` 与 `libre-save-recovery.test.mjs`。

## 小文件保存与增量存档（dev-board#1650）

`commitAll` 复用本次只读 `Status`，仅暂存 modified/missing/untracked/conflicting 路径；已正确暂存的条目直接保留。旧的两轮全目录 `add` 会重新过滤和压缩未改动的历史原始大文件，长时间占用版本锁，导致 Markdown 和 Office 文档上传持续收到 423。初始化、合并等调用仍保留原全量路径；指针形状的原始用户文件必须强制编码，嵌套项目元数据清理不能因候选为空跳过。不能取消保存与版本操作互斥，也不能把延长重试当作根因修复。首次新增大文件仍可能耗时，本改动不承诺所有版本操作无等待。

回归：`ProjectRepoServiceTest.smallSaveDoesNotRestageUnchangedFilteredBlob` 使用真实 JGit，验证小文件修改/新增/删除后不再次暂存未修改大文件，并回读提交内容；另跑 `CommitLargeFileFilterTest`、`NestedProjectVersionTest` 与保存协调测试。Word/PPT/Excel 共享 LibreOfficeEditor 上传路径，Markdown 使用 PlainTextEditor；PDF 预览本身没有同类自动保存入口，不以其只读预览代表编辑保存通过。

## 大项目提交收尾的增量暂存（dev-board#1653）

`mergeCore` 干净合并和 `commitMergeResolution` 裁决收尾同样复用 `stageAll(git, status)`，不能只优化 `commitAll`：JGit 已将合并结果放入索引，再全量 add 会重新过滤、压缩未改变的历史大文件，持有项目锁阻塞保存和后续提交。保留双亲命名提交、混合旧格式指针转义、嵌套元数据清理与实际裁决变更。裁决前状态读取失败仍沿用全量暂存兜底，不吞掉用户改动。

回归 `ProjectRepoServiceTest.sessionMergeDoesNotRestageUnchangedFilteredBlob` 使用真实 JGit 与对象存储计数，覆盖单人收尾、三方干净合并和裁决落盘；同时核对大文件字节、新增/删除、主线保留、双亲和署名。现有 `CommitLargeFileFilterTest` 覆盖指针字面量兼容。

## 上传与 text_* 的内容发布协调（2026-10-25）

`ProjectFileContentService` 只收拢 `FileController.uploadFile` 和 `TextFileEditTools`，继续以 JPA 为权威。云配额启用时先拒绝长度未知的请求，不读取正文或创建暂存文件；其余上传先接收完整的本次 HTTP 请求到临时文件，再经 `WorkSessionService.withFileContentWriteLock` 复用现有 `repoLock`；AI 查找替换的读、转换、写在同一把锁内。localRoot 仍共用稳定锁，不能另造 per-file 锁。等待最多 2 秒，删除后的项目拒绝发布。锁前拒绝已有事务，锁内开启自己的短事务，云配额顺序为 repo→事务→owner 行锁→发布/严格配额元数据；禁止在已有 owner 锁内反向等 repo。

事务起点清理 OSIV 预检缓存后重新查询文件、项目负责人、成员角色和账户客户角色。云配额等待结束后再清理重查；负责人或配额所检查的路径/大小随后变化则拒绝本次发布，不能把旧额度结果用于新目标。可选修改时间/大小用限定 UPDATE，只改这两列且要求 id/projectId/path/未删除仍吻合；0 行或失败只记录，不把已写字节误报为回滚。云配额严格记账失败仍沿用失败响应。存储层普通覆盖本身不是跨文件系统/数据库原子事务，磁盘中途失败仍可能产生未知结果。RAG（含 CallerRunsPolicy）、版本信号和编辑器通知在锁外。索引/标签任务提交被拒绝也只记录，不把已保存字节报成失败，完成上传仍发一次版本信号。

只有尚未进入发布体的锁忙碌返回 HTTP 423、`code:-1`、`reason:VERSION_BUSY`、`writeState:not_started`。409 继续专属移动/删除保护；不能把下游失败或网络结果未知标成未写。前端保持脏状态，允许手动重试。本片分片逐块仍使用 save/append 和原完成判定，**不保证整个多请求分片过程原子**；中间块不发版本变更信号。

未接入此入口的 `ProjectFileService.overwriteTextContent`、rename/move/delete/permDelete、目录对账和其他内部写路仍有自己的原契约；不能据本片宣称全正文写入闭环、结构竞争已解决或数据库已移出启动。回归：`FileContentCoordinationTest`、`FileContentLockTest`、`ProjectFileContentJpaTest` 加既有上传/文本/嵌套项目版本测试。

## JGit 过滤流的磁盘溢出回归（dev-board#1242）

本地对象过滤启用后，普通文件超过 JGit 的 1 MiB 临时缓冲阈值也会落临时文件；旧 6.9 的 `WorkingTreeIterator.computeLength` 使用 `FileInputStream.skip`，在 Unix 上可越过 EOF 持续循环，使初始化/重新开启版本记录卡住。依赖升级到 `7.7.1.202607240634-r`，含上游 `d0ebb2a70e44` 的 `Files.newInputStream` 修复；不能靠加长请求超时解决。`VersionFilterSpillTest` 用可强制回收的子 JVM 覆盖普通文件与媒体对象、提交/恢复/删除历史后重开，防止回归挂死整轮测试。

## 已知地雷（节选）

39. **读入内存与完整恢复分开（dev-board#1223）**——`readBlobAtCommit`/`blobAt` 对对象真实大小维持 50MiB 内存闸，给文本提取/结构化对比用。`openBlobAtCommit`、`blobSizeAtCommit`、`copyBlobAtCommit` 支持任意大小流式读取与原子替换；版本下载端点走 `StreamingResponseBody`。退回、服务端 ingest、冲突 MAIN/DRAFT/BOTH、中止合并全部走完整内容流，不能再调 byte[] 入口。checkout/merge/退回在写工作区前验证目标对象；本地缺失或损坏时只有明确恢复路径允许调用 `MobileRelayClientService.restoreVersionObject`（仍受云备份同意/账户归属约束），断网或未开启则失败且不替换当前文件。普通保存与 status 不联网。
40. **崩溃/被强杀残留的 `.git/index.lock` 会让自动存档从那一刻起永久静默停摆**（同批修复）——JGit 的 `DirCache` 撞上残留锁必抛 `LockFailedException`，进程内的 `repoLock(projectId)`（`ReentrantLock`）对磁盘上的残留文件毫无作用；`scheduleDebounceCommit` 的调度体原来撞异常只 `log.warn` 一句就吞掉，不上抛、不重试、不告警，此后每一轮防抖都同样失败。修复两层：① `ProjectRepoService.commitAll` 每次调用前先探测 `index.lock`，mtime 超过 5 分钟（判定依据：`commitAll`/`commitNow` 等一切改仓库状态的路径统一经 `repoLock` 串行化，走到能真正执行 `git.add()` 的线程在本进程内已经是唯一一个，此刻磁盘上还留着锁只可能是崩溃残留；mtime 阈值防的是理论上另一个独立进程真的在写同一仓库这种不该发生的例外）就当场删除再继续，不需要真的杀进程即可用 `Files.setLastModifiedTime` 回拨 mtime 测试。② `WorkSessionService` 新增按项目维度的连续失败计数（`autosaveFailureStreak`，成功一轮即清零），连续 3 次跨过 `AUTOSAVE_FAILURE_ALERT_THRESHOLD` 才把日志从 WARN 升级到 ERROR——这条兜底覆盖的是陈旧锁之外的其它持续性故障（磁盘满、权限错误等），不依赖①能否命中。护栏 `ProjectRepoServiceTest.commitAllRecoversFromStaleIndexLock`、`WorkSessionServiceTest.repeatedAutosaveFailuresAreCountedForEscalation`/`autosaveFailureStreakResetsAfterASuccessfulRun`（后两条用单线程 `ThreadPoolTaskScheduler` 的哨兵任务技巧等一轮防抖真正跑完，不能靠 `pending` 表清空判断——`pending.remove` 是调度体的第一行，早于 `commitNow`/计数更新执行完）。

41. **大文件版本分流（dev-board#1223，取代旧「跳过并只记指纹」）**——普通文件 `> version.max-tracked-file-size-bytes`（默认 50MiB）以及音视频（不论大小）先写 `globalRoot/version-objects/project-{id}/sha256/{prefix}/{sha256}` 不可变对象，Git 原路径只留 NUL 开头的二进制指针；小文档继续原始 Git blob。`init`、`commitAll`、`commitMergeResolution` 共用分流，标记提交尾注 `X-AWD-Object-Format: 1`，原有提交不改写。历史 Git 大 blob 仍可完整流式恢复。对象 SHA-256+size 校验、临时写+fsync+原子公布；默认不 GC，只有显式删除项目/关闭并删除历史才删本项目对象，工作区原文件不变，`repoSizeBytes` 包含对象占用。删除本项目对象时同时写云端清除标记，云端备份里的历史副本由备份 worker 删除（dev-board#2028，见 ref/mobile-sync/cloud-backup.md）。
    **分流的豁免只有 `.awd/tree.json` 与 `.awd/profile.json` 两个文件**（dev-board#2792，`VersionObjectFilters.METADATA`）：以前整个 `.awd/**` 不分大小直接进 Git，而 `ProjectFileService` 把比对稿和解压文件的暂存写在那里。新增元数据文件要登记进 `METADATA`，不要再放宽成目录。音视频扩展名表要盖住 App 认识的全部录音录像格式（`MeetingRecordingService` 的两张表加手机端），新增格式时同步，护栏 `CommitLargeFileFilterTest.everyRecordingTypeTheAppKnowsStaysOutOfGitWhateverItsSize`。老仓库里已有的 Git 大 blob 来自 2026-10-12（af8e857bd）之前的 `init()`：那时开启版本记录是一笔不看大小的 `add(".")`。这些 blob 不改写，文件没变就继续沿用，下一次改动才走分流。
41b. **能克隆就克隆，否则照旧复制**（dev-board#2792）——`LocalVersionObjectStore.putFile` 先经 `FileCloner` 让系统克隆工作区文件（macOS APFS 同卷，`/bin/cp -c` 即 `clonefile(2)`），对象与原文件共用磁盘空间，直到其中一份改动；别的卷、网络盘、NTFS、任何报错都退回读流复制。四条不能动：① 哈希只算**克隆件本身**，算完才改名；原文件此刻可能又变了。② `cp -c` 在不能克隆时会**悄悄整份复制**，所以只在 APFS 且同卷时才调用。③ 克隆会带上只读权限与访达「已锁定」标记，锁着的文件连改名都不行，必须先解掉。④ 只有带路径的过滤器才能克隆：路径来自逐路径规则，新文件不在索引里就没有规则，由 `stageAll` 先调 `addNewFiles` 给**每一个**新的普通文件补上，不看当时的大小（登记后还可能长大）。历史字节只走 `insertSnapshot`（`trusted`，直接存给它的流，绝不去读工作区文件）；**没有路径不等于历史字节**：登记之后才冒出来的工作区大文件也没有路径，这时抛 `VersionException.fileAppeared`、这次不存，下次保存就有规则了，绝不能把 JGit 手里的流直接存进去。逐路径规则用 `PathRule` 直接比字符串，不走通配匹配：JGit 拿每条规则去问每个文件，几千个新文件时通配匹配会慢几倍。克隆过的项目留 `project-{id}/has-clones` 标记，占用数字据此写「最多」。护栏 `VersionObjectCloneTest`。**照旧复制时怕文件正被改写**（dev-board#2913）：`putFile` 自己重新打开文件（JGit 手里的流已经读过一段，不能接着用），复制前后比对大小、修改时间和文件标识（`fileKey`，系统不提供就不比）；一致再整份读第二遍，哈希必须相同，读完再比一次状态。不一致就丢掉临时文件重来，最多三次，仍在变就抛 `VersionException.fileChanging`，**整次提交不成立**，不留混合内容，也不悄悄跳过这个文件。提示会被 `commitAll` 再包装，出口用 `surfaceActionable` / `userMessage` 找回。**能防**：复制途中的改写、截断、加长、删掉重建或换成另一个文件，包括大小不变、改完又把修改时间放回去的。**防不了**（这里没有系统快照，也没有锁）：写到一半停住、两遍读到的都是同一份半成品的程序；来回改写、恰好让两遍读到相同字节的程序。克隆拿到的是某一刻的原样，同样可能是别的程序写到一半的那一刻。不超过门槛、直接进 git 的小文件由 JGit 自己读，不经过这里。代价：照旧复制的大文件每次多读一遍。护栏 `Review2748FallbackProbeTest`。
