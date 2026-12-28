# office-addin / 界面语言与提问卡

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 核心契约（节选）

- **ask_user 提问卡（dev-board#868）**：后端把问题以 `<question kind="ask_user" id header multi><option description>` 文本标记流出并落库，再发 SSE `ask_user` 事件；窗格解析器把 ask_user 的问题正文收进卡片（`components/AskUserCard.vue`）而不进气泡，事件到达时整块覆盖标记拼出的那份；回答经 `chatSession.answerAskUser()` 以 `<ask_user_answer id>` 结构化格式发送并带 `displayText`（用户气泡只显所选）。**`taskpane/lib/askUser.js` 与桌面端 `frontend/src/utils/askUserAnswer.mjs`、后端 `AskUserQuestion` 三处格式必须一起改**（`askUser.test.js` 有逐项对拍用例钉着）。不带 `kind` 的旧 `<question>` 行为不变。
- **界面语言 → 回答语言（dev-board#713）**：插件与桌面端共用**同一条**语言链（`AppLanguageService` → `ContextAssemblerService` 选中/英文 system prompt），差别只在语言值从哪来。桌面端是单机，语言写透全局 system_setting `app.language`；**云后端是多租户，那个全局值恒为默认的 zh-CN，谁也不能替全体租户改掉它**——所以插件走**请求级覆盖**：
  - 客户端：`lib/i18n.js` 的 `getLangTag()`（`zh-CN`/`en-US`，**值域与后端 `AppLanguageService.SUPPORTED` 逐字对齐**，发 `zh`/`en` 会被当成没声明）→ `api.js` 的 `langHeader()` 给**每一条**请求加 `X-App-Language` 头（**每次调用现取**，切语言后下一条请求立刻生效），chat 请求体另带 `appLanguage` 字段。
  - 后端：`config/AppLanguageRequestFilter` 把请求头装进 `service/AppLanguageScope`（ThreadLocal 覆盖层），`AppLanguageService.language()` 覆盖优先、否则回落全局设置——**不带头 = 行为与引入前逐字节一致**，桌面端不受影响。
  - **请求体里的 `appLanguage` 不是冗余**：编排循环跑在 taskExecutor 池线程上，HTTP 线程的 ThreadLocal 不跟着走，`AgentOrchestrator.launchTurn` 必须用它重建作用域；而且请求体会被 AgentInbox 持久化，排队/续跑的那一轮照样说对语言。漏掉这一步是**静默故障**：英文用户拿到中文回答，不报错。
  - 新加的请求头要同步进 `CorsConfig` 的 `Access-Control-Allow-Headers`（窗格与后端同源时不触发预检，分域的私有部署会整条卡在预检上）。回归：`appLanguage.test.js` + `AppLanguageScopeTest` / `AppLanguageRequestFilterTest` / `AddinRequestLanguageTest`。

## 已知地雷（节选）

- **不许在模块顶层把 `t()` 的结果存进常量**（dev-board#713）。那等于把文案定死在模块加载那一刻，用户切语言后再也不变，而且**不报错**。`officeExecutor.js` 的命令 chip 名踩过这颗雷（`COMMAND_DISPLAY_NAMES` 的值是 `t('cmdX')`），症状是同一条会话里 Word 的 chip 是英文、Excel 的是中文。现在表里存的是 i18n key（`COMMAND_DISPLAY_KEYS`），`commandDisplayName()` 渲染时才查；**chip 对象上存 `command` 不存 `label`**，界面渲染 `commandDisplayName(tool.command)`，靠 App.vue 的 `:key` 重挂载跟着换语言——存 label 就又把文案冻在创建那一刻了。
- **文档通称跟界面语言走，但绝不许进 `documentKey`**（dev-board#768）：
  `wordDoc.fallbackDocName` / `wpsDoc.fallbackWpsDocName` 按 i18n 出「当前 Word 文档」/
  "Current Word document"（六个宿主面各一条，`readDocumentMeta` 与三个读取器共用）——它既是上下文
  chip 上的字，也随 `activeContext.name` 上送进模型上下文，英文界面挂中文通称等于告诉用户插件没认出文件。
  但 `hostBridge.documentKey()` 在没有文件路径时改用固定串 `UNSAVED_DOC_NAME='unsaved'`：
  那是会话与修订记录的分组键，跟着语言变就等于用户切一次语言、历史与修订记录凭空消失一次，而且不报错。
- **懒建项目名只做展示层映射，不许改库里的数据**（dev-board#713）。后端按**建项目那一刻**的语言给「插件临时项目」取名并存进 `project.name`，用户之后切语言它不会跟着变。映射在 `lib/projectName.js`（两个固定名 ↔ 当前语言）。反过来「后台按界面语言把库里的名字改掉」是错的：项目名是用户可改字段，会覆盖用户自己起的名字，两台机器语言不同时还会来回翻。改后端 `ProjectController.ADDIN_DEFAULT_PROJECT_NAME_ZH/_EN` 两个字面量时必须同步 `ADDIN_DEFAULT_PROJECT_NAMES`，否则老项目的名字翻不过来（静默）。
- **语言值域两端必须逐字对齐**：插件发 `zh-CN`/`en-US`（`getLangTag()`），后端 `AppLanguageService.SUPPORTED` 只认这两个。发 `zh`/`en` 会被 `AppLanguageScope.normalize` 之外的比对当成没声明→静默回落中文。反过来后端的 `normalize` 刻意只按前两位语言码判定（容忍 `en-GB`/`zh-Hant-TW`）——整串匹配会把 Office/浏览器给的各种 locale 形态全判成不认识。
