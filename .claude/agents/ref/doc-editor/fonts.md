# doc-editor / 字体与样式名

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## LO chrome 的取舍（自建工具栏路线，spike 已验证）（节选）

- **本机已安装系统字体支持**（`desktop/main/system-fonts.js`，`desktop/main/zetaoffice-server.js`，`SystemFontsPanel.vue`，`zetaOfficeBoot.js`）：
  - 仅桌面端支持；启动前按平台扫描系统与用户字体目录，sfnt name 表流式只读提取 family 名称，支持 TTF/OTF 及 TTC 字体合集。
  - 用户可勾选启用（本地持久化 `~/.aiworkdeck/editor-fonts.json`），提供预选公文/常用字体默认集（≤120MB，超过 200MB 警告），重启新打开文档生效。
  - 编辑器通过内部 HTTP 路由 `/sysfonts/enabled.json` 及 `/sysfonts/f/<id>`（安全白名单校验，未启用/非法 id 一律 404）将字体加载并注入 MEMFS。
  - `zetaOfficeBoot.js` 中的 `buildCjkAliasConf` 自动识别已启用的本机字体，跳过对应的 fontconfig 别名规则，避免将本机已有的真实字体（如仿宋_GB2312、宋体）用 `assign` 劫持到随包开源字体。
- **内置多语种字体与跨语种回退链（dev-board#1478）**：
  - `desktop/scripts/fetch-lowa-assets.js` 构建期除中文四类开源字体（`cjk.ttc` Noto Sans SC、`cjk-serif.otf` Noto Serif SC、`cjk-kai.ttf` 霞鹜文楷、`cjk-fangsong.ttf` 朱雀仿宋）外，一并拉取 OFL-1.1 多语种字体：`cjk-kr.otf`（Noto Sans KR）、`cjk-kr-serif.otf`（Noto Serif KR）、`cjk-thai.ttf`（Noto Sans Thai）、`cjk-thai-serif.ttf`（Noto Serif Thai）、`cjk-khmer.ttf`（Noto Sans Khmer）、`cjk-lao.ttf`（Noto Sans Lao）、`cjk-myanmar.ttf`（Noto Sans Myanmar）、`cjk-arabic.ttf`（Noto Sans Arabic）、`cjk-devanagari.ttf`（Noto Sans Devanagari）。文件名统一保留 `cjk-` 前缀以命中 `build-patch-assets.js` 的 `/^cjk[.-]/` 补丁排除规则。
  - 根因与修法：`NotoSansSC`/`NotoSerifSC`（SubsetOTF/SC）与朱雀仿宋均含 0 个韩文音节（Hangul），且 LOWA 原生包内西文字体（Liberation/Carlito/Caladea，已覆盖拉丁扩展的英/西/德/法/越/印尼语及俄语西里尔、希腊语）含 0 个泰语及东南亚 CTL 字形；而 `office_thread.js` 的 `setCharProp` 会同时将 `CharFontName`、`CharFontNameAsian`、`CharFontNameComplex` 设为所选字体，旧版 `buildCjkAliasConf` 的单目标 `mode="assign"` 会抹除字体回退链（如选仿宋输入韩文/泰文直接变方框）。现 `buildCjkAliasConf` 在每条 `assign` 规则中按同风格挂载多语种回退链（`[主目标, 同风格 CJK/KR, 霞鹜文楷, Thai/SEA/CTL...]`），补齐日、韩、泰及东南亚/CTL 常见文档字体别名（MS Gothic/Mincho、Yu Gothic/Mincho、Meiryo、Malgun Gothic、Batang、Dotum、Gulim、Nanum、TH Sarabun New/PSK、Angsana New、Cordia New、Leelawadee UI、Tahoma 等），并为内置西文字体与 `sans-serif`/`serif`/`monospace` 注入跨语种兜底。回归：`frontend/tests/lowa-unit/systemFontsAlias.test.mjs`、`frontend/tests/lowa-e2e/multilang-fonts.mjs`。
- **中文度量字体（dev-board#2231）**：随包 Noto 行高 1.44 em，而宋体/黑体是 1.0 em，没有真宋体的网页/Mac 上中文合同按 Word 默认文档网格会排成约两倍页数（22 vs 11）。`desktop/scripts/cjk-metric-fonts.js` 在构建期从钉住的源字体派生三个改名 OFL 字面：AWD Song Metric（← Noto Serif SC，1.0 em）、AWD Hei Metric（← Noto Sans SC，1.0 em）、AWD Sans Metric（← Noto Sans SC，1.32 em，对应微软雅黑）；只改 OS/2 win 与 hhea 纵向度量。它们作为附加字面与原 Noto 字体一起打进字体集合 `cjk-sans-faces.ttc` / `cjk-serif-faces.ttc`，共用字形表（比原文件只多几 KB，下载与每个标签页内存不变）；编辑器改载这两个集合（缺失时退回 cjk.ttc / cjk-serif.otf），原文件留给后端 LitigationPngService。输出 sha256 钉在 `METRIC_FONT_PINS`。这三个族名在 `list_fonts` 里隐藏（`HIDDEN_FONT_NAME`，与 bundled-fonts.js `HIDDEN_FONT_FAMILIES` 由单测对齐），用户和 AI 都选不到，存盘只写原字体名。`zetaOfficeBoot.js` 把宋体/SimSun/新宋体/NSimSun、黑体/SimHei/Heiti/STHeiti、微软雅黑/YaHei 先指到这三族，原 Noto 留作回退；未测量的名字（宋体-简/苹方/思源/日文/楷/仿宋）不变。授权护栏：name 表任何字段不得出现 SimSun/SimHei/YaHei/Noto 等源名，版权与 OFL 记录保留，OFL 文本与修改说明随字体发布。本地 `build:zetaoffice` 不含中文字体，跑中文 e2e 前先 `node desktop/scripts/fetch-lowa-assets.js --fonts-only`。

## 已知地雷（节选）

- **CJK 字体别名映射与本机字体（PR#157/158 与本机字体方案）**：随包开源 CJK 字体通过 fontconfig 的 `69-aiworkdeck-cjk-aliases.conf` 使用 `mode="assign"` 将常见公文/专有字体名（宋体/仿宋/楷体/黑体等）映射到随包四类字体（黑体/宋体/楷体/仿宋）；启用本机字体后，`buildCjkAliasConf` 自动识别已启用的真实本机字体族名并跳过同名别名规则，确保真实的本机字体（如仿宋_GB2312、宋体等）不被别名劫持；tofu 排查用 list_fonts 诊断 action。

## 字体框跟着书写系统走（dev-board#2519）

- `get_ui_state.character.script`：`asian` / `latin` / `complex` / `mixed` / `''`，Word、Excel、PPT 都有。判定用引擎的 `css.i18n.BreakIterator`（`getScriptType` + `endOfScript` / `beginOfScript`，排版挑字体用的就是它），不在前端写正则。**引擎把 `\t` `\r` `\n`（还有竖制表符）判成 LATIN**，ASCII 数字和半角标点也是 LATIN、空格是 WEAK（r11 实测）：判定前把制表符和换行换成空格（`SCRIPT_NOT_TEXT`），否则制表符后的光标、跨行 / 跨段 / 跨格的中文选区都成了西文或 mixed（PR 2424 评审）。选区：只有一种强书写系统就是它，两种以上是 `mixed`；光标处（或选区全是弱字符）看前面最近的强字符，段首看后面。get_ui_state 每次选区变化都跑，所以**只读有界的文字**（`SCRIPT_READ_CHARS` = 400）：选区不超过 800 字整段读，更长的只读头尾各 400 字，读到两种就是 `mixed`，否则是 `''`（不知道：显示西文、改字体三种一起设）——**不许拿头尾当全体**；Excel 区域至多读 200 格（数字格也读，数字按西文显示，中文配数字是 `mixed`），更多的格不读、直接 `''`；PPT 形状文字同 800 字规则（`textEnds`；形状和单元格上 `goRight` 走不满就一步不走、回 false，Writer 上走到哪停到哪）。光标前后各至多 400 字（截到本段），用到才读，从尾部往前按段跳。不许对整段或整个选区 `getString`（全选 300 页，无界读法单这一项约 16 ms，有界约 5 ms）。纯函数 `scriptKindAt` 在 `tests/lowa-unit/font-script-kind.test.mjs`、`font-script-review.test.mjs` 里测（后者的假 BreakIterator 照引擎实测分类）。
- 工具栏 `shownFont`：`asian` 显示 `fontAsian`（中文选区里中文字体不止一种、读不出时显示占位「字体」，不拿西文顶替），其余显示 `font`（`mixed`/读不出时与原来一样显示西文）；下拉高亮跟它。`applyFont`：`asian` 发 `fontNameAsian`，`latin` 发 `fontNameWestern`（同时设复杂文种），其余照旧 `fontName`（三种一起设）。
- `format_selection` 在 Excel/PPT 分支不再把 `fontNameAsian`/`fontNameWestern` 折成 `fontName`；`sheet_format_cells`、`slide_format_text` 认这两个参数。
- 字体名按宽度省略（`.etb-field-t`），不再按 8 个字截。PDF 没有字体框。
- 回归：`tests/toolbar/font-box-script.test.mjs`；动 `get_ui_state` 的 Impress 分支时，`ppt-interaction-read` / `ui-state-enumeration` 的桩要有 `impressScriptKind`。

## 段落样式框的名字（dev-board#2519）

- 只有 Word 有样式框（`EditorToolbar.vue` 的 `v-if="isWriter"`），PPT/Excel 没有，PDF 走预览不经工具栏。
- 显示顺序：`toolbar.styleNames` 本地化表（`STYLE_NAME_KEYS`，匹配不看空格与大小写）→ 已读到的 `styleList` 里引擎的 DisplayName（不另调引擎）→ 程序名。表里加键要同步 `STYLE_NAME_KEYS`，`tests/toolbar/style-names.test.mjs` 守着。
- 后端导出（`DocxStyleHelper`）的样式名**不改**：`ParagraphTextBody` 叫 "Paragraph Text Body"、表格样式叫 "TableContents"/"TableHeading"，由上面的表显示成「正文」「表格内容」「表格标题」。不要为显示去改导出名：LO 存 docx 时，没有 Word 对应的内置样式（Table Contents 等）按**引擎界面语言**写名字、id 写成 `StyleNN`（zh-CN 引擎存成「表格内容」），编辑器里自己建的表就是这样存的；导出名保持现状，存盘结果才与今天一致。
