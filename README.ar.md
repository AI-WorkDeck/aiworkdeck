<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — بيئة المطورين للمحامين. أزل الفوضى. عد إلى القانون." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  كان للمبرمجين بيئة مطورينهم منذ زمن طويل: ملفات وتحرير وبحث وإصدارات وذكاء اصطناعي في نافذة واحدة.<br>
  <strong>يأتي AI WorkDeck بهذه البنية إلى العمل القانوني وكثيف الوثائق</strong> — منظّمًا حسب القضية، كل استنتاج موثّق المصدر، كل تعديل ذكاء اصطناعي يُسلَّم كتغييرات تتبّع أصلية في Word، وقابلًا للقيادة من Claude Code أو Grok Build (Cursor سابقًا) أو Codex عبر MCP محلي.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="تنزيل لسطح المكتب" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="نجمة على GitHub" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="جرّبه في متصفحك" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="أحدث إصدار"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="حالة CI"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>إصدار مجتمعي مجاني · Windows / macOS · <a href="#try-it">عرض محلي: تسجيل دخول تلقائي، دون مفتاح نموذج</a> · <a href="README.md">English</a> · <strong>العربية</strong></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="التقاطات حقيقية دون نماذج مزيفة: Claude Code يقترح تعديلات على اتفاقية توريد عبر MCP، ويعرض AI WorkDeck الاقتراح للمراجعة، وبعد Accept يُفتح الملف نفسه .docx في Microsoft Word مع تغيير تتبّع موقّع Claude Code · MCP." width="100%"></a>
  <br><sub>التقاطات حقيقية: Claude Code ← AI WorkDeck ← Microsoft Word. ▶ <a href="https://youtu.be/pr59V43kZFE">عرض 45 ثانية</a> · <a href="https://workdeck.ai/api/video?id=promo-en">فيلم دقيقتان</a>. القضية خيالية.</sub>
</p>

<a id="quickstart"></a>

## البدء السريع: Claude Code ← خطوط مراجعة Word

1. ثبّت [تطبيق سطح المكتب](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) (macOS / Windows) وافتح مجلد قضية فيه ملفات `.docx`، أو استخدم نزاع التوريد الخيالي في [`demo/seed/en`](demo/seed/en).
2. في **Settings ← External Tool Connections (MCP)** انقر **Turn on** تحت **Local MCP service** وانسخ الرمز (`awdm_...`) فورًا: يظهر مرة واحدة فقط داخل كتل الإعداد الجاهزة.
3. صِل Claude Code:

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

على Windows قد يحتاج Claude Code إلى `cmd /c` قبل `npx` (`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`). يمكنك أيضًا لصق أمر Claude Code المعروض في الإعدادات.

قِيس على v0.95.0 (تطبيق Windows، Claude Code على Mac): جاء أول جواب في نحو 12 ثانية، بما في ذلك تنزيل `npx` الأول. ثم الصق prompt:

| الطلب | ما يحدث |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | يقرأ قضاياك. لا شيء يتغير. |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | يبحث في القضية كلها ويقتبس كل نتيجة مع اسم ملفها. |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | يقرأ وثيقة واحدة ويلخّصها. |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | يستخرج التواريخ والواجبات من الرسائل. |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | يقترح خطوط مراجعة. تنتظر في AI WorkDeck قبولك أو رفضك. |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | يصيغ بندًا واحدًا كإدخال متتبَّع. |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | يراجع المصطلحات المعرّفة؛ لا يغيّر شيء عندما تكون متسقة. |

كل طلب أعلاه شُغّل في Claude Code مقابل القضية التجريبية على 0.95.0. الوكيل يقترح فقط. يظهر الاقتراح كشارة على الملف وشريط أعلى الوثيقة المفتوحة؛ لا يتغير الملف إلا عندما تنقر **Accept and apply as tracked changes**. ثم يعرض Word كل تعديل كتغيير تتبّع موقّع `Claude Code · MCP`.

كل اقتراح مرتبط بإصدار الملف الذي صُنع عليه. بعد قبولك واحدًا، يظهر اقتراح أقدم لنفس الملف كـ **Outdated** ولا يمكن إلا رفضه؛ اطلب من جديد للحصول على جديد.

## لماذا بيئة مطورين

**صندوق دردشة الذكاء الاصطناعي هو سطر الأوامر في عصر الذكاء الاصطناعي.** القضية الكبيرة تعني مئات الوثائق وأشهرًا من العمل وأشخاصًا عدة. المحامون، مثل المبرمجين، يعملون في النص — أكوام ملفات، مسودة بعد مسودة، استشهادات للتحقق في كل مكان. وهم يستحقون بنية خاصة بهم أيضًا.

| صندوق الدردشة | AI WorkDeck |
|---|---|
| تبدأ من الصفر كل مرة | السياق يعيش مع القضية |
| تلصق المواد واحدة واحدة | يقرأ الذكاء الاصطناعي ملف القضية ويحرّر الوثائق |
| تنسخ الأجوبة قطعة قطعة | كل خطوة تترك سجلًا |

سؤال سريع فقط؟ انتقل إلى وضع الدردشة. للحجة الأطول، اقرأ [أطروحتنا ←](WHY.md)

## ماذا يفعل

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="تحرير الذكاء الاصطناعي معروض كتغييرات تتبّع أصلية في Word في اتفاقية توريد إنجليزية، كلٌّ مع زرّي Accept و Reject">
      <p><strong>يكتب الذكاء الاصطناعي تغييرات تتبّع أصلية.</strong> تُجرى التعديلات داخل محرر LibreOffice WASM مدمج وتُكتب كخطوط مراجعة دقيقة وحقيقية <code>w:ins</code> / <code>w:del</code> — دون الكتابة الصامتة فوق الملف أبدًا.</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="لوحة Review Sources تربط استنتاجات تقرير خطر الإخلال بمقاطع عبر وثائق القضية">
      <p><strong>كل استنتاج يبقى مرتبطًا بمصدره.</strong> انقر استشهادًا لتصل إلى المقطع الداعم؛ الروابط المعدّلة أو اليتيمة يُعلَّم عليها تلقائيًا.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="خط زمني لإصدارات المشروع مدعوم بـ Git على اليسار ومقارنة عقود على مستوى البند في المحرر">
      <p><strong>تاريخ مدعوم بـ Git ومقارنة وثائق.</strong> تفرّع اتفاقية، افحص الفروق على مستوى البند، وادمج الإصدارات بإثبات على مستوى الفقرة بدل <code>Final_v7_FINAL.docx</code>.</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="سوق داخل التطبيق يعرض Skills وإضافات وخوادم MCP">
      <p><strong>يتوسع بـ Skills وإضافات والتقاط ميداني.</strong> ثبّت ألواح ويب معزولة وأدوات Java و Skills بنقرة واحدة — أو اقرن مرافق iOS لتصنيف صور ومقاطع الموقع حسب التاريخ. الإدراجات المدفوعة تكسب المؤلفين 70% من البيع كأرصدة (<a href="https://workdeck.ai/en/legal/terms#marketplace">شروط الخدمة، القسم 6</a>).</p>
    </td>
  </tr>
</table>

<sub>كل اللقطات تستخدم قضايا تجريبية خيالية. الواجهة تُشحن بـ 20 لغة.</sub>

## كيف يعمل اتصال MCP

يشغّل AI WorkDeck خادم [Model Context Protocol](https://modelcontextprotocol.io) على الحلقة المحلية فقط (`http://127.0.0.1:5269/mcp`). يقرأ وكيلك القضية و**يقترح** تعديلات `.docx`؛ لا يكتب الملف نفسه أبدًا.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="تنفيذ وثائق MCP محلي: عملاء MCP يقترحون مراجعات منظّمة إلى AI WorkDeck، الذي يتحقق من التطابقات الفريدة ويصفّ التعديلات ل Accept/Reject بشري ك تغييرات تتبّع أصلية في Word." width="100%">
  </picture>
</p>

العملاء الذين يتكلمون HTTP يمكنهم تجاوز الجسر: `claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"`. إعدادات Grok Build (Cursor سابقًا) و Codex و Windsurf و Zed و Cline و Claude Desktop في [دليل خادم MCP ←](docs/mcp-server.md)

## دروس فيديو

دقيقتان، مهمة واحدة — 19 حلقة قصيرة على [الموقع](https://workdeck.ai/en/videos). الدروس بالصينية حاليًا.

## جرّبه

**عرض محلي مصادَق (دون مفتاح نموذج أو تسجيل يدوي).** مع تشغيل Docker و JDK 21 و Maven 3 و Node 20+ و Chrome/Edge مثبتة، شغّل من نسخة المصدر:

```bash
./scripts/quickstart.sh
```

ينشئ الأمر حساب عرض معزولًا ويفتح تلقائيًا أربع وثائق قضية خيالية في ملف متصفح مخصص. عرض Docker المجهول تقاعد؛ الأكواد الموجودة محفوظة. مدخل Docker مصادَق مخطط لـ 0.95.1. راجع [البدء](docs/getting-started.md).

## الترخيص والإدارة

الكيون هو **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. نفس الكيان يشغّل العروض المحلية والدولية. الترخيص التجاري يغطي كود الكيون؛ المكونات التابعة تحتفظ بشروطها. راجع [AGPL-3.0-or-later](legal/LICENSE)، [الترخيص التجاري](legal/COMMERCIAL-LICENSE.md)، [المكونات التابعة](legal/THIRD-PARTY-COMPONENTS.md)، [العلامات التجارية](legal/TRADEMARKS.md).