# カード読み取りサンプル（Android）作り直し用の仕様書

この文書だけで、今のサンプルアプリ（本番の設定）と同じものを作れるように書く。2026-12-15 時点のソースから起こした。

- 作るのは **release で動く部分だけ**。デバッグ用の画面・設定・試作（浮き出し文字の前処理など）は作らない（11 に一覧）。
- 数値（しきい値・比率）は、今のアプリと同じ値をそのまま使う。
- 「〜する」と書いたことは必ず守る。「例」と書いたことは同じでなくてよい。

---

## 1. 目的と範囲

- カメラでクレジットカードの表面を写し、**カード番号・有効期限・名義人**を端末の中だけで読み取る。
- 読み取った内容を確認画面に出し、利用者が直せるようにする。セキュリティコードと電話番号は手で入れる。
- 読めないときは手入力に進む。
- 決済・トークン化・サーバー送信・端末への保存はしない（技術検証用のサンプル）。
- **銀の浮き出し文字（エンボス）は対応しない。** 読めなければ手入力で対応する。

## 2. 守ること（セキュリティ）

1. 画面は `FLAG_SECURE` を付ける（スクリーンショット禁止、最近使ったアプリの画面に出さない）。メインの Activity とカメラの Activity の両方。
2. INTERNET 権限を持たない。ML Kit が持ち込む権限も、マニフェストで `tools:node="remove"` で消す。
3. カメラの画像・切り出した画像は保存しない。使い終わったらすぐ `recycle()` する。カメラのバッファ（ImageProxy）は、画像をメモリにコピーしたらすぐ閉じる。
4. カード番号・期限・名義・セキュリティコード・電話番号を、ログ・ファイル・クリップボード・Intent の extra・SavedState に入れない。
5. カードの情報を持つクラスは Parcelable / Serializable にしない。`toString()` では番号を下 4 桁以外 `*` にし、名義は「あるかどうか」だけを出す。
6. `android:allowBackup="false"`、`android:fullBackupContent="false"`。
7. Luhn の確認を外さない。足りない数字を推測して埋めない。
8. テストに使う番号は公開のテスト番号だけ：4111 1111 1111 1111、5555 5555 5555 4444、3782 822463 10005、3056 930902 5904。

## 3. 開発環境とモジュール

| 項目 | 値 |
|---|---|
| 言語 | Kotlin 2.2.10（JVM 17） |
| ビルド | Gradle（Kotlin DSL）、AGP 9.1.1、バージョンカタログ |
| SDK | compileSdk 36、minSdk 28 |
| 画面 | Jetpack Compose（BOM 2025.12.01）、Material 3 |
| カメラ | CameraX 1.5.3（core、camera2、lifecycle、view） |
| 文字認識 | ML Kit Text Recognition 16.0.1（**bundled**：`com.google.mlkit:text-recognition`。モデルを端末に同梱し、ダウンロードしない。ラテン文字用） |
| その他 | kotlinx-coroutines 1.10.2、activity-compose 1.11.0、lifecycle 2.9.4、core-ktx 1.17.0、guava 33.4.0-android（CameraX の ListenableFuture 用） |
| テスト | JUnit 4.13.2、Robolectric 4.16.1、kotlinx-coroutines-test、androidx.test |

モジュール：

| モジュール | 種類 | 内容 | 依存 |
|---|---|---|---|
| `:cardscan:core` | Kotlin/JVM ライブラリ（Android に依存しない） | データ型、Luhn、ブランド、番号・期限・名義の取り出し、4 桁ずつの多数決 | なし |
| `:cardscan:mlkit` | Android ライブラリ | カメラ画面、ML Kit 呼び出し、画像の切り出し・前処理 | `api(:cardscan:core)` |
| `:cardscan:googlepay` | Android ライブラリ | Google Pay のカード読み取り（**既定でオフ。作り直しでは省略してよい**。12 を参照） | `:cardscan:core` |
| `:sample-app` | Android アプリ | 画面の流れ（開始・確認・手入力・完了） | 上の 3 つ |

パッケージ：`com.mimamoruca.cardscan.core` / `.mlkit` / `.googlepay` / `.sample`。アプリ名（`app_name`）は「カード読み取りサンプル」。

`:cardscan:mlkit` の公開 API は `MlKitCardScannerFactory` だけにし、ほかは `internal` にする。

---

## 4. `:cardscan:core` の仕様

### 4.1 データ型

```kotlin
enum class CardScannerMethod { GOOGLE_PAY, ML_KIT, MANUAL_ENTRY }
enum class ManualEntryReason { USER_SELECTED, SCANNER_UNAVAILABLE, CAMERA_PERMISSION_DENIED, TIMEOUT }
enum class CardScanError { API_UNAVAILABLE, CAMERA_UNAVAILABLE, INVALID_HOST, SCAN_FAILED }

sealed interface CardScanResult {
    data class Success(val card: ScannedCard) : CardScanResult
    data object Cancelled : CardScanResult
    data class ManualEntryRequested(val reason: ManualEntryReason) : CardScanResult
    data class Error(val error: CardScanError) : CardScanResult
}

interface CardScanHost { val platformHost: Any }   // Android では ComponentActivity を包む

interface CardScanner {
    val method: CardScannerMethod
    val requiresCameraPermission: Boolean
    suspend fun isAvailable(): Boolean
    suspend fun scan(host: CardScanHost): CardScanResult
}
```

- `ManualEntryFallbackScanner`：method = MANUAL_ENTRY、カメラ権限は不要、いつも使える。`scan` は `ManualEntryRequested(SCANNER_UNAVAILABLE)` を返す。
- `CardScannerSelector(googlePay, mlKit, manual, googlePayEnabled=false)`：`select()` は、(1) googlePayEnabled で Google Pay が使える → Google Pay、(2) ML Kit が使える → ML Kit、(3) それ以外 → 手入力。

**ScannedCard**（Parcelable / Serializable にしない）

```kotlin
data class ScannedCard(val number: String, val expiryDate: ExpiryDate?, val brand: CardBrand, val cardholderName: String? = null)
```

- `last4`：下 4 桁。
- `maskedNumber`：数字だけを取り出し、下 4 桁以外を `*` にして、**右から** 4 文字ずつ空白で区切る（例：16 桁 → `**** **** **** 1111`、15 桁 → `*** **** **** 0005`）。4 桁以下はそのまま。
- `toString()`：`ScannedCard(number=<masked>, expiryDate=MM/YY, brand=VISA, hasCardholderName=true)`。

**ExpiryDate**（month 1..12、year 2000..2099。範囲外は例外）

- `isExpired(clock)`：今月より前なら true。今月は有効。
- `toFormattedMmYy()`：`"12/28"`。
- `parseUserInput(s)`：正規表現 `^\s*(\d{2})\s*[/\-]?\s*(\d{2}|\d{4})\s*$`。年が 2 桁なら 2000 を足す。月 1..12、年 2000..2099 以外は null。

**CardBrand** と表示名：VISA「Visa」、MASTERCARD「Mastercard」、JCB「JCB」、AMEX「American Express」、DINERS「Diners Club」、UNKNOWN「不明」。

**CardBrandDetector.detect(number)**（数字だけで判定。上から順に）

1. `4` で始まる → VISA
2. 先頭 2 桁が 34 または 37 → AMEX
3. 先頭 4 桁が 3528〜3589 → JCB
4. 先頭 2 桁が 51〜55、または先頭 4 桁が 2221〜2720 → MASTERCARD
5. 先頭 3 桁が 300〜305、先頭 4 桁が 3095、先頭 2 桁が 36・38・39 → DINERS
6. それ以外 → UNKNOWN

**LuhnValidator.isValid(digits)**：空、または数字以外を含めば false。右から 1 つおきに 2 倍し、9 を超えたら 9 を引く。合計が 10 で割り切れれば true。

**番号として正しいか**（`isPlausibleCardNumber`）：13〜19 桁で Luhn が通り、さらにブランドの桁数が合う。

| ブランド | 桁数 |
|---|---|
| AMEX | 15 |
| MASTERCARD | 16 |
| VISA | 13・16・19 |
| JCB | 16〜19 |
| DINERS | 14〜19 |
| UNKNOWN | 13〜19 ならよい |

### 4.2 設定（CardScanConfig）

| 項目 | 既定値 | 意味 |
|---|---|---|
| requiredConsecutiveMatches | 3 | （1 行まるごと方式用。本番では使わない） |
| requiredGroupVotes | 3 | 4 桁の組 1 つが確定するのに必要な票 |
| manualEntryHintDelaySeconds | 10 | 手入力の案内を出すまでの秒 |
| lightHintDelaySeconds | 5 | ライトの案内を出すまでの秒 |
| minCardNumberLength / max | 13 / 19 | 番号の桁数の範囲（13 ≦ min ≦ max ≦ 19） |
| googlePayEnabled | false | Google Pay を使うか |
| numberBandTopFraction / Bottom | 0.55 / 0.70 | 番号の帯（カードの高さに対する上端・下端の割合） |
| bandPreprocessingEnabled | true | 前処理した帯を交互に読むか |
| localContrastStrength | 1.0 | 局所コントラストの強さ |
| upscaleBandBelowHeightPx | 96 | 帯の高さがこれ未満なら 2 倍に拡大 |
| keepNumberLayout | false | （本番ではオフ。4.4 の「型を保つ」は作らなくてよい） |

範囲外の値は `require` で例外にする（票・回数は 1 以上、秒は 0 以上、帯は 0 ≦ 上 < 下 ≦ 1、強さ ≧ 0）。

### 4.3 文字の直し（OCR のよくある読み違い）

4 桁の組の 1 語（`correctToken`）：

1. 前後の空白と `. , : ;` を取る。空、または 19 文字より長ければ null。
2. 本物の数字が半分未満なら null。
3. 1 文字ずつ置き換える：`O o D Q`→0、`I l | i`→1、`S s`→5、`B`→8、`Z z`→2、`G`→6。数字と、この表にない文字が 1 つでもあれば null。

### 4.4 4 桁ずつの多数決（CardNumberGroupVoter）— 本番の番号の読み方

**考え方**：1 フレームで番号の全桁を正しく読めなくても、組ごとに票を集めて番号を組み立てる。フレーム 1 で 1〜3 組目、フレーム 2 で 4 組目、のように集めてよい。

**型（レイアウト）**：

| 型 | 例 |
|---|---|
| 4-4-4-4 | Visa、Mastercard、JCB、16 桁の Diners |
| 4-6-5 | American Express |
| 4-6-4 | 14 桁の Diners |
| 4-4-4-4-3 | 19 桁 |
| 13〜19 桁の 1 語 | 区切りのない番号 |

**入力**：1 フレームごとに「行」のリスト。行 = 左から右の語（文字列）と、各語の横の中心位置（カードの左端 0〜右端 1。分からなければ無し）。

**1 フレームの処理**：

1. 確定済みなら何もしない。
2. 各行を型に当てはめる（**全体一致**）。
   - 語を 4.3 で直し、直せない語は捨てる。
   - 語の数と組の数が同じ型だけを見る。桁数が合う組を数える。
   - 組が 3 つ以上の型では、桁数の違う組が 1 つまでなら認める（その組は票なし）。1 語の型では認めない。
   - 全部の組が合った型があればそれ。なければ「くっついた語」を試し、それもなければ 1 組違いを認めた型。
   - **くっついた語**：「41111111」「1111」「1111」のように、1 語が組を丸ごといくつか含む場合。語の数より組が多い型で、桁数の合計が同じで、語の切れ目がすべて組の切れ目に重なるときだけ、組の切れ目で分ける。
3. 全体一致した行のうち、合った組が多い行（同じなら桁が多い行）を 1 行だけ使う。ほかの数字（電話番号など）は混ぜない。
4. 全体一致した行がなければ、**一部の行**を位置で置く。
   - 位置が分かる行で、直せた語が 2 つ以上あるときだけ。
   - 見る型の順番：前回の型 → 上の型の表の順。組の数が語の数より多い型だけを見る。
   - 各組の「いつもの中心位置」：桁を均等に並べ、組の間を 1 桁分あけ、カード幅の 0.08〜0.92 に収める。単位数 = 桁の合計 + (組の数 − 1)。組 i の中心 = 0.08 + 0.84 × (その組の始まり + 桁数/2) / 単位数。
   - 各語を、中心がいちばん近い組に置く。次の条件を 1 つでも破ったら、その型は不可。
     - 左から順に、前の語より右の組であること
     - 語の桁数がその組の桁数と同じであること
     - 組の中心との距離が、組どうしの最小間隔 × 0.5 以内であること
   - 置けた組だけに票を入れる。置けない組は空のままにする（推測しない）。
   - 一部の行が複数あれば、桁が多い行を使う。
5. 使う行の組に票を 1 つずつ入れる。票は **型ごとに別に** 持つ（型が変わっても前の型の票は消さない）。全体一致で桁数が違った組は、「桁数ちがい」を 1 つ数える（票なし）。
6. 今の型を、今回使った型にする（本番は、すぐ切り替える）。
7. 今の型の全部の組で「1 位の読みが 3 票以上、かつ 2 位より多い」なら、組をつないで番号にする。
8. 番号を確かめる。
   - Luhn が通らない → 理由 LUHN。全部の票を捨てて最初から（やり直し回数 +1）。
   - ブランドの桁数が合わない → 理由 BRAND_LENGTH。同じく捨てる。
   - 通れば確定。
9. 結果：集めている途中（使った行の番号）／確定（番号、使った行）／却下（理由、使った行）。

`reset()` で、票・型・確定状態を全部消す。

### 4.5 期限の取り出し（ExpiryDateExtractor）

- 日付の形：正規表現 `(?<![0-9/\-])([0-9OoDQIl|SB]{2})\s*[/\-]\s*([0-9OoDQIl|SB]{4}|[0-9OoDQIl|SB]{2})(?![0-9/\-])`（MM/YY、MM/YYYY、MM-YY、MM-YYYY）。
- 文字の直しは **日付の中だけ**：`O o D Q`→0、`I l |`→1、`S`→5、`B`→8。本物の数字が 1 つもない語は使わない。月 1..12、年 2000..2099 だけ。
- ラベル（大文字・小文字は区別しない）
  - 期限のラベル：`VALID THRU / THROUGH / TO / UNTIL`、`GOOD THRU / THROUGH`、`THRU`、`EXPIRY / EXPIRES / EXPIRATION`、`EXP`、`END`、`有効期限`
  - ほかのラベル：`MEMBER SINCE`、`SINCE`、`VALID FROM`、`FROM`、`ISSUE / ISSUED / ISSUES / ISSUE DATE`、`発行`、`入会`
- 各日付のラベル：同じ行で日付より前にある最後のラベル。なければ、上の行の最後のラベル。
  - 期限のラベル → 候補にする
  - ほかのラベル → 使わない
  - ラベルなし → ラベルなしの候補にする
- 期限のラベルの候補があればその中から、なければラベルなしの候補から、**いちばん新しい日付**を返す。なければ null。
- 期限切れかどうかは、ここでは見ない（確認画面で見る）。

### 4.6 名義の取り出し（CardholderNameExtractor）

テキストを行に分けて、各行を次のとおり見る。

1. 前後の空白を取り、空白の続きを 1 つにする。
2. 長さが 4〜40 文字、かつ `^[A-Za-z][A-Za-z .'-]{2,39}$` に合う。
3. 空白で分けた語が 2〜4 個。2 文字以上の英字を持つ語が 1 つ以上ある。
4. どの語も（前後の `. - '` を取って大文字にしたとき）空でなく、次の除外語でない：
   VISA, MASTERCARD, MASTER, CARD, JCB, AMERICAN, EXPRESS, AMEX, DINERS, CLUB, DISCOVER, UNIONPAY, DEBIT, CREDIT, PREPAID, PLATINUM, GOLD, CLASSIC, BUSINESS, CORPORATE, VALID, THRU, THROUGH, FROM, GOOD, EXP, EXPIRES, EXPIRY, END, MONTH, YEAR, MEMBER, SINCE, BANK, SAMPLE, TEST, INTERNATIONAL, WORLD, ELECTRONIC, USE, ONLY, AUTHORIZED, SIGNATURE, NOT, TRANSFERABLE, SECURITY, CODE, CVV, CVC, TEL, PHONE, CUSTOMER, SERVICE, CALL, TOLL, FREE, PAY, QUICPAY, TOUCH
5. 合った行を大文字にして候補にする。**最後の候補**（カードの下のほう）を返す。名義は確認画面で直せる。

### 4.7 期限・名義を集める（CardDetailsCollector、requiredFrames = 2）

- 期限：フレームごとに読めた値を数える。同じ値が 2 回以上で、ほかの値より多くなったら「確定」にし、以後は上書きしない。確定前は、回数がいちばん多い値（同じならより新しい日付）を使う。
- 名義：同じく数える。確定前は、回数がいちばん多い値（同じなら最後に読めた値）を使う。
- 番号の確定を待たせない（番号が確定した時点の値を使う）。`reset()` で全部消す。

### 4.8 入力の確かめ（CardInputValidator）

- 名義の正規化：前後の空白を取る、空白の続きを 1 つにする、大文字にする。
- 名義が正しい：正規化して 2〜50 文字、`^[A-Za-z][A-Za-z .'-]{0,49}$`、英字が 2 文字以上。
- セキュリティコードの桁数：AMEX 4、UNKNOWN 3〜4、ほか 3。数字だけ。
- 電話番号：数字・`-`・空白だけ。数字が 10〜11 桁で `0` から始まる。
- 電話番号の隠し方：下 4 桁以外を `*`（4 桁以下なら全部 `*`）。

### 4.9 画面・ログ用の数字隠し（SensitiveTextMasker）

数字のまとまり（数字が 1 つの空白か `-` でつながったもの、正規表現 `[0-9](?:[ \-]?[0-9])*`）ごとに、下 4 桁以外の数字を `#` にする。4 桁以下のまとまり（`12/28` の各部分など）はそのまま。

---

## 5. `:cardscan:mlkit` の仕様

### 5.1 入口

- `object MlKitCardScannerFactory { fun create(context, config = CardScanConfig()): CardScanner }`。
- `isAvailable()`：`PackageManager.FEATURE_CAMERA_ANY` があるか。例外なら false。
- `requiresCameraPermission = true`。
- `scan(host)`：
  1. host が `ComponentActivity` でなければ `Error(INVALID_HOST)`。
  2. メモリだけのセッション（UUID → 設定と `CompletableDeferred<CardScanResult>`）を作る。
  3. `MlKitScanActivity` を、extra にセッション ID **だけ**を入れて開く（カード情報は Intent に入れない）。
  4. 結果を待って返し、最後にセッションを消す。
- Activity が結果を出さずに終わったら（回転などの作り直しを除く）、`Cancelled` にする。結果は 1 回だけ出す。

マニフェスト（`:cardscan:mlkit`）：CAMERA 権限、`android.hardware.camera` は required=false、INTERNET を remove、`MlKitScanActivity` は exported=false、launchMode=singleTop。

### 5.2 カメラ

- 背面カメラ（`CameraSelector.DEFAULT_BACK_CAMERA`）。Preview と ImageAnalysis を Lifecycle に bind する。
- ImageAnalysis
  - `STRATEGY_KEEP_ONLY_LATEST`（古いフレームはためない）
  - 出力形式 `RGBA_8888`
  - 解像度 640×480 を希望（`ResolutionStrategy(640×480, FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)`）
  - アスペクト比 4:3（`RATIO_4_3_FALLBACK_AUTO_STRATEGY`）
- Preview も **同じ 4:3** にする（画面の枠と解析画像の位置を合わせるため）。PreviewView は `COMPATIBLE`、拡大は既定の FILL_CENTER。
- 解析は 1 本のスレッド（single thread executor）で行う。番号が確定したら、来たフレームはすぐ閉じる。
- 画面を閉じるとき：analyzer を外し、ML Kit の recognizer を close し、executor を止める。
- カメラが起動できなければ、枠の中に「カメラを起動できませんでした。\n下の「手で入力する」からご入力ください。」と出す。

### 5.3 枠と座標

- 画面の枠：横幅いっぱい、縦横比 1.586（ID-1 カード 85.60 × 53.98 mm）。枠の位置（画面のピクセル）を、レイアウトのたびに覚える。
- 画面 → 画像の変換（FILL_CENTER）：
  - scale = max(画面幅/画像幅, 画面高/画像高)
  - offset = (画面 − 画像 × scale) / 2
  - 画像の座標 = (画面の座標 − offset) / scale
- 画像は **回転を直した向き**（rotationDegrees 適用後）で考える。
- **枠の領域**：枠を画像の座標に直し、上下左右に枠の大きさの 8% を足し、画像の中に収める。幅か高さが 32px 未満なら「分からない」。
- **カードの箱**：同じく、ただし 8% を足さない（4.4 の位置 0〜1 の基準）。

### 5.4 フレームごとに読む場所（本番）

フレームに 0, 1, 2, … と番号を付ける。

- **偶数のフレーム（元の画像）**：番号の帯（5.6）があればその帯、なければ枠の領域を読む。どちらもなければ画像全体を読む。
- **奇数のフレーム（前処理）**：`bandPreprocessingEnabled` のときだけ。読む細い帯は、次のどちらか。
  - 前に番号の行が見つかっていれば：左右はカードの箱の左右（箱がなければ行の左右に行の幅の 10% を足す）、上下は行の上下に行の高さの 60% を足す。
  - 見つかっていなければ：カードの箱の高さの 55%〜70%（4.2）に、その帯の高さの 25% を上下に足す。
  - 帯が作れなければ、元の画像のフレームとして読む。

### 5.5 画像の切り出しと ML Kit

1. ImageProxy を Bitmap にする（`toBitmap()`）。
2. 回転を直した向きの領域を、元のバッファの向きの領域に直して切り出す。同時に rotationDegrees だけ回す（90 度ちょうどのときは、なめらかにする処理なし）。
3. ImageProxy をすぐ閉じる。
4. 前処理のフレームなら 5.7 を行う。
5. `InputImage.fromBitmap(画像, 0)` で ML Kit（`TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)`、1 つを使い回す）に渡す。
6. 結果の文字の箱を、拡大を戻し（÷ 拡大率）、切り出しの左上を足して、回転を直した画像の座標に直す。
7. 失敗しても止めない（次のフレームへ）。使った Bitmap はすべて recycle する。

### 5.6 番号の帯を追う（NumberBandTracker、最大 6 回の見落とし）

- 番号の行が見つかったら（4.4 で使った行の箱）：
  - 帯の上 = 行の上 − 行の高さ × 1.0（枠の領域の上より上にはしない）
  - 帯の下 = 枠の領域の下（枠がなければ行の下 + 行の高さ × 6）
  - 帯の左右 = 枠の領域の左右（枠がなければ行の左右に行の幅の 10% を足す）
  - 見落としの数を 0 にし、行の箱を覚える。
- 見つからなかったら：帯があるときだけ見落としを +1 する。6 回になったら帯と行を消す（枠全体に戻る）。

### 5.7 前処理（局所コントラスト）

1. グレーにする：(R×299 + G×587 + B×114) / 1000。
2. 局所コントラスト：
   - 半径 r = max(8, 画像の高さ / 4)。
   - 各画素の (2r+1)² の範囲（画像の端で切る）で、平均 m と標準偏差 s を求める（積分画像を使う）。
   - 値 = 128 + 強さ × 48 × (v − m) / max(s, 6)。四捨五入して 0〜255 に収める。
   - 強さが 0 以下なら、グレーのまま。
3. グレーの画像（ARGB）に戻す。
4. 高さが 96px 未満なら、2 倍に拡大する（バイリニア）。

### 5.8 1 フレームの結果の扱い（メインスレッド）

1. 確定済みなら何もしない。
2. **行を作る**（NumberRowBuilder）
   1. ML Kit の element（語）を全部取り出す。
   2. 4.3 で直せる語だけを残す（高さ 0 は捨てる）。
   3. 縦の中心で並べ、同じ行に入れる。条件は「行の中心との差 ≦ max(行の平均の高さ, 語の高さ) × 0.5」。最初に合った行に入れ、どの行にも合わなければ新しい行にする。
   4. 各行の語を左から並べる。行の箱は、語の箱を全部囲む箱。
3. 各語の横の中心を、カードの箱の左端 0〜右端 1 に直す（カードの箱が分からなければ位置なし）。
4. 期限・名義：そのフレームの全文から 4.5・4.6 で取り出し、4.7 に渡す（前処理のフレームも含む）。
5. 行を 4.4 に渡す。
6. 番号が確定したら `ScannedCard(番号、4.7 の期限、ブランド、4.7 の名義)` を作り、1 回だけ Activity に返す（`Success`）。
7. 4.4 で使った行があれば 5.6 に「見つかった」、なければ「見落とし」を伝える。

### 5.9 カメラの画面

上から順に。全体に半透明の黒（`#66000000`）をかけ、安全領域の内側に余白 20dp。

- **上の段**：
  - 左に「戻る」（白い枠線のボタン、高さ 48dp）。押すと `Cancelled`。
  - ライトがある端末だけ、右にライトのボタン。
    - 消えているとき：「ライトをつける」（白い枠線）
    - ついているとき：「ライトを消す」（背景 `#FDE68A`、文字 `#111827`）
- **中央**：
  - 「カードを枠に合わせてください」（白、20sp、太字）
  - 枠：緑 `#4ADE80`、線の太さ 3dp、角丸 16dp。読み上げの説明は「カード読み取りガイド枠。カードの表面または番号の印字面を枠内に合わせてください。」
  - 枠の下に「番号・有効期限・名義人を自動で読み取ります\n名義人は確認画面で直せます（セキュリティコードは読み取りません）」（14sp）
- **下の段**：
  - 5 秒たっても確定していなければ、水色のカード（`#E0F2FE`、文字 `#0C4A6E`、太字 16sp）を出す。
    - ライトがある端末：「読み取れないときは、ライトをつけて、カードを少し傾けてください」
    - ない端末：「読み取れないときは、明るい場所で、カードを少し傾けてください」
  - 10 秒たっても確定していなければ、黄色のカード（`#FEF3C7`、文字 `#78350F`）を出す。
    - 文：「うまく読み取れない場合は、手で入力できます」
    - ボタン：「手で入力するへ進む」。押すと `ManualEntryRequested(TIMEOUT)`。
  - いつも出すボタン：「手で入力する」（白、高さ 52dp、18sp）。押すと `ManualEntryRequested(USER_SELECTED)`。

---

## 6. `:sample-app` の仕様

### 6.1 起動

- `MainActivity`：`FLAG_SECURE` を付ける。`CardScanConfig()` を作る。
- スキャナーを用意する：Google Pay（省略可）、ML Kit、手入力。`CardScannerSelector` で選ぶ（googlePayEnabled = false なので、ふつうは ML Kit）。
- 画面の状態は ViewModel の StateFlow に持つ。**メモリだけ**で、保存しない。
- テーマは Material 3 の既定でよい（`Theme.Material.Light.NoActionBar`）。

### 6.2 画面と流れ

```
開始 ──「カメラでカードを読み取る」──> カメラ（5.9）
  │                                    ├ 確定 ──────────> 確認
  │                                    ├ 戻る ──────────> 開始（「読み取りをキャンセルしました」）
  │                                    └ 手で入力する ──> 手入力
  └─「手で入力する」──> 手入力 ──「確認画面へ進む」──> 確認 ──「この内容で確定する」──> 完了
```

**カメラの権限**：選んだスキャナーが権限を要るときだけ求める。

- 拒否されたら手入力へ。案内は「カメラの権限が許可されませんでした。カード情報を手で入力してください。」
- 手入力のスキャナーしかないときは、すぐ手入力へ。案内は「カメラでの読み取りを利用できないため、手で入力してください。」
- 時間切れで手入力に来たときの案内は「読み取りに時間がかかったため、手入力画面を開きました。」
- エラーで返ってきたら、手入力へ（SCANNER_UNAVAILABLE の案内）。

### 6.3 開始画面

- 見出し：「カードの読み取り」
- 説明：「クレジットカードをカメラで読み取り、確認画面で名義人・セキュリティコード・電話番号を入力します。\n決済やサーバー送信は行いません。」
- 「現在の読み取り方式」：ML Kit なら「ML Kit（端末内モデル）＋ CameraX」、手入力なら「手入力（カメラ利用不可）」、調べている間は「確認中...」
- 読み取り中は「読み取り画面を開いています...」
- ボタン：「カメラでカードを読み取る」「手で入力する」
- 下の注意：「番号の記載がないカードや裏面に番号があるカードは、「手で入力する」もご利用いただけます。」
- キャンセルで戻ったときは「読み取りをキャンセルしました」を出す。

### 6.4 確認画面（「読み取り結果の確認・入力」）

ブランドを表示する。各欄と、入力の直し・エラーは次のとおり。

| 欄 | 入力の直し | エラー |
|---|---|---|
| カード番号 ※必須 | 数字だけ、最大 19 桁。表示はブランドの区切り（AMEX 4-6-5、14 桁の Diners 4-6-4、ほか 4-4-4-4-3）。直すとブランドも変わる | 空：「カード番号を入力してください」／桁数：「カード番号は13〜19桁です。カードと見比べて直してください」／4.1 の「番号として正しい」でない：「カード番号が正しくありません。カードと見比べて直してください」 |
| 有効期限（MM/YY）※必須 | 数字・`/`・`-` だけ、最大 7 文字 | 空：「有効期限（MM/YY）を入力してください」／形式：「MM/YY の形式で正しく入力してください」／期限切れ：「有効期限が切れています」 |
| カード名義人（ローマ字）※必須 | 英字・空白・`- . '` だけ、大文字、最大 50 文字 | 空：「カード名義人（ローマ字）を入力してください」／不正：「名義人は2文字以上の半角英字（ローマ字）で入力してください」 |
| セキュリティコード（3桁 / 4桁 / 3〜4桁）※必須 | 数字だけ、ブランドの最大桁数まで | 空：「セキュリティコードを入力してください」／桁：「セキュリティコードは3桁の数字で入力してください」（範囲なら「3〜4桁」） |
| 電話番号 ※必須 | 数字・`-`・空白だけ、最大 15 文字 | 空：「電話番号を入力してください」／不正：「0から始まる10〜11桁の電話番号を入力してください」 |

- 番号の欄の上の説明：「カード番号を、カードと見比べてください。違っていたら、ここで直せます。」
- 番号の欄の補足：「読み取った番号です。数字だけを入力・修正してください」
- 期限が読めなかったとき：「有効期限が読み取れませんでした。有効期限（MM/YY）を入力してください。」
- 期限の補足：「必要に応じて有効期限を修正できます」
- 名義が空のとき：「カード名義人が未入力です。カード表面のローマ字名義を入力してください。」
- 名義の補足：「半角英字（大文字）で入力・修正してください」
- セキュリティコードの補足：「セキュリティコードはカメラでは読み取りません。カード裏面（Amexは表面）の〇桁を手入力してください」
- 電話番号の補足：「本人認証（3Dセキュア）等に使う携帯・固定電話番号を入力してください」
- 例：「例: 12/28」「例: TARO YAMADA」「例: 123」（AMEX は「例: 1234」）「例: 090-1234-5678」
- 「この内容で確定する」：全部の欄が正しいときだけ押せる。押したときに全部をもう一度確かめ、だめならエラーを出す。
- ほかのボタン：「もう一度読み取る」（カメラへ）、「手で入力し直す」（手入力へ）。

### 6.5 手入力画面（「カード情報の手入力」）

- 欄は確認画面と同じ。番号の欄は「カード番号（数字のみ）※必須」、例は「13〜19桁の数字」、補足は「判定ブランド: 〇〇」。
- 番号は Luhn だけを確かめる。
  - 桁数のエラー：「カード番号は13〜19桁で入力してください」
  - Luhn のエラー：「カード番号が正しくありません。もう一度ご確認ください」
- 空の欄は、入力中はエラーにしない。
- 「確認画面へ進む」：全部正しいときだけ押せる。押すと確認画面へ（入れたセキュリティコードと電話番号を引き継ぐ）。
- 「戻る」で開始画面へ。

### 6.6 完了画面（「確認が完了しました」）

- 表示する内容：
  - ブランド
  - カード番号（`maskedNumber`）
  - 有効期限（MM/YY）
  - カード名義人
  - 「セキュリティコード: 入力済み（非表示）」
  - 電話番号（隠したもの）
- 確定のときに、番号の入力欄・セキュリティコード・電話番号の入力をメモリから消す。
- 注意：「※ このアプリは技術検証用のサンプルのため、決済・トークン化・サーバー送信・端末保存は行いません。」
- 「最初の画面に戻る（情報を消去）」：状態を全部消して開始画面へ。

---

## 7. 受け入れの条件（テスト）

自動テスト（JUnit。Android が要るものは Robolectric か端末）：

1. Luhn：4111111111111111・5555555555554444・378282246310005・30569309025904 は true。末尾を 1 つ変えると false。
2. ブランド：上の 4 つが VISA・MASTERCARD・AMEX・DINERS。3530… は JCB。
3. 「番号として正しい」：AMEX は 15 桁だけ、Mastercard は 16 桁だけ。
4. 4 桁ずつの多数決：
   - 「4111」「1111」「1111」「1111」を 3 フレーム → 確定。2 フレームでは未確定。
   - 1 フレーム目で 1〜2 組目、2 フレーム目で 3〜4 組目（位置付き）……と分けて読んでも確定する。
   - 「41111111」「1111」「1111」（くっついた語）でも 4-4-4-4 として票が入る。
   - Luhn が合わない番号がそろったら却下し、票が消える。
   - 文字の直し：「41l1」「1I1|」「S55s」「8BB8」が 4111・1111・5555・8888 になる。「IIII」（本物の数字が半分未満）は捨てる。
5. 期限：
   - 「VALID THRU 12/28」→ 2028-12。「13/28」→ null。
   - 「MEMBER SINCE 01/20 VALID THRU 12/28」→ 2028-12。
   - ラベルなしで 2 つの日付があれば新しいほう。
6. 名義：「TARO YAMADA」は取れる。「VISA GOLD」「VALID THRU」は取れない。
7. 数字隠し：「4111 1111 1111 1111」→「#### #### #### 1111」。「12/28」はそのまま。
8. `ScannedCard.toString()` に全桁が出ない。
9. 確認画面・手入力：6.4・6.5 のエラー文が出る。全部正しいときだけ確定できる。
10. 端末のテスト：
    - 白地に黒で「4111 1111 1111 1111」「VALID THRU 12/28」「TARO YAMADA」を描いた 1000×630 の画像を、5.8 と同じ処理に繰り返し渡す → 番号・期限・名義・ブランド（VISA）が読める。
    - カメラの Activity に FLAG_SECURE が付いている。
11. マニフェスト：結合後のマニフェストに INTERNET がない。

## 8. 分かっている制限

- 銀の浮き出し文字（エンボス）は読めないことが多い。前処理を 14 種類試したが、本物のカードで改善を確かめられなかった。間違った番号は Luhn で止まり、10 秒で手入力を案内する。
- 裏面に番号があるカード、縦型のカード、番号のないカードは、手入力で対応する。
- 読み取りの精度・時間の目標は、まだ測っていない。

## 9. 作らなくてよいもの（今のアプリでは debug だけにある）

デバッグ設定の画面、OCR の文字・箱の表示、フレームごとのログ、画像で試す機能、浮き出し文字の前処理（14 種類）と比べる画面、露出補正、2 段読み、ピント制御、画質の確認、番号全体を優先する読み方、型を保つ切り替え、解像度の切り替え、開始画面の「スキャナーの切り替え」。

## 10. 今のソースとの対応（参考）

| この文書 | 今のソース |
|---|---|
| 4.1 | `core/CardScanner.kt`、`ScannedCard.kt`、`ExpiryDate.kt`、`CardBrand.kt`、`LuhnValidator.kt` |
| 4.2 | `core/CardScanConfig.kt` |
| 4.3〜4.4、4.7 | `core/CardNumberGroupVoter.kt` |
| 4.5 | `core/ExpiryDateExtractor.kt` |
| 4.6 | `core/CardholderNameExtractor.kt` |
| 4.8〜4.9 | `core/CardInputValidator.kt`、`SensitiveTextMasker.kt` |
| 5.1 | `mlkit/MlKitCardScanner.kt`、`MlKitCardScannerFactory.kt` |
| 5.2〜5.9 | `mlkit/MlKitScanActivity.kt`、`MlKitTextRecognizerClient.kt`、`MlKitScanSettings.kt`（FloatBox、FillCenterMapping、GuideGeometry、NumberBandTracker）、`NumberRowBuilder.kt`、`CardImagePreprocessor.kt`、`CardFrameProcessor.kt` |
| 6 | `sample-app/MainActivity.kt`、`CardScanViewModel.kt`、`CardScanScreens.kt`、`CardScannerFactory.kt`、`CardNumberVisualTransformation.kt` |

## 11. 書いていないこと・注意

- 画面の細かい余白・色（5.9 に書いた以外）は、今のアプリと同じでなくてよい。
- 有効期限の「ラベル」の判定は文字の並び（テキスト）だけで行う。位置（箱）は使わない。
- 本番の設定では、1 フレームの結果は「元の画像」と「前処理した帯」で区別せず、同じように 5.8 に通す。
- 文字認識の結果は ML Kit の版で変わることがある。同じ版（16.0.1、bundled）を使う。

## 12. Google Pay（省略してよい）

既定でオフ（`googlePayEnabled = false`）。使うには、Google の本番の承認と署名鍵の登録が必要。作るときは：Payment Card Recognition API の Intent を出し、結果を `ScannedCard` にする。使えなければ `Error(API_UNAVAILABLE)` を返し、アプリは ML Kit（なければ手入力）に切り替える。
