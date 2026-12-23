<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — 弁護士のための IDE。雑然としたものを片付けて、法律の仕事へ。" width="100%">
    </picture>
  </a>
</p>

<p align="center">
  プログラマーには長いあいだ IDE がありました：ファイル、編集、検索、バージョン、AI を一つの窓に。<br>
  <strong>AI WorkDeck はその基盤を法律業務と文書中心の作業へ持ち込みます</strong> — 案件単位で整理され、すべての結論が出典付きで、すべての AI 編集は原生の Word 変更履歴として渡り、Claude Code、Grok Build（旧 Cursor）や Codex からローカル MCP 経由で操作できます。
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="デスクトップ版をダウンロード" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="GitHub でスター" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="ブラウザで試す" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="最新リリース"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="CI 状態"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>無料のコミュニティ版 · Windows / macOS · <a href="#try-it">ローカルデモ：自動サインイン、モデルキー不要</a> · <a href="README.md">English</a> · <a href="README.ar.md">العربية</a> · <a href="README.es.md">Español</a> · <strong>日本語</strong></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="モックではない実キャプチャ：Claude Code が MCP 経由で供給契約への編集を提案し、AI WorkDeck がレビュー用に提案を示し、Accept の後に同じ .docx が Microsoft Word で Claude Code · MCP 署名の変更履歴として開く。" width="100%"></a>
  <br><sub>実キャプチャ：Claude Code → AI WorkDeck → Microsoft Word。▶ <a href="https://youtu.be/pr59V43kZFE">45 秒デモ</a> · <a href="https://workdeck.ai/api/video?id=promo-en">2 分の映像</a>。案件は架空です。</sub>
</p>

<a id="quickstart"></a>

## クイックスタート：Claude Code → Word のレッドライン

1. [デスクトップアプリ](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest)（macOS / Windows）をインストールし、`.docx` ファイルのある案件フォルダを開くか、[`demo/seed/en`](demo/seed/en) の架空の供給紛争を使う。
2. **Settings → External Tool Connections (MCP)** で **Local MCP service** の下の **Turn on** をクリックし、トークン（`awdm_...`）をすぐコピーする：出来上がった設定ブロックの中で一度だけ表示される。
3. Claude Code を接続する：

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

Windows では Claude Code に `npx` の前に `cmd /c` が必要になることがある（`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`）。設定に表示される Claude Code コマンドをそのまま貼ってもよい。

v0.95.0（Windows アプリ、Mac 上の Claude Code）で計測：最初の回答は約 12 秒、最初の `npx` ダウンロードを含む。次に prompt を貼る：

| プロンプト | 起きること |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | 案件を読む。何も変わらない。 |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | 案件全体を検索し、各ヒットをファイル名付きで引用する。 |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | 一本の文書を読み要約する。 |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | 手紙から日付と義務を引き出す。 |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | レッドラインを提案する。AI WorkDeck であなたの Accept か Reject を待つ。 |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | 一条を追跡挿入として起草する。 |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | 定義語句を検査する；整合しているなら何も変えない。 |

上の各プロンプトは 0.95.0 でデモ案件 against Claude Code で実行された。エージェントは提案のみ。提案はファイルのバッジと開いた文書の上部バーとして表示され、ファイルは **Accept and apply as tracked changes** をクリックしたときだけ変わる。その後 Word は各編集を `Claude Code · MCP` 署名の変更履歴として表示する。

各提案はそれを作られたファイルのバージョンに結び付く。一つを認めた後、同じファイルの古い提案は **Outdated** として表示され拒否のみ可能；新しく作り直すには再要求する。

## なぜ IDE なのか

**AI のチャットボックスは AI 時代のコマンドラインだ。** 大きな案件は数百の文書、数ヶ月の作業、数人関わる。弁護士はプログラマーと同じくテキストで働く — 山積みのファイル、草稿から草稿へ、どこにも確認すべき引用。彼らにも自分の基盤がふさわしい。

| チャットボックス | AI WorkDeck |
|---|---|
| 毎回ゼロから | 文脈は案件と共に生きる |
| 資料を一つずつ貼る | AI が案件ファイルを読み文書を編集する |
| 回答を破片ごとに持ち帰る | 各ステップが記録を残す |

短い質問だけ？ チャットモードへ。長い論拠には[私の命題 →](WHY.md)

## できること

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="英語の供給契約で原生の Word 変更履歴として表示される AI 編集、それぞれに Accept と Reject ボタン">
      <p><strong>AI は原生の変更履歴を書く。</strong> 編集は埋め込み LibreOffice WASM エディタ内で作られ、正確で実在の <code>w:ins</code> / <code>w:del</code> レッドラインとして書かれる — ファイルを静かに上書きしない。</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="違反リスク報告の結論を案件文書全体の節へ直接つなぐ Review Sources パネル">
      <p><strong>すべての結論は出典に留まる。</strong> 引用をクリックすれば支える節へ着地する；修正または孤立したアンカーは自動的にフラグされる。</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="左は Git 裏付けのプロジェクト版タイムライン、エディタでは条項レベルの契約比較">
      <p><strong>Git 裏付けの歴史と文書比較。</strong> 契約を分岐し、条項レベルの差異を検査し、段落レベルの出典付きで版をマージする — <code>Final_v7_FINAL.docx</code の代わりに。</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="Skills、プラグイン、MCP サーバーを並べるアプリ内マーケット">
      <p><strong>Skills、プラグイン、フィールドキャプチャで拡張。</strong> サンドボックス化された Web ペイン、Java ツール、Skills をワンクリックでインストール — または iOS コンパニオンをペアリングしてサイト写真と録音を日付付きでファイル。有料リスティングは著者に売上 の 70% をクレジットとして得させる（<a href="https://workdeck.ai/en/legal/terms#marketplace">利用規約、第 6 節</a>）。</p>
    </td>
  </tr>
</table>

<sub>すべてのスクリーンショットは架空のデモ案件を使う。インターフェースは 20 言語で出会う。</sub>

## MCP 接続の仕組み

AI WorkDeck はループバック専用の [Model Context Protocol](https://modelcontextprotocol.io) サーバー（`http://127.0.0.1:5269/mcp`）を動かす。あなたのエージェントは案件を読み `.docx` 編集を**提案する**；ファイル自体は決して書かない。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="ローカル MCP 文書実行：MCP クライアントが AI WorkDeck へ構造化修正を提案し、WorkDeck が一意一致を検証し編集を人間 の Accept/Reject のために原生の Word 変更履歴としてキューする。" width="100%">
  </picture>
</p>

HTTP を話すクライアントはブリッジを飛ばせる：`claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"`。Grok Build（旧 Cursor）、Codex、Windsurf、Zed、Cline、Claude Desktop の設定は [MCP サーバーガイド →](docs/mcp-server.md)

## 動画チュートリアル

2 分、1 タスク — [ウェブサイト](https://workdeck.ai/en/videos) に 19 の短いエピソード。チュートリアルは現在中国語。

## 試す

**認証済みローカルデモ（モデルキーや手動サインイン不要）。** Docker 稼働、JDK 21、Maven 3、Node 20+、Chrome/Edge インストール済みで、ソースチェックアウトから実行：

```bash
./scripts/quickstart.sh
```

コマンドは隔離デモアカウントを作り、専用ブラウザプロファイルで四つの架空案件文書を自動で開く。匿名 Docker デモは退役；既存ボリュームは保持。認証済み Docker エントリは 0.95.1 予定。[開始ガイド](docs/getting-started.md) を見よ。

## ライセンスとスチュワードシップ

スチュワードは **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**。同じ団体が国内と国際の提供を運ぶ。商業ライセンスはスチュワードのコッドをカバー；サードパーティ部品は自身の規約を保つ。[AGPL-3.0-or-later](legal/LICENSE)、[商業ライセンス](legal/COMMERCIAL-LICENSE.md)、[サードパーティ部品](legal/THIRD-PARTY-COMPONENTS.md)、[商標](legal/TRADEMARKS.md) を見よ。