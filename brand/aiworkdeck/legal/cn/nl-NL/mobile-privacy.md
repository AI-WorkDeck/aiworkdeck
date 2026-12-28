---
eyebrow: Privacy and data
effective: Van kracht vanaf 22 december 2026 · Bedrijfsgegevens bijgewerkt op 2026-11-16
contents: Contents
---

# AI WorkDeck privacybeleid voor mobiel

Deze verklaring beschrijft hoe BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED persoonsgegevens verwerkt in AI WorkDeck voor iOS, Android, HarmonyOS en het WeChat-miniprogramma: accounts, opnamen, projectbestanden, cloudoverdracht en optionele AI. Bestanden gaan naar het gekozen project; lokale desktopopslag betekent niet dat mobiele bestanden nooit worden geüpload.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

De onderstaande details over machtigingen en lokale registraties betreffen Android. iOS en HarmonyOS kunnen toegestane opnamecoördinaten ook lokaal bewaren; uploadformulieren verzenden coördinaten of manifesten niet afzonderlijk, maar oorspronkelijke media kunnen eigen locatiemetadata bevatten. Het WeChat-miniprogramma gebruikt geen locatie-API’s. Een kopie in het systeemalbum staat standaard aan op iOS en uit op HarmonyOS en WeChat, afhankelijk van de appinstellingen. Achtergrondopnamen op iOS gebruiken systeemaudio en liveactiviteiten, geen permanente Android-meldingen. Persoonlijke agenda’s en herinneringen van deze clients lezen of wijzigen de systeemagenda niet.

Verwerkingsverantwoordelijke: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), opgericht in Beijing, China. Uniforme sociale kredietcode: 911101053483482356. Geregistreerd adres: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contact: [[support.email]].

[[web.host]] wordt beheerd door BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai is de internationale site, die door Zhen Shan Mei Grace Legacy US Limited onder eigen voorwaarden wordt beheerd. De databases, accounts, wachtwoorden, tegoeden, gekochte rechten en accountsleutels van de twee diensten zijn gescheiden en niet overdraagbaar. Om de andere site te gebruiken, registreert u zich daar en raadpleegt u de voorwaarden en het privacybeleid van die site.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Lokale Android-registraties | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android-machtigingen en achtergrondactiviteit {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. De servers en objectopslag van de Chinese dienst bevinden zich op het Chinese vasteland. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Mobiele inbox voor vaste opdrachten (live doorgifte uitsluitend in het geheugen, geen cloudopslag).** Wanneer u vanaf een mobiel apparaat vermeldingen van vaste opdrachten bekijkt of daarop handelt, lopen de verzoeken in het geheugen via onze bestaande cloudbackend voor de invoegtoepassing (addin.aiworkdeck.com / addin.workdeck.ai) naar uw online desktop, die de samenvatting van het rapport teruggeeft en uw beslissing lokaal toepast; er wordt niets bewaard in de clouddatabase, op schijf of in logboeken.

**Met assistenten praten en vaste opdrachten bekijken vanaf mobiel (live doorgifte, geen cloudopslag).** Wanneer u op uw telefoon uw assistenten en de status van vaste opdrachten bekijkt, of met een assistent chat, worden wat u zegt, de antwoorden van de assistent, de namen, inhoud, dossiernamen, voortgang en kosten van assistenten en vaste opdrachten, en de naam van het bestand waaraan wordt gewerkt, via onze cloud live doorgegeven tussen uw telefoon en uw computer die op dat moment online is. Het gesprek wordt door uw computer verwerkt en op die computer opgeslagen; de cloud geeft het alleen in het geheugen door en schrijft het niet naar een database, slaat het niet op schijf op en legt de inhoud niet vast. Wanneer uw computer offline is, toont uw telefoon alleen dat deze offline is.

Het profiel en de herinneringen van een assistent worden alleen op uw computer opgeslagen. Wanneer u met die assistent chat, of wanneer deze een vaste opdracht uitvoert, worden ze als context verstuurd naar het AI-model dat u hebt gekozen.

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

Sessies gebruiken Keychain op iOS, AssetStoreKit op HarmonyOS en lokale WeChat-opslag in het miniprogramma. Deze verschillende mechanismen zijn niet allemaal systeemversleutelde opslag.

Netwerkverkeer gebruikt HTTPS en productietoegang is beperkt tot noodzakelijk personeel. Geen systeem is volledig veilig; wij behandelen en melden incidenten met persoonsgegevens volgens de toepasselijke wetgeving.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Optionele AI-functies en inhoudsmeldingen {#assistant}

Pas na inschakeling van opnameorganisatie of automatische naamgeving gaan miniaturen, geselecteerde videobeelden, maximaal de eerste 30 seconden audio en noodzakelijke tekst via de ingestelde Alibaba Cloud Bailian-route naar passende modellen. Ze maken bestandsnamen, tags en archiefvelden; transcripties kunnen voor verdere ordening worden gebruikt. Resultaten worden bij het archief opgeslagen. Zonder inschakeling blijven opname en overdracht verlopen zoals hierboven beschreven.

De assistent vereist een actief abonnement, toestemming voor cloudback-ups en afzonderlijke instemming. Vragen, noodzakelijke gespreksgeschiedenis, toegestane projectsamenvattingen en benodigde brontekst gaan via onze cloud naar Alibaba Cloud Bailian en de inferentieprovider. Noodzakelijke zoekopdrachten kunnen naar Qichacha of PKULaw gaan.

Samenvattingen, vragen, antwoorden en bronverwijzingen worden in uw cloudaccount opgeslagen. Uitschakelen verwijdert samenvattingen en assistentgesprekken, niet de oorspronkelijke bestanden. Een nieuw gesprek verwijdert eerdere gegevens niet. U kunt ook verwijdering aanvragen via het account- en gegevenskanaal op deze pagina.

Inhoudsmeldingen bevatten uw vrijwillige beschrijving en noodzakelijke account-, platform-, gespreks- en verwerkingsgegevens. Ze ondersteunen onderzoek en kunnen bij ingeschakelde automatische triage door ingestelde AI-diensten worden verwerkt. Volledige chats, projectbestanden of uitvoerlogboeken worden niet automatisch bijgevoegd.
