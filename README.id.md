<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — IDE untuk pengacara. Bersihkan kekacauan. Kembali ke hukum." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  Programmer telah lama punya IDE mereka: berkas, penyuntingan, pencarian, versi, dan AI dalam satu jendela.<br>
  <strong>AI WorkDeck membawa infrastruktur itu ke kerja hukum dan berbasis dokumen</strong> — terorganisasi per perkara, setiap kesimpulan bersumber, setiap suntingan AI dikirim sebagai tracked changes Word native, dan dapat dikendarai dari Claude Code, Grok Build (dulunya Cursor) atau Codex lewat MCP lokal.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="Unduh untuk desktop" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="Bintang di GitHub" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="Coba di browser Anda" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="Rilis terbaru"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="Status CI"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>Edisi komunitas gratis · Windows / macOS · <a href="#try-it">Demo lokal: masuk otomatis, tanpa kunci model</a> · <a href="README.md">English</a> · <a href="README.zh-CN.md">简体中文</a> · <strong>Bahasa Indonesia</strong></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="Tangkapan nyata, tanpa mock-up: Claude Code mengusulkan suntingan pada perjanjian pasokan lewat MCP, AI WorkDeck menampilkan usulan untuk ditinjau, dan setelah Accept berkas .docx yang sama terbuka di Microsoft Word dengan tracked change bertanda Claude Code · MCP." width="100%"></a>
  <br><sub>Tangkapan nyata: Claude Code → AI WorkDeck → Microsoft Word. ▶ <a href="https://youtu.be/pr59V43kZFE">Demo 45 detik</a> · <a href="https://workdeck.ai/api/video?id=promo-en">Film 2 menit</a>. Perkara bersifat fiktif.</sub>
</p>

<a id="quickstart"></a>

## Quickstart: Claude Code → redline Word

1. Instal [aplikasi desktop](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) (macOS / Windows) dan buka folder perkara dengan berkas `.docx` Anda, atau gunakan sengketa pasokan fiktif di [`demo/seed/en`](demo/seed/en).
2. Di **Settings → External Tool Connections (MCP)**, klik **Turn on** di bawah **Local MCP service** dan salin token (`awdm_...`) segera: ia hanya ditampilkan sekali, di dalam blok konfigurasi siap pakai.
3. Hubungkan Claude Code:

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

Di Windows, Claude Code mungkin butuh `cmd /c` di depan `npx` (`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`). Anda juga bisa menempel perintah Claude Code yang ditampilkan di Settings.

Diuji pada v0.95.0 (aplikasi Windows, Claude Code di Mac): jawaban pertama datang sekitar 12 detik, termasuk unduhan `npx` pertama. Lalu tempel prompt:

| Prompt | Yang terjadi |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | Membaca perkara Anda. Tidak ada yang berubah. |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | Mencari seluruh perkara dan mengutip setiap hasil. |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | Membaca satu dokumen dan meringkasnya. |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | Mengeluarkan tanggal dan kewajiban dari surat. |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | Mengusulkan redline. Menunggu di AI WorkDeck untuk Accept atau Reject Anda. |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | Menyusun satu klausul sebagai sisipan tracked. |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | Menyemai istilah terdefinisi; tidak mengubah apa pun bila konsisten. |

Setiap prompt di atas dijalankan di Claude Code terhadap perkara demo pada 0.95.0. Agen hanya mengusulkan. Usulan tampil sebagai lencana pada berkas dan bilah di atas dokumen terbuka; berkas berubah hanya saat Anda klik **Accept and apply as tracked changes**. Word lalu menampilkan setiap suntingan sebagai tracked change bertanda `Claude Code · MCP`.

Setiap usulan terikat pada versi berkas tempat ia dibuat. Setelah Anda menerima satu, usulan lama untuk berkas yang sama tampil sebagai **Outdated** dan hanya bisa ditolak; minta lagi untuk yang baru.

## Mengapa IDE

**Kotak chat AI adalah command line era AI.** Perkara besar berarti ratusan dokumen, berbulan-bulan kerja, dan beberapa orang. Pengacara, seperti programmer, bekerja dalam teks — tumpukan berkas, draf demi draf, kutipan untuk diperiksa di mana-mana. Mereka juga pantas mendapat infrastruktur mereka sendiri.

| Kotak chat | AI WorkDeck |
|---|---|
| Mulai dari nol setiap kali | Konteks hidup bersama perkara |
| Tempel materi satu per satu | AI membaca berkas perkara dan menyunting dokumen |
| Salin jawaban keluar, potong demi potong | Setiap langkah meninggalkan rekaman |

Hanya pertanyaan singkat? Beralih ke mode chat. Untuk argumen yang lebih panjang, baca [tesis kami →](WHY.md)

## Apa yang dilakukan

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="Suntingan AI ditampilkan sebagai tracked changes Word native dalam perjanjian pasokan Inggris, masing-masing dengan tombol Accept dan Reject">
      <p><strong>AI menulis tracked changes native.</strong> Suntingan dibuat di dalam editor LibreOffice WASM tertanam dan ditulis sebagai redline <code>w:ins</code> / <code>w:del</code> yang presisi dan nyata — tidak pernah menimpa berkas diam-diam.</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="Panel Review Sources menghubungkan kesimpulan dalam laporan risiko wanprestasi langsung ke kutipan di seluruh dokumen perkara">
      <p><strong>Setiap kesimpulan tetap jangkar ke sumbernya.</strong> Klik kutipan untuk mendarat di kutipan pendukung; jangkar yang berubah atau yatim ditandai otomatis.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="Garis waktu versi proyek berbasis Git di kiri dan perbandingan kontrak tingkat klausul di editor">
      <p><strong>Riwayat berbasis Git dan perbandingan dokumen.</strong> Cabangkan perjanjian, periksa perbedaan tingkat klausul, dan gabungkan versi dengan provenance tingkat paragraf alih-alih <code>Final_v7_FINAL.docx</code>.</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="Marketplace dalam aplikasi menampilkan Skills, plugin, dan server MCP">
      <p><strong>Perluasan dengan Skills, plugin, dan field capture.</strong> Instal pane Web ber-sandbox, alat Java, dan Skills dalam satu klik — atau pasangkan pendamping iOS untuk memfotokan dan merekam lokasi berdasarkan tanggal. Listing berbayar menghasilkan 70% penjualan bagi penulis sebagai Credits (<a href="https://workdeck.ai/en/legal/terms#marketplace">Terms of Service, bagian 6</a>).</p>
    </td>
  </tr>
</table>

<sub>Semua tangkapan layar memakai perkara demo fiktif. Antarmuka dikirim dalam 20 bahasa.</sub>

## Bagaimana koneksi MCP bekerja

AI WorkDeck menjalankan server [Model Context Protocol](https://modelcontextprotocol.io) hanya-loopback (`http://127.0.0.1:5269/mcp`). Agen Anda membaca perkara dan **mengusulkan** suntingan `.docx`; ia tidak pernah menulis berkas itu sendiri.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="Local MCP Document Execution: klien MCP mengusulkan revisi terstruktur ke AI WorkDeck, yang memvalidasi kecocokan unik dan mengantrikan suntingan untuk Accept/Reject manusia sebagai tracked changes Word native." width="100%">
  </picture>
</p>

Klien yang berbicara HTTP bisa melewati bridge: `claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"`. Konfigurasi Grok Build (dulunya Cursor), Codex, Windsurf, Zed, Cline, dan Claude Desktop ada di [panduan server MCP →](docs/mcp-server.md)

## Tutorial video

Dua menit, satu tugas — 19 episode pendek di [website](https://workdeck.ai/en/videos). Tutorial untuk sementara dalam bahasa Mandarin.

<table>
  <tr>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-start-02.webp" alt="Tutorial: Dengan begitu banyak aplikasi chat AI, mengapa workspace?"></a><br><sub>Mengapa workspace?</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-04.webp" alt="Tutorial: Mengaitkan bukti ke gugatan"></a><br><sub>Mengaitkan bukti ke gugatan</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-09.webp" alt="Tutorial: Menyembunyikan detail pihak sebelum AI menyunting pleading"></a><br><sub>Menyembunyikan detail pihak sebelum AI menyunting</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-team-01.webp" alt="Tutorial: Siapa di tim yang sibuk? Lihat sekilas"></a><br><sub>Siapa di tim yang sibuk?</sub></td>
  </tr>
</table>

<a id="quick-start"></a>

## Coba

**Demo lokal terautentikasi (tanpa kunci model atau masuk manual).** Dengan Docker berjalan, JDK 21, Maven 3, Node 20+, dan Chrome/Edge terpasang, jalankan dari checkout sumber:

```bash
./scripts/quickstart.sh
```

Perintah itu membuat akun demo terisolasi dan otomatis membuka empat dokumen perkara fiktif dalam profil browser khusus. Demo Docker anonim dipensiunkan; volume yang ada dipertahankan. Entri Docker terautentikasi direncanakan untuk 0.95.1. Lihat [getting started](docs/getting-started.md).

- **Gunakan:** [rilis macOS / Windows](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) · [coba di browser](https://workdeck.ai/web?lang=en) · [website](https://workdeck.ai/en).
- **Jalankan dari sumber:** [Getting started](docs/getting-started.md) · [Arsitektur](docs/architecture.md). Tumpukan kontributor memakai JDK 21, Maven, Node/npm, dan PostgreSQL; sidecar opsional punya kebutuhan tambahan.
- **Baca catatan rekayasa:** [Running LibreOffice WASM in Electron & Precise LLM Redlines](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md).
- **Ketahui jalur data:** penyuntingan desktop memakai penyimpanan lokal secara default; model cloud, layanan platform, add-in terhosting, dan sync punya jalur data berbeda. Self-hosting butuh konfigurasi dan verifikasi khusus deployment. Lihat [Privacy and service data flows](legal/PRIVACY.md) dan [Security, network egress & tamper-evident archive audit](docs/security-and-network-audit.md).

<a id="what-you-can-inspect-today"></a>

## Bangun bersama kami

Repositori ini memuat aplikasi desktop, workbench, backend agen, integrasi editor dokumen, dan runtime plugin. Fondasinya dipetakan ke kode yang bisa Anda baca:

| Fondasi | Di mana melihat |
|---|---|
| Suntingan agen native dokumen, tracked changes presisi, dan checkpoint di LibreOffice WASM tertanam | [Engineering deep dive](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md) · [Editor primitives](docs/AI_EDITOR_PRIMITIVES.md) · [Editor bridge](frontend/src/zetaoffice/) |
| Local MCP document execution (`propose_revision`) dan bridge stdio tanpa dependensi | [MCP server quickstart](docs/mcp-server.md) · [stdio bridge](tools/mcp-stdio-bridge/) |
| Tautan sumber dengan deteksi perubahan jangkar; antarmuka evidence-provider yang dapat dicolok | [Evidence contract](docs/EVIDENCE_CONTRACT.md) · [Provider example](examples/hello-evidence-plugin/) |
| Riwayat berbasis Git, merge dokumen tiga arah, provenance tingkat paragraf, arsip perkara tamper-evident | [Version engine](backend/src/main/java/com/checkba/version/) · [CLI verifier](scripts/verify-matter-export.mjs) · [Security & network audit](docs/security-and-network-audit.md) |
| Pane Web, alat Java, templat deklaratif, dan Skills yang dapat digunakan ulang | [Plugin guide](docs/plugin-guide.md) · [SDK](sdk/plugin-sdk/) · [Skill spec](docs/SKILL_SPEC.md) · [Community Skills (MIT)](https://github.com/AI-WorkDeck/aiworkdeck-skills) · [Contoh](examples/) |
| Alur kerja dan entry point bawaan | [Skills](backend/skills/) · [Litigation visualization](litviz/) · [Desktop](desktop/) · [Office/WPS add-in](office-addin/) |

**Bangun plugin.** Mulai dari [web plugin minimal](examples/hello-web-plugin/) (HTML dan JavaScript murni, tanpa langkah build; [quick start Inggris](examples/hello-web-plugin/README.en.md)) atau [plugin deklaratif](examples/hello-declarative-plugin/), atau biarkan agen membantu Anda lewat [developer walkthrough](docs/plugin-developer-journey.md). Web plugin berjalan di iframe ber-sandbox di belakang bridge dengan cek izin; plugin Java berjalan di proses backend dan harus dipercaya. Program pengembang awalnya tanpa biaya aplikasi; peninjauan profil dasar bukan sertifikasi identitas, dan setiap versi plugin melalui peninjauan dan penandatanganan terpisah. [Panduan plugin](docs/plugin-guide.md) menjelaskan batasan dan proses publikasi; kontrak lengkapnya adalah [plugin spec](docs/PLUGIN_SPEC.md) (web plugin di [§8](docs/PLUGIN_SPEC.md#8-web-插件v23), host SPI di [§11](docs/PLUGIN_SPEC.md#11-宿主-spiplugin-apiv24)).

<a id="contributing"></a>

**Berkontribusi.** Kasus kecil yang dapat direproduksi sangat berharga: dokumen yang kehilangan format, tautan sumber yang tidak lagi resolve, suntingan yang gagal round-trip, atau langkah penyiapan yang tidak jelas. Gunakan materi sintetis atau teredisksi, dan diskusikan perubahan besar di [issue](https://github.com/AI-WorkDeck/aiworkdeck/issues) lebih dulu. Baca [panduan kontribusi](.github/CONTRIBUTING.md). Kontribusi kode butuh [CLA](legal/CLA.md) sekali; kontributor retaining copyright dan memberi steward hak dual-licensing. Perubahan API besar memakai [proses RFC](GOVERNANCE.md#rfc-process); [model tata kelola](GOVERNANCE.md), [maintainers](MAINTAINERS.md), dan [direktori kontributor](https://workdeck.ai/en/contributors) publik; kontributor kode yang di-merge dan penulis marketplace yang terbit disebut di sana. Penulis plugin dan Skill bisa terbit lewat marketplace ([China](https://workdeck.ai/zh/plugins) · [Internasional](https://www.workdeck.ai/en/plugins)) di bawah [marketplace terms](legal/MARKETPLACE-TERMS.md); tugas berdana mengikuti [bounty policy](BOUNTIES.md), dengan ketersediaan dan jumlah diatur per issue.

<a id="roadmap"></a>

**Roadmap** — arah kontribusi, bukan komitmen rilis bertanggal: kerja dokumen andal pada layout kompleks, dokumen panjang, tracked changes, dan undo; tautan sumber yang bertahan lewat suntingan; jalur lebih pendek bagi pembangun (demo lokal bersih, dokumen self-hosting, lebih banyak contoh); dan alur kerja profesional yang dapat diulang dikemas sebagai Skills. Bawa kasus pakai ke [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions).

## Tentang

AI WorkDeck adalah eksplorasi sumber terbuka yang berakar pada kerja hukum sehari-hari, dikembangkan di luar jam kerja dengan dukungan tim dan masukan rekan. Inisiatornya, Zewei Han, pengacara praktisi dan partner di Beijing Redsunny Law. Ia sebelumnya bekerja di King & Wood, di mana ia mendukung proyek tim teknologi hukum firma, dan co-author 《大模型时代的法律科技》 (tentang teknologi hukum di era model besar). Kontak: [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com).

## Lisensi dan stewardship

Steward adalah **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. Entitas yang sama mengoperasikan penawaran domestik dan internasional. Lisensi komersial mencakup kode steward; komponen pihak ketiga retaining ketentuan mereka sendiri. Lihat [AGPL-3.0-or-later](legal/LICENSE), [commercial licensing](legal/COMMERCIAL-LICENSE.md), [third-party components](legal/THIRD-PARTY-COMPONENTS.md), dan [trademarks](legal/TRADEMARKS.md).

<a id="community-fund"></a>

Kebijakan steward yang ada mengalokasikan **20% dari pendapatan lisensi komersial bersih** ke dana komunitas untuk bounty, grant pembuatan Skill, dan acara komunitas. Ini kebijakan publik yang dapat disesuaikan ke depan, bukan hak kontraktual individual. Peran tata kelola membawa otoritas teknis; ketentuan ekonomi diatur terpisah di [bounty policy](BOUNTIES.md) dan [marketplace terms](legal/MARKETPLACE-TERMS.md).

Untuk kebutuhan lisensi di luar AGPL, hubungi [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com); [commercial license](legal/COMMERCIAL-LICENSE.md) menetapkan ketentuan yang berlaku.