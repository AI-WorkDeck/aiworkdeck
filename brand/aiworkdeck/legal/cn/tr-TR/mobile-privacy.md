---
eyebrow: Privacy and data
effective: 22 Aralık 2026 tarihinde yürürlüğe girer · Şirket bilgileri güncellendi: 2026-11-16
contents: Contents
---

# AI WorkDeck Mobil Gizlilik Politikası

Bu bildirim, BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED tarafından iOS, Android, HarmonyOS için AI WorkDeck ve WeChat mini programında hesaplar, çekimler, proje dosyaları, bulut aktarımı ve isteğe bağlı AI kapsamındaki kişisel verilerin nasıl işlendiğini açıklar. Dosyalar seçtiğiniz projeye aktarılır; masaüstünde yerel depolama, mobil dosyaların hiç yüklenmediği anlamına gelmez.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Aşağıdaki cihaz izni ve yerel kayıt ayrıntıları Android içindir. iOS ve HarmonyOS da izin verilen çekim koordinatlarını yerel kayıtlarda tutabilir; yükleme formları koordinat veya manifestoyu ayrıca göndermez, ancak özgün medya kendi konum meta verilerini koruyabilir. WeChat mini programı konum API’lerini çağırmaz. Sistem albümü kopyası iOS’ta varsayılan açık, HarmonyOS ve WeChat’te kapalıdır; uygulama ayarlarından seçilir. iOS arka plan kaydı, Android’in kalıcı bildirimleri yerine sistem sesi ve Canlı Etkinlikleri kullanır. Bu istemcilerin kişisel takvimleri ve hatırlatıcıları sistem takvimini okumaz veya değiştirmez.

Veri sorumlusu: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), Pekin, Çin’de kurulmuştur. Birleşik sosyal kredi kodu: 911101053483482356. Kayıtlı adres: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. İletişim: [[support.email]].

[[web.host]], BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED tarafından işletilir. www.workdeck.ai, Zhen Shan Mei Grace Legacy US Limited tarafından kendi şartları uyarınca işletilen uluslararası sitedir. İki hizmetin veritabanları, hesapları, parolaları, bakiyeleri, satın alınmış hakları ve hesap anahtarları ayrıdır ve aktarılamaz. Diğer siteyi kullanmak için orada kaydolun ve şartlarına ve gizlilik politikasına bakın.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Android yerel çekim kayıtları | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android izinleri ve arka plan etkinliği {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Çin hizmetinin sunucuları ve nesne depolaması Çin anakarasındadır. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Mobil kalıcı talimat gelen kutusu (bellekte canlı aktarım, bulutta depolama yok).** Mobilden kalıcı talimat girdilerini görüntülediğinizde veya bunlar üzerinde işlem yaptığınızda, istekler mevcut eklenti bulut arka uç sistemimiz (addin.aiworkdeck.com / addin.workdeck.ai) üzerinden yalnızca bellekte geçerek çevrimiçi masaüstü uygulamanıza iletilir; masaüstü uygulaması rapor özetini döndürür ve kararınızı yerel olarak uygular; bulut veritabanına, diske veya günlüklere hiçbir şey kaydedilmez.

**Mobilde asistanlarla konuşma ve kalıcı talimatları görüntüleme (canlı aktarım, bulutta depolama yok).** Telefonunuzda asistanlarınızı ve kalıcı talimatların durumunu görüntülediğinizde veya bir asistanla sohbet ettiğinizde, söyledikleriniz, asistanın yanıtları, asistanların ve kalıcı talimatların adları, içeriği, ilgili davaların adları, ilerleme durumu ve harcamaları ile üzerinde çalışılan dosyanın adı, bulutumuz üzerinden telefonunuz ile şu anda çevrimiçi olan bilgisayarınız arasında canlı olarak aktarılır. Sohbet bilgisayarınız tarafından işlenir ve bilgisayarınızda saklanır; bulut onu yalnızca bellekte aktarır, bir veritabanına yazmaz, diskte saklamaz ve içeriğini kaydetmez. Bilgisayarınız çevrimdışı olduğunda telefonunuz yalnızca çevrimdışı olduğunu gösterir.

Bir asistanın profili ve anıları yalnızca bilgisayarınızda saklanır. O asistanla sohbet ettiğinizde veya asistan bir kalıcı talimatı yürüttüğünde, bunlar bağlam olarak sizin seçtiğiniz AI modeline gönderilir.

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

Oturumlar iOS’ta Keychain, HarmonyOS’ta AssetStoreKit ve mini programda WeChat yerel depolamasını kullanır. Bu farklı mekanizmaların tümü sistem tarafından şifrelenmiş depolama olarak anlaşılmamalıdır.

Ağ trafiği HTTPS kullanır ve üretim erişimi gerekli personelle sınırlıdır. Hiçbir sistem tamamen güvenli değildir; kişisel veri olaylarını geçerli hukuka göre ele alır ve bildiririz.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. İsteğe bağlı AI özellikleri ve içerik bildirimleri {#assistant}

Yalnızca kayıt düzenleme veya otomatik adlandırmayı açtığınızda küçük resimler, seçili video kareleri, sesin en fazla ilk 30 saniyesi ve gerekli metinler yapılandırılmış Alibaba Cloud Bailian yolu üzerinden ilgili modellere gönderilir. Modeller dosya adı, etiket ve arşiv alanları üretir; ses dökümü sonraki düzenlemede kullanılabilir. Sonuçlar arşivle birlikte saklanır. Kapalıyken normal kayıt ve aktarım yukarıdaki şekilde sürer.

Asistan için etkin abonelik, bulut yedekleme izni ve ayrı onay gerekir. Sorular, gerekli konuşma geçmişi, izin verilen proje özetleri ve gerekli kaynak metinler bulutumuz üzerinden Alibaba Cloud Bailian ve çıkarım sağlayıcısına gönderilir. Gerekli arama sorguları Qichacha veya PKULaw’a iletilebilir.

Özetler, sorular, yanıtlar ve kaynak bağlantıları bulut hesabınızda saklanır. Asistanı kapatmak özetlerini ve konuşmalarını siler, özgün dosyaları silmez. Yeni konuşma eski kayıtları silmez. Bu sayfadaki hesap ve veri silme kanalı üzerinden de silme talebinde bulunabilirsiniz.

İçerik bildirimleri, gönüllü gönderdiğiniz metni ve gerekli hesap, platform, konuşma ve işlem kayıtlarını içerir. İncelemeyi destekler ve otomatik sınıflandırma açıksa yapılandırılmış AI hizmetlerince işlenebilir. Bu bildirim alanı tam sohbetleri, proje dosyalarını veya çalışma günlüklerini otomatik eklemez.
