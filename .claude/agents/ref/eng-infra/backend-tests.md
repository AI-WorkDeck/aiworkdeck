# eng-infra / 后端测试与 JPA/H2 的坑

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 临时家目录与共用浏览器

需要换掉 `HOME` 跑后端测试或后端时，用 `python3 scripts/testing/with-test-home.py -- <命令>`（macOS / Linux），不要自己写 `env -i HOME=<新目录>`。
原因：`WebTools.init()` 在 `security.local-mode=false` 时会调 `Playwright.create()`，换了 `HOME` 就找不到已有浏览器，每次重新下载三套，跑完也没人删。
只跑 `mvn test` 不换 `HOME`，不会重复下载，可以不用它。

- 共用位置：环境变量 `AWD_TEST_BROWSERS_DIR`，或 `~/.config/aiworkdeck-test/browsers-dir` 里写一行绝对路径。都没有就不共用，行为同原来。
  每个 Playwright 版本一个子目录；首次下载加锁，下到 `.partial`，完整后改名。只装后端用的 Chromium。脚本从不删除任何版本。
- 临时家目录放在 `AWD_TEST_HOME_ROOT` 或 `~/.config/aiworkdeck-test/home-root`，默认系统临时目录。命令结束（成功、失败、Ctrl-C、SIGTERM）就删，要留的日志请写到别处。
- 被 `kill -9` 的，下一次启动时清掉：只清带本脚本标记、标记路径与自身一致、且进程已不在的目录。
- 命令里的子进程会随命令一起结束，不要指望用它留下后台服务。Maven 仍用本人的 `~/.m2`。
- 测试：`node --test scripts/testing/with-test-home.test.mjs`（CI 的 frontend job 会跑，用假的 java，不下载）。

## 测试后端只连本机

测试起的后端不连任何外部地址，靠三层，新写的启动脚本三层都要带上：

1. **地址默认指本机，漏了就不启动。** 开关 `awd.test.local-only`（环境变量 `AWD_TEST_LOCAL_ONLY=true`），只给测试用，正式包不设。
   打开后 `LocalOnlyEnvironmentPostProcessor` 在建任何连接之前逐项看：官网账户、手机同步、案件库、反馈上传、使用统计、插件目录、技能目录、
   安装包目录、安装包撤销名单。有一项没设（空字符串也算没设），或有一个地址在本机以外，就启动失败，报错里点名是哪几项、该设哪个变量。
   只有反馈上传关着时免设；手机同步关着也要设，设置页的连接检查照样会连它。某个站点的默认撤销名单地址会换成当前站的，查的是换过以后的。
   运行中切换站点前按切换后的设置再查一遍，不合格就不切，站点和 `site.json` 都不变。
   它只看这张清单：清单以外的服务、后端另外起的程序不归它管，靠下面两层和系统层拦截。
2. **不用代理**（代理会替我们查域名，第 3 层就拦不住了）：第 1 层的开关打开时，`LocalOnlyEnvironmentPostProcessor` 从启动起就清掉代理。
   只靠启动参数不够：macOS 上 JVM 一启动就把系统代理写进 `http(s).proxyHost`，`-Djava.net.useSystemProxies=false` 挡不住，
   `NETWORK_PROXY_AUTO_REFRESH=false` 只管以后的更换。清掉以后 `SystemProxyRefresher` 也不会再启用。**不打开开关就没有这一层**，
   旧安装包没有这个开关，要另用系统沙盒只放行自己的端口。给 Maven 自己下载用的 `-Dhttps.proxyHost` 等会传进测试进程，
   由 `NoProxyInTests` 在测试开始前清掉。
3. **查不到外部域名**：`-Djdk.net.hosts.file=scripts/testing/loopback-hosts`，写死在代码里的地址也连不出去。它只管 JVM 自己，
   后端起的子进程（Chromium、Python）不受它管。
   本机名也不在表里，`InetAddress.getLocalHost()` 会抛异常，Java 连 `0.0.0.0` 也要先查它，所以假服务器的地址写 `127.0.0.1`；
   要一个「看着不像本机」的地址就用表里的 `cloud-ai.test`。数据库要用本机名，所以同时给 `-Dh2.bindAddress=127.0.0.1`。

- **从脚本起**：`scripts/testing/local-backend.mjs` 的 `backendEnv(port)` 已经带齐；shell 脚本用
  `settings=$(node scripts/testing/local-backend.mjs --env <端口>) && eval "$settings"`。用例自己有假服务器时，把那一项的变量写在它后面。
  桌面壳起的后端用 `localOnlyEnv()`（环境会原样传下去）。确实要登录真账户的脚本传 `servicesOffEnv`，只放开官网账户一项。
- **`mvn test`**：`backend/pom.xml` 的 `test.local-only.args` 给 surefire 和 failsafe 都加了上面的参数，
  `LocalAddressesEnvironmentPostProcessor`（测试类路径）把各项地址默认成 `http://127.0.0.1:9`。用例要看内置的默认地址，
  就设 `awd.test.local-only=false` 和 `awd.test.local-addresses=false`（照 `SiteProbe`），并且不许真的发请求。
- 守着的测试：`LocalOnlyStartTest`（桌面、云端、案件三种配置下每次只漏一项，逐项启动失败并点名，设成空的、两个地址里有一个在外面的也一样；切换站点前再查；开关打开时从启动起就没有代理，正式包照旧用系统代理；启动时自动读的插件封禁名单只去本机，正式包照旧读自己站点的）、`SystemProxyRefresherTest`（启动参数写明了代理的，一分钟后也不会被换成系统代理）、`LocalOnlyTestJvmTest`（pom 里的参数真的生效）、
  `UnknownAccountServerTest`（正式包把官网地址指到别处时，没单独设的各项关闭）、`node --test scripts/testing/local-backend.test.mjs`。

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
  `.start-pending` 从备份前留到 `ApplicationReadyEvent`：起不来时反复重启不会再备份，免得把好的那几份挤掉。
  复制后剩余空间不足 2 GB、或 30 s 内拷不完就不备份，任何错误只记日志，不影响启动。
  库文件、备份文件夹或里面的文件是链接（含 Windows junction）就不备份、不删除；副本在 Mac/Linux 上只给本人读写。
  APFS 上 `Files.copy` 必须带 `COPY_ATTRIBUTES`，JDK 才走克隆（4 GB 几毫秒；不带要一两秒）。
  库读不出时写 `<数据目录>/local.unreadable.json`，桌面壳 `services/database-note.js` 把它附在后端健康快照的 `database` 上，
  启动页据此提前结束等待，并显示库和备份的位置。这里不修复、不替换、不自动换回备份。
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
