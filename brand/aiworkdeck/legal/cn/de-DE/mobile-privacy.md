---
eyebrow: Privacy and data
effective: Gültig ab 22. Dezember 2026 · Unternehmensangaben überarbeitet am 2026-11-16
contents: Contents
---

# AI WorkDeck Datenschutzhinweise für Mobilgeräte

Diese Hinweise erläutern, wie BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED personenbezogene Daten in AI WorkDeck für iOS, Android, HarmonyOS und das WeChat-Miniprogramm verarbeitet: Konten, Aufnahmen, Projektdateien, Cloud-Übertragung und optionale KI. Dateien werden zum gewählten Projekt übertragen; lokale Speicherung am Desktop bedeutet nicht, dass mobile Dateien nie hochgeladen werden.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Die folgenden Angaben zu Berechtigungen und lokalen Aufzeichnungen beziehen sich auf Android. iOS und HarmonyOS können ebenfalls genehmigte Aufnahmekoordinaten lokal speichern; Upload-Formulare senden Koordinaten oder Manifeste nicht separat, Originalmedien können jedoch eigene Standortmetadaten enthalten. Das WeChat-Miniprogramm ruft keine Standort-APIs auf. Albumkopien sind unter iOS standardmäßig aktiviert, unter HarmonyOS und WeChat deaktiviert und in den jeweiligen Einstellungen wählbar. iOS-Hintergrundaufnahmen verwenden Systemaudio und Live-Aktivitäten statt dauerhafter Android-Benachrichtigungen. Persönliche Kalender und Erinnerungen dieser Clients lesen oder ändern den Systemkalender nicht.

Verantwortlicher für die Datenverarbeitung: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), gegründet in Peking, China. Einheitlicher Sozialkreditcode: 911101053483482356. Eingetragene Anschrift: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Kontakt: [[support.email]].

[[web.host]] wird von BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED betrieben. www.workdeck.ai ist die internationale Website, die von Zhen Shan Mei Grace Legacy US Limited zu eigenen Bedingungen betrieben wird. Die Datenbanken, Konten, Passwörter, Guthaben, erworbenen Nutzungsrechte und Kontoschlüssel der beiden Dienste sind getrennt und nicht übertragbar. Um die andere Website zu nutzen, registrieren Sie sich dort und lesen Sie deren Nutzungsbedingungen und Datenschutzerklärung.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Lokale Android-Aufzeichnungen | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android-Berechtigungen und Hintergrundaktivität {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Server und Objektspeicher des China-Dienstes befinden sich in Festlandchina. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Mobiler Eingang für Daueranweisungen (Live-Weiterleitung nur im Arbeitsspeicher, keine Cloud-Speicherung).** Wenn Sie Einträge zu Daueranweisungen auf dem Mobilgerät ansehen oder bearbeiten, werden die Anfragen im Arbeitsspeicher über unser bestehendes Add-in-Cloud-Backend (addin.aiworkdeck.com / addin.workdeck.ai) an Ihren online befindlichen Desktop weitergeleitet, der die Berichtszusammenfassung zurückgibt und Ihre Entscheidung lokal umsetzt; nichts wird in der Cloud-Datenbank, auf Datenträgern oder in Protokollen gespeichert.

**Mit Assistenten sprechen und Daueranweisungen auf dem Mobilgerät ansehen (Live-Weiterleitung, keine Cloud-Speicherung).** Wenn Sie auf Ihrem Smartphone Ihre Assistenten und den Status von Daueranweisungen ansehen oder mit einem Assistenten chatten, werden Ihre Eingaben, die Antworten des Assistenten sowie Namen, Inhalte, Fallnamen, Fortschritt und Kosten der Assistenten und Daueranweisungen und der Name der gerade bearbeiteten Datei über unsere Cloud live zwischen Ihrem Smartphone und Ihrem derzeit online befindlichen Computer weitergeleitet. Das Gespräch wird von Ihrem Computer verarbeitet und auf ihm gespeichert; die Cloud leitet es nur im Arbeitsspeicher weiter und schreibt es weder in eine Datenbank noch speichert sie es auf einem Datenträger oder protokolliert seinen Inhalt. Ist Ihr Computer offline, zeigt Ihr Smartphone nur an, dass er offline ist.

Das Profil und die Erinnerungen eines Assistenten werden nur auf Ihrem Computer gespeichert. Wenn Sie mit diesem Assistenten chatten oder er eine Daueranweisung ausführt, werden sie als Kontext an das von Ihnen gewählte AI-Modell gesendet.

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

Sitzungen verwenden unter iOS Keychain, unter HarmonyOS AssetStoreKit und im Miniprogramm den lokalen WeChat-Speicher. Diese unterschiedlichen Verfahren sind nicht durchweg als systemverschlüsselte Speicherung zu verstehen.

Der Netzwerkverkehr verwendet HTTPS; Produktionszugriff ist auf erforderliches Personal beschränkt. Kein System ist vollständig sicher. Wir behandeln und melden Vorfälle mit personenbezogenen Daten gemäß geltendem Recht.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Optionale KI-Funktionen und Inhaltsmeldungen {#assistant}

Erst nach Aktivierung der Aufnahmeorganisation oder automatischen Benennung gelangen Bildvorschauen, ausgewählte Videobilder, höchstens die ersten 30 Sekunden einer Tonaufnahme und nötige Texte über den konfigurierten Alibaba Cloud Bailian-Zugang zu passenden Bild-, Audio- oder Hilfsmodellen. Sie erzeugen Dateinamen, Tags und Ablagefelder; Transkripte können weiterverarbeitet werden. Ergebnisse werden mit der Ablage gespeichert. Ohne Aktivierung gelten die oben beschriebenen Aufnahme- und Übertragungsabläufe.

Der Assistent erfordert ein aktives Abonnement, die Freigabe der Cloud-Sicherung und eine gesonderte Einwilligung. Fragen, nötiger Gesprächsverlauf, freigegebene Projektzusammenfassungen und erforderliche Quelltexte gelangen über unsere Cloud zu Alibaba Cloud Bailian und dem Inferenzanbieter. Notwendige Suchanfragen können an Qichacha oder PKULaw gehen.

Zusammenfassungen, Fragen, Antworten und Quellenverweise werden in Ihrem Cloud-Konto gespeichert. Das Deaktivieren des Assistenten löscht seine Zusammenfassungen und Gespräche, nicht die Originaldateien. Ein neues Gespräch löscht keine alten Einträge. Löschanträge sind auch über den auf dieser Seite genannten Kanal möglich.

Inhaltsmeldungen enthalten Ihre freiwillige Beschreibung sowie nötige Konto-, Plattform-, Gesprächs- und Bearbeitungsangaben. Sie dienen der Untersuchung und können bei aktivierter automatischer Zuordnung durch konfigurierte KI-Dienste verarbeitet werden. Vollständige Chats, Projektdateien oder Laufzeitprotokolle werden hier nicht automatisch angehängt.
