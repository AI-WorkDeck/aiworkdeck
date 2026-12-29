---
eyebrow: Privacy and data
effective: 2026년 12월 22일부터 적용 · 회사 정보 수정일: 2026-11-16
contents: Contents
---

# AI WorkDeck 모바일 개인정보 처리방침

이 방침은 BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED가 iOS, Android, HarmonyOS용 AI WorkDeck 및 WeChat 미니 프로그램에서 계정, 촬영·녹음, 프로젝트 파일, 클라우드 전송과 선택적 AI 기능의 개인정보를 처리하는 방식을 설명합니다. 파일은 선택한 프로젝트로 전송되며, 데스크톱 로컬 저장이 모바일 파일을 업로드하지 않는다는 뜻은 아닙니다.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

아래 기기 권한과 로컬 기록의 구체적 설명은 Android에 해당합니다. iOS와 HarmonyOS도 허용된 촬영 좌표를 로컬에 저장할 수 있습니다. 업로드 양식은 좌표나 매니페스트를 별도로 보내지 않지만 원본 미디어에 자체 위치 메타데이터가 남을 수 있습니다. WeChat 미니 프로그램은 위치 API를 호출하지 않습니다. 시스템 앨범 복사는 iOS에서 기본 켜짐, HarmonyOS와 WeChat에서 기본 꺼짐이며 각 앱 설정에서 선택합니다. iOS 백그라운드 녹음은 시스템 오디오와 실시간 현황을 사용하며 Android의 지속 알림과 다릅니다. 각 클라이언트의 개인 캘린더와 알림은 시스템 캘린더를 읽거나 쓰지 않습니다.

개인정보 처리자: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司). 중국 베이징에 설립되었습니다. 통합사회신용코드: 911101053483482356. 등록 주소: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. 연락처: [[support.email]].

[[web.host]] 사이트는 BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED에서 운영합니다. www.workdeck.ai 사이트는 국제 사이트로, Zhen Shan Mei Grace Legacy US Limited에서 자체 약관에 따라 운영합니다. 두 서비스의 데이터베이스, 계정, 비밀번호, 잔액, 구매한 이용 권한 및 계정 키는 서로 분리되어 있으며 이전할 수 없습니다. 다른 사이트를 이용하려면 해당 사이트에서 가입하고 그 사이트의 이용약관과 개인정보처리방침을 확인하십시오.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Android 로컬 촬영 기록 | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android 권한과 백그라운드 활동 {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. 중국 서비스의 서버와 객체 저장소는 중국 본토에 있습니다. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**모바일 상시 지시 수신함(실시간 메모리 중계, 클라우드에 저장하지 않음).** 모바일에서 상시 지시 항목을 보거나 처리하면 요청은 기존 애드인 클라우드 백엔드(addin.aiworkdeck.com / addin.workdeck.ai)를 메모리상으로만 거쳐 온라인 상태인 귀하의 데스크톱으로 전달됩니다. 데스크톱은 보고 요약을 반환하고 귀하의 결정을 로컬에서 적용합니다. 클라우드 데이터베이스, 디스크, 로그에는 아무것도 저장되지 않습니다.

**모바일에서 어시스턴트와 대화하고 상시 지시 보기(실시간 중계, 클라우드에 저장하지 않음).** 휴대폰에서 어시스턴트와 상시 지시의 상태를 보거나 어시스턴트와 대화할 때, 귀하가 한 말, 어시스턴트의 답변, 어시스턴트와 상시 지시의 이름·내용·사건명·진행 상황·비용, 그리고 작업 중인 파일 이름은 당사 클라우드를 통해 귀하의 휴대폰과 현재 온라인 상태인 귀하의 컴퓨터 사이에서 실시간으로 중계됩니다. 대화는 귀하의 컴퓨터에서 처리되고 컴퓨터에 저장되며, 클라우드는 메모리상으로만 중계할 뿐 데이터베이스에 기록하거나 디스크에 저장하거나 내용을 로그로 남기지 않습니다. 컴퓨터가 오프라인이면 휴대폰에는 오프라인이라는 표시만 나타납니다.

어시스턴트의 프로필과 기억은 귀하의 컴퓨터에만 저장됩니다. 해당 어시스턴트와 대화하거나 어시스턴트가 상시 지시를 수행할 때, 이는 컨텍스트로서 귀하가 선택한 AI 모델로 전송됩니다.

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

로그인 세션은 iOS에서 Keychain, HarmonyOS에서 AssetStoreKit, 미니 프로그램에서 WeChat 로컬 저장소를 사용합니다. 이 서로 다른 방식을 모두 시스템 암호화 저장소로 이해해서는 안 됩니다.

네트워크 전송은 HTTPS를 사용하며 운영 환경 접근은 필요한 인원으로 제한됩니다. 완전히 안전한 시스템은 없으며 개인정보 사고는 관련 법률에 따라 처리하고 통지합니다.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. 선택적 AI 기능 및 콘텐츠 신고 {#assistant}

자료 정리 또는 자동 이름 지정을 켠 경우에만 이미지 썸네일, 추출한 동영상 프레임, 녹음의 첫 최대 30초와 필요한 텍스트가 설정된 Alibaba Cloud Bailian 경로를 통해 이미지·음성·보조 모델로 전송됩니다. 파일명, 태그, 보관 필드를 생성하며 녹취문을 후속 정리에 사용할 수 있습니다. 결과는 자료와 함께 저장됩니다. 끈 상태에서는 일반 촬영과 전송이 앞서 설명한 방식으로 진행됩니다.

도우미에는 유효한 구독, 클라우드 백업 승인 및 별도 동의가 필요합니다. 질문, 필요한 대화 기록, 승인된 프로젝트 요약과 필요한 원문은 클라우드를 통해 Alibaba Cloud Bailian 및 추론 제공업체로 전송됩니다. 필요한 검색어는 Qichacha 또는 PKULaw에 전송될 수 있습니다.

요약, 질문, 답변 및 출처 연결은 클라우드 계정에 저장됩니다. 도우미를 끄면 요약과 도우미 대화가 삭제되지만 원본 파일은 삭제되지 않습니다. 새 대화를 시작해도 이전 기록은 삭제되지 않습니다. 이 페이지의 계정 및 데이터 삭제 창구로 삭제를 요청할 수도 있습니다.

콘텐츠 신고에는 직접 제출한 설명과 필요한 계정, 플랫폼, 대화 식별 및 처리 기록이 포함됩니다. 지원 처리에 사용되며 자동 분류가 활성화되면 설정된 AI 서비스에서 처리할 수 있습니다. 이 신고 기능은 전체 대화, 프로젝트 파일 또는 실행 로그를 자동 첨부하지 않습니다.
