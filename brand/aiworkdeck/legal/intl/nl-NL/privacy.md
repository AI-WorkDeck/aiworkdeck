---
eyebrow: Legal
effective: Effective 2026-12-22 · Bedrijfsgegevens bijgewerkt op 2026-11-16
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
- [[web.host]] en www.aiworkdeck.com worden door hetzelfde bedrijf beheerd. Infrastructuur, databases, accounts, wachtwoorden, tegoeden, gekochte rechten en accountsleutels blijven gescheiden en zijn niet overdraagbaar. Registreer u afzonderlijk voor de andere site en lees de voorwaarden en het privacybeleid daarvan.

## 1. Who we are {#controller}

Verwerkingsverantwoordelijke: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), opgericht in Beijing, China. Uniforme sociale kredietcode: 911101053483482356. Geregistreerd adres: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contact: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] en www.aiworkdeck.com worden door hetzelfde bedrijf beheerd. Infrastructuur, databases, accounts, wachtwoorden, tegoeden, gekochte rechten en accountsleutels blijven gescheiden en zijn niet overdraagbaar. Registreer u afzonderlijk voor de andere site en lees de voorwaarden en het privacybeleid daarvan.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Context | Data | Purpose | Legal basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Performance of a contract (Art. 6(1)(b)) |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Performance of a contract (Art. 6(1)(b)) |
| Password storage | Salted scrypt hash only | Verify your password | Performance of a contract (Art. 6(1)(b)) |
| Payments | Order number, Stripe payment identifier, amount, currency, tax status, country, payment status, timestamps | Take payment, calculate tax, reconcile, handle refunds and chargebacks | Contract (Art. 6(1)(b)) + legal obligation for tax and accounting records (Art. 6(1)(c)) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Performance of a contract (Art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application and Office add-ins | Performance of a contract (Art. 6(1)(b)) |
| AI credit | Runtime key issued by the upstream model provider (stored encrypted), quota limit and usage totals | Provision and meter your AI credit | Performance of a contract (Art. 6(1)(b)) |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Performance of a contract (Art. 6(1)(b)) |
| Product feedback | The text you write, any file or screenshot you attach, app version, and an installation identifier | Diagnose the problem, fix it, and reply to you | Your consent, given by choosing to send it (Art. 6(1)(a)) |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a session sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (Art. 6(1)(a)); can be switched off at any time |
| Server logs | Timestamp, request path, status code, IP address, user agent | Keep the service secure, mitigate attacks, diagnose faults | Our legitimate interest in operating a secure service (Art. 6(1)(f)) |
| Synchronisatie van de kennisopslag van team/kantoor (Team Vault) | Markdown-notities, bijlagen en bestands-/mapnamen die leden in de opslag van het team of kantoor plaatsen; account-ID van de auteur en tijdstip van elke revisie; mapvergrendelingen | De opslag synchroniseren tussen teamleden, versiegeschiedenis bewaren en terugzetten mogelijk maken, mapvergrendelingen afdwingen | Performance of a contract (Art. 6(1)(b)) |
| Werklastbord van het team (optioneel) | Per lid en dag: actieve minuten, app-starts, AI-beurten, AI-toolaanroepen, aantal AI- en handmatige bewerkingen, aangemaakte projecten, niet-toegewezen taken; per project: minuten, AI-beurten en bewerkingen, met de projectnaam alleen als het team projectnamen deelt (anders een anonieme code) | Team- en kantoorbeheerders een werklastbord tonen | Performance of a contract (Art. 6(1)(b)) |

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

**Updatecontroles van de app.** Zodra een site is gekozen, downloadt de desktopapp periodiek een ondertekend updatemanifest en, als er een nieuwere versie is, het bijbehorende updatepakket of installatieprogramma. Alles wat wordt gedownload, wordt vóór gebruik gecontroleerd met de openbare sleutel die in de app is ingebouwd en met de hashes in het manifest. Deze verzoeken halen alleen bestanden op; er worden geen document-, project- of accountgegevens geüpload, en de server ziet uw IP-adres en het tijdstip van het verzoek. Gebruikte hosts: onze updatebron www.aiworkdeck.com (het pad /update/desktop/) en GitHub Release-downloads op github.com (GitHub stuurt door naar een eigen host voor bestandsopslag om het bestand te leveren). De China-site probeert eerst onze updatebron en daarna GitHub; de internationale site probeert eerst GitHub en **valt, als GitHub niet bereikbaar is (bijvoorbeeld op een netwerk op het Chinese vasteland), terug op onze updatebron**, die dezelfde ondertekende bestanden levert. Clean builds gebruiken alleen de updatebron die in het installatieprogramma is vastgelegd, en geïsoleerde instanties (bijvoorbeeld met AWD_HOME ingesteld) controleren niet op updates.

**Mobiele inbox voor vaste opdrachten (live doorgifte uitsluitend in het geheugen, geen cloudopslag).** Wanneer u vanaf een mobiel apparaat vermeldingen van vaste opdrachten bekijkt of daarop handelt, lopen de verzoeken in het geheugen via onze bestaande cloudbackend voor de invoegtoepassing (addin.aiworkdeck.com / addin.workdeck.ai) naar uw online desktop, die de samenvatting van het rapport teruggeeft en uw beslissing lokaal toepast; er wordt niets bewaard in de clouddatabase, op schijf of in logboeken.

**Met assistenten praten en vaste opdrachten bekijken vanaf mobiel (live doorgifte, geen cloudopslag).** Wanneer u op uw telefoon uw assistenten en de status van vaste opdrachten bekijkt, of met een assistent chat, worden wat u zegt, de antwoorden van de assistent, de namen, inhoud, dossiernamen, voortgang en kosten van assistenten en vaste opdrachten, en de naam van het bestand waaraan wordt gewerkt, via onze cloud live doorgegeven tussen uw telefoon en uw computer die op dat moment online is. Het gesprek wordt door uw computer verwerkt en op die computer opgeslagen; de cloud geeft het alleen in het geheugen door en schrijft het niet naar een database, slaat het niet op schijf op en legt de inhoud niet vast. Wanneer uw computer offline is, toont uw telefoon alleen dat deze offline is.

Het profiel en de herinneringen van een assistent worden alleen op uw computer opgeslagen. Wanneer u met die assistent chat, of wanneer deze een vaste opdracht uitvoert, worden ze als context verstuurd naar het AI-model dat u hebt gekozen.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

De dienstverlener en verwerkingsverantwoordelijke zijn gevestigd op het Chinese vasteland; de internationale dienst wordt gehost in Singapore en gebruikt aanbieders in andere landen. Als u in de EER, het VK of een ander land met overdrachtsregels woont, worden uw persoonsgegevens in de volgende gevallen buiten dat land doorgegeven:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Chinees vasteland (verantwoordelijke); Singapore (hosting) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| App-updatebestanden als GitHub niet bereikbaar is | Chinese vasteland (onze server in Peking, www.aiworkdeck.com) | Noodzakelijk voor de updatefunctie die u gebruikt; de server ziet alleen uw IP-adres en het tijdstip van het verzoek |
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
| Orders, ledger, tax and invoicing records | Minimaal 7 jaar na het einde van het betreffende boekjaar, of langer indien de toepasselijke wet dit vereist. Het sluiten van uw account verkort deze termijn niet; de gegevens worden met beperkte toegang uitsluitend voor de boekhouding bewaard. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Synchronisatie van de kennisopslag van team/kantoor (Team Vault) | Bewaard zolang het team of kantoor bestaat; verwijderde bestanden en eerdere versies blijven als geschiedenis bewaard zodat ze kunnen worden hersteld; inhoud die een lid schreef blijft na diens vertrek in de teamopslag. Neem contact met ons op om de volledige opslag van een team of kantoor te verwijderen. Opslaginhoud wordt alleen naar AI-modellen gestuurd wanneer een lid een AI-functie gebruikt die deze leest (bijvoorbeeld het teamgeheugen in de AI-chat); wij gebruiken deze niet om modellen te trainen |
| Werklastbord van het team (optioneel) | Er wordt niets aangenomen tot een kantoorbeheerder (voor een team zonder kantoor: een teambeheerder) het bord aanzet; daarna kunnen desktops tot de laatste 30 dagen nasturen. Uitzetten verbergt de gegevens maar bewaart ze. Bewaard zolang het team bestaat; een team dat naar een ander kantoor gaat neemt zijn geschiedenis mee, die de beheerders van het hoofdteam van dat kantoor dan kunnen zien. Verwijdert een lid zijn account, dan worden zijn gegevens direct geanonimiseerd en houdt het team alleen anonieme totalen; u kunt ons ook vragen ze te verwijderen |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Projectgeschiedenis in de cloudback-up.** Als u de versiegeschiedenis van een project uitschakelt (en daarmee de geschiedenis verwijdert) of het project verwijdert, worden de geschiedeniskopieën van dat project ook uit de cloudback-up verwijderd (offline: bij de volgende verbinding); kopieën in onze versleutelde serverback-ups verlopen binnen 28 dagen.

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
