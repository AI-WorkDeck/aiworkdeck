---
eyebrow: Legal
effective: Effective 2026-12-22 · कंपनी विवरण संशोधित: 2026-11-16
contents: Contents
---

# Privacy Policy

This policy explains how  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) collects, uses, stores and discloses personal information when you use the AI WorkDeck website and desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then Alibaba Cloud Model Studio and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- डेस्कटॉप दस्तावेज़, प्रोजेक्ट और कार्य इतिहास आपके उपकरण पर रहते हैं। प्लेटफ़ॉर्म AI बुलाने पर ज़रूरी पाठ, फ़ाइल अंश, चित्र और संदर्भ चीन के गेटवे से Model Studio को भेजे जाते हैं। स्थानीय भंडारण का अर्थ सर्वर को दरकिनार करना नहीं है।
- **Six platform-sourced services do pass through our servers** (text recognition, web search, company registry data, securities and financial data, statute and case law search, meeting transcription): we buy from the vendor on your behalf so you need no key of your own, and the content each call requires is relayed through us to that vendor. **All six vendors are inside mainland China, so this tier involves no cross-border transfer.** Only meeting audio is held briefly on our side, and it is deleted once transcription finishes. Any of them can be switched to your own key or turned off. See clauses 2, 6, 7 and 8.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). There is no third-party analytics, advertising or tracking code, and web fonts are self-hosted, so no request goes to a third party.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off.
- बीजिंग से प्रवेश का अर्थ यह नहीं कि सभी अनुमान चीन की मुख्यभूमि में होते हैं। प्रसंस्करण स्थान चुने गए मॉडल की तैनाती पर निर्भर है; China Elastic Zone मॉडल मुख्यभूमि के बाहर डेटा संसाधित कर सकते हैं। विदेश से वेबसाइट तक पहुँच अभी भी सिंगापुर कैश नोड का उपयोग करती है।
- **To exercise your rights** (access, correction, deletion, account closure, withdrawal of consent), write to . We respond within fifteen working days.

## 1. Who we are {#controller}

डेटा नियंत्रक: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), बीजिंग, चीन में स्थापित। एकीकृत सामाजिक क्रेडिट कोड: 911101053483482356। पंजीकृत पता: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China। संपर्क: [[support.email]]।

For anything concerning personal information protection, contact . The same address reaches the person responsible for personal information protection.

This policy covers the AI WorkDeck website, desktop application, Office add-ins and related services. It exists in Chinese and English; in the event of any discrepancy, the Chinese version prevails.

## 2. What we collect {#collect}

We collect on a "no more than needed" basis. The table sets out what we collect, why, and on what basis.

| Context | Information | Purpose | Basis |
| --- | --- | --- | --- |
| Registration | Username, email, password, display name, bio (optional) | Create and identify your account, account recovery, public profile | Necessary to enter into and perform the contract |
| Staying signed in | Session token (in the awd_session cookie) | Maintain your session | Necessary to perform the contract |
| Password storage | Salted scrypt hash only | Verify your password | Necessary to perform the contract |
| Top-ups and payments | Order number, WeChat Pay transaction ID, payer WeChat openid, amount, status, timestamps | Take payment, reconcile, handle refunds and disputes | Contract + legal obligation (tax and bookkeeping) |
| Wallet and transactions | Balance, ledger entries, purchases, entitlements, creator earnings | Accounting, entitlement checks, settlement | Necessary to perform the contract |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application | Necessary to perform the contract |
| AI credit | सीमित कॉल प्रमाण-पत्र, अकाउंट प्राधिकरण, मॉडल, उपयोग और निपटान रिकॉर्ड | Provision and meter your AI credit | Necessary to perform the contract |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Necessary to perform the contract |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a conversation sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (can be switched off) |
| Platform-sourced external services | The content each call requires (the image to recognize, a search query, a company name, a ticker, a search term, meeting audio), plus one ledger entry containing no content (service, quantity, amount, timestamp) | Call the vendor on your behalf and meter the usage | Necessary to perform the contract (your call is the request) |
| Server logs | Timestamp, request path, status code, IP address | Security, troubleshooting, attack mitigation | Reasonably necessary security maintenance + legal obligation |
| टीम/फ़र्म ज्ञान भंडार (Team Vault) सिंक | सदस्यों द्वारा टीम या फ़र्म भंडार में रखे गए Markdown नोट्स, अटैचमेंट और फ़ाइल/फ़ोल्डर के नाम; हर संस्करण के लेखक की खाता ID और समय; फ़ोल्डर लॉक | टीम सदस्यों के बीच भंडार सिंक करना, संस्करण इतिहास रखना और पुनर्स्थापना की सुविधा देना, फ़ोल्डर लॉक लागू करना | Necessary to enter into and perform the contract |
| टीम वर्कलोड बोर्ड (वैकल्पिक) | प्रति सदस्य और प्रति दिन: सक्रिय मिनट, ऐप खोलने की संख्या, AI बातचीत, AI टूल कॉल, AI और मैन्युअल संपादनों की संख्या, बनाए गए प्रोजेक्ट, असाइन न किए गए कार्य; प्रति प्रोजेक्ट: मिनट, AI बातचीत और संपादन, प्रोजेक्ट का नाम केवल तब जब टीम प्रोजेक्ट नाम साझा करती है (अन्यथा एक गुमनाम कोड) | टीम और फ़र्म प्रबंधकों को वर्कलोड बोर्ड दिखाना | Necessary to enter into and perform the contract |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device. **When you hand a specific piece of content to a specific external service** (an image to text recognition, a recording to transcription): we then relay the part of it that the call requires to the vendor. Apart from meeting audio held briefly, we retain none of it (see clauses 6 and 8);
- प्लेटफ़ॉर्म AI बुलाने पर डेस्कटॉप वार्तालाप चीन के गेटवे से गुजरते हैं; बिलिंग लॉग और खाते उनकी सामग्री नहीं रखते। ऐड-इन वार्तालाप का भंडारण और हटाना खंड 6 और 8 के अनुसार है।
- Sensitive personal information such as phone numbers, ID numbers, facial images or fingerprints;
- Location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK.

We do not use any of your content to train models, and we do not sell personal information.

## 4. Cookies {#cookies}

The site sets one cookie:

| नाम | Purpose | Attributes | Lifetime |
| --- | --- | --- | --- |
| awd_session | Keeps you signed in | HttpOnly, SameSite=Lax | 30 दिन |

This cookie is strictly necessary for signing in and cannot be disabled while staying signed in. We use no analytics, advertising or cross-site tracking cookies. Web fonts are bundled into the site at build time, so loading a page makes no font request to any third party.

You can delete the cookie in your browser; the effect is the same as signing out.

## 5. How we use it {#use}

- Running the service: identifying accounts, checking entitlements, settling charges, delivering what you bought;
- Security: spotting anomalous sign-ins and abuse, rate limiting, mitigating attacks, diagnosing faults;
- Improving the product: aggregate statistics from anonymous telemetry showing which features get used and where people drop off;
- Legal obligations: keeping records required by tax, accounting and cybersecurity rules;
- Communicating with you: service changes, security incidents, changes to the terms.

We do not use the information for anything else. If we ever need to, we will ask for your consent separately. We do not carry out automated decision-making, and we do not use personal information for targeted messaging or differential pricing.

## 6. Disclosure and third parties {#third-parties}

> चीन साइट का प्लेटफ़ॉर्म AI (डेस्कटॉप चैट, Office/WPS ऐड-इन और वेबसाइट पर AI से Skill लेखन) AI WorkDeck के चीन स्थित सर्वर से Alibaba Cloud Model Studio के बीजिंग प्रवेश बिंदु और वास्तविक मॉडल प्रदाता तक जाता है। गेटवे के बिलिंग खाते में अकाउंट, मॉडल, उपयोग और लागत दर्ज होती है, भेजी गई सामग्री नहीं। ऐड-इन वार्तालाप और Skill के मौजूदा भंडारण नियम अपरिवर्तित हैं। Model Studio और अनुमान प्रदाताओं की अपनी भंडारण, प्रशिक्षण और प्रसंस्करण-स्थान नीतियाँ लागू हैं। हमारे गेटवे नियम तीसरे पक्ष द्वारा शून्य भंडारण की गारंटी नहीं देते। मॉडल तैनाती: https://help.aliyun.com/zh/model-studio/beijing-access-information

We do not provide your personal information to third parties except as follows:

| Recipient | Information | Purpose | Location |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Order number, amount, item description | Collect payment, refunds, reconciliation | Mainland China |
| Alibaba Cloud Model Studio और वास्तविक मॉडल प्रदाता | वर्तमान प्रश्न, आवश्यक वार्तालाप इतिहास, फ़ाइल अंश और चित्र | मॉडल अनुमान, उपयोग मापन और निपटान | बीजिंग प्रवेश; वास्तविक प्रसंस्करण मॉडल की तैनाती के अनुसार, चीन की मुख्यभूमि के बाहर भी संभव |
| GitHub, Inc. | Network request data when downloading installers | Host installers and open-source code | United States |
| Alibaba Cloud Computing Ltd. | Server and network-level technical data | Hosting and network acceleration | Mainland China + Singapore node |
| Alibaba Cloud (Tingwu) | Your meeting audio and its transcript | Speech transcription and speaker separation | Mainland China |
| Alibaba Cloud (OCR) | The image you submit for recognition | Image text recognition | Mainland China |
| Bocha (web search) | Your search query | Return web search results | Mainland China |
| Qichacha | The company name or unified social credit code you look up | Return company registry data | Mainland China |
| Tushare | The ticker and fields you query | Return securities and financial data | Mainland China |
| PKULaw | Your statute and case law search term | Return statute and case law results | Mainland China |

> **How the six platform-sourced services flow.** The last six rows are the vendors behind the "platform-sourced" tier: we buy from them on your behalf, so you need no key of your own, and the content each call requires is relayed to the vendor through our servers and metered against your balance. **All six are inside mainland China**, so this tier involves no cross-border transfer. We do not log, store or train on what we relay; the sole exception is meeting audio, which is held briefly in our object storage so the transcription service can read it and is deleted once that finishes (see clause 8). Any of them can be switched, under Settings → Platform Services in the desktop app, to your own key (the app then talks to that vendor directly, bypassing us) or turned off entirely.

> चीन साइट का प्लेटफ़ॉर्म AI (डेस्कटॉप चैट, Office/WPS ऐड-इन और वेबसाइट पर AI से Skill लेखन) AI WorkDeck के चीन स्थित सर्वर से Alibaba Cloud Model Studio के बीजिंग प्रवेश बिंदु और वास्तविक मॉडल प्रदाता तक जाता है। गेटवे के बिलिंग खाते में अकाउंट, मॉडल, उपयोग और लागत दर्ज होती है, भेजी गई सामग्री नहीं। ऐड-इन वार्तालाप और Skill के मौजूदा भंडारण नियम अपरिवर्तित हैं। बीजिंग से प्रवेश का अर्थ यह नहीं कि सभी अनुमान चीन की मुख्यभूमि में होते हैं। प्रसंस्करण स्थान चुने गए मॉडल की तैनाती पर निर्भर है; China Elastic Zone मॉडल मुख्यभूमि के बाहर डेटा संसाधित कर सकते हैं। विदेश से वेबसाइट तक पहुँच अभी भी सिंगापुर कैश नोड का उपयोग करती है।

**ऐप अपडेट जाँच।** साइट चुनने के बाद डेस्कटॉप ऐप समय-समय पर एक हस्ताक्षरित अपडेट मैनिफ़ेस्ट डाउनलोड करता है और नया संस्करण उपलब्ध होने पर संबंधित अपडेट पैकेज या इंस्टॉलर डाउनलोड करता है। डाउनलोड की गई हर चीज़ उपयोग से पहले ऐप में अंतर्निहित सार्वजनिक कुंजी और मैनिफ़ेस्ट के हैश से सत्यापित की जाती है। ये अनुरोध केवल फ़ाइलें प्राप्त करते हैं; कोई दस्तावेज़, प्रोजेक्ट या खाता डेटा अपलोड नहीं किया जाता, और सर्वर आपका IP पता तथा अनुरोध का समय देखता है। उपयोग किए जाने वाले होस्ट: हमारा अपडेट स्रोत [[web.host]] (/update/desktop/ पथ) और github.com पर GitHub Release डाउनलोड (फ़ाइल देने के लिए GitHub अपने फ़ाइल-स्टोरेज होस्ट पर रीडायरेक्ट करता है)। चीन साइट पहले हमारे अपडेट स्रोत से और फिर GitHub से जुड़ती है; अंतरराष्ट्रीय साइट पहले GitHub से जुड़ती है और **GitHub तक न पहुँच पाने पर (जैसे मुख्यभूमि चीन के नेटवर्क पर) हमारे अपडेट स्रोत पर लौट आती है**, जहाँ वही हस्ताक्षरित फ़ाइलें उपलब्ध हैं। क्लीन बिल्ड केवल इंस्टॉलर में दर्ज अपडेट स्रोत का उपयोग करते हैं, और अलग-थलग इंस्टेंस (जैसे AWD_HOME सेट होने पर) अपडेट की जाँच नहीं करते।

**मोबाइल पर स्थायी निर्देश इनबॉक्स (लाइव इन-मेमोरी रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप मोबाइल से स्थायी निर्देश की प्रविष्टियाँ देखते हैं या उन पर कार्रवाई करते हैं, तो अनुरोध हमारे मौजूदा ऐड-इन क्लाउड बैकएंड (addin.aiworkdeck.com / addin.workdeck.ai) से केवल मेमोरी में होकर आपके ऑनलाइन डेस्कटॉप तक पहुँचते हैं, जो रिपोर्ट का सारांश लौटाता है और आपका निर्णय स्थानीय रूप से लागू करता है; क्लाउड डेटाबेस, डिस्क या लॉग में कुछ भी सहेजा नहीं जाता।

**मोबाइल से सहायकों से बातचीत और स्थायी निर्देश देखना (लाइव रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप अपने फ़ोन पर अपने सहायकों और स्थायी निर्देशों की स्थिति देखते हैं, या किसी सहायक से बातचीत करते हैं, तो आपकी कही बात, सहायक के उत्तर, सहायकों और स्थायी निर्देशों के नाम, सामग्री, मामलों के नाम, प्रगति और खर्च, तथा जिस फ़ाइल पर काम चल रहा है उसका नाम, हमारे क्लाउड के माध्यम से आपके फ़ोन और आपके उस कंप्यूटर के बीच लाइव रिले किए जाते हैं जो इस समय ऑनलाइन है। बातचीत आपके कंप्यूटर द्वारा संसाधित होती है और उसी पर सहेजी जाती है; क्लाउड उसे केवल मेमोरी में रिले करता है और उसे डेटाबेस में नहीं लिखता, डिस्क पर संग्रहीत नहीं करता और उसकी सामग्री दर्ज नहीं करता। जब आपका कंप्यूटर ऑफ़लाइन होता है, तो आपके फ़ोन पर केवल यह दिखता है कि वह ऑफ़लाइन है।

किसी सहायक की प्रोफ़ाइल और स्मृतियाँ केवल आपके कंप्यूटर पर सहेजी जाती हैं। जब आप उस सहायक से बातचीत करते हैं, या वह किसी स्थायी निर्देश को निष्पादित करता है, तो वे संदर्भ के रूप में आपके चुने हुए AI मॉडल को भेजी जाती हैं।

We may also disclose information where the law requires: cooperating with judicial or administrative authorities, where necessary to protect the public interest or someone's vital interests, or where you have made the information public yourself. In a merger, division or transfer of assets we will transfer personal information along with the business, telling you the recipient's name and contact details beforehand; the recipient must continue to honour this policy or seek your consent afresh.

## 7. Transfers outside mainland China {#cross-border}

Given the architecture described above, your information is transferred outside mainland China in the following cases:

- बीजिंग से प्रवेश का अर्थ यह नहीं कि सभी अनुमान चीन की मुख्यभूमि में होते हैं। प्रसंस्करण स्थान चुने गए मॉडल की तैनाती पर निर्भर है; China Elastic Zone मॉडल मुख्यभूमि के बाहर डेटा संसाधित कर सकते हैं। विदेश से वेबसाइट तक पहुँच अभी भी सिंगापुर कैश नोड का उपयोग करती है।
- Downloading a desktop installer sends your request to GitHub, Inc. in the United States;
- जब हमारे अपडेट स्रोत तक नहीं पहुँचा जा सकता, तब डेस्कटॉप ऐप वही हस्ताक्षरित अपडेट फ़ाइलें संयुक्त राज्य अमेरिका स्थित GitHub, Inc. से प्राप्त करता है;
- Visitors outside mainland China are served by a cache node in Singapore, which fetches from the origin server in Beijing.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> आपकी अपनी कुंजी कॉन्फ़िगर किए गए प्रदाता का मार्ग और नीतियाँ उपयोग करती है; पूरी तरह स्थानीय मॉडल उपकरण पर प्रसंस्करण करते हैं। स्थान जानने के लिए मॉडल की तैनाती जानकारी देखें। इंस्टॉलर अभी भी GitHub से वितरित होते हैं।

As required by the Personal Information Protection Law, we tell you separately the name and contact details of each overseas recipient, the purpose and method of processing, the categories of information involved and how to exercise your rights against that recipient, and we obtain your separate consent. You may withdraw that consent at any time; we will then stop the corresponding transfer, though the related features will no longer work.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| श्रेणी | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of closure |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger and invoicing records | At least 10 years from completion of the transaction (Article 29 of the Detailed Rules for the Implementation of the Tax Collection and Administration Law); closing your account does not shorten this |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Content relayed for platform-sourced calls | Not retained. It passes through our servers only while that call is being made |
| Meeting audio files | Deleted by the program as soon as transcription finishes or the task fails; a 24-hour lifecycle rule on the object storage clears anything missed. The transcript is not kept on our side once returned to the desktop app |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 6 months (Article 21 of the Cybersecurity Law requires no less than 6 months) |
| टीम/फ़र्म ज्ञान भंडार (Team Vault) सिंक | टीम या फ़र्म के अस्तित्व में रहने तक रखा जाता है; हटाई गई फ़ाइलें और पिछले संस्करण इतिहास के रूप में रखे जाते हैं ताकि उन्हें पुनर्स्थापित किया जा सके; किसी सदस्य द्वारा लिखी गई सामग्री उसके टीम छोड़ने के बाद भी टीम भंडार में रहती है। किसी टीम या फ़र्म का पूरा भंडार हटाने के लिए हमसे संपर्क करें। भंडार की सामग्री AI मॉडल को केवल तब भेजी जाती है जब कोई सदस्य उसे पढ़ने वाली AI सुविधा का उपयोग करता है (उदाहरण के लिए AI चैट में टीम मेमोरी); हम इसका उपयोग मॉडल प्रशिक्षण के लिए नहीं करते |
| टीम वर्कलोड बोर्ड (वैकल्पिक) | जब तक फ़र्म एडमिन (फ़र्म से बाहर की टीम के लिए टीम एडमिन) बोर्ड चालू नहीं करता, कुछ भी स्वीकार नहीं किया जाता; चालू करने पर डेस्कटॉप पिछले 30 दिनों तक का डेटा भेज सकते हैं। बंद करने पर डेटा छिप जाता है पर रखा जाता है। टीम के रहने तक रखा जाता है; दूसरी फ़र्म में जाने वाली टीम अपना इतिहास साथ ले जाती है, जिसे उस फ़र्म की मुख्य टीम के एडमिन देख सकते हैं। कोई सदस्य अपना खाता हटाता है तो उसका डेटा तुरंत गुमनाम कर दिया जाता है और टीम के पास केवल गुमनाम योग रहते हैं; आप हमसे इसे हटाने के लिए भी कह सकते हैं |

**हटाई गई बैकअप फ़ाइलें।** जब आपका कंप्यूटर किसी फ़ाइल के हटाए जाने को क्लाउड से सिंक कर देता है, तो उसकी क्लाउड प्रति अधिकतम 30 दिन और रखी जाती है, ताकि ज़रूरत पड़ने पर उसे वापस लाया जा सके। इस दौरान वह आपके फ़ोन पर नहीं दिखती और आपके इस्तेमाल किए गए क्लाउड स्पेस में नहीं गिनी जाती; इसके बाद उसे हटाना शुरू होता है और सफल न होने पर फिर से कोशिश की जाती है। फ़ाइल क्लाउड बैकअप बंद करने, पूरा प्रोजेक्ट हटाने या अपना खाता हटाने पर यह अवधि लागू नहीं होती और सफ़ाई तुरंत शुरू हो जाती है।

**क्लाउड बैकअप में प्रोजेक्ट इतिहास।** किसी प्रोजेक्ट का संस्करण इतिहास बंद करने (उसका इतिहास हटाने) या प्रोजेक्ट हटाने पर उस प्रोजेक्ट की इतिहास प्रतियाँ भी क्लाउड बैकअप से हटा दी जाती हैं (ऑफ़लाइन होने पर, अगली बार कनेक्ट होने पर); हमारे एन्क्रिप्टेड सर्वर बैकअप में मौजूद प्रतियाँ 28 दिनों के भीतर समाप्त हो जाती हैं।

Beyond these periods we delete or anonymise. Where the law requires longer, the law governs.

## 9. How we protect it {#security}

- In transit: HTTPS is enforced site-wide;
- Passwords: stored as salted scrypt hashes — we cannot recover your original password;
- Account keys: only the hash and prefix are stored; the plaintext is shown to you once at generation and then exists nowhere in our systems;
- Model keys: stored encrypted;
- Access control: production access is limited to those who need it;
- Durability: financial data is written transactionally and backed up regularly.

No system is perfectly secure. If personal information is leaked, altered or lost in a way that may harm you, we will take remedial action immediately and notify you and the competent authorities as the law requires.

## 10. Your rights {#rights}

Under the Personal Information Protection Law you have the following rights over the personal information we handle:

- **Access and copy** — find out what we hold about you and obtain a copy;
- **Correct and supplement** — have inaccurate or incomplete information fixed; account details can also be edited yourself;
- **Delete** — where the purpose is fulfilled, you withdraw consent, or we have processed unlawfully;
- **Portability** — have your information transferred to another handler you designate, where it meets the conditions set by the national cyberspace authority;
- **Withdraw consent** — for anything processed on the basis of consent, such as telemetry and cross-border transfers;
- **Restrict or object** — ask us to limit or refuse particular processing;
- **Explanation** — ask us to explain this policy and our processing rules;
- **Close your account** — at any time, after which we handle your information as set out in clause 8.

How to exercise them: edit your details and revoke account keys yourself in your account; for anything else, write to  identifying your account and what you want. We may ask you to verify your identity first. We respond within fifteen working days, and will explain if a complex request needs longer.

A close relative of a deceased user may exercise rights of access, copying, correction and deletion over that user's relevant personal information, unless the user arranged otherwise during their lifetime.

## 11. Minors {#minors}

The Service is aimed at professionals and is not offered to children under 14. We do not knowingly collect children's personal information. If we find we have collected it without prior guardian consent, we will delete it promptly.

Guardians who become aware of such a case can reach us at .

## 12. Changes to this policy {#changes}

We may revise this policy. For substantive changes to purposes, methods or categories of information, we will notify you by website announcement or email before they take effect, and will seek fresh consent where the law requires it.

Earlier versions are available on request by email.

## 13. Contact and complaints {#contact}

For any question, comment or complaint about this policy or our handling of personal information, write to . We reply within fifteen working days.

If you believe our processing has harmed your rights and our reply does not resolve it, you may also complain to the local cyberspace, telecommunications, public security or market regulation authorities, or pursue the dispute resolution route set out in the Terms of Service.
