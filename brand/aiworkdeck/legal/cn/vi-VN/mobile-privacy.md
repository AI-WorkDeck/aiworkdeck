---
eyebrow: Privacy and data
effective: Có hiệu lực từ ngày 22 tháng 12 năm 2026 · Thông tin công ty sửa đổi ngày 2026-11-16
contents: Contents
---

# Chính sách quyền riêng tư di động AI WorkDeck

Thông báo này giải thích cách BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED xử lý dữ liệu cá nhân trong AI WorkDeck cho iOS, Android, HarmonyOS và chương trình nhỏ WeChat: tài khoản, thu thập tư liệu, tệp dự án, truyền đám mây và AI tùy chọn. Tệp được gửi đến dự án bạn chọn; lưu cục bộ trên máy tính không có nghĩa tệp di động không được tải lên.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Chi tiết quyền thiết bị và hồ sơ cục bộ dưới đây áp dụng cho Android. iOS và HarmonyOS cũng có thể lưu tọa độ thu thập đã được cho phép tại máy; biểu mẫu tải lên không gửi riêng tọa độ hay bản kê, nhưng tư liệu gốc có thể giữ siêu dữ liệu vị trí của chính nó. Chương trình nhỏ WeChat không gọi API vị trí. Sao chép vào album hệ thống mặc định bật trên iOS, tắt trên HarmonyOS và WeChat, theo cài đặt từng ứng dụng. Ghi âm nền iOS dùng âm thanh hệ thống và Hoạt động trực tiếp, không phải thông báo thường trực Android. Lịch cá nhân và lời nhắc của các ứng dụng này không đọc hay ghi lịch hệ thống.

Bên kiểm soát dữ liệu: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), thành lập tại Bắc Kinh, Trung Quốc. Mã tín dụng xã hội thống nhất: 911101053483482356. Địa chỉ đăng ký: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Liên hệ: [[support.email]].

[[web.host]] do BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED vận hành. www.workdeck.ai là trang quốc tế, do Zhen Shan Mei Grace Legacy US Limited vận hành theo điều khoản riêng. Cơ sở dữ liệu, tài khoản, mật khẩu, số dư, quyền lợi đã mua và khóa tài khoản của hai dịch vụ là tách biệt và không thể chuyển nhượng. Để sử dụng trang kia, hãy đăng ký tại đó và tham khảo điều khoản cũng như chính sách bảo mật của trang đó.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Hồ sơ thu thập cục bộ Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Quyền Android và hoạt động nền {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Máy chủ và kho lưu trữ đối tượng của dịch vụ Trung Quốc nằm tại Trung Quốc đại lục. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Hộp thư chỉ thị thường trực trên di động (chuyển tiếp trực tiếp chỉ trong bộ nhớ, không lưu trên đám mây).** Khi bạn xem hoặc xử lý các mục chỉ thị thường trực từ di động, yêu cầu được chuyển tiếp trong bộ nhớ qua backend đám mây tiện ích bổ sung hiện có của chúng tôi (addin.aiworkdeck.com / addin.workdeck.ai) đến máy tính để bàn đang trực tuyến của bạn; máy này trả về bản tóm tắt báo cáo và áp dụng quyết định của bạn tại chỗ; không có gì được lưu vào cơ sở dữ liệu đám mây, trên đĩa hoặc trong nhật ký.

**Trò chuyện với trợ lý và xem chỉ thị thường trực trên di động (chuyển tiếp trực tiếp, không lưu trên đám mây).** Khi bạn xem các trợ lý và trạng thái của chỉ thị thường trực trên điện thoại, hoặc trò chuyện với một trợ lý, những gì bạn nói, câu trả lời của trợ lý, cùng tên, nội dung, tên vụ việc, tiến độ và chi phí của trợ lý và chỉ thị thường trực, cũng như tên tệp đang được xử lý, được chuyển tiếp trực tiếp qua đám mây của chúng tôi giữa điện thoại của bạn và máy tính của bạn đang trực tuyến. Cuộc trò chuyện được máy tính của bạn xử lý và lưu trên đó; đám mây chỉ chuyển tiếp trong bộ nhớ và không ghi vào cơ sở dữ liệu, không lưu trên đĩa, không ghi nhật ký nội dung. Khi máy tính của bạn ngoại tuyến, điện thoại chỉ hiển thị rằng máy ngoại tuyến.

Hồ sơ và bộ nhớ của trợ lý chỉ được lưu trên máy tính của bạn. Khi bạn trò chuyện với trợ lý đó, hoặc khi trợ lý thực hiện một chỉ thị thường trực, chúng được gửi làm ngữ cảnh đến mô hình AI mà bạn đã chọn.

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

Phiên đăng nhập dùng Keychain trên iOS, AssetStoreKit trên HarmonyOS và bộ nhớ cục bộ WeChat trong chương trình nhỏ. Không thể xem tất cả cơ chế khác nhau này là lưu trữ mã hóa của hệ thống.

Lưu lượng mạng dùng HTTPS và quyền truy cập môi trường vận hành chỉ dành cho nhân sự cần thiết. Không hệ thống nào an toàn tuyệt đối; chúng tôi xử lý và thông báo sự cố dữ liệu cá nhân theo luật áp dụng.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Tính năng AI tùy chọn và báo cáo nội dung {#assistant}

Chỉ khi bật sắp xếp nội dung thu thập hoặc đặt tên tự động, ảnh thu nhỏ, khung hình trích xuất, tối đa 30 giây đầu của âm thanh và văn bản cần thiết mới được gửi qua tuyến Alibaba Cloud Bailian đã cấu hình tới các mô hình tương ứng. Mô hình tạo tên tệp, thẻ và trường lưu trữ; bản chép âm thanh có thể dùng cho bước sắp xếp tiếp theo. Kết quả được lưu cùng hồ sơ. Khi tắt, việc thu thập và truyền thông thường vẫn theo quy trình trên.

Trợ lý yêu cầu gói đăng ký còn hiệu lực, quyền sao lưu đám mây và sự đồng ý riêng. Câu hỏi, lịch sử cần thiết, tóm tắt dự án được phép và văn bản nguồn cần thiết đi qua đám mây của chúng tôi đến Alibaba Cloud Bailian và nhà cung cấp suy luận. Truy vấn cần thiết có thể được gửi đến Qichacha hoặc PKULaw.

Tóm tắt, câu hỏi, câu trả lời và liên kết nguồn được lưu trong tài khoản đám mây. Tắt trợ lý sẽ xóa tóm tắt và hội thoại của trợ lý, không xóa tệp gốc. Tạo hội thoại mới không xóa bản ghi cũ. Bạn cũng có thể yêu cầu xóa qua kênh xóa tài khoản và dữ liệu trên trang này.

Báo cáo nội dung gồm phần mô tả bạn chủ động gửi và thông tin tài khoản, nền tảng, hội thoại, xử lý cần thiết. Báo cáo phục vụ việc xem xét và có thể được dịch vụ AI đã cấu hình xử lý khi bật phân loại tự động. Tính năng này không tự đính kèm toàn bộ hội thoại, tệp dự án hay nhật ký chạy.
