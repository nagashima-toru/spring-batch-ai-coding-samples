package com.example.batch.sample.job05_api_import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.batch.MyBatisBatchItemWriter;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.DynamicPropertySource;

import com.example.batch.core.exception.BusinessException;
import com.example.batch.core.exception.CumulativeBusinessSkipPolicy;
import com.example.batch.core.exception.RetryableSystemException;
import com.example.batch.core.execution.BatchExitCodes;
import com.example.batch.core.item.CountingItemStreamReader;
import com.example.batch.core.item.ResumeKeyCheckingItemReader;
import com.example.batch.sample.AbstractJobIT;
import com.sun.net.httpserver.HttpServer;

/**
 * サンプル05（API連携）の結合テスト。
 *
 * <p>JDK 組込みの {@link HttpServer} でページングAPIをスタブし、
 * HTTP Client 基盤経由の実 HTTP 通信でジョブを検証する。</p>
 */
class Sample05ApiImportJobIT extends AbstractJobIT {

    private static HttpServer apiStub;

    /** 件数APIへのリクエスト数。 */
    private static final AtomicInteger COUNT_REQUESTS = new AtomicInteger();

    /** ユーザーAPIへのリクエスト数。 */
    private static final AtomicInteger USERS_REQUESTS = new AtomicInteger();

    /** 真の間、スタブは500を返す。 */
    private static volatile boolean serverError;

    /** 件数APIが返す件数（ユーザーAPIが返すのは5件）。 */
    private static volatile int reportedCount;

    /** このページ番号の時だけ、ユーザーAPIが500を返す（-1なら失敗させない）。 */
    private static volatile int errorPage;

    /** 真の間、U003 のメールアドレスを入力チェックで Skip される値にする。 */
    private static volatile boolean invalidU003;

    /** 真の間、page=2 に U006 を足して6件（チャンクサイズ3のちょうど倍数）にする。 */
    private static volatile boolean sixUsers;

    /** 取込 Step の ExecutionContext に取得件数（コミット済みの件数の累計）を保存するキー。 */
    private static final String READ_COUNT_KEY = CountingItemStreamReader.countKey(
            Sample05JobConfig.USER_READ_COUNTER_NAME);

    @Autowired
    private JobOperator jobOperator;

    /** Step の完了直後に落ちる窓を作るため、Job の ExecutionContext の保存だけを例外にできる spy にする。 */
    @MockitoSpyBean
    private JobRepository jobRepository;

    /** 取込 Step のライター。最後のチャンクを書く時に停止要求を出すため、実物を呼ぶ spy にする。 */
    @MockitoSpyBean
    private MyBatisBatchItemWriter<ApiUser> sample05UserWriter;

    /** 真の間、U005 を含むチャンクの書込みで実行中のジョブに停止要求を出す（1回出したら偽に戻す）。 */
    private boolean stopOnLastChunk;

    @Autowired
    @Qualifier("sample05ApiImportJob")
    private Job job;

    @Autowired
    private ApiUserMapper apiUserMapper;

    @BeforeAll
    static void startApiStub() throws IOException {
        apiStub = HttpServer.create(new InetSocketAddress(0), 0);
        apiStub.createContext("/users/count", exchange -> {
            COUNT_REQUESTS.incrementAndGet();
            if (serverError) {
                send(exchange, 500, "{}");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!"Bearer local-dummy-token".equals(auth)) {
                send(exchange, 401, "{}");
                return;
            }
            send(exchange, 200, "{\"count\":" + reportedCount + "}");
        });
        apiStub.createContext("/users", exchange -> {
            USERS_REQUESTS.incrementAndGet();
            if (serverError) {
                send(exchange, 500, "[]");
                return;
            }
            String query = exchange.getRequestURI().getQuery();
            int page = pageParam(query);
            if (page == errorPage) {
                send(exchange, 500, "[]");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String body;
            if (!"Bearer local-dummy-token".equals(auth)) {
                body = "[]";
                send(exchange, 401, body);
                return;
            }
            // page=0: 2件 / page=1: 2件（ページサイズと同数） / page=2: 1件（最終ページ）
            if (page == 0) {
                body = """
                        [{"userId":"U001","userName":"山田","email":"u001@example.com"},
                         {"userId":"U002","userName":"鈴木","email":"u002@example.com"}]""";
            } else if (page == 1) {
                String u003Email = invalidU003 ? "not-an-email" : "u003@example.com";
                body = """
                        [{"userId":"U003","userName":"佐藤","email":"%s"},
                         {"userId":"U004","userName":"高橋","email":"u004@example.com"}]""".formatted(u003Email);
            } else if (page == 2 && sixUsers) {
                // page=2 もページサイズと同数（2件）になり、page=3 の空ページで終わる
                body = """
                        [{"userId":"U005","userName":"田中","email":"u005@example.com"},
                         {"userId":"U006","userName":"伊藤","email":"u006@example.com"}]""";
            } else if (page == 2) {
                body = "[{\"userId\":\"U005\",\"userName\":\"田中\",\"email\":\"u005@example.com\"}]";
            } else {
                body = "[]";
            }
            send(exchange, 200, body);
        });
        apiStub.start();
    }

    /** クエリ文字列から page パラメータの値を得る。無ければ -1。 */
    private static int pageParam(String query) {
        if (query == null) {
            return -1;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "page".equals(pair.substring(0, eq))) {
                return Integer.parseInt(pair.substring(eq + 1));
            }
        }
        return -1;
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @AfterAll
    static void stopApiStub() {
        apiStub.stop(0);
    }

    @DynamicPropertySource
    static void apiProperties(DynamicPropertyRegistry registry) {
        registry.add("sample.job05.api.base-url",
                () -> "http://localhost:" + apiStub.getAddress().getPort());
        registry.add("sample.job05.api.page-size", () -> 2);
        // チャンクの途中でページの取得が起きるよう、チャンクサイズ（3）をページサイズ（2）と異なる値にする
        registry.add("sample.chunk-size", () -> 3);
    }

    @BeforeEach
    void setUp() {
        truncateAppTable("api_user");
        serverError = false;
        reportedCount = 5;
        errorPage = -1;
        invalidU003 = false;
        sixUsers = false;
        stopOnLastChunk = false;
        COUNT_REQUESTS.set(0);
        USERS_REQUESTS.set(0);
    }

    @Test
    void ページングAPIから全件を取り込み正常終了する() throws Exception {
        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(5);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT user_name FROM app.api_user WHERE user_id = 'U003'", String.class)).isEqualTo("佐藤");
    }

    @Test
    void 件数取得Stepが成功した場合_取込Stepより先に実行され件数をExecutionContextに保存する() throws Exception {
        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        StepExecution countStep = findStep(execution, "sample05.00UserCountStep");
        StepExecution importStep = findStep(execution, "sample05.01ImportStep");
        assertThat(countStep.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(importStep.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(countStep.getExecutionContext().getLong("apiUserCount")).isEqualTo(5L);
        assertThat(countStep.getEndTime().isAfter(importStep.getStartTime())).isFalse();
        assertThat(findStep(execution, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
    }

    @Test
    void 取込Stepが途中で失敗した場合_リスタートで続きを取り込み件数の突き合わせも通る() throws Exception {
        // 1チャンク目（U001〜U003）をコミットした後、2チャンク目でU004を読んだ後のpage=2の取得で失敗する
        errorPage = 2;

        JobExecution failed = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(findStep(failed, "sample05.01ImportStep").getWriteCount()).isEqualTo(3);

        errorPage = -1;
        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        // リスタートでは続きの2件（U004・U005）だけを読む。取得件数は前回から引き継いだ件数（累計）に足して数え、
        // 5件になって件数APIの5件と一致する
        assertThat(findStep(restarted, "sample05.01ImportStep").getReadCount()).isEqualTo(2);
        assertThat(findStep(restarted, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(5L);
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(5);
    }

    @Test
    void チャンクの途中で失敗した場合_リスタート後の取得件数が水増しされず件数の突き合わせが通る() throws Exception {
        // 1チャンク目（U001〜U003）の読込中、page=1の取得で失敗する。コミット済みの件数は0
        errorPage = 1;

        JobExecution failed = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        StepExecution failedImport = findStep(failed, "sample05.01ImportStep");
        assertThat(failedImport.getWriteCount()).isZero();
        // 件数をコミットしていないため、取得件数のキーが無いか0件
        assertThat(failedImport.getExecutionContext().getLong(READ_COUNT_KEY, 0L)).isZero();
        // Spring Batch 6.0.5 では、失敗した実行の readCount にロールバックしたチャンクの読込件数も入る（Issue #79 の再現。
        // 観測値は2）。Spring Batch の内部の挙動なので assert はしない。取得件数が readCount に依存しないことは上の0件で確かめる

        errorPage = -1;
        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(findStep(restarted, "sample05.01ImportStep").getReadCount()).isEqualTo(5);
        assertThat(findStep(restarted, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(5L);
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(5);
    }

    @Test
    void 入力チェックでSkipした件がある場合_Skipした件も取得件数に数え件数の突き合わせが通り警告終了する() throws Exception {
        invalidU003 = true;

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(execution.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(findStep(execution, "sample05.01ImportStep").getProcessSkipCount()).isEqualTo(1);
        // Skip した U003 も API から取得した件なので、取得件数は5件のまま件数APIの5件と一致する
        assertThat(findStep(execution, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(5L);
        assertThat(findStep(execution, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(4);
    }

    @Test
    void 取込StepでSkipした場合＿JobのExecutionContextにSkipの累計のキーを書かない() throws Exception {
        invalidU003 = true;

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(findStep(execution, "sample05.01ImportStep").getProcessSkipCount()).isEqualTo(1);
        // Skip の累計は Step の ExecutionContext にだけ保存する（architecture.md §6.1）。DB に保存された内容で確かめる
        JobExecution saved = jobRepository.getJobExecution(execution.getId());
        // 空の ExecutionContext が返っても下の確認は通るため、保存された内容を読めたことを先に確かめる
        assertThat(saved.getExecutionContext().toMap()).containsKey("batch.version");
        assertThat(saved.getExecutionContext().toMap().keySet())
                .noneMatch(key -> key.startsWith(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY));
    }

    @Test
    void 取込StepでSkipし完了の記録後にJobのExecutionContextを保存する前に落ちた場合＿リスタートで完走すると警告終了にする()
            throws Exception {
        // Issue #138 の回帰観点
        invalidU003 = true;
        reportedCount = 5;

        // 1回目：取込 Step が U003 を Skip して COMPLETED になった直後に落ちる。突き合わせ Step は動いていない
        JobExecution crashed = startAndCrashAfterStepCompleted("sample05.01ImportStep");

        assertThat(crashed.getStepExecutions()).extracting(StepExecution::getStepName)
                .containsExactlyInAnyOrder("sample05.00UserCountStep", "sample05.01ImportStep");
        assertThat(findStep(crashed, "sample05.01ImportStep").getProcessSkipCount()).isEqualTo(1);

        JobExecution restarted = jobOperator.restart(crashed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        // 取込 Step は完了済みなのでリスタートでは実行されず、今回の Skip 件数は0
        assertThat(restarted.getStepExecutions()).extracting(StepExecution::getStepName)
                .doesNotContain("sample05.01ImportStep");
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
    }

    @Test
    void 取込Stepの完了の記録後にJobのExecutionContextを保存する前に落ちた場合＿リスタートの突き合わせが取込Stepの取得件数で通る()
            throws Exception {
        // Issue #139 の受け入れ条件1
        reportedCount = 5;

        // 1回目：取込 Step が5件を取り込んで COMPLETED になった直後に落ちる。突き合わせ Step は動いていない
        JobExecution crashed = startAndCrashAfterStepCompleted("sample05.01ImportStep");

        assertThat(crashed.getStepExecutions()).extracting(StepExecution::getStepName)
                .containsExactlyInAnyOrder("sample05.00UserCountStep", "sample05.01ImportStep");

        JobExecution restarted = jobOperator.restart(crashed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(restarted.getExitStatus().getExitCode()).isEqualTo(ExitStatus.COMPLETED.getExitCode());
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        // 取込 Step は完了済みなのでリスタートでは実行されない。突き合わせは取込 Step が記録した取得件数（5件）で通る
        assertThat(restarted.getStepExecutions()).extracting(StepExecution::getStepName)
                .doesNotContain("sample05.01ImportStep");
    }

    @Test
    void 件数Stepの完了の記録後にJobのExecutionContextを保存する前に落ちた場合＿リスタートで突き合わせを飛ばさず取りこぼしで異常終了する()
            throws Exception {
        // Issue #139 の受け入れ条件2
        reportedCount = 6; // ユーザーAPIは5件しか返さない（取りこぼし）

        // 1回目：件数 Step が COMPLETED になった直後に落ちる。取込 Step・突き合わせ Step は動いていない
        JobExecution crashed = startAndCrashAfterStepCompleted("sample05.00UserCountStep");

        assertThat(crashed.getStepExecutions()).extracting(StepExecution::getStepName)
                .containsExactly("sample05.00UserCountStep");

        JobExecution restarted = jobOperator.restart(crashed);

        // 件数 Step は完了済みなのでリスタートでは実行されないが、突き合わせを飛ばさずに不一致で止まる
        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(restarted.getStepExecutions()).extracting(StepExecution::getStepName)
                .doesNotContain("sample05.00UserCountStep");
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(restarted.getAllFailureExceptions()).anyMatch(e -> e instanceof BusinessException);
    }

    /**
     * ジョブを起動し、指定した Step が COMPLETED を記録した後、Job の ExecutionContext を保存する前に落とす。
     *
     * <p>Spring Batch が Step の実行の直後に行う {@code JobRepository#updateExecutionContext(JobExecution)} を例外にする。
     * 実際の窓では JobExecution は STARTED のまま残り、是正手順で FAILED に直してからリスタートする。ここでは例外を受けた
     * Spring Batch が FAILED で保存するので、リスタート前の状態は同じになる。</p>
     *
     * <p>リスタートの JobExecution には完了済みの Step が入らないため、この例外は1回目にだけ起きる。</p>
     *
     * @param stepName 完了直後に落とす Step の名前
     * @return DB から読み直した、落ちた後の JobExecution（メモリ上の ExecutionContext に残った値を使わないため）
     */
    private JobExecution startAndCrashAfterStepCompleted(String stepName) throws Exception {
        String crashMessage = "Job の ExecutionContext を保存する前に落ちた";
        doThrow(new IllegalStateException(crashMessage))
                .when(jobRepository).updateExecutionContext(argThat((JobExecution e) -> e.getStepExecutions().stream()
                        .anyMatch(s -> stepName.equals(s.getStepName()) && s.getStatus() == BatchStatus.COMPLETED)));

        JobExecution first = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        // 別の原因で落ちていないことを確かめる。失敗の例外は DB に保存されないため、起動の戻り値で見る。
        // 差し込んだ例外は Spring Batch が JobExecutionException で包むため、根本原因を見る
        assertThat(first.getAllFailureExceptions()).anySatisfy(e -> assertThat(e)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage(crashMessage));

        JobExecution crashed = jobRepository.getJobExecution(first.getId());
        assertThat(crashed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(findStep(crashed, stepName).getStatus()).isEqualTo(BatchStatus.COMPLETED);
        return crashed;
    }

    @Test
    void 件数がチャンクサイズの倍数の場合_空の最終チャンクで終わっても取得件数が正しい() throws Exception {
        sixUsers = true;
        reportedCount = 6;

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        // 2チャンク（3件＋3件）をコミットした後、終端の null だけを読む空のチャンクでも取得件数が保存される
        assertThat(findStep(execution, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(6L);
        assertThat(findStep(execution, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(6);
    }

    @Test
    void 最後のチャンクのコミット後に停止した場合_リスタートで取得件数がコミット済みの件数のまま件数の突き合わせが通る() throws Exception {
        // チャンク2（U004・U005と終端のnull）を読み終えた後、その書込みの中で停止要求を出す。
        // チャンク2のコミット後に停止が検知される（Issue #81の条件）。保存される再開位置は終端のnullを含めず、
        // 最後に読めたU005の位置5になる（Issue #135。リスタートではU005のIDを照合してから続きを読む）。
        // 停止要求を読込中（スタブの別スレッド）に出すと、JobOperator#stop が Step スコープの Reader を閉じて
        // 読込位置が0に戻る（同じスレッドから出しても同じ）。JobOperator#stop が行う実行中の Step への停止要求
        // （StepExecution#setTerminateOnly）だけを、Step と同じスレッドの書込みの中で出す
        stopOnLastChunk = true;
        doAnswer(invocation -> {
            Chunk<?> chunk = invocation.getArgument(0);
            if (stopOnLastChunk && chunk.size() == 2) {
                stopOnLastChunk = false;
                StepSynchronizationManager.getContext().getStepExecution().setTerminateOnly();
            }
            return invocation.callRealMethod();
        }).when(sample05UserWriter).write(any());

        JobExecution stopped = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(stopped.getStatus()).isEqualTo(BatchStatus.STOPPED);
        StepExecution stoppedImport = findStep(stopped, "sample05.01ImportStep");
        assertThat(stoppedImport.getStatus()).isEqualTo(BatchStatus.STOPPED);
        assertThat(stoppedImport.getWriteCount()).isEqualTo(5);
        assertThat(stoppedImport.getExecutionContext()
                .getLong(ResumeKeyCheckingItemReader.positionKey(Sample05JobConfig.USER_RESUME_NAME)))
                .isEqualTo(5L);
        assertThat(stoppedImport.getExecutionContext().getLong(READ_COUNT_KEY)).isEqualTo(5L);

        JobExecution restarted = jobOperator.restart(stopped);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(findStep(restarted, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(5L);
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(5);
    }

    @Test
    void 件数APIの件数と取得件数が一致しない場合_件数突き合わせStepで異常終了する() throws Exception {
        reportedCount = 6; // ユーザーAPIは5件しか返さない（取りこぼし）

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
        assertThat(findStep(execution, "sample05.01ImportStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(findStep(execution, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(execution.getAllFailureExceptions()).anyMatch(e -> e instanceof BusinessException);
        // 取り込んだ分は UPSERT 済み（原因を取り除いて再実行すればよい）
        assertThat(apiUserMapper.count()).isEqualTo(5);
    }

    @Test
    void 件数の突き合わせで異常終了した場合＿リスタートしても取込Stepを再実行せず再び異常終了する() throws Exception {
        reportedCount = 6; // ユーザーAPIは5件しか返さない（取りこぼし）

        // 1回目：取込 Step は COMPLETED、突き合わせ Step が件数の不一致で FAILED になる
        JobExecution failed = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(findStep(failed, "sample05.01ImportStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(findStep(failed, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(failed.getAllFailureExceptions()).anyMatch(e -> e instanceof BusinessException);

        JobExecution restarted = jobOperator.restart(failed);

        // 件数取得と取込の Step は完了済みなのでリスタートでは実行されず、突き合わせ Step だけが動いて同じ不一致で止まる
        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(restarted.getStepExecutions()).extracting(StepExecution::getStepName)
                .doesNotContain("sample05.00UserCountStep", "sample05.01ImportStep");
        assertThat(findStep(restarted, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(restarted.getAllFailureExceptions()).anyMatch(e -> e instanceof BusinessException);
    }

    @Test
    void APIが5xxを返し続ける場合_BatchHttpClientのリトライ後にRetryableSystemExceptionで異常終了する()
            throws Exception {
        serverError = true;

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
        assertThat(execution.getAllFailureExceptions()).anyMatch(Sample05ApiImportJobIT::hasRetryableCause);
        assertThat(COUNT_REQUESTS.get()).isEqualTo(3);
        assertThat(apiUserMapper.count()).isZero();
    }

    @Test
    void inputFileを指定した場合_APIを呼ばずJSONファイルから取り込む(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("users.json");
        Files.writeString(file, """
                [{"userId":"R001","userName":"再生一","email":"r001@example.com"},
                 {"userId":"R002","userName":"再生二","email":"r002@example.com"}]""",
                StandardCharsets.UTF_8);

        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .addString("inputFile", file.toString())
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(apiUserMapper.count()).isEqualTo(2);
        // JSON用Reader（sample05UserJsonReader）の読込位置から取得件数を求めている
        assertThat(findStep(execution, "sample05.01ImportStep").getExecutionContext().getLong(READ_COUNT_KEY))
                .isEqualTo(2L);
        assertThat(USERS_REQUESTS.get()).isZero();
        assertThat(COUNT_REQUESTS.get()).isZero();
        assertThat(execution.getStepExecutions()).extracting(StepExecution::getStepName)
                .doesNotContain("sample05.00UserCountStep")
                .contains("sample05.01ImportStep");
        // 件数突き合わせ Step は通るが、件数APIを呼んでいないため突き合わせずに正常終了する
        assertThat(findStep(execution, "sample05.02CountCheckStep").getStatus()).isEqualTo(BatchStatus.COMPLETED);
    }

    @Test
    void inputFileに存在しないファイルを指定した場合_異常終了する(@TempDir Path tempDir) throws Exception {
        JobExecution execution = jobOperator.start(job, uniqueParameters()
                .addLocalDate("syncDate", LocalDate.of(2026, 7, 14))
                .addString("inputFile", tempDir.resolve("missing.json").toString())
                .toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
    }

    private static StepExecution findStep(JobExecution execution, String name) {
        return execution.getStepExecutions().stream()
                .filter(s -> name.equals(s.getStepName()))
                .findFirst()
                .orElseThrow();
    }

    private static boolean hasRetryableCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof RetryableSystemException) {
                return true;
            }
        }
        return false;
    }
}
