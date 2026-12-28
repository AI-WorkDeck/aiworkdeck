---
eyebrow: Privacy and data
effective: Ισχύει από 22 Δεκεμβρίου 2026 · Αναθεώρηση εταιρικών στοιχείων: 2026-11-16
contents: Contents
---

# Πολιτική απορρήτου AI WorkDeck για κινητά

Η ενημέρωση εξηγεί πώς ο φορέας BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED επεξεργάζεται προσωπικά δεδομένα στο AI WorkDeck για iOS, Android, HarmonyOS και στο μίνι πρόγραμμα WeChat: λογαριασμούς, λήψεις, αρχεία έργων, μεταφορές cloud και προαιρετική AI. Τα αρχεία μεταφέρονται στο επιλεγμένο έργο· η τοπική αποθήκευση υπολογιστή δεν σημαίνει ότι αρχεία κινητού δεν μεταφορτώνονται.

## What to know first {highlights}

- Photos, videos and recordings are saved in the app. When you file them to a selected project, they are uploaded over an encrypted connection to that region’s relay service for delivery to your desktop. Quick captures without a project stay locally until you file them.
- Location permission is optional. Capture coordinates are kept in the phone’s local capture record; the current Android capture flow does not upload that location record with the media. There is no continuous background location tracking.
- Relay copies are removed after the desktop acknowledges receipt. Uncollected items have a 30-day relay retention period. Persistent file backup, which you enable separately, has a different retention rule.
- You can request account deletion in Settings or through the linked web resource without reinstalling the app. Account deletion does not remotely erase files you keep on your phone or computer.

## 1. Operator and service region {#operator}

Οι παρακάτω λεπτομέρειες αδειών συσκευής και τοπικών αρχείων αφορούν το Android. iOS και HarmonyOS μπορούν επίσης να αποθηκεύουν τοπικά επιτρεπόμενες συντεταγμένες λήψης· οι φόρμες δεν στέλνουν χωριστά συντεταγμένες ή δηλωτικά, αλλά τα πρωτότυπα μέσα μπορεί να διατηρούν μεταδεδομένα θέσης. Το μίνι πρόγραμμα WeChat δεν καλεί API τοποθεσίας. Το αντίγραφο στο άλμπουμ συστήματος είναι προεπιλεγμένα ενεργό στο iOS και ανενεργό σε HarmonyOS και WeChat, ανάλογα με τις ρυθμίσεις. Η εγγραφή παρασκηνίου iOS χρησιμοποιεί ήχο συστήματος και ζωντανές δραστηριότητες, όχι μόνιμες ειδοποιήσεις Android. Τα προσωπικά ημερολόγια και οι υπενθυμίσεις αυτών των εφαρμογών δεν διαβάζουν ούτε γράφουν το ημερολόγιο συστήματος.

Υπεύθυνος επεξεργασίας: BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED (北京公富信息技术有限公司), συσταθείσα στο Πεκίνο, Κίνα. Ενιαίος κωδικός κοινωνικής πίστωσης: 911101053483482356. Καταχωρισμένη διεύθυνση: Unit 15 within Room 1501, Floor 15, Unit 1, Building 1, No. 1 East Third Ring Middle Road, Chaoyang District, Beijing, China. Επικοινωνία: [[support.email]].

Το [[web.host]] λειτουργεί από την BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED. Το www.workdeck.ai είναι ο διεθνής ιστότοπος, τον οποίο λειτουργεί η Zhen Shan Mei Grace Legacy US Limited υπό τους δικούς της όρους. Οι βάσεις δεδομένων, οι λογαριασμοί, οι κωδικοί πρόσβασης, τα υπόλοιπα, τα αγορασμένα δικαιώματα και τα κλειδιά λογαριασμού των δύο υπηρεσιών είναι χωριστά και δεν μεταβιβάζονται. Για να χρησιμοποιήσετε τον άλλο ιστότοπο, εγγραφείτε σε αυτόν και συμβουλευτείτε τους όρους και την πολιτική απορρήτου του.

## 2. Data and purposes {#data}

| Feature | Data and processing | Purpose |
| --- | --- | --- |
| Account and sign-in | Email or, where offered, phone number; password or verification code; account identifiers, session credentials and necessary profile data. Registration and password reset use the selected region’s website. | Authenticate you, maintain your session, recover your account and associate your projects. |
| Photo, video and audio capture | The photos, videos and recordings you choose to capture, with file name, media type, capture time, project and device identifiers. Files are stored in the app and uploaded to the relay when filed to a selected project. | Deliver field material to your chosen project and show transfer status. |
| Τοπικά αρχεία λήψης Android | SHA-256 file fingerprint, capture time, device model and OS version, and permitted location coordinates and accuracy, stored locally on the phone. | Show capture provenance and file integrity. The current Android upload flow does not send this local location record. |
| Projects and files | Project names and identifiers, file names, directory information, sizes, transfer requests and file contents you request; files covered by enabled cloud backup can be accessed from the cloud. | List your projects, request files from your computer and preview or download authorised files. |
| Device and service operation | An app-generated random device identifier, request time, IP address, request path and status. The identifier is not an IMEI or advertising ID. | Distinguish devices, prevent duplicate transfers, secure the service and diagnose faults. |
| Usage and support | Storage or transfer usage, account balance and necessary billing records; feedback and contact details you choose to provide. | Show usage, account for services used and handle support or deletion requests. |

Authentication and transfers are needed to provide the service you request. Optional processing such as location depends on your choice and device permission. Declining location does not prevent capture or transfer. A feature may be unavailable if you decline data necessary for it. Only capture and upload material you are authorised to handle.

## 3. Άδειες Android και δραστηριότητα παρασκηνίου {#permissions}

- Camera: photos and videos you initiate. Microphone: recordings and video sound you initiate.
- Location: a permitted precise or approximate location at capture time for your local record. You can revoke permission in system settings.
- Notifications and foreground services: transfer progress and continuation of a recording you started when you switch apps or lock the screen. Recording has a persistent notification and a stop action.
- Photo library: saving captures to Photos is on by default and can be turned off in Settings. When enabled, capture creates a library copy; exporting also creates a copy. The app does not scan your existing photo library.
- The app does not read contacts, SMS, call logs, system calendars or IMEI and contains no advertising or third-party behavioural analytics SDK.

## 4. Recipients and international transfers {#recipients}

Files and account requests use HTTPS to reach the region you select. Οι διακομιστές και η αποθήκευση αντικειμένων της κινεζικής υπηρεσίας βρίσκονται στην ηπειρωτική Κίνα. Alibaba Cloud provides hosting and file storage. Where used, SMS and email providers deliver verification or account messages you request, processing only the data needed for those services.

Delivery is to a desktop associated with your account or authorised project. We do not publish your captures, sell personal data or use these mobile captures for advertising or model training. Capture and project-file access do not themselves send content to AI model providers.

If you select a service region outside your location, your account requests and uploaded files are transferred there. The two regions are separate data stores. Applicable transfer requirements and any required separate consent still apply. Legally required disclosures, dispute handling and business transfers are limited to necessary information.

**Εισερχόμενα μόνιμων οδηγιών στο κινητό (ζωντανή αναμετάδοση μόνο στη μνήμη, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε εγγραφές μόνιμων οδηγιών ή ενεργείτε επάνω τους από το κινητό, τα αιτήματα περνούν μέσω της μνήμης από το υπάρχον cloud backend του πρόσθετου (addin.aiworkdeck.com / addin.workdeck.ai) προς την επιτραπέζια εφαρμογή σας που είναι σε σύνδεση, η οποία επιστρέφει τη σύνοψη της αναφοράς και εφαρμόζει τοπικά την απόφασή σας· τίποτα δεν αποθηκεύεται στη βάση δεδομένων του cloud, σε δίσκο ή σε αρχεία καταγραφής.

**Συνομιλία με βοηθούς και προβολή μόνιμων οδηγιών από το κινητό (ζωντανή αναμετάδοση, χωρίς αποθήκευση στο cloud).** Όταν προβάλλετε στο τηλέφωνό σας τους βοηθούς σας και την κατάσταση των μόνιμων οδηγιών ή συνομιλείτε με έναν βοηθό, όσα λέτε, οι απαντήσεις του βοηθού, καθώς και τα ονόματα, το περιεχόμενο, τα ονόματα των υποθέσεων, η πρόοδος και το κόστος των βοηθών και των μόνιμων οδηγιών, όπως και το όνομα του αρχείου που επεξεργάζεται, αναμεταδίδονται ζωντανά μέσω του cloud μας μεταξύ του τηλεφώνου σας και του υπολογιστή σας που βρίσκεται αυτή τη στιγμή σε σύνδεση. Η συνομιλία επεξεργάζεται από τον υπολογιστή σας και αποθηκεύεται σε αυτόν· το cloud την αναμεταδίδει μόνο στη μνήμη και δεν την εγγράφει σε βάση δεδομένων, δεν την αποθηκεύει σε δίσκο και δεν καταγράφει το περιεχόμενό της. Όταν ο υπολογιστής σας είναι εκτός σύνδεσης, το τηλέφωνό σας δείχνει μόνο ότι είναι εκτός σύνδεσης.

Το προφίλ και οι μνήμες ενός βοηθού αποθηκεύονται μόνο στον υπολογιστή σας. Όταν συνομιλείτε με αυτόν τον βοηθό ή όταν εκτελεί μια μόνιμη οδηγία, αποστέλλονται ως πλαίσιο στο μοντέλο AI που έχετε επιλέξει.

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

Οι συνδέσεις χρησιμοποιούν Keychain στο iOS, AssetStoreKit στο HarmonyOS και τοπική αποθήκευση WeChat στο μίνι πρόγραμμα. Οι διαφορετικοί μηχανισμοί δεν αποτελούν όλοι κρυπτογραφημένη αποθήκευση συστήματος.

Η δικτυακή κίνηση χρησιμοποιεί HTTPS και η πρόσβαση στην παραγωγή περιορίζεται στο απαραίτητο προσωπικό. Κανένα σύστημα δεν είναι απολύτως ασφαλές· διαχειριζόμαστε και γνωστοποιούμε περιστατικά προσωπικών δεδομένων σύμφωνα με το ισχύον δίκαιο.

The app is intended for adult professionals and is not offered to people under 18. Contact us if a child’s information was provided in error. We explain material policy changes and obtain new consent where required.

## 8. Προαιρετικές λειτουργίες AI και αναφορές περιεχομένου {#assistant}

Μόνο αφού ενεργοποιήσετε την οργάνωση υλικού ή την αυτόματη ονομασία, μικρογραφίες, επιλεγμένα καρέ βίντεο, έως τα πρώτα 30 δευτερόλεπτα ήχου και απαραίτητο κείμενο διαβιβάζονται μέσω της ρυθμισμένης διαδρομής Alibaba Cloud Bailian στα κατάλληλα μοντέλα. Δημιουργούν ονόματα, ετικέτες και πεδία αρχειοθέτησης· η απομαγνητοφώνηση μπορεί να χρησιμοποιηθεί σε περαιτέρω οργάνωση. Τα αποτελέσματα αποθηκεύονται με την αρχειοθέτηση. Χωρίς ενεργοποίηση ισχύει η παραπάνω συνήθης διαδικασία.

Ο βοηθός απαιτεί ενεργή συνδρομή, άδεια δημιουργίας αντιγράφων στο cloud και ξεχωριστή συγκατάθεση. Ερωτήσεις, απαραίτητο ιστορικό, περιλήψεις εγκεκριμένων έργων και αναγκαία πρωτότυπα κείμενα διαβιβάζονται μέσω του cloud μας στο Alibaba Cloud Bailian και στον πάροχο συμπερασμού. Αναγκαία ερωτήματα αναζήτησης μπορεί να σταλούν στο Qichacha ή το PKULaw.

Περιλήψεις, ερωτήσεις, απαντήσεις και παραπομπές αποθηκεύονται στον λογαριασμό cloud σας. Η απενεργοποίηση διαγράφει τις περιλήψεις και συνομιλίες του βοηθού, όχι τα αρχικά αρχεία. Μια νέα συνομιλία δεν διαγράφει παλιές εγγραφές. Μπορείτε επίσης να ζητήσετε διαγραφή μέσω του σχετικού καναλιού αυτής της σελίδας.

Οι αναφορές περιλαμβάνουν το κείμενο που επιλέγετε να στείλετε και αναγκαία στοιχεία λογαριασμού, πλατφόρμας, συνομιλίας και διαχείρισης. Υποστηρίζουν τη διερεύνηση και, αν είναι ενεργή η αυτόματη ταξινόμηση, μπορεί να υποβάλλονται σε επεξεργασία από ρυθμισμένες υπηρεσίες AI. Δεν επισυνάπτονται αυτόματα πλήρεις συνομιλίες, αρχεία έργων ή αρχεία καταγραφής εκτέλεσης.
