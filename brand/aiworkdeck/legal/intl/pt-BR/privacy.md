---
eyebrow: Legal
effective: Effective 2026-12-22 · Dados da empresa revistos em 2026-11-16
contents: Contents
---

# Política de Privacidade

This policy explains how BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED collects, uses, stores and discloses personal data when you use [[web.host]] and the AI WorkDeck desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then OpenRouter and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- **The desktop application is local-first:** your documents, projects and work history stay on your own machine. They are not uploaded, not retained, and never used to train models.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). It is strictly necessary, so there is no consent banner to click through. No third-party analytics, no advertising, no tracking, and web fonts are self-hosted.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off in settings.
- **Three things leave the country you are in.** Content you send to the AI goes to OpenRouter in the United States. Payments go to Stripe. **Product feedback you choose to send goes to a server we operate in mainland China** — clause 7 explains why and what that means.
- **You can delete your account yourself** from your account page. We delete or anonymise your data within 30 days, except transaction records we are legally required to keep — see clause 8.
- **Your rights** — access, rectification, erasure, portability, restriction, objection, withdrawal of consent — are set out in clause 10. Write to ; we respond within one month. You may also complain to the data protection authority where you live.
- [[web.host]] e www.aiworkdeck.com são operados pela mesma empresa. As infraestruturas, bases de dados, contas, palavras-passe, saldos, direitos adquiridos e chaves de conta permanecem separados e não são transferíveis. Para utilizar o outro site, registe-se nele e consulte os seus termos e política de privacidade.

## 1. Who we are {#controller}

Responsável pelo tratamento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), constituída em Pequim, China. Código unificado de crédito social: 911101053483482356. Endereço registado: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contacto: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] e www.aiworkdeck.com são operados pela mesma empresa. As infraestruturas, bases de dados, contas, palavras-passe, saldos, direitos adquiridos e chaves de conta permanecem separados e não são transferíveis. Para utilizar o outro site, registe-se nele e consulte os seus termos e política de privacidade.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. What we collect, why, and on what legal basis {#collect}

We collect on a "no more than needed" basis. The table sets out each category of personal data, what we use it for, and the legal basis we rely on under the GDPR and equivalent laws.

| Contexto | Dados | Finalidade | Base legal |
| --- | --- | --- | --- |
| Cadastro | Nome de usuário, e-mail, senha, nome de exibição, bio (opcional) | Criar e identificar sua conta, recuperação de conta, perfil público | Execução de contrato (Art. 6(1)(b)) |
| Manter sessão ativa | Token de sessão (no cookie awd_session) | Manter sua sessão | Execução de contrato (Art. 6(1)(b)) |
| Armazenamento de senha | Apenas hash scrypt com salt | Verificar sua senha | Execução de contrato (Art. 6(1)(b)) |
| Pagamentos | Número do pedido, identificador de pagamento do Stripe, valor, moeda, situação tributária, país, status do pagamento, registros de data e hora | Receber pagamentos, calcular impostos, conciliar, lidar com reembolsos e chargebacks | Contrato (Art. 6(1)(b)) + obrigação legal de registros fiscais e contábeis (Art. 6(1)(c)) |
| Carteira e transações | Saldo, lançamentos contábeis, compras, direitos de uso, ganhos de criadores | Contabilidade, verificação de direitos de uso, liquidação | Execução de contrato (Art. 6(1)(b)) |
| Chaves de conta | Apenas hash e prefixo SHA-256; nenhum texto puro é retido | Autenticar o aplicativo desktop e os add-ins do Office | Execução de contrato (Art. 6(1)(b)) |
| Crédito de IA | Chave de runtime emitida pelo provedor do modelo upstream (armazenada criptografada), limite de cota e totais de uso | Provisionar e medir seu crédito de IA | Execução de contrato (Art. 6(1)(b)) |
| Envios na Plaza | O Skill ou plugin que você envia e sua identidade de autor | Revisão, publicação, distribuição, liquidação | Execução de contrato (Art. 6(1)(b)) |
| Feedback de produto | O texto que você escreve, qualquer arquivo ou captura de tela anexado, versão do aplicativo e um identificador de instalação | Diagnosticar o problema, corrigi-lo e responder a você | Seu consentimento, dado ao optar por enviar (Art. 6(1)(a)) |
| Telemetria do desktop | Identificador de instalação aleatório (UUID), versão do aplicativo, nomes de eventos na lista de permissões, uma chave de sequência de sessão e um pequeno conjunto de atributos não sensíveis | Medir atividade e uso de funcionalidades, diagnosticar falhas | Seu consentimento (Art. 6(1)(a)); pode ser desativado a qualquer momento |
| Logs do servidor | Data e hora, caminho da requisição, código de status, endereço IP, user agent | Manter o serviço seguro, mitigar ataques e diagnosticar falhas | Nosso interesse legítimo em operar um serviço seguro (Art. 6(1)(f)) |
| Sincronização do repositório da equipe/escritório (Team Vault) | Notas Markdown, anexos e nomes de arquivos/pastas que os membros colocam no repositório da equipe ou do escritório; ID da conta do autor e horário de cada revisão; bloqueios de pastas | Sincronizar o repositório entre os membros da equipe, manter o histórico de versões e permitir reverter, aplicar bloqueios de pastas | Execução de contrato (Art. 6(1)(b)) |
| Painel de carga de trabalho da equipe (opcional) | Por membro e dia: minutos ativos, aberturas do app, turnos de IA, chamadas de ferramentas de IA, número de edições por IA e manuais, projetos criados, tarefas não atribuídas; por projeto: minutos, turnos de IA e edições, com o nome do projeto só quando a equipe compartilha nomes de projetos (caso contrário, um código anônimo) | Mostrar um painel de carga de trabalho aos gestores da equipe e do escritório | Execução de contrato (Art. 6(1)(b)) |

> **Sobre a telemetria:** o endereço IP de uma requisição de telemetria é usado apenas em memória para limitação de taxa e **nunca é gravado no banco de dados**. Nada registra um vínculo entre o identificador aleatório de instalação e sua conta, de modo que não podemos rastrear a telemetria até uma pessoa. Desativar a telemetria nas configurações a interrompe por completo; nada mais no produto muda.

Quando nos baseamos em interesses legítimos, ponderamos esse interesse frente aos seus direitos e concluímos que ele não os prevalece; o processamento é limitado à segurança e ao diagnóstico de falhas, e você pode se opor a qualquer momento sob a cláusula 10.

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

**Verificação de atualizações do aplicativo.** Depois que um site é escolhido, o aplicativo desktop baixa periodicamente um manifesto de atualização assinado e, quando há uma versão mais recente, o pacote de atualização ou instalador correspondente. Tudo o que é baixado é verificado antes do uso com a chave pública embutida no aplicativo e com os hashes do manifesto. Essas solicitações apenas buscam arquivos; nenhum dado de documento, projeto ou conta é enviado, e o servidor vê seu endereço IP e o horário da solicitação. Hosts usados: nossa fonte de atualizações www.aiworkdeck.com (caminho /update/desktop/) e downloads do GitHub Release em github.com (o GitHub redireciona para seu próprio host de armazenamento de arquivos para entregar o arquivo). O site da China tenta primeiro nossa fonte de atualizações e depois o GitHub; o site internacional tenta primeiro o GitHub e, **se o GitHub não estiver acessível (por exemplo, em uma rede da China continental), recorre à nossa fonte de atualizações**, que entrega os mesmos arquivos assinados. As compilações limpas (clean builds) usam somente a fonte de atualizações gravada no instalador, e instâncias isoladas (por exemplo, com AWD_HOME definido) não verificam atualizações.

**Caixa de entrada móvel das instruções permanentes (retransmissão ao vivo somente em memória, sem armazenamento na nuvem).** Quando você vê ou age sobre itens de instruções permanentes pelo celular, as solicitações passam em memória pelo nosso backend de nuvem de suplemento já existente (addin.aiworkdeck.com / addin.workdeck.ai) até o seu desktop on-line, que devolve o resumo do relatório e aplica a sua decisão localmente; nada é gravado no banco de dados da nuvem, em disco ou em logs.

**Conversar com assistentes e ver instruções permanentes pelo celular (retransmissão ao vivo, sem armazenamento na nuvem).** Quando você vê seus assistentes e o status das instruções permanentes no celular, ou conversa com um assistente, o que você diz, as respostas do assistente, bem como os nomes, o conteúdo, os nomes dos casos, o andamento e os gastos dos assistentes e das instruções permanentes, além do nome do arquivo em andamento, são retransmitidos ao vivo pela nossa nuvem entre o seu celular e o seu computador que está on-line no momento. A conversa é processada pelo seu computador e salva nele; a nuvem apenas a retransmite em memória e não a grava em banco de dados, não a armazena em disco nem registra o seu conteúdo. Quando o seu computador está off-line, o celular só mostra que ele está off-line.

O perfil e as memórias de um assistente são salvos somente no seu computador. Quando você conversa com esse assistente, ou quando ele executa uma instrução permanente, eles são enviados como contexto ao modelo de AI que você escolheu.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

O operador e responsável pelo tratamento encontra-se na China continental; o serviço internacional está alojado em Singapura e utiliza fornecedores de outros países. Se estiver no EEE, no Reino Unido ou noutro país com regras de transferência, os seus dados são transferidos para fora desse país nos seguintes casos:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | China continental (responsável); Singapura (alojamento) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Arquivos de atualização do aplicativo quando o GitHub não está acessível | China continental (nosso servidor em Pequim, www.aiworkdeck.com) | Necessário para a função de atualização que você usa; o servidor vê apenas seu endereço IP e o horário da solicitação |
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
| Orders, ledger, tax and invoicing records | Pelo menos 7 anos após o fim do exercício relevante, ou mais se a lei aplicável o exigir. O encerramento da conta não reduz este prazo; os registos são conservados com acesso restrito apenas para fins contabilísticos. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Sincronização do repositório da equipe/escritório (Team Vault) | Mantido enquanto a equipe ou o escritório existir; arquivos excluídos e versões anteriores são mantidos como histórico para que possam ser restaurados; o conteúdo escrito por um membro permanece no repositório da equipe após sua saída. Entre em contato para excluir todo o repositório de uma equipe ou escritório. O conteúdo do repositório só é enviado a modelos de IA quando um membro usa um recurso de IA que o lê (por exemplo, a memória da equipe no chat de IA); não o usamos para treinar modelos |
| Painel de carga de trabalho da equipe (opcional) | Nada é aceito até que um administrador do escritório (para equipe fora de escritório: um administrador da equipe) ative o painel; ao ativar, os desktops podem enviar até os últimos 30 dias. Desativá-lo oculta os dados, mas os mantém. Mantido enquanto a equipe existir; uma equipe que muda de escritório leva seu histórico, que os administradores da equipe principal desse escritório podem então ver. Quando um membro exclui a conta, seus dados são anonimizados imediatamente e a equipe mantém apenas totais anônimos; você também pode pedir que os excluamos |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Histórico de projetos no backup em nuvem.** Desativar o histórico de versões de um projeto (o que exclui seu histórico) ou excluir o projeto também exclui as cópias do histórico desse projeto do backup em nuvem (se estiver offline, na próxima conexão); as cópias em nossos backups criptografados de servidor expiram em até 28 dias.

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
