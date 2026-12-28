---
eyebrow: Privacy and data
effective: In vigore dal 22 dicembre 2026 · Dati societari aggiornati il 2026-11-16
contents: Contents
---

# Informativa privacy mobile di AI WorkDeck

Questa informativa spiega come BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED tratta i dati personali in AI WorkDeck per iOS, Android, HarmonyOS e nel mini programma WeChat: account, acquisizioni, file di progetto, trasferimenti cloud e IA facoltativa. I file vengono trasferiti al progetto scelto; la conservazione locale sul desktop non significa che i file mobili non vengano mai caricati.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

I dettagli seguenti su autorizzazioni e registri locali riguardano Android. Anche iOS e HarmonyOS possono conservare localmente le coordinate autorizzate; i moduli di caricamento non inviano separatamente coordinate o manifesti, ma i media originali possono mantenere metadati di posizione. Il mini programma WeChat non richiama API di localizzazione. La copia nell’album di sistema è attiva per impostazione predefinita su iOS e disattiva su HarmonyOS e WeChat, secondo le impostazioni dell’app. La registrazione in background iOS usa audio di sistema e attività in tempo reale, non notifiche persistenti Android. Calendari personali e promemoria di questi client non leggono né modificano il calendario di sistema.

Titolare del trattamento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), costituita a Pechino, Cina. Codice unificato di credito sociale: 911101053483482356. Sede registrata: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contatto: [[support.email]].

[[web.host]] è gestito da BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai è il sito internazionale, gestito da Zhen Shan Mei Grace Legacy US Limited secondo i propri termini. I database, gli account, le password, i saldi, i diritti acquistati e le chiavi dell’account dei due servizi sono separati e non sono trasferibili. Per usare l’altro sito, registrati lì e consulta i suoi termini e la sua informativa sulla privacy.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Registri locali Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Autorizzazioni Android e attività in background {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. I server e lo storage a oggetti del servizio Cina si trovano nella Cina continentale. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Posta in arrivo mobile delle istruzioni permanenti (inoltro in tempo reale solo in memoria, nessun archivio nel cloud).** Quando visualizzi o gestisci dal telefono le voci delle istruzioni permanenti, le richieste passano in memoria attraverso il nostro backend cloud del componente aggiuntivo già esistente (addin.aiworkdeck.com / addin.workdeck.ai) fino al tuo desktop online, che restituisce il riepilogo del rapporto e applica la tua decisione in locale; nulla viene conservato nel database cloud, su disco o nei log.

**Parlare con gli assistenti e visualizzare le istruzioni permanenti dal telefono (inoltro in tempo reale, nessun archivio nel cloud).** Quando visualizzi i tuoi assistenti e lo stato delle istruzioni permanenti sul telefono, oppure conversi con un assistente, ciò che dici, le risposte dell’assistente, nonché i nomi, i contenuti, i nomi delle pratiche, l’avanzamento e le spese degli assistenti e delle istruzioni permanenti, oltre al nome del file in lavorazione, vengono inoltrati in tempo reale tramite il nostro cloud tra il tuo telefono e il tuo computer attualmente online. La conversazione viene elaborata dal tuo computer e salvata su di esso; il cloud la inoltra solo in memoria e non la scrive in un database, non la archivia su disco e non ne registra il contenuto. Quando il tuo computer è offline, il telefono mostra soltanto che è offline.

Il profilo e i ricordi di un assistente vengono salvati solo sul tuo computer. Quando conversi con quell’assistente, o quando esegue un’istruzione permanente, vengono inviati come contesto al modello AI da te scelto.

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

Le sessioni usano Keychain su iOS, AssetStoreKit su HarmonyOS e la memoria locale WeChat nel mini programma. Questi meccanismi diversi non sono tutti archiviazione cifrata dal sistema.

Il traffico usa HTTPS e l’accesso alla produzione è limitato al personale necessario. Nessun sistema è completamente sicuro; gestiamo e notifichiamo gli incidenti sui dati personali secondo la legge applicabile.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Funzioni IA facoltative e segnalazioni {#assistant}

Solo attivando l’organizzazione delle acquisizioni o la denominazione automatica, miniature, fotogrammi selezionati, al massimo i primi 30 secondi di audio e testi necessari passano tramite Alibaba Cloud Bailian ai modelli pertinenti. Generano nomi, etichette e campi di archiviazione; la trascrizione può essere usata per l’ulteriore organizzazione. I risultati vengono conservati con l’archiviazione. Senza attivazione, acquisizione e trasferimento seguono il processo sopra descritto.

L’assistente richiede un abbonamento attivo, l’autorizzazione al backup cloud e un consenso separato. Domande, cronologia necessaria, riepiloghi dei progetti autorizzati e testi originali necessari passano dal nostro cloud a Alibaba Cloud Bailian e al fornitore di inferenza. Le ricerche necessarie possono essere inviate a Qichacha o PKULaw.

Riepiloghi, domande, risposte e riferimenti sono conservati nel tuo account cloud. Disattivare l’assistente elimina i suoi riepiloghi e le conversazioni, non i file originali. Una nuova conversazione non cancella quelle precedenti. Puoi richiedere la cancellazione tramite il canale per account e dati indicato in questa pagina.

Le segnalazioni includono il testo inviato volontariamente e i dati necessari su account, piattaforma, conversazione e gestione. Servono all’assistenza e, se la classificazione automatica è attiva, possono essere elaborate dai servizi IA configurati. Non vengono allegati automaticamente chat complete, file di progetto o registri di esecuzione.
