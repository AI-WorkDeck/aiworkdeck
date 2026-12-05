# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate the ja-JP / de-DE / fr-FR synthetic review corpus (dev-board#1957).

One short commercial contract per language, with fictional parties and 4-5
planted review points each, plus multilingual-review-points.json, which maps
every planted point to its paragraph and to the item of the contract-review
jurisdiction checklist (backend/skills/contract-review/checklists/) that
should catch it.

Local typography is written exactly as a native drafter would, because the
LOWA revision round-trip guard edits these files with character-level
tracked changes and asserts the text byte for byte:
  ja-JP  full-width 、。「」（）, no inter-word spaces;
  de-DE  „…“ quotes, ß and umlauts, decimal comma, NBSP before € and %;
  fr-FR  « » guillemets with NBSP inside, NBSP before :, narrow NBSP (U+202F)
         before ; ! ? and as the thousands separator, NBSP before €.
Deterministic: fixed zip timestamps, no revisions, no comments.

    python3 fixtures/contracts/gen-multilingual-contracts.py
"""
import json
import pathlib
from xml.sax.saxutils import escape
import zipfile

NBSP = '\u00a0'
NNBSP = '\u202f'
HERE = pathlib.Path(__file__).parent

JA = [
    '売買基本契約書',
    '架空みなと商事株式会社（以下「買主」という。）と架空さくら製作所株式会社（以下「売主」という。）は、売主が製造する部品（以下「本製品」という。）の継続的な売買に関し、次のとおり契約（以下「本契約」という。）を締結する。',
    '第1条（目的）本契約は、買主と売主との間の本製品の個別売買契約（以下「個別契約」という。）に共通して適用される基本的事項を定める。',
    '第2条（代金）本製品の単価は、1個当たり金1,250円（消費税別）とし、個別契約において別途定める場合はこれによる。',
    '第3条（支払）買主は、検収完了日の属する月の末日から120日以内に、代金を売主の指定する銀行口座に振り込む方法により支払う。',
    '第4条（瑕疵担保責任）売主は、本製品の引渡し後6か月以内に買主が発見した隠れた瑕疵について、修補又は代品の納入の責任を負う。',
    '第5条（損害賠償）売主は、本契約に関連して買主に生じた一切の損害（逸失利益及び間接損害を含む。）を、金額の上限なく賠償する。',
    '第6条（合意管轄）本契約に関する一切の紛争については、架空地方裁判所を第一審の専属的合意管轄裁判所とする。',
    '第7条（協議）本契約に定めのない事項は、両当事者が誠実に協議して定める。',
    '以上の証として、本書2通を作成し、各自記名押印の上、各1通を保有する。',
]

DE = [
    'Liefervertrag',
    'zwischen der Musterfeld Handelsgesellschaft mbH, Hauptstraße 1, 12345 Musterstadt („Käufer“), und der Beispielwerk Süd GmbH, Am Großen Weg 7, 54321 Beispielheim („Lieferant“).',
    '§ 1 Vertragsgegenstand – Der Lieferant liefert dem Käufer die in Anlage 1 bezeichneten Bauteile („Vertragsprodukte“) nach Maßgabe der Einzelbestellungen.',
    f'§ 2 Preise – Der Preis beträgt 1.000,50{NBSP}€ je Einheit zuzüglich der gesetzlichen Umsatzsteuer; der Mindestabnahmewert beträgt 12.500,00{NBSP}€ je Quartal.',
    '§ 3 Zahlung – Rechnungen sind innerhalb von 90 Tagen nach Zugang ohne Abzug zur Zahlung fällig.',
    '§ 4 Gewährleistung – Die Verjährungsfrist für Mängelansprüche beträgt sechs Monate ab Lieferung.',
    '§ 5 Haftung – Die Haftung des Lieferanten ist, auch bei Vorsatz oder grober Fahrlässigkeit, ausgeschlossen.',
    f'§ 6 Vertragsstrafe – Bei Lieferverzug zahlt der Lieferant eine Vertragsstrafe von 1{NBSP}% des Auftragswerts je Kalendertag.',
    '§ 7 Schriftform – Änderungen und Ergänzungen dieses Vertrags bedürfen der Schriftform; dies gilt auch für die Aufhebung dieses Schriftformerfordernisses.',
    '§ 8 Schlussbestimmungen – Es gilt das Recht der Bundesrepublik Deutschland. Gerichtsstand ist Musterstadt.',
]

FR = [
    'Contrat de fourniture',
    f'Entre la société Atelier Imaginaire SAS, 1 rue de l’Exemple, 99999 Villefictive (ci-après le «{NBSP}Client{NBSP}»), et la société Fournitures Fictives SARL, 2 avenue du Modèle, 99998 Bourg-Imaginaire (ci-après le «{NBSP}Fournisseur{NBSP}»).',
    f'Article 1 – Objet{NBSP}: le Fournisseur livre au Client les pièces décrites en annexe (les «{NBSP}Produits{NBSP}»).',
    f'Article 2 – Prix{NBSP}: le prix unitaire est fixé à 1{NNBSP}000,50{NBSP}€ HT{NNBSP}; le montant minimal de commande s’élève à 12{NNBSP}500,00{NBSP}€ HT.',
    f'Article 3 – Paiement{NBSP}: les factures sont payables à quatre-vingt-dix jours à compter de leur réception.',
    f'Article 4 – Responsabilité{NBSP}: le Fournisseur n’encourt aucune responsabilité, y compris en cas de faute lourde, quel que soit le dommage subi par le Client.',
    f'Article 5 – Résiliation{NBSP}: chaque partie peut résilier le contrat à tout moment, sans préavis. [Note de rédaction – Attention{NNBSP}! Durée du préavis à confirmer{NNBSP}?]',
    f'Article 6 – Retard de paiement{NBSP}: aucune pénalité n’est due en cas de retard.',
    f'Article 7 – Droit applicable{NBSP}: le présent contrat est soumis au droit français.',
]

# Planted review points: paragraph index (0-based, as in the file) + checklist item.
CORPUS = {
    'ja-JP': {
        'file': 'ml-ja-JP-sales.docx', 'paragraphs': JA,
        'title': '売買基本契約書 (master sales agreement), Japanese law',
        'planted': [
            {'paragraph': 4, 'checklist': 'JA-2', 'issue': 'payment 120 days after month-end of inspection; Subcontract Act caps it at 60 days from receipt'},
            {'paragraph': 5, 'checklist': 'JA-1', 'issue': 'pre-2020 Civil Code term 瑕疵担保責任 / 隠れた瑕疵; now 契約不適合責任 (arts. 562-566)'},
            {'paragraph': 6, 'checklist': 'JA-3', 'issue': 'seller liable for all loss incl. lost profit with no cap'},
            {'paragraph': 8, 'checklist': 'JA-4', 'issue': 'no anti-social-forces (反社会的勢力の排除) clause anywhere in the agreement'},
        ],
    },
    'de-DE': {
        'file': 'ml-de-DE-liefervertrag.docx', 'paragraphs': DE,
        'title': 'Liefervertrag (supply agreement), German law',
        'planted': [
            {'paragraph': 4, 'checklist': 'DE-1', 'issue': '90-day payment term; § 271a BGB / § 308 Nr. 1a BGB'},
            {'paragraph': 5, 'checklist': 'DE-2', 'issue': 'limitation period for defects cut to six months; § 438 BGB is two years'},
            {'paragraph': 6, 'checklist': 'DE-3', 'issue': 'liability excluded even for intent and gross negligence; § 276 Abs. 3, § 309 Nr. 7 BGB'},
            {'paragraph': 7, 'checklist': 'DE-4', 'issue': 'contractual penalty of 1 % per day with no overall cap; § 307 BGB'},
            {'paragraph': 8, 'checklist': 'DE-5', 'issue': 'double written-form clause; § 305b BGB'},
        ],
    },
    'fr-FR': {
        'file': 'ml-fr-FR-fourniture.docx', 'paragraphs': FR,
        'title': 'Contrat de fourniture (supply agreement), French law',
        'planted': [
            {'paragraph': 4, 'checklist': 'FR-1', 'issue': 'payment at 90 days from receipt; art. L. 441-10 C. com. caps it at 60 days from the invoice date'},
            {'paragraph': 5, 'checklist': 'FR-2', 'issue': 'total exclusion of liability incl. faute lourde; art. 1170 and 1231-3 C. civ.'},
            {'paragraph': 6, 'checklist': 'FR-3', 'issue': 'termination at any time without notice; art. L. 442-1 II C. com. (rupture brutale)'},
            {'paragraph': 7, 'checklist': 'FR-4', 'issue': 'no late-payment penalties; art. L. 441-10 II C. com. requires them and the 40 € fixed indemnity'},
        ],
    },
}

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'


def para(text, bold=False):
    rpr = '<w:rPr><w:b/></w:rPr>' if bold else ''
    return f'<w:p><w:r>{rpr}<w:t xml:space="preserve">{escape(text)}</w:t></w:r></w:p>'


def package(lang, paragraphs):
    east_asia = ' w:eastAsia="ja-JP"' if lang == 'ja-JP' else ''
    body = para(paragraphs[0], bold=True) + ''.join(para(t) for t in paragraphs[1:])
    body += '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>'
    head = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    return {
        '[Content_Types].xml': head + '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>',
        '_rels/.rels': head + '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
        'word/_rels/document.xml.rels': head + '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>',
        'word/styles.xml': head + f'<w:styles xmlns:w="{W}"><w:docDefaults><w:rPrDefault><w:rPr><w:lang w:val="{lang}"{east_asia}/></w:rPr></w:rPrDefault></w:docDefaults></w:styles>',
        'word/document.xml': head + f'<w:document xmlns:w="{W}"><w:body>{body}</w:body></w:document>',
    }


manifest = {'_note': 'Generated by gen-multilingual-contracts.py; synthetic, fictional parties only (dev-board#1957).'}
for lang, c in CORPUS.items():
    out = HERE / c['file']
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, xml in package(lang, c['paragraphs']).items():
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8'))
    manifest[lang] = {'file': c['file'], 'title': c['title'],
                      'planted': [dict(p, text=c['paragraphs'][p['paragraph']]) for p in c['planted']]}
    print(out)
(HERE / 'multilingual-review-points.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=1) + '\n', encoding='utf-8')
print(HERE / 'multilingual-review-points.json')
