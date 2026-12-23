---
eyebrow: Legal
effective: Effective 2026-12-22 · कंपनी विवरण संशोधित: 2026-11-16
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
- [[web.host]] और www.aiworkdeck.com का संचालन एक ही कंपनी करती है। इनके बुनियादी ढाँचे, डेटाबेस, खाते, पासवर्ड, शेष राशि, खरीदे गए अधिकार और खाता कुंजियाँ अलग हैं और स्थानांतरित नहीं की जा सकतीं। दूसरी साइट के लिए अलग पंजीकरण करें और उसकी शर्तें तथा गोपनीयता नीति देखें।

## 1. Who we are {#controller}

डेटा नियंत्रक: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), बीजिंग, चीन में स्थापित। एकीकृत सामाजिक क्रेडिट कोड: 911101053483482356। पंजीकृत पता: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China। संपर्क: [[support.email]]।

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> [[web.host]] और www.aiworkdeck.com का संचालन एक ही कंपनी करती है। इनके बुनियादी ढाँचे, डेटाबेस, खाते, पासवर्ड, शेष राशि, खरीदे गए अधिकार और खाता कुंजियाँ अलग हैं और स्थानांतरित नहीं की जा सकतीं। दूसरी साइट के लिए अलग पंजीकरण करें और उसकी शर्तें तथा गोपनीयता नीति देखें।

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
| Account keys | SHA-256 hash and prefix only; no plaintext retained | डेस्कटॉप एप्लिकेशन और Office ऐड-इन को प्रमाणित करें | अनुबंध का निष्पादन (अनुच्छेद 6(1)(b)) |
| AI क्रेडिट | अपस्ट्रीम मॉडल प्रदाता द्वारा जारी रनटाइम कुंजी (एन्क्रिप्टेड रूप में संग्रहीत), कोटा सीमा और उपयोग के कुल आंकड़े | आपके AI क्रेडिट का प्रावधान और मापन | अनुबंध का निष्पादन (अनुच्छेद 6(1)(b)) |
| Plaza सबमिशन | आपके द्वारा सबमिट किया गया Skill या प्लगइन और आपकी लेखक पहचान | समीक्षा, प्रकाशन, वितरण, निपटान | अनुबंध का निष्पादन (अनुच्छेद 6(1)(b)) |
| उत्पाद प्रतिक्रिया | आपके द्वारा लिखा गया पाठ, संलग्न कोई भी फ़ाइल या स्क्रीनशॉट, ऐप संस्करण, और एक इंस्टॉलेशन पहचानकर्ता | समस्या का निदान करें, उसे ठीक करें, और आपको उत्तर दें | आपकी सहमति, जो इसे भेजने का विकल्प चुनने से दी जाती है (अनुच्छेद 6(1)(a)) |
| डेस्कटॉप टेलीमेट्री | यादृच्छिक इंस्टॉल पहचानकर्ता (UUID), ऐप संस्करण, श्वेतसूची में शामिल इवेंट नाम, सत्र अनुक्रम कुंजी, और गैर-संवेदनशील विशेषताओं का एक छोटा सेट | गतिविधि और फ़ीचर उपयोग को मापें, क्रैश का निदान करें | आपकी सहमति (अनुच्छेद 6(1)(a)); किसी भी समय बंद किया जा सकता है |
| सर्वर लॉग | टाइमस्टैम्प, रिक्वेस्ट पथ, स्टेटस कोड, IP पता, यूज़र एजेंट | सेवा को सुरक्षित रखें, हमलों को कम करें, दोषों का निदान करें | सुरक्षित सेवा संचालित करने में हमारी वैध हित (अनुच्छेद 6(1)(f)) |
| टीम/फ़र्म ज्ञान भंडार (Team Vault) सिंक | सदस्यों द्वारा टीम या फ़र्म भंडार में रखे गए Markdown नोट्स, अटैचमेंट और फ़ाइल/फ़ोल्डर के नाम; हर संस्करण के लेखक की खाता ID और समय; फ़ोल्डर लॉक | टीम सदस्यों के बीच भंडार सिंक करना, संस्करण इतिहास रखना और पुनर्स्थापना की सुविधा देना, फ़ोल्डर लॉक लागू करना | Performance of a contract (Art. 6(1)(b)) |
| टीम वर्कलोड बोर्ड (वैकल्पिक) | प्रति सदस्य और प्रति दिन: सक्रिय मिनट, ऐप खोलने की संख्या, AI बातचीत, AI टूल कॉल, AI और मैन्युअल संपादनों की संख्या, बनाए गए प्रोजेक्ट, असाइन न किए गए कार्य; प्रति प्रोजेक्ट: मिनट, AI बातचीत और संपादन, प्रोजेक्ट का नाम केवल तब जब टीम प्रोजेक्ट नाम साझा करती है (अन्यथा एक गुमनाम कोड) | टीम और फ़र्म प्रबंधकों को वर्कलोड बोर्ड दिखाना | Performance of a contract (Art. 6(1)(b)) |

> **टेलीमेट्री के बारे में:** टेलीमेट्री रिक्वेस्ट का IP पता केवल रेट लिमिटिंग के लिए मेमोरी में उपयोग किया जाता है और इसे **कभी भी डेटाबेस में नहीं लिखा जाता**। यादृच्छिक इंस्टॉल पहचानकर्ता और आपके खाते के बीच कोई लिंक रिकॉर्ड नहीं किया जाता, इसलिए हम टेलीमेट्री को किसी व्यक्ति तक नहीं पहुँचा सकते। सेटिंग्स में टेलीमेट्री बंद करने से यह पूरी तरह रुक जाती है; उत्पाद में कुछ और नहीं बदलता।

जहाँ हम वैध हित पर निर्भर करते हैं, हमने उस हित को आपके अधिकारों के साथ तौला है और यह निष्कर्ष निकाला है कि वह उन पर भारी नहीं है; प्रोसेसिंग सुरक्षा और दोष निदान तक सीमित है, और आप किसी भी समय खंड 10 के तहत आपत्ति कर सकते हैं।

अनुबंध के लिए आवश्यक चिह्नित डेटा प्रदान करना खाता रखने की एक शर्त है: इसके बिना हम खाता बना या चला नहीं सकते। सहमति पर आधारित सब कुछ वास्तव में वैकल्पिक है।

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

| नाम | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax, Secure | 30 दिन |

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

**ऐप अपडेट जाँच।** साइट चुनने के बाद डेस्कटॉप ऐप समय-समय पर एक हस्ताक्षरित अपडेट मैनिफ़ेस्ट डाउनलोड करता है और नया संस्करण उपलब्ध होने पर संबंधित अपडेट पैकेज या इंस्टॉलर डाउनलोड करता है। डाउनलोड की गई हर चीज़ उपयोग से पहले ऐप में अंतर्निहित सार्वजनिक कुंजी और मैनिफ़ेस्ट के हैश से सत्यापित की जाती है। ये अनुरोध केवल फ़ाइलें प्राप्त करते हैं; कोई दस्तावेज़, प्रोजेक्ट या खाता डेटा अपलोड नहीं किया जाता, और सर्वर आपका IP पता तथा अनुरोध का समय देखता है। उपयोग किए जाने वाले होस्ट: हमारा अपडेट स्रोत www.aiworkdeck.com (/update/desktop/ पथ) और github.com पर GitHub Release डाउनलोड (फ़ाइल देने के लिए GitHub अपने फ़ाइल-स्टोरेज होस्ट पर रीडायरेक्ट करता है)। चीन साइट पहले हमारे अपडेट स्रोत से और फिर GitHub से जुड़ती है; अंतरराष्ट्रीय साइट पहले GitHub से जुड़ती है और **GitHub तक न पहुँच पाने पर (जैसे मुख्यभूमि चीन के नेटवर्क पर) हमारे अपडेट स्रोत पर लौट आती है**, जहाँ वही हस्ताक्षरित फ़ाइलें उपलब्ध हैं। क्लीन बिल्ड केवल इंस्टॉलर में दर्ज अपडेट स्रोत का उपयोग करते हैं, और अलग-थलग इंस्टेंस (जैसे AWD_HOME सेट होने पर) अपडेट की जाँच नहीं करते।

**मोबाइल पर स्थायी निर्देश इनबॉक्स (लाइव इन-मेमोरी रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप मोबाइल से स्थायी निर्देश की प्रविष्टियाँ देखते हैं या उन पर कार्रवाई करते हैं, तो अनुरोध हमारे मौजूदा ऐड-इन क्लाउड बैकएंड (addin.aiworkdeck.com / addin.workdeck.ai) से केवल मेमोरी में होकर आपके ऑनलाइन डेस्कटॉप तक पहुँचते हैं, जो रिपोर्ट का सारांश लौटाता है और आपका निर्णय स्थानीय रूप से लागू करता है; क्लाउड डेटाबेस, डिस्क या लॉग में कुछ भी सहेजा नहीं जाता।

**मोबाइल से सहायकों से बातचीत और स्थायी निर्देश देखना (लाइव रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप अपने फ़ोन पर अपने सहायकों और स्थायी निर्देशों की स्थिति देखते हैं, या किसी सहायक से बातचीत करते हैं, तो आपकी कही बात, सहायक के उत्तर, सहायकों और स्थायी निर्देशों के नाम, सामग्री, मामलों के नाम, प्रगति और खर्च, तथा जिस फ़ाइल पर काम चल रहा है उसका नाम, हमारे क्लाउड के माध्यम से आपके फ़ोन और आपके उस कंप्यूटर के बीच लाइव रिले किए जाते हैं जो इस समय ऑनलाइन है। बातचीत आपके कंप्यूटर द्वारा संसाधित होती है और उसी पर सहेजी जाती है; क्लाउड उसे केवल मेमोरी में रिले करता है और उसे डेटाबेस में नहीं लिखता, डिस्क पर संग्रहीत नहीं करता और उसकी सामग्री दर्ज नहीं करता। जब आपका कंप्यूटर ऑफ़लाइन होता है, तो आपके फ़ोन पर केवल यह दिखता है कि वह ऑफ़लाइन है।

किसी सहायक की प्रोफ़ाइल और स्मृतियाँ केवल आपके कंप्यूटर पर सहेजी जाती हैं। जब आप उस सहायक से बातचीत करते हैं, या वह किसी स्थायी निर्देश को निष्पादित करता है, तो वे संदर्भ के रूप में आपके चुने हुए AI मॉडल को भेजी जाती हैं।

We may also disclose data where the law requires: complying with a binding order from a court or authority with jurisdiction over us, where necessary to protect the vital interests of any person, or where you have made the information public yourself. Where we are legally permitted to tell you about such a request, we will. In a merger, division or transfer of assets we would transfer personal data along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy.

## 7. International transfers {#cross-border}

संचालक और डेटा नियंत्रक मुख्यभूमि चीन में हैं; अंतरराष्ट्रीय सेवा सिंगापुर में होस्ट की जाती है और अन्य देशों के प्रदाताओं का उपयोग करती है। यदि आप EEA, ब्रिटेन या स्थानांतरण नियमों वाले अन्य देश में हैं, तो आपका डेटा इन स्थितियों में उस देश से बाहर स्थानांतरित होता है:

| Transfer | Destination | Safeguard we rely on |
| --- | --- | --- |
| Running your account, wallet and the website itself | मुख्यभूमि चीन (नियंत्रक); सिंगापुर (होस्टिंग) | Necessary for performance of your contract with us (Art. 49(1)(b) GDPR); contractual commitments with the hosting provider |
| Content you send through the platform AI channel, the Office/WPS add-in or AI-assisted Skill drafting | United States (OpenRouter, Inc.) | Standard Contractual Clauses in the provider's terms, and necessity for performance of the feature you asked for |
| Payments | Ireland and United States (Stripe) | Standard Contractual Clauses in Stripe's data processing agreement; EU-US Data Privacy Framework where applicable |
| Installer downloads | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| GitHub तक न पहुँच पाने पर ऐप अपडेट फ़ाइलें | मुख्यभूमि चीन (बीजिंग में हमारा सर्वर, www.aiworkdeck.com) | आपके द्वारा उपयोग की जाने वाली अपडेट सुविधा के लिए आवश्यक; सर्वर केवल आपका IP पता और अनुरोध का समय देखता है |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| श्रेणी | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of you closing it |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger, tax and invoicing records | संबंधित वित्तीय वर्ष के अंत से कम से कम 7 वर्ष, या लागू कानून के अनुसार अधिक समय तक। खाता बंद करने से यह अवधि कम नहीं होती; ये रिकॉर्ड सीमित पहुँच के साथ केवल लेखांकन के लिए रखे जाते हैं। |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 दिन |
| टीम/फ़र्म ज्ञान भंडार (Team Vault) सिंक | टीम या फ़र्म के अस्तित्व में रहने तक रखा जाता है; हटाई गई फ़ाइलें और पिछले संस्करण इतिहास के रूप में रखे जाते हैं ताकि उन्हें पुनर्स्थापित किया जा सके; किसी सदस्य द्वारा लिखी गई सामग्री उसके टीम छोड़ने के बाद भी टीम भंडार में रहती है। किसी टीम या फ़र्म का पूरा भंडार हटाने के लिए हमसे संपर्क करें। भंडार की सामग्री AI मॉडल को केवल तब भेजी जाती है जब कोई सदस्य उसे पढ़ने वाली AI सुविधा का उपयोग करता है (उदाहरण के लिए AI चैट में टीम मेमोरी); हम इसका उपयोग मॉडल प्रशिक्षण के लिए नहीं करते |
| टीम वर्कलोड बोर्ड (वैकल्पिक) | जब तक फ़र्म एडमिन (फ़र्म से बाहर की टीम के लिए टीम एडमिन) बोर्ड चालू नहीं करता, कुछ भी स्वीकार नहीं किया जाता; चालू करने पर डेस्कटॉप पिछले 30 दिनों तक का डेटा भेज सकते हैं। बंद करने पर डेटा छिप जाता है पर रखा जाता है। टीम के रहने तक रखा जाता है; दूसरी फ़र्म में जाने वाली टीम अपना इतिहास साथ ले जाती है, जिसे उस फ़र्म की मुख्य टीम के एडमिन देख सकते हैं। कोई सदस्य अपना खाता हटाता है तो उसका डेटा तुरंत गुमनाम कर दिया जाता है और टीम के पास केवल गुमनाम योग रहते हैं; आप हमसे इसे हटाने के लिए भी कह सकते हैं |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**क्लाउड बैकअप में प्रोजेक्ट इतिहास।** किसी प्रोजेक्ट का संस्करण इतिहास बंद करने (उसका इतिहास हटाने) या प्रोजेक्ट हटाने पर उस प्रोजेक्ट की इतिहास प्रतियाँ भी क्लाउड बैकअप से हटा दी जाती हैं (ऑफ़लाइन होने पर, अगली बार कनेक्ट होने पर); हमारे एन्क्रिप्टेड सर्वर बैकअप में मौजूद प्रतियाँ 28 दिनों के भीतर समाप्त हो जाती हैं।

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
