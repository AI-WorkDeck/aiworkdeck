---
eyebrow: Privacy and data
effective: Действует с 22 декабря 2026 года · Сведения о компании обновлены: 2026-11-16
contents: Contents
---

# Политика конфиденциальности AI WorkDeck для мобильных устройств

Здесь описано, как BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED обрабатывает персональные данные в AI WorkDeck для iOS, Android, HarmonyOS и мини-программе WeChat: учётные записи, съёмка, файлы проектов, облачная передача и необязательный ИИ. Файлы передаются в выбранный проект; локальное хранение на компьютере не означает отсутствия загрузки с телефона.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Приведённые ниже сведения о разрешениях и локальных записях относятся к Android. iOS и HarmonyOS также могут локально хранить разрешённые координаты съёмки; формы загрузки не передают координаты или манифесты отдельно, но исходные медиа могут сохранять собственные метаданные местоположения. Мини-программа WeChat не вызывает API геолокации. Копирование в системный альбом по умолчанию включено в iOS и выключено в HarmonyOS и WeChat; доступны настройки приложения. Фоновая запись iOS использует системное аудио и Live Activities, а не постоянные уведомления Android. Личные календари и напоминания этих клиентов не читают и не изменяют системный календарь.

Оператор персональных данных: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), зарегистрирована в Пекине, Китай. Единый код общественного кредита: 911101053483482356. Юридический адрес: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Контакт: [[support.email]].

Оператор [[web.host]] — BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai — это международный сайт, оператором которого является Zhen Shan Mei Grace Legacy US Limited на своих собственных условиях. Базы данных, учётные записи, пароли, балансы, приобретённые права и ключи учётной записи двух сервисов существуют раздельно и не подлежат переносу. Чтобы пользоваться другим сайтом, зарегистрируйтесь на нём и ознакомьтесь с его условиями и политикой конфиденциальности.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Локальные записи Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Разрешения Android и фоновая работа {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Серверы и объектное хранилище китайского сервиса находятся в материковом Китае. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Мобильный ящик постоянных поручений (передача в реальном времени только в памяти, без хранения в облаке).** Когда вы просматриваете записи постоянных поручений на мобильном устройстве или действуете по ним, запросы передаются в памяти через наш существующий облачный бэкенд надстройки (addin.aiworkdeck.com / addin.workdeck.ai) на ваш настольный клиент, находящийся в сети; он возвращает сводку отчёта и применяет ваше решение локально; ничего не сохраняется в облачной базе данных, на диске или в журналах.

**Общение с помощниками и просмотр постоянных поручений с телефона (передача в реальном времени, без хранения в облаке).** Когда вы просматриваете на телефоне своих помощников и статус постоянных поручений или общаетесь с помощником, ваши сообщения, ответы помощника, а также названия, содержание, названия дел, ход выполнения и расходы помощников и постоянных поручений и имя обрабатываемого файла передаются через наше облако в реальном времени между вашим телефоном и вашим компьютером, который в данный момент находится в сети. Диалог обрабатывается вашим компьютером и сохраняется на нём; облако передаёт его только в памяти и не записывает в базу данных, не сохраняет на диске и не ведёт журнал его содержимого. Когда ваш компьютер не в сети, телефон лишь сообщает, что он не в сети.

Профиль и воспоминания помощника сохраняются только на вашем компьютере. Когда вы общаетесь с этим помощником или он выполняет постоянное поручение, они передаются как контекст выбранной вами ИИ-модели.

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

Сеансы используют Keychain в iOS, AssetStoreKit в HarmonyOS и локальное хранилище WeChat в мини-программе. Эти разные механизмы не следует считать одинаковым системным зашифрованным хранением.

Передача данных использует HTTPS; доступ к рабочей среде ограничен необходимыми сотрудниками. Ни одна система не абсолютно безопасна; мы обрабатываем инциденты с персональными данными и уведомляем о них согласно применимому закону.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Дополнительные функции ИИ и жалобы на контент {#assistant}

Только после включения упорядочивания материалов или автоматического именования миниатюры, выбранные кадры видео, не более первых 30 секунд аудио и нужный текст передаются через настроенный канал Alibaba Cloud Bailian соответствующим моделям. Они формируют имена, метки и поля архива; расшифровка может использоваться для дальнейшего упорядочивания. Результаты сохраняются с архивом. Без включения обычная съёмка и передача работают по описанной выше схеме.

Помощнику нужны активная подписка, разрешение на облачное резервирование и отдельное согласие. Вопросы, необходимая история, сводки разрешённых проектов и нужные исходные тексты передаются через наше облако в Alibaba Cloud Bailian и поставщику инференса. Необходимые поисковые запросы могут направляться в Qichacha или PKULaw.

Сводки, вопросы, ответы и ссылки на источники хранятся в вашем облачном аккаунте. Отключение помощника удаляет его сводки и диалоги, но не исходные файлы. Новый диалог не удаляет старые записи. Запросить удаление также можно через канал удаления аккаунтов и данных на этой странице.

Жалобы содержат добровольно отправленный текст и необходимые сведения об аккаунте, платформе, диалоге и обработке. Они используются для разбирательства и, при включённой автоматической классификации, могут обрабатываться настроенными ИИ-сервисами. Полные чаты, файлы проектов и журналы работы автоматически не прикладываются.
