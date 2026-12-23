---
eyebrow: Legal
effective: Effective 2026-12-22 · Thông tin công ty sửa đổi ngày 2026-11-16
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
- [[web.host]] và www.aiworkdeck.com do cùng một công ty vận hành. Hạ tầng, cơ sở dữ liệu, tài khoản, mật khẩu, số dư, quyền đã mua và khóa tài khoản vẫn riêng biệt và không thể chuyển giữa hai trang. Để dùng trang còn lại, hãy đăng ký riêng và đọc điều khoản cùng chính sách quyền riêng tư của trang đó.

## 1. Who we are {#controller}

Bên kiểm soát dữ liệu: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), thành lập tại Bắc Kinh, Trung Quốc. Mã tín dụng xã hội thống nhất: 911101053483482356. Địa chỉ đăng ký: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Liên hệ: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] và www.aiworkdeck.com do cùng một công ty vận hành. Hạ tầng, cơ sở dữ liệu, tài khoản, mật khẩu, số dư, quyền đã mua và khóa tài khoản vẫn riêng biệt và không thể chuyển giữa hai trang. Để dùng trang còn lại, hãy đăng ký riêng và đọc điều khoản cùng chính sách quyền riêng tư của trang đó.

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
| Đồng bộ kho tri thức của nhóm/hãng (Team Vault) | Ghi chú Markdown, tệp đính kèm và tên tệp/thư mục mà thành viên đưa vào kho của nhóm hoặc hãng; ID tài khoản tác giả và thời điểm của mỗi phiên bản; trạng thái khóa thư mục | Đồng bộ kho giữa các thành viên nhóm, lưu lịch sử phiên bản và cho phép khôi phục, áp dụng khóa thư mục | Performance of a contract (Art. 6(1)(b)) |
| Bảng khối lượng công việc của nhóm (tùy chọn) | Theo thành viên và ngày: số phút hoạt động, số lần mở ứng dụng, số lượt AI, số lần gọi công cụ AI, số lần chỉnh sửa bằng AI và thủ công, số dự án tạo mới, số việc chưa giao; theo dự án: số phút, lượt AI và chỉnh sửa, kèm tên dự án chỉ khi nhóm bật chia sẻ tên dự án (nếu không là mã ẩn danh) | Hiển thị bảng khối lượng công việc cho quản lý nhóm và hãng | Performance of a contract (Art. 6(1)(b)) |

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

**Kiểm tra cập nhật ứng dụng.** Sau khi chọn trang web, ứng dụng máy tính định kỳ tải xuống một tệp kê khai cập nhật đã ký và, khi có phiên bản mới hơn, tải gói cập nhật hoặc trình cài đặt tương ứng. Mọi nội dung tải xuống đều được xác minh bằng khóa công khai tích hợp trong ứng dụng và mã băm trong tệp kê khai trước khi sử dụng. Các yêu cầu này chỉ tải tệp về; không tải lên bất kỳ dữ liệu tài liệu, dự án hay tài khoản nào, và máy chủ sẽ thấy địa chỉ IP của bạn cùng thời điểm gửi yêu cầu. Máy chủ được sử dụng: nguồn cập nhật của chúng tôi www.aiworkdeck.com (đường dẫn /update/desktop/) và lượt tải GitHub Release trên github.com (GitHub chuyển hướng đến máy chủ lưu trữ tệp của riêng mình để cung cấp tệp). Trang Trung Quốc thử nguồn cập nhật của chúng tôi trước rồi đến GitHub; trang quốc tế thử GitHub trước và **nếu không kết nối được GitHub (ví dụ trên mạng ở Trung Quốc đại lục) sẽ chuyển sang nguồn cập nhật của chúng tôi**, nơi cung cấp cùng các tệp đã ký. Bản dựng sạch (clean build) chỉ dùng nguồn cập nhật được ghi trong trình cài đặt, và các phiên bản chạy tách biệt (ví dụ khi đặt AWD_HOME) không kiểm tra cập nhật.

**Hộp thư chỉ thị thường trực trên di động (chuyển tiếp trực tiếp chỉ trong bộ nhớ, không lưu trên đám mây).** Khi bạn xem hoặc xử lý các mục chỉ thị thường trực từ di động, yêu cầu được chuyển tiếp trong bộ nhớ qua backend đám mây tiện ích bổ sung hiện có của chúng tôi (addin.aiworkdeck.com / addin.workdeck.ai) đến máy tính để bàn đang trực tuyến của bạn; máy này trả về bản tóm tắt báo cáo và áp dụng quyết định của bạn tại chỗ; không có gì được lưu vào cơ sở dữ liệu đám mây, trên đĩa hoặc trong nhật ký.

**Trò chuyện với trợ lý và xem chỉ thị thường trực trên di động (chuyển tiếp trực tiếp, không lưu trên đám mây).** Khi bạn xem các trợ lý và trạng thái của chỉ thị thường trực trên điện thoại, hoặc trò chuyện với một trợ lý, những gì bạn nói, câu trả lời của trợ lý, cùng tên, nội dung, tên vụ việc, tiến độ và chi phí của trợ lý và chỉ thị thường trực, cũng như tên tệp đang được xử lý, được chuyển tiếp trực tiếp qua đám mây của chúng tôi giữa điện thoại của bạn và máy tính của bạn đang trực tuyến. Cuộc trò chuyện được máy tính của bạn xử lý và lưu trên đó; đám mây chỉ chuyển tiếp trong bộ nhớ và không ghi vào cơ sở dữ liệu, không lưu trên đĩa, không ghi nhật ký nội dung. Khi máy tính của bạn ngoại tuyến, điện thoại chỉ hiển thị rằng máy ngoại tuyến.

Hồ sơ và bộ nhớ của trợ lý chỉ được lưu trên máy tính của bạn. Khi bạn trò chuyện với trợ lý đó, hoặc khi trợ lý thực hiện một chỉ thị thường trực, chúng được gửi làm ngữ cảnh đến mô hình AI mà bạn đã chọn.

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

Đơn vị vận hành và bên kiểm soát dữ liệu ở Trung Quốc đại lục; dịch vụ quốc tế được lưu trữ tại Singapore và sử dụng nhà cung cấp tại các quốc gia khác. Nếu bạn ở EEA, Vương quốc Anh hoặc quốc gia khác có quy định chuyển dữ liệu, dữ liệu được chuyển ra ngoài quốc gia đó trong các trường hợp sau:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | Trung Quốc đại lục (bên kiểm soát); Singapore (lưu trữ) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Tệp cập nhật ứng dụng khi không kết nối được GitHub | Trung Quốc đại lục (máy chủ của chúng tôi tại Bắc Kinh, www.aiworkdeck.com) | Cần thiết cho chức năng cập nhật mà bạn sử dụng; máy chủ chỉ thấy địa chỉ IP của bạn và thời điểm gửi yêu cầu |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Danh mục | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of you closing it |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger, tax and invoicing records | Ít nhất 7 năm kể từ cuối năm tài chính liên quan, hoặc lâu hơn nếu pháp luật áp dụng yêu cầu. Đóng tài khoản không rút ngắn thời hạn này; hồ sơ được giữ với quyền truy cập hạn chế chỉ cho mục đích kế toán. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Đồng bộ kho tri thức của nhóm/hãng (Team Vault) | Lưu trong thời gian nhóm hoặc hãng còn tồn tại; tệp đã xóa và các phiên bản trước được giữ làm lịch sử để có thể khôi phục; nội dung do thành viên viết vẫn ở trong kho của nhóm sau khi thành viên đó rời đi. Liên hệ chúng tôi để xóa toàn bộ kho của nhóm hoặc hãng. Nội dung kho chỉ được gửi tới mô hình AI khi thành viên dùng một tính năng AI đọc nội dung đó (ví dụ bộ nhớ nhóm trong trò chuyện AI); chúng tôi không dùng nội dung này để huấn luyện mô hình |
| Bảng khối lượng công việc của nhóm (tùy chọn) | Không nhận dữ liệu nào cho đến khi quản trị viên hãng (nhóm không thuộc hãng: quản trị viên nhóm) bật bảng; khi bật, máy tính có thể gửi tối đa 30 ngày gần nhất. Tắt sẽ ẩn dữ liệu nhưng vẫn lưu giữ. Lưu trong thời gian nhóm còn tồn tại; nhóm chuyển sang hãng khác sẽ mang theo lịch sử và quản trị viên nhóm trụ sở của hãng đó có thể xem. Khi thành viên xóa tài khoản, dữ liệu của họ được ẩn danh ngay lập tức, nhóm chỉ giữ tổng số ẩn danh; bạn cũng có thể liên hệ chúng tôi để xóa |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Lịch sử dự án trong bản sao lưu đám mây.** Khi tắt lịch sử phiên bản của một dự án (xóa lịch sử của dự án) hoặc xóa dự án, các bản sao lịch sử của dự án đó cũng bị xóa khỏi bản sao lưu đám mây (nếu đang ngoại tuyến thì thực hiện ở lần kết nối tiếp theo); các bản sao trong bản sao lưu máy chủ đã mã hóa của chúng tôi hết hạn trong vòng 28 ngày.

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

## 11. Trẻ em {#minors}

Dịch vụ dành cho người đi làm chuyên nghiệp và không cung cấp cho bất kỳ ai dưới 18 tuổi. Chúng tôi không cố ý thu thập dữ liệu cá nhân từ trẻ em. Nếu chúng tôi biết rằng mình đang lưu giữ dữ liệu về một trẻ em, chúng tôi sẽ xóa dữ liệu đó ngay lập tức.

Cha mẹ hoặc người giám hộ nhận biết được trường hợp như vậy có thể liên hệ với chúng tôi tại và chúng tôi sẽ xử lý ngay không chậm trễ.

## 12. Thay đổi đối với chính sách này {#changes}

Chúng tôi có thể sửa đổi chính sách này. Đối với các thay đổi quan trọng — mục đích mới, danh mục dữ liệu mới, người nhận mới hoặc điểm chuyển giao dữ liệu mới — chúng tôi sẽ thông báo cho bạn qua thông báo trên website và qua email ít nhất 30 ngày trước khi có hiệu lực, và sẽ xin sự đồng ý mới khi pháp luật yêu cầu.

Ngày có hiệu lực ở đầu trang này luôn phản ánh phiên bản hiện hành. Các phiên bản trước có thể được cung cấp theo yêu cầu qua email.

## 13. Liên hệ và khiếu nại {#contact}

Về bất kỳ câu hỏi, yêu cầu hoặc khiếu nại nào liên quan đến chính sách này hoặc cách chúng tôi xử lý dữ liệu cá nhân của bạn, vui lòng gửi thư tới . Chúng tôi sẽ trả lời trong vòng một tháng.

Vui lòng trước hết gửi vấn đề cho chúng tôi — hầu hết các vấn đề được giải quyết nhanh hơn khi xử lý trực tiếp. Tuy nhiên, bạn không bắt buộc phải làm vậy và bạn không bao giờ mất quyền khiếu nại đến nơi khác:

- Nếu bạn ở trong Khu vực Kinh tế châu Âu (EEA), bạn có thể khiếu nại với cơ quan bảo vệ dữ liệu của quốc gia nơi bạn sinh sống, nơi bạn làm việc, hoặc nơi xảy ra hành vi vi phạm được cho là xảy ra;
- Nếu bạn ở Vương quốc Anh, bạn có thể khiếu nại với Văn phòng Ủy viên Thông tin (Information Commissioner's Office);
- Nếu bạn ở Hồng Kông, bạn có thể khiếu nại với Văn phòng Ủy viên Riêng tư về Dữ liệu cá nhân;
- Ở nơi khác, bạn có thể khiếu nại với cơ quan giám sát bảo vệ dữ liệu tại nơi bạn sinh sống.

Bạn cũng có thể theo đuổi biện pháp tư pháp, hoặc sử dụng phương thức giải quyết tranh chấp được quy định trong Điều khoản Dịch vụ.
