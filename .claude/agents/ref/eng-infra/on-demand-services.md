# eng-infra / 本机服务按需启动、空闲停止与低内存启动档

dev-board#2226、#2219。涉及 `desktop/main/services/{service-ensure,service-idle,backend-service}.js` 与后端 `service/pack/LocalServiceStarter.java`。

## 按需启动

- PPTX、MinerU、Kokoro、ASR 四个 descriptor 都是 `eager:false`，开机不启动。
- 两条启动入口走同一个 ensurer：界面 `host.services.ensure`（IPC `checkba:service-ensure`，算手动，跳过退避）；后端 `LocalServiceStarter` 向主进程的 `POST /ensure` 发 `{"names":[…]}`，回 `{results:{<服务名>:{ok,disabled,message}}}`。
- 该入口只听 `127.0.0.1` 随机端口，令牌每次启动随机生成，经 `AWD_SERVICE_ENSURE_URL` / `AWD_SERVICE_ENSURE_TOKEN` 注入后端。只有打包版注入；没有这两个变量时（开发态、服务器版）后端不请求启动，沿用原来直连服务的行为。
- 启动等待上限（`startTimeoutMs`）：PPTX 90 秒，MinerU 180 秒，Kokoro 与 ASR 60 秒。PPTX 原为 30 秒，2 核 8 GB 的 Windows 机器实测不够，会被判失败并结束；`service-ensure.test.js` 守住每个服务不少于 60 秒。
- 服务起来不等于能用：Kokoro 第一次合成才载入模型，Win11 真机上用过 60 秒以上。后端等合成结果的上限因此是 180 秒（`TtsService.READ_TIMEOUT_MS`，原 60 秒会报「音频未能准备完成」），前端 `TTS_TIMEOUT` 要比它长。语音面板是插件，请求还要过插件通信层，那里默认 60 秒就断、最多 300 秒，所以 `frontend/plugin-app/voice/api.js` 另带 270 秒，音色列表、合成、「重新检测」（`host.js` 的 `ensure`）三处都用它。
- 启动失败后自动请求按 30、60、120、300 秒退避，期间直接返回上次的错误；用户手动点击立即重试，成功后清零。
- 点击先到后端的入口，由控制器调 `LocalServiceStarter.userAsked(服务名)`（同一令牌的 `POST /clicked`）：只结束退避，不启动；随后的请求才真启动。点击时正有一次启动在途且失败，下一次请求也立即启动。已接：转写提交与重试、录音文件转写、朗读、PPT 生成与补页、对话发消息（聊天里说「再试一次」）。**新增由点击触发、经后端用到这些服务的入口要照接**；录音结束自动转写、自动访谈、音色列表、轮询不许调，否则退避失效。
- 扫描识别在启动阶段取消：界面与队列立刻放开，启动本身继续（别处可能也在等），结果没人读，不影响下一批。
- 已经健康过且进程还在的服务，自动请求直接返回，不重新探测。

## 空闲停止

- 默认空闲 10 分钟停；`AWD_SERVICE_IDLE_MINUTES` 可改，`0` 表示不停。
- 是否在用以后端计数为准：`GET /api/packs/{id}/in-use` 覆盖四个 runtime，回 `{inUse}`。**请求失败、超时、格式不对都按「在用」处理**，宁可不停。
- **顺序不能反**：后端调用方先登记在用，再请桌面端启动，再发业务请求，结束后释放。停止动作在该服务的串行队列里再问一次在用数，才杀进程。新增任何直连这四个服务的后端调用都要按这个顺序，否则长任务会被中途停掉。
- PPT 后台任务（生成、导出、转换）在任务结束前一直算在用，不以单次 HTTP 请求结束为准，也不限时长。只有服务答 COMPLETED / FAILED 才移除记录；超时、连接失败、非 200、读不懂都算查不清，仍算在用。
- Windows 上 `kill()` 只结束进程本身，它开的子进程会留下。MinerU 扫描时会开一个约 315 MB 的 Python 子进程，所以它的 descriptor 带 `stopTree`，停止时用 `taskkill /T` 连子进程一起结束。新增会开子进程的服务要照做。
- 主进程被强制结束或崩溃时，四个服务连同它们开的子进程自己退出（dev-board#3078）：`desktop/main/services/pysvc-guard/sitecustomize.py` 拷到 `<数据目录>/pysvc-guard/`，由 `pysvc-runtime.js` 的 `guardedPythonEnv` 放在 `PYTHONPATH` 最前，Python 启动时自动载入并链式加载包内 `lib/sitecustomize.py`（保留下游 `__file__`，供服务和 `spawn` 子进程加载 `_awd_msvcrt`）。Windows：服务把自己放进「关闭即全杀」的 job object；macOS：服务自成进程组，每秒看一次父进程，没了就结束整组。`AWD_PARENT_PID` 只给服务进程本身，它取走后不传给子进程。`stop()`/`stopAll()` 与 `forceKillAll()` 在 POSIX 下同步清理整组 `-p.pid`。新增 Python 服务的环境变量要用 `guardedPythonEnv`，不要直接写 `PYTHONPATH`。测试 `desktop/tests/pysvc-guard.test.js`。
- 服务真卡死时的收场（`PptxServiceClient.inUse`，两条任一满足就放弃等待，写一条 warn，服务随后按空闲停掉）：连续 30 分钟一个可读的状态都拿不到；或所有后台任务连续 3 小时状态与进度都没有变化。按两次询问的间隔累计，单次最多计 15 分钟，电脑睡眠不会误判。被停掉的任务在 pptx-service 下次启动时标为 FAILED，用户可以重试。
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
