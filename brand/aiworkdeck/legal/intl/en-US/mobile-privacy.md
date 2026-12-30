---
eyebrow: Privacy and data
effective: Effective 2026-12-26
contents: Contents
---

# AI WorkDeck Mobile Privacy Policy

This notice explains how Zhen Shan Mei Grace Legacy US Limited handles personal data in AI WorkDeck for iOS, Android, HarmonyOS and the WeChat mini program, including accounts, capture, project files, cloud transfer and optional AI. Files transfer to your selected project; desktop local storage does not mean mobile files are never uploaded.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. A scheduled task clears uncollected files under a 30-day limit, and the storage has a separate 35-day deletion rule. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

The device-permission and local-record details below describe Android. iOS and HarmonyOS can also keep permitted capture coordinates in local records; upload forms do not separately send coordinates or manifests, but original media may retain its own location metadata. The WeChat mini program does not call location APIs. Saving a system-album copy defaults to on in iOS and off in HarmonyOS and WeChat, subject to each app’s settings. iOS background recording uses system audio capabilities and Live Activities, rather than Android persistent notifications. Personal calendars and reminders on these clients do not read or write the system calendar.

Data controller: Zhen Shan Mei Grace Legacy US Limited, a corporation incorporated in Delaware, United States. Delaware File Number: 10745170. Registered office: 8 The Green, STE A, Dover, DE 19901, USA. Contact: [[support.email]].

This policy describes processing when the US company provides international mobile services to new accounts and accounts that have validly changed contract. The original contracting party remains responsible for earlier accounts that have not changed contract; that party also continues to run the website and support; see [previously applicable texts](/en/legal/previous).

[[web.host]] is the international site. From 21:00 on 26 December 2026 (Beijing time), the US company operates the new international service. Earlier contracts and data responsibilities for accounts that have not changed contract are handled separately as described in clause 1. The mainland site remains a separate service. www.aiworkdeck.com is a different service for mainland China, operated by BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED ("Beijing Gongfu") under its own terms. The databases, accounts, passwords, balances, purchased entitlements and account keys of the two services are separate and are not transferable. To use the other site, register there and consult its terms and privacy policy.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Android local capture records | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. After you sign in, the desktop app automatically uploads project names, types, identifiers, catalogue associations and the computer name to the servers of the site you use, so the phone can list and select projects and identify the corresponding computer; there is currently no switch to turn off this upload. The catalogue does not contain project-file contents, and its retention and deletion follow the project-catalogue rules. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android permissions and background activity {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. International service uses servers and object storage in Singapore. Beijing Gongfu holds the server and backup storage accounts, and Zhen Shan Mei Grace Legacy Limited (Hong Kong) holds the phone-upload storage account; see clause 6 of the website Privacy Policy. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Mobile standing-instruction inbox (live in-memory relay, no cloud storage).** When you view or act on standing-instruction entries from mobile, requests pass in memory through our existing add-in cloud backend (addin.aiworkdeck.com / addin.workdeck.ai) to your online desktop, which returns the report summary and applies your decision locally; the content is not persisted to cloud DB or disk or written to logs.

**Talking to assistants and viewing standing instructions from mobile (live relay, no cloud storage).** When you view your assistants and the status of standing instructions on your phone, or chat with an assistant, what you say, the assistant's answers, and the names, content, matter names, progress and spend of assistants and standing instructions, as well as the name of the file being worked on, are relayed live through our cloud between your phone and your computer that is currently online. The conversation is handled by your computer and saved on it; the cloud only relays it in memory and does not write it to a database, store it on disk, or record its content. When your computer is offline, your phone only shows that it is offline. This paragraph is about assistants that run on your computer. The cloud personal assistant is different: its conversations are saved to your cloud account, and its safety-check records are described in clause 2 of this site's Privacy Policy.

An assistant's profile and memories are saved only on your computer. When you chat with that assistant, or it carries out a standing instruction, they are sent as context to the AI model you have chosen.

## 5. Retention and deletion {#retention}

| Data | Retention and deletion |
| --- | --- |
| Files on your devices | You control these copies. Account deletion does not remotely erase them. Delete files or clear app storage yourself, or uninstall after saving anything you need. Copies in Photos or export folders must be removed separately. |
| Relay files | The relay copy is removed after the desktop acknowledges receipt. Uncollected items become eligible for scheduled cleanup after 30 days. Object storage has a 35-day lifecycle as a fallback for failed cleanup. |
| Persistent cloud backups | Stored only when the relevant backup function is enabled. These do not expire under the relay rule. Deleting backups, withdrawing backup permission or deleting the account queues cleanup; after the computer syncs the deletion of a single file to the cloud, the cloud copy is kept for up to 30 more days in case it has to be recovered. Failed storage deletion is retried. |
| Account and mobile-service records | Retained while needed for your account. Account deletion clears the mobile account, sessions, device and project associations, transfer requests and relay contents, and processes the linked website account. Persistent backup cleanup can be asynchronous. Closure ends your account and access. Customer-workspace and shared materials are handled separately under clause 8 of this site's Privacy Policy; sharing does not automatically exempt them from deletion. Contact us for help transferring a sole administrator's role; that process must not unreasonably delay your closure request. |
| Required retained records | Records necessary for security, disputes, tax or accounting are retained for the applicable period and then deleted or anonymised; they are not used to continue everyday account services. The region’s general Privacy Policy gives account and transaction retention details. |

If refundable balances, unsettled matters or a service failure prevent deletion, the app explains the reason. Contact us through the account-deletion resource below to resolve it; continuing to use the app is not a condition for requesting deletion.

## 6. Your choices and rights {#rights}

You may request access, correction, a copy, deletion, withdrawal of consent or restriction of processing, and portability or a complaint where applicable. Contact [[support.email]]; we normally respond within one month. We verify account ownership without asking for your password or login verification code.

In the app, open Settings and choose Delete account. If you no longer have the app, cannot sign in or want to request deletion of particular cloud data, use the Account and data deletion link on this page. Deleting an account ends related account services; save material you need first.

## 7. Security, children and changes {#protection}

Login sessions use Keychain on iOS, AssetStoreKit on HarmonyOS and WeChat local storage in the mini program. These different mechanisms should not all be understood as system-encrypted storage.

Network traffic uses HTTPS, and production access is limited to necessary personnel. No system is completely secure; we handle and notify personal-data incidents as applicable law requires.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Optional AI features and content reports {#assistant}

Only after you enable capture organization or automatic naming do image thumbnails, sampled video frames, up to the first 30 seconds of audio and necessary text pass through the configured OpenRouter route to relevant image, audio or auxiliary model services. They generate filenames, tags and filing fields; audio transcripts may feed further organization. Results are stored with the filing. When disabled, ordinary capture and transfer follow the process above.

The personal assistant requires an active subscription, cloud-backup authorization and separate consent. Questions, necessary conversation history, authorized project summaries and necessary source text pass through our cloud to OpenRouter and the inference provider to generate answers. Necessary search queries may reach Qichacha or PKULaw.

Summaries, questions, answers and source references are stored in your cloud account. Disabling the assistant deletes summaries and assistant conversations, not original files. Starting a new conversation does not delete old records. Safety-check and system-generated review records for the cloud personal assistant (including a hash of the text, source IP address and the client's User-Agent string; check logs do not contain the text, and chat text is not automatically attached to review tickets) are kept separately: check logs for 180 days, and review tickets while open and for 180 days after review is completed. Turning off the assistant or closing your account does not automatically shorten this, unless earlier deletion is required by law. For details of these records, tool-call records and backups, see clauses 2 and 8 of this site's Privacy Policy. You can also request deletion through this page’s account and data deletion channel.

Content reports contain text you choose to submit and necessary account, platform, conversation and handling records. They support investigation, are read by people and are not passed to AI. This reporting entry does not automatically attach full chats, project files or runtime logs.
