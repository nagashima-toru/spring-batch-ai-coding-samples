# サンプル05: REST API → DB 連携（Chunk + HTTP Client 基盤）

外部のユーザーAPI（ページング形式）から全件を取得し `app.api_user` へ取り込む。
任意パラメータ `inputFile` を指定すると、API の代わりに保存済みの JSON ファイルから取り込む（リプレイ）。

## 処理の流れ

ジョブの先頭で Decider（`InputSourceDecider`）が `inputFile` の有無を見て、実行する Step を分ける。

| `inputFile` | 実行する Step |
|---|---|
| 未指定（または空文字） | `sample05.00UserCountStep` → `sample05.01ImportStep` → `sample05.02CountCheckStep` |
| 指定あり | `sample05.01ImportStep` → `sample05.02CountCheckStep`（`sample05.00UserCountStep` は飛ばす。突き合わせは行わない） |

- 既存の `sample05.01ImportStep` は改名できないため、前に入る件数取得 Step を `00` とした
- `sample05.00UserCountStep`：`AbstractApiCallTasklet` を継承した `ApiUserCountTasklet` で、件数 API
  `GET {base-url}/users/count`（Bearer トークン付き、レスポンス例 `{"count":3}`）を1回呼ぶ。
  件数をログに出し、Step の ExecutionContext に `apiUserCount` として保存する（取込前の疎通確認を兼ねる）。
  あわせて、件数を書いた実行の ID（その Step の `StepExecution` の ID）を `apiUserCountStepExecutionId` として、
  件数と同じトランザクションで保存する。Job の ExecutionContext には写さない（後続の突き合わせ Step が
  `JobRepository` からこの Step の ExecutionContext を読む）
- ページングで大量データを取るのは Chunk＋`RestApiPagingItemReader` の役割で、1回だけの呼出は Tasklet にする
  （architecture.md §3.1）
- `sample05.01ImportStep`：API 取込（`RestApiPagingItemReader`）または `inputFile` の JSON 読込
  （`JsonItemReaderFactory`）から取り込む。入力チェックと UPSERT は両方で共通。
  - 取得件数は、取込 Step の Reader が返した null 以外の件のうち、コミット済みのチャンクに含まれる件数（＝書込件数＋入力チェック・書込で Skip した件数）とする。
  - Reader（`RestApiPagingItemReader`、`inputFile` 指定時は `JsonItemReaderFactory` の Reader）は `saveState(false)` にし、batch-core の `ResumeKeyCheckingItemReader`（名前 `sample05UserResume`）で包む。リスタートでは再開位置のユーザーの ID を照合し、前回の実行からリスタートまでに API の前のページでユーザーが増減していたら、読み飛ばさずに異常終了する（Issue #135。architecture.md §6.1）。
  - batch-core の `CountingItemStreamReader` がさらに外側で包んで数え、チャンクのコミットごとに Step の ExecutionContext の `sample05UserReadCounter.item.count` に保存する。リスタート時はこの値を引き継いで続きから数えるため、前回の件数に足し込まない。
  - この件数は取込 Step の ExecutionContext に残ったものを、突き合わせ Step が `JobRepository` から読む（Job の ExecutionContext には写さない）。
  - 終端を確かめる null の読込は数えないため、最後のチャンクのコミット後に停止・失敗しても取得件数は変わらない。Issue #81 の経緯：以前は終端の読込1件を COMPLETED の時だけ差し引いており、最後のチャンクのコミット後に STOPPED・FAILED で終わると1件多くなったため、終端の読込を差し引く推定をやめた。
  - 読込時の例外は Skip しない（`CumulativeBusinessSkipPolicy` が Skip するのは `BusinessException`・`FlatFileParseException` だけで、Reader の例外は `SystemException` などになる）ため、Reader が返さなかった件は数え方に影響しない。
  - StepExecution の読込件数（readCount）は使わない。Spring Batch 6 では、失敗した実行の readCount にロールバックしたチャンクの読込件数も入ることがあり、リスタート後の合計が水増しされて件数の突き合わせが失敗するため（Issue #79）。
- `sample05.02CountCheckStep`：突き合わせの Tasklet `ApiUserCountCheckTasklet` が、`JobRepository` から同じ JobInstance の全実行の件数 Step・取込 Step の ExecutionContext を読む。
  - 取得件数：取込 Step の `sample05UserReadCounter.item.count` を、このキーを持つ実行のうち `StepExecution` の ID が
    最大のものから取る。リスタートで前回の値を引き継いで足していく累計なので、最後の実行の値が全実行分の件数になる
    （全実行の値を足すと二重に数える）。見つからない時は0件として突き合わせ、設定の誤りとして警告ログを出す。
  - 件数 API の件数：件数 Step の `apiUserCount` を、`apiUserCountStepExecutionId` が自分の `StepExecution` の ID と
    一致する実行（＝その実行で件数を書いた実行）のうち ID が最大のものから取る。リスタートで再実行の Step の
    ExecutionContext が前回の写しで始まっても、写しを自分の書いた値と取り違えないため。
    `apiUserCountStepExecutionId` が無い改修前の記録は、自分の書いたものとして扱う。
  - Job の ExecutionContext を使わない理由：Job の ExecutionContext は Step の終了後に別に保存されるため、Step の完了の
    記録の後・Job の ExecutionContext の保存の前に落ちると値が失われ、完了済みの Step はリスタートで再実行されないため
    取り戻せない（取得件数が失われると誤って異常終了し、件数 API の件数が失われると突き合わせが飛ばされる。
    Issue #139。architecture.md §6.1）。
  - 比べ方は batch-core の `TableCountCheckTasklet` に委ね、取得件数が件数 API の件数と一致することを確かめる
    （最小件数＝最大件数＝件数 API の件数）。一致しない時は `BusinessException` で異常終了（終了コード1）する。
    API がページングの途中でデータを返さなかった等の取りこぼしを、正常終了として見逃さないため。入力チェックで
    Skip した件も「取得した件」として数える（Skip は終了コード2で別途知らせる）。
- 件数が一致せずに異常終了したジョブは、同じパラメータでリスタートしても回復しない。リスタートでは件数取得 Step と
  取込 Step が COMPLETED として飛ばされ、突き合わせ Step が同じ2つの件数を比べ直すだけだからである。
  原因（API 側の取りこぼし、ページング中の件数の変化など）を確かめたうえで、新しいジョブインスタンスとして再実行する
  （識別用のパラメータを変えて起動する。取り込んだデータは UPSERT なので、再実行しても重複しない）
- `inputFile` 指定時（`InputSourceDecider.isFileInput`）だけ、件数 API を呼ばないため件数の突き合わせを行わない
  （取込 Step は両方の分岐で同じ Step なので `sample05.02CountCheckStep` は通るが、ログを出して正常に終わる）。
  API から取り込む実行で件数 API の件数が見つからない時は、突き合わせを飛ばさず異常終了する（件数 Step の値が
  失われた場合に、突き合わせを飛ばして正常終了しないため。Issue #139）

## デモする機能

- HTTP Client 基盤 `BatchHttpClient` の利用（RestClient 直接使用は規約違反）
  - タイムアウト・指数バックオフリトライ（5xx/接続断のみ）・共通ログ・例外変換を内包
- `RestApiPagingItemReader` によるページング取得（全件メモリロードなし、リスタート対応）
- 認証ヘッダ（Bearer トークン）の外部設定（環境変数 `SAMPLE05_API_TOKEN` から注入）
- 外部レスポンスの入力チェック（外部システムを信頼しない）
- `AbstractApiCallTasklet`：件数取得 Step（`sample05.00UserCountStep`）で単発の API コールを行う
- `JsonItemReaderFactory`：`inputFile` 指定時に保存済み JSON から取り込む（リプレイ）
- `RetryableSystemException`：リトライを使い切った 5xx・接続エラーで異常終了する
- `CountingItemStreamReader`：コミット済みの取得件数を数えて保存し、件数の突き合わせに使う
- `ResumeKeyCheckingItemReader`：リスタートで再開位置のユーザーを照合し、入力の増減による読み飛ばしを防ぐ（Issue #135）
- `CumulativeBusinessSkipPolicy`：入力チェックの Skip 上限をリスタートをまたいだ累計で判定する（Issue #128。architecture.md §5.2）
- `TableCountCheckTasklet`：件数 API の件数と取得件数の突き合わせ（`sample05.02CountCheckStep`）

## 設定（application.yml）

```yaml
sample:
  job05:
    api:
      base-url: http://localhost:8081   # 接続先
      page-size: 100
      token: ${SAMPLE05_API_TOKEN:local-dummy-token}
```

## 実行方法

```bash
./mvnw -q spring-boot:run -pl batch-sample -Dspring-boot.run.arguments="\
  --spring.batch.job.name=sample05ApiImportJob \
  syncDate=2026-07-14,java.time.LocalDate"
```

`inputFile` を指定して、保存済みの JSON 配列ファイルから取り込む例（API 障害時の再取込や検証用）。

```bash
./mvnw -q spring-boot:run -pl batch-sample -Dspring-boot.run.arguments="\
  --spring.batch.job.name=sample05ApiImportJob \
  syncDate=2026-07-14,java.time.LocalDate \
  inputFile=batch-sample/data/in/api-users.json"
```

- 必須パラメータは `syncDate` のまま。`inputFile` は任意
- サンプル入力は `batch-sample/data/in/api-users.json`
- ファイルが無い時は異常終了（終了コード1）する

※ ローカルで動かす場合は `base-url` にモックAPI（結合テストでは JDK 組込み HttpServer を使用）を立てる。

## このパターンを選ぶべき場面 / 選ばない場面

| 選ぶ | 選ばない |
|---|---|
| ページングAPIからの定期的な全件・差分同期 | API呼出が1回だけ（トークン取得・通知など）→ `AbstractApiCallTasklet`（本サンプルの件数取得 Step が実例） |
| 取得件数が多くメモリに載せたくない | 相手システムがファイル連携を提供している → ファイル取込（サンプル01/02）の方が安定 |

## 実装ポイント

- リトライは HTTP Client 基盤に一元化し、Batch の Retry と**二重にしない**（architecture.md §5.2）
- 4xx は設定・認証の誤りであり、リトライせず即異常終了する（`SystemException`）
- カーソル（トークン）方式のページングは `RestApiPagingItemReader` の対象外
  （Javadoc の拡張ポイント参照）

## リトライ方針

- HTTP 呼出のリトライは `BatchHttpClient` が `batch.core.http.retry.*`
  （既定 `max-attempts: 3`、指数バックオフ）で行う
- architecture.md §5.2 に従い、Batch の `retry()` は設定しない。二重にすると試行回数が掛け算になるため
- 5xx・接続エラーが続くと、`BatchHttpClient` が試行を使い切った後に `RetryableSystemException` で異常終了（終了コード1）する
- 4xx は `SystemException` で即異常終了する（リトライしない）
- この動作は結合テスト `Sample05ApiImportJobIT` で確かめている
