---
eyebrow: Legal
effective: Effective 2026-12-22 · Dati societari aggiornati il 2026-11-16
contents: Contents
---

# Privacy Policy

This policy explains how BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED collects, uses, stores and discloses personal data when you use [[web.host]] and the AI WorkDeck desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then OpenRouter and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- **The desktop application is local-first:** your documents, projects and work history stay on your own machine. They are not uploaded, not retained, and never used to train models.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). It is strictly necessary, so there is no consent banner to click through. No third-party analytics, no advertising, no tracking, and web fonts are self-hosted.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off in settings.
- **Three things leave the country you are in.** Content you send to the AI goes to OpenRouter in the United States. Payments go to Stripe. **Product feedback you choose to send goes to a server we operate in mainland China** — clause 7 explains why and what that means.
- **You can delete your account yourself** from your account page. We delete or anonymise your data within 30 days, except transaction records we are legally required to keep — see clause 8.
- **Your rights** — access, rectification, erasure, portability, restriction, objection, withdrawal of consent — are set out in clause 10. Write to ; we respond within one month. You may also complain to the data protection authority where you live.
- [[web.host]] e www.aiworkdeck.com sono gestiti dalla stessa società. Infrastrutture, banche dati, account, password, saldi, diritti acquistati e chiavi degli account restano separati e non sono trasferibili. Per utilizzare l’altro sito, registrati separatamente e consulta le sue condizioni e la sua informativa sulla privacy.

## 1. Who we are {#controller}

Titolare del trattamento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), costituita a Pechino, Cina. Codice unificato di credito sociale: 911101053483482356. Sede registrata: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contatto: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] e www.aiworkdeck.com sono gestiti dalla stessa società. Infrastrutture, banche dati, account, password, saldi, diritti acquistati e chiavi degli account restano separati e non sono trasferibili. Per utilizzare l’altro sito, registrati separatamente e consulta le sue condizioni e la sua informativa sulla privacy.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. Cosa raccogliamo, perché e su quale base giuridica {#collect}

Raccogliamo i dati secondo il principio della "minimizzazione", ossia solo lo stretto necessario. La tabella riporta ogni categoria di dati personali, le finalità del loro utilizzo e la base giuridica su cui ci fondiamo ai sensi del GDPR e delle norme equivalenti.

| Contesto | Dati | Finalità | Base giuridica |
| --- | --- | --- | --- |
| Registrazione | Nome utente, email, password, nome visualizzato, biografia (facoltativa) | Creazione e identificazione del tuo account, recupero dell'account, profilo pubblico | Esecuzione di un contratto (Art. 6(1)(b)) |
| Permanenza della sessione attiva | Token di sessione (nel cookie awd_session) | Mantenere attiva la tua sessione | Esecuzione di un contratto (Art. 6(1)(b)) |
| Archiviazione della password | Solo hash scrypt con salt | Verificare la tua password | Esecuzione di un contratto (Art. 6(1)(b)) |
| Pagamenti | Numero d'ordine, identificatore di pagamento Stripe, importo, valuta, stato fiscale, paese, stato del pagamento, timestamp | Ricevere pagamenti, calcolare le imposte, riconciliare, gestire rimborsi e chargeback | Contratto (Art. 6(1)(b)) + obbligo legale per gli adempimenti fiscali e contabili (Art. 6(1)(c)) |
| Wallet e transazioni | Saldo, movimenti del registro, acquisti, diritti acquisiti, guadagni dei creator | Contabilità, verifica dei diritti, liquidazione | Esecuzione di un contratto (art. 6, par. 1, lett. b) |
| Chiavi dell'account | Solo hash SHA-256 e prefisso; nessun testo in chiaro conservato | Autenticare l'applicazione desktop e i componenti aggiuntivi di Office | Esecuzione di un contratto (art. 6, par. 1, lett. b) |
| Credit AI | Chiave di runtime rilasciata dal fornitore del modello upstream (memorizzata in forma cifrata), limite di quota e totali di utilizzo | Fornire e misurare i tuoi credit AI | Esecuzione di un contratto (art. 6, par. 1, lett. b) |
| Invii su Plaza | La Skill o il plugin che invii e la tua identità di autore | Revisione, pubblicazione, distribuzione, liquidazione | Esecuzione di un contratto (art. 6, par. 1, lett. b) |
| Feedback sul prodotto | Il testo che scrivi, qualsiasi file o screenshot allegato, la versione dell'app e un identificatore di installazione | Diagnosticare il problema, risolverlo e risponderti | Il tuo consenso, dato scegliendo di inviarlo (art. 6, par. 1, lett. a) |
| Telemetria del desktop | Identificativo di installazione casuale (UUID), versione dell'app, nomi degli eventi consentiti, una chiave di sequenza di sessione, un piccolo insieme di attributi non sensibili | Misurare l'attività e l'utilizzo delle funzionalità, diagnosticare i crash | Il tuo consenso (art. 6, par. 1, lett. a); può essere disattivato in qualsiasi momento |
| Log del server | Timestamp, percorso della richiesta, codice di stato, indirizzo IP, user agent | Mantenere il servizio sicuro, mitigare gli attacchi, diagnosticare i guasti | Il nostro legittimo interesse nel gestire un servizio sicuro (art. 6, par. 1, lett. f) |
| Sincronizzazione dell'archivio del team/studio (Team Vault) | Note Markdown, allegati e nomi di file/cartelle che i membri inseriscono nell'archivio del team o dello studio; ID account dell'autore e ora di ogni revisione; blocchi delle cartelle | Sincronizzare l'archivio tra i membri del team, conservare la cronologia delle versioni e consentire il ripristino, applicare i blocchi delle cartelle | Esecuzione di un contratto (Art. 6(1)(b)) |
| Bacheca del carico di lavoro del team (facoltativa) | Per membro e giorno: minuti di attività, avvii dell'app, turni IA, chiamate a strumenti IA, numero di modifiche IA e manuali, progetti creati, attività non assegnate; per progetto: minuti, turni IA e modifiche, con il nome del progetto solo se il team condivide i nomi dei progetti (altrimenti un codice anonimo) | Mostrare una bacheca del carico di lavoro ai responsabili del team e dello studio | Esecuzione di un contratto (Art. 6(1)(b)) |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person. Turning telemetry off in settings stops it entirely; nothing else about the product changes.

Where we rely on legitimate interests, we have weighed that interest against your rights and concluded it does not override them; the processing is limited to security and fault diagnosis, and you may object at any time under clause 10.

Providing the data marked as necessary for the contract is a condition of having an account: without it we cannot create or run one. Everything based on consent is genuinely optional.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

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

We do not use the data for anything else. If we ever need to, we will ask for your consent separately. We do not use personal data for targeted advertising or differential pricing, and we do not send marketing email unless you ask us to.

## 6. Disclosure and third parties {#third-parties}

> **Recipients of add-in AI requests.** Official add-in requests reach the AI WorkDeck cloud backend, then **OpenRouter**, then the inference provider serving the selected model. Available model developers include DeepSeek, Z.ai, Moonshot AI, Alibaba/Qwen, Anthropic, Google, OpenAI and xAI. A model's developer and its inference host can differ depending on routing. Requests include the current question, necessary conversation history, the current document and references the user selects. OpenRouter and each inference provider have their own retention, training and processing-location policies; our transient processing rule does not promise third-party zero retention. See the OpenRouter provider list (https://openrouter.ai/providers/) and OpenRouter privacy policy (https://openrouter.ai/privacy/).

We do not provide your personal data to third parties except as follows. Each of these acts as our processor or as an independent controller for its own purposes, under its own published terms.

| Recipient | Data | Purpose | Location |
| --- | --- | --- | --- |
| Stripe, Inc. and Stripe Payments Europe, Ltd. | Order number, amount, currency, item description, your billing country and any tax registration number you enter; card details go to Stripe directly and never reach us | Take payment, calculate and collect tax, handle refunds and chargebacks | Ireland and United States |
| OpenRouter, Inc. | Content you send to the AI; the quota key issued for you | Route model calls, meter usage | United States |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud (Singapore) Private Limited | Server and network-level technical data for this site | Hosting and network for this site | Singapore |
| Our feedback inbox | Only the feedback you actively choose to send, with anything you attach to it | Diagnose and fix the problem you reported | Mainland China — see clause 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Controllo degli aggiornamenti dell'app.** Una volta scelto un sito, l'app desktop scarica periodicamente un manifest di aggiornamento firmato e, quando esiste una versione più recente, il pacchetto di aggiornamento o il programma di installazione corrispondente. Tutto ciò che viene scaricato è verificato, prima dell'uso, con la chiave pubblica integrata nell'app e con gli hash del manifest. Queste richieste si limitano a scaricare file; non viene caricato alcun dato di documenti, progetti o account, e il server vede il tuo indirizzo IP e l'orario della richiesta. Host utilizzati: la nostra fonte di aggiornamento www.aiworkdeck.com (percorso /update/desktop/) e i download di GitHub Release su github.com (GitHub reindirizza al proprio host di archiviazione file per fornire il file). Il sito cinese prova prima la nostra fonte di aggiornamento e poi GitHub; il sito internazionale prova prima GitHub e, **se GitHub non è raggiungibile (ad esempio da una rete della Cina continentale), ripiega sulla nostra fonte di aggiornamento**, che fornisce gli stessi file firmati. Le build pulite (clean build) usano solo la fonte di aggiornamento impressa nel programma di installazione, e le istanze isolate (ad esempio con AWD_HOME impostato) non controllano gli aggiornamenti.

**Posta in arrivo mobile delle istruzioni permanenti (inoltro in tempo reale solo in memoria, nessun archivio nel cloud).** Quando visualizzi o gestisci dal telefono le voci delle istruzioni permanenti, le richieste passano in memoria attraverso il nostro backend cloud del componente aggiuntivo già esistente (addin.aiworkdeck.com / addin.workdeck.ai) fino al tuo desktop online, che restituisce il riepilogo del rapporto e applica la tua decisione in locale; nulla viene conservato nel database cloud, su disco o nei log.

**Parlare con gli assistenti e visualizzare le istruzioni permanenti dal telefono (inoltro in tempo reale, nessun archivio nel cloud).** Quando visualizzi i tuoi assistenti e lo stato delle istruzioni permanenti sul telefono, oppure conversi con un assistente, ciò che dici, le risposte dell’assistente, nonché i nomi, i contenuti, i nomi delle pratiche, l’avanzamento e le spese degli assistenti e delle istruzioni permanenti, oltre al nome del file in lavorazione, vengono inoltrati in tempo reale tramite il nostro cloud tra il tuo telefono e il tuo computer attualmente online. La conversazione viene elaborata dal tuo computer e salvata su di esso; il cloud la inoltra solo in memoria e non la scrive in un database, non la archivia su disco e non ne registra il contenuto. Quando il tuo computer è offline, il telefono mostra soltanto che è offline.

Il profilo e i ricordi di un assistente vengono salvati solo sul tuo computer. Quando conversi con quell’assistente, o quando esegue un’istruzione permanente, vengono inviati come contesto al modello AI da te scelto.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

Il gestore e titolare del trattamento si trova nella Cina continentale; il servizio internazionale è ospitato a Singapore e utilizza fornitori in altri paesi. Se risiedi nel SEE, nel Regno Unito o in un altro paese con norme sui trasferimenti, i tuoi dati vengono trasferiti fuori da quel paese nei seguenti casi:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Cina continentale (titolare); Singapore (hosting) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| File di aggiornamento dell'app quando GitHub non è raggiungibile | Cina continentale (il nostro server di Pechino, www.aiworkdeck.com) | Necessario per la funzione di aggiornamento che usi; il server vede solo il tuo indirizzo IP e l'orario della richiesta |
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
| Orders, ledger, tax and invoicing records | Almeno 7 anni dalla fine dell’esercizio pertinente, o più a lungo se richiesto dalla legge applicabile. La chiusura dell’account non riduce questo periodo; i documenti sono conservati con accesso limitato solo per finalità contabili. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Sincronizzazione dell'archivio del team/studio (Team Vault) | Conservato finché esiste il team o lo studio; i file eliminati e le versioni precedenti restano nella cronologia per poter essere ripristinati; i contenuti scritti da un membro restano nell'archivio del team dopo la sua uscita. Contattaci per eliminare l'intero archivio di un team o di uno studio. I contenuti dell'archivio vengono inviati ai modelli di IA solo quando un membro usa una funzione di IA che li legge (ad esempio la memoria del team nella chat IA); non li usiamo per addestrare modelli |
| Bacheca del carico di lavoro del team (facoltativa) | Non viene accettato nulla finché un amministratore dello studio (per un team fuori da uno studio: un amministratore del team) non attiva la bacheca; una volta attivata, le app desktop possono inviare fino agli ultimi 30 giorni. Disattivarla nasconde i dati ma li conserva. Conservati finché il team esiste; un team che passa a un altro studio porta con sé la propria cronologia, che gli amministratori del team principale di quello studio possono vedere. Quando un membro elimina il proprio account, i suoi dati vengono anonimizzati subito e il team conserva solo totali anonimi; puoi anche chiederci di eliminarli |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Cronologia dei progetti nel backup cloud.** Disattivando la cronologia delle versioni di un progetto (e quindi eliminandone la cronologia) o eliminando il progetto, vengono eliminate anche le copie della cronologia di quel progetto dal backup cloud (se offline, alla connessione successiva); le copie nei nostri backup cifrati dei server scadono entro 28 giorni.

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
