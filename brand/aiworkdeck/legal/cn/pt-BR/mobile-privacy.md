---
eyebrow: Privacy and data
effective: Em vigor desde 22 de dezembro de 2026 · Dados da empresa revistos em 2026-11-16
contents: Contents
---

# Política de privacidade móvel do AI WorkDeck

Este aviso explica como BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED trata dados pessoais no AI WorkDeck para iOS, Android, HarmonyOS e no miniprograma WeChat: contas, capturas, ficheiros de projetos, transferências na nuvem e IA opcional. Os ficheiros são transferidos para o projeto escolhido; o armazenamento local no computador não significa que os ficheiros móveis nunca sejam enviados.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Os detalhes seguintes sobre permissões e registos locais referem-se ao Android. iOS e HarmonyOS também podem guardar coordenadas autorizadas localmente; os formulários não enviam coordenadas nem manifestos separadamente, mas os originais podem manter metadados de localização. O miniprograma WeChat não chama APIs de localização. A cópia no álbum do sistema está ativada por predefinição no iOS e desativada no HarmonyOS e WeChat, conforme as definições de cada aplicação. A gravação em segundo plano no iOS usa áudio do sistema e atividades em direto, não notificações persistentes Android. Os calendários pessoais e lembretes destes clientes não leem nem alteram o calendário do sistema.

Responsável pelo tratamento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), constituída em Pequim, China. Código unificado de crédito social: 911101053483482356. Endereço registado: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contacto: [[support.email]].

[[web.host]] é operado por BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai é o site internacional, operado por Zhen Shan Mei Grace Legacy US Limited sob seus próprios termos. Os bancos de dados, contas, senhas, saldos, direitos adquiridos e chaves de conta dos dois serviços são separados e não são transferíveis. Para usar o outro site, cadastre-se nele e consulte os respectivos termos e política de privacidade.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Registos locais Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Permissões Android e atividade em segundo plano {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Os servidores e o armazenamento de objetos do serviço da China estão na China continental. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Caixa de entrada móvel das instruções permanentes (retransmissão ao vivo somente em memória, sem armazenamento na nuvem).** Quando você vê ou age sobre itens de instruções permanentes pelo celular, as solicitações passam em memória pelo nosso backend de nuvem de suplemento já existente (addin.aiworkdeck.com / addin.workdeck.ai) até o seu desktop on-line, que devolve o resumo do relatório e aplica a sua decisão localmente; nada é gravado no banco de dados da nuvem, em disco ou em logs.

**Conversar com assistentes e ver instruções permanentes pelo celular (retransmissão ao vivo, sem armazenamento na nuvem).** Quando você vê seus assistentes e o status das instruções permanentes no celular, ou conversa com um assistente, o que você diz, as respostas do assistente, bem como os nomes, o conteúdo, os nomes dos casos, o andamento e os gastos dos assistentes e das instruções permanentes, além do nome do arquivo em andamento, são retransmitidos ao vivo pela nossa nuvem entre o seu celular e o seu computador que está on-line no momento. A conversa é processada pelo seu computador e salva nele; a nuvem apenas a retransmite em memória e não a grava em banco de dados, não a armazena em disco nem registra o seu conteúdo. Quando o seu computador está off-line, o celular só mostra que ele está off-line.

O perfil e as memórias de um assistente são salvos somente no seu computador. Quando você conversa com esse assistente, ou quando ele executa uma instrução permanente, eles são enviados como contexto ao modelo de AI que você escolheu.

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

As sessões usam Keychain no iOS, AssetStoreKit no HarmonyOS e armazenamento local WeChat no miniprograma. Estes mecanismos distintos não equivalem todos a armazenamento cifrado pelo sistema.

O tráfego usa HTTPS e o acesso à produção limita-se ao pessoal necessário. Nenhum sistema é totalmente seguro; tratamos e notificamos incidentes com dados pessoais conforme a legislação aplicável.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Recursos opcionais de IA e denúncias de conteúdo {#assistant}

Somente ao ativar a organização de capturas ou a nomeação automática, miniaturas, quadros selecionados de vídeo, até os primeiros 30 segundos de áudio e o texto necessário passam pela rota configurada de Alibaba Cloud Bailian aos modelos pertinentes. Eles geram nomes, etiquetas e campos de arquivo; a transcrição pode auxiliar a organização posterior. Os resultados são guardados com o arquivo. Sem ativação, captura e transferência seguem o processo descrito acima.

O assistente exige assinatura ativa, autorização de backup na nuvem e consentimento separado. Perguntas, histórico necessário, resumos de projetos autorizados e textos originais necessários passam pela nossa nuvem para Alibaba Cloud Bailian e o provedor de inferência. Consultas de pesquisa necessárias podem ser enviadas ao Qichacha ou PKULaw.

Resumos, perguntas, respostas e referências ficam na sua conta na nuvem. Desativar o assistente apaga seus resumos e conversas, não os arquivos originais. Iniciar outra conversa não apaga registros anteriores. Você também pode solicitar exclusão pelo canal de contas e dados desta página.

As denúncias contêm o texto que você escolhe enviar e os registros necessários de conta, plataforma, conversa e tratamento. Apoiam a apuração e, quando a triagem automática está ativa, podem ser processadas por serviços de IA configurados. Este canal não anexa automaticamente conversas completas, arquivos de projetos ou logs de execução.
