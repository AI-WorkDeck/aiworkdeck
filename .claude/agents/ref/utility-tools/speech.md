# utility-tools / 朗读（TTS）

从 `.claude/agents/utility-tools.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 分组清单（前端组件 / desktop 宿主 / 后端 API 三层）（节选）

**语音 TTS**：`EasyVoicePane.vue`（api：getTtsVoices/generateTtsAudio）；desktop 本地 Kokoro 由 `desktop/main/services/kokoro-service.js` 管理；后端 `controller/TtsController.java`（/api/tts/voices、/generate）+ `service/TtsService.java`。**只有本机一档**：桌面捆绑 Kokoro，OpenAI 兼容 /v1，地址 `external.tts.local-base-url`（打包态由 Electron 注入动态端口），地址为空即「组件未就绪」。云端 ElevenLabs 那一档与 `external.tts.provider` 开关已整体移除。easyvoice Docker 段已停用。

**两条改这块必须知道的事（2026-08-17 排查）**：
1. **本机引擎只吃 `rate` 一个参数**（倍率制字符串，`TtsService.parseSpeed` 认
   `"1.2"`/`"1.2x"`）。面板上曾有语速/语调/音量三个滑杆，**三个都是死的**：前端把
   `'+0%'`/`'+0Hz'` 写死在 payload 里、根本没读滑杆的值，而 `'+0%'` 传给 `parseSpeed`
   解析失败恒回落 1.0。#386 把 `rate` 接上了，本次进一步把滑杆本身改成倍率制
   （50..150 = 0.5x..1.5x，界面直接显示 `1.3x`），并删掉语调与音量——本机引擎不支持，
   留着就是骗人。`generateAudio` 的形参也收窄成 `(text, voiceId, rate)`；
   `TtsController.GenerateRequest` 的 `pitch/volume` setter **保留但不再往下传**
   （删字段会让存量客户端的请求体反序列化炸掉）。`TtsServiceTest` 有一条回归钉死
   「百分比串是无效输入」。
2. **`kokoro-service` 在打包态被 `modelManager.isInstalled('kokoro-models')` 卡着**——
   那是个约 300MB 的下载组件，不随包发出（随包的是代码）。端口分配了但服务没起来是常态，
   表现为 `/api/tts/voices` 返回空数组、下拉框空着。`platformServices.js` 里那条
   `LOCAL_TIER_READY.tts` 已随「TTS 去掉档位」一起删干净，不用再管。
   **面板不止把这件事说在合成之前，还给了就地出路**（形制照搬会议录音的 `.mr-tier-gate`）：
   `.ev-gate` 在音色列表为空时出现，按三种情形分说——模型没下（给「下载语音组件」，
   走 `host.model.download('kokoro-models')` + `onProgress` 订阅）/ 模型下好了但引擎没跑
   （只给「重新检测」）/ 浏览器版根本没有本机引擎（只说明，不给下载入口，`host.model` 缺席）。
   **下完必须显式 `host.services.ensure('kokoro-service')`**：那个 descriptor 的 `enabled`
   门在模型上，不主动拉一把就要等到下次启动应用才会起来，用户会以为下载白做了
   （`service-manager._start` 每次重新求值 `enabled`，此刻求值必然为真）。
   引擎平时不运行：打开面板取音色时后端先请桌面端启动它，超过 1.5 秒面板显示 `panels.evStartingEngine`，
   `getTtsVoices`/`generateTtsAudio` 的超时因此是 10 分钟（`TTS_TIMEOUT`），别改回 uni 默认的 60 秒。
3. **组件的 `sizeHint` 不带语言**（写 `'300 MB'` 不写 `'约 300MB'`）：它会被塞进 admin 的
   下载/删除确认文案与语音面板的按钮，那些串是双语的，「约」写在 descriptor 里就会
   原样出现在英文界面上。修饰词归各处的 i18n 串。**注意 `MeetingRecordingPanel` 整个面板
   仍是硬编码中文、没做 i18n**，英文版下那一片本来就是中文——这是既有欠账，不是本条引入的。

**企业洁净版朗读（dev-board#1941 A3 c）**：clean 档位没有 Kokoro（`state.excluded` 含 `kokoro-runtime`），`EasyVoicePane.loadModelState()` 切到 `utils/ttsSystemReader.js`：Web Speech API，`listSystemVoices` 只列 `localService` 音色（不出网），接口与 `createTtsReader` 同形，暂停 = 取消当前段、继续 = 重读该段（Chromium 的 `speechSynthesis.pause()` 不可靠），只播放不导出（导出区隐藏）；没有本机音色时 gate 显示 `components.notIncludedState`，不出下载按钮。切换前发出的 Kokoro 音色请求回来按过期丢弃。测试 `tests/tts/system-reader.test.mjs`。

**长文即时朗读（dev-board#1337/#1338）**：`EasyVoicePane.vue` 的按钮是“开始朗读”，通过 `utils/ttsText.js` 按自然标点/长度上限保留原文分段，`utils/ttsReader.js` 串行调用现有 `/api/tts/generate`，首段返回即播、同时准备后段；不要再次等全部段完成才建播放器。字幕来自朗读时的文本快照，由每段真实 `playing` 事件更新，保留 `highlight-sentence/clear-highlight` 对文档宿主的兼容事件；不按字数占比猜时间。播放中语速直接修改 HTMLAudioElement.playbackRate（保音高），合成固定 rate=1，避免倍率叠乘；下载按钮明确为原速 WAV，仅全部合成成功后可用，`utils/ttsWav.js` 合并PCM数据并重写头部，不能拼接多个RIFF文件。编辑/清空/导入新文本、停止和卸载都使旧任务失效并abort客户端请求，禁止迟到播放；已在Python运行的单段仍可能算完，不声称推理即时中止。`generateTtsAudio` 传 signal、logBody:false，避免记录文书正文。回归 `npm run test:tts`，现有 `test:project-home` 和 `test:optional-components`；真实浏览器/本机模型性能另见本次PR和 `docs/tts-instant-reading-research-2026-10-17.md`，源码合并不等于已发版。

**朗读面板与键盘（dev-board#1339）**：音色使用共享 `AwdSelect` 的可选 `searchable/searchLabel/searchPlaceholder/emptyText`，过滤后仍发出原始 `range` 下标；当前朗读使用启动时的音色快照，更换音色在下次朗读生效。播放速度0.5–2x，方向键每次0.05、PageUp/Down每次0.25、Home/End到边界，恢复原速不重合成。Uni H5 的按钮和滑杆不是原生 HTML 控件，Enter/Space、焦点、禁用态和 slider ARIA 须显式接通；正文通过真实 textarea 的原生 input 监听同步（卸载时解除），避免 Uni 的100ms输入节流截尾，也不要在开始时无条件将DOM值反灌模型（导入后的DOM可能尚未更新）。真正聚焦的 textarea/search input 还须设置可访问名称，不能只标 Uni 外壳。错误提示持久显示，面板遵守 `docs/dev-notes/sidebar-ui-standard.md` 和跨平台设计令牌。真实 Uni 编译的隔离浏览器回归见 `frontend/tests/tts-panel-ui/README.md`，其服务与音频为合成夹具，不等同于已安装 Electron、完整工作台或正式发版验收。


## 已知地雷（节选）

- Kokoro 大陆网络 401 = hf_xet 绕镜像问题，禁 xet 修（PR#142）。asr-models 的下载走同一条路，同样禁 xet。
- **Kokoro 英文音色的运行时出网（dev-board#591）**：misaki 的 `en.G2P` 缺 `en_core_web_sm` 时会 `spacy.cli.download`（先 GET raw.githubusercontent.com 的 compatibility.json，再 `pip install` 进 `sys.executable` 的 site-packages，也就是 App 包内），`HF_HUB_OFFLINE=1` 管不到。kokoro-runtime 1.0.0 的 lib 就缺它（实测离线时 af_/bf_ 合成 500，中文不受影响）。现在三道闸：lock 钉死模型 wheel、`app.py` 的 `_require_en_spacy_model()` 缺模型直接拒绝、pack-release 冒烟在死端口代理下真跑 `en.G2P()`（契约测试 `desktop/tests/kokoro-offline-english.test.js`）。**lock 改动要走 pack 发版才到用户手里**。中文 pipeline 的 `ZHG2P` 没传 `en_callable`，不碰 spaCy。
