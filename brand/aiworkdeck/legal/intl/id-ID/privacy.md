---
eyebrow: Legal
effective: Effective 2026-12-22 · Informasi perusahaan diperbarui 2026-11-16
contents: Contents
---

# Kebijakan Privasi

This policy explains how BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED collects, uses, stores and discloses personal data when you use [[web.host]] and the AI WorkDeck desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then OpenRouter and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- **The desktop application is local-first:** your documents, projects and work history stay on your own machine. They are not uploaded, not retained, and never used to train models.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). It is strictly necessary, so there is no consent banner to click through. No third-party analytics, no advertising, no tracking, and web fonts are self-hosted.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off in settings.
- **Three things leave the country you are in.** Content you send to the AI goes to OpenRouter in the United States. Payments go to Stripe. **Product feedback you choose to send goes to a server we operate in mainland China** — clause 7 explains why and what that means.
- **You can delete your account yourself** from your account page. We delete or anonymise your data within 30 days, except transaction records we are legally required to keep — see clause 8.
- **Your rights** — access, rectification, erasure, portability, restriction, objection, withdrawal of consent — are set out in clause 10. Write to ; we respond within one month. You may also complain to the data protection authority where you live.
- [[web.host]] dan www.aiworkdeck.com dioperasikan oleh perusahaan yang sama. Infrastruktur, basis data, akun, kata sandi, saldo, hak yang dibeli, dan kunci akun tetap terpisah serta tidak dapat dipindahkan. Untuk menggunakan situs lainnya, daftar secara terpisah dan baca ketentuan serta kebijakan privasinya.

## 1. Who we are {#controller}

Pengendali data: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), didirikan di Beijing, Tiongkok. Kode kredit sosial terpadu: 911101053483482356. Alamat terdaftar: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Kontak: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] dan www.aiworkdeck.com dioperasikan oleh perusahaan yang sama. Infrastruktur, basis data, akun, kata sandi, saldo, hak yang dibeli, dan kunci akun tetap terpisah serta tidak dapat dipindahkan. Untuk menggunakan situs lainnya, daftar secara terpisah dan baca ketentuan serta kebijakan privasinya.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Context | Data | Purpose | Dasar hukum |
| --- | --- | --- | --- |
| Pendaftaran | Nama pengguna, email, kata sandi, nama tampilan, bio (opsional) | Membuat dan mengidentifikasi akun Anda, pemulihan akun, profil publik | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Tetap masuk (signed in) | Token sesi (dalam cookie awd_session) | Mempertahankan sesi Anda | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Penyimpanan kata sandi | Hanya hash scrypt dengan salt | Memverifikasi kata sandi Anda | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Pembayaran | Nomor pesanan, identifikasi pembayaran Stripe, jumlah, mata uang, status pajak, negara, status pembayaran, penanda waktu | Menerima pembayaran, menghitung pajak, melakukan rekonsiliasi, menangani pengembalian dana dan chargeback | Kontrak (Art. 6(1)(b)) + kewajiban hukum untuk catatan pajak dan akuntansi (Art. 6(1)(c)) |
| Dompet dan transaksi | Saldo, catatan buku besar, pembelian, hak akses, pendapatan kreator | Akuntansi, pemeriksaan hak akses, penyelesaian | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Kunci akun | Hanya hash SHA-256 dan prefiks; tidak ada teks asli yang disimpan | Mengautentikasi aplikasi desktop dan add-in Office | Pelaksanaan kontrak (Art. 6(1)(b)) |
| AI Credits | Runtime key yang diterbitkan oleh penyedia model hulu (disimpan terenkripsi), batas kuota, dan total penggunaan | Sediakan dan ukur AI Credits Anda | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Kiriman Plaza | Skill atau plugin yang Anda kirimkan beserta identitas Anda sebagai penulis | Tinjauan, publikasi, distribusi, penyelesaian | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Masukan produk | Teks yang Anda tulis, berkas atau tangkapan layar yang dilampirkan, versi aplikasi, dan pengenal instalasi | Mendiagnosis masalah, memperbaikinya, dan membalas Anda | Persetujuan Anda, yang diberikan dengan memilih untuk mengirimkannya (Art. 6(1)(a)) |
| Telemetri desktop | Pengenal instalasi acak (UUID), versi aplikasi, nama peristiwa yang di-whitelist, kunci urutan sesi, dan sekelompok kecil atribut non-sensitif | Mengukur aktivitas dan penggunaan fitur, mendiagnosis crash | Persetujuan Anda (Art. 6(1)(a)); dapat dimatikan kapan saja |
| Log server | Timestamp, jalur permintaan, kode status, alamat IP, user agent | Menjaga layanan tetap aman, mengurangi serangan, mendiagnosis kerusakan | Kepentingan sah kami dalam mengoperasikan layanan yang aman (Art. 6(1)(f)) |
| Sinkronisasi vault pengetahuan tim/firma (Team Vault) | Catatan Markdown, lampiran, serta nama file/folder yang dimasukkan anggota ke vault tim atau firma; ID akun penulis dan waktu setiap revisi; penguncian folder | Menyinkronkan vault antar anggota tim, menyimpan riwayat versi dan memungkinkan pemulihan, menerapkan penguncian folder | Pelaksanaan kontrak (Art. 6(1)(b)) |
| Papan beban kerja tim (opsional) | Per anggota dan hari: menit aktif, jumlah aplikasi dibuka, giliran AI, panggilan alat AI, jumlah suntingan AI dan manual, proyek dibuat, tugas belum ditugaskan; per proyek: menit, giliran AI, dan suntingan, dengan nama proyek hanya jika tim membagikan nama proyek (selain itu kode anonim) | Menampilkan papan beban kerja kepada pengelola tim dan firma | Pelaksanaan kontrak (Art. 6(1)(b)) |

> **Tentang telemetri:** alamat IP dari permintaan telemetri hanya digunakan di memori untuk pembatasan laju dan **tidak pernah ditulis ke basis data**. Tidak ada yang mencatat hubungan antara pengenal instalasi acak dan akun Anda, sehingga kami tidak dapat melacak telemetri kembali ke seseorang. Mematikan telemetri di pengaturan akan menghentikannya sepenuhnya; tidak ada hal lain pada produk yang berubah.

Di mana kami mengandalkan kepentingan yang sah, kami telah menimbang kepentingan tersebut terhadap hak-hak Anda dan menyimpulkan bahwa kepentingan tersebut tidak mengesampingkannya; pemrosesan terbatas pada keamanan dan diagnosis kerusakan, dan Anda dapat menolak kapan saja berdasarkan klausul 10.

Menyediakan data yang ditandai sebagai diperlukan untuk kontrak merupakan syarat memiliki akun: tanpa itu kami tidak dapat membuat atau menjalankan akun. Segala hal yang didasarkan pada persetujuan bersifat benar-benar opsional.

## 3. Data yang tidak kami kumpulkan {#not-collect}

Pernyataan dokumen dan percakapan AI di bawah ini berkaitan dengan penggunaan desktop lokal. Add-in Office/WPS memproses dokumen dan percakapan melalui backend yang kami host, sebagaimana dijelaskan dalam klausul 6 dan 8. Selain itu, kami tidak secara aktif mengumpulkan hal-hal berikut:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device;
- Your desktop AI conversations — the desktop application talks to the model provider directly; hosted processing and retention for the Office/WPS add-in are covered separately in clauses 6 and 8;
- Special category data under Art. 9 GDPR: we neither ask for nor want data revealing health, ethnicity, political opinions, religion, trade union membership, sex life or biometric identifiers;
- Government identifiers, payment card numbers (Stripe handles those and we never see them), location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK, and we do not buy data about you from anyone.

We do not use any of your content to train models, we do not sell personal data, and we do not carry out profiling or automated decision-making that produces legal or similarly significant effects for you.

## 4. Cookies {#cookies}

The site sets one cookie:

| Name | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax, Secure | 30 days |

> **This is why there is no cookie banner.** Under the ePrivacy Directive, consent is required for cookies that are not strictly necessary. Ours is strictly necessary — it exists only to keep you signed in and cannot be switched off while you stay signed in. We use no analytics, advertising or cross-site tracking cookies, so there is nothing to ask you about.

Web fonts are bundled into the site at build time, so loading a page makes no request to any third-party host. You can delete the cookie in your browser; the effect is the same as signing out.

## 5. How we use it {#use}

- Running the service: identifying accounts, checking entitlements, settling charges, delivering what you bought;
- Security: spotting anomalous sign-ins and abuse, rate limiting, mitigating attacks, diagnosing faults;
- Improving the product: aggregate statistics from anonymous telemetry showing which features get used and where people drop off;
- Handling your feedback: reading what you send, reproducing the problem, fixing it and replying to you;
- Legal obligations: keeping the tax and accounting records the law requires;
- Communicating with you: service changes, security incidents, changes to the terms.

Kami tidak menggunakan data tersebut untuk tujuan lain apa pun. Jika suatu saat kami membutuhkannya, kami akan meminta persetujuan Anda secara terpisah. Kami tidak menggunakan data pribadi untuk iklan tertarget atau penetapan harga yang berbeda, dan kami tidak mengirim email pemasaran kecuali Anda memintanya.

## 6. Pengungkapan dan pihak ketiga {#third-parties}

> **Penerima permintaan AI dari add-in.** Permintaan add-in resmi mencapai backend cloud AI WorkDeck, kemudian **OpenRouter**, kemudian penyedia inferensi yang melayani model yang dipilih. Pengembang model yang tersedia meliputi DeepSeek, Z.ai, Moonshot AI, Alibaba/Qwen, Anthropic, Google, OpenAI dan xAI. Pengembang model dan penyedia inferensinya dapat berbeda tergantung pada perutean. Permintaan mencakup pertanyaan saat ini, riwayat percakapan yang diperlukan, dokumen saat ini serta referensi yang dipilih oleh pengguna. OpenRouter dan setiap penyedia inferensi memiliki kebijakan retensi, pelatihan, dan lokasi pemrosesan masing-masing; aturan pemrosesan sementara kami tidak menjamin retensi nol dari pihak ketiga. Lihat daftar penyedia OpenRouter (https://openrouter.ai/providers/) dan kebijakan privasi OpenRouter (https://openrouter.ai/privacy/).

Kami tidak memberikan data pribadi Anda kepada pihak ketiga kecuali sebagai berikut. Masing-masing pihak tersebut bertindak sebagai prosesor kami atau sebagai pengendali mandiri untuk tujuannya sendiri, berdasarkan ketentuan yang dipublikasikan masing-masing.

| Penerima | Data | Tujuan | Lokasi |
| --- | --- | --- | --- |
| Stripe, Inc. dan Stripe Payments Europe, Ltd. | Nomor pesanan, jumlah, mata uang, deskripsi item, negara penagihan Anda dan nomor registrasi pajak apa pun yang Anda masukkan; detail kartu langsung dikirim ke Stripe dan tidak pernah sampai kepada kami | Menerima pembayaran, menghitung dan memungut pajak, menangani pengembalian dana dan chargeback | Irlandia dan Amerika Serikat |
| OpenRouter, Inc. | Konten yang Anda kirimkan ke AI; kunci kuota yang diterbitkan untuk Anda | Merutekan panggilan model, mengukur penggunaan | Amerika Serikat |
| GitHub, Inc. | Data permintaan jaringan saat mengunduh penginstal | Menyediakan hosting untuk penginstal dan kode sumber terbuka | Amerika Serikat |
| Alibaba Cloud (Singapore) Private Limited | Data teknis tingkat server dan jaringan untuk situs ini | Hosting dan jaringan untuk situs ini | Singapura |
| Kotak masuk umpan balik kami | Hanya umpan balik yang Anda kirimkan secara aktif, beserta semua yang Anda lampirkan ke dalamnya | Mendiagnosis dan memperbaiki masalah yang Anda laporkan | Tiongkok Daratan — lihat klausa 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Pemeriksaan pembaruan aplikasi.** Setelah situs dipilih, aplikasi desktop secara berkala mengunduh manifes pembaruan yang ditandatangani dan, jika ada versi yang lebih baru, paket pembaruan atau penginstal yang sesuai. Semua yang diunduh diverifikasi dengan kunci publik yang tertanam di aplikasi dan hash di manifes sebelum digunakan. Permintaan ini hanya mengambil berkas; tidak ada data dokumen, proyek, atau akun yang diunggah, dan server melihat alamat IP Anda serta waktu permintaan. Host yang digunakan: sumber pembaruan kami www.aiworkdeck.com (jalur /update/desktop/) dan unduhan GitHub Release di github.com (GitHub mengalihkan ke host penyimpanan berkasnya sendiri untuk menyajikan berkas). Situs Tiongkok mencoba sumber pembaruan kami terlebih dahulu, lalu GitHub; situs internasional mencoba GitHub terlebih dahulu dan, **jika GitHub tidak dapat dijangkau (misalnya di jaringan Tiongkok daratan), beralih ke sumber pembaruan kami**, yang menyajikan berkas bertanda tangan yang sama. Build bersih (clean build) hanya menggunakan sumber pembaruan yang tertanam di penginstal, dan instans terisolasi (misalnya dengan AWD_HOME diatur) tidak memeriksa pembaruan.

**Kotak masuk instruksi tetap di ponsel (relai langsung hanya di memori, tanpa penyimpanan cloud).** Saat Anda melihat atau menindaklanjuti entri instruksi tetap dari ponsel, permintaan diteruskan di memori melalui backend cloud add-in kami yang sudah ada (addin.aiworkdeck.com / addin.workdeck.ai) ke desktop Anda yang sedang online, yang mengembalikan ringkasan laporan dan menerapkan keputusan Anda secara lokal; tidak ada yang disimpan di basis data cloud, di disk, atau di log.

**Berbicara dengan asisten dan melihat instruksi tetap dari ponsel (relai langsung, tanpa penyimpanan cloud).** Saat Anda melihat asisten dan status instruksi tetap di ponsel, atau mengobrol dengan asisten, apa yang Anda ucapkan, jawaban asisten, serta nama, isi, nama perkara, kemajuan, dan biaya asisten dan instruksi tetap, beserta nama berkas yang sedang dikerjakan, diteruskan secara langsung melalui cloud kami antara ponsel Anda dan komputer Anda yang sedang online. Percakapan diproses oleh komputer Anda dan disimpan di sana; cloud hanya meneruskannya di memori dan tidak menuliskannya ke basis data, tidak menyimpannya di disk, serta tidak mencatat isinya. Saat komputer Anda offline, ponsel Anda hanya menampilkan bahwa komputer sedang offline.

Profil dan memori asisten hanya disimpan di komputer Anda. Saat Anda mengobrol dengan asisten tersebut, atau saat asisten menjalankan instruksi tetap, keduanya dikirim sebagai konteks ke model AI yang Anda pilih.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

Operator dan pengendali data berada di Tiongkok daratan; layanan internasional dihosting di Singapura dan menggunakan penyedia dari negara lain. Jika Anda berada di EEA, Inggris, atau negara lain yang memiliki aturan transfer, data Anda ditransfer ke luar negara tersebut dalam keadaan berikut:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Tiongkok daratan (pengendali); Singapura (hosting) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Berkas pembaruan aplikasi saat GitHub tidak dapat dijangkau | Tiongkok daratan (server kami di Beijing, www.aiworkdeck.com) | Diperlukan untuk fitur pembaruan yang Anda gunakan; server hanya melihat alamat IP Anda dan waktu permintaan |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Category | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of you closing it |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger, tax and invoicing records | Minimal 7 tahun sejak akhir tahun keuangan terkait, atau lebih lama jika diwajibkan hukum yang berlaku. Penutupan akun tidak mempersingkat masa ini; catatan disimpan dengan akses terbatas hanya untuk pembukuan. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Sinkronisasi vault pengetahuan tim/firma (Team Vault) | Disimpan selama tim atau firma masih ada; file yang dihapus dan versi sebelumnya disimpan sebagai riwayat agar dapat dipulihkan; konten yang ditulis anggota tetap berada di vault tim setelah anggota tersebut keluar. Hubungi kami untuk menghapus seluruh vault tim atau firma. Konten vault dikirim ke model AI hanya ketika anggota menggunakan fitur AI yang membacanya (misalnya memori tim dalam obrolan AI); kami tidak menggunakannya untuk melatih model |
| Papan beban kerja tim (opsional) | Tidak ada yang diterima sampai admin firma (untuk tim di luar firma: admin tim) mengaktifkan papan; setelah aktif, desktop dapat mengirim hingga 30 hari terakhir. Menonaktifkannya menyembunyikan data tetapi tetap menyimpannya. Disimpan selama tim ada; tim yang pindah ke firma lain membawa riwayatnya, dan admin tim kantor pusat firma tersebut dapat melihatnya. Saat anggota menghapus akunnya, datanya langsung dianonimkan dan tim hanya menyimpan total anonim; Anda juga dapat menghubungi kami untuk menghapusnya |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Riwayat proyek di cadangan cloud.** Menonaktifkan riwayat versi suatu proyek (menghapus riwayatnya) atau menghapus proyek juga menghapus salinan riwayat proyek tersebut dari cadangan cloud (jika sedang offline, pada koneksi berikutnya); salinan di cadangan server terenkripsi kami kedaluwarsa dalam 28 hari.

Beyond these periods we delete or anonymise. Where the law requires longer, the law governs.

## 9. How we protect it {#security}

- In transit: HTTPS is enforced site-wide;
- Passwords: stored as salted scrypt hashes — we cannot recover your original password;
- Account keys: only the hash and prefix are stored; the plaintext is shown to you once at generation and then exists nowhere in our systems;
- Payment card data: never touches our servers — it goes from your browser to Stripe;
- Model keys: stored encrypted;
- Access control: production access is limited to those who need it;
- Durability: financial data is written transactionally and backed up regularly.

No system is perfectly secure. If a personal data breach occurs that is likely to result in a risk to your rights and freedoms, we will notify the competent supervisory authority without undue delay and, where the risk is high, tell you directly.

## 10. Your rights {#rights}

If the GDPR, the UK GDPR or a comparable law applies to you, you have the following rights over the personal data we hold about you. We honour them for everyone, wherever you are.

- **Access** — find out whether we process data about you, what and why, and obtain a copy (Art. 15);
- **Rectification** — have inaccurate or incomplete data corrected; you can also edit your account details yourself (Art. 16);
- **Erasure** — have your data deleted where the purpose is fulfilled, you withdraw consent, you successfully object, or we have processed unlawfully. You can trigger this yourself by closing your account; the limits are in clause 8 (Art. 17);
- **Portability** — receive the data you gave us in a structured, commonly used, machine-readable format, and have it sent to another controller where technically feasible (Art. 20);
- **Restriction** — have processing paused while a dispute about accuracy or lawfulness is resolved (Art. 18);
- **Objection** — object to processing based on our legitimate interests, including the security logging described in clause 2 (Art. 21);
- **Withdraw consent** — for anything based on consent, such as telemetry and feedback, at any time and without giving a reason (Art. 7(3));
- **Not be subject to automated decision-making** — we do not carry out any that produces legal or similarly significant effects (Art. 22);
- **Complain to a supervisory authority** — see clause 13.

How to exercise them: edit your details, revoke account keys, switch telemetry off, and close your account yourself from your account page. For anything else, write to  saying which account you mean and what you want. We may ask you to verify your identity, and we will not ask for more identifying data than necessary to do so.

> **We respond within one month.** If a request is complex or you have made several, we may extend by up to two further months, and we will tell you within the first month why. Exercising these rights is free; we only charge, or decline, where a request is manifestly unfounded or excessive, and we explain our reasoning if that ever happens.

## 11. Children {#minors}

The Service is aimed at professionals and is not offered to anyone under 18. We do not knowingly collect personal data from children. If we learn that we hold data about a child, we delete it promptly.

A parent or guardian who becomes aware of such a case can reach us at  and we will act on it without delay.

## 12. Changes to this policy {#changes}

We may revise this policy. For substantive changes — new purposes, new categories of data, new recipients or new transfer destinations — we will notify you by website announcement and by email at least 30 days before they take effect, and we will seek fresh consent where the law requires it.

The effective date at the top of this page always reflects the current version. Earlier versions are available on request by email.

## 13. Contact and complaints {#contact}

For any question, request or complaint about this policy or our handling of your personal data, write to . We reply within one month.

Please raise it with us first — most things are quicker to fix directly. But you do not have to, and you never lose the right to go elsewhere:

- If you are in the EEA, you may lodge a complaint with the data protection authority of the country where you live, where you work, or where the alleged infringement took place;
- If you are in the UK, with the Information Commissioner's Office;
- If you are in Hong Kong, with the Office of the Privacy Commissioner for Personal Data;
- Elsewhere, with whichever authority supervises data protection where you live.

You may also pursue a judicial remedy, or use the dispute resolution route set out in the Terms of Service.
