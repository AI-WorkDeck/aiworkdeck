---
eyebrow: Legal
effective: Effective 2026-12-22 · แก้ไขข้อมูลบริษัทเมื่อ 2026-11-16
contents: Contents
---

# Privacy Policy

This policy explains how  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) collects, uses, stores and discloses personal information when you use the AI WorkDeck website and desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then Alibaba Cloud Model Studio and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- เอกสาร โครงการ และประวัติการทำงานบนเดสก์ท็อปเก็บอยู่ในอุปกรณ์ เมื่อเรียก AI แพลตฟอร์ม ข้อความ ส่วนของไฟล์ รูปภาพและบริบทที่จำเป็นจะผ่านเกตเวย์จีนไปยัง Model Studio การเก็บในเครื่องไม่ได้แปลว่าคำขอไม่ผ่านเซิร์ฟเวอร์ของเรา
- **Six platform-sourced services do pass through our servers** (text recognition, web search, company registry data, securities and financial data, statute and case law search, meeting transcription): we buy from the vendor on your behalf so you need no key of your own, and the content each call requires is relayed through us to that vendor. **All six vendors are inside mainland China, so this tier involves no cross-border transfer.** Only meeting audio is held briefly on our side, and it is deleted once transcription finishes. Any of them can be switched to your own key or turned off. See clauses 2, 6, 7 and 8.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). There is no third-party analytics, advertising or tracking code, and web fonts are self-hosted, so no request goes to a third party.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off.
- การเชื่อมต่อปักกิ่งไม่ได้หมายความว่าการอนุมานทั้งหมดเกิดในจีนแผ่นดินใหญ่ พื้นที่ประมวลผลขึ้นกับข้อมูลการติดตั้งโมเดลที่เลือก โมเดล China Elastic Zone อาจประมวลผลนอกจีนแผ่นดินใหญ่ การเข้าถึงเว็บไซต์จากต่างประเทศยังผ่านโหนดแคชสิงคโปร์
- **To exercise your rights** (access, correction, deletion, account closure, withdrawal of consent), write to . We respond within fifteen working days.

## 1. Who we are {#controller}

ผู้ควบคุมข้อมูล: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) จัดตั้งในกรุงปักกิ่ง ประเทศจีน รหัสเครดิตสังคมแบบรวม: 911101053483482356 ที่อยู่จดทะเบียน: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China ติดต่อ: [[support.email]]

For anything concerning personal information protection, contact . The same address reaches the person responsible for personal information protection.

This policy covers the AI WorkDeck website, desktop application, Office add-ins and related services. It exists in Chinese and English; in the event of any discrepancy, the Chinese version prevails.

## 2. What we collect {#collect}

We collect on a "no more than needed" basis. The table sets out what we collect, why, and on what basis.

| Context | Information | Purpose | Basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Necessary to enter into and perform the contract |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Necessary to perform the contract |
| Password storage | Salted scrypt hash only | Verify your password | Necessary to perform the contract |
| Top-ups and payments | Order number, WeChat Pay transaction ID, payer WeChat openid, amount, status, timestamps | Take payment, reconcile, handle refunds and disputes | Contract + legal obligation (tax and bookkeeping) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Necessary to perform the contract |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application | Necessary to perform the contract |
| AI credit | ข้อมูลรับรองการเรียกแบบจำกัดสิทธิ์ สิทธิ์บัญชี โมเดล ปริมาณการใช้และรายการชำระบัญชี | Provision and meter your AI credit | Necessary to perform the contract |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Necessary to perform the contract |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a conversation sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (can be switched off) |
| Platform-sourced external services | The content each call requires (the image to recognize, a search query, a company name, a ticker, a search term, meeting audio), plus one ledger entry containing no content (service, quantity, amount, timestamp) | Call the vendor on your behalf and meter the usage | Necessary to perform the contract (your call is the request) |
| Server logs | Timestamp, request path, status code, IP address | Security, troubleshooting, attack mitigation | Reasonably necessary security maintenance + legal obligation |
| การซิงก์คลังความรู้ของทีม/สำนักงาน (Team Vault) | โน้ต Markdown ไฟล์แนบ และชื่อไฟล์/โฟลเดอร์ที่สมาชิกใส่ไว้ในคลังความรู้ของทีมหรือสำนักงาน; บัญชี ID ของผู้เขียนและเวลาของทุกเวอร์ชัน; สถานะการล็อกโฟลเดอร์ | ซิงก์คลังความรู้ระหว่างสมาชิกทีม เก็บประวัติเวอร์ชันและย้อนกลับได้ และบังคับใช้การล็อกโฟลเดอร์ | Necessary to enter into and perform the contract |
| บอร์ดปริมาณงานของทีม (ไม่บังคับ) | ต่อสมาชิกต่อวัน: จำนวนนาทีที่ใช้งาน จำนวนครั้งที่เปิดแอป จำนวนรอบสนทนา AI จำนวนการเรียกเครื่องมือ AI จำนวนการแก้ไขโดย AI และด้วยตนเอง จำนวนโครงการที่สร้าง จำนวนงานที่ยังไม่มอบหมาย ต่อโครงการ: จำนวนนาที รอบ AI และการแก้ไข โดยมีชื่อโครงการเฉพาะเมื่อทีมเปิด "แชร์ชื่อโครงการ" (มิฉะนั้นเป็นรหัสนิรนาม) | แสดงบอร์ดปริมาณงานแก่ผู้จัดการทีมและสำนักงาน | Necessary to enter into and perform the contract |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device. **When you hand a specific piece of content to a specific external service** (an image to text recognition, a recording to transcription): we then relay the part of it that the call requires to the vendor. Apart from meeting audio held briefly, we retain none of it (see clauses 6 and 8);
- บทสนทนาเดสก์ท็อปผ่านเกตเวย์จีนเมื่อเรียก AI แพลตฟอร์ม แต่บันทึกและบัญชีเรียกเก็บเงินไม่เก็บเนื้อหา การเก็บและลบบทสนทนาส่วนเสริมเป็นไปตามข้อ 6 และ 8
- Sensitive personal information such as phone numbers, ID numbers, facial images or fingerprints;
- Location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK.

We do not use any of your content to train models, and we do not sell personal information.

## 4. Cookies {#cookies}

The site sets one cookie:

| ชื่อ | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax | 30 days |

This cookie is strictly necessary for signing in and cannot be disabled while staying signed in. We use no analytics, advertising or cross-site tracking cookies. Web fonts are bundled into the site at build time, so loading a page makes no font request to any third party.

You can delete the cookie in your browser; the effect is the same as signing out.

## 5. How we use it {#use}

- Running the service: identifying accounts, checking entitlements, settling charges, delivering what you bought;
- Security: spotting anomalous sign-ins and abuse, rate limiting, mitigating attacks, diagnosing faults;
- Improving the product: aggregate statistics from anonymous telemetry showing which features get used and where people drop off;
- Legal obligations: keeping records required by tax, accounting and cybersecurity rules;
- Communicating with you: service changes, security incidents, changes to the terms.

We do not use the information for anything else. If we ever need to, we will ask for your consent separately. We do not carry out automated decision-making, and we do not use personal information for targeted messaging or differential pricing.

## 6. Disclosure and third parties {#third-parties}

> AI ของแพลตฟอร์มเว็บไซต์จีน (แชตเดสก์ท็อป ส่วนเสริม Office/WPS และการร่าง Skill ด้วย AI) ส่งผ่านเซิร์ฟเวอร์ AI WorkDeck ในจีนไปยังจุดเชื่อมต่อปักกิ่งของ Alibaba Cloud Model Studio และผู้ให้บริการโมเดลจริง บัญชีเรียกเก็บเงินของเกตเวย์บันทึกบัญชีผู้ใช้ โมเดล ปริมาณการใช้และค่าใช้จ่าย ไม่บันทึกเนื้อหาที่ส่งต่อ กฎการเก็บบทสนทนาส่วนเสริมและ Skill เดิมยังคงใช้ Model Studio และผู้ให้บริการอนุมานมีนโยบายการเก็บรักษา การฝึกและพื้นที่ประมวลผลของตนเอง กฎเกตเวย์ของเราไม่รับประกันว่าบุคคลที่สามจะไม่เก็บข้อมูล ข้อมูลการติดตั้งโมเดล: https://help.aliyun.com/zh/model-studio/beijing-access-information

We do not provide your personal information to third parties except as follows:

| Recipient | Information | Purpose | Location |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Order number, amount, item description | Collect payment, refunds, reconciliation | Mainland China |
| Alibaba Cloud Model Studio และผู้ให้บริการโมเดลจริง | คำถามปัจจุบัน ประวัติสนทนาที่จำเป็น ส่วนของไฟล์และรูปภาพ | การอนุมานโมเดล การวัดปริมาณใช้และการชำระบัญชี | เชื่อมต่อปักกิ่ง พื้นที่ประมวลผลตามการติดตั้งโมเดล และอาจอยู่นอกจีนแผ่นดินใหญ่ |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud Computing Ltd. | Server and network-level technical data | Hosting and network acceleration | Mainland China + Singapore node |
| Alibaba Cloud (Tingwu) | Your meeting audio and its transcript | Speech transcription and speaker separation | Mainland China |
| Alibaba Cloud (OCR) | The image you submit for recognition | Image text recognition | Mainland China |
| Bocha (web search) | Your search query | Return web search results | Mainland China |
| Qichacha | The company name or unified social credit code you look up | Return company registry data | Mainland China |
| Tushare | The ticker and fields you query | Return securities and financial data | Mainland China |
| PKULaw | Your statute and case law search term | Return statute and case law results | Mainland China |

> **How the six platform-sourced services flow.** The last six rows are the vendors behind the "platform-sourced" tier: we buy from them on your behalf, so you need no key of your own, and the content each call requires is relayed to the vendor through our servers and metered against your balance. **All six are inside mainland China**, so this tier involves no cross-border transfer. We do not log, store or train on what we relay; the sole exception is meeting audio, which is held briefly in our object storage so the transcription service can read it and is deleted once that finishes (see clause 8). Any of them can be switched, under Settings → Platform Services in the desktop app, to your own key (the app then talks to that vendor directly, bypassing us) or turned off entirely.

> AI ของแพลตฟอร์มเว็บไซต์จีน (แชตเดสก์ท็อป ส่วนเสริม Office/WPS และการร่าง Skill ด้วย AI) ส่งผ่านเซิร์ฟเวอร์ AI WorkDeck ในจีนไปยังจุดเชื่อมต่อปักกิ่งของ Alibaba Cloud Model Studio และผู้ให้บริการโมเดลจริง บัญชีเรียกเก็บเงินของเกตเวย์บันทึกบัญชีผู้ใช้ โมเดล ปริมาณการใช้และค่าใช้จ่าย ไม่บันทึกเนื้อหาที่ส่งต่อ กฎการเก็บบทสนทนาส่วนเสริมและ Skill เดิมยังคงใช้ การเชื่อมต่อปักกิ่งไม่ได้หมายความว่าการอนุมานทั้งหมดเกิดในจีนแผ่นดินใหญ่ พื้นที่ประมวลผลขึ้นกับข้อมูลการติดตั้งโมเดลที่เลือก โมเดล China Elastic Zone อาจประมวลผลนอกจีนแผ่นดินใหญ่ การเข้าถึงเว็บไซต์จากต่างประเทศยังผ่านโหนดแคชสิงคโปร์

**การตรวจหาอัปเดตของแอป** เมื่อเลือกเว็บไซต์แล้ว แอปเดสก์ท็อปจะดาวน์โหลดรายการอัปเดต (manifest) ที่มีลายเซ็นเป็นระยะ และเมื่อมีเวอร์ชันใหม่กว่า จะดาวน์โหลดแพ็กเกจอัปเดตหรือตัวติดตั้งที่ตรงกัน ทุกสิ่งที่ดาวน์โหลดจะได้รับการตรวจสอบด้วยกุญแจสาธารณะที่ฝังอยู่ในแอปและค่าแฮชในรายการอัปเดตก่อนใช้งาน คำขอเหล่านี้ใช้ดึงไฟล์เท่านั้น ไม่มีการอัปโหลดข้อมูลเอกสาร โครงการ หรือบัญชี และเซิร์ฟเวอร์จะเห็นที่อยู่ IP ของคุณและเวลาที่ส่งคำขอ โฮสต์ที่ใช้: แหล่งอัปเดตของเรา [[web.host]] (พาธ /update/desktop/) และการดาวน์โหลด GitHub Release บน github.com (GitHub จะเปลี่ยนเส้นทางไปยังโฮสต์จัดเก็บไฟล์ของตนเพื่อให้ดาวน์โหลด) เว็บไซต์จีนจะลองแหล่งอัปเดตของเราก่อนแล้วจึงลอง GitHub ส่วนเว็บไซต์สากลจะลอง GitHub ก่อน และ**หากเชื่อมต่อ GitHub ไม่ได้ (เช่น ในเครือข่ายจีนแผ่นดินใหญ่) จะเปลี่ยนไปใช้แหล่งอัปเดตของเรา** ซึ่งให้ไฟล์ที่มีลายเซ็นชุดเดียวกัน บิลด์แบบคลีน (clean build) ใช้เฉพาะแหล่งอัปเดตที่ระบุไว้ในตัวติดตั้ง และอินสแตนซ์ที่แยกไว้ (เช่น เมื่อตั้งค่า AWD_HOME) จะไม่ตรวจหาอัปเดต

**กล่องจดหมายคำสั่งประจำบนมือถือ (รีเลย์สดในหน่วยความจำเท่านั้น ไม่เก็บบนคลาวด์).** เมื่อคุณดูหรือดำเนินการกับรายการคำสั่งประจำจากมือถือ คำขอจะผ่านในหน่วยความจำไปยังแบ็กเอนด์คลาวด์ของส่วนเสริมที่มีอยู่ของเรา (addin.aiworkdeck.com / addin.workdeck.ai) แล้วไปยังเดสก์ท็อปของคุณที่ออนไลน์อยู่ ซึ่งจะส่งคืนสรุปรายงานและดำเนินการตามการตัดสินใจของคุณในเครื่อง ไม่มีสิ่งใดถูกบันทึกลงฐานข้อมูลบนคลาวด์ ดิสก์ หรือบันทึกเหตุการณ์

**พูดคุยกับผู้ช่วยและดูคำสั่งประจำจากมือถือ (รีเลย์สด ไม่เก็บบนคลาวด์).** เมื่อคุณดูผู้ช่วยและสถานะของคำสั่งประจำบนโทรศัพท์ หรือสนทนากับผู้ช่วย สิ่งที่คุณพูด คำตอบของผู้ช่วย ชื่อ เนื้อหา ชื่อคดี ความคืบหน้า และค่าใช้จ่ายของผู้ช่วยและคำสั่งประจำ รวมถึงชื่อไฟล์ที่กำลังดำเนินการ จะถูกรีเลย์สดผ่านคลาวด์ของเราระหว่างโทรศัพท์ของคุณกับคอมพิวเตอร์ของคุณที่ออนไลน์อยู่ในขณะนั้น การสนทนาถูกประมวลผลโดยคอมพิวเตอร์ของคุณและบันทึกไว้บนเครื่องนั้น คลาวด์รีเลย์เฉพาะในหน่วยความจำ และไม่เขียนลงฐานข้อมูล ไม่เก็บลงดิสก์ และไม่บันทึกเนื้อหา เมื่อคอมพิวเตอร์ของคุณออฟไลน์ โทรศัพท์ของคุณจะแสดงเพียงว่าออฟไลน์

โปรไฟล์และความทรงจำของผู้ช่วยจะบันทึกไว้บนคอมพิวเตอร์ของคุณเท่านั้น เมื่อคุณสนทนากับผู้ช่วยนั้น หรือเมื่อผู้ช่วยดำเนินการตามคำสั่งประจำ ข้อมูลเหล่านี้จะถูกส่งเป็นบริบทไปยังโมเดล AI ที่คุณเลือก

We may also disclose information where the law requires: cooperating with judicial or administrative authorities, where necessary to protect the public interest or someone's vital interests, or where you have made the information public yourself. In a merger, division or transfer of assets we will transfer personal information along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy or seek your consent afresh.

## 7. Transfers outside mainland China {#cross-border}

Given the architecture described above, your information is transferred outside mainland China in the following cases:

- การเชื่อมต่อปักกิ่งไม่ได้หมายความว่าการอนุมานทั้งหมดเกิดในจีนแผ่นดินใหญ่ พื้นที่ประมวลผลขึ้นกับข้อมูลการติดตั้งโมเดลที่เลือก โมเดล China Elastic Zone อาจประมวลผลนอกจีนแผ่นดินใหญ่ การเข้าถึงเว็บไซต์จากต่างประเทศยังผ่านโหนดแคชสิงคโปร์
- Downloading a desktop installer sends your request to GitHub, Inc. in the United States;
- เมื่อเชื่อมต่อแหล่งอัปเดตของเราไม่ได้ แอปเดสก์ท็อปจะดึงไฟล์อัปเดตที่มีลายเซ็นชุดเดียวกันจาก GitHub, Inc. ในสหรัฐอเมริกา
- Visitors outside mainland China are served by a cache node in Singapore, which fetches from the origin server in Beijing.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> คีย์ส่วนตัวใช้เส้นทางและนโยบายของผู้ให้บริการที่ตั้งค่าไว้ โมเดลที่ทำงานในเครื่องทั้งหมดประมวลผลบนอุปกรณ์ โปรดดูพื้นที่ประมวลผลจากข้อมูลการติดตั้งโมเดล ไฟล์ติดตั้งยังแจกจ่ายผ่าน GitHub

As required by the Personal Information Protection Law, we tell you separately the name and contact details of each overseas recipient, the purpose and method of processing, the categories of information involved and how to exercise your rights against that recipient, and we obtain your separate consent. You may withdraw that consent at any time; we will then stop the corresponding transfer, though the related features will no longer work.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Category | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of closure |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger and invoicing records | At least 10 years from completion of the transaction (Article 29 of the Detailed Rules for the Implementation of the Tax Collection and Administration Law); closing your account does not shorten this |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Content relayed for platform-sourced calls | Not retained. It passes through our servers only while that call is being made |
| Meeting audio files | Deleted by the program as soon as transcription finishes or the task fails; a 24-hour lifecycle rule on the object storage clears anything missed. The transcript is not kept on our side once returned to the desktop app |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 6 months (Article 21 of the Cybersecurity Law requires no less than 6 months) |
| การซิงก์คลังความรู้ของทีม/สำนักงาน (Team Vault) | เก็บไว้ตราบเท่าที่ทีมหรือสำนักงานยังคงอยู่ ไฟล์ที่ถูกลบและเวอร์ชันก่อนหน้าจะเก็บเป็นประวัติเพื่อให้กู้คืนได้ เนื้อหาที่สมาชิกเขียนยังคงอยู่ในคลังของทีมแม้สมาชิกนั้นออกจากทีม ติดต่อเราเพื่อลบคลังความรู้ทั้งหมดของทีมหรือสำนักงาน เนื้อหาในคลังจะถูกส่งไปยังโมเดล AI เฉพาะเมื่อสมาชิกใช้ฟีเจอร์ AI ที่อ่านเนื้อหานั้น (เช่น หน่วยความจำของทีมในแชต AI) และเราไม่นำไปใช้ฝึกโมเดล |
| บอร์ดปริมาณงานของทีม (ไม่บังคับ) | จะไม่รับข้อมูลใดจนกว่าผู้ดูแลสำนักงาน (ทีมที่ไม่อยู่ในสำนักงาน: ผู้ดูแลทีม) จะเปิดบอร์ด เมื่อเปิดแล้วเดสก์ท็อปส่งย้อนหลังได้สูงสุด 30 วัน เมื่อปิด ข้อมูลจะถูกซ่อนแต่ยังเก็บไว้ เก็บไว้ตราบที่ทีมยังอยู่ หากทีมย้ายไปสำนักงานอื่น ประวัติจะย้ายตามไป และผู้ดูแลทีมสำนักงานใหญ่ของสำนักงานนั้นจะเห็นได้ เมื่อสมาชิกลบบัญชี ข้อมูลของสมาชิกจะถูกทำให้เป็นนิรนามทันที ทีมจะเหลือเพียงยอดรวมแบบไม่ระบุตัวตน และสามารถติดต่อเราเพื่อขอลบได้ |

**ไฟล์สำรองที่ถูกลบ** เมื่อคอมพิวเตอร์ของคุณซิงค์การลบไฟล์ไปยังคลาวด์แล้ว สำเนาบนคลาวด์จะถูกเก็บไว้ต่ออีกไม่เกิน 30 วัน เผื่อกรณีที่ต้องกู้คืน ระหว่างนี้สำเนาจะไม่แสดงบนโทรศัพท์ของคุณและไม่นับรวมในพื้นที่คลาวด์ที่คุณใช้ไป เมื่อครบกำหนดจะเริ่มลบออก และหากลบไม่สำเร็จจะลองใหม่ต่อไป หากคุณปิดการสำรองไฟล์บนคลาวด์ ลบทั้งโครงการ หรือลบบัญชี จะไม่มีระยะเวลาเก็บนี้และจะเริ่มล้างข้อมูลทันที

**ประวัติโครงการในข้อมูลสำรองบนคลาวด์** เมื่อปิดประวัติเวอร์ชันของโครงการ (ซึ่งจะลบประวัติของโครงการนั้น) หรือลบโครงการ สำเนาประวัติของโครงการนั้นจะถูกลบออกจากข้อมูลสำรองบนคลาวด์ด้วย (หากออฟไลน์อยู่ จะลบเมื่อเชื่อมต่อครั้งถัดไป) ส่วนสำเนาในข้อมูลสำรองที่เข้ารหัสบนเซิร์ฟเวอร์ของเราจะหมดอายุภายใน 28 วัน

Beyond these periods we delete or anonymise. Where the law requires longer, the law governs.

## 9. How we protect it {#security}

- In transit: HTTPS is enforced site-wide;
- Passwords: stored as salted scrypt hashes — we cannot recover your original password;
- Account keys: only the hash and prefix are stored; the plaintext is shown to you once at generation and then exists nowhere in our systems;
- Model keys: stored encrypted;
- Access control: production access is limited to those who need it;
- Durability: financial data is written transactionally and backed up regularly.

No system is perfectly secure. If personal information is leaked, altered or lost in a way that may harm you, we will take remedial action immediately and notify you and the competent authorities as the law requires.

## 10. Your rights {#rights}

Under the Personal Information Protection Law you have the following rights over the personal information we handle:

- **Access and copy** — find out what we hold about you and obtain a copy;
- **Correct and supplement** — have inaccurate or incomplete information fixed; account details can also be edited yourself;
- **Delete** — where the purpose is fulfilled, you withdraw consent, or we have processed unlawfully;
- **Portability** — have your information transferred to another handler you designate, where it meets the conditions set by the national cyberspace authority;
- **Withdraw consent** — for anything processed on the basis of consent, such as telemetry and cross-border transfers;
- **Restrict or object** — ask us to limit or refuse particular processing;
- **Explanation** — ask us to explain this policy and our processing rules;
- **Close your account** — at any time, after which we handle your information as set out in clause 8.

How to exercise them: edit your details and revoke account keys yourself in your account; for anything else, write to  identifying your account and what you want. We may ask you to verify your identity first. We respond within fifteen working days, and will explain if a complex request needs longer.

A close relative of a deceased user may exercise rights of access, copying, correction and deletion over that user's relevant personal information, unless the user arranged otherwise during their lifetime.

## 11. Minors {#minors}

The Service is aimed at professionals and is not offered to children under 14. We do not knowingly collect children's personal information. If we find we have collected it without prior guardian consent, we will delete it promptly.

Guardians who become aware of such a case can reach us at .

## 12. Changes to this policy {#changes}

We may revise this policy. For substantive changes to purposes, methods or categories of information, we will notify you by website announcement or email before they take effect, and will seek fresh consent where the law requires it.

Earlier versions are available on request by email.

## 13. Contact and complaints {#contact}

For any question, comment or complaint about this policy or our handling of personal information, write to . We reply within fifteen working days.

If you believe our processing has harmed your rights and our reply does not resolve it, you may also complain to the local cyberspace, telecommunications, public security or market regulation authorities, or pursue the dispute resolution route set out in the Terms of Service.
