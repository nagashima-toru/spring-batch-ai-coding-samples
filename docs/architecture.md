# 方式設計書

本書は本プロジェクトの **SSoT（Single Source of Truth）** である。
設計・実装・レビューの全工程はこの方式設計に準拠すること。本書と実装が乖離した場合は、本書を先に改訂してから実装を変更する（仕様駆動開発）。

## 1. システム構成

### 1.1 実行基盤（AWS）

```mermaid
graph LR
    EB[EventBridge Scheduler] -->|スケジュール起動| ECS[ECS Fargate タスク]
    SF[Step Functions] -->|依存ジョブ制御| ECS
    ECR[ECR] -->|イメージ| ECS
    ECS -->|構造化JSONログ| CW[CloudWatch Logs]
    ECS -->|終了コード| EB
    ECS --> DB[(Aurora PostgreSQL)]
    SM[Secrets Manager / SSM] -->|環境変数注入| ECS
```

- バッチは **ECS Fargate タスク** として実行する。1回のタスク実行＝1ジョブ実行
- 起動トリガーは **EventBridge Scheduler**。依存関係のあるジョブフローは **Step Functions** でオーケストレーションする
- ジョブの終了コードは ECS タスクの終了コードへ伝播させ、EventBridge / Step Functions から失敗検知・リラン制御を行う
- 機密情報（DB接続情報・APIキー等）は Secrets Manager / SSM Parameter Store から環境変数として注入する。コード・設定ファイルへの直書きは禁止
- ローカル開発は AWS 非依存で動作する（Docker Compose の PostgreSQL、ファイルシステム入出力）。AWS 依存機能はプロファイルで切り替える

### 1.2 アプリケーション構成

- 1つの実行可能 Jar / コンテナイメージに**全ジョブを同梱**する（Uber-jar 方式）
- 起動時に `spring.batch.job.name` プロパティで実行するジョブを **1つだけ** 選択する

```bash
java -jar batch-sample.jar --spring.batch.job.name=sample01CsvImportJob inputFile=batch-sample/data/in/customers.csv errorFile=batch-sample/data/error/customers_error.txt
```

- ECS ではタスク定義の `command` 上書きでジョブ名・パラメータを指定する
- ジョブの追加＝Job Bean の追加であり、インフラ構成の変更を伴わない

## 2. モジュール構成

| モジュール | 役割 | 依存 |
|---|---|---|
| `batch-core` | 基盤部品（共通ライブラリ）。業務に依存しない | Spring Batch / MyBatis / Spring Web |
| `batch-sample` | 業務アプリケーション（サンプル）。ジョブ定義と業務ロジック | `batch-core` |

**原則: 業務モジュールは基盤部品を必ず利用する。** `batch-core` に既にある機能（HTTPクライアント、共通Tasklet、Reader/Writer、リスナー等）を業務側で独自実装してはならない。基盤部品に不足があれば `batch-core` を拡張する。

### 2.1 ジョブ実装のパッケージ構成（業務モジュール）

ジョブ単位のパッケージ（`job01_csv_import` 等）に、そのジョブの構成要素をまとめる（パッケージ・バイ・フィーチャー）。

```
com.example.batch.sample/
├── common/                  # 複数ジョブで共有するエンティティ・Mapper
└── job01_csv_import/
    ├── Sample01JobConfig.java   # Job/Step/Reader/Processor/Writer の Bean 定義
    ├── CustomerCsvRecord.java   # 入力レコード（record 型）
    └── CustomerItemProcessor.java
```

## 3. ジョブ設計方針

### 3.1 Chunk と Tasklet の使い分け

| 観点 | Chunk | Tasklet |
|---|---|---|
| 用途 | 大量データの読取→加工→書込 | 単発処理（ファイル操作・件数チェック・API1回呼出・SQL一括実行） |
| トランザクション | チャンク単位でコミット | Tasklet 全体で1トランザクション |
| リスタート | 処理済みチャンクの続きから再開 | Step 単位で最初から再実行 |
| Skip/Retry | レコード単位で制御可能 | 不可（全体成功 or 全体失敗） |

**判断基準:**
- 入力データが件数無制限（ファイル・テーブル・API ページング）→ **Chunk**
- 集計 SQL 1本で完結する処理（`INSERT ... SELECT`）→ **Tasklet**（DB 内で完結させ、データを Java 側に持ち出さない）
- 前処理・後処理（ファイル存在チェック、退避、通知）→ **Tasklet**

### 3.2 Step 分割の方針

- 1 Step には 1 責務のみ与える（チェック → 本処理 → 後処理 は別 Step にする）
- Step 間のデータ受け渡しは原則 **DB またはファイル** を介す。`ExecutionContext` に載せてよいのは少量のメタ情報（処理対象日、ファイルパス、件数）のみ
- 条件分岐が必要な場合は Flow（`on("COMPLETED")` / カスタム ExitStatus）で表現する

### 3.3 チャンクサイズ

- 初期値は **100** とし、性能測定に基づいて調整する（設定で外部化し、コードに埋め込まない）
- DB 読取は `MyBatisCursorItemReader`（カーソルフェッチ）を基本とし、全件メモリロードを禁止する

### 3.4 ジョブパラメータの検証

- 全ジョブに `JobParametersValidator` を設定し、必須・任意キーの検証は batch-core の `JobParametersValidators`（`required`・`requiredAndOptional`）を使う
- `JobParametersValidators` の実体である Spring Batch 6 の `DefaultJobParametersValidator` は、必須キーの欠落だけを `InvalidJobParametersException` にし、未知のキーは WARN ログを出すだけで拒否しない（任意キーが空の `required` では未知のキーの検査自体を行わない）
- 未知のキーの拒否が必要なジョブは、ジョブ側の個別の `JobParametersValidator` で拒否する（例：ORDER-001 の `OrderDailySalesJobParametersValidator`）。基盤部品を拒否する実装にしないのは、結合テストが `testRunId` などの補助キーを付けて `JobInstance` を分けているため
- 書式・型の検査が要る時も同じ個別 Validator で行い、基盤部品の検証に委譲してから続ける

## 4. トランザクション方針

- **Chunk Step**: Spring Batch 標準のチャンク単位コミットに従う。Writer 内で手動コミット・ロールバックを行わない
- **Tasklet Step**: Tasklet 全体が1トランザクション。長大な更新は Tasklet にしない（undo ログ肥大・ロック長期化のため）
- **洗い替え（truncate-insert）**: `TRUNCATE` はロールバック可能な PostgreSQL の特性を活かし、truncate と insert を同一 Step（同一Tx）で実行する。途中失敗時は全件ロールバックされ、旧データは残らない点に注意し、参照系への影響が許容できない場合は一時テーブル＋`RENAME` 方式を検討する
- ジョブメタデータ（BATCH_*）のトランザクションは業務トランザクションと同一 DataSource / TransactionManager を使用する（2フェーズコミット回避のため DB は分離しない。スキーマのみ分離する）

## 5. エラー処理方針

### 5.1 例外階層（batch-core で定義）

| 例外 | 意味 | 既定の扱い |
|---|---|---|
| `BusinessException` | 業務エラー（入力データ不正等）。データを直せば解消する | **Skip 対象**（閾値超過で異常終了） |
| `SystemException` | システムエラー（DB断・設定不備等）。環境を直さないと解消しない | 即時異常終了 |
| `RetryableSystemException` | 一時的システムエラー（API タイムアウト等） | **Retry 対象**（リトライ枯渇で異常終了） |

### 5.2 Skip / Retry

- Skip は `BusinessException` 系のみ許可し、`skipLimit`（既定10件）を必ず設定する
- **`skipLimit` は、同一 JobInstance の実行とそのリスタートを通した Skip 件数の累計と比べる**。
  Spring Batch は Skip 件数を Step の実行（StepExecution）ごとに数え、リスタートで 0 に戻す。そのため、
  続きから再開する Chunk Step で前回の件数を引き継がないと、上限を超える不正レコードを含む入力でも、
  上限で異常終了した後のリスタートで残りを取り込んで完走できてしまう（Issue #128）
  - 続きから再開する Chunk Step（Reader が読取位置を `ExecutionContext` に保存する。`ResumeKeyCheckingItemReader` で
    包んだ Reader を含む。§6.1）は
    `CumulativeBusinessSkipPolicy` を使う。コミット済みのチャンクで Skip した件数の累計を、読取位置と同じく
    Step の `ExecutionContext` に保存してリスタートで引き継ぎ、今回の件数と合計して上限と比べる。
    `skipPolicy` に加えて `stream`・`listener` にも登録する（登録漏れは最初の Skip 判定か最初のコミットで例外にする）
  - リスタートで Step を先頭からやり直す Chunk Step（Reader が読取位置を保存しない。`ResumeKeyCheckingItemReader` で
    包まずに `saveState(false)` にした Reader 等）は `BusinessSkipPolicy` を使う。
    前回 Skip した行を今回も読み直して Skip するため、累計すると二重に数える
  - パーティション分割した Step では `CumulativeBusinessSkipPolicy` を使わない（1インスタンスが1つの StepExecution の
    状態を持つため）
- Skip したレコードは **エラーレコードファイル**（元レコード＋エラー理由）へ退避し、後続の手動リカバリを可能にする
- エラーレコードファイルは「元レコード<TAB>エラー理由」の1行1レコードで書く。エラー理由に含まれる改行（CR・LF）とタブは半角空白に置き換え、元レコードは置き換えない
- **エラーレコードファイルには、取り込まれなかったことが確定した行だけを書く**（Issue #133）。`ErrorRecordSkipListener` は
  `skipListener` と `listener` の両方に登録する（`listener` の登録漏れは、チャンクの中で最初に Skip した時点で例外にする）。Step ごとに作る（`@StepScope` の Bean にする）
  - 読取・加工時に Skip した行は、チャンクのトランザクションの間ためておき、コミットの直前
    （`TransactionSynchronization#beforeCommit`）に追記する。ファイルへの書込に失敗した場合は、例外でチャンクを
    ロールバックしてジョブを異常終了する（退避できなかった行を取りこぼさない）
  - チャンクがロールバックした場合は、ためた行をまだ書かずに持ち越す。Skip 上限の超過などで Step が失敗した場合は、
    Step の終了時に捨てる。ロールバックしたチャンクの行はリスタートで読み直すため、書くと取り込まれた行が残ったり
    同じ行が二重に書かれたりする
  - 書込の失敗でロールバックした場合、Spring Batch 6 はチャンクを読み直さず、加工結果のある行を1件ずつ書き直す
    （スキャン）。持ち越した行は読み直されないため、書き直しのチャンクの開始時にすぐ書く（チャンクが始まらないまま
    Step が完了した場合は Step の終了時に書き、その書込に失敗したら Step を失敗にする。このときの行はコミット済みのためリスタートで読み直されず、ファイルにも残らない。ログに件数が出るので、入力ファイルから手で拾う）。書き直しの途中で Step が
    失敗した場合は、リスタートで同じ行がもう一度書かれうる（取りこぼすより重複を選ぶ）
  - 書込時の Skip は Skip の時点で追記する。スキャンで失敗した行は、その行のトランザクションをロールバックしてから
    Skip が確定するため。スキャンの途中で Skip 上限を超えて異常終了した場合は、リスタートで同じ行がもう一度書かれうる
  - ファイルへ書いた後で DB のコミット自体が失敗した場合（結果が分からない場合を含む）に限り、取り込まれていない行が
    残りうる（稀。WARN ログに件数を出す）
  - 並列処理の Step（`taskExecutor` を設定した Step）のワーカースレッドで起きた加工時の Skip は、トランザクションの
    同期が無いため Skip の時点で追記する（この場合はロールバックしたチャンクの行も残る）。並列処理の Step で
    `ErrorRecordSkipListener` を使う場合は、詳細設計書にこの制約を書く
- Retry は `RetryableSystemException` 系のみ許可し、リトライ回数（既定3回）・間隔は設定で外部化する
- HTTP 呼出のリトライは HTTP Client 基盤（指数バックオフ）で行い、Batch の Retry と二重にしない

### 5.3 警告終了

- Skip が1件以上発生してジョブが完走した場合は **警告終了（終了コード2）** とし、運用で気付けるようにする
- Skip の有無はリスタートをまたいで判定する。前回の実行で Skip し、リスタートでは Skip しなかった場合も警告終了とする
  （Skip した行はエラーレコードファイルに残っており、確認が要るため）。`CumulativeBusinessSkipPolicy` は Step ごとの
  Skip の累計を Step の `ExecutionContext`（キー `cumulativeBusinessSkipPolicy.skipCount`）にだけ、チャンクのコミットと
  同じトランザクションで保存する。`LoggingJobExecutionListener` は `JobRepository` から同じ JobInstance の全実行の Step の `ExecutionContext` を読み、Step ごとに最後の実行の累計を使って判定する
  （このキーを持つ実行のうち `StepExecution` の ID が最大のものの値＝最後にコミットした累計）。全 Step の合計が1以上か、
  今回の実行の Skip 件数が1以上なら警告終了とする。再実行されない完了済み Step の累計も `JobRepository` に残っているため
  判定に入る。Job の `ExecutionContext` には書かない（理由は §6.1）
- `JobRepository` の読み込みが例外になったら ERROR ログ（スタックトレースつき）に出し、完走したジョブは
  累計を読み込めない場合も警告終了とする（終了コード2）。累計が分からないまま正常終了にすると警告を失うためである
  （Spring Batch は `afterJob` の例外を握りつぶすため、例外を投げても異常終了にならず正常終了のままになる）。
  異常終了にはしない。業務が独自の ExitStatus を設定した場合は上書きしない。
  運用は ERROR ログで原因を確かめ、エラーレコードファイルで Skip の有無を確認する

## 6. リラン設計

### 6.1 リスタート（途中再開）

- Spring Batch のリスタート機構を標準とする。失敗ジョブを**同一 JobParameters で再実行**すると、失敗した Step から（Chunk Step は処理済みチャンクの続きから）再開される
- Reader は状態を `ExecutionContext` に保存できる実装（`FlatFileItemReader` / `MyBatisCursorItemReader` 等）を使用する
- **続きから再開する Chunk Step の Reader は `ResumeKeyCheckingItemReader`（batch-core）で包み、再開位置の要素の業務キーを照合する**。
  標準の Reader は「何件目まで読んだか」だけを保存するため、リスタートまでに再開位置より前の入力が増減すると
  （処理済みの行を消した、対象のユーザーが退会した等）、未処理の要素を黙って読み飛ばす（Issue #135）
  - 委譲先の Reader は `saveState(false)` にし、位置合わせはすべてこの部品が行う（委譲先が保存した位置と二重に読み飛ばさない）
  - コミットのたびに最後に読めた要素の位置と業務キーを Step の `ExecutionContext` に保存する。リスタートでは先頭から
    読み直して再開位置の要素のキーを照合し、違う・入力が短い場合は Step を異常終了させる（読み飛ばすより止める）
  - 止まった後は、入力を元に戻してリスタートするか、業務パラメータを変えて先頭から実行し直す。
    再開位置より前の行をその場で直す（行数を変えない）、再開位置より後ろに行を足す変更は照合を通る。
    再開位置の行そのもの（前回 Skip した不正行）を直すとキーが変わるため照合を通らない
  - キーには要素を一意に表す業務キーを使う。業務キーを持たない要素（パースできなかった行は行の内容のハッシュ、
    業務キーが null・空文字・空白だけの行は決まった値）は一意とは限らないため、その位置で止まった場合は、
    それより前で最後に業務キーを持っていた要素（アンカー）も照合する。照合のため、リスタートでは再開位置まで要素を
    読み直してマッピングする（標準の読み飛ばしより遅い）
  - 照合には限界がある（Issue #172）。アンカーと再開位置の間のキー無しの行が2件以上消えた場合と、再開位置のキー無しの行が
    消えて別のキー無しの行がその位置に来た場合は、行を読まないまま照合を通ることがありうる。
    詳しくは `ResumeKeyCheckingItemReader` のクラス Javadoc を参照する
- **後続の Step や Job の終了処理で使う値は、その値を作った Step の `ExecutionContext` に書く**（Job の
  `ExecutionContext` に書かない）。Step の `ExecutionContext` はその Step のコミットと同じトランザクションで保存されるが、
  Job の `ExecutionContext` は Step の終了後に別に保存されるため、その間にプロセスが落ちると値が失われ、
  完了済みの Step はリスタートで再実行されないため取り戻せない（Issue #136）。読む側は
  `JobRepository` からその Step の実行の `ExecutionContext` を読む（Step がコミット後・完了の記録前に落ちて
  再実行されうる場合は、最後の実行だけでなく全実行の値を合わせる）
  - Spring Batch 6 は、完了していない Step を再実行するとき、新しい `StepExecution` の `ExecutionContext` を
    前回の実行の `ExecutionContext` の写しで作り、Step の実行前に保存する。そのため、
    再実行の Step がコミット前に失敗すると、前回の値の写しがその実行の `ExecutionContext` に残る。
    全実行の値を合わせる場合は、値と同じトランザクションで「値を書いた `StepExecution` の ID」を記録し、
    記録された ID が自分の ID と一致する実行の値だけを合わせる（写しを二重に数えない）。ID の記録が無い
    （改修前に書かれた）実行の扱いは、各ジョブの詳細設計で決める。実例はお知らせ通知
    （`docs/projects/announcement-notification/detail-design/ANNOUNCE-001.md`、Issue #141）
  - §5.3 の Skip 累計（`CumulativeBusinessSkipPolicy`）とサンプル05の取得件数は、リスタートで前回の値を引き継いで
    足していく累計なので、Step ごとに、値を持つ実行のうち最後の実行の値を使う。再実行の Step の `ExecutionContext` が
    前回の写しで始まっても、写しも同じ累計を持つので、実行を区別する ID は要らない（全実行の値を足すと二重に数える）。
    Issue #138・#139 で、Job の `ExecutionContext` ではなく Step の `ExecutionContext` から読むよう直した
- TLA+ の仕様 `docs/tla/restart-resume/`（§6.4）では、件数で位置を合わせる再開と、Step の `ExecutionContext` に保存する
  Skip 上限の累計の正しさを、Step の完了の記録から Job の `ExecutionContext` の保存までの間に落ちる場合も含めて確かめている。
  Job の `ExecutionContext` の保存の窓による警告の消失（Issue #138）と件数の突き合わせの誤り（Issue #139）は、
  Step の `ExecutionContext` から読む直した形では MC_skip_warn・MC_count_read_window・MC_count_api_window で違反が出ない。
  この直した形の判定は、実行ごとの Step の `ExecutionContext`（再実行の Step が前回の写しで始まることを含む）から、
  実装と同じ選び方（Skip 累計・取得件数は上のとおり最後の実行の値。件数 API の件数は batch-sample/docs/sample05-api-import.md の
  とおり、件数を書いた実行の ID も見る）で選んだ値で行い、真の値で書いた不変条件と比べる。
  選び方を誤らせる（最初の実行の値を使う、取得件数で全実行の値を足す等）と違反が出ることも確かめた（docs/tla/README.md §4.2）。
  ただし件数 API の件数を書いた実行の ID の絞り込みは、仕様の範囲では外しても結果が変わらない（件数 Step が完了するのは
  件数をコミットした実行なので、写しの件数が選ばれる場面が無い）。仕様で確かめたのは最後の実行の値を選ぶことまでで、
  ID の絞り込みは念のための防御である。
  Job の `ExecutionContext` から読む直す前の形（MC_skip_warn_jobec・MC_count_read_window_jobec・MC_count_api_window_jobec）では違反が出る
- **成功済みジョブの同一パラメータ再実行はエラーになる**のが正しい挙動（誤操作防止）。意図的な再処理は業務パラメータ（処理対象日等）を変えて実行する

### 6.2 冪等性

- 取込ジョブは「同一入力の再実行で結果が変わらない」ことを保証する（キー重複時は UPSERT、または洗い替え）
- 抽出ジョブは出力ファイルを上書き生成する（追記しない）

### 6.3 二重起動防止

- 同一ジョブの並行実行は基盤部品のジョブ実行制御（実行中チェック）で防止する
- スケジューラ側（EventBridge）でも同時実行しない設定とする（多層防御）
- 実行中チェックの相互排他と、プロセス強制終了で残った実行の是正手順の正しさは TLA+ の仕様
  `docs/tla/duplicate-run-prevention/` で確かめている（§6.4）。実行中チェックは「自分以外の実行中があれば中止」とする
  （「自分より古い実行中があれば中止」にすると、実行 ID の採番順とコミット順が逆になったときに2つとも動く）

### 6.4 設計の検証（TLA+）

リスタート・状態の持ち越し・並行実行がからむ設計は、テストだけでは確かめにくい（落ちる時点・入力の変化・実行の
重なりの組み合わせが多い）。これらは TLA+ で仕様を書き、モデル検査（TLC）で正しさを確かめる。書き方・実行方法は
`docs/tla/README.md` を参照。

- **書く対象**
  - 基盤部品（batch-core）のうち、リスタート・Skip 件数・二重起動など再開や並行実行にかかわるものは必ず書く。
    全ジョブが使うため、誤りの影響が最も大きい。置き場所は `docs/tla/{対象}/`
  - ジョブが独自に状態を持つときは書く。例: 複数の実行回で共有するワークテーブル、後続の Step や Job の終了処理で
    使う値を `ExecutionContext` に持ち越す、リスタートで一部の Step だけをやり直す、基盤部品の再開の作りを変える
    （`allowStartIfComplete`・`saveState(false)` 等）。置き場所は `docs/projects/{案件}/tla/`
  - 読んで変換して書くだけで、再開の作りを基盤部品に任せるジョブは対象外（書く手間に見合わない）
- **確かめる性質**: 最低限、次を不変条件・時相論理の性質として書く
  - リスタートで完走したときの結果が、1回で完走したときと同じ（取りこぼし・重複・別の実行回のデータの混入が無い）
  - 異常を知らせるべきとき（Skip・警告）に、終了コードが正常にならない
  - 運用手順（是正・リスタート）を守れば、ジョブが再び動ける
- **落ちる時点**: Step・チャンクのコミットの間に加え、Step のコミットから `StepExecution`・Job の
  `ExecutionContext` の保存までの間（§6.1）でもプロセスが落ちうるものとして書く
- **設計書との関係**: 詳細設計書のリラン設計（§5）から仕様と確かめた性質を参照する。設計を改訂するときは仕様も
  直してモデル検査をやり直す。直す前の設計で不具合が起きることを示すモデルも残し、期待する結果（違反）を
  `docs/tla/expected-results.tsv` に書く
- **CI**: `bash scripts/tla-check.sh` が全モデルを検査し、期待どおりかを確かめる。CI の `tla` ジョブで PR ごとに動く
- **限界**: 仕様は抽象化したモデルであり、実装との一致はモデル検査では確かめられない。仕様が前提にした
  Spring Batch の挙動（保存の順序等）は、コードを読んで確かめた根拠を仕様のコメントに書き、結合テストで裏付ける

## 7. 終了コード規約

| 終了コード | 意味 | ExitStatus | 運用アクション |
|---|---|---|---|
| 0 | 正常終了 | COMPLETED | なし |
| 2 | 警告終了（Skip 発生等、完走したが要確認） | COMPLETED_WITH_WARNING | エラーレコードファイルを確認 |
| 1 | 異常終了 | FAILED | 原因除去後、同一パラメータでリスタート |

- `ExitCodeMapper` で ExitStatus → プロセス終了コードへ変換し、`System.exit(SpringApplication.exit(...))` で ECS タスクへ伝播する
- Step Functions / EventBridge は終了コード 0 以外を失敗として扱う

## 8. ロギング・監視方針

- ログは**構造化 JSON**（Spring Boot ネイティブ structured logging, ECS 形式）で標準出力へ出力し、awslogs ドライバで CloudWatch Logs へ送る
- プロファイル `local` はテキスト形式（開発時の可読性優先）、`dev` / `prod` は JSON 形式
- 基盤部品の `JobExecutionListener` / `StepExecutionListener` により、以下を**全ジョブ共通で自動出力**する:
  - ジョブ/Step の開始・終了、所要時間
  - 読取件数・書込件数・Skip 件数・コミット回数
  - 終了ステータス、失敗時の例外情報
- 業務ログにはジョブ名・実行IDが MDC で付与される
- ログレベル: 業務エラー=WARN、システムエラー=ERROR、通常進捗=INFO。個人情報・機密情報のログ出力は禁止

## 9. データベース方針

### 9.1 スキーマ分離

| スキーマ | 内容 | 管理 |
|---|---|---|
| `batch` | Spring Batch メタデータ（BATCH_* テーブル） | Flyway |
| `app` | 業務テーブル | Flyway |

- Flyway のマイグレーションファイルは `db/migration` 配下にスキーマ別ディレクトリを設けず**フラット配置**とし、`V{連番}` を両スキーマ共通の通し番号で採番する（`V1__create_batch_metadata_tables.sql` が `batch` スキーマ、`V2__create_app_tables.sql` 以降が `app` スキーマの例）。1つの案件で両スキーマにまたがる変更を行う場合も、1つの V ファイル内に両スキーマの DDL を記述してよい
- Spring Boot の自動メタデータ生成（`spring.batch.jdbc.initialize-schema`）は **無効化**し、Flyway のマイグレーションで明示管理する（本番で DDL 権限を持たない運用を想定）
- 接続ユーザーは両スキーマへのアクセス権を持つ。`currentSchema` は指定せず、SQL 側でスキーマ修飾する
- **重要（Boot 4）:** Spring Batch 6 / Boot 4 の既定 JobRepository は**インメモリ（Resourceless）**であり、
  そのままではメタデータが永続化されずリスタートできない。バッチアプリは必ず
  `spring-boot-starter-batch-jdbc` を依存に追加して JDBC ジョブリポジトリを有効化すること

### 9.2 DB アクセス

- MyBatis を標準とする。SQL は Mapper XML（`src/main/resources/mapper/`）に記述し、アノテーション SQL は使わない（レビュー性・SQL 資産管理のため）
- 大量読取は `MyBatisCursorItemReader`、書込は `MyBatisBatchItemWriter`（バッチ実行モード）を基本とする
- 集計は SQL（`INSERT ... SELECT`）で行い、Java 側での集計ループを避ける

## 10. 設定管理

- プロファイル: `local`（既定・AWS 非依存）/ `dev` / `prod`
- 環境差分（接続先・チャンクサイズ・リトライ回数・ファイルパス）は `application-{profile}.yml` に外部化する
- 機密情報は環境変数参照（`${DB_PASSWORD}`）とし、AWS では Secrets Manager から注入する。`local` のみ compose の固定値を使用
- 業務定数はタイプセーフな `@ConfigurationProperties` クラスで受ける。クラスは各モジュールに置く（例: batch-sample の `SampleProperties`）

## 11. 命名規約

この表が命名の正本であり、Skill などはここを参照する。業務ジョブ（案件ジョブ）には次の規約を適用する。

| 対象 | 規約 | 例 |
|---|---|---|
| ジョブパッケージ | `job_{内容}`（snake_case） | `job_order_daily_sales` |
| ジョブ名（Bean名） | `{内容}Job`（camelCase） | `orderDailySalesJob` |
| Step 名 | `{ジョブ接頭辞}.{連番2桁}{内容}Step`（ジョブ接頭辞＝ジョブ名から末尾の `Job` を除いたもの） | `orderDailySales.01FileCheckStep` |
| Job 設定クラス | `{Xxx}JobConfig`（Xxx＝ジョブ接頭辞の PascalCase） | `OrderDailySalesJobConfig` |
| 入力レコード | `{Xxx}Record`（record 型。Xxx は扱うデータを表す名詞の PascalCase） | `OrderCsvRecord` |
| ItemProcessor | `{Xxx}ItemProcessor`（Xxx は扱うデータを表す名詞の PascalCase） | `OrderItemProcessor` |
| 独自 Tasklet | `{Xxx}Tasklet` | `PointExpiryTasklet` |
| Reader/Processor/Writer 等の Bean | `{ジョブ接頭辞}{役割}` | `orderDailySalesReader` |
| Mapper XML | `{エンティティ}Mapper.xml` | `CustomerMapper.xml` |
| Flyway | `V{連番}__{内容}.sql`（内容は英語 snake_case） | `V2__create_customer.sql` |
| ジョブパラメータ | camelCase。日付は `java.time.LocalDate` 型 | `importDate` |

- 終了コード・ExitStatus のカスタム値は `COMPLETED_WITH_WARNING` のみ許可（乱立防止）
- テーブル・カラム名は snake_case、テーブル名は複数形にしない

### リファレンスサンプル（例外）

番号付きの命名はリファレンスサンプル（batch-sample のコア6本）専用であり、新規の業務ジョブには使わない。

- パッケージ `jobNN_{内容}`（例 `job01_csv_import`）
- ジョブ名 `sampleNN{内容}Job`（例 `sample01CsvImportJob`）。ジョブ接頭辞は `sampleNN` とする（Step 例 `sample01.01ImportStep`、Bean 例 `sample01CustomerReader`）
- 設定クラス `SampleNNJobConfig`（例 `Sample01JobConfig`）
- 骨格サンプル：job08 はジョブを持たず設定クラスは `Sample08Config`。job09（`job09_notification`）は設定クラスを持たない

### 既存名の扱い

既存ジョブの Spring Batch のジョブ名・Step 名と ItemStream の名前（`setName`）は JobRepository のメタデータに残るため、規約と異なっていても改名しない（例：job_announcement_notify の `notifyTargetReader`）。

## 12. テスト方針

| レベル | 対象 | 手段 |
|---|---|---|
| 単体テスト | Processor / Tasklet / 部品クラス | JUnit 5 + Mockito（Spring コンテキスト非使用） |
| 結合テスト | ジョブ全体（`*IT.java`） | `@SpringBatchTest` + Testcontainers（PostgreSQL 16、本番同一バージョン） |

- 結合テストはジョブを実際に起動し、DB/ファイルの結果と `ExitStatus` を検証する
- カバレッジ閾値: 命令カバレッジ 80%（JaCoCo。骨格サンプルは対象外）
- テストデータは各テストが自前で用意し、テスト間の依存を作らない

## 13. Spring Batch 6 実装上の注意

Spring Batch 6 は 5 系から API が変わっている。**Web 上の 5 系以前のサンプルコードを流用しない**こと。

- ジョブ起動は `JobOperator` を使用する（`JobLauncher` は 6.0 で非推奨）
- `@EnableBatchProcessing` は Boot の自動構成を無効化するため、Boot アプリでは **付けない**
- Builder（`StepBuilder` / `JobBuilder`）は `JobRepository` をコンストラクタで受け、チャンク定義は `.chunk(size, transactionManager)` 形式
- メタデータテーブル DDL は 6 系同梱のものを使用する（5 系からスキーマ変更あり）
- 実装前に必ず公式リファレンス（<https://docs.spring.io/spring-batch/reference/>）で 6 系のシグネチャを確認する
- `ValidatingItemProcessorBase` を継承した Processor を `@StepScope` の Bean にする時は、Bean メソッドの戻り値の型と注入先の引数の型を `ItemProcessor<入力型, 出力型>` にする（スコーププロキシがインタフェースの JDK 動的プロキシになり、final の `process()` を横取りできる。具象クラスの型にするとクラスを継承したプロキシになり、final の `process()` が未初期化のプロキシ本体で実行されて NullPointerException になる。結合テストでしか見つからない）。具象型で宣言すると `batch-sample` の `StepScopeBeanRuleTest` が失敗する
