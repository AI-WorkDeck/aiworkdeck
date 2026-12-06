# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate multilingual synthetic NDA/supply contract .docx fixtures with planted legal/drafting defects.

Languages: Japanese (ja-JP), German (de-DE), French (fr-FR)
Each document has 3–5 planted defects for the contract review skill.

    python gen_multilingual_fixtures.py

Writes:
  nda-ja-jp.docx
  supply-de-de.docx
  nda-fr-fr.docx
"""
import pathlib
import zipfile
import io

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'

NS_W = f'xmlns:w="{W}"'

_id = iter(range(1, 9999))


def nid():
    return next(_id)


def run(text, lang=None, bold=False):
    rpr_parts = []
    if lang:
        rpr_parts.append(f'<w:lang w:val="{lang}"/>')
    if bold:
        rpr_parts.append('<w:b/>')
    rpr = f'<w:rPr>{"".join(rpr_parts)}</w:rPr>' if rpr_parts else ''
    # Escape XML special chars
    text = text.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
    return f'<w:r>{rpr}<w:t xml:space="preserve">{text}</w:t></w:r>'


def p(inner, ppr='', style=''):
    style_xml = f'<w:pStyle w:val="{style}"/>' if style else ''
    full_ppr = f'<w:pPr>{style_xml}{ppr}</w:pPr>' if style_xml or ppr else ''
    return f'<w:p>{full_ppr}{inner}</w:p>'


def heading(text, level=1, lang=None):
    style = f'Heading{level}'
    return p(run(text, lang=lang, bold=True), style=style)


def sect():
    return '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>'


def pkg_base():
    return {
        '_rels/.rels': (
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
            '</Relationships>'
        ),
    }


def content_types():
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
        '</Types>'
    )


def write_docx(parts):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, xml in parts.items():
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8') if isinstance(xml, str) else xml)
    return buf.getvalue()


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 1: Japanese NDA (ja-JP)
# Planted defects:
#   D1: Governing law clause is missing (後述の「準拠法」条項なし) — no Article on governing law
#   D2: Confidentiality period uses "永遠に" (forever) — unenforceable in Japanese law
#   D3: "秘密情報" definition is circular (references itself)
#   D4: Termination notice period inconsistency: Article 5 says 30 days, Article 8 says 60 days
#   D5: Counterparty name uses different kanji in two clauses (甲方 vs 甲社)
# ─────────────────────────────────────────────────────────────────────────────
def gen_ja_nda():
    lang = 'ja-JP'
    body = (
        heading('秘密保持契約書', 1, lang=lang)
        + p(run('本秘密保持契約書（以下「本契約」という。）は、2026年11月1日付で、', lang=lang)
            + run('株式会社ライジングスター（以下「甲方」という。）', lang=lang, bold=True)
            + run('と', lang=lang)
            + run('有限会社テクノビジョン（以下「乙」という。）', lang=lang, bold=True)
            + run('との間で締結される。', lang=lang))

        + heading('第1条（目的）', 2, lang=lang)
        + p(run('本契約は、甲方及び乙が相互に開示する秘密情報の取扱いについて定めることを目的とする。', lang=lang))

        + heading('第2条（秘密情報の定義）', 2, lang=lang)
        # D3: Circular definition — "秘密情報" is defined as "秘密である情報"
        + p(run('「秘密情報」とは、一方当事者が他方当事者に対して秘密であることを明示して開示する、秘密である情報をいう。', lang=lang))
        + p(run('ただし、次の各号に該当する情報を除く。', lang=lang))
        + p(run('（1）開示時において既に公知であった情報', lang=lang))
        + p(run('（2）開示後に自己の責めによらず公知となった情報', lang=lang))
        + p(run('（3）正当な権限を有する第三者から制限なく取得した情報', lang=lang))

        + heading('第3条（秘密保持義務）', 2, lang=lang)
        + p(run('各当事者は、相手方から開示された秘密情報を、', lang=lang)
            # D2: "永遠に" (forever) — unenforceable
            + run('永遠に', lang=lang, bold=True)
            + run('第三者に開示または漏洩してはならない。', lang=lang))

        + heading('第4条（使用目的の制限）', 2, lang=lang)
        + p(run('各当事者は、秘密情報を本契約の目的の範囲内においてのみ使用し、いかなる他の目的にも使用してはならない。', lang=lang))

        + heading('第5条（契約期間）', 2, lang=lang)
        # D4: says 30 days notice here
        + p(run('本契約の有効期間は、締結日より2年間とする。ただし、いずれかの当事者が30日前までに書面で通知した場合、期間満了前に解約できる。', lang=lang))

        + heading('第6条（情報の返還）', 2, lang=lang)
        + p(run('本契約終了時、各当事者は、相手方の秘密情報が含まれるすべての資料等を直ちに相手方に返還または廃棄しなければならない。', lang=lang))

        + heading('第7条（損害賠償）', 2, lang=lang)
        # D5: "甲社" should be "甲方" — inconsistent name
        + p(run('本契約に違反した場合、甲社', lang=lang, bold=True)
            + run('または乙は、相手方に対して、被った損害の賠償を請求することができる。', lang=lang))

        + heading('第8条（解除）', 2, lang=lang)
        # D4: says 60 days notice here — inconsistency with Article 5
        + p(run('当事者は、相手方が本契約に違反し、60日以内にその違反を是正しない場合、本契約を解除することができる。', lang=lang, bold=False))

        # D1: No governing law article — intentionally omitted
        + heading('第9条（その他）', 2, lang=lang)
        + p(run('本契約の内容を変更する場合は、両当事者の書面による合意が必要である。', lang=lang))
        + p(run('本契約は日本語で作成され、日本語版が正本とする。', lang=lang))
        + p(run('以上、本契約の成立を証するため、本書2通を作成し、各当事者が記名押印の上、各1通を保有する。', lang=lang))
        + p(run('2026年11月1日', lang=lang))
        + sect()
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'
    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types()
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'
    )
    parts['word/document.xml'] = doc_xml
    return write_docx(parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 2: German Supply Contract (de-DE)
# Planted defects:
#   D1: Lieferfrist (delivery deadline) inconsistency: §3 says 14 Tage, §7 says 21 Tage
#   D2: Gerichtsstand (jurisdiction) clause names a court that doesn't match the governing law
#   D3: Gewährleistungsfrist (warranty period) is set to 6 Monate (less than BGB § 438 minimum of 2 Jahre for goods)
#   D4: Vertragsstrafe (penalty clause) is missing a cap — in conflict with §343 BGB reasonableness requirement
# ─────────────────────────────────────────────────────────────────────────────
def gen_de_supply():
    lang = 'de-DE'
    body = (
        heading('Liefervertrag', 1, lang=lang)
        + p(run('Zwischen', lang=lang))
        + p(run('MechaProdukte GmbH, Musterstraße 12, 10115 Berlin (nachfolgend „Lieferant")', lang=lang, bold=True))
        + p(run('und', lang=lang))
        + p(run('TechBau AG, Industrieweg 5, 80333 München (nachfolgend „Besteller")', lang=lang, bold=True))
        + p(run('wird folgender Liefervertrag geschlossen:', lang=lang))

        + heading('§ 1 Vertragsgegenstand', 2, lang=lang)
        + p(run('Der Lieferant verpflichtet sich, dem Besteller Industriekomponenten gemäß der beigefügten Spezifikation (Anlage 1) zu liefern.', lang=lang))

        + heading('§ 2 Vergütung', 2, lang=lang)
        + p(run('Der Besteller zahlt für die in Anlage 1 genannten Waren einen Kaufpreis von EUR 85.000,00 (in Worten: fünfundachtzigtausend Euro), zuzüglich gesetzlicher Umsatzsteuer.', lang=lang))
        + p(run('Zahlung ist innerhalb von 30 Tagen nach Rechnungsstellung fällig.', lang=lang))

        + heading('§ 3 Lieferung', 2, lang=lang)
        # D1: 14 Tage here, inconsistent with §7 (21 Tage)
        + p(run('Die Lieferung erfolgt innerhalb von ', lang=lang)
            + run('14 Tagen', lang=lang, bold=True)
            + run(' nach Vertragsschluss, frei Haus an die Adresse des Bestellers (DAP nach Incoterms 2020).', lang=lang))

        + heading('§ 4 Eigentumsübertragung', 2, lang=lang)
        + p(run('Das Eigentum an den gelieferten Waren geht erst mit vollständiger Zahlung des Kaufpreises auf den Besteller über (Eigentumsvorbehalt gemäß § 449 BGB).', lang=lang))

        + heading('§ 5 Gewährleistung', 2, lang=lang)
        # D3: 6 Monate — below BGB § 438 minimum of 2 Jahre
        + p(run('Die Gewährleistungsfrist beträgt ', lang=lang)
            + run('6 Monate', lang=lang, bold=True)
            + run(' ab Lieferdatum. Bei Mängeln ist der Besteller verpflichtet, diese unverzüglich schriftlich zu rügen (§ 377 HGB).', lang=lang))

        + heading('§ 6 Vertragsstrafe', 2, lang=lang)
        # D4: No cap on penalty — problematic under §343 BGB
        + p(run('Bei Lieferverzug schuldet der Lieferant eine Vertragsstrafe von 0,5 % des Nettokaufpreises pro Werktag Verzug.', lang=lang, bold=True))
        + p(run('Eine Anrechnung auf den Schadensersatz ist ausgeschlossen.', lang=lang))

        + heading('§ 7 Lieferfrist (Rücktrittsrecht)', 2, lang=lang)
        # D1: 21 Tage here — inconsistent with §3 (14 Tage)
        + p(run('Überschreitet die Lieferzeit ', lang=lang)
            + run('21 Tage', lang=lang, bold=True)
            + run(', ist der Besteller berechtigt, vom Vertrag zurückzutreten, ohne dass es einer Fristsetzung bedarf.', lang=lang))

        + heading('§ 8 Anwendbares Recht und Gerichtsstand', 2, lang=lang)
        # D2: Governing law is "deutsches Recht" but jurisdiction is "Handelsgericht Wien" (Austria) — mismatch
        + p(run('Dieser Vertrag unterliegt deutschem Recht unter Ausschluss des UN-Kaufrechts (CISG).', lang=lang))
        + p(run('Als ausschließlicher Gerichtsstand wird das ', lang=lang)
            + run('Handelsgericht Wien', lang=lang, bold=True)
            + run(' vereinbart.', lang=lang))

        + heading('§ 9 Salvatorische Klausel', 2, lang=lang)
        + p(run('Sollte eine Bestimmung dieses Vertrages unwirksam sein, so bleiben die übrigen Bestimmungen hiervon unberührt.', lang=lang))
        + p(run('Ort, Datum: Berlin, den 1. November 2026', lang=lang))
        + sect()
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'
    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types()
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'
    )
    parts['word/document.xml'] = doc_xml
    return write_docx(parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 3: French NDA (fr-FR)
# Planted defects:
#   D1: Durée de confidentialité (confidentiality period) inconsistency: Art. 3 says 3 ans, Art. 7 says 5 ans
#   D2: Clause de non-sollicitation (non-solicitation clause) is missing a geographic scope
#   D3: "Informations Confidentielles" definition includes oral communications without a written confirmation requirement — problematic under French law
#   D4: Pénalité de retard (late payment penalty) rate references "taux légal" without specifying the year — ambiguous
#   D5: Droit applicable names French law but jurisdiction is "Tribunal de Commerce de Genève" (Switzerland) — mismatch
# ─────────────────────────────────────────────────────────────────────────────
def gen_fr_nda():
    lang = 'fr-FR'
    body = (
        heading('Accord de Non-Divulgation', 1, lang=lang)
        + p(run("Le présent accord de non-divulgation (ci-après l'«", lang=lang)
            + run('Accord', lang=lang, bold=True)
            + run('») est conclu le 1er novembre 2026 entre :', lang=lang))
        + p(run('InnovateTech SAS, 15 rue de la Paix, 75001 Paris (ci-après le «', lang=lang)
            + run('Divulgateur', lang=lang, bold=True)
            + run('»),', lang=lang))
        + p(run('et', lang=lang))
        + p(run('ConseilPro SARL, 8 avenue Montaigne, 69002 Lyon (ci-après le «', lang=lang)
            + run('Récepteur', lang=lang, bold=True)
            + run('»).', lang=lang))

        + heading('Article 1 – Objet', 2, lang=lang)
        + p(run("Le présent Accord a pour objet de définir les conditions dans lesquelles le Divulgateur communique au Récepteur des Informations Confidentielles en vue d'une éventuelle coopération commerciale.", lang=lang))

        + heading('Article 2 – Définition des Informations Confidentielles', 2, lang=lang)
        # D3: Oral communications without written confirmation requirement
        + p(run("Sont considérées comme «", lang=lang)
            + run('Informations Confidentielles', lang=lang, bold=True)
            + run("» toutes les informations, données, documents, secrets commerciaux, procédés ou savoir-faire, ", lang=lang)
            + run("qu'ils soient communiqués par écrit ou oralement", lang=lang, bold=True)
            + run(", que le Divulgateur désigne comme confidentiels.", lang=lang))
        + p(run("Sont exclues les informations qui : (i) étaient déjà dans le domaine public ; (ii) sont devenues publiques sans faute du Récepteur ; (iii) ont été obtenues légitimement d'un tiers.", lang=lang))

        + heading('Article 3 – Obligations de confidentialité', 2, lang=lang)
        # D1: 3 ans here
        + p(run("Le Récepteur s'engage à maintenir la confidentialité des Informations Confidentielles pendant une durée de ", lang=lang)
            + run('3 ans', lang=lang, bold=True)
            + run(" à compter de la date de divulgation.", lang=lang))

        + heading("Article 4 – Non-sollicitation", 2, lang=lang)
        # D2: Missing geographic scope
        + p(run("Pendant la durée du présent Accord et pendant 2 ans après sa résiliation, chaque partie s'engage à ne pas solliciter directement ou indirectement les employés ou prestataires de l'autre partie.", lang=lang))

        + heading("Article 5 – Pénalités de retard", 2, lang=lang)
        # D4: References "taux légal" without year
        + p(run("En cas de paiement tardif de toute somme due au titre du présent Accord, des pénalités de retard sont exigibles au ", lang=lang)
            + run('taux légal en vigueur', lang=lang, bold=True)
            + run(", sans nécessité de mise en demeure préalable.", lang=lang))

        + heading("Article 6 – Durée", 2, lang=lang)
        + p(run("Le présent Accord prend effet à sa date de signature et est conclu pour une durée de 2 ans, renouvelable par tacite reconduction.", lang=lang))

        + heading("Article 7 – Fin de l'Accord", 2, lang=lang)
        # D1: 5 ans here — inconsistent with Art. 3 (3 ans)
        + p(run("À l'expiration ou à la résiliation du présent Accord, les obligations de confidentialité prévues aux présentes demeurent en vigueur pendant une période de ", lang=lang)
            + run('5 ans', lang=lang, bold=True)
            + run(".", lang=lang))

        + heading("Article 8 – Droit applicable et juridiction compétente", 2, lang=lang)
        # D5: French law but Swiss jurisdiction
        + p(run("Le présent Accord est régi par le ", lang=lang)
            + run('droit français', lang=lang, bold=True)
            + run(". Tout litige relatif à son interprétation ou à son exécution sera soumis à la compétence exclusive du ", lang=lang)
            + run('Tribunal de Commerce de Genève', lang=lang, bold=True)
            + run(".", lang=lang))

        + heading("Article 9 – Dispositions générales", 2, lang=lang)
        + p(run("Le présent Accord constitue l'intégralité de l'accord entre les parties et annule tout accord antérieur sur le même objet.", lang=lang))
        + p(run("Fait à Paris, en deux exemplaires originaux, le 1er novembre 2026.", lang=lang))
        + sect()
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'
    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types()
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'
    )
    parts['word/document.xml'] = doc_xml
    return write_docx(parts)


if __name__ == '__main__':
    out_dir = pathlib.Path(__file__).parent

    fixtures = {
        'nda-ja-jp.docx': gen_ja_nda(),
        'supply-de-de.docx': gen_de_supply(),
        'nda-fr-fr.docx': gen_fr_nda(),
    }
    for name, data in fixtures.items():
        path = out_dir / name
        path.write_bytes(data)
        print(f'Wrote {path} ({len(data)} bytes)')
