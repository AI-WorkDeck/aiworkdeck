<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# LibreOffice 界面语言核查操作说明 / Quick-Check Runbook: Embedded LibreOffice UI Language

> 本文档是 issue #66（嵌入式 LibreOffice 编辑器界面中文化）的现场核查指南。  
> This runbook supports issue #66 (Localize embedded LibreOffice UI to Chinese).

---

## 目的 / Purpose

验证桌面版内嵌的 LibreOffice WASM（LOWA）运行时中，**简体中文（zh-CN）** 是否已作为可选 UI 语言出现在语言设置对话框。这是判断是否需要重新构建包含中文语言资源的 LOWA 包的关键依据。

Verify whether **Simplified Chinese (zh-CN)** is listed as a selectable UI language in the embedded LibreOffice WASM runtime. This determines whether the LOWA bundle already contains Chinese UI resources or needs to be rebuilt with a zh-CN langpack.

---

## 前置条件 / Prerequisites

| 项目 | 要求 |
|---|---|
| AI WorkDeck 桌面版 | 已安装最新发布版（`v0.90.0` 或更高，含 LOWA 运行时） |
| 操作系统 | Windows 10/11 或 macOS 12+ |
| 测试文档 | 任意 `.docx` 文件（含中文内容更易辨认 UI 语言效果） |

---

## 操作步骤 / Steps

### 步骤 1 — 打开含中文内容的 DOCX 文件

1. 启动 AI WorkDeck 桌面版。  
   Launch AI WorkDeck desktop.
2. 通过「打开文件」或拖入工作区的方式打开一份 `.docx` 文档，确保文档在内嵌 LibreOffice 编辑器中渲染（工具栏左上角应显示文件名，而非 AI 聊天界面）。  
   Open a `.docx` document so it renders inside the embedded LibreOffice editor (the file name should appear in the toolbar, not an AI chat panel).

> **提示 / Tip**：没有现成文件时，可用以下方法快速创建：  
> If you don't have a file handy, create one quickly:
> ```
> echo "测试" > test.docx   # or any minimal docx
> ```
> 或在 Word / LibreOffice Writer（非嵌入版）中新建并另存为 .docx。  
> Or create a new file in Word / standalone LibreOffice Writer and save as .docx.

---

### 步骤 2 — 进入语言设置对话框

在内嵌编辑器的菜单栏中依次点击：

**Tools → Options → Language Settings → Languages**

（中文界面下路径可能仍为英文菜单，取决于当前语言包情况。）

Navigate to: **Tools → Options → Language Settings → Languages**

（If menus are in Chinese, the path is **工具 → 选项 → 语言设置 → 语言**）

---

### 步骤 3 — 记录「用户界面语言」下拉列表内容

在 **Languages** 对话框中，找到 **「User Interface」（用户界面）** 下拉框，展开并记录：

In the **Languages** dialog, locate the **User Interface** dropdown and note:

| 观察结果 | 含义 |
|---|---|
| 下拉列表仅含 **English (US)** 或一两种欧洲语言，**无 Chinese / 中文** | 当前 LOWA 构建不含中文 UI 资源（`.res` 文件缺失）；需要重新编译含 `zh-CN` langpack 的 LOWA 包，或实施「自定义 UI 层」方案（见 issue #66 §方案 B） |
| 下拉列表包含 **Chinese (Simplified) / 中文（简体）** | 中文 UI 资源已打包；可直接在此选择并重启内嵌编辑器以验证菜单汉化效果，然后在 issue #66 报告「资源可用」 |
| 下拉列表完全为空 / 对话框无法打开 | LOWA 运行时异常；请在 issue #66 中附上版本号和截图 |

---

### 步骤 4 — 截图并上报

无论结果如何，请在 **issue #66** 中：

Regardless of the outcome, please comment on **issue #66** with:

1. **截图** / Screenshot of the User Interface dropdown (全展开，showing all listed languages).
2. **AI WorkDeck 版本号** / Version number: 在「关于 AI WorkDeck / About AI WorkDeck」中查找。  
   Find it in **Help → About AI WorkDeck**.
3. **操作系统** / OS: Windows 11 22H2 / macOS 14.5 / etc.
4. **发现摘要** / Summary (one line): e.g. `"UI dropdown lists English only"` 或 `"zh-CN present, menus switched to Chinese after restart"`.

---

## 常见问题 / FAQ

**Q：Tools 菜单在哪里？菜单全是英文找不到。**  
A：内嵌 LibreOffice 的菜单栏紧贴编辑区顶部，从左至右依次为 File / Edit / View / Insert / Format / Styles / Table / Tools / Window / Help。如果菜单栏不可见，请尝试点击编辑区后按 `Alt` 键显示菜单。

**Q: Where is the Tools menu? All menus are in English.**  
A: The embedded LibreOffice menu bar sits at the top of the editor area: File / Edit / View / Insert / Format / Styles / Table / Tools / Window / Help. If the menu bar is hidden, click inside the editor then press `Alt` to reveal it.

---

**Q：Options 对话框无法打开（报错或无响应）。**  
A：这本身是一个值得上报的信息。请在 issue #66 中注明「Options 对话框无法打开」并附版本号。

**Q: The Options dialog doesn't open (error or no response).**  
A: This is itself reportable. Comment on issue #66 with "Options dialog failed to open" and include the version number.

---

**Q：我的系统语言是中文，但 LibreOffice 菜单仍然是英文，这正常吗？**  
A：是的，这正是 issue #66 所描述的现象。LOWA 运行时的 UI 语言由其构建时打包的 `.res` 资源文件决定，与操作系统语言无关。系统语言为中文并不意味着编辑器 UI 自动切换。

**Q: My OS is in Chinese but LibreOffice menus are still in English — is that expected?**  
A: Yes, this is exactly the symptom described in issue #66. The LOWA runtime UI language depends on `.res` resource files bundled at build time, independent of OS language. A Chinese OS locale does not automatically translate the editor menus.

---

## 参考 / References

- [issue #66 — 嵌入式 LibreOffice 编辑器界面中文化](https://github.com/AI-WorkDeck/aiworkdeck/issues/66)
- [docs/LIBREOFFICE_MIGRATION_PLAN.md](../LIBREOFFICE_MIGRATION_PLAN.md) — 迁移方案全文 / Full migration RFC
- [docs/i18n/STYLE_GUIDE.md](../i18n/STYLE_GUIDE.md) — 20 语种翻译规范 / 20-locale translation guide
