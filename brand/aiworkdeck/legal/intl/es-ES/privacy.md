---
eyebrow: Legal
effective: Effective 2026-12-22 · Datos de la empresa revisados el 2026-11-16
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
- [[web.host]] y www.aiworkdeck.com son operados por la misma empresa. Sus infraestructuras, bases de datos, cuentas, contraseñas, saldos, derechos adquiridos y claves de cuenta siguen separados y no son transferibles. Para usar el otro sitio, regístrese allí y consulte sus condiciones y política de privacidad.

## 1. Who we are {#controller}

Responsable del tratamiento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), constituida en Pekín, China. Código unificado de crédito social: 911101053483482356. Domicilio registrado: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contacto: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] y www.aiworkdeck.com son operados por la misma empresa. Sus infraestructuras, bases de datos, cuentas, contraseñas, saldos, derechos adquiridos y claves de cuenta siguen separados y no son transferibles. Para usar el otro sitio, regístrese allí y consulte sus condiciones y política de privacidad.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Context | Datos | Purpose | Legal basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Performance of a contract (Art. 6(1)(b)) |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Performance of a contract (Art. 6(1)(b)) |
| Password storage | Salted scrypt hash only | Verify your password | Performance of a contract (Art. 6(1)(b)) |
| Payments | Order number, Stripe payment identifier, amount, currency, tax status, country, payment status, timestamps | Take payment, calculate tax, reconcile, handle refunds and chargebacks | Contract (Art. 6(1)(b)) + legal obligation for tax and accounting records (Art. 6(1)(c)) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Performance of a contract (Art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Autenticar la aplicación de escritorio y los complementos de Office | Ejecución de un contrato (art. 6(1)(b)) |
| Crédito de IA | Clave de runtime emitida por el proveedor del modelo upstream (almacenada cifrada), límite de cuota y totales de uso | Aprovisionar y medir su crédito de IA | Ejecución de un contrato (art. 6(1)(b)) |
| Envíos a la Plaza | El Skill o plugin que envíe y su identidad de autor | Revisión, publicación, distribución, liquidación | Ejecución de un contrato (art. 6(1)(b)) |
| Comentarios sobre el producto | El texto que escriba, cualquier archivo o captura de pantalla que adjunte, la versión de la aplicación y un identificador de instalación | Diagnosticar el problema, corregirlo y responderle | Su consentimiento, otorgado al elegir enviarlo (art. 6(1)(a)) |
| Telemetría de escritorio | Identificador aleatorio de instalación (UUID), versión de la aplicación, nombres de eventos incluidos en la lista blanca, una clave de secuencia de sesión y un pequeño conjunto de atributos no sensibles | Medir la actividad y el uso de funciones, diagnosticar fallos | Su consentimiento (art. 6(1)(a)); puede desactivarse en cualquier momento |
| Registros del servidor | Marca de tiempo, ruta de la solicitud, código de estado, dirección IP, agente de usuario | Mantener la seguridad del servicio, mitigar ataques y diagnosticar fallos | Nuestro interés legítimo en operar un servicio seguro (art. 6(1)(f)) |
| Sincronización del repositorio del equipo/despacho (Team Vault) | Notas Markdown, adjuntos y nombres de archivos/carpetas que los miembros colocan en el repositorio del equipo o del despacho; ID de cuenta del autor y hora de cada revisión; bloqueos de carpetas | Sincronizar el repositorio entre los miembros del equipo, conservar el historial de versiones y permitir revertir, aplicar bloqueos de carpetas | Performance of a contract (Art. 6(1)(b)) |
| Panel de carga de trabajo del equipo (opcional) | Por miembro y día: minutos activos, inicios de la app, turnos de IA, llamadas a herramientas de IA, número de ediciones por IA y manuales, proyectos creados, tareas sin asignar; por proyecto: minutos, turnos de IA y ediciones, con el nombre del proyecto solo si el equipo comparte los nombres de proyectos (si no, un código anónimo) | Mostrar un panel de carga de trabajo a los responsables del equipo y del despacho | Performance of a contract (Art. 6(1)(b)) |

> **Sobre la telemetría:** la dirección IP de una solicitud de telemetría se utiliza en memoria únicamente para la limitación de velocidad y **nunca se escribe en la base de datos**. Nada registra un vínculo entre el identificador aleatorio de instalación y su cuenta, por lo que no podemos rastrear la telemetría hasta una persona. Desactivar la telemetría en la configuración la detiene por completo; nada más del producto cambia.

Cuando nos basamos en intereses legítimos, hemos ponderado ese interés frente a sus derechos y concluido que no los invalida; el tratamiento se limita a la seguridad y al diagnóstico de fallos, y usted puede oponerse en cualquier momento conforme a la cláusula 10.

Facilitar los datos marcados como necesarios para el contrato es una condición para tener una cuenta: sin ellos no podemos crearla ni ejecutarla. Todo lo basado en el consentimiento es genuinamente opcional.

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

| Recipient | Datos | Purpose | Location |
| --- | --- | --- | --- |
| Stripe, Inc. and Stripe Payments Europe, Ltd. | Order number, amount, currency, item description, your billing country and any tax registration number you enter; card details go to Stripe directly and never reach us | Take payment, calculate and collect tax, handle refunds and chargebacks | Ireland and United States |
| OpenRouter, Inc. | Content you send to the AI; the quota key issued for you | Route model calls, meter usage | Estados Unidos |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | Estados Unidos |
| Alibaba Cloud (Singapore) Private Limited | Server and network-level technical data for this site | Hosting and network for this site | Singapore |
| Our feedback inbox | Only the feedback you actively choose to send, with anything you attach to it | Diagnose and fix the problem you reported | Mainland China — see clause 7 |

> **Where AI content actually goes deserves a note.** The direct desktop connection described below does not apply to the Office/WPS add-in, which uses the hosted route set out in this clause. When you use the platform AI channel in the desktop application, your content goes **directly** from your machine to OpenRouter and never passes through our servers — we only issue the quota key and cannot see your conversations. When you use the website's "AI-assisted Skill drafting", the brief you type is relayed to OpenRouter by our server. Either way, the content leaves the country you are in. When the international site issues your platform AI key and model list, it looks up your country or region from your IP address in a database kept on our own server, to decide which models are available in your region; the lookup is not sent to any third party, neither your IP address nor the result is stored, and the code is cached only on your device for up to 24 hours.

**Comprobación de actualizaciones de la aplicación.** Una vez elegido un sitio, la aplicación de escritorio descarga periódicamente un manifiesto de actualización firmado y, cuando hay una versión más reciente, el paquete de actualización o el instalador correspondiente. Todo lo descargado se verifica antes de usarse con la clave pública integrada en la aplicación y con los hashes del manifiesto. Estas solicitudes solo descargan archivos; no se sube ningún dato de documentos, proyectos o cuenta, y el servidor ve su dirección IP y la hora de la solicitud. Hosts utilizados: nuestra fuente de actualizaciones www.aiworkdeck.com (ruta /update/desktop/) y las descargas de GitHub Release en github.com (GitHub redirige a su propio host de almacenamiento de archivos para servir el archivo). El sitio de China prueba primero nuestra fuente de actualizaciones y después GitHub; el sitio internacional prueba primero GitHub y, **si no se puede acceder a GitHub (por ejemplo, desde una red de China continental), recurre a nuestra fuente de actualizaciones**, que sirve los mismos archivos firmados. Las compilaciones limpias (clean builds) usan solo la fuente de actualizaciones grabada en el instalador, y las instancias aisladas (por ejemplo, con AWD_HOME definido) no buscan actualizaciones.

**Bandeja móvil de instrucciones permanentes (retransmisión en directo solo en memoria, sin almacenamiento en la nube).** Cuando ves o gestionas desde el móvil entradas de instrucciones permanentes, las solicitudes pasan por la memoria de nuestro backend en la nube de complemento ya existente (addin.aiworkdeck.com / addin.workdeck.ai) hasta tu escritorio en línea, que devuelve el resumen del informe y aplica tu decisión de forma local; nada se guarda en la base de datos de la nube, en disco ni en registros.

**Hablar con asistentes y ver instrucciones permanentes desde el móvil (retransmisión en directo, sin almacenamiento en la nube).** Cuando ves tus asistentes y el estado de las instrucciones permanentes en el teléfono, o conversas con un asistente, lo que dices, las respuestas del asistente, así como los nombres, el contenido, los nombres de los asuntos, el progreso y el gasto de los asistentes y de las instrucciones permanentes, además del nombre del archivo en el que se trabaja, se retransmiten en directo a través de nuestra nube entre tu teléfono y tu ordenador que está en línea en ese momento. La conversación la procesa tu ordenador y se guarda en él; la nube solo la retransmite en memoria y no la escribe en una base de datos, no la almacena en disco ni registra su contenido. Cuando tu ordenador está sin conexión, tu teléfono solo muestra que está sin conexión.

El perfil y los recuerdos de un asistente se guardan únicamente en tu ordenador. Cuando conversas con ese asistente, o cuando ejecuta una instrucción permanente, se envían como contexto al modelo de AI que has elegido.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

El operador y responsable del tratamiento se encuentra en China continental; el servicio internacional se aloja en Singapur y utiliza proveedores de otros países. Si está en el EEE, Reino Unido u otro país con normas de transferencia, sus datos se transfieren fuera de ese país en los siguientes casos:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | China continental (responsable); Singapur (alojamiento) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Archivos de actualización de la aplicación cuando no se puede acceder a GitHub | China continental (nuestro servidor de Pekín, www.aiworkdeck.com) | Necesario para la función de actualización que usted utiliza; el servidor solo ve su dirección IP y la hora de la solicitud |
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
| Orders, ledger, tax and invoicing records | Al menos 7 años desde el cierre del ejercicio correspondiente, o más si lo exige la ley aplicable. Cerrar la cuenta no reduce ese plazo; los registros se conservan con acceso restringido únicamente para fines contables. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Sincronización del repositorio del equipo/despacho (Team Vault) | Se conserva mientras exista el equipo o el despacho; los archivos eliminados y las versiones anteriores se conservan como historial para poder restaurarlos; el contenido escrito por un miembro permanece en el repositorio del equipo cuando ese miembro se va. Contáctenos para eliminar todo el repositorio de un equipo o despacho. El contenido del repositorio solo se envía a modelos de IA cuando un miembro usa una función de IA que lo lee (por ejemplo, la memoria del equipo en el chat de IA); no lo usamos para entrenar modelos |
| Panel de carga de trabajo del equipo (opcional) | No se acepta nada hasta que un administrador del despacho (para un equipo sin despacho: un administrador del equipo) active el panel; al activarlo, las apps de escritorio pueden enviar hasta los últimos 30 días. Desactivarlo oculta los datos pero los conserva. Se conserva mientras exista el equipo; un equipo que se cambia a otro despacho se lleva su historial, que los administradores del equipo principal de ese despacho pueden ver. Cuando un miembro elimina su cuenta, sus datos se anonimizan de inmediato y el equipo solo conserva totales anónimos; también puede pedirnos que los eliminemos |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Historial de proyectos en la copia de seguridad en la nube.** Desactivar el historial de versiones de un proyecto (lo que elimina su historial) o eliminar el proyecto también elimina las copias del historial de ese proyecto de la copia de seguridad en la nube (sin conexión, en la siguiente conexión); las copias en nuestras copias de seguridad cifradas del servidor caducan en un plazo de 28 días.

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
