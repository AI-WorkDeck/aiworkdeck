---
eyebrow: Privacy and data
effective: En vigueur le 22 décembre 2026 · Informations sur la société révisées le 2026-11-16
contents: Contents
---

# Politique de confidentialité mobile AI WorkDeck

Cette notice explique comment BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED traite les données personnelles dans AI WorkDeck pour iOS, Android, HarmonyOS et le mini-programme WeChat : comptes, capture, fichiers de projet, transfert cloud et IA facultative. Les fichiers sont transférés au projet choisi ; le stockage local sur ordinateur ne signifie pas que les fichiers mobiles ne sont jamais envoyés.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Les détails ci-dessous sur les autorisations et les archives locales concernent Android. iOS et HarmonyOS peuvent aussi conserver localement les coordonnées de capture autorisées ; les formulaires de transfert ne transmettent séparément ni coordonnées ni manifeste, mais les médias originaux peuvent conserver leurs métadonnées de localisation. Le mini-programme WeChat n’appelle pas les API de localisation. La copie dans l’album système est activée par défaut sur iOS, désactivée sur HarmonyOS et WeChat, selon les réglages de chaque application. L’enregistrement en arrière-plan sur iOS utilise les fonctions audio du système et les activités en direct, et non les notifications persistantes Android. Les calendriers personnels et rappels de ces clients ne lisent ni ne modifient le calendrier système.

Responsable du traitement : BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), société constituée à Pékin, en Chine. Code unifié de crédit social : 911101053483482356. Adresse enregistrée : Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contact : [[support.email]].

[[web.host]] est exploité par BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai est le site international, exploité par Zhen Shan Mei Grace Legacy US Limited selon ses propres conditions. Les bases de données, les comptes, les mots de passe, les soldes, les droits achetés et les clés de compte des deux services sont distincts et ne sont pas transférables. Pour utiliser l’autre site, inscrivez-vous sur celui-ci et consultez ses conditions et sa politique de confidentialité.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Archives locales Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Autorisations Android et activité en arrière-plan {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Les serveurs et le stockage objet du service Chine se trouvent en Chine continentale. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Boîte de réception mobile des instructions permanentes (relais en direct en mémoire, aucun stockage dans le cloud).** Lorsque vous consultez des instructions permanentes depuis votre mobile ou agissez dessus, les requêtes transitent en mémoire par notre backend cloud de module complémentaire existant (addin.aiworkdeck.com / addin.workdeck.ai) vers votre application de bureau en ligne, qui renvoie le résumé du rapport et applique votre décision localement ; rien n’est conservé dans une base de données cloud, sur disque ni dans des journaux.

**Discuter avec les assistants et consulter les instructions permanentes depuis le mobile (relais en direct, aucun stockage dans le cloud).** Lorsque vous consultez vos assistants et l’état des instructions permanentes sur votre téléphone, ou que vous discutez avec un assistant, ce que vous dites, les réponses de l’assistant, ainsi que les noms, le contenu, les noms des dossiers, l’avancement et les dépenses des assistants et des instructions permanentes, de même que le nom du fichier en cours de traitement, sont relayés en direct par notre cloud entre votre téléphone et votre ordinateur actuellement en ligne. La conversation est traitée par votre ordinateur et enregistrée sur celui-ci ; le cloud ne la relaie qu’en mémoire et ne l’écrit pas dans une base de données, ne la stocke pas sur disque et n’en enregistre pas le contenu. Lorsque votre ordinateur est hors ligne, votre téléphone indique seulement qu’il est hors ligne.

Le profil et les mémoires d’un assistant sont enregistrés uniquement sur votre ordinateur. Lorsque vous discutez avec cet assistant, ou lorsqu’il exécute une instruction permanente, ils sont envoyés comme contexte au modèle d’IA que vous avez choisi.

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

Les sessions utilisent Keychain sur iOS, AssetStoreKit sur HarmonyOS et le stockage local WeChat dans le mini-programme. Ces mécanismes différents ne constituent pas tous un stockage chiffré par le système.

Les échanges utilisent HTTPS et l’accès à la production est limité au personnel nécessaire. Aucun système n’est totalement sûr ; nous traitons et notifions les incidents de données personnelles conformément au droit applicable.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Fonctions IA facultatives et signalements {#assistant}

Uniquement après activation de l’organisation des captures ou du nommage automatique, les miniatures, images extraites de vidéos, 30 premières secondes d’audio au maximum et textes nécessaires passent par Alibaba Cloud Bailian vers les modèles concernés. Ils produisent noms de fichiers, étiquettes et champs de classement ; la transcription peut alimenter le traitement. Les résultats sont conservés avec le classement. Sans activation, la capture et le transfert ordinaires suivent le processus décrit plus haut.

L’assistant exige un abonnement actif, une autorisation de sauvegarde cloud et un consentement distinct. Les questions, l’historique nécessaire, les résumés de projets autorisés et les textes sources nécessaires passent par notre cloud vers Alibaba Cloud Bailian et le fournisseur d’inférence. Les requêtes de recherche nécessaires peuvent être transmises à Qichacha ou PKULaw.

Les résumés, questions, réponses et références sont conservés dans votre compte cloud. Désactiver l’assistant supprime ses résumés et conversations, pas les fichiers originaux. Une nouvelle conversation ne supprime pas les anciennes. Vous pouvez demander leur suppression via le canal de suppression des comptes et données de cette page.

Les signalements comprennent votre description volontaire et les informations nécessaires sur le compte, la plateforme, la conversation et le traitement. Ils servent à l’assistance et peuvent être traités par les services d’IA configurés si le tri automatique est activé. Cette entrée ne joint pas automatiquement les conversations complètes, fichiers de projet ou journaux d’exécution.
