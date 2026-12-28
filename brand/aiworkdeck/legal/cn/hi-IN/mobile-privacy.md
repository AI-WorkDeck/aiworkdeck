---
eyebrow: Privacy and data
effective: 22 दिसंबर 2026 से प्रभावी · कंपनी विवरण संशोधित: 2026-11-16
contents: Contents
---

# AI WorkDeck मोबाइल गोपनीयता नीति

यह सूचना बताती है कि BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED, iOS, Android, HarmonyOS और WeChat मिनी प्रोग्राम के AI WorkDeck में खातों, कैप्चर, परियोजना फ़ाइलों, क्लाउड हस्तांतरण और वैकल्पिक AI का व्यक्तिगत डेटा कैसे संभालता है। फ़ाइलें चुनी गई परियोजना में भेजी जाती हैं; डेस्कटॉप पर स्थानीय संग्रह का अर्थ यह नहीं कि मोबाइल फ़ाइलें अपलोड नहीं होतीं।

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

नीचे दिए डिवाइस अनुमति और स्थानीय रिकॉर्ड के विवरण Android के लिए हैं। iOS और HarmonyOS भी अनुमति प्राप्त कैप्चर निर्देशांक स्थानीय रिकॉर्ड में रख सकते हैं; अपलोड फ़ॉर्म निर्देशांक या मैनिफेस्ट अलग से नहीं भेजते, लेकिन मूल मीडिया में उसका स्थान मेटाडेटा रह सकता है। WeChat मिनी प्रोग्राम स्थान API नहीं बुलाता। सिस्टम एल्बम की प्रति iOS में डिफ़ॉल्ट चालू और HarmonyOS व WeChat में बंद है; प्रत्येक ऐप की सेटिंग लागू होती है। iOS पृष्ठभूमि रिकॉर्डिंग सिस्टम ऑडियो और Live Activities का उपयोग करती है, Android की स्थायी सूचनाओं का नहीं। इन क्लाइंट के निजी कैलेंडर और रिमाइंडर सिस्टम कैलेंडर को पढ़ते या लिखते नहीं हैं।

डेटा नियंत्रक: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), बीजिंग, चीन में स्थापित। एकीकृत सामाजिक क्रेडिट कोड: 911101053483482356। पंजीकृत पता: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China। संपर्क: [[support.email]]।

[[web.host]] का संचालन BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED करती है। www.workdeck.ai अंतरराष्ट्रीय साइट है, जिसका संचालन Zhen Shan Mei Grace Legacy US Limited अपनी अलग शर्तों के तहत करती है। दोनों सेवाओं के डेटाबेस, खाते, पासवर्ड, शेष राशि, खरीदे गए अधिकार और खाता कुंजियाँ अलग-अलग हैं और एक से दूसरी में स्थानांतरित नहीं की जा सकतीं। दूसरी साइट का उपयोग करने के लिए वहाँ पंजीकरण करें और उसकी शर्तें और गोपनीयता नीति देखें।

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Android स्थानीय कैप्चर रिकॉर्ड | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Android अनुमतियाँ और पृष्ठभूमि गतिविधि {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. चीन सेवा के सर्वर और ऑब्जेक्ट स्टोरेज मुख्यभूमि चीन में हैं। Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**मोबाइल पर स्थायी निर्देश इनबॉक्स (लाइव इन-मेमोरी रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप मोबाइल से स्थायी निर्देश की प्रविष्टियाँ देखते हैं या उन पर कार्रवाई करते हैं, तो अनुरोध हमारे मौजूदा ऐड-इन क्लाउड बैकएंड (addin.aiworkdeck.com / addin.workdeck.ai) से केवल मेमोरी में होकर आपके ऑनलाइन डेस्कटॉप तक पहुँचते हैं, जो रिपोर्ट का सारांश लौटाता है और आपका निर्णय स्थानीय रूप से लागू करता है; क्लाउड डेटाबेस, डिस्क या लॉग में कुछ भी सहेजा नहीं जाता।

**मोबाइल से सहायकों से बातचीत और स्थायी निर्देश देखना (लाइव रिले, क्लाउड में कोई भंडारण नहीं)।** जब आप अपने फ़ोन पर अपने सहायकों और स्थायी निर्देशों की स्थिति देखते हैं, या किसी सहायक से बातचीत करते हैं, तो आपकी कही बात, सहायक के उत्तर, सहायकों और स्थायी निर्देशों के नाम, सामग्री, मामलों के नाम, प्रगति और खर्च, तथा जिस फ़ाइल पर काम चल रहा है उसका नाम, हमारे क्लाउड के माध्यम से आपके फ़ोन और आपके उस कंप्यूटर के बीच लाइव रिले किए जाते हैं जो इस समय ऑनलाइन है। बातचीत आपके कंप्यूटर द्वारा संसाधित होती है और उसी पर सहेजी जाती है; क्लाउड उसे केवल मेमोरी में रिले करता है और उसे डेटाबेस में नहीं लिखता, डिस्क पर संग्रहीत नहीं करता और उसकी सामग्री दर्ज नहीं करता। जब आपका कंप्यूटर ऑफ़लाइन होता है, तो आपके फ़ोन पर केवल यह दिखता है कि वह ऑफ़लाइन है।

किसी सहायक की प्रोफ़ाइल और स्मृतियाँ केवल आपके कंप्यूटर पर सहेजी जाती हैं। जब आप उस सहायक से बातचीत करते हैं, या वह किसी स्थायी निर्देश को निष्पादित करता है, तो वे संदर्भ के रूप में आपके चुने हुए AI मॉडल को भेजी जाती हैं।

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

लॉगिन सत्र iOS में Keychain, HarmonyOS में AssetStoreKit और मिनी प्रोग्राम में WeChat स्थानीय संग्रह का उपयोग करते हैं। इन अलग तंत्रों को एक समान सिस्टम-एन्क्रिप्टेड संग्रह नहीं समझना चाहिए।

नेटवर्क संचार HTTPS का उपयोग करता है और उत्पादन पहुँच आवश्यक कर्मियों तक सीमित है। कोई प्रणाली पूरी तरह सुरक्षित नहीं होती; हम लागू कानून के अनुसार व्यक्तिगत डेटा घटनाओं को संभालते हैं और उनकी सूचना देते हैं।

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. वैकल्पिक AI सुविधाएँ और सामग्री की रिपोर्ट {#assistant}

संग्रह को व्यवस्थित करने या अपने आप नाम देने का विकल्प चालू करने पर ही चित्रों के थंबनेल, वीडियो के चुने फ़्रेम, ऑडियो के शुरुआती अधिकतम 30 सेकंड और आवश्यक पाठ कॉन्फ़िगर किए गए Alibaba Cloud Bailian मार्ग से संबंधित मॉडलों को भेजे जाते हैं। वे फ़ाइल नाम, टैग और अभिलेख फ़ील्ड बनाते हैं; प्रतिलेख आगे व्यवस्थित करने में इस्तेमाल हो सकता है। परिणाम अभिलेख के साथ रखे जाते हैं। विकल्प बंद होने पर सामान्य संग्रह और हस्तांतरण ऊपर बताए अनुसार चलता है।

सहायक के लिए सक्रिय सदस्यता, क्लाउड बैकअप की अनुमति और अलग सहमति आवश्यक है। प्रश्न, आवश्यक वार्तालाप इतिहास, अधिकृत परियोजना सारांश और ज़रूरी मूल पाठ हमारे क्लाउड से Alibaba Cloud Bailian और इन्फ़रेंस प्रदाता को भेजे जाते हैं। आवश्यक खोज प्रश्न Qichacha या PKULaw को भेजे जा सकते हैं।

सारांश, प्रश्न, उत्तर और स्रोत संदर्भ आपके क्लाउड खाते में रहते हैं। सहायक बंद करने पर उसके सारांश और वार्तालाप मिटते हैं, मूल फ़ाइलें नहीं। नया वार्तालाप पुराने रिकॉर्ड नहीं मिटाता। इस पृष्ठ के खाता और डेटा मिटाने के माध्यम से भी अनुरोध किया जा सकता है।

सामग्री की रिपोर्ट में आपका स्वेच्छा से भेजा पाठ और आवश्यक खाता, प्लेटफ़ॉर्म, वार्तालाप व निपटान रिकॉर्ड शामिल होते हैं। इनका उपयोग जाँच में होता है और स्वचालित वर्गीकरण चालू होने पर कॉन्फ़िगर की गई AI सेवाएँ इन्हें संसाधित कर सकती हैं। यह विकल्प पूरी चैट, परियोजना फ़ाइलें या रनटाइम लॉग अपने आप संलग्न नहीं करता।
