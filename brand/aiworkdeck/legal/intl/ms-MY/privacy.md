---
eyebrow: Legal
effective: Effective 2026-12-22 · Maklumat syarikat disemak 2026-11-16
contents: Contents
---

# Dasar Privasi

This policy explains how BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED collects, uses, stores and discloses personal data when you use [[web.host]] and the AI WorkDeck desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then OpenRouter and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- **The desktop application is local-first:** your documents, projects and work history stay on your own machine. They are not uploaded, not retained, and never used to train models.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). It is strictly necessary, so there is no consent banner to click through. No third-party analytics, no advertising, no tracking, and web fonts are self-hosted.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off in settings.
- **Three things leave the country you are in.** Content you send to the AI goes to OpenRouter in the United States. Payments go to Stripe. **Product feedback you choose to send goes to a server we operate in mainland China** — clause 7 explains why and what that means.
- **You can delete your account yourself** from your account page. We delete or anonymise your data within 30 days, except transaction records we are legally required to keep — see clause 8.
- **Your rights** — access, rectification, erasure, portability, restriction, objection, withdrawal of consent — are set out in clause 10. Write to ; we respond within one month. You may also complain to the data protection authority where you live.
- [[web.host]] dan www.aiworkdeck.com dikendalikan oleh syarikat yang sama. Infrastruktur, pangkalan data, akaun, kata laluan, baki, hak yang dibeli dan kunci akaun kekal berasingan dan tidak boleh dipindahkan. Untuk menggunakan laman lain, daftar secara berasingan dan rujuk terma serta dasar privasinya.

## 1. Who we are {#controller}

Pengawal data: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), ditubuhkan di Beijing, China. Kod kredit sosial bersepadu: 911101053483482356. Alamat berdaftar: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Hubungan: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] dan www.aiworkdeck.com dikendalikan oleh syarikat yang sama. Infrastruktur, pangkalan data, akaun, kata laluan, baki, hak yang dibeli dan kunci akaun kekal berasingan dan tidak boleh dipindahkan. Untuk menggunakan laman lain, daftar secara berasingan dan rujuk terma serta dasar privasinya.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Context | Data | Purpose | Legal basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Performance of a contract (Art. 6(1)(b)) |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Performance of a contract (Art. 6(1)(b)) |
| Password storage | Salted scrypt hash only | Verify your password | Performance of a contract (Art. 6(1)(b)) |
| Payments | Order number, Stripe payment identifier, amount, currency, tax status, country, payment status, timestamps | Take payment, calculate tax, reconcile, handle refunds and chargebacks | Contract (Art. 6(1)(b)) + legal obligation for tax and accounting records (Art. 6(1)(c)) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Performance of a contract (Art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application and Office add-ins | Performance of a contract (Art. 6(1)(b)) |
| AI credit | Runtime key issued by the upstream model provider (stored encrypted), quota limit and usage totals | Provision and meter your AI credit | Performance of a contract (Art. 6(1)(b)) |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Performance of a contract (Art. 6(1)(b)) |
| Product feedback | The text you write, any file or screenshot you attach, app version, and an installation identifier | Diagnose the problem, fix it, and reply to you | Your consent, given by choosing to send it (Art. 6(1)(a)) |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a session sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (Art. 6(1)(a)); can be switched off at any time |
| Server logs | Timestamp, request path, status code, IP address, user agent | Keep the service secure, mitigate attacks, diagnose faults | Our legitimate interest in operating a secure service (Art. 6(1)(f)) |
| Penyegerakan peti pengetahuan pasukan/firma (Team Vault) | Nota Markdown, lampiran dan nama fail/folder yang diletakkan oleh ahli dalam peti pasukan atau firma; ID akaun pengarang dan masa bagi setiap versi; kunci folder | Menyegerakkan peti antara ahli pasukan, menyimpan sejarah versi dan membenarkan pemulihan, menguatkuasakan kunci folder | Performance of a contract (Art. 6(1)(b)) |
| Papan beban kerja pasukan (pilihan) | Bagi setiap ahli dan hari: minit aktif, kali aplikasi dibuka, giliran AI, panggilan alat AI, bilangan suntingan AI dan manual, projek dicipta, tugasan belum ditetapkan; bagi setiap projek: minit, giliran AI dan suntingan, dengan nama projek hanya jika pasukan berkongsi nama projek (jika tidak, kod tanpa nama) | Memaparkan papan beban kerja kepada pengurus pasukan dan firma | Performance of a contract (Art. 6(1)(b)) |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person. Turning telemetry off in settings stops it entirely; nothing else about the product changes.

Where we rely on legitimate interests, we have weighed that interest against your rights and concluded it does not override them; the processing is limited to security and fault diagnosis, and you may object at any time under clause 10.

Providing the data marked as necessary for the contract is a condition of having an account: without it we cannot create or run one. Everything based on consent is genuinely optional.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device;
- Your desktop AI conversations — the desktop application talks to the model provider directly; hosted processing and retention for the Office/WPS add-in are covered separately in clauses 6 and 8;
- Special category data under Art. 9 GDPR: we neither ask for nor want data revealing health, ethnicity, political opinions, religion, trade union membership, sex life or biometric identifiers;
- Government identifiers, payment card numbers (Stripe handles those and we never see them), location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK, and we do not buy data about you from anyone.

We do not use any of your content to train models, we do not sell personal data, and we do not carry out profiling or automated decision-making that produces legal or similarly significant effects for you.

## 4. Cookies {#cookies}

The site sets one cookie:

| Nama | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax, Secure | 30 hari |

> **This is why there is no cookie banner.** Under the ePrivacy Directive, consent is required for cookies that are not strictly necessary. Ours is strictly necessary — it exists only to keep you signed in and cannot be switched off while you stay signed in. We use no analytics, advertising or cross-site tracking cookies, so there is nothing to ask you about.

Web fonts are bundled into the site at build time, so loading a page makes no request to any third-party host. You can delete the cookie in your browser; the effect is the same as signing out.

## 5. How we use it {#use}

- Running the service: identifying accounts, checking entitlements, settling charges, delivering what you bought;
- Security: spotting anomalous sign-ins and abuse, rate limiting, mitigating attacks, diagnosing faults;
- Improving the product: aggregate statistics from anonymous telemetry showing which features get used and where people drop off;
- Handling your feedback: reading what you send, reproducing the problem, fixing it and replying to you;
- Legal obligations: keeping the tax and accounting records the law requires;
- Communicating with you: service changes, security incidents, changes to the terms.

We do not use the data for anything else. If we ever need to, we will ask for your consent separately. We do not use personal data for targeted advertising or differential pricing, and we do not send marketing email unless you ask us to.

## 6. Disclosure and third parties {#third-parties}

> **Recipients of add-in AI requests.** Official add-in requests reach the AI WorkDeck cloud backend, then **OpenRouter**, then the inference provider serving the selected model. Available model developers include DeepSeek, Z.ai, Moonshot AI, Alibaba/Qwen, Anthropic, Google, OpenAI and xAI. A model's developer and its inference host can differ depending on routing. Requests include the current question, necessary conversation history, the current document and references the user selects. OpenRouter and each inference provider have their own retention, training and processing-location policies; our transient processing rule does not promise third-party zero retention. See the OpenRouter provider list (https://openrouter.ai/providers/) and OpenRouter privacy policy (https://openrouter.ai/privacy/).

We do not provide your personal data to third parties except as follows. Each of these acts as our processor or as an independent controller for its own purposes, under its own published terms.

| Penerima | Data | Purpose | Location |
| --- | --- | --- | --- |
| Stripe, Inc. and Stripe Payments Europe, Ltd. | Order number, amount, currency, item description, your billing country and any tax registration number you enter; card details go to Stripe directly and never reach us | Take payment, calculate and collect tax, handle refunds and chargebacks | Ireland and United States |
| OpenRouter, Inc. | Content you send to the AI; the quota key issued for you | Route model calls, meter usage | United States |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud (Singapore) Private Limited | Server and network-level technical data for this site | Hosting and network for this site | Singapore |
| Our feedback inbox | Only the feedback you actively choose to send, with anything you attach to it | Diagnose and fix the problem you reported | Mainland China — see clause 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Semakan kemas kini aplikasi.** Setelah tapak dipilih, aplikasi desktop memuat turun secara berkala manifes kemas kini yang ditandatangani dan, apabila terdapat versi yang lebih baharu, pakej kemas kini atau pemasang yang sepadan. Semua yang dimuat turun disahkan dengan kunci awam yang terbina dalam aplikasi dan cincangan dalam manifes sebelum digunakan. Permintaan ini hanya mengambil fail; tiada data dokumen, projek atau akaun dimuat naik, dan pelayan dapat melihat alamat IP anda serta masa permintaan. Hos yang digunakan: sumber kemas kini kami www.aiworkdeck.com (laluan /update/desktop/) dan muat turun GitHub Release di github.com (GitHub mengubah hala ke hos storan failnya sendiri untuk menyampaikan fail). Tapak China mencuba sumber kemas kini kami dahulu, kemudian GitHub; tapak antarabangsa mencuba GitHub dahulu dan, **jika GitHub tidak dapat dicapai (contohnya pada rangkaian di tanah besar China), beralih kepada sumber kemas kini kami**, yang menyampaikan fail bertandatangan yang sama. Binaan bersih (clean build) hanya menggunakan sumber kemas kini yang ditetapkan dalam pemasang, dan tika terpencil (contohnya dengan AWD_HOME ditetapkan) tidak menyemak kemas kini.

**Peti masuk arahan tetap mudah alih (penyampaian secara langsung dalam memori sahaja, tiada storan awan).** Apabila anda melihat atau bertindak ke atas entri arahan tetap daripada telefon, permintaan dihantar dalam memori melalui bahagian belakang awan alat tambah kami yang sedia ada (addin.aiworkdeck.com / addin.workdeck.ai) kepada desktop anda yang dalam talian, yang mengembalikan ringkasan laporan dan melaksanakan keputusan anda secara setempat; tiada apa-apa disimpan dalam pangkalan data awan, pada cakera atau dalam log.

**Berbual dengan pembantu dan melihat arahan tetap daripada telefon (penyampaian secara langsung, tiada storan awan).** Apabila anda melihat pembantu dan status arahan tetap pada telefon, atau berbual dengan pembantu, apa yang anda katakan, jawapan pembantu, serta nama, kandungan, nama kes, kemajuan dan perbelanjaan pembantu dan arahan tetap, termasuk nama fail yang sedang diusahakan, disampaikan secara langsung melalui awan kami antara telefon anda dengan komputer anda yang sedang dalam talian. Perbualan diproses oleh komputer anda dan disimpan padanya; awan hanya menghantarnya dalam memori dan tidak menulisnya ke pangkalan data, tidak menyimpannya pada cakera dan tidak merekodkan kandungannya. Apabila komputer anda di luar talian, telefon anda hanya menunjukkan bahawa ia di luar talian.

Profil dan memori pembantu hanya disimpan pada komputer anda. Apabila anda berbual dengan pembantu itu, atau apabila ia melaksanakan arahan tetap, kedua-duanya dihantar sebagai konteks kepada model AI yang anda pilih.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

Pengendali dan pengawal data berada di tanah besar China; perkhidmatan antarabangsa dihoskan di Singapura dan menggunakan pembekal dari negara lain. Jika anda berada di EEA, United Kingdom atau negara lain dengan peraturan pemindahan, data anda dipindahkan ke luar negara tersebut dalam keadaan berikut:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Tanah besar China (pengawal); Singapura (pengehosan) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Fail kemas kini aplikasi apabila GitHub tidak dapat dicapai | Tanah besar China (pelayan kami di Beijing, www.aiworkdeck.com) | Perlu untuk fungsi kemas kini yang anda gunakan; pelayan hanya melihat alamat IP anda dan masa permintaan |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. How long we keep it {#retention}

> **Pengekalan dokumen dan perbualan add-in.** Badan dokumen inline serta hujah/hasil alat mentah digunakan untuk giliran semasa dan cache memori sementara, tidak disimpan dalam baris gilir permintaan atau sejarah perbualan. Add-in tidak mencipta ringkasan perbualan kekal secara automatik. Badan input yang dibaris gilirkan luput selewat-lewatnya 30 minit dan mungkin disingkirkan lebih awal atau hilang semasa but semula; muat naik baharu diperlukan selepas itu. Mesej pengguna, balasan AI dan penaakalan kekal sebagai sejarah perbualan **sehingga pengguna memadamkan perbualan, tanpa luput automatik yang berasingan**. Ini termasuk teks dokumen yang ditampal oleh pengguna atau dipetik oleh AI. Pemadaman perbualan juga memadamkan permintaan dalam baris gilir dan ringkasan terbitan serta mengosongkan cache dokumen; rekod penggunaan pengebilan kekal. Salinan yang telah dimirorkan ke projek desktop tertakluk kepada peraturan projek tersebut dan tidak dipadamkan secara jauh dengan memadamkan perbualan awan. Versi terdahulu menyimpan badan inline dalam baris gilir serta petikan alat dan ringkasan dalam storan perbualan. Kemas kini ini membuang badan inline bersejarah daripada baris gilir permintaan aktif. Ia juga membuang petikan alat mentah dan ringkasan terbitan daripada perbualan yang masih boleh dikenal pasti sebagai perbualan add-in Office/WPS melalui rekod sumber permintaan mereka. Perbualan bersejarah tanpa rekod sumber tersebut tidak dapat dikelaskan secara boleh dipercayai dan tidak diliputi oleh pembersihan khusus Office ini. Sandaran operasional dan bahan yang telah dihantar kepada pihak ketiga adalah berasingan; ini bukan janji pemadaman retroaktif bagi setiap salinan.

| Kategori | Pengekalan |
| --- | --- |
| Maklumat akaun | Selagi akaun wujud; dipadamkan atau dianonimkan dalam tempoh 30 hari selepas anda menutupnya |
| Token sesi | 30 hari, kemudian luput secara automatik |
| Cincangan kunci akaun | Dipadamkan apabila dibatalkan atau akaun ditutup |
| Rekod pesanan, lejar, cukai dan invois | Sekurang-kurangnya 7 tahun dari akhir tahun kewangan berkaitan, atau lebih lama jika dikehendaki undang-undang yang terpakai. Penutupan akaun tidak memendekkan tempoh ini; rekod disimpan dengan akses terhad untuk tujuan perakaunan sahaja. |
| Penghantaran Plaza | Dipadamkan dalam tempoh 90 hari selepas penyingkiran; salinan yang telah diedarkan tidak terjejas |
| Maklum balas produk | 24 bulan, atau sehingga isu yang dilaporkan ditutup dan sebarang balasan kepada anda dihantar, yang mana lebih lewat; dipadamkan atas permintaan pada bila-bila masa |
| Telemetri tanpa nama | 24 bulan, kemudian dipadamkan secara bergulir |
| Log pelayan | 90 hari |
| Penyegerakan peti pengetahuan pasukan/firma (Team Vault) | Disimpan selagi pasukan atau firma wujud; fail yang dipadam dan versi terdahulu disimpan sebagai sejarah supaya boleh dipulihkan; kandungan yang ditulis oleh ahli kekal dalam peti pasukan selepas ahli itu keluar. Hubungi kami untuk memadam keseluruhan peti pasukan atau firma. Kandungan peti dihantar kepada model AI hanya apabila ahli menggunakan ciri AI yang membacanya (contohnya memori pasukan dalam sembang AI); kami tidak menggunakannya untuk melatih model |
| Papan beban kerja pasukan (pilihan) | Tiada apa yang diterima sehingga pentadbir firma (bagi pasukan di luar firma: pentadbir pasukan) menghidupkan papan; selepas itu desktop boleh menghantar sehingga 30 hari terakhir. Mematikannya menyembunyikan data tetapi menyimpannya. Disimpan selagi pasukan wujud; pasukan yang berpindah ke firma lain membawa sejarahnya, dan pentadbir pasukan ibu pejabat firma itu boleh melihatnya. Apabila ahli memadam akaunnya, datanya dinyahnamakan serta-merta dan pasukan hanya menyimpan jumlah tanpa nama; anda juga boleh menghubungi kami untuk memadamnya |

> **Mengenai pemadaman.** Anda boleh menutup akaun anda sendiri dari halaman akaun anda. Dalam tempoh 30 hari kami memadamkan profil, kelayakan, cincangan kunci akaun dan data sesi anda, serta menganonimkan segala yang lain yang tidak diliputi oleh peraturan pengekalan di atas. Yang kekal ialah rekod kewangan: baris pesanan dan lejar, diringkaskan kepada pengecam transaksi, jumlah, data cukai dan tarikh yang diperlukan untuk memenuhi undang-undang cukai dan syarikat. Subset tersebut bukan sesuatu yang kami dibenarkan memadamkan atas permintaan, dan tiada penyedia dalam kedudukan ini boleh menjanjikan sebaliknya dengan jujur.

**Sejarah projek dalam sandaran awan.** Mematikan sejarah versi sesuatu projek (memadamkan sejarahnya) atau memadamkan projek turut memadamkan salinan sejarah projek itu daripada sandaran awan (jika di luar talian, pada sambungan seterusnya); salinan dalam sandaran pelayan kami yang disulitkan tamat tempoh dalam masa 28 hari.

Melangkaui tempoh ini kami memadamkan atau menganonimkan. Jika undang-undang menghendaki tempoh lebih lama, undang-undang yang berkuat kuasa.

## 9. Bagaimana kami melindunginya {#security}

- Semasa penghantaran: HTTPS dikuatkuasakan di seluruh laman;
- Kata laluan: disimpan sebagai cincangan scrypt bergaram — kami tidak boleh memulihkan kata laluan asal anda;
- Kunci akaun: hanya cincangan dan awalan disimpan; teks biasa ditunjukkan kepada anda sekali semasa penjanaan dan kemudian tidak wujud di mana-mana dalam sistem kami;
- Data kad pembayaran: tidak pernah menyentuh pelayan kami — ia pergi terus dari pelayar anda ke Stripe;
- Kunci model: disimpan dalam keadaan disulitkan;
- Kawalan akses: akses kepada persekitaran pengeluaran dihadkan kepada mereka yang memerlukannya;
- Ketahanan: data kewangan ditulis secara transaksional dan disandarkan secara berkala.

Tiada sistem yang benar-benar selamat. Sekiranya berlaku pelanggaran data peribadi yang berkemungkinan menimbulkan risiko kepada hak dan kebebasan anda, kami akan memaklumkan kepada pihak berkuasa pengawasan yang berkecekapan tanpa kelewatan yang tidak wajar dan, jika risikonya tinggi, kami akan memaklumkan anda secara terus.

## 10. Hak anda {#rights}

Jika GDPR, UK GDPR atau undang-undang yang setara terpakai kepada anda, anda mempunyai hak-hak berikut ke atas data peribadi yang kami pegang tentang anda. Kami menghormati hak tersebut untuk semua orang, di mana sahaja anda berada.

- **Akses** — mengetahui sama ada kami memproses data tentang anda, apa dan mengapa, serta memperoleh salinannya (Art. 15);
- **Pembetulan** — meminta data yang tidak tepat atau tidak lengkap diperbetulkan; anda juga boleh mengedit butiran akaun anda sendiri (Art. 16);
- **Pemadaman** — meminta data anda dipadamkan apabila tujuannya telah dipenuhi, anda menarik balik persetujuan, anda berjaya membantah, atau kami telah memprosesnya secara menyalahi undang-undang. Anda boleh melakukannya sendiri dengan menutup akaun anda; had-hadnya dinyatakan dalam klausa 8 (Art. 17);
- **Kebolehpindahan** — menerima data yang anda berikan kepada kami dalam format berstruktur, yang lazim digunakan dan boleh dibaca oleh mesin, serta meminta ia dihantar kepada pengawal lain jika boleh dilaksanakan dari segi teknikal (Art. 20);
- **Pembatasan** — meminta pemprosesan dihentikan sementara sementara pertikaian tentang ketepatan atau kesahan diselesaikan (Art. 18);
- **Bantahan** — membantah pemprosesan berdasarkan kepentingan sah kami, termasuk pengelogan keselamatan yang dinyatakan dalam klausa 2 (Art. 21);
- **Menarik balik persetujuan** — bagi apa-apa sahaja yang berasaskan persetujuan, seperti telemetri dan maklum balas, pada bila-bila masa dan tanpa perlu memberikan sebab (Art. 7(3));
- **Tidak tertakluk kepada keputusan automatik** — kami tidak melaksanakan sebarang keputusan automatik yang menghasilkan kesan undang-undang atau kesan penting yang serupa (Art. 22);
- **Mengadu kepada pihak berkuasa pengawasan** — lihat klausa 13.

Cara melaksanakannya: edit butiran anda, batalkan kunci akaun, matikan telemetri, dan tutup akaun anda sendiri dari halaman akaun anda. Untuk perkara lain, tulislah  sambil menyatakan akaun yang dimaksudkan dan apa yang anda inginkan. Kami mungkin meminta anda mengesahkan identiti anda, dan kami tidak akan meminta data pengenalan melebihi yang diperlukan untuk tujuan tersebut.

> **Kami akan membalas dalam tempoh satu bulan.** Jika permintaan adalah rumit atau anda membuat beberapa permintaan, kami boleh melanjutkan tempoh sehingga dua bulan tambahan, dan kami akan memaklumkan anda dalam bulan pertama sebabnya. Melaksanakan hak-hak ini adalah percuma; kami hanya mengenakan caj, atau menolak, jika permintaan jelas tidak berasas atau berlebihan, dan kami akan menjelaskan alasan kami jika perkara itu berlaku.

## 11. Kanak-kanak {#minors}

Perkhidmatan ini ditujukan kepada golongan profesional dan tidak ditawarkan kepada sesiapa yang berumur bawah 18 tahun. Kami tidak mengumpulkan data peribadi daripada kanak-kanak secara sedar. Jika kami mengetahui bahawa kami memegang data tentang seorang kanak-kanak, kami akan memadamkannya dengan segera.

Ibu bapa atau penjaga yang menyedari kes sedemikian boleh menghubungi kami di  dan kami akan bertindak ke atasnya tanpa kelewatan.

## 12. Perubahan kepada polisi ini {#changes}

Kami boleh menyemak semula polisi ini. Bagi perubahan substantif — tujuan baharu, kategori data baharu, penerima baharu atau destinasi pemindahan baharu — kami akan memaklumkan anda melalui pengumuman di laman web dan melalui e-mel sekurang-kurangnya 30 hari sebelum ia berkuat kuasa, dan kami akan meminta persetujuan baharu jika dikehendaki oleh undang-undang.

Tarikh berkuat kuasa di bahagian atas halaman ini sentiasa mencerminkan versi semasa. Versi terdahulu boleh didapati atas permintaan melalui e-mel.

## 13. Hubungi dan aduan {#contact}

Untuk sebarang pertanyaan, permintaan atau aduan tentang polisi ini atau cara kami mengendalikan data peribadi anda, tulislah kepada . Kami akan membalas dalam tempoh satu bulan.

Sila bawa perkara tersebut kepada kami terlebih dahulu — kebanyakan perkara lebih cepat diselesaikan secara terus. Tetapi anda tidak wajib berbuat demikian, dan anda tidak akan kehilangan hak untuk pergi ke tempat lain:

- Jika anda berada di EEA, anda boleh mengemukakan aduan kepada pihak berkuasa perlindungan data di negara tempat anda tinggal, tempat anda bekerja, atau tempat berlakunya pelanggaran yang didakwa;
- Jika anda berada di UK, kepada Pejabat Pesuruhjaya Maklumat (Information Commissioner's Office);
- Jika anda berada di Hong Kong, kepada Pejabat Pesuruhjaya Privasi untuk Data Peribadi (Office of the Privacy Commissioner for Personal Data);
- Di tempat lain, kepada mana-mana pihak berkuasa yang menyelia perlindungan data di tempat anda tinggal.

Anda juga boleh menempuh remedi kehakiman, atau menggunakan laluan penyelesaian pertikaian yang dinyatakan dalam Terma Perkhidmatan.
