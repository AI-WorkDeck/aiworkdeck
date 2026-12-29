# eng-infra / 本机服务按需启动、空闲停止与低内存启动档

dev-board#2226、#2219。涉及 `desktop/main/services/{service-ensure,service-idle,backend-service}.js` 与后端 `service/pack/LocalServiceStarter.java`。

## 按需启动

- PPTX、MinerU、Kokoro、ASR 四个 descriptor 都是 `eager:false`，开机不启动。
- 两条启动入口走同一个 ensurer：界面 `host.services.ensure`（IPC `checkba:service-ensure`，算手动，跳过退避）；后端 `LocalServiceStarter` 向主进程的 `POST /ensure` 发 `{"names":[…]}`，回 `{results:{<服务名>:{ok,disabled,message}}}`。
- 该入口只听 `127.0.0.1` 随机端口，令牌每次启动随机生成，经 `AWD_SERVICE_ENSURE_URL` / `AWD_SERVICE_ENSURE_TOKEN` 注入后端。只有打包版注入；没有这两个变量时（开发态、服务器版）后端不请求启动，沿用原来直连服务的行为。
- 启动失败后自动请求按 30、60、120、300 秒退避，期间直接返回上次的错误；用户手动点击立即重试，成功后清零。
- 已经健康过且进程还在的服务，自动请求直接返回，不重新探测。

## 空闲停止

- 默认空闲 10 分钟停；`AWD_SERVICE_IDLE_MINUTES` 可改，`0` 表示不停。
- 是否在用以后端计数为准：`GET /api/packs/{id}/in-use` 覆盖四个 runtime，回 `{inUse}`。**请求失败、超时、格式不对都按「在用」处理**，宁可不停。
- **顺序不能反**：后端调用方先登记在用，再请桌面端启动，再发业务请求，结束后释放。停止动作在该服务的串行队列里再问一次在用数，才杀进程。新增任何直连这四个服务的后端调用都要按这个顺序，否则长任务会被中途停掉。
- PPT 后台任务（生成、导出、转换）在任务结束前一直算在用，不以单次 HTTP 请求结束为准。
- 实测（Mac mini，真实组件与真实 `ServiceManager`，未装语音与识别模型，机器当时有其他负载，单次读数）：

| 服务 | 空闲内存 | 首次启动 | 停止后再启动 |
|---|---|---|---|
| PPTX 1.0.10 | 331 MB | 8.8 秒 | 6.7 秒 |
| MinerU 1.0.1 | 290 MB | 15.8 秒 | 3.0 秒 |
| Kokoro 1.0.2 | 53 MB | 1.0 秒 | 0.6 秒 |
| ASR 1.0.2 | 48 MB | 0.6 秒 | 0.6 秒 |

  合计 722 MB：四个组件都装了的电脑，开机后少占这么多；代价是第一次用时多等上表的时间，外加模型加载。

## 低内存启动档（默认关）

- `AWD_BACKEND_MEMORY_MODE` = `standard`（默认，参数与以前一致）｜`low`｜`auto`（物理内存低于 11 GiB 即标称 12 GB 以下时用 low；留余量是因为系统报告值小于标称值）。
- low 的参数是 `LOW_MEMORY_ARGS`：`-Xmx768m -XX:+UseSerialGC -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=128m`。
- **默认不许改成 `auto`**，直到 8 GB Windows 上走完 150 页文档打开、脱敏、比对加长对话。截至 2026-12-28 这一关没有做。
- 与 AppCDS 归档：8 GB Mac 上用 0.97.2 正式应用实测，low 参数下归档照常映射，依赖类从 `lib.jsa` 加载 12743 个（standard 为 13054），无警告。Windows 未测。
- 同一台机器只启动后端、启动后 12 秒读数，各 3 轮中位数：footprint 931 → 627 MB，启动 7.54 → 7.39 秒。

## 验证

桌面：`node --test desktop/tests/service-ensure.test.js desktop/tests/service-idle.test.js desktop/tests/backend-memory.test.js`。
后端（JDK 21）：`LocalServiceStarterTest`、`PackControllerInUseTest`、`PptxServiceClientTest`、`TtsServiceTest`、`LocalAsrClientTest`；桌面端由 `testsupport/FakeDesktopServices` 代替。
