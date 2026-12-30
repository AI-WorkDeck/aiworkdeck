---
eyebrow: Legal
effective: Effective 2026-12-22 · Maklumat syarikat disemak 2026-11-16
contents: Contents
---

# Dasar Privasi

This policy explains how  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) collects, uses, stores and discloses personal information when you use the AI WorkDeck website and desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then Alibaba Cloud Model Studio and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- Dokumen, projek dan sejarah kerja desktop kekal pada peranti anda. Apabila AI platform dipanggil, teks, petikan fail, imej dan konteks yang diperlukan melalui gerbang China ke Model Studio. Penyimpanan setempat tidak bermakna permintaan memintas pelayan kami.
- **Six platform-sourced services do pass through our servers** (text recognition, web search, company registry data, securities and financial data, statute and case law search, meeting transcription): we buy from the vendor on your behalf so you need no key of your own, and the content each call requires is relayed through us to that vendor. **All six vendors are inside mainland China, so this tier involves no cross-border transfer.** Only meeting audio is held briefly on our side, and it is deleted once transcription finishes. Any of them can be switched to your own key or turned off. See clauses 2, 6, 7 and 8.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). There is no third-party analytics, advertising or tracking code, and web fonts are self-hosted, so no request goes to a third party.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off.
- Akses Beijing tidak bermakna semua inferens berlaku di tanah besar China. Lokasi pemprosesan mengikut penempatan model dipilih; model China Elastic Zone mungkin memproses di luar tanah besar China. Akses laman dari luar negara masih melalui nod cache Singapura.
- **To exercise your rights** (access, correction, deletion, account closure, withdrawal of consent), write to . We respond within fifteen working days.

## 1. Who we are {#controller}

Pengawal data: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), ditubuhkan di Beijing, China. Kod kredit sosial bersepadu: 911101053483482356. Alamat berdaftar: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Hubungan: [[support.email]].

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
| AI credit | Kelayakan panggilan terhad, kebenaran akaun, model, penggunaan dan rekod penyelesaian | Provision and meter your AI credit | Necessary to perform the contract |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Necessary to perform the contract |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a conversation sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (can be switched off) |
| Platform-sourced external services | The content each call requires (the image to recognize, a search query, a company name, a ticker, a search term, meeting audio), plus one ledger entry containing no content (service, quantity, amount, timestamp) | Call the vendor on your behalf and meter the usage | Necessary to perform the contract (your call is the request) |
| Server logs | Timestamp, request path, status code, IP address | Security, troubleshooting, attack mitigation | Reasonably necessary security maintenance + legal obligation |
| Penyegerakan peti pengetahuan pasukan/firma (Team Vault) | Nota Markdown, lampiran dan nama fail/folder yang diletakkan oleh ahli dalam peti pasukan atau firma; ID akaun pengarang dan masa bagi setiap versi; kunci folder | Menyegerakkan peti antara ahli pasukan, menyimpan sejarah versi dan membenarkan pemulihan, menguatkuasakan kunci folder | Necessary to enter into and perform the contract |
| Papan beban kerja pasukan (pilihan) | Bagi setiap ahli dan hari: minit aktif, kali aplikasi dibuka, giliran AI, panggilan alat AI, bilangan suntingan AI dan manual, projek dicipta, tugasan belum ditetapkan; bagi setiap projek: minit, giliran AI dan suntingan, dengan nama projek hanya jika pasukan berkongsi nama projek (jika tidak, kod tanpa nama) | Memaparkan papan beban kerja kepada pengurus pasukan dan firma | Necessary to enter into and perform the contract |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device. **When you hand a specific piece of content to a specific external service** (an image to text recognition, a recording to transcription): we then relay the part of it that the call requires to the vendor. Apart from meeting audio held briefly, we retain none of it (see clauses 6 and 8);
- Perbualan desktop melalui gerbang China apabila AI platform dipanggil; log dan lejar bil tidak menyimpan kandungannya. Penyimpanan serta pemadaman perbualan tambahan mengikut fasal 6 dan 8.
- Sensitive personal information such as phone numbers, ID numbers, facial images or fingerprints;
- Location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK.

We do not use any of your content to train models, and we do not sell personal information.

## 4. Cookies {#cookies}

The site sets one cookie:

| Nama | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax | 30 hari |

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

> AI platform laman China (sembang desktop, tambahan Office/WPS dan penulisan Skill dengan AI) melalui pelayan AI WorkDeck di China ke titik akses Beijing Alibaba Cloud Model Studio dan pembekal model sebenar. Lejar bil gerbang merekodkan akaun, model, penggunaan dan kos, bukan kandungan yang diteruskan. Peraturan penyimpanan perbualan tambahan dan Skill sedia ada tidak berubah. Model Studio dan pembekal inferens menggunakan dasar penyimpanan, latihan dan lokasi masing-masing. Peraturan gerbang kami tidak menjamin tiada penyimpanan oleh pihak ketiga. Penempatan model: https://help.aliyun.com/zh/model-studio/beijing-access-information

We do not provide your personal information to third parties except as follows:

| Penerima | Information | Purpose | Location |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Order number, amount, item description | Collect payment, refunds, reconciliation | Mainland China |
| Alibaba Cloud Model Studio dan pembekal model sebenar | Soalan semasa, sejarah perbualan yang diperlukan, petikan fail dan imej | Inferens model, pengukuran penggunaan dan penyelesaian bayaran | Akses Beijing; lokasi pemprosesan mengikut penempatan model dan mungkin di luar tanah besar China |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud Computing Ltd. | Server and network-level technical data | Hosting and network acceleration | Mainland China + Singapore node |
| Alibaba Cloud (Tingwu) | Your meeting audio and its transcript | Speech transcription and speaker separation | Mainland China |
| Alibaba Cloud (OCR) | The image you submit for recognition | Image text recognition | Mainland China |
| Bocha (web search) | Your search query | Return web search results | Mainland China |
| Qichacha | The company name or unified social credit code you look up | Return company registry data | Mainland China |
| Tushare | The ticker and fields you query | Return securities and financial data | Mainland China |
| PKULaw | Your statute and case law search term | Return statute and case law results | Mainland China |

> **How the six platform-sourced services flow.** The last six rows are the vendors behind the "platform-sourced" tier: we buy from them on your behalf, so you need no key of your own, and the content each call requires is relayed to the vendor through our servers and metered against your balance. **All six are inside mainland China**, so this tier involves no cross-border transfer. We do not log, store or train on what we relay; the sole exception is meeting audio, which is held briefly in our object storage so the transcription service can read it and is deleted once that finishes (see clause 8). Any of them can be switched, under Settings → Platform Services in the desktop app, to your own key (the app then talks to that vendor directly, bypassing us) or turned off entirely.

> AI platform laman China (sembang desktop, tambahan Office/WPS dan penulisan Skill dengan AI) melalui pelayan AI WorkDeck di China ke titik akses Beijing Alibaba Cloud Model Studio dan pembekal model sebenar. Lejar bil gerbang merekodkan akaun, model, penggunaan dan kos, bukan kandungan yang diteruskan. Peraturan penyimpanan perbualan tambahan dan Skill sedia ada tidak berubah. Akses Beijing tidak bermakna semua inferens berlaku di tanah besar China. Lokasi pemprosesan mengikut penempatan model dipilih; model China Elastic Zone mungkin memproses di luar tanah besar China. Akses laman dari luar negara masih melalui nod cache Singapura.

**Semakan kemas kini aplikasi.** Setelah tapak dipilih, aplikasi desktop memuat turun secara berkala manifes kemas kini yang ditandatangani dan, apabila terdapat versi yang lebih baharu, pakej kemas kini atau pemasang yang sepadan. Semua yang dimuat turun disahkan dengan kunci awam yang terbina dalam aplikasi dan cincangan dalam manifes sebelum digunakan. Permintaan ini hanya mengambil fail; tiada data dokumen, projek atau akaun dimuat naik, dan pelayan dapat melihat alamat IP anda serta masa permintaan. Hos yang digunakan: sumber kemas kini kami [[web.host]] (laluan /update/desktop/) dan muat turun GitHub Release di github.com (GitHub mengubah hala ke hos storan failnya sendiri untuk menyampaikan fail). Tapak China mencuba sumber kemas kini kami dahulu, kemudian GitHub; tapak antarabangsa mencuba GitHub dahulu dan, **jika GitHub tidak dapat dicapai (contohnya pada rangkaian di tanah besar China), beralih kepada sumber kemas kini kami**, yang menyampaikan fail bertandatangan yang sama. Binaan bersih (clean build) hanya menggunakan sumber kemas kini yang ditetapkan dalam pemasang, dan tika terpencil (contohnya dengan AWD_HOME ditetapkan) tidak menyemak kemas kini.

**Peti masuk arahan tetap mudah alih (penyampaian secara langsung dalam memori sahaja, tiada storan awan).** Apabila anda melihat atau bertindak ke atas entri arahan tetap daripada telefon, permintaan dihantar dalam memori melalui bahagian belakang awan alat tambah kami yang sedia ada (addin.aiworkdeck.com / addin.workdeck.ai) kepada desktop anda yang dalam talian, yang mengembalikan ringkasan laporan dan melaksanakan keputusan anda secara setempat; tiada apa-apa disimpan dalam pangkalan data awan, pada cakera atau dalam log.

**Berbual dengan pembantu dan melihat arahan tetap daripada telefon (penyampaian secara langsung, tiada storan awan).** Apabila anda melihat pembantu dan status arahan tetap pada telefon, atau berbual dengan pembantu, apa yang anda katakan, jawapan pembantu, serta nama, kandungan, nama kes, kemajuan dan perbelanjaan pembantu dan arahan tetap, termasuk nama fail yang sedang diusahakan, disampaikan secara langsung melalui awan kami antara telefon anda dengan komputer anda yang sedang dalam talian. Perbualan diproses oleh komputer anda dan disimpan padanya; awan hanya menghantarnya dalam memori dan tidak menulisnya ke pangkalan data, tidak menyimpannya pada cakera dan tidak merekodkan kandungannya. Apabila komputer anda di luar talian, telefon anda hanya menunjukkan bahawa ia di luar talian.

Profil dan memori pembantu hanya disimpan pada komputer anda. Apabila anda berbual dengan pembantu itu, atau apabila ia melaksanakan arahan tetap, kedua-duanya dihantar sebagai konteks kepada model AI yang anda pilih.

We may also disclose information where the law requires: cooperating with judicial or administrative authorities, where necessary to protect the public interest or someone's vital interests, or where you have made the information public yourself. In a merger, division or transfer of assets we will transfer personal information along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy or seek your consent afresh.

## 7. Transfers outside mainland China {#cross-border}

Given the architecture described above, your information is transferred outside mainland China in the following cases:

- Akses Beijing tidak bermakna semua inferens berlaku di tanah besar China. Lokasi pemprosesan mengikut penempatan model dipilih; model China Elastic Zone mungkin memproses di luar tanah besar China. Akses laman dari luar negara masih melalui nod cache Singapura.
- Downloading a desktop installer sends your request to GitHub, Inc. in the United States;
- Apabila sumber kemas kini kami tidak dapat dicapai, aplikasi desktop mengambil fail kemas kini bertandatangan yang sama daripada GitHub, Inc. di Amerika Syarikat;
- Visitors outside mainland China are served by a cache node in Singapore, which fetches from the origin server in Beijing.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> Kunci sendiri menggunakan laluan dan dasar pembekal yang ditetapkan; model sepenuhnya setempat memproses kandungan pada peranti. Rujuk maklumat penempatan model untuk lokasi pemprosesan. Pemasang masih diedarkan melalui GitHub.

As required by the Personal Information Protection Law, we tell you separately the name and contact details of each overseas recipient, the purpose and method of processing, the categories of information involved and how to exercise your rights against that recipient, and we obtain your separate consent. You may withdraw that consent at any time; we will then stop the corresponding transfer, though the related features will no longer work.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Kategori | Retention |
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
| Penyegerakan peti pengetahuan pasukan/firma (Team Vault) | Disimpan selagi pasukan atau firma wujud; fail yang dipadam dan versi terdahulu disimpan sebagai sejarah supaya boleh dipulihkan; kandungan yang ditulis oleh ahli kekal dalam peti pasukan selepas ahli itu keluar. Hubungi kami untuk memadam keseluruhan peti pasukan atau firma. Kandungan peti dihantar kepada model AI hanya apabila ahli menggunakan ciri AI yang membacanya (contohnya memori pasukan dalam sembang AI); kami tidak menggunakannya untuk melatih model |
| Papan beban kerja pasukan (pilihan) | Tiada apa yang diterima sehingga pentadbir firma (bagi pasukan di luar firma: pentadbir pasukan) menghidupkan papan; selepas itu desktop boleh menghantar sehingga 30 hari terakhir. Mematikannya menyembunyikan data tetapi menyimpannya. Disimpan selagi pasukan wujud; pasukan yang berpindah ke firma lain membawa sejarahnya, dan pentadbir pasukan ibu pejabat firma itu boleh melihatnya. Apabila ahli memadam akaunnya, datanya dinyahnamakan serta-merta dan pasukan hanya menyimpan jumlah tanpa nama; anda juga boleh menghubungi kami untuk memadamnya |

**Fail sandaran yang dipadamkan.** Selepas komputer anda menyegerakkan pemadaman fail ke awan, salinan di awan disimpan sehingga 30 hari lagi sekiranya perlu dipulihkan. Dalam tempoh itu, salinan tidak dipaparkan pada telefon anda dan tidak dikira dalam ruang awan yang telah anda gunakan; selepas itu pembuangan bermula dan akan dicuba semula jika tidak berjaya. Jika anda mematikan sandaran awan fail, memadamkan keseluruhan projek atau memadamkan akaun anda, tempoh ini tidak terpakai dan pembersihan bermula serta-merta.

**Sejarah projek dalam sandaran awan.** Mematikan sejarah versi sesuatu projek (memadamkan sejarahnya) atau memadamkan projek turut memadamkan salinan sejarah projek itu daripada sandaran awan (jika di luar talian, pada sambungan seterusnya); salinan dalam sandaran pelayan kami yang disulitkan tamat tempoh dalam masa 28 hari.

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
