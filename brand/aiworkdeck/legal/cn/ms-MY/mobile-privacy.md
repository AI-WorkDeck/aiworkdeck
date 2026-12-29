---
eyebrow: Privacy and data
effective: Berkuat kuasa 22 Disember 2026 · Maklumat syarikat disemak 2026-11-16
contents: Contents
---

# Dasar Privasi Mudah Alih AI WorkDeck

Notis ini menerangkan cara BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED memproses data peribadi dalam AI WorkDeck untuk iOS, Android, HarmonyOS dan program mini WeChat: akaun, rakaman, fail projek, pemindahan awan dan AI pilihan. Fail dihantar ke projek pilihan anda; storan setempat desktop tidak bermakna fail mudah alih tidak pernah dimuat naik.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Butiran kebenaran peranti dan rekod setempat di bawah merujuk kepada Android. iOS dan HarmonyOS juga boleh menyimpan koordinat rakaman yang dibenarkan secara setempat; borang muat naik tidak menghantar koordinat atau manifes secara berasingan, tetapi media asal mungkin mengekalkan metadata lokasinya. Program mini WeChat tidak memanggil API lokasi. Salinan album sistem dihidupkan secara lalai pada iOS dan dimatikan pada HarmonyOS dan WeChat, tertakluk kepada tetapan setiap aplikasi. Rakaman latar iOS menggunakan audio sistem dan Aktiviti Langsung, bukan pemberitahuan berterusan Android. Kalendar peribadi dan peringatan klien ini tidak membaca atau menulis kalendar sistem.

Pengawal data: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), ditubuhkan di Beijing, China. Kod kredit sosial bersepadu: 911101053483482356. Alamat berdaftar: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Hubungan: [[support.email]].

[[web.host]] dikendalikan oleh BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai ialah laman antarabangsa, yang dikendalikan oleh Zhen Shan Mei Grace Legacy US Limited di bawah termanya sendiri. Pangkalan data, akaun, kata laluan, baki, hak yang dibeli dan kunci akaun bagi kedua-dua perkhidmatan itu adalah berasingan dan tidak boleh dipindah milik. Untuk menggunakan laman yang satu lagi, daftar di sana dan rujuk terma serta dasar privasinya.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Rekod rakaman setempat Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Kebenaran Android dan aktiviti latar {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Pelayan dan storan objek perkhidmatan China berada di tanah besar China. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Peti masuk arahan tetap mudah alih (penyampaian secara langsung dalam memori sahaja, tiada storan awan).** Apabila anda melihat atau bertindak ke atas entri arahan tetap daripada telefon, permintaan dihantar dalam memori melalui bahagian belakang awan alat tambah kami yang sedia ada (addin.aiworkdeck.com / addin.workdeck.ai) kepada desktop anda yang dalam talian, yang mengembalikan ringkasan laporan dan melaksanakan keputusan anda secara setempat; tiada apa-apa disimpan dalam pangkalan data awan, pada cakera atau dalam log.

**Berbual dengan pembantu dan melihat arahan tetap daripada telefon (penyampaian secara langsung, tiada storan awan).** Apabila anda melihat pembantu dan status arahan tetap pada telefon, atau berbual dengan pembantu, apa yang anda katakan, jawapan pembantu, serta nama, kandungan, nama kes, kemajuan dan perbelanjaan pembantu dan arahan tetap, termasuk nama fail yang sedang diusahakan, disampaikan secara langsung melalui awan kami antara telefon anda dengan komputer anda yang sedang dalam talian. Perbualan diproses oleh komputer anda dan disimpan padanya; awan hanya menghantarnya dalam memori dan tidak menulisnya ke pangkalan data, tidak menyimpannya pada cakera dan tidak merekodkan kandungannya. Apabila komputer anda di luar talian, telefon anda hanya menunjukkan bahawa ia di luar talian.

Profil dan memori pembantu hanya disimpan pada komputer anda. Apabila anda berbual dengan pembantu itu, atau apabila ia melaksanakan arahan tetap, kedua-duanya dihantar sebagai konteks kepada model AI yang anda pilih.

## 5. Retention and deletion {#retention}

| Data | Retention and deletion |
| --- | --- |
| Files on your devices | You control these copies. Account deletion does not remotely erase them. Delete files or clear app storage yourself, or uninstall after saving anything you need. Copies in Photos or export folders must be removed separately. |
| Relay files | The relay copy is removed after the desktop acknowledges receipt. Uncollected items become eligible for scheduled cleanup after 30 days. Object storage has a 35-day lifecycle as a fallback for failed cleanup. |
| Persistent cloud backups | Stored only when the relevant backup function is enabled. These do not expire under the relay rule. Deleting backups, withdrawing backup permission or deleting the account queues cleanup; failed storage deletion is retried. |
| Account and mobile-service records | Retained while needed for your account. Account deletion clears the mobile account, sessions, device and project associations, transfer requests and relay contents, and processes the linked website account. Persistent backup cleanup can be asynchronous. |
| Required retained records | Records necessary for security, disputes, tax or accounting are retained for the applicable period and then deleted or anonymised; they are not used to continue everyday account services. The region’s general Privacy Policy gives account and transaction retention details. |

If refundable balances, unsettled matters or a service failure prevent deletion, the app explains the reason. Contact us through the account-deletion resource below to resolve it; continuing to use the app is not a condition for requesting deletion.

## 6. Your choices and rights {#rights}

You may request access, correction, a copy, deletion, withdrawal of consent or restriction of processing, and portability or a complaint where applicable. Contact [[support.email]]; we normally respond within fifteen working days. We verify account ownership without asking for your password or login verification code.

In the app, open Settings and choose Delete account. If you no longer have the app, cannot sign in or want to request deletion of particular cloud data, use the Account and data deletion link on this page. Deleting an account ends related account services; save material you need first.

## 7. Security, children and changes {#protection}

Sesi menggunakan Keychain pada iOS, AssetStoreKit pada HarmonyOS dan storan setempat WeChat dalam program mini. Mekanisme berbeza ini tidak semuanya ialah storan disulitkan sistem.

Trafik rangkaian menggunakan HTTPS dan akses produksi dihadkan kepada kakitangan yang diperlukan. Tiada sistem yang selamat sepenuhnya; kami mengendalikan dan memaklumkan insiden data peribadi mengikut undang-undang berkenaan.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Ciri AI pilihan dan laporan kandungan {#assistant}

Hanya selepas anda mengaktifkan penyusunan rakaman atau penamaan automatik, imej kecil, bingkai video terpilih, paling banyak 30 saat pertama audio dan teks yang perlu dihantar melalui laluan Alibaba Cloud Bailian yang ditetapkan kepada model berkaitan. Model menjana nama, tag dan medan arkib; transkrip boleh digunakan dalam penyusunan lanjut. Hasil disimpan bersama arkib. Apabila dimatikan, pengambilan dan pemindahan biasa mengikut proses di atas.

Pembantu memerlukan langganan aktif, kebenaran sandaran awan dan persetujuan berasingan. Soalan, sejarah yang diperlukan, ringkasan projek yang dibenarkan dan teks sumber yang perlu dihantar melalui awan kami kepada Alibaba Cloud Bailian dan penyedia inferens. Pertanyaan carian yang diperlukan boleh dihantar kepada Qichacha atau PKULaw.

Ringkasan, soalan, jawapan dan rujukan sumber disimpan dalam akaun awan anda. Menyahaktifkan pembantu memadam ringkasan dan perbualannya, bukan fail asal. Perbualan baharu tidak memadam rekod lama. Pemadaman juga boleh diminta melalui saluran pemadaman akaun dan data pada halaman ini.

Laporan kandungan mengandungi teks yang anda hantar secara sukarela serta rekod akaun, platform, perbualan dan pengendalian yang diperlukan. Laporan menyokong siasatan dan boleh diproses oleh perkhidmatan AI yang ditetapkan jika pengelasan automatik diaktifkan. Ciri ini tidak melampirkan keseluruhan perbualan, fail projek atau log masa jalan secara automatik.
