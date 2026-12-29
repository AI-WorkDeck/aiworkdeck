---
eyebrow: Rechtliches
effective: Wirksam ab 2026-12-22 · Unternehmensangaben überarbeitet am 2026-11-16
contents: Inhalt
---

# Datenschutzerklärung

Diese Richtlinie erläutert, wie  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) personenbezogene Daten erhebt, verwendet, speichert und offenlegt, wenn Sie die AI WorkDeck-Website und Desktop-Anwendung nutzen, und welche Rechte Sie haben. Wir empfehlen, sie vollständig zu lesen; wenn Sie nur die Kurzfassung möchten, deckt die folgende Zusammenfassung das Wesentliche ab.

## Die Kurzfassung {highlights}

- **Das Office/WPS-Add-in nutzt Cloud-Verarbeitung.** Das aktuelle Dokument, der erforderliche Unterhaltungsverlauf und die von Ihnen ausgewählten Referenzen gelangen zu unserem gehosteten Backend und von dort zu Alibaba Cloud Model Studio sowie zum Inferenz-Anbieter des von Ihnen gewählten Modells. Rohdaten von Dokumenten werden nur flüchtig im Arbeitsspeicher vorgehalten; Nutzernachrichten, KI-Antworten und Begründungen bleiben gespeichert, bis Sie die Unterhaltung löschen. Siehe Ziffern 6 und 8.
- Desktop-Dokumente, Projekte und Arbeitsverlauf bleiben auf Ihrem Gerät. Beim Aufruf der Plattform-KI werden erforderliche Texte, Dateiauszüge, Bilder und Gesprächskontexte über unser chinesisches Gateway an Model Studio gesendet. Lokale Speicherung bedeutet nicht, dass Anfragen unsere Server umgehen.
- **Sechs plattformseitig bereitgestellte Dienste laufen über unsere Server** (Texterkennung, Websuche, Daten aus Handelsregistern, Wertpapier- und Finanzdaten, Suche nach Gesetzen und Rechtsprechung, Meeting-Transkription): Wir kaufen diese Dienste im Namen des Nutzers beim Anbieter ein, sodass Sie keinen eigenen Schlüssel benötigen, und die Inhalte, die jeder Aufruf erfordert, werden über uns an den Anbieter weitergeleitet. **Alle sechs Anbieter befinden sich auf dem chinesischen Festland, daher ist bei dieser Stufe keine grenzüberschreitende Übermittlung beteiligt.** Nur das Meeting-Audio wird vorübergehend auf unserer Seite gespeichert und nach Abschluss der Transkription gelöscht. Jeder dieser Dienste kann auf Ihren eigenen Schlüssel umgestellt oder deaktiviert werden. Siehe Ziffern 2, 6, 7 und 8.
- **Die Website setzt genau ein Cookie** (`awd_session`, um Sie angemeldet zu halten). Es gibt keinen Analyse-, Werbe- oder Tracking-Code von Drittanbietern, und Web-Fonts werden selbst gehostet, sodass keine Anfrage an Dritte geht.
- **Desktop-Telemetrie ist anonym:** eine zufällige Installationskennung, die App-Version und auf einer Whitelist stehende Ereignisnamen. Es wird keine IP-Adresse gespeichert, nichts mit Ihrem Konto verknüpft, keine Dokumenteninhalte sind enthalten, und es lässt sich deaktivieren.
- Der Zugang über Peking bedeutet nicht, dass jede Inferenz in Festlandchina erfolgt. Maßgeblich sind die Bereitstellungsangaben des gewählten Modells; Modelle der China Elastic Zone können Daten außerhalb Festlandchinas verarbeiten. Website-Zugriffe aus dem Ausland verwenden weiterhin einen Cache-Knoten in Singapur.
- **Um Ihre Rechte auszuüben** (Einsicht, Berichtigung, Löschung, Kontoschließung, Widerruf der Einwilligung), schreiben Sie an . Wir antworten innerhalb von fünfzehn Arbeitstagen.

## 1. Wer wir sind {#controller}

Verantwortlicher für die Datenverarbeitung: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), gegründet in Peking, China. Einheitlicher Sozialkreditcode: 911101053483482356. Eingetragene Anschrift: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Kontakt: [[support.email]].

Für alles, was den Schutz personenbezogener Daten betrifft, wenden Sie sich an . Dasselbe Postfach erreicht die für den Schutz personenbezogener Daten verantwortliche Person.

Diese Richtlinie umfasst die AI WorkDeck-Website, die Desktop-Anwendung, die Office-Add-ins und zugehörige Dienste. Sie liegt in chinesischer und englischer Fassung vor; im Falle von Abweichungen gilt die chinesische Fassung.

## 2. Was wir erheben {#collect}

Wir erheben Daten nach dem Prinzip „nicht mehr als nötig". Die Tabelle zeigt, was wir erheben, warum und auf welcher Grundlage.

| Kontext | Information | Zweck | Grundlage |
| --- | --- | --- | --- |
| Registrierung | Benutzername, E-Mail, Passwort, Anzeigename, Bio (optional) | Erstellen und Identifizieren Ihres Kontos, Kontowiederherstellung, öffentliches Profil | Erforderlich für den Abschluss und die Durchführung des Vertrags |
| Angemeldet bleiben | Sitzungstoken (im awd_session-Cookie) | Aufrechterhaltung Ihrer Sitzung | Erforderlich für die Durchführung des Vertrags |
| Passwortspeicherung | Nur gesalzener Scrypt-Hash | Überprüfung Ihres Passworts | Erforderlich für die Durchführung des Vertrags |
| Aufladungen und Zahlungen | Bestellnummer, WeChat Pay-Transaktions-ID, WeChat-openid des Zahlers, Betrag, Status, Zeitstempel | Zahlungen abwickeln, abstimmen sowie Rückerstattungen und Streitfälle bearbeiten | Vertrag + rechtliche Verpflichtung (Steuer und Buchführung) |
| Wallet und Transaktionen | Guthaben, Kontobuchungen, Käufe, Berechtigungen, Creator-Einnahmen | Buchhaltung, Berechtigungsprüfungen, Abrechnung | Erforderlich für die Durchführung des Vertrags |
| Kontoschlüssel | Nur SHA-256-Hash und Präfix; keine Klartextspeicherung | Authentifizierung der Desktop-Anwendung | Erforderlich für die Durchführung des Vertrags |
| AI-Credit | Beschränkte Aufrufberechtigungen und Kontoautorisierungsdaten, Modelle, Nutzung und Abrechnungsdaten | Bereitstellung und Abrechnung Ihres AI-Credits | Erforderlich für die Durchführung des Vertrags |
| Plaza-Einreichungen | Der Skill oder das Plugin, das bzw. das Sie einreichen, und Ihre Autorenidentität | Prüfung, Veröffentlichung, Vertrieb, Abrechnung | Zur Erfüllung des Vertrags erforderlich |
| Desktop-Telemetrie | Zufällige Installationskennung (UUID), App-Version, zugelassene Ereignisnamen, ein Konversations-Sequenzschlüssel, eine kleine Menge nicht sensibler Attribute | Aktivitäten und Feature-Nutzung messen, Abstürze diagnostizieren | Ihre Einwilligung (kann deaktiviert werden) |
| Externe Dienste von Plattformanbietern | Der Inhalt, den jeder Aufruf erfordert (das zu erkennende Bild, eine Suchanfrage, ein Firmenname, ein Ticker, ein Suchbegriff, Besprechungsaudio), plus ein Kontoeintrag ohne Inhalt (Dienst, Menge, Betrag, Zeitstempel) | Den Anbieter in Ihrem Namen aufrufen und die Nutzung erfassen | Zur Erfüllung des Vertrags erforderlich (Ihr Aufruf ist die Anfrage) |
| Serverprotokolle | Zeitstempel, Anforderungspfad, Statuscode, IP-Adresse | Sicherheit, Fehlerbehebung, Angriffsabwehr | Angemessen erforderliche Sicherheitswartung + gesetzliche Verpflichtung |
| Synchronisierung des Team-/Kanzlei-Wissensspeichers (Team Vault) | Markdown-Notizen, Anhänge sowie Datei- und Ordnernamen, die Mitglieder im Team- oder Kanzleispeicher ablegen; Konto-ID des Autors und Zeitpunkt jeder Revision; Ordnersperren | Speicher zwischen Teammitgliedern synchronisieren, Versionsverlauf aufbewahren und Wiederherstellung ermöglichen, Ordnersperren durchsetzen | Erforderlich für den Abschluss und die Durchführung des Vertrags |
| Team-Arbeitslast-Board (optional) | Pro Mitglied und Tag: aktive Minuten, App-Starts, KI-Runden, KI-Werkzeugaufrufe, Anzahl KI- und manueller Bearbeitungen, angelegte Projekte, nicht zugewiesene Aufgaben; pro Projekt: Minuten, KI-Runden und Bearbeitungen, mit Projektname nur, wenn das Team Projektnamen teilt (sonst ein anonymer Code) | Team- und Kanzleiverantwortlichen ein Arbeitslast-Board anzeigen | Erforderlich für den Abschluss und die Durchführung des Vertrags |

> **Zur Telemetrie:** die IP-Adresse einer Telemetrie-Anfrage wird nur im Arbeitsspeicher zur Ratenbegrenzung verwendet und **niemals in die Datenbank geschrieben**. Es wird keine Verbindung zwischen der zufälligen Installationskennung und Ihrem Konto gespeichert, daher können wir die Telemetrie nicht auf eine Person zurückverfolgen.

## 3. Was wir nicht erfassen {#not-collect}

Die folgenden Ausführungen zu Dokumenten und AI-Konversationen betreffen die lokale Desktop-Nutzung. Das Office-/WPS-Add-in verarbeitet Dokumente und Konversationen über unser gehostetes Backend, wie in den Klauseln 6 und 8 erläutert. Ansonsten erfassen wir Folgendes nicht aktiv:

- Ihre Dokumente, Akten oder Projektdateien und deren Inhalte — die Desktop-Anwendung ist lokal-first und diese bleiben auf Ihrem Gerät. **Wenn Sie einen bestimmten Inhalt an einen bestimmten externen Dienst übergeben** (ein Bild zur Texterkennung, eine Aufnahme zur Transkription): dann leiten wir den Teil davon, den der Aufruf erfordert, an den Anbieter weiter. Abgesehen von Besprechungsaudio, das nur kurz vorgehalten wird, behalten wir nichts davon (siehe Klauseln 6 und 8);
- Desktop-Unterhaltungen werden beim Aufruf der Plattform-KI über das chinesische Gateway weitergeleitet; Abrechnungsprotokolle und -bücher speichern keine Gesprächsinhalte. Für Speicherung und Löschung von Add-in-Unterhaltungen gelten die Abschnitte 6 und 8.
- Sensible personenbezogene Informationen wie Telefonnummern, Ausweisnummern, Gesichtsbilder oder Fingerabdrücke;
- Standort, Kontakte, Anruflisten, Nachrichten oder Fotobibliotheken;
- Ihre Aktivitäten außerhalb dieses Dienstes — wir betreiben keine Analyse- oder Werbe-SDKs von Drittanbietern.

Wir verwenden keine Ihrer Inhalte zum Trainieren von Modellen und verkaufen keine personenbezogenen Informationen.

## 4. Cookies {#cookies}

Die Website setzt ein Cookie:

| Name | Zweck | Attribute | Lebensdauer |
| --- | --- | --- | --- |
| awd_session | Hält Sie angemeldet | HttpOnly, SameSite=Lax | 30 Tage |

Dieses Cookie ist unbedingt erforderlich für die Anmeldung und kann nicht deaktiviert werden, solange Sie angemeldet bleiben bleiben. Wir verwenden keine Analyse-, Werbe- oder Cross-Site-Tracking-Cookies. Web-Schriftarten werden beim Build in die Website eingebunden, sodass beim Laden einer Seite keine Schriftanfrage an Dritte gestellt wird.

Sie können das Cookie in Ihrem Browser löschen; die Wirkung ist dieselbe wie beim Abmelden.

## 5. Wie wir die Daten verwenden {#use}

- Betrieb des Dienstes: Identifizierung von Konten, Prüfung von Ansprüchen, Abrechnung von Gebühren, Bereitstellung dessen, was Sie gekauft haben;
- Sicherheit: Erkennung anomalouser Anmeldungen und Missbrauchs, Ratenbegrenzung, Abwehr von Angriffen, Diagnose von Störungen;
- Verbesserung des Produkts: aggregierte Statistiken aus anonymer Telemetrie, die zeigen, welche Funktionen genutzt werden und wo Nutzer abspringen;
- Rechtliche Verpflichtungen: Aufbewahrung von Aufzeichnungen, die nach Steuer-, Rechnungslegungs- und Cybersicherheitsvorschriften erforderlich sind;
- Kommunikation mit Ihnen: Dienständerungen, Sicherheitsvorfälle, Änderungen der Bedingungen.

Wir verwenden die Informationen für nichts anderes. Sollten wir dies jemals benötigen, werden wir separat um Ihre Zustimmung bitten. Wir führen keine automatisierte Entscheidungsfindung durch und verwenden personenbezogene Informationen nicht für gezielte Werbung oder differenzierte Preisgestaltung.

## 6. Offenlegung und Dritte {#third-parties}

> Die Plattform-KI der China-Website (Desktop-Chat, Office/WPS-Add-ins und KI-gestützte Skill-Erstellung) wird über den chinesischen Server von AI WorkDeck an den Pekinger Zugangspunkt von Alibaba Cloud Model Studio und den jeweiligen Modellanbieter weitergeleitet. Das Gateway erfasst im Abrechnungsbuch Konto, Modell, Nutzung und Kosten, nicht die weitergeleiteten Inhalte. Die bisherigen Speicherregeln für Add-in-Unterhaltungen und Skills bleiben bestehen. Für Model Studio und die Inferenzanbieter gelten deren eigene Speicher-, Trainings- und Standortregeln. Unsere Gateway-Regeln garantieren keine Speicherfreiheit bei Dritten. Modellbereitstellung: https://help.aliyun.com/zh/model-studio/beijing-access-information

Wir geben Ihre personenbezogenen Informationen nicht an Dritte weiter, außer wie folgt:

| Empfänger | Information | Zweck | Standort |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Bestellnummer, Betrag, Artikelbeschreibung | Zahlungseinzug, Rückerstattungen, Abstimmung | Festlandchina |
| Alibaba Cloud Model Studio und die jeweiligen Modellanbieter | Aktuelle Frage, erforderlicher Gesprächsverlauf, Dateiauszüge und Bilder | Modellinferenz, Nutzungsmessung und Abrechnung | Zugang über Peking; Verarbeitung je nach Modellbereitstellung auch außerhalb Festlandchinas |
| GitHub, Inc. | Netzwerkanfragedaten beim Herunterladen von Installationsprogrammen | Hosting von Installationsprogrammen und Open-Source-Code | USA |
| Alibaba Cloud Computing Ltd. | Technische Daten auf Server- und Netzwerkebene | Hosting und Netzwerkbeschleunigung | Festlandchina + Singapur-Knoten |
| Alibaba Cloud (Tingwu) | Ihre Besprechungsaudios und deren Transkript | Sprachtranskription und Sprechertrennung | Festlandchina |
| Alibaba Cloud (OCR) | Das Bild, das Sie zur Erkennung einreichen | Texterkennung in Bildern | Festlandchina |
| Bocha (Websuche) | Your search query | Return web search results | Mainland China |
| Qichacha | The company name or unified social credit code you look up | Return company registry data | Mainland China |
| Tushare | The ticker and fields you query | Return securities and financial data | Mainland China |
| PKULaw | Your statute and case law search term | Return statute and case law results | Mainland China |

> **How the six platform-sourced services flow.** The last six rows are the vendors behind the "platform-sourced" tier: we buy from them on your behalf, so you need no key of your own, and the content each call requires is relayed to the vendor through our servers and metered against your balance. **All six are inside mainland China**, so this tier involves no cross-border transfer. We do not log, store or train on what we relay; the sole exception is meeting audio, which is held briefly in our object storage so the transcription service can read it and is deleted once that finishes (see clause 8). Any of them can be switched, under Settings → Platform Services in the desktop app, to your own key (the app then talks to that vendor directly, bypassing us) or turned off entirely.

> Die Plattform-KI der China-Website (Desktop-Chat, Office/WPS-Add-ins und KI-gestützte Skill-Erstellung) wird über den chinesischen Server von AI WorkDeck an den Pekinger Zugangspunkt von Alibaba Cloud Model Studio und den jeweiligen Modellanbieter weitergeleitet. Das Gateway erfasst im Abrechnungsbuch Konto, Modell, Nutzung und Kosten, nicht die weitergeleiteten Inhalte. Die bisherigen Speicherregeln für Add-in-Unterhaltungen und Skills bleiben bestehen. Der Zugang über Peking bedeutet nicht, dass jede Inferenz in Festlandchina erfolgt. Maßgeblich sind die Bereitstellungsangaben des gewählten Modells; Modelle der China Elastic Zone können Daten außerhalb Festlandchinas verarbeiten. Website-Zugriffe aus dem Ausland verwenden weiterhin einen Cache-Knoten in Singapur.

**Update-Prüfungen der App.** Sobald eine Website gewählt ist, lädt die Desktop-App regelmäßig ein signiertes Update-Manifest herunter und, wenn eine neuere Version vorliegt, das passende Update-Paket oder Installationsprogramm. Alles Heruntergeladene wird vor der Verwendung mit dem in die App eingebauten öffentlichen Schlüssel und den Hashwerten im Manifest geprüft. Diese Anfragen rufen nur Dateien ab; es werden keine Dokument-, Projekt- oder Kontodaten hochgeladen, und der Server sieht Ihre IP-Adresse und den Zeitpunkt der Anfrage. Verwendete Hosts: unsere Update-Quelle [[web.host]] (Pfad /update/desktop/) und GitHub-Release-Downloads auf github.com (GitHub leitet zur Auslieferung auf einen eigenen Dateispeicher-Host weiter). Die China-Website versucht zuerst unsere Update-Quelle und dann GitHub; die internationale Website versucht zuerst GitHub und **greift, wenn GitHub nicht erreichbar ist (etwa in einem Netz in Festlandchina), auf unsere Update-Quelle zurück**, die dieselben signierten Dateien bereitstellt. Clean Builds verwenden nur die im Installationsprogramm hinterlegte Update-Quelle, und isolierte Instanzen (etwa mit gesetztem AWD_HOME) suchen nicht nach Updates.

**Mobiler Eingang für Daueranweisungen (Live-Weiterleitung nur im Arbeitsspeicher, keine Cloud-Speicherung).** Wenn Sie Einträge zu Daueranweisungen auf dem Mobilgerät ansehen oder bearbeiten, werden die Anfragen im Arbeitsspeicher über unser bestehendes Add-in-Cloud-Backend (addin.aiworkdeck.com / addin.workdeck.ai) an Ihren online befindlichen Desktop weitergeleitet, der die Berichtszusammenfassung zurückgibt und Ihre Entscheidung lokal umsetzt; nichts wird in der Cloud-Datenbank, auf Datenträgern oder in Protokollen gespeichert.

**Mit Assistenten sprechen und Daueranweisungen auf dem Mobilgerät ansehen (Live-Weiterleitung, keine Cloud-Speicherung).** Wenn Sie auf Ihrem Smartphone Ihre Assistenten und den Status von Daueranweisungen ansehen oder mit einem Assistenten chatten, werden Ihre Eingaben, die Antworten des Assistenten sowie Namen, Inhalte, Fallnamen, Fortschritt und Kosten der Assistenten und Daueranweisungen und der Name der gerade bearbeiteten Datei über unsere Cloud live zwischen Ihrem Smartphone und Ihrem derzeit online befindlichen Computer weitergeleitet. Das Gespräch wird von Ihrem Computer verarbeitet und auf ihm gespeichert; die Cloud leitet es nur im Arbeitsspeicher weiter und schreibt es weder in eine Datenbank noch speichert sie es auf einem Datenträger oder protokolliert seinen Inhalt. Ist Ihr Computer offline, zeigt Ihr Smartphone nur an, dass er offline ist.

Das Profil und die Erinnerungen eines Assistenten werden nur auf Ihrem Computer gespeichert. Wenn Sie mit diesem Assistenten chatten oder er eine Daueranweisung ausführt, werden sie als Kontext an das von Ihnen gewählte AI-Modell gesendet.

We may also disclose information where the law requires: cooperating with judicial or administrative authorities, where necessary to protect the public interest or someone's vital interests, or where you have made the information public yourself. In a merger, division or transfer of assets we will transfer personal information along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy or seek your consent afresh.

## 7. Transfers outside mainland China {#cross-border}

Given the architecture described above, your information is transferred outside mainland China in the following cases:

- Der Zugang über Peking bedeutet nicht, dass jede Inferenz in Festlandchina erfolgt. Maßgeblich sind die Bereitstellungsangaben des gewählten Modells; Modelle der China Elastic Zone können Daten außerhalb Festlandchinas verarbeiten. Website-Zugriffe aus dem Ausland verwenden weiterhin einen Cache-Knoten in Singapur.
- Downloading a desktop installer sends your request to GitHub, Inc. in the United States;
- Ist unsere Update-Quelle nicht erreichbar, lädt die Desktop-App dieselben signierten Update-Dateien von GitHub, Inc. in den Vereinigten Staaten;
- Visitors outside mainland China are served by a cache node in Singapore, which fetches from the origin server in Beijing.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> Eigene Schlüssel verwenden die Verbindung und Richtlinien des konfigurierten Anbieters; vollständig lokale Modelle verarbeiten Inhalte auf Ihrem Gerät. Die Verarbeitungsorte ergeben sich aus den Bereitstellungsangaben des Modells. Installationsdateien werden weiterhin über GitHub verteilt.

As required by the Personal Information Protection Law, we tell you separately the name and contact details of each overseas recipient, the purpose and method of processing, the categories of information involved and how to exercise your rights against that recipient, and we obtain your separate consent. You may withdraw that consent at any time; we will then stop the corresponding transfer, though the related features will no longer work.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Category | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of closure |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger and invoicing records | At least 10 years from completion of the transaction (Article 29 of the Detailed Rules for the Implementation of the Tax Collection and Administration Law); closing your account does not shorten this |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Content relayed for platform-sourced calls | Not retained. It passes through our servers only while that call is being made |
| Meeting audio files | Deleted by the program as soon as transcription finishes or the task fails; a 24-hour lifecycle rule on the object storage clears anything missed. The transcript is not kept on our side once returned to the desktop app |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 6 months (Article 21 of the Cybersecurity Law requires no less than 6 months) |
| Synchronisierung des Team-/Kanzlei-Wissensspeichers (Team Vault) | Gespeichert, solange das Team oder die Kanzlei besteht; gelöschte Dateien und frühere Versionen bleiben als Verlauf erhalten, damit sie wiederhergestellt werden können; von einem Mitglied verfasste Inhalte bleiben nach dessen Austritt im Teamspeicher. Kontaktieren Sie uns, um den gesamten Speicher eines Teams oder einer Kanzlei zu löschen. Speicherinhalte werden nur dann an KI-Modelle gesendet, wenn ein Mitglied eine KI-Funktion nutzt, die sie liest (zum Beispiel das Team-Gedächtnis im KI-Chat); wir verwenden sie nicht zum Trainieren von Modellen |
| Team-Arbeitslast-Board (optional) | Es wird nichts angenommen, bis ein Kanzlei-Admin (bei Teams ohne Kanzlei: ein Team-Admin) das Board einschaltet; danach können Desktops bis zu 30 Tage nachreichen. Ausschalten blendet die Daten aus, behält sie aber. Gespeichert, solange das Team besteht; ein Team, das in eine andere Kanzlei wechselt, nimmt seinen Verlauf mit, den die Admins des Hauptteams dieser Kanzlei dann sehen können. Löscht ein Mitglied sein Konto, werden seine Daten sofort anonymisiert und das Team behält nur anonyme Summen; Sie können uns auch um Löschung bitten |

**Gelöschte Sicherungsdateien.** Nachdem Ihr Computer die Löschung einer Datei mit der Cloud synchronisiert hat, wird die Kopie in der Cloud noch bis zu 30 Tage aufbewahrt, falls sie wiederhergestellt werden muss. In dieser Zeit wird sie auf Ihrem Smartphone nicht angezeigt und nicht auf Ihren belegten Cloud-Speicher angerechnet; danach beginnt die Entfernung, die bei einem Fehlschlag weiter wiederholt wird. Wenn Sie die Cloud-Dateisicherung ausschalten, das gesamte Projekt löschen oder Ihr Konto löschen, entfällt diese Frist und die Bereinigung beginnt sofort.

**Projektverlauf in der Cloud-Sicherung.** Wenn Sie den Versionsverlauf eines Projekts ausschalten (und damit seinen Verlauf löschen) oder das Projekt löschen, werden auch die Verlaufskopien dieses Projekts aus der Cloud-Sicherung gelöscht (offline: bei der nächsten Verbindung); Kopien in unseren verschlüsselten Server-Backups verfallen innerhalb von 28 Tagen.

Beyond these periods we delete or anonymise. Where the law requires longer, the law governs.

## 9. How we protect it {#security}

- Im Transit: HTTPS wird siteweite durchgesetzt;
- Passwörter: gespeichert als scrypt-Hashes mit Salt – wir können Ihr Original-Passwort nicht wiederherstellen;
- Account-Schlüssel: es werden nur Hash und Präfix gespeichert; der Klartext wird Ihnen einmalig bei der Generierung angezeigt und existiert danach nirgendwo in unseren Systemen;
- Modell-Schlüssel: verschlüsselt gespeichert;
- Zugriffskontrolle: Produktionszugriff ist auf die Personen beschränkt, die ihn benötigen;
- Beständigkeit: Finanzdaten werden transaktional geschrieben und regelmäßig gesichert.

Kein System ist vollkommen sicher. Sollten personenbezogene Daten auf eine Weise offengelegt, verändert oder verloren werden, die Sie schädigen könnte, ergreifen wir umgehend Abhilfemaßnahmen und benachrichtigen Sie sowie die zuständigen Behörden, wie es das Gesetz verlangt.

## 10. Ihre Rechte {#rights}

Nach dem Gesetz zum Schutz personenbezogener Daten haben Sie die folgenden Rechte in Bezug auf die personenbezogenen Daten, die wir verarbeiten:

- **Einsicht und Kopie** — herausfinden, welche Daten wir über Sie speichern, und eine Kopie erhalten;
- **Berichtigung und Vervollständigung** — unrichtige oder unvollständige Angaben korrigieren lassen; Kontodaten können Sie auch selbst bearbeiten;
- **Löschung** — wenn der Zweck erfüllt ist, Sie Ihre Einwilligung widerrufen oder wir unrechtmäßig verarbeitet haben;
- **Übertragbarkeit** — Ihre Daten an einen anderen von Ihnen benannten Verantwortlichen übertragen lassen, sofern die von der nationalen Cyberbehörde festgelegten Bedingungen erfüllt sind;
- **Widerruf der Einwilligung** — für alles, was auf Basis einer Einwilligung verarbeitet wird, etwa Telemetrie und grenzüberschreitende Übermittlungen;
- **Einschränkung oder Widerspruch** — uns bitten, bestimmte Verarbeitungen einzuschränken oder zu verweigern;
- **Erläuterung** — uns bitten, diese Richtlinie und unsere Verarbeitungsregeln zu erläutern;
- **Schließung Ihres Kontos** — jederzeit, wonach wir Ihre Daten gemäß Ziffer 8 behandeln.

So machen Sie davon Gebrauch: Bearbeiten Sie Ihre Daten und widerrufen Sie Account-Schlüssel selbst in Ihrem Konto; wenden Sie sich in allen anderen Fällen schriftlich an und geben Sie Ihr Konto und Ihr Anliegen an. Wir bitten Sie ggf. zunächst, Ihre Identität zu bestätigen. Wir antworten innerhalb von fünfzehn Werktagen und erläutern, falls ein komplexer Antrag mehr Zeit benötigt.

Ein naher Angehöriger eines verstorbenen Nutzers kann die Rechte auf Einsicht, Kopie, Berichtigung und Löschung in Bezug auf die relevanten personenbezogenen Daten dieses Nutzers ausüben, sofern der Nutzer zu Lebzeiten nichts anderes verfügt hat.

## 11. Minderjährige {#minors}

Der Service richtet sich an Fachkräfte und wird Kindern unter 14 Jahren nicht angeboten. Wir erheben wissentlich keine personenbezogenen Daten von Kindern. Sollten wir feststellen, dass wir solche ohne vorherige Zustimmung des Erziehungsberechtigten erhoben haben, löschen wir sie umgehend.

Erziehungsberechtigte, die von einem solchen Fall Kenntnis erlangen, erreichen uns unter .

## 12. Änderungen dieser Richtlinie {#changes}

Wir können diese Richtlinie überarbeiten. Bei wesentlichen Änderungen von Zwecken, Methoden oder Kategorien von Daten werden wir Sie per Website-Ankündigung oder E-Mail informieren, bevor sie in Kraft treten, und – wo das Gesetz es verlangt – eine erneute Einwilligung einholen.

Frühere Versionen stellen wir auf Anfrage per E-Mail bereit.

## 13. Contact and complaints {#contact}

For any question, comment or complaint about this policy or our handling of personal information, write to . We reply within fifteen working days.

If you believe our processing has harmed your rights and our reply does not resolve it, you may also complain to the local cyberspace, telecommunications, public security or market regulation authorities, or pursue the dispute resolution route set out in the Terms of Service.
