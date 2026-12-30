---
eyebrow: Privacy and data
effective: 2026年12月22日施行 · 会社情報の改訂日：2026-11-16
contents: Contents
---

# AI WorkDeck モバイルプライバシーポリシー

本ポリシーは、BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED が iOS、Android、HarmonyOS 版 AI WorkDeck と WeChat ミニプログラムで扱う、アカウント、撮影・録音、プロジェクトファイル、クラウド転送、任意の AI 機能に関する個人情報を説明します。ファイルは選択したプロジェクトへ転送されます。デスクトップのローカル保存は、モバイルのファイルが送信されないことを意味しません。

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

以下の端末権限とローカル記録の詳細は Android に関するものです。iOS と HarmonyOS も許可された撮影座標をローカル記録に保存できます。アップロードフォームは座標やマニフェストを別送しませんが、元のメディア自体に位置情報が残る場合があります。WeChat ミニプログラムは位置 API を呼び出しません。システムアルバムへのコピーは iOS で既定オン、HarmonyOS と WeChat で既定オフで、各端末の設定で選べます。iOS のバックグラウンド録音はシステム音声機能とライブアクティビティを使い、Android の常駐通知とは異なります。各クライアントの個人カレンダーとリマインダーはシステムカレンダーを読み書きしません。

個人データ管理者：BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司)。中国北京市に設立。統一社会信用コード：911101053483482356。登記住所：Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China。連絡先：[[support.email]]。

[[web.host]] は BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED が運営しています。www.workdeck.ai は国際版サイトであり、Zhen Shan Mei Grace Legacy US Limited が独自の規約に基づいて運営しています。両サービスのデータベース、アカウント、パスワード、残高、購入済みの利用権およびアカウントキーは別々のものであり、移転することはできません。もう一方のサイトを利用するには、そのサイトで登録し、その利用規約とプライバシーポリシーをご確認ください。

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Android のローカル撮影記録 | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android の権限とバックグラウンド動作 {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. 中国向けサービスのサーバーとオブジェクトストレージは中国本土にあります。 Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**モバイルの継続指示受信箱（リアルタイム中継・メモリ上のみ・クラウドには保存しません）。** モバイルから継続指示の項目を表示または操作すると、リクエストは既存のアドイン用クラウドバックエンド（addin.aiworkdeck.com / addin.workdeck.ai）をメモリ上でのみ経由して、オンラインのお客様のデスクトップに届きます。デスクトップは報告の要約を返し、お客様の判断をローカルで実行します。クラウドのデータベース、ディスク、ログには何も保存されません。

**モバイルでのアシスタントとの会話と継続指示の表示（リアルタイム中継・クラウドには保存しません）。** スマートフォンでアシスタントや継続指示の状況を表示するとき、またはアシスタントと会話するときは、お客様の発言、アシスタントの回答、アシスタントと継続指示の名称・内容・案件名・進捗・費用、および処理中のファイル名が、当社のクラウドを経由して、お客様のスマートフォンと現在オンラインのお客様のパソコンとの間でリアルタイムに中継されます。会話はパソコンで処理され、パソコン上に保存されます。クラウドはメモリ上でのみ中継し、データベースへの書き込み、ディスクへの保存、内容のログ記録は行いません。パソコンがオフラインの場合、スマートフォンにはオフラインであることのみが表示されます。

アシスタントのプロフィールと記憶は、お客様のパソコンにのみ保存されます。そのアシスタントと会話するとき、またはアシスタントが継続指示を実行するときは、コンテキストとして、お客様が選択した AI モデルに送信されます。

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

ログインセッションは iOS では Keychain、HarmonyOS では AssetStoreKit、ミニプログラムでは WeChat のローカルストレージを使います。これらの仕組みをすべてシステム暗号化ストレージと解釈することはできません。

通信には HTTPS を使用し、本番環境へのアクセスは必要な担当者に限定します。完全に安全なシステムはありません。個人情報に関する事故は適用法令に従って対応し、通知します。

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. 任意の AI 機能とコンテンツの報告 {#assistant}

資料整理や自動命名を有効にした場合に限り、画像のサムネイル、動画の抽出フレーム、録音の冒頭最大30秒と必要な文章を、設定済みの Alibaba Cloud Bailian 経由で画像・音声・補助モデルに送ります。ファイル名、タグ、整理項目を生成し、音声の文字起こしを続く整理に使用する場合があります。結果は資料とともに保存します。無効時の通常の収集と転送は前述の方法に従います。

アシスタントには有効なサブスクリプション、クラウドバックアップの許可、および個別の同意が必要です。質問、必要な会話履歴、許可済みプロジェクトの要約と必要な原文は、当社クラウドを経由して Alibaba Cloud Bailian と推論事業者に送信されます。必要な検索内容は企查查または北大法宝に送信される場合があります。

要約、質問、回答、出典の関連情報はクラウドアカウントに保存されます。アシスタントを無効にすると要約と会話は削除されますが、元のファイルは削除されません。新しい会話を始めても過去の記録は削除されません。本ページのアカウント・データ削除窓口からも削除を申請できます。

コンテンツ報告には、自分で入力した説明と、必要なアカウント、プラットフォーム、会話識別子、対応記録が含まれます。サポート対応に利用し、自動分類が有効な場合は設定済みの AI サービスで処理することがあります。この報告機能は会話全文、プロジェクトファイル、実行ログを自動添付しません。
