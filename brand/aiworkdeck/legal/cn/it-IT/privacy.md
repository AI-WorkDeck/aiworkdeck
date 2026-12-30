---
eyebrow: Note legali
effective: Con effetto dal 2026-12-22 · Dati societari aggiornati il 2026-11-16
contents: Indice dei contenuti
---

# Informativa sulla privacy

La presente informativa spiega come  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) raccoglie, utilizza, archivia e divulghe le informazioni personali quando utilizzi il sito web e l'applicazione desktop di AI WorkDeck, e quali diritti ti spettano. Ti consigliamo di leggerla per intero; se desideri solo i punti essenziali, il riepilogo riportato di seguito li copre.

## La versione breve {highlights}

- **Il componente aggiuntivo per Office/WPS utilizza l'elaborazione nel cloud.** Il documento corrente, la cronologia delle conversazioni necessaria e i riferimenti selezionati arrivano al nostro backend ospitato, quindi a Alibaba Cloud Model Studio e al fornitore di inferenza che serve il modello da te selezionato. I corpi grezzi dei documenti utilizzano memoria temporanea; i messaggi degli utenti, le risposte dell'AI e il ragionamento restano memorizzati finché non elimini la conversazione. Vedi le clausole 6 e 8.
- Documenti, progetti e cronologia di lavoro desktop restano sul dispositivo. Quando si usa l’IA della piattaforma, testi, estratti, immagini e contesto necessari passano dal gateway cinese a Model Studio. La conservazione locale non significa che le richieste evitino i nostri server.
- **Sei servizi provenienti dalla piattaforma transitano per i nostri server** (riconoscimento del testo, ricerca sul web, dati del registro delle imprese, dati su titoli e finanza, ricerca di normative e giurisprudenza, trascrizione di riunioni): li acquistiamo dal fornitore per tuo conto, così non ti serve una chiave propria, e il contenuto richiesto da ciascuna chiamata viene inoltrato tramite noi a quel fornitore. **Tutti e sei i fornitori si trovano nella Cina continentale, quindi questa fascia non comporta trasferimenti transfrontalieri.** Solo l'audio delle riunioni viene conservato brevemente da noi ed eliminato al termine della trascrizione. Ciascuno di essi può essere impostato con la tua chiave o disattivato. Vedi le clausole 2, 6, 7 e 8.
- **Il sito imposta esattamente un cookie** (`awd_session`, per mantenerti connesso). Non è presente codice di terze parti per analisi, pubblicità o tracciamento, e i font web sono auto-ospitati, quindi nessuna richiesta viene inviata a terzi.
- **La telemetria desktop è anonima**: un identificativo di installazione casuale, la versione dell'app e i nomi degli eventi consentiti. Nessun indirizzo IP viene memorizzato, nulla viene collegato al tuo account, nessun contenuto di documenti è incluso e può essere disattivata.
- L’accesso da Pechino non significa che ogni inferenza avvenga nella Cina continentale. Vale il luogo di distribuzione del modello scelto; i modelli China Elastic Zone possono trattare dati fuori dalla Cina continentale. Gli accessi al sito dall’estero usano ancora un nodo cache a Singapore.
- **Per esercitare i tuoi diritti** (accesso, rettifica, cancellazione, chiusura dell'account, revoca del consenso), scrivi a . Rispondiamo entro quindici giorni lavorativi.

## 1. Chi siamo {#controller}

Titolare del trattamento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), costituita a Pechino, Cina. Codice unificato di credito sociale: 911101053483482356. Sede registrata: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contatto: [[support.email]].

Per qualsiasi questione relativa alla protezione delle informazioni personali, contatta . Lo stesso indirizzo raggiunge la persona responsabile della protezione delle informazioni personali.

La presente informativa copre il sito web AI WorkDeck, l'applicazione desktop, i componenti aggiuntivi per Office e i servizi correlati. È redatta in cinese e in inglese; in caso di discrepanza, prevale la versione cinese.

## 2. Cosa raccogliamo {#collect}

Raccogliamo dati secondo un criterio di "non più del necessario". La tabella illustra cosa raccogliamo, perché e su quale base.

| Contesto | Informazioni | Finalità | Base giuridica |
| --- | --- | --- | --- |
| Registrazione | Nome utente, email, password, nome visualizzato, biografia (facoltativa) | Create and identify your account, account recovery, public profile | Necessary to enter into and perform the contract |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Necessary to perform the contract |
| Password storage | Salted scrypt hash only | Verify your password | Necessary to perform the contract |
| Top-ups and payments | Order number, WeChat Pay transaction ID, payer WeChat openid, amount, status, timestamps | Take payment, reconcile, handle refunds and disputes | Contract + legal obligation (tax and bookkeeping) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Necessary to perform the contract |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application | Necessary to perform the contract |
| AI credit | Credenziali limitate e autorizzazioni dell’account, modelli, utilizzo e registrazioni contabili | Provision and meter your AI credit | Necessary to perform the contract |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Necessary to perform the contract |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a conversation sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (can be switched off) |
| Platform-sourced external services | The content each call requires (the image to recognize, a search query, a company name, a ticker, a search term, meeting audio), plus one ledger entry containing no content (service, quantity, amount, timestamp) | Call the vendor on your behalf and meter the usage | Necessary to perform the contract (your call is the request) |
| Server logs | Timestamp, request path, status code, IP address | Security, troubleshooting, attack mitigation | Reasonably necessary security maintenance + legal obligation |
| Sincronizzazione dell'archivio del team/studio (Team Vault) | Note Markdown, allegati e nomi di file/cartelle che i membri inseriscono nell'archivio del team o dello studio; ID account dell'autore e ora di ogni revisione; blocchi delle cartelle | Sincronizzare l'archivio tra i membri del team, conservare la cronologia delle versioni e consentire il ripristino, applicare i blocchi delle cartelle | Necessary to enter into and perform the contract |
| Bacheca del carico di lavoro del team (facoltativa) | Per membro e giorno: minuti di attività, avvii dell'app, turni IA, chiamate a strumenti IA, numero di modifiche IA e manuali, progetti creati, attività non assegnate; per progetto: minuti, turni IA e modifiche, con il nome del progetto solo se il team condivide i nomi dei progetti (altrimenti un codice anonimo) | Mostrare una bacheca del carico di lavoro ai responsabili del team e dello studio | Necessary to enter into and perform the contract |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device. **When you hand a specific piece of content to a specific external service** (an image to text recognition, a recording to transcription): we then relay the part of it that the call requires to the vendor. Apart from meeting audio held briefly, we retain none of it (see clauses 6 and 8);
- Le conversazioni desktop passano dal gateway cinese durante l’uso dell’IA della piattaforma; i registri di fatturazione non ne conservano il contenuto. Conservazione e cancellazione delle conversazioni dei componenti seguono le clausole 6 e 8.
- Sensitive personal information such as phone numbers, ID numbers, facial images or fingerprints;
- Location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK.

We do not use any of your content to train models, and we do not sell personal information.

## 4. Cookies {#cookies}

The site sets one cookie:

| Name | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax | 30 days |

This cookie is strictly necessary for signing in and cannot be disabled while staying signed in. We use no analytics, advertising or cross-site tracking cookies. Web fonts are bundled into the site at build time, so loading a page makes no font request to any third party.

You can delete the cookie in your browser; the effect is the same as signing out.

## 5. How we use it {#use}

- Running the service: identifying accounts, checking entitlements, settling charges, delivering what you bought;
- Security: spotting anomalous sign-ins and abuse, rate limiting, mitigating attacks, diagnosing faults;
- Improving the product: aggregate statistics from anonymous telemetry showing which features get used and where people drop off;
- Legal obligations: keeping records required by tax, accounting and cybersecurity rules;
- Communicating with you: service changes, security incidents, changes to the terms.

We do not use the information for anything else. If we ever need to, we will ask for your consent separately. We do not carry out automated decision-making, and we do not use personal information for targeted messaging or differential pricing.

## 6. Disclosure and third parties {#third-parties}

> L’IA della piattaforma del sito cinese (chat desktop, componenti Office/WPS e creazione di Skill con IA) passa dal server cinese di AI WorkDeck al punto di accesso di Pechino di Alibaba Cloud Model Studio e al fornitore del modello. Il registro contabile del gateway conserva account, modello, utilizzo e costi, non i contenuti inoltrati. Restano invariate le regole di conservazione delle conversazioni dei componenti e delle Skill. Model Studio e i fornitori d’inferenza applicano le proprie politiche di conservazione, addestramento e localizzazione. Le regole del gateway non garantiscono conservazione zero presso terzi. Distribuzione dei modelli: https://help.aliyun.com/zh/model-studio/beijing-access-information

We do not provide your personal information to third parties except as follows:

| Recipient | Information | Purpose | Location |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Order number, amount, item description | Collect payment, refunds, reconciliation | Mainland China |
| Alibaba Cloud Model Studio e gli effettivi fornitori dei modelli | Domanda attuale, cronologia necessaria, estratti di file e immagini | Inferenza, misurazione dell’utilizzo e regolamento | Accesso da Pechino; trattamento secondo la distribuzione del modello, anche fuori dalla Cina continentale |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud Computing Ltd. | Server and network-level technical data | Hosting and network acceleration | Mainland China + Singapore node |
| Alibaba Cloud (Tingwu) | Your meeting audio and its transcript | Speech transcription and speaker separation | Mainland China |
| Alibaba Cloud (OCR) | The image you submit for recognition | Image text recognition | Cina continentale |
| Bocha (ricerca web) | La tua query di ricerca | Restituisce i risultati della ricerca web | Cina continentale |
| Qichacha | Il nome dell'azienda o il codice di credito sociale unificato che cerchi | Restituisce i dati del registro delle imprese | Cina continentale |
| Tushare | Il ticker e i campi che interroghi | Restituisce dati di borsa e finanziari | Cina continentale |
| PKULaw | Il termine di ricerca per normative e giurisprudenza | Restituisce i risultati relativi a normative e giurisprudenza | Cina continentale |

> **Come fluiscono i sei servizi forniti tramite piattaforma.** Le ultime sei righe sono i fornitori behind del livello "fornito tramite piattaforma": acquistiamo da loro per conto tuo, quindi non ti serve una chiave propria, e il contenuto richiesto da ciascuna chiamata viene inoltrato al fornitore attraverso i nostri server e addebitato sul tuo saldo. **Tutti e sei si trovano nella Cina continentale**, quindi questo livello non comporta alcun trasferimento transfrontaliero. Non registriamo, archiviamo né usiamo per addestramento ciò che inoltriamo; l'unica eccezione è l'audio delle riunioni, che viene conservato brevemente nel nostro object storage affinché il servizio di trascrizione possa leggerlo, e viene eliminato una volta completata l'elaborazione (vedi clausola 8). Ciascuno di essi può essere sostituito, in Impostazioni → Servizi Piattaforma nell'app desktop, con la tua chiave (l'app comunicherà quindi direttamente con quel fornitore, bypassandoci) o disattivato del tutto.

> L’IA della piattaforma del sito cinese (chat desktop, componenti Office/WPS e creazione di Skill con IA) passa dal server cinese di AI WorkDeck al punto di accesso di Pechino di Alibaba Cloud Model Studio e al fornitore del modello. Il registro contabile del gateway conserva account, modello, utilizzo e costi, non i contenuti inoltrati. Restano invariate le regole di conservazione delle conversazioni dei componenti e delle Skill. L’accesso da Pechino non significa che ogni inferenza avvenga nella Cina continentale. Vale il luogo di distribuzione del modello scelto; i modelli China Elastic Zone possono trattare dati fuori dalla Cina continentale. Gli accessi al sito dall’estero usano ancora un nodo cache a Singapore.

**Controllo degli aggiornamenti dell'app.** Una volta scelto un sito, l'app desktop scarica periodicamente un manifest di aggiornamento firmato e, quando esiste una versione più recente, il pacchetto di aggiornamento o il programma di installazione corrispondente. Tutto ciò che viene scaricato è verificato, prima dell'uso, con la chiave pubblica integrata nell'app e con gli hash del manifest. Queste richieste si limitano a scaricare file; non viene caricato alcun dato di documenti, progetti o account, e il server vede il tuo indirizzo IP e l'orario della richiesta. Host utilizzati: la nostra fonte di aggiornamento [[web.host]] (percorso /update/desktop/) e i download di GitHub Release su github.com (GitHub reindirizza al proprio host di archiviazione file per fornire il file). Il sito cinese prova prima la nostra fonte di aggiornamento e poi GitHub; il sito internazionale prova prima GitHub e, **se GitHub non è raggiungibile (ad esempio da una rete della Cina continentale), ripiega sulla nostra fonte di aggiornamento**, che fornisce gli stessi file firmati. Le build pulite (clean build) usano solo la fonte di aggiornamento impressa nel programma di installazione, e le istanze isolate (ad esempio con AWD_HOME impostato) non controllano gli aggiornamenti.

**Posta in arrivo mobile delle istruzioni permanenti (inoltro in tempo reale solo in memoria, nessun archivio nel cloud).** Quando visualizzi o gestisci dal telefono le voci delle istruzioni permanenti, le richieste passano in memoria attraverso il nostro backend cloud del componente aggiuntivo già esistente (addin.aiworkdeck.com / addin.workdeck.ai) fino al tuo desktop online, che restituisce il riepilogo del rapporto e applica la tua decisione in locale; nulla viene conservato nel database cloud, su disco o nei log.

**Parlare con gli assistenti e visualizzare le istruzioni permanenti dal telefono (inoltro in tempo reale, nessun archivio nel cloud).** Quando visualizzi i tuoi assistenti e lo stato delle istruzioni permanenti sul telefono, oppure conversi con un assistente, ciò che dici, le risposte dell’assistente, nonché i nomi, i contenuti, i nomi delle pratiche, l’avanzamento e le spese degli assistenti e delle istruzioni permanenti, oltre al nome del file in lavorazione, vengono inoltrati in tempo reale tramite il nostro cloud tra il tuo telefono e il tuo computer attualmente online. La conversazione viene elaborata dal tuo computer e salvata su di esso; il cloud la inoltra solo in memoria e non la scrive in un database, non la archivia su disco e non ne registra il contenuto. Quando il tuo computer è offline, il telefono mostra soltanto che è offline.

Il profilo e i ricordi di un assistente vengono salvati solo sul tuo computer. Quando conversi con quell’assistente, o quando esegue un’istruzione permanente, vengono inviati come contesto al modello AI da te scelto.

Potremmo inoltre divulgare informazioni quando la legge lo richiede: collaborando con autorità giudiziarie o amministrative, quando necessario per proteggere l'interesse pubblico o interessi vitali di una persona, o quando tu stesso abbia reso pubbliche le informazioni. In caso di fusione, scissione o trasferimento di asset, trasferiremo le informazioni personali insieme all'attività, comunicandoti in anticipo nome e recapiti del destinatario; il destinatario dovrà continuare a rispettare questa informativa o richiedere nuovamente il tuo consenso.

## 7. Trasferimenti al di fuori della Cina continentale {#cross-border}

Data l'architettura descritta sopra, le tue informazioni vengono trasferite al di fuori della Cina continentale nei seguenti casi:

- L’accesso da Pechino non significa che ogni inferenza avvenga nella Cina continentale. Vale il luogo di distribuzione del modello scelto; i modelli China Elastic Zone possono trattare dati fuori dalla Cina continentale. Gli accessi al sito dall’estero usano ancora un nodo cache a Singapore.
- Il download del programma di installazione desktop invia la tua richiesta a GitHub, Inc. negli Stati Uniti;
- Se la nostra fonte di aggiornamento non è raggiungibile, l'app desktop scarica gli stessi file di aggiornamento firmati da GitHub, Inc. negli Stati Uniti;
- I visitatori al di fuori della Cina continentale sono serviti da un nodo cache a Singapore, che recupera i dati dal server di origine a Pechino.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> La propria chiave usa il percorso e le politiche del fornitore configurato; i modelli interamente locali trattano i contenuti sul dispositivo. Consultare le informazioni di distribuzione del modello per i luoghi di trattamento. I programmi di installazione restano distribuiti tramite GitHub.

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
| Sincronizzazione dell'archivio del team/studio (Team Vault) | Conservato finché esiste il team o lo studio; i file eliminati e le versioni precedenti restano nella cronologia per poter essere ripristinati; i contenuti scritti da un membro restano nell'archivio del team dopo la sua uscita. Contattaci per eliminare l'intero archivio di un team o di uno studio. I contenuti dell'archivio vengono inviati ai modelli di IA solo quando un membro usa una funzione di IA che li legge (ad esempio la memoria del team nella chat IA); non li usiamo per addestrare modelli |
| Bacheca del carico di lavoro del team (facoltativa) | Non viene accettato nulla finché un amministratore dello studio (per un team fuori da uno studio: un amministratore del team) non attiva la bacheca; una volta attivata, le app desktop possono inviare fino agli ultimi 30 giorni. Disattivarla nasconde i dati ma li conserva. Conservati finché il team esiste; un team che passa a un altro studio porta con sé la propria cronologia, che gli amministratori del team principale di quello studio possono vedere. Quando un membro elimina il proprio account, i suoi dati vengono anonimizzati subito e il team conserva solo totali anonimi; puoi anche chiederci di eliminarli |

**File di backup eliminati.** Dopo che il computer ha sincronizzato con il cloud l'eliminazione di un file, la copia nel cloud viene conservata per un massimo di altri 30 giorni, nel caso debba essere recuperata. In questo periodo non è visibile sul telefono e non viene conteggiata nello spazio cloud utilizzato; successivamente inizia la rimozione, che viene ritentata se non riesce. Se disattiva il backup cloud dei file, elimina l'intero progetto o elimina l'account, questo periodo non si applica e la pulizia inizia subito.

**Cronologia dei progetti nel backup cloud.** Disattivando la cronologia delle versioni di un progetto (e quindi eliminandone la cronologia) o eliminando il progetto, vengono eliminate anche le copie della cronologia di quel progetto dal backup cloud (se offline, alla connessione successiva); le copie nei nostri backup cifrati dei server scadono entro 28 giorni.

Beyond these periods we delete or anonymise. Where the law requires longer, the law governs.

## 9. How we protect it {#security}

- In transit: HTTPS is enforced site-wide;
- Passwords: stored as salted scrypt hashes — we cannot recover your original password;
- Account keys: only the hash and prefix are stored; the plaintext is shown to you once at generation and then exists nowhere in our systems;
- Model keys: stored encrypted;
- Access control: production access is limited to those who need it;
- Durability: financial data is written transactionally and backed up regularly.

No system is perfectly secure. If personal information is leaked, altered or lost in a way that may harm you, we will take remedial action immediately and notify you and the competent authorities as the law requires.

## 10. Your rights {#rights}

Under the Personal Information Protection Law you have the following rights over the personal information we handle:

- **Access and copy** — find out what we hold about you and obtain a copy;
- **Correct and supplement** — have inaccurate or incomplete information fixed; account details can also be edited yourself;
- **Delete** — where the purpose is fulfilled, you withdraw consent, or we have processed unlawfully;
- **Portability** — have your information transferred to another handler you designate, where it meets the conditions set by the national cyberspace authority;
- **Withdraw consent** — for anything processed on the basis of consent, such as telemetry and cross-border transfers;
- **Restrict or object** — ask us to limit or refuse particular processing;
- **Explanation** — ask us to explain this policy and our processing rules;
- **Close your account** — at any time, after which we handle your information as set out in clause 8.

How to exercise them: edit your details and revoke account keys yourself in your account; for anything else, write to  identifying your account and what you want. We may ask you to verify your identity first. We respond within fifteen working days, and will explain if a complex request needs longer.

A close relative of a deceased user may exercise rights of access, copying, correction and deletion over that user's relevant personal information, unless the user arranged otherwise during their lifetime.

## 11. Minors {#minors}

The Service is aimed at professionals and is not offered to children under 14. We do not knowingly collect children's personal information. If we find we have collected it without prior guardian consent, we will delete it promptly.

Guardians who become aware of such a case can reach us at .

## 12. Changes to this policy {#changes}

We may revise this policy. For substantive changes to purposes, methods or categories of information, we will notify you by website announcement or email before they take effect, and will seek fresh consent where the law requires it.

Earlier versions are available on request by email.

## 13. Contact and complaints {#contact}

For any question, comment or complaint about this policy or our handling of personal information, write to . We reply within fifteen working days.

If you believe our processing has harmed your rights and our reply does not resolve it, you may also complain to the local cyberspace, telecommunications, public security or market regulation authorities, or pursue the dispute resolution route set out in the Terms of Service.
