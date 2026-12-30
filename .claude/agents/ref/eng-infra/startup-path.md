# eng-infra / 桌面首屏关键路径

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 桌面首屏关键路径（dev-board#1472）


必要的数据库回调由 `StartupDataInitializer`（`SmartInitializingSingleton`）统一在普通 Bean 构造后、WebServer 开始接收请求前执行：外部服务档位回填 → 插件孤儿任务恢复 → 内置插件安装/禁用状态读取与插件加载 → 技能扫描。`PluginService` 加载可执行插件前必须完成旧任务恢复，禁用状态必须先于 JAR 执行；`ToolRegistry` 保留活的插件工具 supplier。这里不改变各回调原有异常处理。反馈补传/反馈处理状态同步、匿名统计/团队统计补传、插件封禁同步与资源包安装/更新定时器改在 `ApplicationReadyEvent` 启动，避免后台线程在对象构造期间提前触发 JPA 等待；原定时重试及用户主动操作保留。非 desktop 的同步 JPA 也沿用同一必要阶段。`StartupDataInitializerTest` 用真实 Spring 生命周期处理器验证构造期间零数据/后台回调、阶段顺序及 Ready 后启动，并用真实 Tomcat 验证必要阶段阻塞/失败时未开始接收业务；测试不代表墙钟收益，性能仍需冻结产物 A/B。

主窗口等待 Java HTTP 健康及补丁失败回滚完成，不等待已装的 PPTX/MinerU/Kokoro/ASR 服务。`main/main.js` 先单独 `start('backend')`，四个可选服务（PPTX/MinerU/Kokoro/ASR）`eager:false`，开机一律不启动，第一次用到才拉起、空闲后停（见 `on-demand-services.md`）；可选服务失败只记自身错误，不重建窗口。首次页面加载和 JVM 初始化不再与模型加载争抢资源；退出/管理器关闭时不启动迟到组件。按需 `host.services.ensure` 沿用服务串行队列。`startup-readiness.test.js` 执行实际启动链与管理器调度，验证后端等待、可选服务不阻塞、回滚前不加载旧前端及退出护栏；这些合成测试不等于正式安装包的墙钟提速实测。旧补丁的同步目录清理仍在关键路径，未安装可选 pack 的机器也仍需单独测量 Java/H5 启动耗时。

`PgVectorConfig` 对非 PostgreSQL JDBC 数据源直接构造既有内存向量存储；H2 不得先调用模型 `dimension()` 或构建 PG 连接再降级。PostgreSQL 仍动态探测并缓存模型维度。`PgVectorConfigTest` 验证 H2 零模型/PG 调用、两个存储的独立检索及 PostgreSQL 原有建库参数。

桌面 profile 的 JPA 仓库使用 `bootstrap-mode: lazy`（S2b，dev-board#2075，lead 2026-12-08 批准，推翻此前「deferred、上下文刷新时校验全部仓库、不用全局 lazy」的规则）：就绪前只初始化启动路径用到的约 11 个仓库，`RepositoryWarmup` 在 ApplicationReady 后用一个后台低优先级线程初始化其余全部（约 1 s，失败记 ERROR），请求先碰到未预热的仓库时按需初始化（`DesktopRepositoryWarmupRaceTest` 覆盖与预热线程并发）。查询校验的硬门槛在 CI：`DesktopContextSmokeTest.everyRepositoryInitializesUnderTheLazyDesktopBootstrap` 初始化全部仓库，必须保持必过，不得删除或跳过。实测冷启动 Started 5.65–5.71 s → 4.24–4.65 s。`AsyncExecutorConfig` 的交互池以 `applicationTaskExecutor` 为正式 bean 名、`taskExecutor` 为兼容别名：Spring Boot（3.2.4 起，3.5.16 不变）在多个 `AsyncTaskExecutor` 存在时从 Map 按正式名称选择 JPA bootstrap executor，仅把框架名称设为别名会静默失去异步初始化。不得改池大小或复用 memory/context 池来补这个接线问题。`AsyncExecutorConfigTest` 覆盖实际三池 Map、Boot customizer 选择、别名同实例及三种 `@Async` 调用。延后仓库初始化会使 HTTP 端口和 `SELECT 1` 早于业务初始化完成；启动验收须分别记录 HTTP 健康、Spring Ready 事件与 `ACCEPTING_TRAFFIC`，并验证首次身份、项目及文件读写，不把提前可连通算作完整提速。诊断入口的事件耗时与并发区间不能简单相加成墙钟收益；正式 A/B 仍用出货入口、冻结 JAR 和隔离数据目录。

`DesktopHealthController` 只有在 `ApplicationAvailability` 为 `ACCEPTING_TRAFFIC` 且有界数据库探测成功时返回 UP；必要 runner、同步 ready listener 尚未结束或应用正在关闭时返回 503。不要在最高优先级 Ready listener 中提前置位。`DesktopStartupReadinessTest` 使用真实 HTTP 监听与门闩验证未完成/失败启动；其专用配置用 `@TestConfiguration`，避免污染全应用扫描。既有补丁健康判定、回退与退出流程仍消费同一接口。

`LocalRootWatchService` 的存量项目目录注册不再占住同步 Ready 回调，而由已有 `watchExecutor` 承担唯一可取消任务；已打开项目的实时对账继续使用独立 executor。项目显式打开、删除提交、停止与关闭的竞争契约见 `version-control.md` 与 `LocalRootWatchStartupTest`。不要把这项注册延后说成数据库/JPA 迁移完成，正式健康门未放宽。
