---
eyebrow: Privacy and data
effective: Berlaku 22 Desember 2026 · Informasi perusahaan diperbarui 2026-11-16
contents: Contents
---

# Kebijakan Privasi Seluler AI WorkDeck

Pemberitahuan ini menjelaskan cara BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED memproses data pribadi di AI WorkDeck untuk iOS, Android, HarmonyOS dan program mini WeChat: akun, pengambilan media, berkas proyek, transfer cloud dan AI opsional. Berkas dikirim ke proyek pilihan Anda; penyimpanan lokal desktop tidak berarti berkas seluler tidak pernah diunggah.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Rincian izin perangkat dan catatan lokal di bawah berlaku untuk Android. iOS dan HarmonyOS juga dapat menyimpan koordinat pengambilan yang diizinkan secara lokal; formulir unggah tidak mengirim koordinat atau manifes secara terpisah, tetapi media asli dapat menyimpan metadata lokasinya sendiri. Program mini WeChat tidak memanggil API lokasi. Salinan album sistem aktif secara default di iOS dan nonaktif di HarmonyOS dan WeChat, sesuai pengaturan tiap aplikasi. Rekaman latar iOS memakai audio sistem dan Aktivitas Langsung, bukan notifikasi persisten Android. Kalender pribadi dan pengingat klien ini tidak membaca atau menulis kalender sistem.

Pengendali data: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), didirikan di Beijing, Tiongkok. Kode kredit sosial terpadu: 911101053483482356. Alamat terdaftar: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Kontak: [[support.email]].

[[web.host]] dioperasikan oleh BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai adalah situs internasional, yang dioperasikan oleh Zhen Shan Mei Grace Legacy US Limited berdasarkan ketentuannya sendiri. Basis data, akun, kata sandi, saldo, hak yang telah dibeli, dan kunci akun dari kedua layanan tersebut terpisah dan tidak dapat dipindahtangankan. Untuk menggunakan situs yang lain, daftarlah di sana dan baca ketentuan serta kebijakan privasinya.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Catatan pengambilan lokal Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Izin Android dan aktivitas latar {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Server dan penyimpanan objek layanan Tiongkok berada di Tiongkok daratan. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Kotak masuk instruksi tetap di ponsel (relai langsung hanya di memori, tanpa penyimpanan cloud).** Saat Anda melihat atau menindaklanjuti entri instruksi tetap dari ponsel, permintaan diteruskan di memori melalui backend cloud add-in kami yang sudah ada (addin.aiworkdeck.com / addin.workdeck.ai) ke desktop Anda yang sedang online, yang mengembalikan ringkasan laporan dan menerapkan keputusan Anda secara lokal; tidak ada yang disimpan di basis data cloud, di disk, atau di log.

**Berbicara dengan asisten dan melihat instruksi tetap dari ponsel (relai langsung, tanpa penyimpanan cloud).** Saat Anda melihat asisten dan status instruksi tetap di ponsel, atau mengobrol dengan asisten, apa yang Anda ucapkan, jawaban asisten, serta nama, isi, nama perkara, kemajuan, dan biaya asisten dan instruksi tetap, beserta nama berkas yang sedang dikerjakan, diteruskan secara langsung melalui cloud kami antara ponsel Anda dan komputer Anda yang sedang online. Percakapan diproses oleh komputer Anda dan disimpan di sana; cloud hanya meneruskannya di memori dan tidak menuliskannya ke basis data, tidak menyimpannya di disk, serta tidak mencatat isinya. Saat komputer Anda offline, ponsel Anda hanya menampilkan bahwa komputer sedang offline.

Profil dan memori asisten hanya disimpan di komputer Anda. Saat Anda mengobrol dengan asisten tersebut, atau saat asisten menjalankan instruksi tetap, keduanya dikirim sebagai konteks ke model AI yang Anda pilih.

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

Sesi menggunakan Keychain di iOS, AssetStoreKit di HarmonyOS, dan penyimpanan lokal WeChat dalam program mini. Mekanisme berbeda ini tidak semuanya merupakan penyimpanan terenkripsi sistem.

Lalu lintas jaringan memakai HTTPS dan akses produksi dibatasi pada personel yang diperlukan. Tidak ada sistem yang sepenuhnya aman; kami menangani dan memberitahukan insiden data pribadi sesuai hukum yang berlaku.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Fitur AI opsional dan laporan konten {#assistant}

Hanya setelah Anda mengaktifkan pengorganisasian atau penamaan otomatis, thumbnail gambar, cuplikan bingkai video, maksimal 30 detik awal audio dan teks yang diperlukan dikirim melalui rute Alibaba Cloud Bailian yang dikonfigurasi ke model terkait. Model menghasilkan nama, tag dan kolom arsip; transkrip audio dapat dipakai dalam pengorganisasian lanjutan. Hasil disimpan bersama arsip. Saat dinonaktifkan, pengambilan dan transfer biasa mengikuti proses di atas.

Asisten memerlukan langganan aktif, izin pencadangan cloud, dan persetujuan terpisah. Pertanyaan, riwayat yang diperlukan, ringkasan proyek berizin, dan teks sumber yang diperlukan diteruskan melalui cloud kami ke Alibaba Cloud Bailian dan penyedia inferensi. Kueri pencarian yang diperlukan dapat dikirim ke Qichacha atau PKULaw.

Ringkasan, pertanyaan, jawaban, dan referensi sumber disimpan di akun cloud Anda. Menonaktifkan asisten menghapus ringkasan dan percakapannya, bukan berkas asli. Percakapan baru tidak menghapus catatan lama. Penghapusan juga dapat diminta melalui saluran penghapusan akun dan data pada halaman ini.

Laporan konten berisi teks yang Anda kirim secara sukarela serta catatan akun, platform, percakapan, dan penanganan yang diperlukan. Laporan mendukung pemeriksaan dan dapat diproses oleh layanan AI yang dikonfigurasi jika triase otomatis diaktifkan. Fitur ini tidak otomatis melampirkan percakapan lengkap, berkas proyek, atau log runtime.
