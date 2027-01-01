# utility-tools / 会议录音、转写与笔录

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

账户失效补充（dev-board#1623）：云转写提交或后台轮询的凭据拒绝会持久化账户 `authExpired`。
`services/api.js:getMeetingRecording` 在 TRANSCRIBING/FAILED 时异步复核账户，内置面板、播放器、
`pluginVoiceServices` 宿主桥共用；不可只在 FAILED 查，因为轮询拒绝可能仍保持 TRANSCRIBING。
该通知不重交付费任务、不改变本地转写与录音文件，细节见 ref/licensing-billing/account-connection.md #1623。

**录音（ASR 方向）**：会议录音插件的录音单例 `frontend/src/utils/meetingRecorder.js`（getUserMedia+MediaRecorder 配方源自 FeedbackWidget；分片追加上传走 /api/files/{id}/upload 的 X-File-Offset 协议；轨道必须 stop 否则 macOS 录音灯常亮）；转写三档 platform / byok / local，详见 `.claude/agents/ref/licensing-billing/platform-gateway.md`「平台服务网关」与 `.claude/agents/ref/plugin-system/voice-and-recording.md` 会议录音条目。反馈浮窗的 `VoiceTranscriptionService`（OpenAI 兼容接口位）与它无关、各管各的。macOS 麦克风 entitlement 与 NSMicrophoneUsageDescription 已覆盖两个用途（desktop/package.json:103），**权限问题只在签名包暴露，dev 态测不出**。
  **`recorderState.projectId` 必须与 `status='starting'` 同步写入**（`startRecording()`）：不能等 `getUserMedia`+`createMeetingRecording` 两个 await 都过了才赋值——`MeetingRecordingPanel.vue` 的 `recordingHere` 计算属性同时判 `isRecordingActive()` 与 `recState.projectId === this.projectId`，projectId 还是 null 的窗口期会被误判成"别的项目在录音"（新机首次要等系统麦克风授权弹窗，窗口被拉长到必现；e2e 的假麦克风走 `--use-fake-device-for-media-stream` 秒过，覆盖不到这段）。`MeetingRecordingIndicator.vue` 的 `visible()` 也不许手写状态枚举，统一复用 `isRecordingActive()`——之前它漏了 `'starting'`，会出现"面板让你去顶部胶囊停止，胶囊却还没出现"的假象。

**分段没传上（dev-board#3198）**：录音绝不因上传失败中断，没传上的段留在本机，按原位置补传。录音中间隔逐次拉长（5、10、20、40、60 秒），
连续 10 次失败停止自动再传，停止录音或用户点重试时再试；停录后最多 5 次。到上限明说「录音还在本机，没有传上」，**不显示已保存，没传完不提交转写**。
服务器维护（503）期间的等待不计次数，恢复后自动补传。
**没传完就关了窗口**：每段一到就写进本机 IndexedDB（`utils/recordingStore.js`，库 `awd-recordings`），下次打开由 `resumeLeftTakes()`
（顶部指示器挂载、服务器恢复、换人登录时触发）按原位置接着传，会议 finish 成功后整场删掉。规矩：
- 刚传上的那一段多留一轮再删，下次补传它时能带 `X-File-Total-Size`，否则「全传上、只差收尾」时文件收不完整；
- 一场录音由一个窗口占着（Web Locks），别的窗口等它关掉才接手；归属桌面为 `desktop`、网页为「用户 id@服务器」，换了人不传、不提示、不删；
- 录到一半关窗口的不自动转写（没人确认过费用）；停止时确认过的，传完照常提交；
- 后端自己回的 404（code -1，文件已删）丢掉本机那份，代理的 404 不算；在回收站（`FILE_IN_RECYCLE_BIN`）留着不提示；
- 本机写不进去就不再往后加、旧段照删（免得下次用旧的一份把文件改短），提示改用 `meeting.uploadHeld`（别关闭窗口），写得进去用 `uploadHeldKept`。
没出段的最后 5 秒以内仍会丢；被移出项目（403）的录音会一直提示没传上，没有退出办法。
内置面板与 `plugin-app/voice/meetingRecorder.js` 是两份，要一起改并重建语音面板包。测试 `tests/meeting-recorder/held-upload.test.mjs`。

**音频进 AI 上下文靠的是转写稿，不是音频（dev-board#814）**：`meeting_recording.audio_file_id`
就是「音频 ↔ 转写稿」那条关联——面板录音建档与资源管理器右键「转写音频」
（`registerExisting`，`ownsAudioFile=false`）两条路径都写这一列，**不要另建关联表或在
project_file 上加列**。AI 侧读文件时经 `MeetingRecordingService.findByAudioFile(projectId, fileId)`
反查：已转写（且转写稿非空）的直接把 `renderTranscriptText` 的结果当正文注入（顶一句
「机器转写、可能有误差、你听不到音频本身」的横幅），否则回一句按状态分档的
「先转写、右键『转写音频』」。判据与落点见 `.claude/agents/ai-chat.md` 的 OCR 路由一节。
两件事别踩：① 音频分支必须排在 `project_file_text_cache` 之前——转写完成时音频字节没变、
mtime+size 指纹没变，缓存里那句「请先转写」会永久生效且不报错；② 扩展名表全仓只有
`MeetingRecordingService.AUDIO_EXTENSIONS`（前端那份在 `frontend/src/utils/audioAttachment.js`，
由 `tests/project-home/audio-attachment.test.mjs` 读 Java 源码对拍），`FileTree` 右键与
`ChatInterface` 的未转写提示条共用它。`meeting_get_transcript` / `meeting_list`（V5 起 `meeting_list_recordings` 只是兼容壳）
是模型**主动**读会议的入口（按 meetingId），与这条「附件自动注入」互不替代。

**QTA 转写（dev-board#1310）**：前后端音频判据含 `.qta`（大小写不敏感），可右键转写，
但听悟官方格式清单未列 QTA，**三档均不得将转码失败回退的 QTA 原件上传或送 ASR**。
`MeetingAudioTranscoder` 先探测音轨：单轨须可解码；多轨只接受唯一 AAC 加其余均为 `apac` 的空间辅助轨。
多条 AAC 或其他不明确的多轨可能是分层录音，直接失败并提示在语音备忘录中分离录音层、分别导出 M4A，不能静默只取一层。
转码在本机生成 16kHz 单声道 MP3，原文件不改；损坏/缺少解码器/空音轨都会在出站调用前落失败。
真实 APAC 仍未实测，不承诺全部 Apple QTA 变体。回归 `MeetingAudioTranscoderQtaTest`、
`MeetingQtaTranscriptionTest` 使用合成 QuickTime 多音轨和本机原生库，云端协作者全 mock；
夹具来源与限制在 `backend/src/test/resources/fixtures/media/two-track-audio.md`。
**QTA 预览（dev-board#1378）**：工作台打开判据与 `mediaTypes.js` 均接受 QTA；`MediaPlayer` 通过带会话头的
`GET /api/files/{id}/audio-preview` 获取本机生成的 MP3 blob，不直播 QTA 原件、不走转写云端。
端点先用 `ProjectFileAccessService` 检查读权限；临时原件/MP3 在错误或响应流关闭时清理，下载原件接口不变。
预览复用上述安全选轨，44.1kHz、最多双声道；源文件复制上限512 MB（长度未知也有界），超限提示分段或导出M4A。
多层拒绝、组件缺失、磁盘读写、超时分别显示提示；JavaCV的编解码异常本身也是IOException，须优先区分，native加载失败沿cause链识别LinkageError。
前端请求超时5分钟，转码逐帧检查4分钟期限/线程中断（不是对原生调用阻塞的强制终止）。
压缩包内 QTA 需先解压为项目文件；临时 blob 不走伪造项目ID。回归 `FileControllerQtaPreviewTest`、`tests/media/qtaPreview.test.mjs`。
依据：[Apple QTA/AAC/APAC](https://developer.apple.com/videos/play/wwdc2025/251/)、
[Apple 分层录音](https://support.apple.com/en-ie/guide/ipad/ipadb372d34f/27/ipados/27)、
[听悟功能说明](https://help.aliyun.com/zh/tingwu/features)。

**会议录音实测回归（dev-board#478/#483/#487）**：麦克风面板每次初开优先浏览器
`deviceId='default'`，不再恢复历史 `awd_meeting_mic_device_id`；设备变化按当前选中的
**设备 ID** 保留选择，离线才回默认，重新出现不能抢回来。两个改名输入框走 uni-input 的
`@confirm`，与保存按钮共用方法（中文输入法组合态由 uni-input 处理）。听悟静音结果可能
只有 `TaskId` + `AudioInfo.{Size,Duration,SampleRate}` 而没有 `Transcription.Paragraphs`；
`MeetingTranscriptParser` 只认可这组有效音频元数据的缺段落结果，落既有 `EMPTY`，
错误信封/坏 JSON/错误类型的 Paragraphs 仍是 `FAILED`。解析异常不回显原始 JSON，
面板也遮住旧版本已落库的「转写结果处理失败: …」正文。平台档录前与 EMPTY 页给计费提示，
**不承诺静音免扣**（结算在官网网关）；EMPTY 提示按落库 `gatewayTaskId` 判断，不能按当前
档位推断那次任务是否收费。回归：`node --test frontend/tests/meeting-recorder/*.test.mjs`、
`MeetingTranscriptParserTest` / `MeetingTranscriptionServiceTest`。
**语音插件麦克风过桥（dev-board#1447）**：独立语音面板通过
`plugin-app/voice/meetingRecorder.js` → `pluginVoiceServices.js` 的 `devices` 获取设备。
原生 `MediaDeviceInfo` 的字段是原型 getter，直接交给 `clonePluginData` 会变成空对象，
导致名称全退为「麦克风 N」、设备 ID 丢失并回退默认输入。宿主返回前须显式映射
`{ deviceId, label, kind, groupId }` 普通对象；不要扩大通用克隆器的原型访问范围，
也不要为修名称在后台打开麦克风。回归 `tests/plugins/voice-insight-services.test.mjs`
使用原型 getter 设备对象，覆盖过桥后的名称、所选设备 ID 与未授权空名称。
`node frontend/tests/plugins/voice-devices-browser.mjs` 用 Chromium 假麦克风产生原生设备对象，
经过真实业务桥进入打包语音 iframe，验证名称和所选输入；不使用用户麦克风或真实项目。
**空录音与读不出的结果（BUG-57）**：静音结果的 AudioInfo 也可能嵌在 `Transcription.AudioInfo`
（同层只允许空 `AudioSegments`），同样落 `EMPTY`。平台档网关已 `completed` 但本机读不出结果时，
FAILED 文案按网关回的 `billing.chargedCents`：>0 写「已结算 ¥N / $N（按站点）、不会自动退还、重试可能再计费」；
**0 或缺字段不许说「没扣费」**——网关对已 settled 的 hold 重复拉取（上次响应没送达本机）照样回
`completed` + `chargedCents=0`，completed 响应里没有区分标记，只能写「以系统管理 - 账户与用量为准」。
唯一的「预扣已退还」信号是 `status:"failed"` 且 `chargedCents=0`（网关回之前已 `releaseHold`）。
**客户端不发起退款请求**（结算与退款在官网网关）。录音引擎在结束时按
`decideAutoTranscribe`（`utils/meetingRecorderStatus.js`：不足 2 秒或整场电平峰值 < 0.02）决定
finish 是否带 `transcribe:false`，跳过时面板/胶囊 toast 说明，会议留在「未转写」可手动提交。

**录音自动转写并生成笔录（dev-board#1888）**：按项目开关（`system_setting` `meeting.auto-interview.project.<id>`，默认关；`PUT /api/meetings/projects/{id}/auto-interview`，当前值随 `GET /api/meetings/projects/{id}` 的 `autoInterview` 返回）。面板 `onToggleAutoInterview` 打开前先过平台档转写告知、再弹一次带勾选的费用说明——这是唯一一次确认：开着时后端建档就给会议打 `autoInterview=PENDING`，`meetingRecorder.stopRecording` 见此跳过逐次付费确认（静音/过短仍不提交）。手机「现场录音」落盘后 `MobileRelayClientService` 调 `MeetingAutoInterviewService.onAudioLanded`（ACK 前、绝不抛异常；`registerExisting` 幂等，只有尚无自动状态且 `RECORDED` 的才提交）。`MeetingAutoInterviewService.tick`（30 s）推进 PENDING：转写中就走 `refreshIfNeeded`（面板关着也收结果），转写成功后先认领 `GENERATING` 再按段调辅助模型（`PlatformAiUserScope` + 记账）整理问答正文，`MeetingRecordingService.saveInterviewDocx` 固定写标题/时间/说话人/签字栏，存「访谈笔录-<标题>.docx」（同名加序号）。状态只单向 null→PENDING→GENERATING→DONE|FAILED，每份录音最多自动转写一次、生成一次；失败/空录音/进程中断（启动时 GENERATING→FAILED）只发一条消息中心通知（来源 `meeting-auto-interview`），不重试。关开关后途中的记录摘掉自动状态。自动笔录走单次辅助模型、不经对话 skill，与手动「生成访谈笔录」（会话 kick-off）格式要求一致但不是同一条链路。回归 `MeetingAutoInterviewServiceTest`、`tests/meeting-recorder/skip-silent-autotranscribe.test.mjs`。

**付费转写的提交前确认（dev-board#968，BUG-72）**：三个会提交转写的入口——资源管理器右键「转写」
（project-overview `onTranscribeAudio`，确认在调 register-file **之前**，因为那个接口会当场提交并预扣）、
面板「开始转写 / 重试转写」（`MeetingRecordingPanel.onTranscribe`）、结束录音的自动转写
（`meetingRecorder.stopRecording`，与收尾上传并行问，取消则 finish 带 `transcribe:false`，
`autoTranscribeSkipped='declined'`）——都经 `utils/paidTranscribeGate.js`（接线）→
`utils/paidTranscribeConfirm.js`（零依赖纯逻辑）弹 AwdDialog。**每次都问，不做「不再提示」**
（扣费必须显式）。只有确定不花账户余额的档位才放行不问：`local` / `byok` /
`platformAvailable=false`、会议列表 `configured=false`、这份音频已有记录且状态不在 RECORDED/FAILED/EMPTY（与 register-file 的提交条件逐字对齐）；
档位读不到按可能扣费处理照样问。**档位优先读 `GET /api/meetings/projects/{id}` 的 `tier`**（项目成员可读；
团队服务器的非管理员读不到机器级 `/api/platform-services`），没有才退回后者。框里是计费方式 + 时长（已知时）
+ 预计费用（`/api/platform-services/remote` 的 `asrPrice {unit, creditsPerUnit}`，creditsPerUnit 与
balanceCents 同为「分」，只认 `unit=minute`，精确 op=transcribe 优先于通配 `*`；估算 = ceil(带小数分钟 × 单价)，与网关结算同算法；文案必带「约」）。
**余额数字不上框**（录屏/投屏外泄，dev-board#1713 #119）：余额（顶栏 chip 同端点）只用来判断够不够这次
（时长未知按一分钟单价、无单价按 ≤0），不够才加一句 `meeting.paidConfirmInsufficient`。余额与单价各有 1.5 秒竞速上限，超时就不判断。
AwdDialog 队列非空时持有 `overlayState` 的 `'awd-dialog'`（`utils/dialog.js`），让工作台把 BrowserView 藏起来——
否则网页开着时框被原生层盖住、Esc 进不来，录音收尾会永远卡在等确认。
后端没有取消进行中转写的接口（只有 DELETE 会议），转写中条目因此没有「取消」。
回归 `frontend/tests/meeting-recorder/paid-transcribe-confirm.test.mjs`。

**平台档转写告知只有一处（dev-board#1713 #117/#118）**：告知全文与「我已知悉」勾选只在宿主可信弹窗
`utils/asrNoticeDialog.js`（`AwdDialog` 的 `checkLabel`：不预勾选、勾上才能确认）。插件面板
`MeetingRecordingPanel` 只放提示 +「查看并确认告知」入口，不再自画勾选块；面板「开始录音 / 开始转写」、
资源管理器新建录音在欠告知时**直接拉起这个弹窗、确认后接着做**，不许只闪 toast。插件侧经
`pluginVoiceServices` 的 `acknowledgeNotice` 调同一个函数（取消回 `cancelled`，面板不提示）。
`register-file` 回 `noticePending`，右键转写据此提示 `fileTree.transcribeNoticePending`。
右键转写（`project-overview.onTranscribeAudio`）先 `openPanelInItsDock('voice')` 并发
`recording-focus` 带 `preparing:true`（面板显示「正在准备…」），确认与注册结束后再发一次 `preparing:false`。
`MeetingTranscriptionService.isConfigured` 的本机探测按地址缓存 5 秒（`LOCAL_READY_CACHE_MS`），
面板「重新检测」走 `/api/asr/local/probe` 直探不受影响。回归 `tests/meeting-recorder/asr-notice.test.mjs`、
`MeetingTranscriptionLocalPathTest`、`MeetingRecordingFileAccessTest`。

**转写卡死判定与进度提示（dev-board#532，2026-09-09 维护者拍板）**：会议进入 `TRANSCRIBING`
之后只有上游给终态才会离开，上游永不给终态（听悟任务被清理、网关任务被回收）就永远卡着，
而 `startTranscription` 对 `TRANSCRIBING` 是幂等返回，用户连「重试转写」都点不动。
现在有三条契约：
1. **锚点**：`MeetingRecording.transcribingStartedAt`，与 `setStatus(TRANSCRIBING)` 同一次写入。
   **不许改用 `updatedAt` 或 `createdAt` 顶**——前者被 poll-on-read 每 10 秒的 `lastPolledAt`
   落库刷成「刚刚」，判定形同虚设；后者早于真正开始转写（中间隔着整场录音），会高估已用时。
2. **阈值**：`max(30 分钟, 音频时长 × 3)`（`MeetingTranscriptionService.STUCK_FLOOR` /
   `STUCK_FACTOR`）。超时置 `FAILED` + 可读 error（含分钟数、说明录音完好），
   界面既有的「重试转写」按钮随 `FAILED` 自动出现，不需要新接口。
   音频时长取 `durationMs`；右键转写注册的文件没有这个值，回退按文件字节数 ÷ 转码码率反推
   （偏长的方向是安全的，只会更保守）；都取不到就退到 30 分钟下限。
   **判定必须在 `refreshLock` 锁内、对库里最新那一份做**——放到锁外用旧快照做过一版，
   补盖时间戳的 save 会抹掉并发请求刚写的 `lastPolledAt`，节流失效、上游被问两遍
   （platform 档就是扣两次费），`MeetingTranscriptionServiceTest.concurrentRefreshIsSerializedPerMeeting`
   守着这条。`inFlight` 里的一律跳过：那几步各自已有界超时，判死反而诱导用户重试、二次预扣。
   存量行（`transcribingStartedAt` 为 null）**第一次看见补盖当前时间、不当场判死**，
   代价是最多多等一个阈值，换绝不误杀。
3. **进度字段**：`MeetingRecording.progress`（`@Transient`，`MeetingTranscriptionProgress` 记录，
   由 `attachProgress` 在列表与详情两个端点出接口前挂上，**既有字段一个没动**，
   非 `TRANSCRIBING` 时不出现）。`stage` 三个枚举 `PREPARING`（云端档转码上传）/
   `LOCAL`（本机转写）/ `UPSTREAM`（已有任务号）——**后端只下发枚举不下发中文串**，
   文案在 `MeetingRecordingPanel.progressText` 里按 `meeting.transcribingStage*` 取。
   `estimatedSec` 按音频时长 1 倍估（刻意高估，宁可提前走完也不要钉在 99%），`percent` 封顶 99，
   `estimated` **当前恒 true**：听悟只回 ONGOING/COMPLETED/FAILED、网关只回
   processing/completed/failed、本机是一次性同步调用，**三条路都没有真百分比**，
   界面必须标「(估算)」。`LOCAL` 阶段的文案里绝不能出现「上传」（那一档一个字节都不出网），
   有 `panel-progress.test.mjs` 的断言守着。
  回归：`MeetingTranscriptionTimeoutTest`、`node --test frontend/tests/meeting-recorder/*.test.mjs`。

**本地 ASR（`asr-service/`，P3 起）**：faster-whisper 的 OpenAI 兼容薄包装，形态与 `kokoro-service/` 同构（`app.py` + `requirements.in/lock`，进 pysvc 单包，定位走 `pysvcPath()`）。端点 `GET /health`（带 `modelReady`，不加载模型）+ `POST /v1/audio/transcriptions`。桌面侧 `desktop/main/services/asr-service.js` 分配端口并把 `EXTERNAL_ASR_LOCAL_BASE_URL` 注入后端；模型 `Systran/faster-whisper-medium`（约 1.5GB）走组件管理 `asr-models` 下载，运行时 `HF_HUB_OFFLINE=1`。后端 `service/meeting/LocalAsrClient.java` 探测 + 转写，`controller/LocalAsrProbeController.java` 出 `GET /api/asr/local/probe`（匿名窗口口径与 Ollama 探测共用 `WizardStateService`）。
**Whisper 说普通话时稳定输出繁体**（本机实测两分钟会见录音整篇繁体），社区常用的 `initial_prompt` 偏置一个字都没纠正过来——所以在 `app.py` 里用 OpenCC 做确定性的繁转简后处理（`ASR_OUTPUT_SCRIPT=original` 可关）。

## 已知地雷（节选）

- **asr-service 不像 kokoro 那样把服务门在模型上**：kokoro 的 descriptor 有 `enabled`（没模型不起进程），asr-service **没有**。就绪探测必须能分开「服务没起」（重启应用）与「模型没下」（下 1.5GB），不起进程就只剩前一种结论，用户照提示重启一万次也不会有模型。

## 转写超时与重取结果（2026-09-15，dev-board#650）

云转写等待阈值为max(3小时,音频时长×3)，先查询上游结果再判断本地等待超时。结果下载失败保留原taskId；本地超时后重试查询原任务，不重新提交计费。兼容旧“转写超时”记录，EMPTY终态幂等，锁内用最新快照判断任务与终态。外部真正FAILED仍走原重试流程。本地请求取消不保证上游停止计费，详见 `docs/dev-notes/ai-timeout-cost-audit.md`。


## PDF 加载与保活（dev-board#1504/#1514）（节选）

**录音文件页后处理（dev-board#1670）**：`media/MediaPlayer.vue` 仅在工作台两栏显式开启 recordingActionsEnabled 且音频转写 ready 时挂 `RecordingActions.vue`，通过 `FilePreview` 的 `ai-prompt` 事件接工作台两栏的 `handleMeetingMinutesStart`。纪要复用 minutes-prompt，待办使用 todos-prompt（writer + 源录音可读 + TRANSCRIBED 校验；真实 task_list/task_create，不是 todo_write；负责人沿用日历 @ 成员关联语义，不新增对外通知），导出复用会议 export 接口保存 DOCX 并发 files-changed→extracted 刷新资源树。请求期间互斥，切文件/卸载使迟到结果失效。音频播放与转写的计费流程未改变；视频、Word/PPT/Excel/PDF预览不挂此入口。回归：`node --test frontend/tests/media/*.test.mjs`。

**访谈笔录（问题 31，dev-board#1713）**：会议录音面板「生成会议纪要」旁与 `RecordingActions` 各有「生成访谈笔录」，走同一个 `POST /api/meetings/{id}/minutes-prompt`，加 query `format=interview` 时改调 `MeetingRecordingService.buildInterviewKickoffPrompt`（缺省仍是纪要）。kick-off 以「访谈笔录生成任务」/ "Interview record generation task." 开头，对应 `backend/skills/meeting-recorder/skill.yml` 的 `访谈笔录` / `interview record` 触发词；问答体格式在 `prompt.md` / `prompt.en.md` 末节，产物由 AI 用 write_docx 存为「访谈笔录-<原标题>.docx」（英文 "Interview Record-<title>.docx"）。改开头要同步触发词，`MeetingRecordingServiceTest`、`BuiltinSkillsTest`、`MeetingRecordingFileAccessTest.interviewFormatUsesInterviewPrompt` 两端锁着。

## 转写原稿留存（dev-board#484，PR A）

`meeting_transcript_original` 保存不可修改的标准化原稿；历史标记为 `historical_standardized`，缺失的服务商、模型、音频摘要和生成时间留空，不从当前配置推断。`MeetingOriginalPersistence` 仓库片段统一按项目→录音锁顺序，在同一事务内先保存原稿再发布当前稿；重复任务不覆写。屏上正文与已有原稿都不同时（退回旧版期间写入的），发布新稿前先另存一份 `legacy:<n>`，不丢旧字。转写状态写入走 `saveExisting`，迟到回调不得重建已删除记录。不得恢复为裸 `save`。

`MeetingOriginalBackfill` 启动一分钟后按主键每批25条，每行独立提交；失败重试，不在启动迁移里做整表更新。`GET /api/meetings/{meetingId}/originals` 复用录音的源文件可见权限，只有查看，没有改字端点或新增界面。原稿只在当前部署数据库，不挂到 meeting DTO、不写项目文件树/版本树，因此文件云备份和团队文件同步不默认携带；主动导出转写文件仍按既有文件策略。

删录音用 `deleteWithOriginals`；删案卷的 `PROJECT_SCOPED_ENTITIES` 明确先 `MeetingTranscriptOriginal` 后 `MeetingRecording`，不能指望JPA批量删除触发级联。自选本地文件夹保留不等于数据库转写稿保留。旧孤儿行只统计、不自动清理。

`MeetingRecording.rowVersion` 给旧整行写入统一加乐观锁；`saveExisting` 只接受读到的版本，且不得发布正文。自动笔录用 `updateAutoInterview` 在项目/录音锁下比较原工作流状态和 attempt，只更新自动状态，不合并长任务读到的旧稿。损坏历史 JSON 原字节保留，`contentState=NEEDS_REVIEW`；有效空数组标 `EMPTY`，新成功静音也留一份原稿。历史上游任务号分别保留为 gateway/tingwu 字段，不据此猜服务商或生成时间。

验证：`MeetingOriginalH2FileTest` 用旧应用实体集（排除新增快照表、移除新 row_version 列）创建实际文件库、关闭重开后升级；`MeetingOriginalPostgres14Test` 对专用本机PG14库执行相同事务用例，CI独立服务不依赖可跳过的系统PG探测。`MeetingRecordingFileAccessTest` 守原稿ACL，`ProjectDeleteCascadeTest` 守实际案卷删除链。

# 案卷名单基础（dev-board#484，C＋D，0.101.0）

`TranscriptVocabularyService` 保存明确选定的材料专名及人工词，读取已填的两项公司名称；材料走 `extractTextWithoutOcr`，不启动 OCR/模型。出处由服务端核验并记录文件 ID、提取内容/路径/版本指纹和 UTF-16 位置。每次预览和保存重新检查项目、文件当前权限、AI 禁止标记及版本；过期/不可读词不返回，已带出处的同名候选不能通过人工入口抹掉来源。人工词必须主动确认，不能推断人的记忆来源。可排除单词，删除人工/材料条目与排除公司词分别处理。

每个名字在名单里只有一条，**排除跟着名字文字走，不跟来源走**：来源改版、公司名换栏后仍是排除，只有律师重新纳入才恢复；去掉一个与公司名相同的词，等于排除这个公司名。材料改版后重新选同名词，用新出处替换失效的旧条目并保留排除标记。上限 100 词只数当前可用的词；暂时不可用的词留着，来源恢复后重新可用，总数满 500 条时才清最早的失效词，不清被排除的。

`ProjectTranscriptVocabulary` / `ProjectTranscriptConsent` 只在本机业务数据库保存，不属于 ProjectFile，也不加入云同步/手机目录。项目彻底删除在现有事务清理两表。`TranscriptConsentService` 只保存案卷、实际服务商、告知版本、来源规则及操作者的一次选择；默认关闭，相同范围不重复写入，撤回立即失效。选择记录不是发送许可。

这一块没有 HTTP 入口或前端开关；`Preview.sendingAvailable` 固定为 false，既有转写不读这份名单，也不会标“已用词”。`rememberChoice` 暂为包内方法，只供后续受控接线。实际发送记录见下面「提交尝试」；分享/撤权后对派生转写正文的检查见「转写稿跟着来源材料走」；统一发送判定须等 #2844 合入后接最终 `LocalAiPlaces`，不能自行增加本机判断。隐私文字上线且 B/F 有实际发送能力后才能开放开关。

验证：`TranscriptVocabularyServiceTest`、`TranscriptConsentServiceTest`；`MeetingOriginalH2FileTest`/`MeetingOriginalPostgres14Test` 同时验证新增表及回滚，`ProjectDeleteCascadeTest` 验证两表的项目删除与事务回滚。专项 CI 收录这些测试；存储与模拟权限检查不代表真实上游已使用名单。

## 提交尝试（dev-board#484，C＋D，0.101.0）

`MeetingTranscriptAttempt`：每次**真正重新提交**先由服务端生成 `attemptId`，与录音的「转写中」同一事务落库（`beginAttempt`），之后才出队或联系上游；被别的写入抢先、录音已删或事务回滚，都不留 attempt。按已有任务号恢复查询不算新提交，沿用原来那次。

- `MeetingRecording.attemptId` 是最近一次提交，`transcriptAttemptId` 是**屏上这份正文**出自哪次；重转写失败时两者不同，判断正文来源只看后者。两列都不进接口返回；为空表示升级前的数据，没送过词单，不倒填。
- 后台线程、失败收尾、任务号登记和发布都带 attemptId 比对。`inFlight` 是「会议 → attemptId」，旧线程只能摘自己的。**新增异步路径不许只按 meetingId 改状态**：成功走 `publishTranscript`，失败走 `failAttempt`。
- 请求上游建任务之前必须先调 `enterSubmission`（独立事务写 `submittingAt`），返回 false 就不许联系上游。重启后据此分清「没联系过上游」和「可能已提交、任务号没确认」；后者的文案要说明重新提交可能再次计费。它**不能防止重复提交**：平台档要网关按 attemptId 回放，归 dev-board#484 的 E/F。
- 退回旧版后提交的任务会沿用旧 attemptId：发布时任务号与那次原稿不同，就按 `gateway:<id>`／`tingwu:<id>` 另存，`transcriptAttemptId` 置空。补存的旧正文（`legacy`）只有确认任务号属于它时才写任务号。
- 新原稿的 `attemptKey` 是 `attempt:<uuid>`；旧提交仍按上游任务号，两种不混用。
  两者都没有的旧行用开始时间（`local:<毫秒>`）：数据库把时间四舍五入到微秒，内存里还带纳秒的要先同样进位再截到毫秒，否则会被当成另一次转写、静默不落库。现行提交都先有 attemptId，发布转写走不到这一支。
- 词单随 attempt 冻结（`termsJson`）。`delivery` 只有 `NOT_SENT / UNCONFIRMED / ACCEPTED`；更新语句都带「仍是当前 attempt 且转写中」，返回 0 就是没生效，调用方不得继续发送。收到接受回执前不得标 `ACCEPTED`；未发送时实际词集为空，原因写在 `unusedReason`。目前没有发送能力，一律是 `NOT_SENT` ＋ `SENDING_UNAVAILABLE`。
- 删录音、删案卷与原稿同一事务删 attempt（`deleteWithOriginals`、`PROJECT_SCOPED_ENTITIES`）。

验证：`MeetingOriginalDatabaseTest`（H2 与 PG14 共用）、`MeetingTranscriptionLocalPathTest`、`ProjectDeleteCascadeTest`。

## 转写稿跟着来源材料走（dev-board#484，C＋D，0.101.0）

转写稿可能带有取自案卷材料的名字，所以**它对谁可见，不能宽过那些材料**。规则都在 `ProjectFileAccessService`，由 `TranscriptSources` 从 attempt 冻结的词单读出来源文件；查不清（attempt 缺失、案卷不符、词单坏、材料词没有文件号）一律按不可读处理。人工词、公司名和 `NOT_SENT` 不构成限制。

- 由转写稿写出的文件在 `project_file.transcript_sources` 记下 attemptId，在 `transcript_recordings` 记下来源录音的文件 id（没用到材料的转写也记；都是逗号分隔、`updatable=false`，只走 `updateTranscriptSources`）。**新增任何「把转写稿写成文件」的地方，都要在同一事务里经 `keepFromAiLike` → `recordTranscriptSources`**；复制、转换、压缩经 `inheritAiBlock` 自动带上。
- 客户：来源材料撤回、进回收站、彻底删或移到别的案卷后，转写稿、原稿和导出文件都读不到；来源重新可见后恢复。`setClientVisible(true)` 和只收客户可见文件的群聊（`ImSharedProjectContext`）共用 `openToEveryClient` 检查来源，不另写一份。案卷成员律师不受影响。
- 录音文件本身仍按文件权限给；**凡是把文件变成文字的读取，用 `canReadText` / `requireReadText`，不用 `canRead`**。
- AI：**以读时核对为准**。静态 `canAiRead(file)` 对带来源的文件当场核来源：材料不给 AI 看、在回收站、查不到，或来源录音不给 AI 看，都不读；复制到别的案卷的按原案卷里那份材料现在的状态判断。它经静态持有者调用 bean，没有 bean 时带来源的文件一律拒绝（单测里用 `decideSources` 设定并还原）。只看文件自身标记用 `isAiMarked`；案卷外的副本（知识库、IM 附件）用 `isKeptFromAi`。
- 来源材料或录音标为不给 AI 看时，本案卷里由它写出的文件也写上标记。取消标记不会自动放开，由律师逐个决定；来源还没放开时，`setAiBlocked(false)` 拒绝并点名是哪份（律师无权看的案卷不点名）。
- **来源录音两侧规则不同**。给 AI 看：导出稿和访谈笔录跟着录音走，先标后标一样；录音删掉时按删之前的状态留住。**任何永久删除 `project_file` 行的地方，删行前都要调 `ProjectFileAccessService.beforePurge`**，它给所有案卷里的导出稿写标记，并在 `meeting_recording.audio_kept_from_ai` 记下。给客户看：录音「仅本人」、收回或删除都不影响导出的 Word，只给文字不给录音是正常做法；材料的限制照旧。
- 锁：写出文件前先 `cloudStorageQuota.lockProjectForWrite`（锁账户行），再 `lockSources`（锁案卷行）；`setAiBlocked` 也锁案卷行。次序与删案卷一致（账户 → 案卷 → 文件行），不要反过来。
- 本机内核（`LocalCoreStore`）不重复判断来源，客户遇到带来源的文件一律拒绝。
- 录音、视频不能当词的来源材料：它的文字本身就是转写稿。

开放发送前还要处理：清单重建的行、应用外改名会丢来源列；这两列之前导出的文件没有录音关联；AI 自己写的纪要不追踪来源。目前没有发送能力，没有数据受影响。

验证：`TranscriptSourceRulesTest`、`TranscriptSourceDatabaseTest`（H2 与 PG14 共用，含并发）、`MeetingRecordingFileAccessTest`、`AiBlockedPersistenceJpaTest`、`LocalCoreStoreTest`。

## 删案卷时的录音（dev-board#3032）

自备听悟的录音先传到用户自己的存储空间中转。删案卷时，`ProjectCleanupService.relays` 把走过这条路的录音按编号列出要删的键（`mp3`、`webm` 和录音自己的格式），记进 `project_cleanup`，由每分钟的清扫用当前钥匙逐个删；没填钥匙、连不上、没权限都留着记录接着试，不列举也不整段删用户的存储空间。上传途中案卷被删的，`submitToTingwu` 收尾时自己删，删不掉交给 `ProjectCleanupService.recordingLeft`。`deleteQuietly` 只用于转写正常结束，会吞掉错误；要知道删没删成用 `delete`。

三档在上传前、提交收费任务前都要用 `currentAttempt` 核对录音还在。本机识别放在单独线程，每 `recheckEvery` 核对一次，录音没了就断开；本机识别服务可能还会算完手上那一份。自动笔录每一段调用模型前、存 Word 前核对录音还在。新增一步对外发送时照此办理。回归 `MeetingTranscriptionDeletedCaseTest`、`MeetingOssClientImplTest`、`MeetingAutoInterviewServiceTest`、`ProjectDeleteCleanupTest`。
