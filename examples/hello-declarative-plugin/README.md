# hello-declarative-plugin

## 中文说明

`hello-declarative-plugin` 是一个**纯声明式插件示例**（无需编写 Java 代码），通过 `manifest.json` 声明模板、排版样式配置和插件设置项。

### 国际化（l10n）

`manifest.json` 中的 `%name%`、`%desc%`、`%tpl.poa%`、`%profile.compact%`、`%set.firm%`、`%set.autoNumber%` 占位符会自动映射到 `l10n/zh-CN.json` 和 `l10n/en-US.json` 中对应的本地化文案。

### 插件贡献项

- **模板（`contributes.templates`）**：`poa`（`templates/power-of-attorney.md`，民事诉讼一般授权委托书骨架）
- **样式配置（`contributes.styleProfiles`）**：`compact`（`profiles/compact.json`）
- **设置项（`settings`）**：`firmName`（字符串，默认 `""`）、`autoNumber`（布尔设置项，清单中默认值为字符串 `"true"`）。这些设置仅用于演示声明与存储，本示例不会用它们填充模板或生成编号。

### 安装方式

将 `examples/hello-declarative-plugin/` 目录复制到 AI WorkDeck 插件目录并重启应用即可加载：

- 打包版桌面应用默认目录：`~/.aiworkdeck/plugins/`
- 从 `backend/` 启动的开发模式默认目录：仓库根目录下的 `backend/plugins/`（除非另有配置）

更多详情请参阅 [PLUGIN_SPEC.md](../../docs/PLUGIN_SPEC.md) 或 [plugin-guide.md](../../docs/plugin-guide.md)。

---

## English

`hello-declarative-plugin` is a **purely declarative plugin example** (no Java required) that contributes a document template, a style profile, and user settings via `manifest.json`.

### Localization (l10n)

Placeholder keys in `manifest.json` (`%name%`, `%desc%`, `%tpl.poa%`, `%profile.compact%`, `%set.firm%`, `%set.autoNumber%`) resolve automatically against `l10n/en-US.json` and `l10n/zh-CN.json`.

### Contributions

- **Template (`contributes.templates`)**: `poa` (`templates/power-of-attorney.md`)
- **Style Profile (`contributes.styleProfiles`)**: `compact` (`profiles/compact.json`)
- **Settings (`settings`)**: `firmName` (`string`, defaults to `""`), `autoNumber` (`boolean` setting whose manifest default is the string `"true"`). These settings demonstrate declaration and storage; the example does not use them to fill the template or generate numbering.

### Installation

Copy `examples/hello-declarative-plugin/` into your AI WorkDeck plugins directory and restart the application:

- Packaged desktop default: `~/.aiworkdeck/plugins/`
- Development started from `backend/`: `backend/plugins/` relative to the repository root (unless configured otherwise)

See [PLUGIN_SPEC.md](../../docs/PLUGIN_SPEC.md) or [plugin-guide.md](../../docs/plugin-guide.md) for the full plugin contract.