---
name: acme-letter-check
display_name: 顶点信函检查
name_en: Acme letter check
description: 发出信函前检查收件人、日期和附件。
description_en: Checks recipient, date and enclosures before a letter goes out.
version: 1.0.0
languages: [zh-CN, en-US]
triggers: [检查信函, 信函检查]
triggers_en: [check this letter, letter check]
---

# 信函检查 / Letter check

Read the letter that is open. Report, in the language of the user:

1. Recipient: name and address are complete and the same everywhere.
2. Date: there is one, and it is not in the past by more than a week.
3. Enclosures: each one named in the text is in the list at the end.

Name the paragraph for every problem. Do not change the letter unless the user asks for it.
