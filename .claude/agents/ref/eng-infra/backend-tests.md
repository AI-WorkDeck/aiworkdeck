# eng-infra / 后端测试与 JPA/H2 的坑

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **`@ActiveProfiles("desktop")` 的 `@SpringBootTest` 必须同时把 `spring.datasource.url` 覆盖成
  `jdbc:h2:mem:`**（写法照 IdorAuthIntegrationTest / DesktopContextSmokeTest）：desktop profile
  的默认数据源是 `~/.aiworkdeck/local` 文件库。原来带 `AUTO_SERVER=TRUE` 时，开发机上测试会直接附着到
  **正在运行的桌面应用的真实数据库**读写；S2b（dev-board#2075）起改为 `AUTO_SERVER=FALSE`，
  第二个 JVM 会因文件锁启动失败，但仍不得指向真实库。ChangeSignalWiringTest 曾漏掉这条——它在幽灵项目 7 里
  建「新建文件夹*」再 permDelete，运行中途崩一次就永久残留垃圾行，此后同名检查让本机所有运行
  deterministically 红，还查不出所以然（2026-08-20 实测，dev-board#57）。同病残留的清理配方：
  先退出桌面应用，再用 H2 Shell 带同一 URL 只读核对 name/created_at/user_id 再删（AUTO_SERVER=FALSE
  后不能再附着活库）。
- **桌面 H2 不开 AUTO_SERVER（S2b，dev-board#2075，安全 + 冷启动）**：TRUE 会在所有网卡上开 H2 TCP 端口
  （sa、空密码），异常退出后还要等 `local.lock.db` 老化约 2.5–3.5 s。现在只靠 `local.mv.db` 的系统文件锁，
  `DesktopDatabaseLockGuard`（Spring 环境就绪、任何连接池之前）处理占用：记录在 `local.backend`
  的本应用后端且其桌面壳已死 → SIGTERM 优雅退出；其他占用者等 15 s 后明确报错。绝不退回 TRUE。
  探测锁只能在本 JVM 打开库之前做：POSIX 下关闭同文件的任一 channel 会释放本进程在该文件上的全部锁。
  H2 提交由后台写线程约 0.5–1 s 落盘，kill -9 会丢最近约 1 s 的已提交数据（与 AUTO_SERVER 无关）。
- **桌面 H2 的自动备份（dev-board#3130）**：`DesktopDatabaseBackup.beforeOpen` 由锁守卫在确认没人占用之后、H2 打开库之前调用，
  所以复制的总是关着的库；不要挪到连接池之后，也不要在库开着时直接拷文件。文件头两个 4096 字节块都带 `clean:1` 才算上次正常关库。
  没正常关库 → `local-<时间>-unclean.mv.db`（留 2 份）；当天第一次正常启动 → `-daily`（留 3 份），都在 `<数据目录>/database-backups/`。
  `.start-pending` 从备份前留到 `ApplicationReadyEvent`，里面记着这次留下的 unclean 副本名和当时库的大小、修改时间：
  那份还在就不再备份，起不来时反复重启不会把好的那几份挤掉；但库现在是「要修」、又和记着的大小时间对不上（中间可能用过不认识这个标记的旧版），就重新留一份。拷到一半被结束的只叫 `….tmp`，不算副本，下次启动先删。
  **要修的库留不成副本就不打开**：复制前后用 H2 只读打开看一眼（`RandomAccessStore.isRepairNeeded()`，不写一个字节）。
  「正常」＝最新一版完整，打开什么都不用改（刚被强停但完整的也算）；「要修」＝正常关过但内部登记对不上、登记着已经没有的块或
  记错位置、只能退回比文件头写着的更早的一版，或者根本读不出没法判断；被别的程序占着不算要修。
  正常的库：复制后剩余不足 2 GB、30 s 内拷不完或任何错误都只记日志，照常启动。
  要修的库：复制后剩 256 MB 就复制，不设时限，拷多久等多久；真的拷不成就写 `local.unreadable.json`（`stopped`: `space`＋`missingBytes`，
  `folder`＝备份文件夹是链接、是普通文件或写不进去，重试没用，要用户把它改名或移走，界面给出位置；其余是 `copy`）并结束启动，库一个字节不动。
  同一句话也往标准输出打一行 `AWD_DATABASE_NOTE {json}`：磁盘一点不剩时提示文件写不出来，桌面壳靠这一行（服务描述符的 `started(launch)` 接上输出），
  日志文件写不进去也要继续读完后端的输出。拷的时候每秒更新 `local.copying.json`；桌面壳据此不计启动时限（一分钟没更新就当卡住，照原时限停），
  H2 从头读完整个库（启动前看一眼、没正常关好时真正打开）也不计启动时限：读盘次数在涨才每秒更新 `local.reading.json`，卡住就不更新，
  桌面壳照原时限停；壳的健康快照带 `reading`，启动页自己的 120 s 也跟着顺延，但不显示「正在备份数据」。
  停下的那次不换系统 Java 再试、也不记成补丁启动失败——退回旧补丁就没有这层保护了。
  库文件是链接就复制它指向的真文件；备份文件夹或里面的文件是链接（含 Windows junction）就不写、不删除；副本在 Mac/Linux 上只给本人读写。
  APFS 上 `Files.copy` 必须带 `COPY_ATTRIBUTES`，JDK 才走克隆（4 GB 几毫秒；不带要一两秒）。
  库读不出时写 `<数据目录>/local.unreadable.json`，桌面壳 `services/database-note.js` 把它附在后端健康快照的 `database` 上，
  启动页据此提前结束等待，显示原因（打不开／还差多少空间／没备份成）和库、备份的位置。这里不修复、不替换、不自动换回备份。
- **改跨类 `public static final String` 常量的值必须 `mvn clean test`**：这类常量在编译期被内联进
  调用方的字节码，maven 增量编译不重编未改动的测试类，于是出现「源码一致、字节码不一致」的假失败
  （2026-08 改 Ollama 设置键时踩过：测试报 expected qwen3:14b but was qwen3-vl:8b，`javap` 确认
  测试类里内联的还是老键名）。CI 是 clean build 所以只坑本地。
- **删「零引用」的 Spring bean 前先想有没有 `@ConditionalOnMissingBean` 角色**：
  2026-08 清理 `service/ai/DynamicContentRetriever` 时，langchain4j `RagAutoConfig` 因缺少该 bean
  自造 `contentRetriever`，但项目有两个 `EmbeddingStore<TextSegment>`，导致16个 context
  因 NoUniqueBeanDefinition 起不来。当前启动候选已移除通用 starter，保留显式检索器；
  重新引入自动装配时仍须核对这项依赖。`DesktopContextSmokeTest` 保留为容器装配护栏。
- **`@Table` 的 `indexes` / `uniqueConstraints` 里必须写 snake_case 物理列名**：这两处不参与
  PhysicalNamingStrategy 的驼峰转换（本仓没配自定义策略，用 Spring Boot 默认的
  CamelCaseToUnderscoresNamingStrategy，字段 `projectId` 落成列 `project_id`）。
  Hibernate 6.4.4 会先把它当**逻辑名**查一次，所以写驼峰往往侥幸能解析、索引其实建对了；
  但一旦查不到就把字符串原样塞进 DDL，而 `@UniqueConstraint` 是内联在 `create table` 里的，
  整条建表语句失败、Hibernate 只打一行 WARN（`GenerationTarget encountered exception`）
  就继续启动——**表根本没建出来，启动看着正常，第一次查询才炸**。
  `EntityIndexColumnNamingTest` 是这条的护栏：反射扫全部 `@Entity`，对着 H2 的
  INFORMATION_SCHEMA 逐条对账列名与索引，新实体写错驼峰会自动红。
