---
eyebrow: Privacy and data
effective: Vigente desde el 22 de diciembre de 2026 · Datos de la empresa revisados el 2026-11-16
contents: Contents
---

# Política de privacidad móvil de AI WorkDeck

Este aviso explica cómo BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED trata los datos personales en AI WorkDeck para iOS, Android, HarmonyOS y el miniprograma de WeChat: cuentas, capturas, archivos de proyectos, transferencias en la nube e IA opcional. Los archivos se transfieren al proyecto elegido; el almacenamiento local del escritorio no significa que los archivos móviles nunca se suban.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Los detalles de permisos y registros locales siguientes se refieren a Android. iOS y HarmonyOS también pueden guardar localmente coordenadas de captura autorizadas; los formularios no envían coordenadas ni manifiestos por separado, pero los medios originales pueden conservar metadatos de ubicación. El miniprograma de WeChat no llama a las API de ubicación. La copia en el álbum del sistema está activada por defecto en iOS y desactivada en HarmonyOS y WeChat, según los ajustes de cada aplicación. La grabación en segundo plano de iOS usa audio del sistema y actividades en directo, no notificaciones persistentes de Android. Los calendarios personales y recordatorios de estos clientes no leen ni modifican el calendario del sistema.

Responsable del tratamiento: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), constituida en Pekín, China. Código unificado de crédito social: 911101053483482356. Domicilio registrado: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Contacto: [[support.email]].

[[web.host]] está operado por BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. www.workdeck.ai es el sitio internacional, operado por Zhen Shan Mei Grace Legacy US Limited conforme a sus propios términos. Las bases de datos, las cuentas, las contraseñas, los saldos, los derechos adquiridos y las claves de cuenta de los dos servicios son independientes y no son transferibles. Para utilizar el otro sitio, regístrese en él y consulte sus términos y su política de privacidad.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Registros locales de Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Permisos de Android y actividad en segundo plano {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Los servidores y el almacenamiento de objetos del servicio de China están en China continental. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Bandeja móvil de instrucciones permanentes (retransmisión en directo solo en memoria, sin almacenamiento en la nube).** Cuando ves o gestionas desde el móvil entradas de instrucciones permanentes, las solicitudes pasan por la memoria de nuestro backend en la nube de complemento ya existente (addin.aiworkdeck.com / addin.workdeck.ai) hasta tu escritorio en línea, que devuelve el resumen del informe y aplica tu decisión de forma local; nada se guarda en la base de datos de la nube, en disco ni en registros.

**Hablar con asistentes y ver instrucciones permanentes desde el móvil (retransmisión en directo, sin almacenamiento en la nube).** Cuando ves tus asistentes y el estado de las instrucciones permanentes en el teléfono, o conversas con un asistente, lo que dices, las respuestas del asistente, así como los nombres, el contenido, los nombres de los asuntos, el progreso y el gasto de los asistentes y de las instrucciones permanentes, además del nombre del archivo en el que se trabaja, se retransmiten en directo a través de nuestra nube entre tu teléfono y tu ordenador que está en línea en ese momento. La conversación la procesa tu ordenador y se guarda en él; la nube solo la retransmite en memoria y no la escribe en una base de datos, no la almacena en disco ni registra su contenido. Cuando tu ordenador está sin conexión, tu teléfono solo muestra que está sin conexión.

El perfil y los recuerdos de un asistente se guardan únicamente en tu ordenador. Cuando conversas con ese asistente, o cuando ejecuta una instrucción permanente, se envían como contexto al modelo de AI que has elegido.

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

Las sesiones usan Keychain en iOS, AssetStoreKit en HarmonyOS y almacenamiento local de WeChat en el miniprograma. No todos estos mecanismos distintos equivalen a almacenamiento cifrado por el sistema.

El tráfico utiliza HTTPS y el acceso a producción se limita al personal necesario. Ningún sistema es totalmente seguro; tratamos y notificamos los incidentes de datos personales según la legislación aplicable.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Funciones opcionales de IA y denuncias de contenido {#assistant}

Solo al activar la organización de capturas o los nombres automáticos, las miniaturas, fotogramas seleccionados, hasta los primeros 30 segundos de audio y el texto necesario pasan por la ruta configurada de Alibaba Cloud Bailian a los modelos pertinentes. Generan nombres, etiquetas y campos de archivo; la transcripción puede alimentar la organización posterior. Los resultados se guardan con el archivo. Sin activar la opción, la captura y transferencia siguen el proceso anterior.

El asistente requiere una suscripción activa, autorización de copia en la nube y consentimiento separado. Las preguntas, el historial necesario, los resúmenes de proyectos autorizados y los textos fuente necesarios pasan por nuestra nube a Alibaba Cloud Bailian y al proveedor de inferencia. Las búsquedas necesarias pueden enviarse a Qichacha o PKULaw.

Los resúmenes, preguntas, respuestas y referencias se guardan en tu cuenta en la nube. Desactivar el asistente elimina sus resúmenes y conversaciones, no los archivos originales. Iniciar otra conversación no borra las anteriores. También puedes solicitar la eliminación mediante el canal de cuentas y datos de esta página.

Las denuncias incluyen el texto que decides enviar y los registros necesarios de cuenta, plataforma, conversación y gestión. Sirven para investigar y, si está activada la clasificación automática, pueden procesarse mediante servicios de IA configurados. Esta opción no adjunta automáticamente chats completos, archivos de proyecto ni registros de ejecución.
