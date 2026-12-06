# 作業ルール
- 日本語で書く（コメント・画面の文言・ドキュメント）
- このリポジトリは**公開**。個人情報（名前・メールアドレス・学校名・貼っている書類の中身など）や署名鍵をコード・テスト・画像・コミットに入れない
- 署名鍵とパスワードは GitHub Secrets にだけ置く。控えは非公開の Keywords リポジトリ（`apps/keijiban/README.md`、`SECRETS.md`）
- パッケージ名 `io.github.barista9409.keijiban` と署名鍵は変えない（変えると入っているアプリを更新できなくなる）
- 変更したら `./gradlew assembleDebug testDebugUnitTest` が通ることを確かめる
- 仕様や決めごとが変わったら README.md を更新する
