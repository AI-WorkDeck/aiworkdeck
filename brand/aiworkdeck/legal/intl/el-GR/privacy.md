---
eyebrow: Legal
effective: Effective 2026-12-22 · Αναθεώρηση εταιρικών στοιχείων: 2026-11-16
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
- Οι [[web.host]] και www.aiworkdeck.com λειτουργούν από την ίδια εταιρεία. Οι υποδομές, βάσεις δεδομένων, λογαριασμοί, κωδικοί πρόσβασης, υπόλοιπα, αγορασμένα δικαιώματα και κλειδιά λογαριασμού παραμένουν χωριστά και δεν μεταφέρονται. Για τον άλλο ιστότοπο, εγγραφείτε χωριστά και διαβάστε τους όρους και την πολιτική απορρήτου του.

## 1. Who we are {#controller}

Υπεύθυνος επεξεργασίας: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), συσταθείσα στο Πεκίνο, Κίνα. Ενιαίος κωδικός κοινωνικής πίστωσης: 911101053483482356. Καταχωρισμένη διεύθυνση: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Επικοινωνία: [[support.email]].

For anything concerning privacy or data protection — including exercising your rights — write to . That address reaches the person responsible for data protection at our company.

This policy covers [[web.host]], the desktop application, the Office add-ins and related services.

> Οι [[web.host]] και www.aiworkdeck.com λειτουργούν από την ίδια εταιρεία. Οι υποδομές, βάσεις δεδομένων, λογαριασμοί, κωδικοί πρόσβασης, υπόλοιπα, αγορασμένα δικαιώματα και κλειδιά λογαριασμού παραμένουν χωριστά και δεν μεταφέρονται. Για τον άλλο ιστότοπο, εγγραφείτε χωριστά και διαβάστε τους όρους και την πολιτική απορρήτου του.

This policy exists in English and Chinese. In the event of any discrepancy, the English version prevails.

## 2. Τι συλλέγουμε, γιατί και με βάση ποια νομική αιτία {#collect}

Συλλέγουμε δεδομένα με βάση την αρχή «όχι περισσότερα από όσα χρειάζονται». Ο πίνακας παρουσιάζει κάθε κατηγορία προσωπικών δεδομένων, τον σκοπό χρήσης τους και τη νομική βάση στην οποία βασιζόμαστε δυνάμει του GDPR και ισοδύναμων νόμων.

| Πλαίσιο | Δεδομένα | Σκοπός | Νομική βάση |
| --- | --- | --- | --- |
| Εγγραφή | Όνομα χρήστη, email, κωδικός πρόσβασης, εμφανιζόμενο όνομα, βιογραφικό σημείωμα (προαιρετικό) | Δημιουργία και αναγνώριση του λογαριασμού σας, ανάκτηση λογαριασμού, δημόσιο προφίλ | Εκτέλεση σύμβασης (Άρθρο 6(1)(β)) |
| Διατήρηση σύνδεσης | Session token (στο cookie awd_session) | Συντήρηση της συνεδρίας σας | Εκτέλεση σύμβασης (Άρθρο 6(1)(β)) |
| Αποθήκευση κωδικού πρόσβασης | Μόνο hash scrypt με salt | Επαλήθευση του κωδικού πρόσβασής σας | Εκτέλεση σύμβασης (Άρθρο 6(1)(β)) |
| Πληρωμές | Αριθμός παραγγελίας, αναγνωριστικό πληρωμής Stripe, ποσό, νόμισμα, φορολογική κατάσταση, χώρα, κατάσταση πληρωμής, χρονικές σημάνσεις | Εισπραγμή πληρωμής, υπολογισμός φόρου, συμφωνία λογαριασμών, διαχείριση επιστροφών χρημάτων και chargebacks | Σύμβαση (Άρθρο 6(1)(β)) + νομική υποχρέωση για φορολογικά και λογιστικά αρχεία (Άρθρο 6(1)(γ)) |
| Πορτοφόλι και συναλλαγές | Υπόλοιπο, εγγραφές καθολικού, αγορές, δικαιώματα χρήσης, κέρδη δημιουργών | Λογιστική, έλεγχος δικαιωμάτων χρήσης, εκκαθάριση | Performance of a contract (Art. 6(1)(b)) |
| Account keys | SHA-256 hash and prefix only; no plaintext retained | Authenticate the desktop application and Office add-ins | Performance of a contract (Art. 6(1)(b)) |
| AI credit | Runtime key issued by the upstream model provider (stored encrypted), quota limit and usage totals | Provision and meter your AI credit | Performance of a contract (Art. 6(1)(b)) |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Performance of a contract (Art. 6(1)(b)) |
| Product feedback | The text you write, any file or screenshot you attach, app version, and an installation identifier | Diagnose the problem, fix it, and reply to you | Your consent, given by choosing to send it (Art. 6(1)(a)) |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a session sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (Art. 6(1)(a)); can be switched off at any time |
| Server logs | Timestamp, request path, status code, IP address, user agent | Keep the service secure, mitigate attacks, diagnose faults | Our legitimate interest in operating a secure service (Art. 6(1)(f)) |
| Συγχρονισμός αποθετηρίου γνώσης ομάδας/γραφείου (Team Vault) | Σημειώσεις Markdown, συνημμένα και ονόματα αρχείων/φακέλων που τα μέλη τοποθετούν στο αποθετήριο της ομάδας ή του γραφείου· αναγνωριστικό λογαριασμού του συντάκτη και χρόνος κάθε έκδοσης· κλειδώματα φακέλων | Συγχρονισμός του αποθετηρίου μεταξύ των μελών, διατήρηση ιστορικού εκδόσεων και δυνατότητα επαναφοράς, εφαρμογή κλειδωμάτων φακέλων | Εκτέλεση σύμβασης (Άρθρο 6(1)(β)) |
| Πίνακας φόρτου εργασίας ομάδας (προαιρετικός) | Ανά μέλος και ημέρα: ενεργά λεπτά, εκκινήσεις εφαρμογής, γύροι ΤΝ, κλήσεις εργαλείων ΤΝ, αριθμός επεξεργασιών από ΤΝ και χειροκίνητων, έργα που δημιουργήθηκαν, μη ανατεθειμένες εργασίες· ανά έργο: λεπτά, γύροι ΤΝ και επεξεργασίες, με το όνομα του έργου μόνο όταν η ομάδα κοινοποιεί ονόματα έργων (αλλιώς ανώνυμος κωδικός) | Εμφάνιση πίνακα φόρτου εργασίας στους υπευθύνους ομάδας και γραφείου | Εκτέλεση σύμβασης (Άρθρο 6(1)(β)) |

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
| Alibaba Cloud (Singapore) Private Limited | Δεδομένα τεχνικού επιπέδου διακομιστή και δικτύου για αυτόν τον ιστότοπο | Φιλοξενία και δίκτυο για αυτόν τον ιστότοπο | Σιγκαπούρη |
| Τα εισερχόμενα σχολίων μας | Μόνο τα σχόλια που επιλέγετε ενεργά να στείλετε, μαζί με ό,τι επισυνάψετε σε αυτά | Διάγνωση και επίλυση του προβλήματος που αναφέρατε | Ηπειρωτική Κίνα — βλ. ρήτρα 7 |

> **Το πού πηγαίνουν πραγματικά τα περιεχόμενα AI αξίζει μια σημείωση.** Η απευθείας σύνδεση επιφάνειας εργασίας που περιγράφεται παρακάτω δεν ισχύει για το πρόσθετο Office/WPS, το οποίο χρησιμοποιεί τη φιλοξενούμενη διαδρομή που περιγράφεται σε αυτή τη ρήτρα. Όταν χρησιμοποιείτε το κανάλι AI της πλατφόρμας στην εφαρμογή επιφάνειας εργασίας, το περιεχόμενό σας πηγαίνει **απευθείας** από τον υπολογιστή σας στο OpenRouter και δεν περνά ποτέ από τους διακομιστές μας — εκδίδουμε μόνο το κλειδί quota και δεν μπορούμε να δούμε τις συνομιλίες σας. Όταν χρησιμοποιείτε το «AI-assisted Skill drafting» του ιστότοπου, η περιγραφή που πληκτρολογείτε προωθείται στο OpenRouter από τον διακομιστή μας. Σε κάθε περίπτωση, το περιεχόμενο εγκαταλείπει τη χώρα στην οποία βρίσκεστε. Όταν ο διεθνής ιστότοπος εκδίδει το κλειδί AI της πλατφόρμας και τη λίστα μοντέλων σας, εντοπίζει τη χώρα ή την περιοχή σας από τη διεύθυνση IP σας σε μια βάση δεδομένων που φυλάσσεται στον δικό μας διακομιστή, για να αποφασίσει ποια μοντέλα είναι διαθέσιμα στην περιοχή σας· η αναζήτηση δεν αποστέλλεται σε κανέναν τρίτο, δεν αποθηκεύεται ούτε η διεύθυνση IP σας ούτε το αποτέλεσμα, και ο κωδικός αποθηκεύεται προσωρινά μόνο στη συσκευή σας για έως 24 ώρες.

**Έλεγχοι ενημερώσεων της εφαρμογής.** Μόλις επιλεγεί ιστότοπος, η εφαρμογή υπολογιστή κατεβάζει περιοδικά ένα υπογεγραμμένο μανιφέστο ενημερώσεων και, όταν υπάρχει νεότερη έκδοση, το αντίστοιχο πακέτο ενημέρωσης ή πρόγραμμα εγκατάστασης. Ό,τι κατεβαίνει επαληθεύεται πριν από τη χρήση με το δημόσιο κλειδί που είναι ενσωματωμένο στην εφαρμογή και με τα hash του μανιφέστου. Τα αιτήματα αυτά μόνο ανακτούν αρχεία· δεν αποστέλλονται δεδομένα εγγράφων, έργων ή λογαριασμού, και ο διακομιστής βλέπει τη διεύθυνση IP σας και την ώρα του αιτήματος. Διακομιστές που χρησιμοποιούνται: η πηγή ενημερώσεών μας www.aiworkdeck.com (διαδρομή /update/desktop/) και οι λήψεις GitHub Release στο github.com (το GitHub ανακατευθύνει στον δικό του διακομιστή αποθήκευσης αρχείων για να διαθέσει το αρχείο). Ο ιστότοπος Κίνας δοκιμάζει πρώτα την πηγή ενημερώσεών μας και μετά το GitHub· ο διεθνής ιστότοπος δοκιμάζει πρώτα το GitHub και, **αν το GitHub δεν είναι προσβάσιμο (για παράδειγμα σε δίκτυο της ηπειρωτικής Κίνας), στρέφεται στην πηγή ενημερώσεών μας**, η οποία διαθέτει τα ίδια υπογεγραμμένα αρχεία. Οι καθαρές εκδόσεις (clean builds) χρησιμοποιούν μόνο την πηγή ενημερώσεων που έχει καταχωριστεί στο πρόγραμμα εγκατάστασης, και οι απομονωμένες παρουσίες (για παράδειγμα με ορισμένο το AWD_HOME) δεν ελέγχουν για ενημερώσεις.

**Εισερχόμενα μόνιμων οδηγιών στο κινητό (ζωντανή αναμετάδοση μόνο στη μνήμη, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε εγγραφές μόνιμων οδηγιών ή ενεργείτε επάνω τους από το κινητό, τα αιτήματα περνούν μέσω της μνήμης από το υπάρχον cloud backend του πρόσθετου (addin.aiworkdeck.com / addin.workdeck.ai) προς την επιτραπέζια εφαρμογή σας που είναι σε σύνδεση, η οποία επιστρέφει τη σύνοψη της αναφοράς και εφαρμόζει τοπικά την απόφασή σας· τίποτα δεν αποθηκεύεται στη βάση δεδομένων του cloud, σε δίσκο ή σε αρχεία καταγραφής.

**Συνομιλία με βοηθούς και προβολή μόνιμων οδηγιών από το κινητό (ζωντανή αναμετάδοση, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε στο τηλέφωνό σας τους βοηθούς σας και την κατάσταση των μόνιμων οδηγιών ή συνομιλείτε με έναν βοηθό, όσα λέτε, οι απαντήσεις του βοηθού, καθώς και τα ονόματα, το περιεχόμενο, τα ονόματα των υποθέσεων, η πρόοδος και το κόστος των βοηθών και των μόνιμων οδηγιών, όπως και το όνομα του αρχείου που επεξεργάζεται, αναμεταδίδονται ζωντανά μέσω του cloud μας μεταξύ του τηλεφώνου σας και του υπολογιστή σας που βρίσκεται αυτή τη στιγμή σε σύνδεση. Η συνομιλία επεξεργάζεται από τον υπολογιστή σας και αποθηκεύεται σε αυτόν· το cloud την αναμεταδίδει μόνο στη μνήμη και δεν την εγγράφει σε βάση δεδομένων, δεν την αποθηκεύει σε δίσκο και δεν καταγράφει το περιεχόμενό της. Όταν ο υπολογιστής σας είναι εκτός σύνδεσης, το τηλέφωνό σας δείχνει μόνο ότι είναι εκτός σύνδεσης.

Το προφίλ και οι μνήμες ενός βοηθού αποθηκεύονται μόνο στον υπολογιστή σας. Όταν συνομιλείτε με αυτόν τον βοηθό ή όταν εκτελεί μια μόνιμη οδηγία, αποστέλλονται ως πλαίσιο στο μοντέλο AI που έχετε επιλέξει.

Ενδέχεται επίσης να αποκαλύπτουμε δεδομένα όταν το απαιτεί ο νόμος: για συμμόρφωση με δεσμευτική απόφαση δικαστηρίου ή αρχής με δικαιοδοσία επί ημών, όταν είναι απαραίτητο για την προστασία ζωτικών συμφερόντων οποιουδήποτε προσώπου, ή όταν έχετε κοινοποιήσει сами сами τις πληροφορίες δημόσια. Όταν μας επιτρέπεται νομικά να σας ενημερώσουμε για τέτοιο αίτημα, θα το πράξουμε. Σε περίπτωση συγχώνευσης, διαίρεσης ή μεταβίβασης περιουσιακών στοιχείων, θα μεταβιβάζαμε τα προσωπικά δεδομένα μαζί με την επιχείρηση, ενημερώνοντας εκ των προτέρων για το όνομα και τα στοιχεία επικοινωνίας του παραλήπτη· ο παραλήπτης πρέπει να συνεχίσει να τηρεί την παρούσα πολιτική.

## 7. Διεθνείς μεταφορές δεδομένων {#cross-border}

Ο φορέας λειτουργίας και υπεύθυνος επεξεργασίας βρίσκεται στην ηπειρωτική Κίνα· η διεθνής υπηρεσία φιλοξενείται στη Σιγκαπούρη και χρησιμοποιεί παρόχους άλλων χωρών. Αν βρίσκεστε στον ΕΟΧ, στο Ηνωμένο Βασίλειο ή σε άλλη χώρα με κανόνες διαβίβασης, τα δεδομένα σας διαβιβάζονται εκτός αυτής στις ακόλουθες περιπτώσεις:

| Μεταφορά | Προορισμός | Δικλείδα ασφαλείας upon την οποία βασιζόμαστε |
| --- | --- | --- |
| Διαχείριση του λογαριασμού, του πορτοφολιού και του ίδιου του ιστότοπου | Ηπειρωτική Κίνα (υπεύθυνος)· Σιγκαπούρη (φιλοξενία) | Απαραίτητο για την εκτέλεση της σύμβασής σας μαζί μας (Άρθρο 49(1)(β) GDPR)· συμβατικές δεσμεύσεις με τον πάροχο φιλοξενίας |
| Περιεχόμενο που στέλνετε μέσω του καναλιού AI της πλατφόρμας, του πρόσθετου Office/WPS ή του AI-assisted Skill drafting | Ηνωμένες Πολιτείες (OpenRouter, Inc.) | Τυποποιημένες Συμβατικές Ρήτρες στους όρους του παρόχου, και αναγκαιότητα για την εκτέλεση της λειτουργίας που ζητήσατε |
| Πληρωμές | Ιρλανδία και Ηνωμένες Πολιτείες (Stripe) | Τυποποιημένες Συμβατικές Ρήτρες στη συμφωνία επεξεργασίας δεδομένων της Stripe· EU-US Data Privacy Framework όπου εφαρμόζεται |
| Λήψεις του προγράμματος εγκατάστασης | United States (GitHub, Inc.) | Necessary for performance; Standard Contractual Clauses in the provider's terms |
| Αρχεία ενημέρωσης της εφαρμογής όταν το GitHub δεν είναι προσβάσιμο | Ηπειρωτική Κίνα (ο διακομιστής μας στο Πεκίνο, www.aiworkdeck.com) | Αναγκαίο για τη λειτουργία ενημέρωσης που χρησιμοποιείτε· ο διακομιστής βλέπει μόνο τη διεύθυνση IP σας και την ώρα του αιτήματος |
| Product feedback you choose to send | Mainland China (our own server) | Your explicit consent, given by sending the feedback (Art. 49(1)(a) GDPR) |

> **Feedback you send reaches a server in mainland China. We want you to know that before you press send.** The feedback inbox is a machine we operate in Beijing, shared with our China service. Chinese law gives state authorities powers to compel access to data held there that are broader than those in the EEA, the UK or Hong Kong, and no contractual safeguard we could offer would change that. We therefore treat feedback as consent-based and entirely optional: the product works exactly the same if you never send any. **Do not paste client material, case details or anything confidential into a feedback message.** If you want to report a problem without that transfer, email us instead and say so.

> **AI content can stay in your own region — or on your own machine.** The desktop application lets you configure your own model provider instead of the platform channel, including providers in your own country and models running fully locally. Once you do, AI content no longer passes through OpenRouter. Installer downloads from this site are currently served only by GitHub, which cannot be avoided. When GitHub cannot be reached, the desktop app's update files come from our Beijing server www.aiworkdeck.com, which sees only your IP address and the time of the request.

Where a transfer rests on your consent, you can withdraw it at any time — stop sending feedback, or switch the AI channel — and we stop the corresponding transfer. Withdrawal does not affect the lawfulness of what happened before it. You can ask us for a copy of the relevant transfer safeguards by email.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Category | Retention |
| --- | --- |
| Account information | While the account exists; deleted or anonymised within 30 days of you closing it |
| Session tokens | 30 days, then expire automatically |
| Account key hashes | Deleted on revocation or account closure |
| Orders, ledger, tax and invoicing records | Τουλάχιστον 7 έτη από το τέλος του σχετικού οικονομικού έτους, ή περισσότερο εφόσον το απαιτεί το εφαρμοστέο δίκαιο. Το κλείσιμο του λογαριασμού δεν συντομεύει αυτή την περίοδο· τα αρχεία διατηρούνται με περιορισμένη πρόσβαση μόνο για λογιστικούς σκοπούς. |
| Plaza submissions | Deleted within 90 days of removal; copies already distributed are unaffected |
| Product feedback | 24 months, or until the reported issue is closed and any reply to you is sent, whichever is later; deleted on request at any time |
| Anonymous telemetry | 24 months, then deleted on a rolling basis |
| Server logs | 90 days |
| Συγχρονισμός αποθετηρίου γνώσης ομάδας/γραφείου (Team Vault) | Διατηρείται όσο υφίσταται η ομάδα ή το γραφείο· τα διαγραμμένα αρχεία και οι προηγούμενες εκδόσεις διατηρούνται ως ιστορικό ώστε να μπορούν να επαναφερθούν· το περιεχόμενο που έγραψε ένα μέλος παραμένει στο αποθετήριο της ομάδας μετά την αποχώρησή του. Επικοινωνήστε μαζί μας για να διαγράψετε ολόκληρο το αποθετήριο μιας ομάδας ή ενός γραφείου. Το περιεχόμενο του αποθετηρίου αποστέλλεται σε μοντέλα ΤΝ μόνο όταν ένα μέλος χρησιμοποιεί μια λειτουργία ΤΝ που το διαβάζει (για παράδειγμα τη μνήμη ομάδας στη συνομιλία ΤΝ)· δεν το χρησιμοποιούμε για εκπαίδευση μοντέλων |
| Πίνακας φόρτου εργασίας ομάδας (προαιρετικός) | Δεν γίνεται δεκτό τίποτα μέχρι διαχειριστής του γραφείου (για ομάδα εκτός γραφείου: διαχειριστής της ομάδας) να ενεργοποιήσει τον πίνακα· μετά την ενεργοποίηση οι εφαρμογές υπολογιστή μπορούν να στείλουν έως τις τελευταίες 30 ημέρες. Η απενεργοποίηση κρύβει τα δεδομένα αλλά τα διατηρεί. Διατηρούνται όσο υπάρχει η ομάδα· ομάδα που μεταφέρεται σε άλλο γραφείο παίρνει μαζί το ιστορικό της, το οποίο μπορούν να δουν οι διαχειριστές της κεντρικής ομάδας εκείνου του γραφείου. Όταν ένα μέλος διαγράφει τον λογαριασμό του, τα δεδομένα του ανωνυμοποιούνται αμέσως και η ομάδα διατηρεί μόνο ανώνυμα σύνολα· μπορείτε επίσης να μας ζητήσετε τη διαγραφή τους |

> **On deletion.** You can close your account yourself from your account page. Within 30 days we delete your profile, credentials, account key hashes and session data, and we anonymise everything else that is not covered by the retention rule above. What survives is the financial record: order and ledger rows, stripped down to the transaction identifier, amount, tax data and dates needed to satisfy tax and company law. That subset is not something we are allowed to delete on request, and no provider in this position can honestly promise otherwise.

**Ιστορικό έργων στο αντίγραφο ασφαλείας cloud.** Η απενεργοποίηση του ιστορικού εκδόσεων ενός έργου (με διαγραφή του ιστορικού του) ή η διαγραφή του έργου διαγράφει επίσης τα αντίγραφα ιστορικού του έργου από το αντίγραφο ασφαλείας cloud (εκτός σύνδεσης, στην επόμενη σύνδεση)· τα αντίγραφα στα κρυπτογραφημένα αντίγραφα ασφαλείας των διακομιστών μας λήγουν εντός 28 ημερών.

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
