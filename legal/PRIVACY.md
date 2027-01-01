# AI WorkDeck 隐私说明

更新日期：2027-01-01

本说明描述 AI WorkDeck 桌面应用及 Office/WPS 插件的两件事：

- **第一部分 · 平台服务**：哪些数据会经过我们的服务器、存放多久、何时删除；
- **第二部分 · 使用统计**：采集什么、不采集什么、如何关闭。

英文版见文末（English version below）。

---

# 第一部分：平台服务

## 一、AI 模型请求的处理路径

桌面端主对话按所选通道处理：

- **本地 Ollama**：内容只在本机处理。
- **自备 Key**：你的机器直连所配置的模型服务商。
- **国内站「AI WorkDeck 云端」**：文本、相关文件片段、图片及必要会话上下文经 AI WorkDeck 国内服务器转发至阿里云百炼北京接入点，用于模型推理；平台服务器记录账户、模型、用量与结算信息，不将转发正文写入该计费网关的日志或账本。每轮对话的请求另带一个本轮计费标记（由本机随机密钥与会话、轮次标识计算出的散列值，不含内容，不可反推会话），网关把它记在该次请求的结算记录上；桌面端随后用同一账户凭据向官网查询这一轮的实扣金额，用于在对话下方显示。
- **国际站「AI WorkDeck 云端」**：服务器签发限权密钥并结算用量，桌面端使用该密钥连接 OpenRouter，再由其转发给所选模型的实际推理供应商。每次平台调用后，桌面端用账户凭据把 OpenRouter 返回的生成编号和一个计费标记（在本机算出或随机生成，不含内容）发给本站；本站据此向 OpenRouter 查询该次调用的费用并结算，桌面端再向本站查询实扣金额，在对话下方和「最近用量」中显示。编号不含内容；自带密钥的调用不发送。使用 Claude 模型时，请求还带一个随机生成的对话编号，让同一段对话留在同一家推理供应商，以便重复的内容按较低的缓存价计费；该编号不由你的账户、项目或对话内容得出，只保存在运行中的程序内存里。使用国际站平台通道时，程序还会向本站读取平台提供的模型清单，请求不带账户信息和任何内容。国际站签发平台 AI 密钥和模型列表时，会在服务器本地的数据库中按你的 IP 地址查出所在国家或地区，以决定你所在地区可用的模型；查询不发往任何第三方，不保存 IP 地址或查询结果，该国家或地区代码仅在你的设备上缓存最多 24 小时。通过 Word 插件、手机、聊天软件或律师为客户开设的问答助手使用国际站服务器时，该服务器以同样方式在本机数据库中查出国家或地区，把这个代码连同你的账户编号和时间在内存中保留最多 6 小时，以便回复聊天消息等不由你直接发起的请求也按它判断；它向我们自己的官网服务器请求与你的 AI 密钥有关的内容时会附上这个代码，官网不保存；不保存 IP 地址，也不写入数据库或日志。

国内站使用百炼北京接入点不代表所有模型的推理均在中国内地完成。实际处理地域取决于所选模型及供应商的部署范围，部分模型可能在境外处理；模型供应商的处理及保存规则适用其服务条款与隐私政策，不能将平台网关不保存正文理解为第三方零留存承诺。参见[百炼北京接入与部署范围](https://help.aliyun.com/zh/model-studio/beijing-access-information)。

你主动开启文件云端备份、共享项目或跨设备传输时，适用下文存储与中转规则。Office/WPS 插件、共享案件库、沟通助手和手机个人助理本来就在云后端处理授权材料；其平台模型请求同样按站点接入百炼或 OpenRouter。涉及执业保密义务时，请依据实际通道判断；可更换模型或停止使用云端模型。

**下一句建议（桌面端，可关闭）。** 默认开启；仅当当前可见对话正常结束且输入框为空时，用你当前选择的模型生成一条下一步指令建议，会增加少量模型用量。请求只使用本机已有的最近 6 条会话消息的有限正文（每条至多 2,000 字符，剔除工具过程和思考），不另外读取附件或文档，最多等待 15 秒；使用本地模型时不改走云端。建议不是自动执行：你可以点击后修改，或在空输入框内按 Tab 发送。输入区的「下一句建议」开关按本机、服务器和用户保存；关闭后不再发起新的建议请求，已发出的模型请求可能仍完成。

建议及采纳、修改、忽略结果只在本机保留 30 天；删除或回退会话时同步清除该会话的建议记录。采纳或修改必须关联后端已接收的那条用户消息；发送失败不记为采纳。生成同一会话的后续建议时，最近 3 条反馈（包括建议文字及用户最终发送文字的前 500 字符）会随上下文发送给当前模型，用于调整建议；不会自动训练模型，也不进入匿名使用统计或另行回传给 AI WorkDeck。建议请求使用与原对话相同的模型供应商数据流。

**文档自动补全（桌面端，可关闭）。** 开启后，停笔时使用设置中的默认模型（国际平台未另选时为 DeepSeek V4 Flash）生成短建议，再把同一候选、光标附近原文和候选引用的依据交给当前通道的两个审读模型分别审读（国内平台为 Qwen3.8 Max、Qwen3.8 Flash；国际平台为 Kimi K3、Grok 4.3；OpenRouter 自备密钥为 Kimi K3、Qwen3.8 Max）。生成使用有界的当前文档上下文及你明确选择的参考材料，不自动扫描项目；审读仅接收该候选所引用的依据，不另行读取附件。这些调用通过当前站点的平台额度或自备密钥通道计费，共享30秒期限；本地模型通道不转发云端。正文与候选不写入该建议服务的日志或数据库，也不用于自动训练。模型审读不能保证正确，建议仅在你接受后插入，接受前还会核对文档版本和光标位置。可在自动补全设置或 AI 审校面板关闭并重新开启；关闭会取消在途任务，已发生的用量仍可能结算。手动本地词库不受影响。

**智能决策辅助（实验性，可选）。** 对话输入框下方显示开启/关闭状态，默认关闭，偏好按本机的登录用户和服务器分别保存。该功能仅适用于 OpenRouter 通道；国内百炼通道不调用 Jev。开启后，本次输入及可用工具的类目、工具名会经当前 OpenRouter 通道发送给 **TypeSafe Jev**，仅用于预选工具类目，尝试减少提供给主模型的工具说明 token 和总费用；它不更换你选定的主模型。Jev 调用本身会产生少量费用，按当前平台额度或自带密钥结算，回复可能稍慢；单次判断最多等待 2.5 秒，低置信度、超时或不可用时沿用原流程，不保证每次更快或更省。

这项判断**不会额外附带附件、历史会话或文档正文**，但你粘贴或直接写在本次输入中的材料仍属于发送内容。Jev 的问题文本及响应正文不会写入该辅助服务的日志；调用用量按既有模型计费流程记录。使用本地模型时不请求 Jev，不向它外发内容，也不产生 Jev 费用。关闭后，后续发送不请求 Jev、无 Jev 费用；已提交任务保留发送时的选择。此开关不影响原有主模型对话的数据流。

## 二、平台代采档下会经过我们服务器的内容

桌面版全新安装时，下列服务默认落在「平台代采」档：由 AI WorkDeck 统一向供应商采购、按 Credits 计费，你不必自备 Key。**该档下，本次调用必需的内容会经我们的服务器转发给对应供应商**：

| 服务 | 经我们服务器的内容 | 供应商 | 我们是否留存 | 删除时点 |
|---|---|---|---|---|
| 会议录音转写 | 录音音频文件、转写结果 | 阿里云听悟 | 音频在对象存储中转 | 转写完成或任务失败即删；另有 24 小时生命周期规则兜底 |
| 图片文字识别 | 待识别的图片 | 阿里云 OCR | 否 | 调用结束即无；导出 Word 或可搜索 PDF 时的识别结果保存在运行 AI WorkDeck 的电脑或服务器上，避免同一份文件重复识别，用到它的项目都删除后一起删除 |
| 联网搜索 | 搜索关键词 | 博查搜索 | 否 | 调用结束即无 |
| 企业工商信息 | 公司名称或统一社会信用代码 | 企查查 | 否 | 调用结束即无 |
| 证券财务数据 | 证券代码与所查字段 | Tushare | 否 | 调用结束即无 |
| 法律法规检索 | 检索词 | 北大法宝 | 否 | 调用结束即无 |

**只有会议录音这一项会在我们这里落盘。** 音频文件由桌面端直传我们的对象存储（不经过应用服务器），转写完成后由代码删除该对象；同时对象存储配有 24 小时生命周期规则，代码漏删时兜底清理。转写结果回传桌面端后不在我们这里保留。

**其余各项只在调用发生的那一刻透传**：请求内容不写日志、不入库、不用于任何模型训练。

**这六家供应商全部在境内**，平台代采不涉及向境外提供个人信息。

**语音合成不在这张表里**：它只有本机一档，随包内置的引擎在你的机器上合成，不出本机，也没有云端通路。

**可选组件的模型文件从公开模型站下载，同样不经过我们的服务器。** 文档解析、语音合成、本机转写这几个可选组件的模型不随安装包分发，只在你主动点「下载」时，由你的机器直接从 ModelScope（modelscope.cn）下载；连不上时改从 HuggingFace 镜像（hf-mirror.com）下载，其中较大的文件可能由 HuggingFace 官方 CDN 提供。下载请求只包含要取的模型名与文件名，不上传任何文档、对话或其他用户数据。

**跨文件参考与修改（Office/WPS 插件）。** Office/WPS 任务窗格里的 AI 连的是我们托管的插件云后端（addin.aiworkdeck.com / addin.workdeck.ai）。它可以读你指定的其他文件、改你另一个打开着的文档，因此下列内容会经过我们的服务器：

- **另一个打开着的文档**：你在 A 文档的窗格里要求 AI 参考或修改 B 文档时，B 的正文与要写入的改动经云后端在**你同一账号**的两个窗格之间转发，原始转发载荷仅在内存中暂存。只有当时开着 AI WorkDeck 窗格的文档才改得了，其余文件一律只读。
- **桌面端项目里的文件**：AI 需要参考你桌面端项目里的文件时，由桌面端在你本机抽出该文件的文字，经云后端转发给 AI，原始转发载荷仅在内存中暂存，参考读取不收费。桌面端为此与**既有的**插件云后端多保持一条连接，不新增其他服务器。
- **云端项目与官方案件库里的文件**：这些文件本来就存放在我们这里，AI 按你已有的项目/案卷读取权限取用其文字，只读不改，不另外留存副本。
- **你关联的 GitHub / Gitee 仓库**：你在插件里关联仓库后，云后端会使用你提供的访问令牌读取该仓库的文件列表与你要求参考的文件（出站访问 api.github.com 或 gitee.com），**只读、不提交、不推送**；令牌加密保存、不回显、不写进日志，可随时在插件里解除关联。

**插件的正文与会话留存。** 当前文档的内联正文和参考工具的原始参数、读取结果只用于本轮处理及短期内存缓存，不写入请求队列或会话历史；插件不自动生成持久化的会话摘要。排队输入的正文内存副本最长保留 30 分钟，容量不足或服务重启会提前失效，届时要求重新上传。用户发送的消息、AI 回复及其思考记录作为会话记录保存，**保留至用户删除该会话，没有另设自动到期日**；其中由用户粘贴或 AI 引用的文档文字也随会话保存。删除会话同步删除消息、队列请求与派生摘要，并清除正文缓存；计费用量记录不随会话删除。已同步到桌面项目的副本按该项目规则管理，删除云端会话不反向删除桌面副本。

参考材料的原始转发载荷不写应用日志，我们不将这些材料用于模型训练。参考读取本身不产生 Credits 扣费，AI 推理和整份文件的跨设备传输仍按各自规则计费。历史版本曾将内联正文存入请求队列、将工具片段存入会话并生成摘要；本次更新清理在线数据库请求队列中的历史内联正文；对于仍可根据请求来源识别为 Office/WPS 插件的会话，另清理工具原始摘录和派生摘要。缺少来源记录的历史会话无法可靠自动归类，不属于这项按插件来源执行的清理范围。运维备份与已发送给第三方的内容不等于在线数据库，不能据此承诺追溯删除全部副本。

**插件 AI 的接收方。** 官方插件的请求先到 AI WorkDeck 云后端，再按站点经**阿里云百炼（国内站）或 OpenRouter（国际站）**转发给所选模型的实际推理供应商。可选模型的开发方包括 DeepSeek、智谱/Z.ai、月之暗面/Moonshot AI、阿里巴巴/Qwen、Anthropic、Google、OpenAI 和 xAI；模型开发方与实际承载推理的供应商可能不同，具体取决于模型和路由。发送内容包括本次提问、必要的历史会话、当前文档及用户指定的参考内容。百炼、OpenRouter 与各推理供应商的留存、训练和处理地点适用各自政策，不能将我们的内存处理规则理解为第三方零留存承诺；供应商信息见 [OpenRouter 供应商列表](https://openrouter.ai/providers/)，其处理规则见 [OpenRouter 隐私政策](https://openrouter.ai/privacy/)。

**尽调协作。** 客户通过邀请码进入受邀项目，不改变完整客户端的个人登录身份。桌面端的项目访问令牌按本机用户及所连接账户加密保存；浏览器门户仅在当前标签页的会话存储中保留，刷新可恢复，移除连接会清除本地记录。律师发布的清单、客户上传的文件与历次补传、说明、申诉、律师复核及站内通知保存在所连接的案件库，直至按项目规则删除；撤销邀请码或移除连接不删除已交付的材料。

律师主动导入清单、生成示例或报告时，清单文字、要求或所选材料的必要正文会经现有 AI 通道处理。只有律师发布时启用 AI 核验且客户提交时同意，上传材料才会自动交给该通道核验；未同意时由律师处理。共享案件库的调用从案件库服务器发出，按站点经百炼或 OpenRouter 及实际模型供应商处理，图片提取文字可使用既有 OCR 服务；自动核验使用发布律师的 AI 额度。示例生成只发送清单名称和要求，不附客户文件。未完成的清单导入任务暂存提取文字，完成或失败后清除任务输入；生成结果、核验引用和报告勾稽随项目保存。模型结果仅用于辅助，律师确认与 AI 核验分别记录。站内通知和应用打开时的系统通知不向短信服务发送文件内容；关闭应用后的系统推送不在当前功能范围。

**第三方插件的自有服务（可选，新宿主能力）。** 启用声明了网络权限的插件并使用其连接、MCP 或订阅功能时，本机可向该插件清单声明的 HTTPS 服务发送本次操作参数，以及你已授权该插件读取并用于该操作的材料。接收方由插件开发者提供，可在插件设置和清单中核对；它可能不是 AI WorkDeck 的服务。自有账号登录在系统浏览器或宿主可信连接表单中完成，令牌按用户、宿主账户、插件和连接加密保存在本机，不提供给插件页面。你可以断开连接、撤销开发服务授权或禁用插件；这会阻止后续使用该连接，不能撤回接收方已经收到的内容。

开发者订阅状态由其服务返回，付款页面经确认后在浏览器打开，登录与付款信息按接收方政策处理。使用主产品共享 AI、文件或文档通道时仍适用本说明对应规则及产品额度。插件开发投稿只在开发者主动提交时上传插件源包和清单到官网，不自动上传工作项目材料；审核与签名不意味着第三方服务采用与主产品相同的留存规则。

**DPIA 工作台插件（可选，新宿主能力）。** 安装启用后，评估材料、事实记录、补答、报告与历史版本以明文保存在运行插件的后端用户目录，按 AI WorkDeck 用户和项目分隔；桌面本地后端存于本机，团队后端存于该服务器。你明确启动分析、复评或报告任务时，材料经现有原生 AI 会话发送给所选模型，检索沿用宿主既有通道及计费规则。核验公开模板时直接访问欧洲数据保护委员会网站（edpb.europa.eu），只请求公开资源，不向上游工作台作者上传评估材料。导出写入当前项目，适用该项目的备份与共享规则；删除案卷时，这个案卷下所有用户的评估材料一起删除，删除确认框会写明；把案卷从案件库移除时，案件库里存的那些同样一起删除；禁用或卸载插件不删除评估历史，删除原生会话也不同时删除插件案件文件。

**包晴天插件（可选）。** 安装并启用后，插件在你登录、浏览案源或管理笔记时，由本机直接访问包晴天服务（uat.bqt.com）。发送验证码和登录会向包晴天提交你填写的手机号、区号和验证码；新增、修改、发布或删除笔记会向包晴天提交对应内容或状态。新建图文或视频笔记时，你主动选择的图片、视频和独立封面会经本机插件上传到包晴天指定的腾讯云 COS 存储；上传签名和分片缓存仅在本机后端内存中暂存，不写入插件配置。会话仅保留在本机后端内存，按 AI WorkDeck 用户隔离，退出插件登录或重启后端即清除。笔记保存在包晴天平台，受其用户协议与隐私政策约束；本插件不上传项目文件正文，也不向 Marketplace 回传笔记或案源。工作区页面操作不主动调用模型；本插件的工具桥仅供页面加密调用，不开放 AI 对话中的明文业务调用。公开发布与删除由你明确操作；关闭未保存的编辑页可能丢失本页草稿。

**项目沟通 IM 插件（可选，需支持此功能的宿主与服务端）。** 你启用并使用聊天后，会话名称、成员身份和角色、邀请记录、消息正文、已读位置以及你主动发送的文件，会传送并保存在所连接的 AI WorkDeck 协作服务中，用于跨设备和多人通信。当前实现不提供端到端加密；会话成员能够读取会话内容，服务运营方也具备管理存储的技术能力。退出或被移出会话会撤销后续访问，不会删除其他成员已有的聊天记录、下载副本或项目归档；消息和附件当前没有自动到期删除规则；项目从协作服务器上删除时，该项目的项目群和项目助手私聊连同消息、附件、邀请记录一起删除，其他情况需要删除服务端数据时请联系平台。国际站没有可用协作服务时，不会自动改用大陆节点。律师给客户签发访问码后，客户可以在客户门户里阅读并发送该项目群的消息和文件：客户的消息、文件、称呼与已读位置同样保存在案件库服务器上；客户只能进入该项目的项目群，默认只看到加入之后的消息（律师签码时可选择开放此前消息），律师发的文件逐个开放后客户才能下载；访问码过期或被撤销后，客户立即无法再读写聊天，已发送的消息保留在项目群中。

**客户问答助手（律师主动发布时）。** 律师为放进案件库的案卷发布客户问答助手时，所选知识库文件夹里 Markdown 笔记当时的内容与路径，以及律师填写的助手设置（名称、问候语、可回答范围、必须转给律师的事项、语气），会上传并保存在案件库服务器上；之后修改笔记不会自动上传，重新发布才会替换。为提醒律师资料已有更新，发布所用的电脑在本机保存当时发布的笔记路径、内容指纹（不含正文）、文件夹和知识库位置，比对在本机进行，结果不上传；提醒是否已读也只保存在本机。这些记录属于这台电脑上的案卷，换账号登录不会删除，在这台电脑上删除助手或删除案卷时一并删除。持具名访问码的客户在客户门户里向助手提的问题、助手的回答、转给律师的待办和律师的回复保存在案件库服务器上，客户只能看到自己的对话。生成回答时，客户的问题、最近几轮已回答的对话和与问题最相关的笔记摘录，从案件库服务器经发布律师的 AI 通道（按站点经百炼或 OpenRouter）发送给模型，费用从发布律师的账户扣除，不用于训练模型；涉及期限或紧急事项、律师指定的事项或客户要求找律师的问题不经模型，直接转给律师。为执行律师设定的每位客户每月 AI 费用上限，案件库服务器按客户和月份保存估算的费用金额与提醒状态，并逐次保存每次调用所用的模型、单价、暂计与计入的金额和时间（不含问答内容），只有该案卷的律师可以看到费用合计，客户看不到。删除助手会一并删除其笔记副本、对话和待办；上述费用记录在删除助手后仍保留，避免重新发布后当月上限重新计算。案件库里的案卷删除时，助手随即停用，它的笔记副本、对话和待办一起删除；上述费用记录在案卷删除后仍保留，用于核对花费，其中只有编号、模型、时间和金额，没有问答内容，没有另设自动到期日。仅删除律师本机的项目时，案件库里的助手和这些内容不受影响。桌面端的测试对话用律师自己的账户调用同一通道，测试记录不保存。

**数据抽取与助理交办的花费记录。** 删除案卷或其中一张审阅表时，数据抽取的结果、所读文件的清单和抽取要求一起删除；删除案卷时，助理交办和每次运行的回报、文件名也一起删除。每次抽取或运行只留下编号、所用模型、状态、时间、数量和金额，用于核对花费，没有另设自动到期日。

**沟通助手。** 项目、团队、律所的助手明确标为 AI，不占真人成员名额。群内回答对群成员可见，助手仅使用本群讨论、向全群开放的附件及对应层级的共享记忆；不会自动读取提问者的个人记忆或下属项目。与项目助手私聊时，宿主会将当前用户有权读取的项目档案、项目记忆索引、文件清单及有数量和长度上限的材料正文，经同一协作服务交给官方云端模型；私聊及这些材料不会自动发布到群内。助手请求、回答和运行状态保存在该会话中，遵循上述聊天保存规则。沟通助手使用提问者的平台 AI 额度，不使用桌面端选择的本地模型或自备密钥；没有可用额度时不借用服务器密钥。资料会经过 AI WorkDeck 协作服务，再按站点经百炼或 OpenRouter 到实际模型提供商；第三方处理与保存规则适用相应平台及模型供应商的政策。撤销本地项目权限会阻止新的资料提取，但不会追溯收回已经提交的本轮资料快照或删除原有聊天；团队、律所会话每次按相应层级成员身份核验。单人助手群和私聊发送后会请求回答，多人群需明确唤起。撤销附件开放阻止后续读取，不能撤回已生成的回答或他人保存的副本；助手当前只读，不自行修改文件或代替成员作出业务决定。

聊天成员身份独立于项目权限，进群不会自动开放项目库。只有你主动保存文件、关联项目或归档聊天时，相关内容才写进当前项目，并按该项目已有的访问和 Git 同步规则保存；聊天默认不自动归档到 Git。把材料加入 AI 后，只有你发起 AI 请求时才按既有模型通道处理。插件页面不接触账户密钥或设备令牌。

**腾讯会议插件（可选）。** 从插件广场安装并启用后，插件在你检查连接、登录或同步等操作时调用本机腾讯会议官方 `tmeet` CLI，由该 CLI 直接连接腾讯会议服务。授权凭据由官方 CLI 保管；会议列表和同步设置缓存在本机，按需读取的逐字稿也会保存在本机任务结果中，主动归档的材料写入当前项目，不上传到插件广场。CLI 的登录账号由同一操作系统用户共享；退出授权会影响本机其他使用该 CLI 的程序。主动选择生成纪要或待办时，已归档材料按既有 AI 对话流程交给你选定的模型处理。删除案卷时，同步到该案卷下的会议逐字稿，以及插件在本机缓存的该案卷会议列表和同步设置，会一起删除；本机文件当时删不掉的，稍后自动再清。只记下这些录制的编号和删除时间，以免下次同步又导回来。

**剪贴板插件（桌面端，默认关闭）。** 系统级剪贴板记录须你在剪贴板面板里点「开始记录」后才启动；开启后，你在任何软件里复制的文字、图片和文件路径（可能包括密码、验证码和其他事项的材料）会保存在本机（应用本地数据库与数据目录 `storage/clipboard/<用户>/`），剪贴板功能本身不上传这些内容，也不交给 AI 模型；你把某条记录插入文档或对话后，按该文档或对话的规则处理。复制文件时，应用仅获得读取该文件的授权，用于在面板中显示。「暂停记录」随时停止采集，「全部清空」删除已保存的记录。升级前没有做过选择的用户，升级后同样默认关闭；此前已记录的内容保留，可在面板中清空。

**本机数据库备份（桌面端）。** 为防意外断电或强行关机损坏数据，软件会在启动时把本机数据库复制到同一数据目录的 `database-backups/` 文件夹：每天第一次启动一份，上次没有正常退出时另加一份。备份只存在本机，不上传。每天第一次启动留的备份，最多保留最近三份；上次没有正常退出时留的备份，最多保留最近两份。两类分开计算，新的只替换同一类里旧的。你在软件里删除的对话、记录等内容，可能还留在较早的备份里，直到那份备份被替换。没有正常退出时留的备份，要等以后又有没有正常退出的情况才会被替换，可能保留很久。想提前清掉，可以退出软件后自行删除该文件夹。

**AI Firm 插件（可选）。** 启用插件后，本机通过宿主声明式连接向案源平台（`ai-firm.aiworkdeck.com`）请求脱敏案源摘要，并在已连接 AI WorkDeck 账户后向官网请求短期、仅限本插件使用的签名身份与通行证状态断言（不向外发请求传递你的账户 `awdk_` 主密钥，也不读取或上传本机工作区文件）。订阅通行证后，仅当你填写执业资料并提交提案报价时，所填律师执业资料、报价区间与提案说明才发往案源平台展示给对应客户；仅当客户选定你承接该案时，案件联系信息与当前工作区操作所需的审阅版本才在双方之间交换与保存。

## 二之二、你主动触发的云端中转

下列各项都是你主动使用某项功能时才发生的，内容会经过我们的服务器，或存放在我们的服务器上。表内「留存与删除」一栏以后端代码为准，代码读不出的部分写明「以服务端配置为准」。

| 功能 | 内容 | 去向 | 留存与删除 | 扣费 | 如何关闭 |
|---|---|---|---|---|---|
| 插件「文档镜像归档」 | Office/WPS 插件里当前文档的原始文件字节（另有对话记录镜像） | 插件云后端（addin.aiworkdeck.com / addin.workdeck.ai）的中转区，经 `/api/mobile/media`（类型 document）；桌面端取件后落到项目的「插件文档」目录 | 桌面端取件并确认（ACK）后立即删除云端文件，未取件的 30 天后由定时清理兜底删除；对话镜像同为 30 天；云端只留投递记录行，不含文件内容；与手机影像共用每用户 3GB 配额 | 不扣 Credits | 仅在插件已绑定桌面项目时才会上传；不绑定项目即不上传 |
| 问题反馈（「报告问题」） | 你填写的文字、语音录音及其转写、截图等附件（每条最多 4 个、单个 5MB）、所在页面、应用版本与平台、诊断上下文（运行环境、最近的前端报错、后端日志末尾），以及一个随机安装标识 | 先存本机；再上传到**你当前所选站点**的插件云后端收件箱：国内站 addin.aiworkdeck.com（北京），国际站 addin.workdeck.ai（新加坡）。维护者与自动分诊会阅读它，自动分诊会把反馈内容发给 AI 模型以判断如何处理；不用于训练模型 | 本机那份一直保留，你在自己的后台可以看到；云端没有自动过期，可联系我们删除 | 不扣 Credits | 只在你提交反馈时发生；不提交即不上传。部署方可设 `FEEDBACK_UPLOAD_ENABLED=false` 让反馈只留在本机 |
| 跨设备文件传输 | 你选定的文件（单个上限 200MB） | 经 AI WorkDeck 的服务器在你的两台设备之间中转 | 对方设备确认收取后立即删除；推送方向最长保留 30 天、拉取方向最长 7 天，逾期由每小时的定时清理删除并退还 Credits；与手机影像共用 3GB 配额。在电脑上删除项目后，联网时结束该项目还没完成的传输并退款，清空传输记录里的文件名和文件清单，只留编号、时间、大小和费用 | 按文件大小扣 Credits，失败、取消、逾期会退款 | 不使用该功能即不发生 |
| 手机端影像中转 | 手机拍摄的照片、视频、录音与项目目录清单 | 手机端到我们的中转区，再由桌面端取件 | 桌面端取件并确认后立即删除文件，30 天 TTL 兜底；每用户 3GB | 以服务端配置为准 | 手机端不使用该功能，或桌面端不登录手机同步 |
| 案件库协作 | 你选择上云或共享的项目及其完整版本历史（Git 仓库）；放进案件库的案卷的尽调清单（清单、条目、留言）；客户经访问码在客户门户（case.aiworkdeck.com/client/）上传的尽调材料，以及客户在门户里发送的项目沟通消息与文件 | case.aiworkdeck.com，或你自建的团队服务器 | 存放在该服务器上，具体保留期与备份以服务端配置为准；自建服务器由你自己掌控。客户上传的尽调材料存放在案件库服务器上，撤销客户访问码不删除已上传的材料；访问码 30 天有效，客户门户不做埋点 | 以服务端配置为准 | 不上云、不共享项目，或改连自建服务器；不给客户签发访问码即没有客户上传；桌面端的本地版本记录不出本机 |
| 律所云端功能开关（律所管理插件「律所云端」） | 本所对各项律所云端功能（客户与主体、计时工时、投标材料等）的开启状态、最后修改人与修改时间；查看与修改开关时还会发出你的官方账户凭据，由协作服务向账户名录核实你所在律所及是否律所管理员 | case.aiworkdeck.com，或你自建的团队服务器 | 每个律所一条记录，存放在该服务器上，以服务端配置为准；各项功能自身上传的内容另见该功能的说明 | 不扣 Credits | 不打开「律所云端」页即不发生；各项功能默认关闭，只有律所管理员能开启，关闭时可选择同时删除该项云端数据 |
| 律所云端「计时工时汇总」（律所管理插件「计时收费」与设置 › 工作记录 › 计费工时） | 合伙人发布的事项名称与委托人名称；律师提交的工时：工作日期、时长（分钟）、工作内容描述、是否收费、所选事项，以及账户名录中的律师显示名；合伙人回写的审核结论：状态、核定时长、修改后的描述、是否收费、审核人姓名、理由与时间、账单编号。不含费率、金额、账单明细、发票与回款 | case.aiworkdeck.com，或你自建的团队服务器 | 存放在该服务器上，以服务端配置为准；律所管理员关闭该功能时可选择一并删除本所全部云端工时与事项。律师只能看到自己提交的工时及结论，只有发布该事项的律所管理员能取回与回写 | 不扣 Credits | 该功能默认关闭，由律所管理员在「律所云端」页开启；律师不选「律所云端」事项即不提交；本机工时、费率、账单、发票与回款始终只在本机台账 |
| 投标与提案：共享业绩与简历（投标与提案插件） | 你在某条业绩或律师简历上选择「团队」或「全所」后上传的内容：项目名称、对外称谓、领域、年份、角色、脱敏后的简介、服务内容、亮点、结果、承办律师姓名、标签；只有你勾选时才上传真实客户名；你的姓名与当时所选团队。同事把它用进投标材料时，记录使用人姓名、所填材料名称与时间 | case.aiworkdeck.com，或你自建的团队服务器 | 只有同一律所、且分享范围内（所选团队的成员或全所）的同事能检索到，团队成员资格每次检索时向账户名录核实；你随时可改回「仅自己」撤回，撤回即清空云端内容，同事此后不能再用，已生成的文件不受影响；使用记录保留到律所管理员关闭该功能并选择删除为止 | 不扣 Credits | 律所默认关闭；条目默认「仅自己」，不分享即不上传 |
| 团队/律所知识库（Team Vault）同步 | 成员放入团队知识库的 Markdown 笔记、附件及文件/文件夹名称；每个版本的作者账号 ID 与时间；文件夹锁定状态。团队记忆即知识库里的「AI Memory/」文件夹 | 桌面端用已连接的官方账户凭据，直接与账户所在站点的官网服务器同步（`/api/account/vault/*`，与团队记忆同一服务器，不新增出站地址）；只同步团队知识库，个人知识库只留在本机；以 `.` 开头的文件夹（如 `.obsidian/`、`.trash/`）不同步 | 团队或律所存续期间保存在官网服务器上，与账户、团队数据同处；每次修改都留版本以便回退，删除只留删除记录、内容仍保留以便恢复；整库删除请联系我们。退出登录或暂停同步时本机文件原样保留。为合并修改而在本机数据目录（`~/.aiworkdeck/vault-sync/`）保留的已同步笔记副本，在退出登录或换账户时删除。只有成员使用会读取知识库的 AI 功能时（例如把「AI Memory/」作为团队记忆放进 AI 对话上下文；AI 对话时在本机检索知识库，把与问题相关的几段笔记摘录、或 AI 按需读取的笔记随这一轮对话发送；个人知识库同样适用），内容才会发给当次对话所用的 AI 模型；设为「只用本机 AI」的知识库文件夹（含子文件夹），程序不会把其中笔记的内容、名称和摘要交给云端 AI 模型，只有所用模型经检查在这台电脑上运行时，才把相关摘录交给它。这项设置只管 AI，不影响团队同步；设置前已经发送的内容、你自己粘贴进对话的文字、移出文件夹的笔记、已发布的客户问答助手，以及同事仍在使用的旧版本软件不受它约束；本机上另行安装的程序若把请求转发到外网，我们无法识别。设置名单（文件夹名称）保存在知识库里，随团队同步；我们不用它训练模型 | 不扣 Credits；占用团队知识库容量（默认 5GB，含历史版本） | 在知识库里暂停同步；不加入团队即不同步 |

文件云端备份默认关闭，只有有效订阅用户明确同意后才启用。桌面端会定期将支持手机预览的项目文件，以及版本记录中的大文件和音视频历史副本上传至账户所在区域的私有云存储。大文件按块传输，云端保留不可变副本以支持历史恢复，不会用最新文件覆盖旧版本；小文档继续保存在本地版本库。手机可在桌面离线时调取已完成备份且支持预览的文件，历史对象备份不扩大手机预览格式。全部备份共用账户存储配额，断网或空间不足时保留本地文件和版本、等待同步；本地保存不以云端上传成功为条件。取消同意后立即停止新增备份上传和备份读取，后台删除自动备份副本（包括大文件历史），清理失败会重试，本地文件和版本不受影响。电脑把文件的删除同步到云端后，云端副本最多再保留 30 天，供误删时恢复。这期间手机上看不到它，也不计入你已用的云端空间；到期后开始清除，没清成会继续重试。关闭备份、删除整个项目或注销账户时不保留。关闭某个项目的版本记录并删除历史、或删除项目时，该项目的历史副本会从云端备份中一并删除（离线时在下次联网后执行）；服务器加密灾备备份中的副本在 28 天内过期清除。订阅失效时停止备份上传和读取，不自动续订。你主动交稿到团队案件库的大文件副本按项目成员权限访问，并按案件库保留规则管理，不随个人备份开关删除。

**手机日程与个人助理（可选云端权益）。** 需要有效云端订阅并分别明确开启。手机日程会将当前账户桌面项目的事项标题、日期与时区、提醒时间、完成状态及关联文件标识同步到该账户区域的云端；桌面仍是事项的权威来源。关闭同步删除云端日程快照；订阅失效停止同步与读取。手机可以根据最近成功同步的日程安排本地系统通知，离线时不能得知后续修改。配置并启用 Apple 远程通知后，设备推送令牌发送至我们的云端，日程提醒通过 Apple APNs 投递；推送正文仅含通用提醒与事项标识，不含案件或文件正文。退出登录会清除本机提醒并尝试解绑该安装的令牌，离线时可能无法立即完成解绑；关闭日程同步停止云端推送；通知受用户系统权限及平台投递条件影响。

个人助理另需文件云备份同意及云端 AI 处理同意。云端从已授权备份的文件提取必要文字，结合项目档案和待办调用现有 AI 服务商生成摘要；提问时按当前账户可读范围检索摘要，并按需读取来源或调用已支持的企查查、北大法宝查询。AI 与外部查询按现有账户额度计费，不因开通自动增加价格或订购服务。账户私有的项目摘要、摘要更新时间、来源标识和个人助理对话保存在云端，直至关闭个人助理或注销账户时删除；在电脑上删除项目后，联网时一并删除该项目的摘要、日程事项和手机采集资料的整理结果（名称与标签）；原文件备份继续依其独立开关和保留规则管理。模型处理可能受文件格式、摘要长度及同步时效限制，界面显示来源及时间；未读取的材料不能视为已经核实。

个人助理输入和最终回答会先在现有云后端进行本地规则安全检查，不向另一家审核服务商额外发送正文。检查记录只包含账户、时间、会话与请求编号、输入或输出阶段、内容 SHA-256、风险类别、规则版本、处置结果，以及服务器观察到的来源 IP/端口和客户端 User-Agent，不在该日志中保存完整正文。明确命中的内容会被拦截；需人工判断的内容会生成与账户关联的复核记录，由管理员核验后处理并发布答复。此类安全审计记录保留 180 天并由每日任务清理；注销账户不提前删除仍需依法留存的安全审计记录。人工复核不能证明所有风险均可被识别。

**手机查看与处理交办回报（实时转发，不落库）。** 你在手机端查看待处理交办或点击接受、忽略时，请求经既有的插件云后端（addin.aiworkdeck.com / addin.workdeck.ai）向你当前在线的桌面端实时转发；桌面端返回回报摘要（标题、做了什么、需要你决定什么、助理说明、草稿文件名、费用与时间）并本地执行你的决定，云端仅在内存中中转，不写入数据库、不存磁盘、不记正文日志；桌面端离线时仅提示未在线。

**手机与助理对话、查看交办（实时转发，不落库）。** 你在手机端查看助理列表与交办状态，或与某个助理对话时，你发的话、助理的回答，以及助理与交办的名称、内容、所属案件名称、进展、花费和正在处理的文件名，经我们的云端在你的手机与你当前在线的电脑之间实时转发；对话由电脑处理并保存在电脑本机，云端只在内存中中转，不写入数据库、不存磁盘、不记录内容；电脑不在线时手机上只提示未在线。

**远程打开自己的电脑（实时转发，不落库）。** 你打开远程访问并在电脑上允许某个浏览器或手机后，你查看的项目名称、AI 对话，以及你发送的消息，会经我们的云端在该设备与你当前在线的电脑之间实时转发。对话由电脑处理并保存在电脑本机。转发时内容会以明文短暂经过云端内存；云端不写入数据库、不存磁盘、不记录内容。你可以随时在电脑上撤销设备或关闭远程访问。

助理的设定与记忆只保存在你的电脑上；与该助理对话或它执行交办时，会作为上下文发给你选用的 AI 模型。

AI 在案件里记住的习惯和事项，存在你的电脑上；项目在团队服务器上的，存在那台服务器上。对话时会发给你选用的 AI 模型。你让 AI 记住的个人习惯里如果写有该案件的名称或编号，会存进该案件的记忆，不进你的个人记忆，项目里除客户外的其他成员都能看到。其中多数可以在该案件的记忆页查看、修改和删除；少数没有对应的页面：旧版本从对话中自动整理的当事人、日期和法条引用，以及 AI 直接填写的项目名称、类型、相关公司、交易结构和金额。

以上除案件库、明确开启的文件云端备份、手机日程和个人助理外，中转区里的文件都是「送达即删」：云端只做暂存，不做长期归档。

**律所云端：客户管理（可选，默认关闭）。** 只有律所管理员在律所管理插件的「律所云端」设置中开启后才可用；未开启时，客户档案只保存在各自桌面端的本机台账。开启后，律师可主动把本人维护的客户档案上传到律所云端（插件云后端，按律所隔离；按账户名录核验同所成员身份），或直接在云端新建、修改。上传与保存的内容为：客户名称、统一社会信用代码、主体类型、所属行业、地址、备注、联系人（姓名、职务、电话、邮箱）、客户维护人与主办合伙人，以及客户与股东、实际控制人、供应商、配偶等主体之间的关系与持股比例。收案、收费、开票回款、往来记录和工作记录不会上传。同所可见范围：律所管理员、客户维护人和主办合伙人可看完整档案并修改；其他律师只看到客户名称、编号、维护人和主办合伙人。提交律所云端利冲协作时，会一并检索全所客户与关联主体；命中的关系链只写进被征询律师本人的摘要，其他律师承办案件的名称仍只给相关律师本人。管理员关闭开关后，云端客户读写与利冲检索随即停止。删除在应用内完成：管理员关闭开关时可勾选「同时删除云端客户数据」，也可随时单独删除本所在云端的全部客户数据；律师可从云端撤回自己维护的客户。删除即从云端数据库移除，不可恢复，不影响各律师本机的档案；未删除的档案在开关关闭期间保留在云端，但不再被读取或检索。

**独立 MCP 连接（可选）。** 在“设置 → MCP 连接”中添加并启用远程服务后，AI 任务可将工具所需的查询词和参数发送至你配置的服务地址，返回结果可进入当前 AI 任务上下文。桌面端由本机后端直接连接服务；数据的处理与留存同时适用该供应商的规则。测试连接只进行协议初始化和工具发现，不执行业务查询。个人访问凭据按当前用户和连接账户隔离并加密保存，不回显，也不提供给模型。

**代理网络下的域名解析。** 连接插件服务或 MCP 时，如果系统 DNS 返回代理软件使用的 `198.18.0.0/15` 虚拟地址，宿主会通过阿里云公共 DNS 的加密 HTTPS 接口（`dns.alidns.com`）查询该服务域名的真实地址。查询只发送域名和记录类型，不发送插件令牌、服务请求路径、文档、对话或业务参数；解析服务仍可获知请求来源 IP，其处理适用阿里云的规则。宿主核验返回地址为公网地址后才连接，失败时停止请求并提示检查代理解析设置，不修改系统或代理配置。普通 DNS 解析不触发此备用查询。

**登录时的人机验证。** 为防止有人用程序批量发送验证码、冒用或撞库，登录窗口会加载第三方人机验证组件。它只在你打开登录窗口时才加载，平时不加载、不在后台运行：国内站从阿里云加载验证码脚本（`o.alicdn.com`），由阿里云验证码服务判断是否为真人；国际站通过 AI WorkDeck 官网的验证页加载 Cloudflare Turnstile（`challenges.cloudflare.com`）。验证组件可获知你的 IP 地址、浏览器与设备的基本信息以及你在验证框里的操作，用来判断是否为自动程序；我们不会把你的文档、对话、项目内容或口令发给它。验证结果交给我们的官网，由官网向该服务核对通过后才发送验证码或完成登录。上述服务对这些信息的处理适用各自的政策：[阿里云隐私权政策](https://terms.aliyun.com/legal-agreement/terms/suit_bu1_ali_cloud/suit_bu1_ali_cloud201902141711_54837.html)、[Cloudflare 隐私政策](https://www.cloudflare.com/privacypolicy/)。

**高级 MCP 配置。** 导入配置 JSON 只在当前应用后端解析并保存，不上传到广场，不自动运行。请求头值、环境变量及访问令牌加密保存；命令、参数和工作目录属于可查看的运行配置，请将密钥放入专用凭据或环境变量字段。stdio 本地程序仅在桌面端经你确认测试、启用后供 AI 调用，以当前系统用户权限运行，可能读写本机文件或连接其自己的网络服务；npx、uvx 等启动器也可能下载程序依赖。宿主只向程序继承基本运行环境和你填写的变量，并在调用结束、取消或超时后清理进程。OAuth 授权在供应商页面进行，应用向其发现、注册、令牌与撤销端点发送授权流程所需信息；授权令牌按用户、账户及连接隔离加密保存。断开会立即删除本地授权并尽力通知供应商撤销；供应商不可达时仍可在其账户页面撤销，已发送的数据不会因此撤回。


企查查、北大法宝可继续使用官方内置通道，也可启用个人 MCP 配置。自配启用后优先使用个人通道，不经过平台代采计费网关，不扣除对应数据工具的平台积分；供应商费用和 AI 模型用量分别按原规则计算。自配失败不会自动回落到收费的官方通道；界面中的恢复官方操作会重新启用平台通道。元典、Tavily、GitHub 及其他自定义 MCP 连接使用用户配置的服务，市场目录本身不会自动连接这些供应商。停用或删除连接会阻止后续调用，但不能撤回已经发送至供应商的数据。

## 三、会留下的记录：账务流水

平台代采按 Credits 计费，每次调用会在你的账户下留一条账务流水，用于对账与用量展示：

- 记录服务名、操作类型、计量数量（分钟 / 页 / 次 / 千字符）、扣费金额、时间戳、幂等键；
- **不含**请求内容、结果内容与文件名。

这些是财务记录，与账户共存续，在「系统管理 → 账户与用量」可自行查看。

## 三之二、会留下的记录：律所审计日志（律所账户）

你的账户属于某家律所（官网账户名录里有律所归属）时，官方协作服务（或你所在律所的团队服务器）会为该律所记一份审计日志，供律所管理员核查：

- 记录：登录与口令错误（含官网口令登录失败）、设备连接与撤销、账户 Key 签发与吊销、入所退所与律所角色变更（官网上发生的这些由官网经内部口转给案件库）、访问本所受限资源被拒（同人同资源 10 分钟一条）、项目放入案件库与首次取到设备、项目成员增减、删除项目（只记编号，不记项目名）、客户访问码签发与客户门户登录、项目沟通邀请（含「可看此前消息」选择）与移出、经服务器的文件下载、律所云端开关与利冲委员指派；每条带时间、操作人、对象（如文件名、项目名、设备名）、来源 IP 与客户端标识；
- **不含**文档内容、文件内容、对话或提示词、口令、验证码、访问码与令牌；
- 只有本所律所管理员能在「设置 → 审计日志」查看与导出；记录只增不改、按律所做哈希链防篡改，默认保留 3 年后自动清除。没有律所归属的个人账户、桌面单机不记。

## 三之三、会留下的记录：AI 境外处理的同意（国内站账户）

你在桌面端同意或撤回同意「AI 内容可能涉及境外处理」时，桌面端会把这次回答发给国内站官网（www.aiworkdeck.com），作为你是否同意过的证明；断网时先存在本机，连上后补发，升级前已在本机同意过的补发一次并注明是补记。只记账户编号、同意或撤回、回答的时间、收到的时间、告知版本、来自桌面端、是否补发，以及一个只用来避免重复的随机编号，不含电脑名称、IP 地址、邮箱和你的任何文件或对话。这次发送和其他访问一样，会在官网访问日志中留下 IP 地址和时间，按访问日志的保存期限处理。记录在账户存续期间保留，注销后再保留 3 年，之后删除；遇到投诉、监管问询或争议时，留到处理完。

## 三之四、会留下的记录：不加 AI 可见标识的申请（国内站账户）

国内版桌面端把 AI 的回答复制出去或导出为 Word 时，默认在开头加「AI生成内容」；AI 在项目里新建的 Word、PPT、Excel 文件也默认带这个标识。你申请不加，或之后撤回申请时，桌面端会把这次申请或撤回发给国内站官网（www.aiworkdeck.com）；断网时先存在本机，连上后补发。只记账户编号、申请或撤回、发生的时间、收到的时间、当时的条款版本，以及一个只用来避免重复的随机编号，不含你复制、导出或让 AI 新建了什么、是在什么时候，也不含文件名和对话；复制、导出和新建文件的时间只记在你的电脑上。桌面端还会定时向官网查询现行的条款版本，查询不带账户信息。这些发送和查询和其他访问一样，会在官网访问日志中留下 IP 地址和时间，按访问日志的保存期限处理。申请有效期间一直保留，撤回或账户注销后再保留 184 天，之后删除；遇到投诉、监管问询或争议时，留到处理完。

## 四、怎么让它不经过我们

「系统管理 → 平台服务」里每一项都可以改档，改完立即生效：

- **自备 Key**：填入你自己的供应商 Key，桌面端直连该供应商，不经过我们的服务器；
- **本地档**：在本机完成，不出本机（录音转写的本机引擎在后续版本随包发出）；
- **停用**：不使用该项能力，其余功能不受影响。

升级到平台代采档框架的存量安装，凡是已经填过自备 Key 的服务都会保持「自备 Key」，不会被切走。团队自建服务器部署与 Office 插件恒为自备 Key，平台代采档不对它们开放。

## 四之二、应用更新检查

桌面应用在选定站点后，会定期下载一份签名的更新清单，有新版本时再下载对应的更新包或安装包，下载内容一律用应用内置的公钥验签、按清单校验哈希后才使用。请求只取文件，不上传文档、项目或账户信息；对方服务器会看到你的 IP 地址和请求时间。用到的地址：

- 官网更新源 `www.aiworkdeck.com`（`/update/desktop/` 路径）；
- GitHub Release 下载 `github.com`（GitHub 会跳转到其文件存储域名提供下载）。

中国站先连官网更新源，取不到再连 GitHub；国际站先连 GitHub，**连不上 GitHub 时（例如在中国大陆网络下）回落到官网更新源**，两处是同一份签名文件。洁净版只连安装包里标记的自有更新源；隔离实例（设了 `AWD_HOME` 等）不检查更新。

## 四之三、CourtListener 连接器（可选，默认关闭）

CourtListener 连接器用于核验美国判例引文、检索判例及查看判例正文，**默认关闭**；未开启或未配置个人 API Token 时，应用不暴露相关工具，也不向 CourtListener 发起任何网络请求。

你主动开启并填写自己在 Free Law Project / CourtListener 申请的 API Token 后，本机（或当前运行后端）会使用该 Token 直接连接 `https://www.courtlistener.com`，仅发送当次操作所需的引文文本、检索关键词或判例/簇编号（不经 AI WorkDeck 计费网关，不扣平台 Credits）。无关案卷文件、本机知识库笔记及 AI WorkDeck 账户凭据不会被发送。你的 API Token 按账户与工作区加密保存在本地凭据库中，不回显、不提供给模型。

CourtListener（Free Law Project）在收到请求时会获知来源 IP 地址、请求时间、客户端标识（`User-Agent`）、你的 API Token 及本次查询参数，适用 Free Law Project 的服务条款与隐私政策。在设置中关闭连接器或清除 Token 后立即停止后续请求，已发出的查询无法撤回。

## 四之四、源码本地一键演示预构建包与浏览器编辑器下载（quickstart）

仅当你从源码包或源码仓手动运行本地开发演示脚本 `./scripts/quickstart.sh` 时，脚本会默认执行以下两类只读公开构件下载；桌面安装包、Office/WPS 插件与常规生产服务端均不发起这些请求：

1. **预构建后端 JAR**：当源码包附带与当前源码提交号一致的 `scripts/quickstart/prebuilt-backend.manifest.json` 时，默认通过 HTTPS 从阿里云北京公开只读对象存储桶 `awd-gf-demo-image.oss-cn-beijing.aliyuncs.com`（`/demo/quickstart/sha-<提交号>/` 路径）下载对应平台的预构建后端 JAR 包，以跳过本地 Maven 编译。脚本不信任同桶 `.sha256` 文件，所有下载字节在运行前均按源码包内清单核对提交号、字节数与 SHA256，校验失败或下载失败时立即删除临时文件并退回本地 Maven 构建，绝不启动未通过校验的 JAR。设置 `AWD_NO_PREBUILT=1` 可完全关闭此下载并始终在本地构建。
2. **浏览器文档编辑器引擎与字体（LOWA）**：默认构建前端编辑器包装页并由 `demo/tools/fetch-lowa.mjs` 通过 HTTPS 下载固定版本的 LibreOffice WASM 引擎与开源字体：
   - 引擎：先从官网 `www.aiworkdeck.com`（`/lowa-engine/<引擎版本>/`）下载，下载失败或校验不通过时改从国际镜像 `www.workdeck.ai`（`/lowa-engine/<引擎版本>/`）下载；
   - 字体：直接从上游开源字体源 `cdn.jsdelivr.net`、`github.com`（会跳转到 `release-assets.githubusercontent.com`）与 `raw.githubusercontent.com` 下载。
   你自行设置 `LOWA_BASE_URL`、`LOWA_ENGINE_COPY` 或 `LOWA_FONT_BASE` 时，会先访问你指定的地址。
   所有引擎与字体文件仅按仓库内固定清单（`demo/lowa-engine.sha256.json` 与 `desktop/scripts/fetch-lowa-assets.js` 的 `FONT_PINS`/`METRIC_FONT_PINS`）逐字节校验 SHA256，绝不信任下载源提供的 `.sha256` 文件；下载失败、构建失败或校验不通过时立即删除未校验文件，演示仍以只读预览模式启动且绝不加载未通过校验的引擎。设置 `AWD_NO_EDITOR=1` 可关闭此下载并跳过编辑器安装。

上述请求仅读取公开构建与开源字体文件，不上传你的文档、项目、账户凭据或任何用户数据；对应存储或托管服务会依各自隐私政策获知你的来源 IP 地址、请求时间与客户端标识（`User-Agent`）。

---

# 第二部分：使用统计

## 五、使用统计永远不会采集的数据

以下数据不会进入使用统计通道，任何情况下都不会被上报：

- 文档与合同的内容、任何形式的正文片段
- AI 对话的消息文本（你输入的和 AI 回复的）
- 文件名、文件路径、项目名称、客户与当事人名称
- 会话摘要、提取的实体、法律条文引用等一切派生自内容的信息
- 账户凭据、授权密钥

这不是策略承诺，而是代码结构：采集层实现了字段白名单（`TelemetryAttrWhitelist`），只放行动作枚举名与数值，白名单外的字段在源头即被丢弃，并有自动化测试锁定该行为。

本节说的是使用统计这一条通道。你主动调用的平台服务会把该次调用必需的内容发给供应商，口径见第一部分。

## 六、默认分享的数据（可一键关闭）

「分享匿名使用统计」默认开启。开启时，应用每天向 aiworkdeck.com 上报**一条**聚合记录：

- 随机安装标识（首次启动生成的 UUID，与设备、账户、个人身份无关）
- 应用版本与操作系统平台（如 darwin-arm64）
- 各功能的当日使用次数（AI 对话轮次、工具调用数、编辑动作数、文件变更数等纯计数）
- 模型与供应商的使用分布、skill 使用分布（均为枚举名计数）
- 法律事项类型分布（如「合同审查起草：3 次」——仅类型枚举，见下节）
- token 用量合计

## 七、法律事项类型是怎么得出的

为了发布行业层面的趋势报告（例如「本月合同审查类事务占比上升」），应用会给每个 AI 会话打一个粗粒度的类型标签（11 类枚举：公司治理、资本市场证券、并购交易、争议解决、合同审查起草、合规监管、知识产权、劳动人事、破产重整、其他法律事务、非法律事务）：

- 命中 skill 时直接取 skill 声明的类别，不读取任何内容；
- 未命中 skill 的会话不打标签，**不会为此调用 AI 模型**，也不产生额外费用。

## 八、可选的明细分享（默认关闭）

「分享脱敏使用明细」默认关闭。开启后会在计数之外上报脱敏后的操作明细（动作枚举名、耗时、成败、时间戳），会话关联使用单向哈希键，无法反推。该开关面向愿意帮助定位体验问题的用户，不开启不影响任何功能。

## 九、本地记录

无论开关状态如何，应用都会在本机记录使用明细（同样只有枚举与数值，明细 90 天滚动清理），用于「设置 - 数据统计」里你自己可见的使用统计。关闭分享开关只停止上传，不影响本地统计。

## 十、如何关闭

设置（左栏齿轮）- 数据统计 - 关闭「分享匿名使用统计」。关闭立即生效，此后使用统计零外发请求。

## 十一、团队使用统计（可选，默认关闭）

律所可以在应用内组建团队，让管理者看到全所的使用情况。这是**另一条通道**，与上面第五至第十节说的匿名使用统计完全分离：不同的开关、不同的接口、不同的存储，两者之间没有任何关联。上面那条通道的随机安装标识仍然与账户无关，这一节不改变它。

**默认关闭。** 每台机器要由使用者本人在「设置 - 团队 - 向团队共享我的使用统计」里显式打开，管理者无法代为打开。关闭状态下这条通道零外发请求。

**还须由律所或团队管理者开启工作量看板。** 已加入律所的团队由律所总部的负责人或管理员开启；未加入律所的团队由本团队的负责人或管理员开启。管理者开启看板与使用者本人开启共享，两项同意都具备后才上传，且**只上传两项同意均生效之后产生的新记录**（同意当天只统计同意时刻之后的工作，按时刻分不开则从次日起算）；关闭或撤回期间的记录，日后重新打开也不会补传。官网无法连接或未提供同意状态时不上传；管理者关闭看板后，成员停止后续上传，团队看板不再展示已上报的统计（已存数据不删除，重新打开后恢复可见）。

团队归属变化时：更换团队、更换账户，或团队并入/更换律所后，本机共享开关会自动关闭并重置项目名决定，须重新同意后才恢复上传；新团队或新律所的汇总仅统计加入或并入之后的记录，旧律所期间的记录不对新律所展示。

两项都打开后，应用每天上传**一条**经本机汇总的记录，内容全部是计数、日期、不可逆编号与与匿名通道隔离的本机设备标识（用于在两台电脑使用同一账户时分开存储再相加）：

- 当日投入时长（分钟；跨零点工作段归属开始日期，多项目并行按项目分别累计，单日上限 16 小时）、应用打开次数
- AI 对话轮次、工具调用数、AI 编辑动作数、人工编辑动作数、新建项目数
- 上报时刻本人名下项目的未分派待办数（仅计数，不含事项标题）
- token 用量合计（按结算口径分两类）
- 按项目分的投入时长与 AI 使用量，项目以**不可逆的匿名编号**出现（或在你同意后附带项目名）

与匿名通道不同，这条记录带你的账户身份（用账户密钥鉴权），因为它的用途就是让团队管理者看到「谁用了多少」。

**项目名默认随团队统计上传，但第一次上传之前会先问你一次。** 项目名真正要出本机的那一刻，应用会把将要上传的项目名原样列出来，说明它们会出现在团队看板的哪里、谁看得到，由你当场选择「同意上传」或「只传匿名编号」；没有做出选择之前，这段统计留在本机不上传。选「只传匿名编号」之后项目名一律不出本机，统计其余部分照常上报，这个选择存在你自己的机器上，随时可以在同一处改回来。

另外，团队管理者可以在「团队设置」里关闭「共享项目名」；关闭后全体成员的上报只带匿名编号，团队面板只显示匿名编号（管理者仍可以给编号起一个团队内部叫法，这个叫法存在服务器上，与你机器上的真实项目名无关）——这是整个团队的设置，会影响全体成员。

**仍然不会上传的**：文档内容、文件片段、AI 对话文本、文件名与路径、工作段标题、客户与当事人名称（除你同意上传的项目名里自带的以外）。第五节的清单在这条通道上同样成立。

**如何关闭与留存说明**：设置 - 团队 - 关闭「向团队共享我的使用统计」（断网时亦可随时关闭），或退出/切换团队。关闭立即停止后续上传（含正在进行的多日上报），**已上传的历史统计不会删除**——在看板保持开启期间，原团队/原律所的管理者仍可看到你此前已上传的记录；若管理者关闭看板，已上传数据会隐藏但仍不删除；若你注销账户，已上传记录会改挂到不具名占位标识，团队只保留不具名合计。

## 十二、联系

对本说明的任何疑问：hi@aiworkdeck.com

---

# AI WorkDeck Privacy Note

Last updated: 2027-01-01

## Part 1 — Platform services

**AI model request paths.** Local Ollama processes content on the device. With your own key, the desktop connects to the configured model provider. On the China site's platform channel, text, relevant file excerpts, images and necessary conversation context pass through AI WorkDeck's China server to Alibaba Cloud Bailian's Beijing endpoint. The gateway records account, model, usage and settlement metadata; it does not write forwarded content to its billing logs or ledger. Each request of a conversation turn also carries a per-turn billing tag (a hash computed on the device from a local random secret and the conversation and turn identifiers; it contains no content and cannot be reversed to the conversation). The gateway stores it on that request's settlement record, and the desktop then asks the site, with the same account credential, for the exact amount charged for that turn so it can show it under the reply. On the international platform channel, our server issues a restricted runtime credential and settles usage; the desktop connects to OpenRouter, which routes requests to the selected inference provider. After each platform call, the desktop sends our site, with the account credential, the generation id that OpenRouter returned and a billing tag (computed or randomly generated on the device; it contains no content). Our site uses the id to look up the cost of that call at OpenRouter and settle it, and the desktop then asks our site for the amount charged, to show it under the reply and in Recent Usage. The ids contain no content; calls made with your own key are not sent. Requests to a Claude model also carry a randomly generated conversation number, which keeps one conversation with the same inference provider so that repeated content is billed at the lower cached price; it is not derived from your account, project or content, and it is kept only in the memory of the running program. On the international platform channel the program also reads the list of models the platform offers from our site; that request carries no account information and no content. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours. When you use the international server through the Word add-in, the mobile app, a chat app or an assistant a lawyer has set up for clients, that server looks up the country or region in the same way in a database on its own disk and keeps the code, with your account number and the time, in memory for up to 6 hours, so that requests you do not make directly, such as replies to chat messages, follow it too; when that server asks our own website server for anything about your AI key, it adds this code, and the website does not store it; your IP address is not stored, and nothing of this is written to a database or log.

Using Bailian's Beijing endpoint does not guarantee that inference stays within mainland China. Processing location depends on the selected model and the provider's deployment scope; some models may process data abroad. Provider terms and privacy policies apply, and the gateway's content-handling policy is not a promise of zero retention by third parties. See [Bailian Beijing access and deployment scope](https://help.aliyun.com/zh/model-studio/beijing-access-information).

Explicitly enabled cloud backups, shared projects and cross-device transfers follow the storage and relay rules below. Office/WPS add-ins, shared-case processing, conversation assistants and the mobile personal assistant already process authorized materials in their cloud backends; their platform model requests likewise use Bailian or OpenRouter according to the site. Consider the actual channel where confidentiality obligations apply; you can change models or stop using cloud models.

**Next-message suggestions (desktop, optional).** On by default. Only after the visible conversation finishes normally, while its input is empty, your selected model proposes one next message, adding a small amount of model usage. A request uses bounded text from up to six existing local messages (at most 2,000 characters each, excluding tool-process markup and reasoning), without separately reading attachments or documents, and waits at most 15 seconds. Local models never fall back to cloud providers. Nothing executes automatically: click a suggestion to edit it, or press Tab in the empty input to send it. The “Next message” switch is stored per user and server on this device. Turning it off stops new requests; an already submitted model request may still finish.

Suggestions and acceptance, editing or dismissal feedback are stored only on this device for 30 days and cleared when the conversation is deleted or rolled back. Acceptance or editing must reference a user message durably received by the backend; failed sends are not counted as acceptance. Up to three recent feedback examples from the same conversation, including the proposal and the first 500 characters of the message actually sent, accompany later suggestion requests to your current model. They do not automatically train a model, enter anonymous usage statistics, or get separately reported to AI WorkDeck. Suggestion requests follow the same provider data flow as the original conversation.

**Document autocomplete (desktop, optional).** When enabled, a pause in typing may send bounded document context and references you explicitly selected to the default model in Settings (DeepSeek V4 Flash on the international platform unless you chose another) for a short suggestion; it does not scan the project. Two review models (Qwen3.8 Max and Qwen3.8 Flash on the China platform; Kimi K3 and Grok 4.3 on the international platform; Kimi K3 and Qwen3.8 Max with your own OpenRouter key) then independently receive the same candidate, text around the cursor and only the evidence cited by that candidate, without separately reading attachments. All three calls use the current site’s platform credits or your own key and share a 30-second deadline. The local-model channel does not switch to cloud providers. This suggestion service does not log or store document/candidate text in its database or use it for automatic training. Review is not a correctness guarantee: nothing is inserted until you accept, after another document-version and cursor check. Turn autocomplete off or back on in autocomplete settings or the AI review panel. Disabling cancels pending work, but usage already incurred may still be billed. Manual local vocabulary remains available.

**Decision assistance (experimental, optional).** An on/off control below the chat input is off by default. Its preference is stored separately for each signed-in user and server on this device. This feature applies only to OpenRouter; the Bailian platform channel does not call Jev. When enabled, your current input and the available tool categories and names are sent to **TypeSafe Jev** through your current OpenRouter channel, solely to preselect tool categories. It tries to reduce tool-description tokens and total cost without changing your chosen main model. The Jev call itself adds a small charge, billed through your platform credits or your own key, and replies may be slightly slower. Each decision waits at most 2.5 seconds; low confidence, timeouts or unavailability keep the original workflow. Faster or cheaper replies are not guaranteed.

This decision **does not separately include attachments, chat history or document bodies**. Material you paste or write directly into the current input is still included. This auxiliary service does not log Jev question text or response bodies; usage is recorded through the existing model-billing process. Local models make no Jev requests, send it no content and incur no Jev charges. When off, subsequent sends make no Jev requests or charges; submitted tasks retain their setting at submission. This control does not change the existing data flow to your main conversation model.

**What does pass through our servers.** On a fresh desktop install the services below default to the "platform-sourced" tier: AI WorkDeck buys from the vendor on your behalf and bills in Credits, so no key of your own is needed. In that tier, the content each call requires is relayed to the vendor through our servers.

| Service | What passes through our servers | Vendor | Retained by us | Deleted |
|---|---|---|---|---|
| Meeting transcription | Audio file, transcript | Aliyun Tingwu | Audio staged in object storage | On completion or failure; 24-hour lifecycle rule as backstop |
| Image text recognition | The image | Aliyun OCR | No | Nothing kept past the call. When you export to Word or searchable PDF, the recognized text is kept on the computer or server running AI WorkDeck so that the same file is not recognized twice; it is deleted once every project that used it has been deleted |
| Web search | The query | Bocha Search | No | Nothing kept past the call |
| Company registry data | Company name or unified social credit code | Qichacha | No | Nothing kept past the call |
| Securities and financial data | Ticker and requested fields | Tushare | No | Nothing kept past the call |
| Statute and case law search | The query | PKULaw | No | Nothing kept past the call |

**Meeting audio is the only item written to disk on our side.** The desktop app uploads it directly to our object storage (bypassing the application server); the object is deleted by code once transcription finishes or the task fails, and a 24-hour lifecycle rule on the bucket clears anything the code misses. The transcript is not retained after it is returned to the desktop app. Every other service passes content through only at call time: request content is not logged, not stored, and not used to train any model. All six vendors are inside mainland China, so the platform-sourced tier involves no transfer of personal information abroad. Speech synthesis is absent from the table: it has an on-device tier only, synthesizing in the bundled engine with no cloud path at all.

**Optional-component models come from public model hubs, not from our servers.** The models for the optional components (document parsing, speech synthesis, on-device transcription) are not shipped in the installer. Only when you choose to download one does your machine fetch it directly from ModelScope (modelscope.cn); if that cannot be reached it falls back to a HuggingFace mirror (hf-mirror.com), where larger files may be served by HuggingFace's own CDN. The requests carry only the model and file names being fetched; no documents, conversations, or other user data are uploaded.

**Cross-file reference and editing (Office/WPS add-in).** The AI in the Office/WPS task pane talks to our hosted add-in backend (addin.aiworkdeck.com / addin.workdeck.ai). It can read other files you point it at and edit another document you have open, so the following passes through our servers. **Another open document:** when you ask the AI in document A's pane to use or edit document B, B's text and the edits to be applied are relayed by the cloud backend between two panes **of your own account**, with raw relay payloads held temporarily in memory; only a document that currently has the AI WorkDeck pane open can be edited, everything else is read-only. **A file in a desktop project:** the desktop app extracts that file's text on your own machine and the cloud backend relays it to the AI, with raw relay payloads held temporarily in memory and reference reading not charged; for this the desktop app keeps one extra connection to the **existing** add-in backend and adds no other server. **A file in a cloud project or in the official case library:** those files already live with us and are read under the project or matter permissions you already have, read-only, with no extra copy kept. **A GitHub or Gitee repository you link:** once you link one in the add-in, the cloud backend uses the access token you supplied to read that repository's file list and the file you asked for (outbound calls to api.github.com or gitee.com), **read-only, never committing and never pushing**; the token is stored encrypted, never echoed back, never logged, and the link can be removed at any time. Raw reference relay payloads are not written to application logs and we do not use them for model training. Reading references itself is not charged; AI inference and whole-file transfers follow their respective billing rules.

**Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage; this update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

**Recipients of add-in AI requests.** Official add-in requests reach the AI WorkDeck cloud backend, then **Alibaba Cloud Bailian on the China site or OpenRouter on the international site**, then the inference provider serving the selected model. Available model developers include DeepSeek, Z.ai, Moonshot AI, Alibaba/Qwen, Anthropic, Google, OpenAI and xAI. A model's developer and its inference host can differ depending on routing. Requests include the current question, necessary conversation history, the current document and references the user selects. Bailian, OpenRouter and each inference provider have their own retention, training and processing-location policies; our transient processing rule does not promise third-party zero retention. See the [OpenRouter provider list](https://openrouter.ai/providers/) and [OpenRouter privacy policy](https://openrouter.ai/privacy/).

**Due diligence collaboration.** An invitation opens only its project and does not replace the full app’s personal login. Desktop project tokens are encrypted per local user and connected account. The browser portal keeps them only in the current tab’s session storage, allowing refresh; removing a connection clears its local record. Published checklists, files and submission versions, explanations, appeals, lawyer decisions and inbox notifications remain on the connected case server until deleted under project rules. Revoking an invitation or removing a connection does not delete delivered materials.

When a lawyer imports a checklist, generates an example or requests a report, the checklist, requirements or necessary source text use the existing AI channel. Automatic checking requires both the lawyer enabling it at publication and the client consenting at submission; otherwise the lawyer reviews manually. Shared-case requests originate on the case server and use Bailian or OpenRouter according to the site, followed by the actual model supplier; image text extraction may use the existing OCR service. Automatic checks use the publishing lawyer’s AI credits. Example generation sends the item name and requirements, not client files. Pending checklist-import jobs temporarily store extracted text; terminal jobs clear their input. Generated results, cited findings and report evidence links remain with the project. AI checks and lawyer approval are separate records. Inbox and open-app notifications do not send document content to an SMS service; closed-app push is not part of this implementation.

**DPIA Workbench plugin (optional, new host capability).** Assessment materials, fact records, follow-up answers, reports and revisions are stored unencrypted under the user directory of the backend running the plugin, separated by AI WorkDeck user and project. A local desktop backend stores them on the device; a team backend stores them on that server. Explicitly starting an analysis, reassessment or report task sends materials to your selected model through the existing native AI conversation flow; retrieval uses the host’s existing channels and billing rules. Public template checks contact the European Data Protection Board (edpb.europa.eu) for public resources only; assessment materials are not uploaded to the upstream workbench author. Exports are saved to the current project and follow its backup and sharing rules. Deleting a case also deletes its assessment materials for every user of that case, and the confirmation says so. Removing a case from the case library likewise deletes those held in the library. Disabling or uninstalling the plugin retains assessment history, and deleting a native conversation does not also delete plugin case files.

**Baoqingtian plugin (optional).** When you sign in, browse case leads or manage notes, the plugin connects directly from your device to Baoqingtian (uat.bqt.com). Requesting a verification code and signing in sends your entered phone number, country code and verification code to that service. Creating, editing, publishing or deleting a note sends the corresponding content or status. When creating an image or video note, the images, video and separate cover you select are uploaded by the local plugin to Baoqingtian’s designated Tencent Cloud COS storage. Upload signatures and buffered file chunks remain temporarily in local backend memory and are not written to plugin settings. Sessions remain only in the local backend memory, separated by AI WorkDeck user, and are cleared on plugin sign-out or backend restart. Notes are stored by Baoqingtian under its terms and privacy policy. The plugin does not upload project document contents or send notes or leads to the Marketplace. Workspace actions do not initiate model requests. The plugin tool bridge is reserved for encrypted workspace calls and does not accept plaintext business actions from AI chat. Publishing and deletion require your explicit action; closing an unsaved editor may discard its local edits.

**Firm cloud: client management (optional, off by default).** Available only after a law firm administrator turns it on in the Law Firm Management plugin's firm cloud settings; while it is off, client records stay in each desktop's local ledger. Once on, lawyers can choose to upload the client records they own to the firm cloud (the add-in cloud backend, separated per firm; firm membership is verified against the account directory), or create and edit them there directly. What is stored: client name, unified social credit code, party type, industry, address, notes, contacts (name, title, phone, email), relationship owner and responsible partner, and relationships between the client and other parties such as shareholders, actual controllers, suppliers and spouses, with shareholding percentages. Intakes, fees, invoices, collections, interaction logs and work records are not uploaded. Within the firm, administrators, the relationship owner and the responsible partner see and edit the full record; other lawyers see only the client's name, number, owner and partner. Firm cloud conflict submissions also search the firm's clients and related parties; the relationship chain behind a hit is written only into the consulted lawyer's own summary, and other lawyers' matter names remain visible only to the lawyers involved. When the administrator turns it off, cloud client reads, edits and conflict searches stop immediately. Deletion is done in the app: when turning it off, the administrator can choose to delete the cloud client data as well, or delete all of the firm's cloud client data at any time; lawyers can withdraw the clients they own from the cloud. Deletion removes the records from the cloud database and cannot be undone; lawyers' local records are not affected. Records that are not deleted stay in the cloud while the switch is off but are no longer read or searched.

**Standalone MCP connections and advanced configuration (optional).** Enabled MCP tools send the current operation's parameters to your configured provider; results may enter the AI task context. Desktop calls originate from the local backend. Testing initializes the protocol and reads available tools without performing business queries. Imported configuration JSON is parsed and stored by the current app backend; it is not uploaded to the Marketplace or executed automatically. Header values, environment variables and access tokens are encrypted separately for each user, account and connection. Commands, arguments and working directories are visible launch settings; place secrets in dedicated credential or environment fields.

**Human verification at sign-in.** To stop automated abuse (bulk verification-code requests, account takeover attempts), the sign-in window loads a third-party human-verification widget. It loads only when you open the sign-in window, never in the background: on the China site the captcha script comes from Alibaba Cloud (`o.alicdn.com`) and Alibaba Cloud's captcha service decides whether you are a person; on the international site a verification page on the AI WorkDeck website loads Cloudflare Turnstile (`challenges.cloudflare.com`). The widget can see your IP address, basic browser and device information and how you interact with the check, in order to tell people from bots. We do not send it your documents, conversations, project content or password. The verification result goes to our website, which checks it with the provider before sending a code or completing sign-in. Each provider handles this information under its own policy: [Alibaba Cloud privacy policy](https://terms.aliyun.com/legal-agreement/terms/suit_bu1_ali_cloud/suit_bu1_ali_cloud201902141711_54837.html), [Cloudflare privacy policy](https://www.cloudflare.com/privacypolicy/).

Desktop-only stdio programs become available to AI after you approve testing and enable the connection. They run with your system user's permissions and may access local files or their own network services; launchers such as npx or uvx may download dependencies. The host inherits only basic runtime variables plus those you provide and cleans up processes after completion, cancellation or timeout. OAuth takes place on the provider's authorization page. The app sends the information needed for authorization to its discovery, registration, token and revocation endpoints. Disconnecting immediately clears local authorization and attempts provider revocation. If the provider is unreachable, authorization can also be revoked in its account settings; previously sent data is not recalled.

Qichacha and PKULaw retain their built-in channels. Enabling a personal connection gives it priority and bypasses platform data-tool credit charges; provider fees and AI model usage remain separate. Personal-connection failures never silently switch to the paid built-in channel. Disabling or deleting that personal connection restores the built-in channel through an explicit interface action. Other presets and custom services use your configured provider, and the Marketplace catalog does not connect to them automatically.

**Project IM plugin (optional; requires a compatible host and collaboration server).** Conversation titles, member identities and roles, invitations, messages, read positions and files you choose to send are transmitted to and retained by your connected AI WorkDeck collaboration service for multi-user, cross-device communication. This implementation does not provide end-to-end encryption. Conversation members can read the content, and the service operator has technical access to its storage. Leaving or removal revokes subsequent access but does not erase other members' history, downloaded copies or project archives. Messages and attachments currently have no automatic expiration. When a project is deleted from the collaboration server, its project group and its project assistant chats are deleted with their messages, attachments and invitations; in other cases, contact the platform to request server-side deletion. An unavailable international service never silently falls back to a mainland endpoint. When a lawyer issues a client an access code, the client can read and post messages and files in that project's group from the client portal: the client's messages, files, display name and read position are likewise stored on the case library server. The client can reach only that project's group and by default sees only messages sent after joining (the lawyer may choose to open earlier messages when issuing the code); files sent by lawyers become downloadable only once opened to the client one by one. When the access code expires or is revoked, the client immediately loses access to the chat; messages already sent stay in the project group.

**Client Q&A Assistant (when a lawyer publishes one).** When a lawyer publishes a client Q&A assistant for a case in the case library, the current content and paths of the Markdown notes in the selected vault folders, and the assistant settings the lawyer entered (name, greeting, scope, matters that must go to the lawyer, tone), are uploaded to and kept on the case library server. Later edits to the notes are not uploaded until the lawyer publishes again, which replaces them. To tell the lawyer that notes have changed, the computer used for publishing keeps, on that computer only, the paths and content fingerprints (no text) of the notes it published, the folders and the location of the vault; the comparison runs there and its result is not uploaded. Whether the reminder has been read is also kept on that computer only. These records belong to the case on that computer: signing in with another account does not delete them, and they are deleted when the assistant or the case is deleted there. Questions a client with a named access code asks the assistant in the client portal, the assistant's answers, the to-dos passed to the lawyer and the lawyer's replies are kept on the case library server; a client sees only their own conversation. To answer, the client's question, the last few answered turns and the note excerpts most relevant to the question are sent from the case library server to the model through the publishing lawyer's AI channel (Bailian or OpenRouter by site), charged to the publishing lawyer's account and not used for training. Questions about deadlines or urgent matters, matters the lawyer listed, or requests for the lawyer skip the model and go straight to the lawyer. To keep the monthly AI cost limit the lawyer sets per client, the case library server keeps an estimated cost and the state of the related reminders per client and month, and for each call the model used, its price, the amounts set aside and counted, and the times (no question or answer text); only the lawyers of the case can see the totals, the client cannot. Deleting the assistant deletes its copy of the notes, its conversations and its to-dos; these cost records stay, so that publishing again does not restart the month's limit. When the case is deleted from the case library, the assistant stops at once and its copy of the notes, its conversations and its to-dos are deleted with the case; these cost records stay after the case is deleted, so that spending can be checked. They hold only reference numbers, the model, times and amounts, no question or answer text, and have no separate automatic expiry date. Deleting only the project on the lawyer's computer leaves the assistant in the case library and this content in place. The desktop test chat uses the same channel on the lawyer's own account and is not stored.

**Cost records for data extraction and assistant assignments.** When a case, or one of its review tables, is deleted, the extraction results, the list of files read and the extraction instructions are deleted with it. When a case is deleted, its assistant assignments and the report and file names of every run are deleted too. For each extraction or run only reference numbers, the model used, the status, times, counts and amounts stay, so that spending can be checked; they have no separate automatic expiry date.

**Conversation assistants.** Project, team and firm assistants are explicitly identified as AI and do not count as human members. Shared replies use that conversation's discussion, attachments made available to the whole group and shared memory at the selected scope; they do not automatically read a caller's personal memory or child projects. In a private project-assistant conversation, the host sends authorized project profile fields, the project memory index, a file list and bounded document excerpts through the same collaboration service to the official cloud model. Private history and material are not automatically posted to a group. Requests, answers and run status follow the conversation's retention rules. Calls use the requesting member's platform AI credits, independently of the desktop's local model or own-key selection; unavailable credits never fall back to a server key. Materials pass through AI WorkDeck's collaboration service, then Bailian or OpenRouter according to the site, then the inference provider, subject to the relevant platform and provider policies. Revoking local project access prevents new material extraction, but does not recall the current material snapshot already submitted or remove existing chat history. Team and firm membership is checked on each operation for those scoped conversations. Private and one-person assistant conversations request a reply after sending; multi-person groups require explicit invocation. Revoking an attachment prevents subsequent reads but cannot retract generated answers or saved copies. These assistants are read-only and do not modify files or make business decisions for members.

Chat membership does not grant project access. Files and chat records enter a project only when you choose to save or archive them; the project's existing access and Git synchronization rules then apply. Chats are not automatically archived to Git. Materials added to AI are processed through the existing model channel when you send an AI request. Account keys and device tokens are never exposed to the plugin page.

**Tencent Meeting plugin (optional).** After installation and activation from the marketplace, actions such as checking the connection, signing in or syncing invoke the official `tmeet` CLI on your device, which connects directly to Tencent Meeting. The official CLI manages authorization credentials. Meeting lists and sync settings are cached locally; transcripts are fetched on demand and retained in local job results; materials you choose to archive are written to the current project and are not uploaded to the plugin marketplace. The CLI account is shared by programs running as the same operating-system user, so signing out also affects those programs. When you choose to generate minutes or action items, the archived material is processed by your selected model through the existing AI conversation flow. When a case is deleted, the meeting transcripts synced to it and the meeting list and sync settings the plugin cached for it on that device are deleted with it; local files that cannot be removed at that moment are removed automatically later. Only the recording numbers and the deletion time are kept, so that the next sync does not bring them back.

**Backups of the local database (desktop).** To guard against damage from a power cut or a forced shutdown, the app copies its database on this computer to the `database-backups/` folder in the same data directory when it starts: once on the first start of a day, and once more when it was not closed normally the last time. The copies stay on this computer and are not uploaded. Up to three copies from the first start of a day are kept, and up to two copies from starts after the app was not closed normally. The two kinds are counted separately, and a new copy only replaces an older one of the same kind. Conversations, records and other content you delete in the app may remain in an earlier copy until that copy is replaced. A copy made after the app was not closed normally is replaced only when that happens again, so it may be kept for a long time. To remove the copies sooner, quit the app and delete the folder yourself.

**AI Firm plugin (optional).** When enabled, the desktop requests redacted lead previews from the intake service (`ai-firm.aiworkdeck.com`) via host-managed connections and, when your AI WorkDeck account is connected, obtains a short-lived, plugin-scoped signed assertion of your account and pass status from the website (your master `awdk_` account key is never sent to external plugin services, and local workspace files are never scanned or uploaded). After purchasing a prepaid pass, only the bar profile, fee/turnaround quote and pitch you explicitly submit are sent to the intake platform for client comparison; full client contact details and case materials unlock only if the client selects you for that matter.

**Cloud relays you trigger yourself.** The items below happen only when you actively use the feature; the content passes through, or is stored on, our servers. Retention and deletion follow the backend code; where the code does not settle it, we say "per server configuration".

| Feature | Content | Destination | Retention and deletion | Charge | How to turn it off |
|---|---|---|---|---|---|
| Add-in "document mirror archive" | The original file bytes of the current document in the Office/WPS add-in (conversation records are mirrored as well) | The add-in backend's relay area (addin.aiworkdeck.com / addin.workdeck.ai) via `/api/mobile/media` (type document); the desktop app then picks it up into the project's "add-in documents" folder | Deleted from the cloud as soon as the desktop app collects and acknowledges it (ACK); anything uncollected is removed by the scheduled cleanup after 30 days; conversation mirror rows also expire after 30 days; only a delivery record row remains, without file content; shares the 3GB per-user quota with phone media | No Credits charge | Uploads happen only when the add-in is bound to a desktop project; leave it unbound and nothing is uploaded |
| Problem reports ("Report a problem") | The text you write, voice recordings and their transcript, screenshots and other attachments (up to 4 per report, 5 MB each), the page you were on, app version and platform, diagnostic context (runtime environment, recent front-end errors, the end of the backend log), and a random install identifier | Stored on your device first, then uploaded to the feedback inbox of the add-in backend **of the site you have selected**: the China site uses addin.aiworkdeck.com (Beijing), the international site addin.workdeck.ai (Singapore). Maintainers and automated triage read it; automated triage sends the report to an AI model to decide how to handle it. It is not used to train models | The copy on your device is kept, and you can see it in your own console; the cloud copy has no automatic expiry, and you can ask us to delete it | No Credits charge | Only happens when you submit a report; nothing is uploaded otherwise. Deployments can set `FEEDBACK_UPLOAD_ENABLED=false` to keep reports on the device only |
| Cross-device file transfer | The file you select (up to 200MB each) | Relayed between your two devices through AI WorkDeck's servers | Deleted as soon as the receiving device confirms; at most 30 days for push and 7 days for pull, after which the hourly cleanup deletes it and refunds the Credits; shares the 3GB quota with phone media. When a project is deleted on the computer, once the computer is online its unfinished transfers end and are refunded, and the file names and file lists in the transfer records are cleared; only reference numbers, times, sizes and charges stay | Credits by file size; refunded on failure, cancellation or expiry | Not used means nothing happens |
| Phone media relay | Photos, videos and recordings taken on the phone, and the project directory list | From the phone to our relay area, then collected by the desktop app | Deleted as soon as the desktop app collects and acknowledges it, with a 30-day TTL as backstop; 3GB per user | Per server configuration | Do not use it on the phone, or do not sign the desktop app in to phone sync |
| Case library collaboration | Projects you choose to upload or share, with their full version history (a Git repository); due-diligence checklists (lists, items, comments) of case files in the library; due-diligence materials your clients upload through the client portal (case.aiworkdeck.com/client/) with an access code, and the project chat messages and files clients send from the portal | case.aiworkdeck.com, or your own team server | Kept on that server; retention period and backups per server configuration; a self-hosted server is under your own control. Materials uploaded by clients are stored on the case library server; revoking a client's access code does not delete what they already uploaded; access codes are valid for 30 days, and the client portal collects no analytics | Per server configuration | Do not upload or share the project, or connect to your own server; issue no client access code and there are no client uploads; local version history on the desktop never leaves the machine |
| Firm cloud switches (Law Firm Management plugin, "Firm cloud") | Whether each Firm cloud feature (clients and parties, time collection, pitch materials, etc.) is on for your firm, who last changed it and when; viewing or changing the switches also sends your official account credential so the collaboration service can confirm your firm and whether you are a firm administrator with the account directory | case.aiworkdeck.com, or your own team server | One record per firm, kept on that server per server configuration; content uploaded by each feature is described with that feature | No Credits charged | Nothing is sent unless you open "Firm cloud"; every feature is off by default, only a firm administrator can turn it on, and turning it off can also delete that feature's cloud data |
| Firm cloud "Time collection" (Law Firm Management "Hourly billing" and Settings › Work log › Billable time) | Matter name and client name published by a partner; time a lawyer submits: work date, duration in minutes, work description, billable flag, the chosen matter, and the lawyer's display name from the account directory; review outcomes written back by the partner: status, approved duration, edited description, billable flag, reviewer name, reasons and times, bill number. No rates, amounts, bill lines, invoices or collections | case.aiworkdeck.com, or your own team server | Kept on that server per server configuration; when a firm administrator turns the feature off they can also delete all of the firm's cloud time entries and matters. Lawyers see only their own entries and outcomes; only the firm administrator who published a matter can pull its entries and write back outcomes | No Credits charged | Off by default; a firm administrator turns it on under "Firm cloud"; nothing is submitted unless a lawyer chooses a firm cloud matter; local time, rates, bills, invoices and collections always stay in the local ledger |
| Bids and proposals: shared experience (Bids and Proposals plugin) | What you upload when you set a credential or lawyer profile to Team or Whole firm: matter name, public description, practice area, year, role, desensitized summary, scope of work, highlights, outcome, lawyer names and tags; the real client name only if you tick it; your name and the team you chose. When a colleague uses it in a bid, the colleague's name, the material name they entered and the time are recorded | case.aiworkdeck.com, or your own team server | Only colleagues in the same firm and within the chosen scope (members of the chosen team, or the whole firm) can find it; team membership is checked against the account directory on every search. Switch back to Only me at any time to withdraw it: the cloud content is cleared, colleagues can no longer use it, and files already generated are not affected. Usage records are kept until a firm administrator turns the feature off and chooses to delete its data | No Credits charged | Off for the firm by default; entries default to Only me, and nothing is uploaded unless you share |
| Team/firm vault (Team Vault) sync | Markdown notes, attachments and file/folder names that members put in the team vault; author account ID and time of every revision; folder locks. Team memory is the vault's "AI Memory/" folder | The desktop syncs directly with the website server of your account's site using your connected official account credential (`/api/account/vault/*`, the same server as team memory; no new outbound destination). Only the team vault is synced; the personal vault stays on the device; folders starting with `.` (such as `.obsidian/` and `.trash/`) are not synced | Stored on the website servers alongside account and team data while the team or firm exists. Every change keeps a revision so it can be reverted; deleting leaves a delete record and keeps the content so it can be restored; contact us to delete a whole vault. Signing out or pausing sync keeps the local files as they are. Copies of synced notes kept in the app data folder (`~/.aiworkdeck/vault-sync/`) for merging edits are deleted when you sign out or switch accounts. Vault content is sent to AI models only when a member uses an AI feature that reads it (for example "AI Memory/" put into AI chat context as team memory; during an AI chat the vault is searched on the device and a few note excerpts relevant to the question, or notes the AI reads on demand, are sent with that turn; the same applies to the personal vault), only to the model used for that chat. For vault folders set to "Local AI only" (subfolders included), the app does not give the content, names or summaries of their notes to cloud AI models; it gives relevant excerpts only to a model that a check has found to be running on this computer. This setting concerns AI only and does not affect team sync. It does not cover content already sent before it was set, text you paste into a chat yourself, notes moved out of the folder, published client Q&A assistants, or older app versions that colleagues still use; and if a separately installed program on this computer forwards requests to the internet, we cannot detect it. The list of these folders (folder names) is kept in the vault and syncs with the team. We never use vault content to train models | No Credits charged; counts against the team vault quota (5GB by default, history included) | Pause sync in the vault; no sync unless you are in a team |

Cloud file backup is off by default and requires an active subscription and explicit consent. Supported project files and historical versions of large files, audio and video are uploaded to private cloud storage in the account's region. Large files transfer in chunks and immutable copies preserve earlier versions; small documents remain in the local version repository. Completed, supported file backups are accessible on mobile while the desktop is offline; backing up historical objects does not expand supported mobile preview formats. All backups share the account's storage quota. An unavailable network or full cloud storage leaves local files and versions intact and pending sync; local saving never depends on cloud upload success. Withdrawing consent blocks new backup uploads and access and queues automatic backups, including large-file history, for deletion with retries. Local files and versions remain intact. After your computer syncs a file's deletion to the cloud, the cloud copy is kept for up to 30 more days in case it has to be recovered. During that time it is not shown on your phone and does not count toward the cloud space you have used; removal then begins, and is retried if it does not succeed. Withdrawing consent, deleting the whole project or deleting your account skips this period. Turning off a project's version history (deleting its history) or deleting the project also deletes that project's history copies from cloud backup (when offline, at the next connection); copies in our encrypted server backups expire within 28 days. An expired subscription stops uploads and access without automatic renewal. Large-file copies explicitly submitted to the Team Case Library remain governed by project membership and its retention rules, independently of the personal backup setting.

**Mobile calendar and personal assistant (optional cloud benefits).** An active cloud subscription and separate explicit enablement are required. Calendar sync stores task titles, dates and time zones, reminder times, completion states and linked file identifiers in the account region. The desktop remains authoritative. Disabling sync deletes cloud calendar snapshots; subscription expiry stops syncing and reads. A phone may schedule local system notifications from its latest successful snapshot, but cannot learn subsequent edits while offline. When Apple remote notifications are configured and enabled, the device push token is registered with our cloud and reminders are delivered through Apple APNs. Push payloads contain only a generic reminder and event identifier, without case or document content. Signing out clears local reminders and attempts to unbind that installation; an offline phone may not complete the unbinding immediately. Disabling calendar sync stops cloud pushes. Delivery depends on system permissions and platform availability.

The personal assistant additionally requires file backup consent and explicit cloud AI processing consent. The cloud extracts necessary text from authorized backups and combines it with project facts and tasks to generate summaries using existing AI providers. Questions search summaries within the current account's readable scope, with source retrieval and existing Qichacha or PKULaw tools as needed. AI and external queries use existing account billing; enabling the feature does not create a new price or purchase. Private summaries, source identifiers, freshness metadata and assistant conversations remain in the account cloud until the assistant is disabled or the account is deleted. When a project is deleted on the computer, its summary, its calendar entries and the names and tags given to its phone captures are deleted as well once the computer is online. Original backups retain their independent consent and retention rules. File format, length limits and sync delays may limit coverage; source and timestamp information distinguishes retrieved evidence from unread materials.

**Mobile standing-instruction inbox (live in-memory relay, no cloud storage).** When you view or act on standing-instruction entries from mobile, requests pass in memory through our existing add-in cloud backend (addin.aiworkdeck.com / addin.workdeck.ai) to your online desktop, which returns the report summary and applies your decision locally; nothing is persisted to cloud DB, disk, or logs.

**Talking to assistants and viewing standing instructions from mobile (live relay, no cloud storage).** When you view your assistants and the status of standing instructions on your phone, or chat with an assistant, what you say, the assistant's answers, and the names, content, matter names, progress and spend of assistants and standing instructions, as well as the name of the file being worked on, are relayed live through our cloud between your phone and your computer that is currently online. The conversation is handled by your computer and saved on it; the cloud only relays it in memory and does not write it to a database, store it on disk, or record its content. When your computer is offline, your phone only shows that it is offline.

**Opening your own computer remotely (live relay, no cloud storage).** After you turn on remote access and allow a browser or phone on your computer, the project names and AI conversations you view, and the messages you send, are relayed live through our cloud between that device and your computer that is currently online. The conversation is handled by your computer and saved on it. While being relayed, the content passes briefly through our cloud's memory unencrypted; the cloud does not write it to a database, store it on disk, or record its content. You can remove a device or turn off remote access on your computer at any time.

An assistant's profile and memories are saved only on your computer. When you chat with that assistant, or it carries out a standing instruction, they are sent as context to the AI model you have chosen.

The habits and matter details the AI remembers in a matter are stored on your computer; for projects on a team server, on that server. They are sent to the AI model you chose when you chat. If a personal habit you ask the AI to remember names the matter or its numbers, it is saved in that matter's memory instead of your personal memory, and the other members of the project, except clients, can see it. Most of them can be viewed, changed and deleted on the matter's memory page. A few items have no page: parties, dates and cited provisions that older versions collected from chats by themselves, and the project name, type, related companies, transaction structure and amount that the AI fills in directly.

Apart from the case library, explicitly enabled cloud file backups, mobile calendar snapshots and personal assistant data, files in the relay area are deleted on delivery: the cloud only stages them and is not a long-term archive.

**What is kept: billing entries.** Each platform-sourced call leaves one ledger entry under your account recording the service name, operation, quantity (minutes / pages / calls / thousand characters), amount charged, timestamp, and idempotency key. It contains no request content, no result content, and no file names. These are financial records, kept for the life of the account, and visible to you under Settings → Account and Usage.

**What is kept: firm audit log (firm accounts).** When your account belongs to a law firm in the account directory, the official collaboration service (or your firm's team server) keeps an audit log for that firm: sign-ins and wrong passwords (including website password sign-in failures), device connections and revocations, account key issuance and revocation, joining or leaving the firm and firm role changes (the website forwards those to the case service over an internal channel), denied access to firm-restricted resources (one record per person and resource every 10 minutes), projects added to the Case Library and first downloaded to a device, project member changes, project deletion (the project number only, not its name), client access codes and client portal sign-ins, conversation invitations (including the "can see earlier messages" choice) and removals, file downloads through the server, firm cloud switches and conflict committee appointments. Each record has the time, actor, target (such as a file, project or device name), source IP and client identifier. It contains no document content, file content, conversations or prompts, passwords, codes or tokens. Only the firm's administrators can view and export it under Settings → Audit Log. Records are append-only, hash-chained per firm, and removed automatically after 3 years by default. Personal accounts without a firm and the stand-alone desktop record nothing.

**What is kept: your answers on AI processing outside mainland China (China-site accounts).** When you agree in the desktop app that AI content may be processed outside mainland China, or withdraw that, the desktop app sends this answer to the China website (www.aiworkdeck.com) as proof of whether you agreed. Without a connection it is kept on your computer and sent later; a consent you gave on this computer before the upgrade is sent once and marked as added later. The record holds only the account ID, whether you agreed or withdrew, when you answered, when we received it, the notice version, that it came from the desktop app, whether it was sent later, and a random number used only to avoid duplicates. It holds no computer name, IP address or email, and none of your files or conversations. Like any other visit, the request leaves your IP address and the time in our website access logs, which are kept for the access-log retention period. The record is kept while the account exists and for 3 years after the account is closed, then deleted; if there is a complaint, a regulator's inquiry or a dispute, it is kept until that is resolved.

**What is kept: your request to leave out the visible AI label (China-site accounts).** When you copy an AI answer or export it to Word, the China edition of the desktop app puts "AI生成内容" (AI-generated content) at the top by default. Word, PowerPoint and Excel files that AI creates in a project carry the same label by default. When you ask for no label, or later withdraw that request, the desktop app sends the request or withdrawal to the China website (www.aiworkdeck.com). Without a connection it is kept on your computer and sent later. The record holds only the account ID, whether it is a request or a withdrawal, when it was made, when we received it, the version of the terms at that time, and a random number used only to avoid duplicates. It does not hold what you copied, exported or had AI create, when you did so, file names or conversations; the times of copies, exports and new files are recorded on your computer only. The desktop app also asks the website from time to time which version of the terms is in force, without any account information. Like any other visit, these requests leave your IP address and the time in our website access logs, which are kept for the access-log retention period. The record is kept while the request is in effect and for 184 days after it is withdrawn or the account is closed, then deleted; if there is a complaint, a regulator's inquiry or a dispute, it is kept until that is resolved.

**How to keep it off our servers.** Under Settings → Platform Services each item can be switched to your own key (the desktop app then connects to that vendor directly), to an on-device tier where one exists (on-device meeting transcription ships in a later version), or disabled entirely. Existing installs that already have a vendor key configured stay on their own key and are not moved. Team-hosted server deployments and the Office add-in are always own-key; the platform-sourced tier is not offered to them.

**App update checks.** Once a site is chosen, the desktop app periodically downloads a signed update manifest and, when a newer version exists, the matching update package or installer. Everything downloaded is verified against the public key built into the app and the hashes in the manifest before use. These requests only fetch files; no document, project or account data is uploaded, and the server sees your IP address and the time of the request. Hosts used: our update source `www.aiworkdeck.com` (the `/update/desktop/` path) and GitHub Release downloads on `github.com` (GitHub redirects to its own file-storage host to serve the file). The China site tries our update source first and GitHub second; the international site tries GitHub first and, **if GitHub cannot be reached (for example on a mainland-China network), falls back to our update source**, which serves the same signed files. Clean builds use only the update source stamped into the installer, and isolated instances (for example with `AWD_HOME` set) do not check for updates.

**CourtListener connector (optional, off by default).** The CourtListener connector verifies U.S. case citations, searches case law, and fetches opinion text. It is **off by default**: while disabled or unconfigured, the app exposes no CourtListener tools and makes zero requests to CourtListener. When you enable it with your own Free Law Project / CourtListener API token, your local or running backend connects directly to `https://www.courtlistener.com` using that token and sends only the citation text, search queries, or opinion/cluster lookup IDs needed for the call (bypassing AI WorkDeck's billing gateway and using no platform Credits). Unrelated matter files, local vault notes, and AI WorkDeck account credentials are not sent. Your API token is stored encrypted per account and workspace, never echoed back, and never exposed to AI models. CourtListener (Free Law Project) receives the request IP address, timestamp, `User-Agent`, your API token, and query parameters under Free Law Project's terms and privacy policy. Turning off the connector or clearing the token immediately stops further requests; queries already sent cannot be recalled.

**Local quickstart prebuilt backend and browser editor download (from-source demo).** Only when you manually run the local from-source demo script `./scripts/quickstart.sh`, the script performs up to two read-only public artifact downloads by default; the desktop app, Office/WPS add-in, and normal production servers never make these requests:

- **Prebuilt backend JAR:** When run from a release source tarball containing a commit-matched `scripts/quickstart/prebuilt-backend.manifest.json`, the script downloads the platform's prebuilt backend JAR over HTTPS from the public read-only Alibaba Cloud Beijing OSS bucket `awd-gf-demo-image.oss-cn-beijing.aliyuncs.com` (under `/demo/quickstart/sha-<commit>/`) to avoid a local Maven compile. It never trusts same-bucket `.sha256` files; downloaded bytes are verified against the commit-bound SHA256 and byte length in the source tarball's manifest before execution, and any mismatch or failure deletes the temporary file and falls back to a local Maven build without launching the JAR. Set `AWD_NO_PREBUILT=1` to disable this download completely and always build locally.
- **Browser document editor engine and fonts (LOWA):** By default, the script builds the editor wrapper page and runs `demo/tools/fetch-lowa.mjs` over HTTPS to fetch the pinned LibreOffice WASM engine and open-source fonts. The engine comes from `www.aiworkdeck.com` (`/lowa-engine/<engine-version>/`), or from the international mirror `www.workdeck.ai` (`/lowa-engine/<engine-version>/`) if that download fails or does not pass verification. The fonts come directly from their upstream open-source hosts `cdn.jsdelivr.net`, `github.com` (which redirects to `release-assets.githubusercontent.com`), and `raw.githubusercontent.com`. If you set `LOWA_BASE_URL`, `LOWA_ENGINE_COPY`, or `LOWA_FONT_BASE` yourself, the address you give is contacted first. Every engine and font file is verified byte-for-byte against the repository's pinned checksums (`demo/lowa-engine.sha256.json` and `FONT_PINS` / `METRIC_FONT_PINS` in `desktop/scripts/fetch-lowa-assets.js`), never trusting `.sha256` files offered by a download source. On download, build, or checksum failure, unverified engine files are deleted and never loaded, and the demo starts in read-only preview mode instead. Set `AWD_NO_EDITOR=1` to disable editor download and installation.

These requests fetch only public build artifacts and open-source fonts and upload no documents, projects, credentials, or user data. The receiving storage or hosting services observe your source IP address, timestamp, and `User-Agent` under their respective privacy policies.

## Part 2 — Usage statistics

**What usage statistics never collect:** document and contract content, AI conversation text, file names and paths, project/client names, conversation summaries and extracted entities, credentials. This is enforced structurally by an attribute whitelist in the collection layer, locked by automated tests. This covers the statistics channel only; platform services you invoke send what that call requires to the vendor, per Part 1.

**What is shared by default (one switch to turn off):** one aggregated record per day to aiworkdeck.com containing a random install UUID (unrelated to device or identity), app version and OS platform, daily counts of feature usage, model/provider/skill distribution as enum counts, a coarse legal-matter-type distribution (11 fixed categories; taken only from the category of the skill used — no AI model is called for this, and conversations without a skill get no label), and token totals.

**Optional detail sharing (off by default):** de-identified action-level events (enum action names, durations, outcomes) with one-way hashed session keys.

**Local ledger:** regardless of the switches, the app keeps a local-only usage ledger (enums and numbers only, 90-day rolling retention) powering the personal statistics page in Settings. Turning sharing off stops uploads immediately; local statistics keep working.

**How to opt out:** Settings - Usage Statistics - turn off "Share anonymous usage statistics". Effective immediately.

## Part 3 — Team usage statistics (optional, off by default)

A firm can form a team inside the app so that whoever runs it can see firm-wide usage. This is a **separate channel**, fully split from the anonymous statistics of Part 2: different switch, different endpoint, different storage, no link between the two. The random install identifier of Part 2 remains unrelated to any account; nothing here changes that.

**Off by default.** Each machine's own user must turn it on explicitly under Settings - Team - "Share my usage stats with the team"; a manager cannot turn it on for someone else. While it is off this channel makes zero outbound requests.

**A firm or team manager must also enable the workload board.** For teams in a firm, the headquarters team's owner or administrator enables it; for teams outside a firm, their own owner or administrator does so. Uploads require both the manager's consent and the individual user's sharing choice, and **only records created after both consents are in effect are uploaded** (on the day consent is given, only work after the consent moment is counted, or from the next day if it cannot be split by time); records from periods when either switch was off or revoked are never backfilled when turned back on. Nothing is uploaded if the website is unreachable or does not provide the consent status. When the manager turns the board off, future uploads stop and previously uploaded statistics are hidden on the team board (not deleted; turning the board back on makes them visible again).

When membership changes: switching teams, switching accounts, or having a team join or switch firms automatically turns local sharing off and resets your project-name decision so you are asked to consent again. A new team or new firm only sees records from after you joined or merged in; records from a previous firm are not shown to the new firm.

With both switches on, the app uploads **one locally aggregated record a day**, containing counts, a date, irreversible codes, and a local derived device identifier isolated from the anonymous telemetry identifier (so usage from two computers on the same account is stored separately and summed): minutes invested (overnight sessions count on their start date; overlapping work across projects sums per project; capped at 16 hours per day) and app launches; AI turns, tool calls, AI edit actions, manual edit actions, projects created; a snapshot count of open unassigned tasks in your own projects (count only, never task titles); token totals split by billing source; and per-project minutes and AI usage where each project appears as an **irreversible anonymous code** (or with its project name if you consented).

Unlike the anonymous channel, this record carries your account identity (authenticated with your account key) — showing a manager who used how much is precisely its purpose.

**Project names are uploaded with the stats by default, but the app asks you first before uploading them for the first time.** Before any project name leaves this machine, the app lists the exact project names about to be uploaded, explains where they appear on the team board and who can see them, and asks you to choose "Allow the names" or "Anonymous codes only"; until you choose, those stats stay on your machine. If you choose "Anonymous codes only", project names never leave your machine while the rest of the counts continue to upload. This choice is stored on your machine and can be changed anytime in the same place.

A team manager can also turn off "Share project names" in team settings; once off, members' uploads carry only anonymous codes, and the team panel shows only anonymous codes (a manager can still attach an internal label to a code, which lives on the server and is unrelated to the real project name on your machine) — this is a team-wide setting affecting everyone.

**Still never uploaded:** document content, text fragments, AI conversation text, file names and paths, work-session titles, client and counterparty names (other than any included in project names you consented to upload). The Part 2 exclusion list holds on this channel too.

**How to opt out and retention:** Settings - Team - turn off "Share my usage stats with the team" (this works even while offline), or leave/switch teams. Turning it off immediately stops future uploads (including any remaining days in an in-progress sync), **without deleting data already uploaded** — while the board remains on, managers of the original team/firm can still see records uploaded earlier; if a manager turns the board off, uploaded data is hidden without deletion; if you delete your account, uploaded rows are anonymized under a placeholder so only anonymous team totals remain.

Questions: hi@aiworkdeck.com
