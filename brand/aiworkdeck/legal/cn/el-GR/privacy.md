---
eyebrow: Legal
effective: Effective 2026-12-22 · Αναθεώρηση εταιρικών στοιχείων: 2026-11-16
contents: Contents
---

# Privacy Policy

This policy explains how  BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司) collects, uses, stores and discloses personal information when you use the AI WorkDeck website and desktop application, and what rights you have. We suggest reading it in full; if you only want the gist, the summary below covers it.

## The short version {highlights}

- **The Office/WPS add-in uses cloud processing.** The current document, necessary conversation history and references you select reach our hosted backend, then Alibaba Cloud Model Studio and the inference provider serving your selected model. Raw document bodies use transient memory; user messages, AI replies and reasoning remain until you delete the conversation. See clauses 6 and 8.
- Τα έγγραφα, έργα και ιστορικό εργασίας της εφαρμογής υπολογιστή παραμένουν στη συσκευή σας. Όταν καλείτε την AI της πλατφόρμας, τα απαραίτητα κείμενα, αποσπάσματα αρχείων, εικόνες και πλαίσιο περνούν από την κινεζική πύλη στο Model Studio. Τοπική αποθήκευση δεν σημαίνει παράκαμψη των διακομιστών μας.
- **Six platform-sourced services do pass through our servers** (text recognition, web search, company registry data, securities and financial data, statute and case law search, meeting transcription): we buy from the vendor on your behalf so you need no key of your own, and the content each call requires is relayed through us to that vendor. **All six vendors are inside mainland China, so this tier involves no cross-border transfer.** Only meeting audio is held briefly on our side, and it is deleted once transcription finishes. Any of them can be switched to your own key or turned off. See clauses 2, 6, 7 and 8.
- **The site sets exactly one cookie** (`awd_session`, to keep you signed in). There is no third-party analytics, advertising or tracking code, and web fonts are self-hosted, so no request goes to a third party.
- **Desktop telemetry is anonymous**: a random install identifier, the app version and whitelisted event names. No IP address is stored, nothing is linked to your account, no document content is included, and it can be switched off.
- Η πρόσβαση μέσω Πεκίνου δεν σημαίνει ότι κάθε συμπερασμός γίνεται στην ηπειρωτική Κίνα. Ο τόπος επεξεργασίας ακολουθεί την ανάπτυξη του επιλεγμένου μοντέλου· μοντέλα China Elastic Zone μπορεί να επεξεργάζονται δεδομένα εκτός ηπειρωτικής Κίνας. Η πρόσβαση στον ιστότοπο από το εξωτερικό συνεχίζει μέσω κόμβου προσωρινής αποθήκευσης στη Σιγκαπούρη.
- **To exercise your rights** (access, correction, deletion, account closure, withdrawal of consent), write to . We respond within fifteen working days.

## 1. Who we are {#controller}

Υπεύθυνος επεξεργασίας: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), συσταθείσα στο Πεκίνο, Κίνα. Ενιαίος κωδικός κοινωνικής πίστωσης: 911101053483482356. Καταχωρισμένη διεύθυνση: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Επικοινωνία: [[support.email]].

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
| AI credit | Περιορισμένα διαπιστευτήρια κλήσης, εξουσιοδότηση λογαριασμού, μοντέλα, χρήση και εγγραφές εκκαθάρισης | Provision and meter your AI credit | Necessary to perform the contract |
| Plaza submissions | The Skill or plugin you submit and your author identity | Review, publication, distribution, settlement | Necessary to perform the contract |
| Desktop telemetry | Random install identifier (UUID), app version, whitelisted event names, a conversation sequence key, a small set of non-sensitive attributes | Measure activity and feature use, diagnose crashes | Your consent (can be switched off) |
| Platform-sourced external services | The content each call requires (the image to recognize, a search query, a company name, a ticker, a search term, meeting audio), plus one ledger entry containing no content (service, quantity, amount, timestamp) | Call the vendor on your behalf and meter the usage | Necessary to perform the contract (your call is the request) |
| Server logs | Timestamp, request path, status code, IP address | Security, troubleshooting, attack mitigation | Reasonably necessary security maintenance + legal obligation |
| Συγχρονισμός αποθετηρίου γνώσης ομάδας/γραφείου (Team Vault) | Σημειώσεις Markdown, συνημμένα και ονόματα αρχείων/φακέλων που τα μέλη τοποθετούν στο αποθετήριο της ομάδας ή του γραφείου· αναγνωριστικό λογαριασμού του συντάκτη και χρόνος κάθε έκδοσης· κλειδώματα φακέλων | Συγχρονισμός του αποθετηρίου μεταξύ των μελών, διατήρηση ιστορικού εκδόσεων και δυνατότητα επαναφοράς, εφαρμογή κλειδωμάτων φακέλων | Necessary to enter into and perform the contract |
| Πίνακας φόρτου εργασίας ομάδας (προαιρετικός) | Ανά μέλος και ημέρα: ενεργά λεπτά, εκκινήσεις εφαρμογής, γύροι ΤΝ, κλήσεις εργαλείων ΤΝ, αριθμός επεξεργασιών από ΤΝ και χειροκίνητων, έργα που δημιουργήθηκαν, μη ανατεθειμένες εργασίες· ανά έργο: λεπτά, γύροι ΤΝ και επεξεργασίες, με το όνομα του έργου μόνο όταν η ομάδα κοινοποιεί ονόματα έργων (αλλιώς ανώνυμος κωδικός) | Εμφάνιση πίνακα φόρτου εργασίας στους υπευθύνους ομάδας και γραφείου | Necessary to enter into and perform the contract |

> **About telemetry:** the IP address of a telemetry request is used in memory for rate limiting only and is **never written to the database**. Nothing records a link between the random install identifier and your account, so we cannot trace telemetry back to a person.

## 3. What we do not collect {#not-collect}

The document and AI-conversation statements below concern local desktop use. The Office/WPS add-in processes documents and conversations through our hosted backend, as explained in clauses 6 and 8. Otherwise, we do not actively collect the following:

- Your documents, case files or project files and their contents — the desktop application is local-first and these stay on your device. **When you hand a specific piece of content to a specific external service** (an image to text recognition, a recording to transcription): we then relay the part of it that the call requires to the vendor. Apart from meeting audio held briefly, we retain none of it (see clauses 6 and 8);
- Οι συνομιλίες υπολογιστή περνούν από την κινεζική πύλη κατά την κλήση της AI· τα αρχεία και βιβλία χρέωσης δεν αποθηκεύουν το περιεχόμενο. Η διατήρηση και διαγραφή συνομιλιών προσθέτων ακολουθούν τις ενότητες 6 και 8.
- Sensitive personal information such as phone numbers, ID numbers, facial images or fingerprints;
- Location, contacts, call logs, messages or photo libraries;
- Your browsing outside this service — we run no third-party analytics or advertising SDK.

Δεν χρησιμοποιούμε κανένα περιεχόμενό σας για εκπαίδευση μοντέλων και δεν πουλάμε προσωπικά δεδομένα.

## 4. Cookies {#cookies}

Ο ιστότοπος ορίζει ένα cookie:

| Όνομα | Σκοπός | Χαρακτηριστικά | Διάρκεια ζωής |
| --- | --- | --- | --- |
| awd_session | Σας κρατά συνδεδεμένους | HttpOnly, SameSite=Lax | 30 ημέρες |

Αυτό το cookie είναι απολύτως απαραίτητο για τη σύνδεση και δεν μπορεί να απενεργοποιηθεί όσο παραμένετε συνδεδεμένοι. Δεν χρησιμοποιούμε cookies αναλυτικών στοιχείων, διαφήμισης ή παρακολούθησης μεταξύ ιστότοπων. Οι γραμματοσειρές web ενσωματώνονται στον ιστότοπο κατά τη δημιουργία, οπότε η φόρτωση μιας σελίδας δεν κάνει καμία αίτηση γραμματοσειράς σε τρίτο.

Μπορείτε να διαγράψετε το cookie από το πρόγραμμα περιήγησής σας· το αποτέλεσμα είναι το ίδιο με την αποσύνδεση.

## 5. Πώς το χρησιμοποιούμε {#use}

- Λειτουργία της υπηρεσίας: ταυτοποίηση λογαριασμών, έλεγχος δικαιωμάτων χρήσης, εκκαθάριση χρεώσεων, παράδοση όσων αγοράσατε·
- Ασφάλεια: εντοπισμός ανώμαλων συνδέσεων και κατάχρησης, περιορισμός ρυθμού, μείωση επιθέσεων, διάγνωση βλαβών·
- Βελτίωση του προϊόντος: συγκεντρωτικά στατιστικά από ανώνυμη τηλεμετρία που δείχνουν ποια λειτουργίες χρησιμοποιούνται και πού εγκαταλείπουν οι χρήστες·
- Νομικές υποχρεώσεις: τήρηση αρχείων που απαιτούν φορολογικοί, λογιστικοί και κανόνες κυβερνοασφάλειας·
- Επικοινωνία μαζί σας: αλλαγές της υπηρεσίας, περιστατικά ασφαλείας, αλλαγές των όρων.

Δεν χρησιμοποιούμε τις πληροφορίες για τίποτα άλλο. Αν χρειαστεί ποτέ, θα ζητήσουμε ξεχωριστά τη συγκατάθεσή σας. Δεν διενεργούμε αυτοματοποιημένη λήψη αποφάσεων και δεν χρησιμοποιούμε προσωπικά δεδομένα για στοχευμένα μηνύματα ή διαφορική τιμολόγηση.

## 6. Κοινοποίηση και τρίτοι {#third-parties}

> Η τεχνητή νοημοσύνη της πλατφόρμας του κινεζικού ιστοτόπου (συνομιλία υπολογιστή, πρόσθετα Office/WPS και σύνταξη Skill με AI) περνά από τον κινεζικό διακομιστή του AI WorkDeck στο σημείο πρόσβασης Πεκίνου του Alibaba Cloud Model Studio και στον πραγματικό πάροχο μοντέλου. Το βιβλίο χρέωσης της πύλης καταγράφει λογαριασμό, μοντέλο, χρήση και κόστος, όχι το διαβιβαζόμενο περιεχόμενο. Οι υπάρχοντες κανόνες διατήρησης συνομιλιών προσθέτων και Skill δεν αλλάζουν. Το Model Studio και οι πάροχοι συμπερασμού εφαρμόζουν δικές τους πολιτικές διατήρησης, εκπαίδευσης και τόπου επεξεργασίας. Οι κανόνες της πύλης δεν εγγυώνται μηδενική διατήρηση από τρίτους. Ανάπτυξη μοντέλων: https://help.aliyun.com/zh/model-studio/beijing-access-information

Δεν κοινοποιούμε τα προσωπικά σας δεδομένα σε τρίτους εκτός από τα εξής:

| Παραλήπτης | Πληροφορίες | Σκοπός | Τοποθεσία |
| --- | --- | --- | --- |
| Tenpay Payment Technology Co., Ltd. (WeChat Pay) | Αριθμός παραγγελίας, ποσό, περιγραφή προϊόντος | Είσπραξη πληρωμών, επιστροφές χρημάτων, συμφωνία λογαριασμών | Ηπειρωτική Κίνα |
| Alibaba Cloud Model Studio και οι πραγματικοί πάροχοι μοντέλων | Τρέχον ερώτημα, απαραίτητο ιστορικό συνομιλίας, αποσπάσματα αρχείων και εικόνες | Συμπερασμός μοντέλου, μέτρηση χρήσης και εκκαθάριση | Πρόσβαση Πεκίνου· επεξεργασία σύμφωνα με την ανάπτυξη μοντέλου, ενδεχομένως εκτός ηπειρωτικής Κίνας |
| GitHub, Inc. | Δεδομένα αιτημάτων δικτύου κατά τη λήψη προγραμμάτων εγκατάστασης | Φιλοξενία προγραμμάτων εγκατάστασης και κώδικα ανοιχτού κώδικα | Ηνωμένες Πολιτείες |
| Alibaba Cloud Computing Ltd. | Τεχνικά δεδομένα επιπέδου διακομιστή και δικτύου | Φιλοξενία και επιτάχυνση δικτύου | Ηπειρωτική Κίνα + κόμβος Σιγκαπούρης |
| Alibaba Cloud (Tingwu) | Ο ήχος της συνάντησής σας και η απομαγνητοφώνησή του | Απομαγνητοφώνηση ομιλίας και διαχωρισμός ομιλητών | Ηπειρωτική Κίνα |
| Alibaba Cloud (OCR) | Η εικόνα που υποβάλλετε για αναγνώριση | Αναγνώριση κειμένου από εικόνα | Ηπειρωτική Κίνα |
| Bocha (αναζήτηση στο διαδίκτυο) | Το ερώτημα αναζήτησής σας | Επιστροφή αποτελεσμάτων αναζήτησης στο διαδίκτυο | Ηπειρωτική Κίνα |
| Qichacha | Η επωνυμία της εταιρείας ή ο ενιαίος κοινωνικός κωδικός πίστωσης που αναζητάτε | Επιστροφή δεδομένων από το μητρώο εταιρειών | Ηπειρωτική Κίνα |
| Tushare | Ο κωδικός μετοχής και τα πεδία που αναζητάτε | Επιστροφή δεδομένων κινητικών αξιών και οικονομικών δεδομένων | Ηπειρωτική Κίνα |
| PKULaw | Ο όρος αναζήτησής σας για νομοθεσία και νομολογία | Επιστροφή αποτελεσμάτων για νομοθεσία και νομολογία | Ηπειρωτική Κίνα |

> **Πώς ρέουν οι έξι υπηρεσίες προερχόμενες από την πλατφόρμα.** Οι τελευταίες έξι γραμμές είναι οι προμηθευτές πίσω από το επίπεδο "platform-sourced": αγοράζουμε από αυτούς για λογαριασμό σας, ώστε να μη χρειάζεστε δικό σας κλειδί, και το περιεχόμενο που απαιτεί κάθε κλήση διαβιβάζεται στον προμηθευτή μέσω των διακομιστών μας και χρεώνεται στο υπόλοιπό σας. **Και οι έξι βρίσκονται εντός της ηπειρωτικής Κίνας**, επομένως αυτό το επίπεδο δεν συνεπάγεται διασυνοριακή μεταφορά. Δεν καταγράφουμε, δεν αποθηκεύουμε ούτε χρησιμοποιούμε για εκπαίδευση όσα διαβιβάζουμε· η μοναδική εξαίρεση είναι ο ήχος συσκέψεων, ο οποίος διατηρείται προσωρινά στο object storage μας ώστε η υπηρεσία μεταγραφής να τον διαβάσει και διαγράφεται μόλις ολοκληρωθεί (βλ. ρήτρα 8). Οποιαδήποτε από αυτές τις υπηρεσίες μπορεί να ρυθμιστεί, στις Ρυθμίσεις → Υπηρεσίες Πλατφόρμας στην εφαρμογή desktop, ώστε να χρησιμοποιεί το δικό σας κλειδί (η εφαρμογή τότε επικοινωνεί απευθείας με τον προμηθευτή, παρακάμπτοντάς μας) ή να απενεργοποιηθεί πλήρως.

> Η τεχνητή νοημοσύνη της πλατφόρμας του κινεζικού ιστοτόπου (συνομιλία υπολογιστή, πρόσθετα Office/WPS και σύνταξη Skill με AI) περνά από τον κινεζικό διακομιστή του AI WorkDeck στο σημείο πρόσβασης Πεκίνου του Alibaba Cloud Model Studio και στον πραγματικό πάροχο μοντέλου. Το βιβλίο χρέωσης της πύλης καταγράφει λογαριασμό, μοντέλο, χρήση και κόστος, όχι το διαβιβαζόμενο περιεχόμενο. Οι υπάρχοντες κανόνες διατήρησης συνομιλιών προσθέτων και Skill δεν αλλάζουν. Η πρόσβαση μέσω Πεκίνου δεν σημαίνει ότι κάθε συμπερασμός γίνεται στην ηπειρωτική Κίνα. Ο τόπος επεξεργασίας ακολουθεί την ανάπτυξη του επιλεγμένου μοντέλου· μοντέλα China Elastic Zone μπορεί να επεξεργάζονται δεδομένα εκτός ηπειρωτικής Κίνας. Η πρόσβαση στον ιστότοπο από το εξωτερικό συνεχίζει μέσω κόμβου προσωρινής αποθήκευσης στη Σιγκαπούρη.

**Έλεγχοι ενημερώσεων της εφαρμογής.** Μόλις επιλεγεί ιστότοπος, η εφαρμογή υπολογιστή κατεβάζει περιοδικά ένα υπογεγραμμένο μανιφέστο ενημερώσεων και, όταν υπάρχει νεότερη έκδοση, το αντίστοιχο πακέτο ενημέρωσης ή πρόγραμμα εγκατάστασης. Ό,τι κατεβαίνει επαληθεύεται πριν από τη χρήση με το δημόσιο κλειδί που είναι ενσωματωμένο στην εφαρμογή και με τα hash του μανιφέστου. Τα αιτήματα αυτά μόνο ανακτούν αρχεία· δεν αποστέλλονται δεδομένα εγγράφων, έργων ή λογαριασμού, και ο διακομιστής βλέπει τη διεύθυνση IP σας και την ώρα του αιτήματος. Διακομιστές που χρησιμοποιούνται: η πηγή ενημερώσεών μας [[web.host]] (διαδρομή /update/desktop/) και οι λήψεις GitHub Release στο github.com (το GitHub ανακατευθύνει στον δικό του διακομιστή αποθήκευσης αρχείων για να διαθέσει το αρχείο). Ο ιστότοπος Κίνας δοκιμάζει πρώτα την πηγή ενημερώσεών μας και μετά το GitHub· ο διεθνής ιστότοπος δοκιμάζει πρώτα το GitHub και, **αν το GitHub δεν είναι προσβάσιμο (για παράδειγμα σε δίκτυο της ηπειρωτικής Κίνας), στρέφεται στην πηγή ενημερώσεών μας**, η οποία διαθέτει τα ίδια υπογεγραμμένα αρχεία. Οι καθαρές εκδόσεις (clean builds) χρησιμοποιούν μόνο την πηγή ενημερώσεων που έχει καταχωριστεί στο πρόγραμμα εγκατάστασης, και οι απομονωμένες παρουσίες (για παράδειγμα με ορισμένο το AWD_HOME) δεν ελέγχουν για ενημερώσεις.

**Εισερχόμενα μόνιμων οδηγιών στο κινητό (ζωντανή αναμετάδοση μόνο στη μνήμη, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε εγγραφές μόνιμων οδηγιών ή ενεργείτε επάνω τους από το κινητό, τα αιτήματα περνούν μέσω της μνήμης από το υπάρχον cloud backend του πρόσθετου (addin.aiworkdeck.com / addin.workdeck.ai) προς την επιτραπέζια εφαρμογή σας που είναι σε σύνδεση, η οποία επιστρέφει τη σύνοψη της αναφοράς και εφαρμόζει τοπικά την απόφασή σας· τίποτα δεν αποθηκεύεται στη βάση δεδομένων του cloud, σε δίσκο ή σε αρχεία καταγραφής.

**Συνομιλία με βοηθούς και προβολή μόνιμων οδηγιών από το κινητό (ζωντανή αναμετάδοση, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε στο τηλέφωνό σας τους βοηθούς σας και την κατάσταση των μόνιμων οδηγιών ή συνομιλείτε με έναν βοηθό, όσα λέτε, οι απαντήσεις του βοηθού, καθώς και τα ονόματα, το περιεχόμενο, τα ονόματα των υποθέσεων, η πρόοδος και το κόστος των βοηθών και των μόνιμων οδηγιών, όπως και το όνομα του αρχείου που επεξεργάζεται, αναμεταδίδονται ζωντανά μέσω του cloud μας μεταξύ του τηλεφώνου σας και του υπολογιστή σας που βρίσκεται αυτή τη στιγμή σε σύνδεση. Η συνομιλία επεξεργάζεται από τον υπολογιστή σας και αποθηκεύεται σε αυτόν· το cloud την αναμεταδίδει μόνο στη μνήμη και δεν την εγγράφει σε βάση δεδομένων, δεν την αποθηκεύει σε δίσκο και δεν καταγράφει το περιεχόμενό της. Όταν ο υπολογιστής σας είναι εκτός σύνδεσης, το τηλέφωνό σας δείχνει μόνο ότι είναι εκτός σύνδεσης.

Το προφίλ και οι μνήμες ενός βοηθού αποθηκεύονται μόνο στον υπολογιστή σας. Όταν συνομιλείτε με αυτόν τον βοηθό ή όταν εκτελεί μια μόνιμη οδηγία, αποστέλλονται ως πλαίσιο στο μοντέλο AI που έχετε επιλέξει.

Ενδέχεται επίσης να αποκαλύψουμε πληροφορίες όταν το απαιτεί ο νόμος: σε συνεργασία με δικαστικές ή διοικητικές αρχές, όταν είναι απαραίτητο για την προστασία του δημόσιου συμφέροντος ή των ζωτικών συμφερόντων κάποιου, ή όταν έχετε δημοσιοποιήσει οι ίδιοι τις πληροφορίες. Σε περίπτωση συγχώνευσης, διάσπασης ή μεταβίβασης περιουσιακών στοιχείων θα μεταφέρουμε τα προσωπικά δεδομένα μαζί με την επιχείρηση, ενημερώνοντάς σας εκ των προτέρων για το όνομα και τα στοιχεία επικοινωνίας του παραλήπτη· ο παραλήπτης πρέπει να συνεχίσει να τηρεί την παρούσα πολιτική ή να ζητήσει εκ νέου τη συγκατάθεσή σας.

## 7. Μεταφορές εκτός ηπειρωτικής Κίνας {#cross-border}

Δεδομένης της αρχιτεκτονικής που περιγράφηκε παραπάνω, οι πληροφορίες σας μεταφέρονται εκτός ηπειρωτικής Κίνας στις ακόλουθες περιπτώσεις:

- Η πρόσβαση μέσω Πεκίνου δεν σημαίνει ότι κάθε συμπερασμός γίνεται στην ηπειρωτική Κίνα. Ο τόπος επεξεργασίας ακολουθεί την ανάπτυξη του επιλεγμένου μοντέλου· μοντέλα China Elastic Zone μπορεί να επεξεργάζονται δεδομένα εκτός ηπειρωτικής Κίνας. Η πρόσβαση στον ιστότοπο από το εξωτερικό συνεχίζει μέσω κόμβου προσωρινής αποθήκευσης στη Σιγκαπούρη.
- Η λήψη ενός προγράμματος εγκατάστασης desktop αποστέλλει το αίτημά σας στην GitHub, Inc. στις Ηνωμένες Πολιτείες·
- Όταν η πηγή ενημερώσεών μας δεν είναι προσβάσιμη, η εφαρμογή υπολογιστή λαμβάνει τα ίδια υπογεγραμμένα αρχεία ενημέρωσης από την GitHub, Inc. στις Ηνωμένες Πολιτείες·
- Οι επισκέπτες εκτός ηπειρωτικής Κίνας εξυπηρετούνται από κόμβο cache στη Σιγκαπούρη, ο οποίος ανακτά δεδομένα από τον διακομιστή προέλευσης στο Πεκίνο.

> **The six platform-sourced services do not leave the country.** The vendors behind text recognition, web search, company registry data, securities and financial data, statute and case law search and meeting transcription are all inside mainland China (see clause 6). Content in that tier never leaves the mainland, and no separate cross-border consent is required for it. The four cases listed above are the complete set of transfers.

> Το δικό σας κλειδί χρησιμοποιεί τη διαδρομή και τις πολιτικές του ρυθμισμένου παρόχου· τα πλήρως τοπικά μοντέλα επεξεργάζονται περιεχόμενο στη συσκευή. Συμβουλευτείτε την ανάπτυξη του μοντέλου για τους τόπους επεξεργασίας. Τα προγράμματα εγκατάστασης διανέμονται ακόμη μέσω GitHub.

As required by the Personal Information Protection Law, we tell you separately the name and contact details of each overseas recipient, the purpose and method of processing, the categories of information involved and how to exercise your rights against that recipient, and we obtain your separate consent. You may withdraw that consent at any time; we will then stop the corresponding transfer, though the related features will no longer work.

## 8. How long we keep it {#retention}

> **Add-in document and conversation retention.** Inline document bodies and raw tool arguments/results are used for the current turn and transient memory caches, not stored in the request queue or conversation history. The add-in does not automatically create durable conversation summaries. Queued input bodies expire after at most 30 minutes and may be evicted earlier or lost on restart; a new upload is then required. User messages, AI replies and reasoning remain as conversation history **until the user deletes the conversation, with no separate automatic expiry**. This includes document text pasted by the user or quoted by the AI. Conversation deletion also removes queue requests and derived summaries and clears document caches; billing usage records remain. Copies already mirrored to a desktop project follow that project's rules and are not remotely erased by deleting the cloud conversation. Earlier versions stored inline bodies in the queue and tool excerpts and summaries in conversation storage. This update removes historical inline bodies from the live request queue. It also removes raw tool excerpts and derived summaries from conversations still identifiable as Office/WPS add-in conversations through their request-source records. Historical conversations without those source records cannot be reliably classified and are not covered by this Office-specific cleanup. Operational backups and material already sent to third parties are separate; this is not a promise of retrospective erasure of every copy.

| Category | Retention |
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
| Συγχρονισμός αποθετηρίου γνώσης ομάδας/γραφείου (Team Vault) | Διατηρείται όσο υφίσταται η ομάδα ή το γραφείο· τα διαγραμμένα αρχεία και οι προηγούμενες εκδόσεις διατηρούνται ως ιστορικό ώστε να μπορούν να επαναφερθούν· το περιεχόμενο που έγραψε ένα μέλος παραμένει στο αποθετήριο της ομάδας μετά την αποχώρησή του. Επικοινωνήστε μαζί μας για να διαγράψετε ολόκληρο το αποθετήριο μιας ομάδας ή ενός γραφείου. Το περιεχόμενο του αποθετηρίου αποστέλλεται σε μοντέλα ΤΝ μόνο όταν ένα μέλος χρησιμοποιεί μια λειτουργία ΤΝ που το διαβάζει (για παράδειγμα τη μνήμη ομάδας στη συνομιλία ΤΝ)· δεν το χρησιμοποιούμε για εκπαίδευση μοντέλων |
| Πίνακας φόρτου εργασίας ομάδας (προαιρετικός) | Δεν γίνεται δεκτό τίποτα μέχρι διαχειριστής του γραφείου (για ομάδα εκτός γραφείου: διαχειριστής της ομάδας) να ενεργοποιήσει τον πίνακα· μετά την ενεργοποίηση οι εφαρμογές υπολογιστή μπορούν να στείλουν έως τις τελευταίες 30 ημέρες. Η απενεργοποίηση κρύβει τα δεδομένα αλλά τα διατηρεί. Διατηρούνται όσο υπάρχει η ομάδα· ομάδα που μεταφέρεται σε άλλο γραφείο παίρνει μαζί το ιστορικό της, το οποίο μπορούν να δουν οι διαχειριστές της κεντρικής ομάδας εκείνου του γραφείου. Όταν ένα μέλος διαγράφει τον λογαριασμό του, τα δεδομένα του ανωνυμοποιούνται αμέσως και η ομάδα διατηρεί μόνο ανώνυμα σύνολα· μπορείτε επίσης να μας ζητήσετε τη διαγραφή τους |

**Διαγραμμένα αρχεία αντιγράφου ασφαλείας.** Αφού ο υπολογιστής σας συγχρονίσει με το cloud τη διαγραφή ενός αρχείου, το αντίγραφο στο cloud διατηρείται για έως 30 ακόμη ημέρες, σε περίπτωση που χρειαστεί να ανακτηθεί. Στο διάστημα αυτό δεν εμφανίζεται στο τηλέφωνό σας και δεν υπολογίζεται στον χώρο cloud που έχετε χρησιμοποιήσει· στη συνέχεια ξεκινά η αφαίρεσή του και, αν δεν ολοκληρωθεί, επαναλαμβάνεται η προσπάθεια. Αν απενεργοποιήσετε το αντίγραφο ασφαλείας αρχείων στο cloud, διαγράψετε ολόκληρο το έργο ή διαγράψετε τον λογαριασμό σας, το διάστημα αυτό δεν ισχύει και η εκκαθάριση ξεκινά αμέσως.

**Ιστορικό έργων στο αντίγραφο ασφαλείας cloud.** Η απενεργοποίηση του ιστορικού εκδόσεων ενός έργου (με διαγραφή του ιστορικού του) ή η διαγραφή του έργου διαγράφει επίσης τα αντίγραφα ιστορικού του έργου από το αντίγραφο ασφαλείας cloud (εκτός σύνδεσης, στην επόμενη σύνδεση)· τα αντίγραφα στα κρυπτογραφημένα αντίγραφα ασφαλείας των διακομιστών μας λήγουν εντός 28 ημερών.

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
