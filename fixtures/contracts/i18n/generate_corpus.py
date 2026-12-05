# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate the JA / DE / FR contract review corpus (issue #1939).

For each language, two .docx files are produced from ONE segment source:

  <lang>-supply.docx            the clean fixture: the planted defects are in
                                the text as drafted (reject-all view of the
                                segments: deletions kept, insertions dropped)
  <lang>-supply-redlined.docx   the same document with the expected review
                                applied as tracked changes (w:ins / w:del,
                                character-level, one native reviewer author)

A segment is ('t', text) plain, ('d', text) deleted, ('i', text) inserted.
Adjacent 'd' + 'i' segments are one replacement. The redlines change only
the defective characters/words - surrounding punctuation, quotation marks
and native typography are in 't' segments and are never touched.

Synthetic parties and figures only; no real client data (fixtures/contracts
house rule). Deterministic: fixed zip timestamps.

Run:  python3 generate_corpus.py
"""
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
XML = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n'
ZIP_DATE = (2026, 12, 5, 0, 0, 0)


def esc(text):
    return (text.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;'))


def run(text):
    return f'<w:r><w:t xml:space="preserve">{esc(text)}</w:t></w:r>'


def para_xml(segments, mode, ctx):
    """segments -> one <w:p>. mode: 'clean' (reject-all view) or 'redlined'."""
    out = []
    for kind, text in segments:
        if mode == 'clean':
            if kind == 'i':
                continue
            out.append(run(text))
        else:
            if kind == 't':
                out.append(run(text))
            elif kind == 'd':
                ctx['id'] += 1
                out.append(f'<w:del w:id="{ctx["id"]}" w:author="{esc(ctx["author"])}" w:date="{ctx["date"]}">'
                           f'<w:r><w:delText xml:space="preserve">{esc(text)}</w:delText></w:r></w:del>')
            else:
                ctx['id'] += 1
                out.append(f'<w:ins w:id="{ctx["id"]}" w:author="{esc(ctx["author"])}" w:date="{ctx["date"]}">'
                           f'{run(text)}</w:ins>')
    return '<w:p>' + ''.join(out) + '</w:p>'


def build(path, title, paragraphs, mode, author, date):
    ctx = {'id': 0, 'author': author, 'date': date}
    body = [f'<w:p><w:r><w:rPr><w:b/><w:sz w:val="32"/></w:rPr>'
            f'<w:t xml:space="preserve">{esc(title)}</w:t></w:r></w:p>']
    body += [para_xml(p, mode, ctx) for p in paragraphs]
    body.append('<w:sectPr><w:pgSz w:w="11906" w:h="16838"/>'
                '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>')
    document = f'{XML}<w:document {W}><w:body>' + ''.join(body) + '</w:body></w:document>'
    content_types = (f'{XML}<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                     '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                     '<Default Extension="xml" ContentType="application/xml"/>'
                     '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
    rels = (f'{XML}<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, data in (('[Content_Types].xml', content_types), ('_rels/.rels', rels),
                           ('word/document.xml', document)):
            info = zipfile.ZipInfo(name, ZIP_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, data)
    print('wrote', path)


T = lambda s: ('t', s)
D = lambda s: ('d', s)
I = lambda s: ('i', s)

# ---------------------------------------------------------------- JA (ja-JP)
JA = [
    [T('株式会社青山製作所（以下「甲」という。）と株式会社北斗商事（以下「乙」という。）は、甲が乙に供給する電子部品の継続的取引に関し、次のとおり基本契約（以下「本契約」という。）を締結する。')],
    [T('第1条（目的及び定義）　甲は、乙に対し、別紙仕様書に定める電子部品（以下「本製品」という。）を継続的に供給し、乙はこれを買い受ける。')],
    [T('第2条（個別契約）　個別の取引条件は、本契約に基づき、乙の注文書及び甲の注文請書の交換により成立する個別契約に定める。')],
    [T('第3条（納入）　甲は、本製品を、個別契約に定める納期までに、乙の横浜倉庫に納入する。')],
    [T('第4条（検収）　乙は、納入後10営業日以内に本製品を検査し、不合格の場合にはその旨を甲に通知する。')],
    [T('第5条（代金及び支払条件）　本製品の代金は、1ロット当たり金1,250,000円（消費税別）とする。')],
    [T('2　乙は、代金を、納入月の末日に締め切り、翌月末日に、甲の指定する銀行口座に振り込んで支払う。')],
    # Planted defect J1: paragraph 3 contradicts paragraph 2 of the same article (payment deadline)
    [T('3　前項の定めにかかわらず、代金は'), D('納入後30日以内'), I('納入月の末日締め、翌月末日'), T('に支払うものとする。')],
    [T('第6条（所有権及び危険負担）　本製品の所有権は代金の完済時に乙に移転し、危険は検収の完了時に乙に移転する。')],
    # Planted defect J2: defined-term drift - a synonym is used instead of the defined term
    [T('第7条（品質保証）　甲は、納入後1年間、'), D('当該納入物'), I('本製品'), T('の品質を保証し、瑕疵がある場合には、無償で修理し、又は代替品を納入する。')],
    [T('第8条（秘密保持）　甲及び乙は、本契約に関連して知り得た相手方の秘密情報を、相手方の事前の書面による承諾なく、第三者に開示してはならない。')],
    [T('第9条（損害賠償）　甲又は乙は、本契約に違反して相手方に損害を与えた場合、その賠償額は金1,250,000円を上限として、相手方に賠償する。')],
    # Planted defect J3: paragraph 2 negates the liability cap set in paragraph 1 (self-contradiction)
    [T('2　前項の定めにかかわらず、損害賠償の額に'), D('上限は設けないものとする'), I('前項の上限を超えないものとする'), T('。')],
    [T('第10条（契約解除）　甲又は乙は、相手方が本契約に違反し、相当の期間を定めて催告したにもかかわらず是正されない場合、本契約を解除することができる。')],
    [T('第11条（反社会的勢力の排除）　甲及び乙は、自己が反社会的勢力に該当しないことを表明し、保証する。')],
    # Planted defect J4: cross-reference to a non-existent Article 15 (the contract has 13 articles)
    [T('第12条（契約期間）　本契約の有効期間は、2026年4月1日から2027年3月31日までとし、更新に関する申出については'), D('第15条'), I('本条第2項'), T('の定めによる。')],
    [T('2　期間満了の3か月前までに、いずれの当事者からも書面による更新拒絶の申出がない場合、本契約は同一の条件で更に1年間更新されるものとし、以後も同様とする。')],
    # Planted defect J5: Japanese governing law but exclusive venue at the Singapore International Commercial Court (both parties Japanese, performance in Japan)
    [T('第13条（準拠法及び管轄）　本契約は日本法に準拠する。本契約に関する一切の紛争については、'), D('シンガポール国際商事裁判所'), I('東京地方裁判所'), T('を第一審の専属的合意管轄裁判所とする。')],
    [T('本契約締結の証として、本書2通を作成し、甲乙記名押印の上、各1通を保有する。　令和8年3月15日')],
]

# ---------------------------------------------------------------- DE (de-DE)
DE = [
    [T('zwischen der Bergmann Maschinenbau GmbH, München (nachfolgend „Lieferant“), und der Alpen Handel AG, Hamburg (nachfolgend „Käufer“) wird folgender Rahmenliefervertrag geschlossen:')],
    [T('§ 1 Vertragsgegenstand. (1) Der Lieferant liefert dem Käufer die in Anlage 1 bezeichneten Maschinenkomponenten (nachfolgend „Ware“). (2) Die technischen Anforderungen an die Ware ergeben sich aus der Spezifikation in Anlage 2.')],
    [T('§ 2 Bestellung. (1) Bestellungen des Käufers werden erst mit der schriftlichen Auftragsbestätigung des Lieferanten verbindlich. (2) Der Käufer kann Bestellungen in Teilmengen aufteilen.')],
    # Planted defect D4b: cross-reference to a non-existent § 14 (the contract has 13 sections; the target is § 2 Abs. 2)
    [T('§ 3 Lieferung. (1) Die Lieferung erfolgt DAP Lager Hamburg (Incoterms 2020). (2) Die erste Teillieferung erfolgt bis zum 1. April 2026. (3) Teillieferungen sind nur mit Zustimmung des Käufers zulässig; im Übrigen gilt '), D('§ 14'), I('§ 2'), T(' Abs. 2.')],
    [T('§ 4 Preise und Zahlung. (1) Der Gesamtpreis für die vereinbarte Jahresmenge beträgt 1.250.000,00 EUR zuzüglich Umsatzsteuer. (2) Rechnungen sind innerhalb von 30 Tagen nach Rechnungsdatum ohne Abzug zahlbar.')],
    # Planted defect D1: § 4 Abs. 3 contradicts the 30-day term in Abs. 2 ("sofort fällig")
    [T('(3) '), D('Der Kaufpreis ist sofort mit Lieferung der Ware fällig.'), I('Für die Fälligkeit der Rechnungen gilt Abs. 2.')],
    [T('§ 5 Eigentumsvorbehalt. Die Ware bleibt bis zur vollständigen Zahlung sämtlicher Forderungen aus diesem Vertrag Eigentum des Lieferanten.')],
    # Planted defect D4a: defined-term drift - "Liefergegenstand" instead of the defined "Ware"
    [T('§ 6 Gewährleistung. (1) Die Gewährleistungsfrist beträgt 24 Monate ab Lieferung. (2) Bei Mängeln '), D('des Liefergegenstands'), I('der Ware'), T(' leistet der Lieferant nach seiner Wahl Nachbesserung oder Ersatzlieferung.')],
    [T('§ 7 Haftung. (1) Die Haftung des Lieferanten ist der Höhe nach auf den Wert der betroffenen Lieferung begrenzt.')],
    # Planted defect D2: § 7 Abs. 2 lifts the Abs. 1 cap for lost profits (internal contradiction)
    [T('(2) Abweichend von Abs. 1 ist entgangener Gewinn '), D('unbeschränkt'), I('nur im Rahmen der Begrenzung nach Abs. 1'), T(' zu ersetzen.')],
    [T('§ 8 Vertragsdauer. (1) Dieser Vertrag tritt am 1. April 2026 in Kraft und läuft bis zum 31. März 2027. (2) Das Recht zur Kündigung aus wichtigem Grund bleibt unberührt.')],
    [T('§ 9 Vertraulichkeit. Die Parteien verpflichten sich, alle im Zusammenhang mit diesem Vertrag erlangten vertraulichen Informationen geheim zu halten.')],
    [T('§ 10 Höhere Gewalt. Keine Partei haftet für die Nichterfüllung ihrer Pflichten, soweit diese auf höherer Gewalt beruht.')],
    [T('§ 11 Schriftform. Änderungen und Ergänzungen dieses Vertrags bedürfen der Schriftform; dies gilt auch für die Abbedingung dieses Schriftformerfordernisses.')],
    [T('§ 12 Rechtswahl. Dieser Vertrag unterliegt dem Recht der Bundesrepublik Deutschland.')],
    # Planted defect D3: Munich arbitration clause coexists with a Geneva court-venue sentence (conflict)
    [T('§ 13 Streitbeilegung. Alle Streitigkeiten aus oder im Zusammenhang mit diesem Vertrag werden durch ein Schiedsgericht mit Sitz in München endgültig entschieden. '), D('Gerichtsstand für alle Ansprüche ist Genf (Schweiz).')],
    [T('München, den 15. März 2026')],
]

# ---------------------------------------------------------------- FR (fr-FR)
NNBSP = ' '  # espace fine insécable, séparateur de milliers
FR_AMOUNT = '1' + NNBSP + '250' + NNBSP + '000 €'
FR = [
    [T('Entre la société Lumière Composants SAS, dont le siège social est situé à Lyon (le « Fournisseur »), et la société Nordwind Distribution SA, dont le siège social est situé à Lille (l’« Acheteur »), il a été convenu ce qui suit :')],
    [T('Article 1 – Objet et définitions. Le Fournisseur s’engage à fournir à l’Acheteur les composants électroniques décrits à l’annexe 1 (les « Marchandises »), et l’Acheteur s’engage à les acheter, dans les conditions du présent contrat-cadre.')],
    [T('Article 2 – Commandes. Chaque commande fait l’objet d’un bon de commande émis par l’Acheteur et d’un accusé de réception du Fournisseur, qui forment ensemble un contrat d’application du présent contrat-cadre.')],
    [T('Article 3 – Livraison. Les Marchandises sont livrées à l’entrepôt de l’Acheteur situé à Lille, au plus tard le 1er avril 2026 pour le premier lot.')],
    [T('Article 4 – Prix. Le montant annuel estimé des commandes est de ' + FR_AMOUNT + ' hors taxes, révisable selon l’indice figurant à l’annexe 2.')],
    # Planted defect F2: mandatory late-payment mentions (C. com., art. L. 441-10) are absent - fixed by pure insertion
    [T('Article 5 – Facturation et paiement. Les factures sont payables à trente (30) jours fin de mois. '),
     I('En cas de retard de paiement, seront exigibles, dès le jour suivant la date de règlement figurant sur la facture, une pénalité de retard calculée au taux égal à trois fois le taux d’intérêt légal ainsi qu’une indemnité forfaitaire de 40 € pour frais de recouvrement.')],
    # Planted defect F4a: defined-term drift - "Produits" instead of the defined "Marchandises"
    [T('Article 6 – Garantie. Le Fournisseur garantit les '), D('Produits'), I('Marchandises'), T(' contre tout défaut de conformité pendant douze (12) mois à compter de la livraison.')],
    [T('Article 7 – Responsabilité. La responsabilité totale du Fournisseur au titre du présent contrat est plafonnée à dix pour cent (10 %) du montant annuel des commandes.')],
    # Planted defect F1: "a reception" contradicts Article 5 (30 jours fin de mois)
    [T('Article 8 – Durée. Le présent contrat prend effet le 1er avril 2026 et expire le 31 mars 2027. Les factures émises pendant sa durée restent payables '), D('à réception'), I('selon les modalités de l’article 5'), T('.')],
    [T('Article 9 – Résiliation. Chaque partie peut résilier le présent contrat en cas de manquement grave de l’autre partie, resté sans effet trente (30) jours après mise en demeure.')],
    [T('Article 10 – Résiliation pour convenance. Chaque partie peut en outre résilier le présent contrat à tout moment, moyennant un préavis écrit de trois (3) mois.')],
    # Planted defect F3: French law, two French parties, but exclusive venue in Bruxelles plus a conflicting Paris arbitration sentence
    [T('Article 11 – Loi applicable et règlement des litiges. Le présent contrat est régi par le droit français. Tout litige relatif au présent contrat sera soumis à la compétence exclusive du tribunal de commerce de '), D('Bruxelles'), I('Lyon'), T('. '),
     D('Les parties conviennent en outre de soumettre tout litige à un tribunal arbitral siégeant à Paris.')],
    [T('Fait à Lyon, le 15 mars 2026.')],
]

if __name__ == '__main__':
    build(HERE / 'ja-supply.docx', '物品供給基本契約書', JA, 'clean', '佐藤健一（法務部）', '2026-10-05T09:00:00Z')
    build(HERE / 'ja-supply-redlined.docx', '物品供給基本契約書', JA, 'redlined', '佐藤健一（法務部）', '2026-10-05T09:00:00Z')
    build(HERE / 'de-supply.docx', 'Rahmenliefervertrag', DE, 'clean', 'M. Schneider (Rechtsabteilung)', '2026-10-06T10:30:00Z')
    build(HERE / 'de-supply-redlined.docx', 'Rahmenliefervertrag', DE, 'redlined', 'M. Schneider (Rechtsabteilung)', '2026-10-06T10:30:00Z')
    build(HERE / 'fr-supply.docx', 'Contrat-cadre de fourniture de marchandises', FR, 'clean', 'C. Moreau (direction juridique)', '2026-10-07T14:00:00Z')
    build(HERE / 'fr-supply-redlined.docx', 'Contrat-cadre de fourniture de marchandises', FR, 'redlined', 'C. Moreau (direction juridique)', '2026-10-07T14:00:00Z')
