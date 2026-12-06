# 掲示板（Keijiban）

ホーム画面に、写真・PDF・HTML を好きな大きさで貼っておける Android アプリ。
ウィジェットをタップすると原本が開き、拡大・縮小・移動ができる。

## できること
- **ウィジェット**：何個でも置ける。大きさは自由（長押し → 端をドラッグ）。1 つのウィジェットに 1 ファイル
  - 収め方：全体を表示／枠いっぱい（中央を切り取る）。全体を表示のときの寄せる位置（上・左／中央／下・右）、背景（白／黒／透明）、角の丸み、名前の表示
  - PDF は表示するページを選べる
  - 置くときに設定画面が開く。あとから長押し →「設定」（Android 12 以降）、または空のウィジェットをタップで設定し直せる
  - アプリの一覧から「ホーム画面に置く」でも置ける
- **HTML の掲示物**（予定表など、1 ファイルで完結したページ）
  - ビューア：ページをそのまま開く（ピンチで拡大・縮小、タブや折りたたみもそのまま使える）
  - ビューアを閉じると「表示の状態」（選んだタブ・開いた項目・見ていた位置）を覚え、ウィジェットもその状態で描く。
    例：予定表で「3年」タブを選び、今週あたりまでスクロールして閉じる → ウィジェットに 3 年の今週から出る
  - ウィジェットの設定：文字の大きさ（大・中・小・極小。ページを組む幅を変える）、
    「ビューアで最後に見ていた所から表示する」（オフならページの先頭から）
  - ファイルから取り込んだ HTML は、ネットに一切つながない（外の画像・スクリプトも読まない）。
    URL から取り込んだ HTML は元の URL のページとして開くので、同じサイトの画像なども読める
  - ページ内のスクリプトは動く（端末のファイルやアプリの機能には触れられない）。外へのリンクはブラウザで開く
  - **ウィジェットはスクロールできるリスト**：ページ全体を横長の帯に切って並べる。指でなぞって上下に動かせる
    （固定の見出しは、ふつうの位置に戻して描く）。「最後に見ていた所から」がオンなら、ビューアで見ていた所の帯から出す
  - ウィジェットのどこをタップしても、すぐビューアで開く（ウィジェットの中でのタブ切り替えなどの操作はしない。0.4.0 で試したが、開く早さを優先してやめた）
- **ビューア**（タップで開く）：ピンチで拡大・縮小（最大 10 倍）、ドラッグで移動（慣性つき）、ダブルタップで拡大／全体表示。
  拡大して止まると、見えている部分を画面の解像度で描き直すので、PDF の細かい文字もにじまない。複数ページは縦にスクロール。
  ほかのアプリで開く・共有もできる
- **掲示物の自動更新**：元のファイル（端末・Google ドライブなど、ファイル選択で選んだもの）や URL を定期的に見て、
  中身が変わっていたら取り込み直し、ウィジェットも描き直す
  - 間隔：しない／30 分／1 時間（既定）／3 時間／6 時間／12 時間／1 日。Wi-Fi のときだけ、にもできる
  - アプリを開いたとき（5 分以内は省く）と、手動（一覧の更新ボタン・各掲示物のメニュー・ビューアのメニュー）でも確認
  - URL は Google ドライブ・スプレッドシート・ドキュメント・スライドの共有リンクも使える（PDF として取り込む）。
    共有を「リンクを知っている全員」にしておく
- **アプリ本体の自動更新**：GitHub Releases の `update.json` を 1 日 1 回と、アプリを開いたときに確認。
  新しい版があれば一覧と設定の両方に案内が出て、その場で入れられる。通知を押すとそのまま更新が始まる。
  初回の「不明なアプリのインストール」の許可は、許可して戻ってくると自動で続きが進む。
  アプリ内でダウンロード → SHA-256・パッケージ名・版・署名を確かめて入れる

## 中身の持ち方
- 取り込んだファイルはアプリ内（`files/items/`）にコピーして持つ。元が消えても表示は残る
- 設定は `files/store.json`（掲示物・ウィジェットの設定・アプリの設定）
- 元を読む権限が取れなかったファイルは「取り込んだコピー」になり、自動更新しない

## 作り
- Kotlin ＋ Jetpack Compose。minSdk 26（Android 8.0）/ targetSdk 36
- ウィジェット：AppWidgetProvider ＋ RemoteViews。
  **ホームアプリが知らせる大きさ（OPTION_APPWIDGET_SIZES など）は実物と大きくずれることがある**（実機で確認）ので、形をそれに合わせた絵は作らない
  - 写真・PDF：文書そのものの形（余白なし）の絵を渡し、収め方は ImageView の scaleType（fitStart / fitCenter / fitEnd / centerCrop）に任せる。余りはウィジェットの背景の色
  - HTML：ページ全体を幅 w（ホームアプリが知らせる幅）で縦長に描き、高さ w/8 の帯に切って `files/widgets/<ID>/` に PNG で書き出す。
    ListView（RemoteViewsService = `StripService`）に並べ、帯の ImageView は adjustViewBounds で幅から高さを決める（ゆがまない）。
    タップは setPendingIntentTemplate（ビューアを開く）＋ 帯ごとの fill-in intent
  - 角の丸み：Android 12 以降はウィジェット全体をシステムと同じ丸みで切り抜く（*_rounded レイアウト）。それより前は丸めない
  - 描けなかったときは、前に描けた絵をそのまま残す（初めてのときだけ「表示できませんでした」）
- PDF：Android 標準の PdfRenderer。画像：BitmapFactory ＋ ExifInterface（向きの補正）
- HTML：WebView。ウィジェットの絵は画面に出さない WebView を中身の高さまで伸ばして描く（`WebView.enableSlowWholeDocumentDraw()` を App で呼ぶ。真っ白なら少し待って描き直す。1 回 40 秒まで）。
  設定画面の見本と一覧のサムネイルは、見えている所だけの 1 枚絵（`HtmlRenderer.render`）。
  状態の保存・復元は JavaScript（`HtmlRenderer.CAPTURE_JS` / `restoreJs`）。位置は「画面の上端にある要素」で覚えるので、幅が違っても同じ所が出る
- 定期処理：WorkManager
- パッケージ名：`io.github.barista9409.keijiban`（デバッグ版は `.debug` 付き。アプリ内更新はリリース版だけ）

## ビルド
```
./gradlew assembleDebug testDebugUnitTest
```

## リリース
1. GitHub の Actions →「Release」→「Run workflow」。`version`（例 `0.1.0`）と `notes`（変更点）を入れる
2. ワークフローがテスト → 署名付き APK を作り、Release `v<版>` を作る
   - versionCode は `主×10000＋副×100＋修正`（副・修正は 99 まで）
   - 置かれるファイル：`keijiban-<版>.apk`、`keijiban-<版>.apk.sha256`、`keijiban.apk`（いつも同じ名前）、`update.json`
   - 署名鍵の指紋が違うと止まる
3. アプリは `https://github.com/Barista9409/keijiban/releases/latest/download/update.json` を見て更新する
4. 最新版の直リンク：`https://github.com/Barista9409/keijiban/releases/latest/download/keijiban.apk`

必要な Secrets（Settings → Secrets and variables → Actions → Repository secrets）：
`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`

## ライセンス・外部データ
- AndroidX（Compose、Material3、WorkManager、ExifInterface ほか）、Kotlin コルーチン：Apache License 2.0
- テスト：JUnit 4（EPL 1.0）、org.json（パブリックドメイン。テストでだけ使う）
