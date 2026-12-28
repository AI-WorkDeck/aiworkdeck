---
eyebrow: Legal
effective: Effective 2026-12-22 · Informations sur la société révisées le 2026-11-16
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
- [[web.host]] et www.aiworkdeck.com sont exploités par la même société. Leurs infrastructures, bases de données, comptes, mots de passe, soldes, droits achetés et clés de compte restent distincts et ne sont pas transférables. Pour utiliser l’autre site, inscrivez-vous séparément et consultez ses conditions et sa politique de confidentialité.

## 1. Who we are {#controller}

Responsable du traitement : BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), société constituée à Pékin, en Chine. Code unifié de crédit social : 911101053483482356. Adresse enregistrée : Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contact : [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] et www.aiworkdeck.com sont exploités par la même société. Leurs infrastructures, bases de données, comptes, mots de passe, soldes, droits achetés et clés de compte restent distincts et ne sont pas transférables. Pour utiliser l’autre site, inscrivez-vous séparément et consultez ses conditions et sa politique de confidentialité.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. Ce que nous collectons, pourquoi, et sur quelle base légale {#collect}

Nous appliquons une approche de collecte "strictement nécessaire". Le tableau présente chaque catégorie de données personnelles, leur utilisation, ainsi que la base légale sur laquelle nous nous appuyons au titre du RGPD et des lois équivalentes.

| Contexte | Données | Finalité | Base légale |
| --- | --- | --- | --- |
| Inscription | Nom d'utilisateur, adresse e-mail, mot de passe, nom affiché, biographie (facultative) | Créer et identifier votre compte, récupération de compte, profil public | Exécution d'un contrat (art. 6(1)(b)) |
| Maintien de la connexion | Jeton de session (dans le cookie awd_session) | Maintenir votre session | Exécution d'un contrat (art. 6(1)(b)) |
| Stockage des mots de passe | Empreinte scrypt salée uniquement | Vérifier votre mot de passe | Exécution d'un contrat (art. 6(1)(b)) |
| Paiements | Numéro de commande, identifiant de paiement Stripe, montant, devise, statut fiscal, pays, statut du paiement, horodatages | Encaisser les paiements, calculer la taxe, effectuer le rapprochement, traiter les remboursements et les rétrofacturations | Contrat (art. 6(1)(b)) + obligation légale relative aux registres fiscaux et comptables (art. 6(1)(c)) |
| Portefeuille et transactions | Solde, écritures de registre, achats, droits acquis, revenus des créateurs | Comptabilité, vérification des droits, règlement | Exécution d'un contrat (art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application and Office add-ins | Performance of a contract (Art. 6(1)(b)) |
| AI credit | Runtime key issued by the upstream model provider (stored encrypted), quota limit and usage totals | Provision and meter your AI credit | Performance of a contract (Art. 6(1)(b)) |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Performance of a contract (Art. 6(1)(b)) |
| Product feedback | The text you write, any file or screenshot you attach, app version, and an installation identifier | Diagnose the problem, fix it, and reply to you | Your consent, given by choosing to send it (Art. 6(1)(a)) |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a session sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (Art. 6(1)(a)); can be switched off at any time |
| Server logs | Timestamp, request path, status code, IP address, user agent | Keep the service secure, mitigate attacks, diagnose faults | Our legitimate interest in operating a secure service (Art. 6(1)(f)) |
| Synchronisation du coffre de l'équipe/du cabinet (Team Vault) | Notes Markdown, pièces jointes et noms de fichiers/dossiers que les membres placent dans le coffre de l'équipe ou du cabinet ; identifiant de compte de l'auteur et date de chaque révision ; verrous de dossiers | Synchroniser le coffre entre les membres, conserver l'historique des versions et permettre la restauration, appliquer les verrous de dossiers | Exécution d'un contrat (art. 6(1)(b)) |
| Tableau de charge de l'équipe (facultatif) | Par membre et par jour : minutes d'activité, lancements de l'application, échanges IA, appels d'outils IA, nombre de modifications par l'IA et manuelles, projets créés, tâches non attribuées ; par projet : minutes, échanges IA et modifications, avec le nom du projet seulement si l'équipe partage les noms de projets (sinon un code anonyme) | Afficher un tableau de charge aux responsables de l'équipe et du cabinet | Exécution d'un contrat (art. 6(1)(b)) |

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

| Recipient | Données | Purpose | Location |
| --- | --- | --- | --- |
| Stripe, Inc. and Stripe Payments Europe, Ltd. | Order number, amount, currency, item description, your billing country and any tax registration number you enter; card details go to Stripe directly and never reach us | Take payment, calculate and collect tax, handle refunds and chargebacks | Ireland and United States |
| OpenRouter, Inc. | Content you send to the AI; the quota key issued for you | Route model calls, meter usage | United States |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud (Singapore) Private Limited | Server and network-level technical data for this site | Hosting and network for this site | Singapore |
| Our feedback inbox | Only the feedback you actively choose to send, with anything you attach to it | Diagnose and fix the problem you reported | Mainland China — see clause 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Vérification des mises à jour de l'application.** Une fois un site choisi, l'application de bureau télécharge régulièrement un manifeste de mise à jour signé et, lorsqu'une version plus récente existe, le paquet de mise à jour ou le programme d'installation correspondant. Tout ce qui est téléchargé est vérifié avant utilisation avec la clé publique intégrée à l'application et les empreintes indiquées dans le manifeste. Ces requêtes se limitent à récupérer des fichiers ; aucune donnée de document, de projet ou de compte n'est envoyée, et le serveur voit votre adresse IP et l'heure de la requête. Hôtes utilisés : notre source de mises à jour www.aiworkdeck.com (chemin /update/desktop/) et les téléchargements GitHub Release sur github.com (GitHub redirige vers son propre hôte de stockage de fichiers pour servir le fichier). Le site Chine essaie d'abord notre source de mises à jour, puis GitHub ; le site international essaie d'abord GitHub et, **si GitHub est injoignable (par exemple depuis un réseau de Chine continentale), se rabat sur notre source de mises à jour**, qui sert les mêmes fichiers signés. Les clean builds n'utilisent que la source de mises à jour inscrite dans le programme d'installation, et les instances isolées (par exemple avec AWD_HOME défini) ne recherchent pas de mises à jour.

**Boîte de réception mobile des instructions permanentes (relais en direct en mémoire, aucun stockage dans le cloud).** Lorsque vous consultez des instructions permanentes depuis votre mobile ou agissez dessus, les requêtes transitent en mémoire par notre backend cloud de module complémentaire existant (addin.aiworkdeck.com / addin.workdeck.ai) vers votre application de bureau en ligne, qui renvoie le résumé du rapport et applique votre décision localement ; rien n’est conservé dans une base de données cloud, sur disque ni dans des journaux.

**Discuter avec les assistants et consulter les instructions permanentes depuis le mobile (relais en direct, aucun stockage dans le cloud).** Lorsque vous consultez vos assistants et l’état des instructions permanentes sur votre téléphone, ou que vous discutez avec un assistant, ce que vous dites, les réponses de l’assistant, ainsi que les noms, le contenu, les noms des dossiers, l’avancement et les dépenses des assistants et des instructions permanentes, de même que le nom du fichier en cours de traitement, sont relayés en direct par notre cloud entre votre téléphone et votre ordinateur actuellement en ligne. La conversation est traitée par votre ordinateur et enregistrée sur celui-ci ; le cloud ne la relaie qu’en mémoire et ne l’écrit pas dans une base de données, ne la stocke pas sur disque et n’en enregistre pas le contenu. Lorsque votre ordinateur est hors ligne, votre téléphone indique seulement qu’il est hors ligne.

Le profil et les mémoires d’un assistant sont enregistrés uniquement sur votre ordinateur. Lorsque vous discutez avec cet assistant, ou lorsqu’il exécute une instruction permanente, ils sont envoyés comme contexte au modèle d’IA que vous avez choisi.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

L’exploitant et responsable du traitement se trouve en Chine continentale ; le service international est hébergé à Singapour et utilise des prestataires dans d’autres pays. Si vous résidez dans l’EEE, au Royaume-Uni ou dans un autre pays ayant des règles de transfert, vos données sont transférées hors de ce pays dans les cas suivants :

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Chine continentale (responsable du traitement) ; Singapour (hébergement) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Fichiers de mise à jour de l'application lorsque GitHub est injoignable | Chine continentale (notre serveur de Pékin, www.aiworkdeck.com) | Nécessaire à la fonction de mise à jour que vous utilisez ; le serveur ne voit que votre adresse IP et l'heure de la requête |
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
| Orders, ledger, tax and invoicing records | Au moins 7 ans à compter de la fin de l’exercice concerné, ou davantage si le droit applicable l’exige. La fermeture du compte ne réduit pas cette durée ; ces documents sont conservés avec un accès restreint à des fins comptables uniquement. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Synchronisation du coffre de l'équipe/du cabinet (Team Vault) | Conservé tant que l'équipe ou le cabinet existe ; les fichiers supprimés et les versions antérieures sont conservés dans l'historique afin de pouvoir être restaurés ; le contenu rédigé par un membre reste dans le coffre de l'équipe après son départ. Contactez-nous pour supprimer l'intégralité du coffre d'une équipe ou d'un cabinet. Le contenu du coffre n'est envoyé aux modèles d'IA que lorsqu'un membre utilise une fonction d'IA qui le lit (par exemple la mémoire d'équipe dans le chat IA) ; nous ne l'utilisons pas pour entraîner des modèles |
| Tableau de charge de l'équipe (facultatif) | Rien n'est accepté tant qu'un administrateur du cabinet (pour une équipe hors cabinet : un administrateur de l'équipe) n'a pas activé le tableau ; une fois activé, les postes peuvent envoyer jusqu'aux 30 derniers jours. Le désactiver masque les données sans les supprimer. Conservé tant que l'équipe existe ; une équipe qui rejoint un autre cabinet emporte son historique, que les administrateurs de l'équipe principale de ce cabinet peuvent alors voir. Lorsqu'un membre supprime son compte, ses données sont immédiatement anonymisées et l'équipe ne conserve que des totaux anonymes ; vous pouvez aussi nous demander de les supprimer |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Historique des projets dans la sauvegarde cloud.** Désactiver l'historique des versions d'un projet (ce qui supprime son historique) ou supprimer le projet supprime également les copies d'historique de ce projet de la sauvegarde cloud (hors connexion, à la prochaine connexion) ; les copies conservées dans nos sauvegardes chiffrées de serveur expirent sous 28 jours.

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
