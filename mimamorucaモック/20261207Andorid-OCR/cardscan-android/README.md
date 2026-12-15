# cardscan-android（クレジットカード読み取りサンプル / 技術検証）

病院向け決済アプリへの部品組み込みを前提とした、Android クレジットカード読み取りサンプルアプリです。

## 構成（Gradle マルチモジュール）

```text
cardscan-android/
├── cardscan/
│   ├── core/        … 純粋な Kotlin（JVM）モジュール（Android 非依存）
│   │                  番号抽出・Luhn・OCR補正・有効期限抽出・期限切れ判定・
│   │                  ブランド判定・複数フレーム確定・CardScanner インターフェース
│   ├── googlepay/   … Google Pay Payment Card Recognition API（play-services-wallet）実装（予備。設定で有効にしたときだけ使う）
│   └── mlkit/       … CameraX ＋ bundled ML Kit Text Recognition（端末内モデル）実装
└── sample-app/      … Jetpack Compose サンプルアプリ（CardScanner インターフェースのみに依存）
```

### 実装の隠蔽と選定順
- `:cardscan:googlepay` と `:cardscan:mlkit` の実装クラスはすべて `internal` です。外部に公開しているのは `GooglePayCardScannerFactory`・`MlKitCardScannerFactory` と `:cardscan:core` の `CardScanner` インターフェースのみです。
- どの実装を使うかは `sample-app` の `CardScannerFactory`（1 か所）で解決します。
- 標準は **ML Kit（CameraX）**。`CardScanConfig.googlePayEnabled = true` のときだけ、Google Pay が使えれば Google Pay、だめなら ML Kit。どちらも使えなければ手入力。
- Google Pay を標準にしない理由：Payment Card Recognition API は、Google Pay API の本番利用の承認（Google の審査）と、コンソールへの署名鍵の登録が要るため（下の「Google Pay を有効にする手順」）。

## 設定クラス（`CardScanConfig`）

読み取りの挙動に関する設定値は `:cardscan:core` の `CardScanConfig` に集約しています。

| 項目 | デフォルト値 | 説明 |
|---|---:|---|
| `requiredGroupVotes` | `3` | 番号を 4 桁ずつ読むとき、各グループに要る票（フレーム）の数 |
| `requiredConsecutiveMatches` | `3` | 前の方式（1 行まるごと）で、同じ番号が続いたら確定とするフレーム数。debug の比較用 |
| `manualEntryHintDelaySeconds` | `10` | ML Kit 読み取りで確定しない場合に手入力案内を表示するまでの秒数 |
| `lightHintDelaySeconds` | `5` | 確定しない場合に「ライトをつけて、カードを少し傾けてください」と案内するまでの秒数 |
| `numberBandTopFraction` / `numberBandBottomFraction` | `0.55` / `0.70` | 番号の帯の位置（カードの上からの割合）。切り出すときは、帯の高さの 1/4 を上下に足す |
| `bandPreprocessingEnabled` | `true` | 元の画像と、前処理した番号の帯を、フレームごとに交互に ML Kit に渡す |
| `localContrastStrength` | `1.0` | 前処理の強さ（局所のコントラスト）。`0` はグレー化だけ |
| `upscaleBandBelowHeightPx` | `96` | 帯の高さがこれより小さいとき、2 倍に拡大してから ML Kit に渡す |
| `googlePayEnabled` | `false` | Google Pay Payment Card Recognition API を使うか（下の手順を済ませてから `true` にする） |
| `minCardNumberLength` / `maxCardNumberLength` | `13` / `19` | 受け付けるカード番号の桁数範囲 |
| `googlePayEnvironment` | `PRODUCTION` | Google Pay Wallet API 環境（`PRODUCTION` / `TEST`） |
| `numberSearchMode` | `PER_LINE` | 番号の探し方。`ACROSS_LINES` は、行ごとに見つからないとき、続く 2〜4 行をつないで探す |

## 本番アプリへの組み込み方

1. `settings.gradle.kts` に `:cardscan:core`・`:cardscan:googlepay`・`:cardscan:mlkit` を追加します。
2. アプリ側の DI / Factory（1 か所のみ）で `GooglePayCardScannerFactory.create(context, config)` と `MlKitCardScannerFactory.create(context, config)` を生成し、`CardScannerSelector(..., googlePayEnabled = config.googlePayEnabled)` で利用する `CardScanner` を決定します（標準は ML Kit）。
3. 画面・ViewModel は `:cardscan:core` の `CardScanner` / `ScannedCard` / `CardScanResult` だけに依存させます。
4. カメラ権限（`Manifest.permission.CAMERA`）は `scanner.requiresCameraPermission == true`（ML Kit 利用時）のときだけ要求します。Google Pay API 利用時はアプリ側でカメラ権限を求めません。
5. 読み取り画面・確認画面の Activity には必ず `WindowManager.LayoutParams.FLAG_SECURE` を設定し、`ScannedCard` を永続化・ログ出力・`SavedStateHandle` 保存しないようにしてください。

## 差し替え方

- 別の OCR SDK や自社製モデルへ差し替える場合は、`:cardscan:core` の `CardScanner` インターフェースを実装した新しいモジュールを追加し、アプリ側の Factory（`CardScannerFactory`）の配線 1 か所だけを変更します。
- テストでは `CardScanner` の偽物実装（Fake）を Factory に渡すだけで、カメラや Google Play 開発者サービスなしに全画面遷移を自動検証できます。

## やっていないこと（本サンプルの対象外）

- 決済処理・オーソリ・トークン化・3Dセキュア遷移・決済代行会社 / サーバーへの送信
- セキュリティコード（CVC / CVV）のカメラ読み取り（手入力専用欄のみ提供・完了後に生値を即破棄）
- カード番号・有効期限・名義人・セキュリティコード・電話番号・カメラ画像の端末保存（SharedPreferences / DataStore / DB / ファイル / キャッシュ）
- 解析ツール・クラッシュ報告 SDK（Firebase 等）の導入

## 入力項目と読み取り仕様

| 項目 | Google Pay API | ML Kit（端末内 OCR） | 確認画面・手入力画面 |
|---|---|---|---|
| カード番号 | 読み取り可 | 読み取り可（4 桁ずつ多数決で組み立て、Luhn とブランドの桁数で確かめる） | 確認画面では全桁を表示し、直せる（コピー不可）。完了画面は下 4 桁のみ |
| 有効期限 | 読み取り可（カードにより返らない場合あり） | 読み取り可 | 必須・編集可（期限切れチェック） |
| カード名義人 | **仕様上返却なし**（確認画面で手入力） | ローマ字名義の補助読み取り可 | 必須・編集可（半角英字・大文字正規化） |
| セキュリティコード | カメラ読み取り不可 | カメラ読み取りしない | 必須・手入力専用（伏せ字、Amex 4 桁 / 他 3 桁） |
| 電話番号 | カメラ読み取り不可 | カメラ読み取りしない | 必須・手入力（0 始まり 10〜11 桁、3Dセキュア想定） |

## ML Kit での番号の読み方（2026-12-14 から）

1. **範囲を絞る**: ガイドの枠の中だけを解析します。番号の行が見つかったあとは、番号の少し上から枠の下まで（番号・有効期限・名義人がある帯）に絞ります。番号の行が 6 フレーム続けて見つからないと、枠全体に戻します（`NumberBandTracker`）。
2. **番号の帯の前処理（交互）**: 1 フレームおきに、番号の帯だけを切り出して前処理した画像を ML Kit に渡します（`CardImagePreprocessor`）。帯は、番号の行が見つかる前はカードの 55〜70%（設定）、見つかったあとはその行のまわりです。前処理は、グレー化 → 局所のコントラストを上げる（まわりの明るさ・ばらつきと比べて差を広げる。半径の大きいアンシャープマスクに近い）→ 帯が低ければ 2 倍に拡大。全体のコントラストを上げるだけにしないのは、背景の柄も一緒に濃くなるためです。元の画像と前処理した帯の結果は、同じ多数決に入ります。
3. **ライト**: 読み取り画面の右上に「ライトをつける」ボタン（ライトのある端末だけ）。5 秒読めないと「ライトをつけて、カードを少し傾けてください」と案内します。エンボスの番号は、光の当たる角度で読めるかが決まるためです。
4. **4 桁ずつ読む**: ML Kit の単語を横の行にまとめ（`NumberRowBuilder`）、行の数字の塊を 4-4-4-4・4-6-5（Amex）・4-6-4（Diners 14 桁）・4-4-4-4-3・区切りなしの型に当てはめます。塊ごとに、フレームをまたいで票を数えます（`CardNumberGroupVoter`）。一部の塊しか読めなかった行（例：前の 8 桁だけ）も、カードの上の横の位置から、どの塊かを決めて票を入れます。1 枚の画像で全桁を読めなくても組み立てられます。
5. **確かめて、おかしければやり直す**: すべての塊が 3 票以上で、2 位より多い値に決まったら、Luhn と、ブランドと桁数の組み合わせ（Amex は 15 桁、Mastercard は 16 桁など）で確かめます。おかしい番号なら、票を全部捨てて読み直します。
6. **名義人は待たない**: 名義人は最後に読めたものを使います。間違っていることがあるので、確認画面で直してもらいます。有効期限は、いちばん多く読めた値を使います。どちらも番号の確定を待たせません。
7. **確認画面で番号を直せる**: 読み違いがありうるので、確認画面では番号を全桁、カードと同じ区切りで表示し、直せるようにしています。直した番号も Luhn とブランドの桁数で確かめます。

### 帯を「探す」と「読む」に分ける方式（2026-12-15。debug の切り替えだけ。本番の既定は上の 1 のまま）

銀色の地のエンボスのカードでは、番号の上に ML Kit の四角が付くのが 4〜5 割のフレームだけで、上の 1 の帯（読めた行を追う）が別の行に乗って動きます。そこで、帯の決め方を 2 段に分けた方式を、デバッグ設定の「番号の帯の決め方」で選べるようにしました（`../docs/指示文_Android_2段読み_単体.md`、`../docs/指示文_Android_デバッグ.md` の 8）。

- **1 段目：探す**（`NumberBandLocator`）: 枠の中全体を 640×480 相当で読み、四角の位置と大きさ（文字は信用しない）を 15 フレーム分ためて、行ごとに点数を付けます（広がり・高さのそろい・かたまりの数・数字・エンボスの位置。期限と名義人は減点）。4 フレーム以上で基準を超えた行に、枠の左右いっぱいの帯を固定します。固定したら、四角のないフレームでは外しません。2 秒で固定できなければ、枠の高さの 50〜70%（ISO/IEC 7811 のエンボスの行）を仮の帯にします。
- **2 段目：読む**（`TwoStageFramePlanner`）: 解析を 1280×960 で受け取り、帯だけを元の解像度で切り出し、字の高さが 32px 未満なら拡大して読みます。前処理は今の交互のまま。帯の中の数字だけが票になります。固定中も 4 回に 1 回は枠の中全体を読み、帯の見張りと、名義人・期限の読み取りに使います。
- 基準の数字は `MlKitScanSettings.locator`（`LocatorSettings`）にあります。

## セキュリティ対策

- **画像フレーム非保存**: CameraX の `ImageProxy` は解析完了・例外・早期終了時に即座に `imageProxy.close()` を呼び出し、一切保存しません。
- **カード番号の非永続化・非ログ出力**: `ScannedCard` は `Parcelable` / `Serializable` を実装せず、`SavedStateHandle` や `Bundle` にも入れません。`toString()` は下 4 桁以外をマスクします。
- **ネットワーク権限なし**: `:cardscan:googlepay`・`:cardscan:mlkit`・`:sample-app` のマージ後マニフェストから `android.permission.INTERNET` を排除しています。ML Kit は bundled モデル（`com.google.mlkit:text-recognition`）を使用し、モデルダウンロードを行いません。
- **確認画面の番号表示**: 読み違いを直せるように、確認画面では番号を全桁表示します（2026-12-14 の依頼による変更。前は下 4 桁のみ）。`FLAG_SECURE` で画面の記録を防ぎ、入力欄のコピー・貼り付けのメニューは出しません。番号は ViewModel のメモリにだけあり、完了したら入力欄の値を消します。
- **画面保護・バックアップ無効**: 読み取り画面と確認画面に `FLAG_SECURE` を設定し、`android:allowBackup="false"` を指定しています。
- **R8 によるログ削除**: リリースビルドで R8（`isMinifyEnabled = true`）を有効化し、`android.util.Log` の呼び出しを削除するルールを含めています。

## デバッグの仕組み（debug ビルドだけ）

実機で読み取れない原因を、カメラ・OS（端末）・ライブラリ・解析の処理に切り分けるための仕組みです（`../docs/指示文_Android_デバッグ.md` の 3）。
`release` ビルドには入りません。`./gradlew :sample-app:verifyReleaseHasNoDebugTooling` で、release の APK に入っていないことを確かめます。

### 開始画面
- **読み取り方を選ぶ（Debug）**: 自動 / Google だけ / ML Kit だけ。端末ごとに、両方の経路を試せます（`ScannerMode`、`CardScannerFactory`）。

### ML Kit の読み取り画面
- 右上の **DEBUG** の表（1 秒ごとに更新。タップで開閉）: カメラの成否、プレビューと解析の解像度、回転、フレーム数・fps、`image == null` の数、ML Kit の成功・失敗と例外、解析の時間、まとまり・行・文字の数、番号の候補・桁数 OK・Luhn を通った数、連続の回数、今の設定。原因の候補になる状態は「⚠」で出ます。
- ML Kit の枠: 水色＝まとまり（TextBlock）、黄＝行（Line）、緑＝数字の塊、橙＝番号として使った行、桃＝解析した範囲。
- 表の「番号」の行: 数字の行の数、型（例 4-4-4-4）、塊ごとの票（例 2,2,1,2）、やり直しの回数。
- **OCRの文字(Debug)**: 直近のフレームの認識結果。数字は下 4 桁以外を `#` にします。テスト番号のカードで試すときだけ「数字をそのまま出す」にできます。
- **デバッグ設定(Debug)**: 次を切り替えます。変えるとカメラをつなぎ直します。設定はアプリを閉じるまでメモリにだけ残ります。

| 切り替え | 選べる値 | 確かめる仮説 |
|---|---|---|
| 解析の解像度 | 既定 / 1280×720 / 1920×1080 | H2 解像度 |
| 解析する範囲 | 枠の中→番号の帯（既定）/ 枠の中だけ / 画面全体（前の方式） | H9 背景の数字、速さ |
| 番号の読み方 | 4桁ずつ・多数決（既定）/ 1行まるごと（前の方式） | H4・H6 |
| 確定に要る票・フレーム数 | 設定どおり / 1 | H6 |
| 番号の帯の前処理 | 設定どおり（元の画像と交互）/ 前処理なし / 前処理だけ | 同じ色の文字・銀地のエンボス |
| 番号の帯の決め方 | 今の決め方（読めた行を追う、既定）/ 探す→読む（2段） | 帯が番号から外れる（銀地のエンボス）。2 段のときは、帯を状態で色分け（点線の山吹色＝仮、青＝固定）し、DEBUG の表に「2段:」の行（状態、固定までの秒数、外れた回数、帯の字の高さ、1 段目で番号の行に四角が付いた割合）が出ます |
| FLAG_SECURE | オン / オフ（記録用） | 画面の記録を残すため。既定はオン |

### 画像で確かめる（カメラを通さない）
デバッグ設定の画面の下にあります。今の設定（探し方・フレーム数）で、ML Kit と解析の処理だけを動かします。
- **テスト画像: 印字 / エンボス風 / 2行**: 公開テスト番号 `4111 1111 1111 1111` を描いた画像を、メモリの中だけで作ります。
- **画像を選択**: 端末の中の画像を使います（テスト番号を印刷したカードの写真など）。
- 結果に、まとまり・行・候補・Luhn の数と、マスクした OCR の文字が出ます。読めたときは「この結果で確認画面へ進む」が出ます。
- 見方: 画像なら読める → カメラ側（解像度・ピント・回転）。画像でも読めない → ML Kit か解析の処理。

### ログ
タグは `CardScanDebug` だけです。番号・OCR の文字は出しません（数とエラーだけ）。

```bash
adb logcat -c
adb logcat -s CardScanDebug
```

- 起動時に 1 回: `[device]` 機種、Android の版、API、ABI、ページサイズ、Google Play 開発者サービスの版、ML Kit・CameraX・play-services-wallet の版。
- `[googlepay]`: Google Play 開発者サービスの状態、`getPaymentCardRecognitionIntent` の成否と例外。
- `[sample]`: 選ばれた読み取り方と、読み取りの結果の種類。
- `summary ...`: 読み取り画面を開いている間、1 秒に 1 行。DEBUG の表と同じ中身です。

### ログを出すファイル
`android.util.Log` を使ってよいのは、次の debug 用のファイルだけです（`SecurityStaticVerificationTest` で確かめています）。
`cardscan/mlkit/src/debug/.../CardScanDebugLog.kt`、`cardscan/googlepay/src/debug/.../GooglePayDebugLog.kt`、`sample-app/src/debug/.../SampleDebug.kt`。
release 用の同じ名前のファイルは、何もしません。

## ビルド・テスト実行方法

```bash
# ユニットテスト・Robolectric UIテスト・セキュリティ静的チェック
# （:cardscan:mlkit は release のユニットテストも動きます）
./gradlew test

# release の APK に debug の仕組みが入っていないことの確認
./gradlew :sample-app:verifyReleaseHasNoDebugTooling

# デバッグ APK / リリース APK（R8 有効）のビルド
./gradlew assembleDebug assembleRelease

# 実機またはエミュレーターでの計測テスト（ML Kit 実画像 OCR・FLAG_SECURE）
./gradlew connectedDebugAndroidTest
```

別の場所でビルドしたフォルダをコピーしてきたときは、`DexingNoClasspathTransform ... is located outside the root directory` で失敗します。`./gradlew clean` をしてからビルドしてください。

## Google Pay を有効にする手順

Payment Card Recognition API は、初期値では使いません（`googlePayEnabled = false`）。使うときは、次を済ませてから有効にします。

1. **Google Pay & Wallet Console** で、Google Pay API の本番利用を申請し、承認を受ける（Google の審査あり。決済に Google Pay を使わないアプリが承認されるかは、公式に書かれていない）。
2. コンソールに、リリースに使う**署名鍵**（アプリの署名証明書の SHA-256 など、コンソールの指示どおり）を登録する。Play App Signing を使う場合は、Google Play の署名鍵を登録する。
3. `CardScanConfig(googlePayEnabled = true, googlePayEnvironment = GooglePayEnvironment.PRODUCTION)` にする。`PRODUCTION` は `WalletConstants.ENVIRONMENT_PRODUCTION` に対応します（`TEST` は `ENVIRONMENT_TEST`）。
4. 実機で、Google の読み取り画面が開くか、日本の端末・アカウントで使えるかを確かめる（下の「実機で確かめる項目」の 1）。

- Google アカウントがない端末では、`ApiException: 5 No valid account` で使えず、ML Kit に切り替わります（debug のログ `[googlepay]` で分かります）。
- debug のビルドでは、開始画面の「読み取り方を選ぶ（Debug）」の「Google だけ」で、設定に関係なく試せます。

## 実機で確かめる項目

自動テストでは確かめられない以下の観点は、実機で検証してください。
（※実在のカードを使う際は、番号が写ったスクリーンショット・動画を残さず、記録には下 4 桁のみを記載してください。）

### 1. Google Pay Payment Card Recognition API（`googlePayEnabled = true` にしたときだけ。Google の承認のあと）
- **日本で使えるか**: 日本の端末・日本の Google アカウントで、Payment Card Recognition API の読み取り画面が開くこと。
- **使えないときのフォールバック**: Google Play 開発者サービス非対応・無効端末などで ML Kit に切り替わること。
- **有効期限の有無**: API から有効期限が返るか。返らないカードの場合、確認画面で有効期限の入力を求められること。

### 2. 実カードでの読み取り精度（Google Pay / ML Kit 両方）
- エンボス加工カード、フラット印字カード、裏面番号カード、ナンバーレスカード（手入力への導線）
- 各ブランド（Visa・Mastercard・JCB・Amex・Diners）
- 環境条件：明所・暗所（病室の夜間想定）・逆光・蛍光灯の反射・背景（白いシーツ／柄布／手持ち）・角度・距離・手ぶれ
- 読み取り所要時間（目安 5 秒以内）および誤確定率（20 回以上試行して誤った番号で確定しないか）
- 銀色の地のエンボス・同じ色の文字のカード：前処理あり・なし（デバッグ設定の「番号の帯の前処理」）、ライトあり・なしで、読めるまでの秒数と誤確定の回数を比べる
- ライトの ON／OFF のボタン、5 秒での「ライトをつけて、カードを少し傾けてください」の案内

### 3. 端末・OS・割り込み
- Android 9（minSdk 28）および最新 OS、複数メーカー（Pixel・Galaxy・AQUOS・arrows 等）、低メモリ端末での性能
- カメラ権限（初回許可・拒否・今回のみ・設定からの取り消し）
- バックグラウンド遷移後の復帰、着信・通知割り込み、画面回転・分割画面、省電力モード

### 4. セキュリティ実機確認
- 最近使ったアプリ一覧で画面内容が隠れること、スクリーンショット・画面収録・キャストで写らないこと（`FLAG_SECURE`）
- Network Inspector / プロキシでアプリからの通信が一切発生しないこと（Google Play 開発者サービス自身の挙動とは分けて確認）
- `adb logcat` に下 4 桁以外の番号が出力されていないこと
- `adb shell run-as` でアプリ領域にカード番号・画像ファイルが残っていないこと
- `allowBackup="false"` によりバックアップ対象外であること、確認画面の番号をコピーできないこと

### 5. 使いやすさ（高齢の方の利用想定）
- ガイド枠と案内文の分かりやすさ、端末の文字・表示サイズ最大時のレイアウト崩れの有無
- TalkBack による読み上げ、10 秒未確定時の手入力案内、Google Pay 画面からの戻りやすさ
