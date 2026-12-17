package com.example.batch.sample.job05_api_import;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;

import com.example.batch.core.exception.SystemException;
import com.example.batch.core.item.CountingItemStreamReader;
import com.example.batch.core.tasklet.TableCountCheckTasklet;

/**
 * サンプル05: 取込 Step の取得件数が件数 API の件数と一致することを確かめる Tasklet（{@code sample05.02CountCheckStep}）。
 *
 * <p>2つの件数は、{@link JobRepository#getJobExecutions} で同じ JobInstance のすべての実行を読み、件数 Step
 * （{@link ApiUserCountTasklet}）と取込 Step の Step の {@code ExecutionContext} から取る。比べ方は batch-core の
 * {@link TableCountCheckTasklet} に委ねる（最小件数＝最大件数＝件数 API の件数。不一致は {@code BusinessException}）。</p>
 *
 * <p><b>Job の ExecutionContext を使わない理由:</b> Job の {@code ExecutionContext} は Step の終了後に別に保存される。
 * Step の完了の記録の後・Job の {@code ExecutionContext} の保存の前にプロセスが落ちると値が失われ、完了済みの Step は
 * リスタートで再実行されないため取り戻せない。取得件数が失われると誤って異常終了し、件数 API の件数が失われると
 * 突き合わせが飛ばされていた（Issue #139。architecture.md §6.1）。Step の {@code ExecutionContext} は Step の処理と
 * 同じトランザクションで保存されるため、このずれが起きない。</p>
 *
 * <p><b>2つの件数で選び方が違う理由:</b></p>
 * <ul>
 *   <li>取得件数は {@link CountingItemStreamReader} がリスタートで前回の値を引き継いで足していく累計なので、
 *       件数のキーを持つ取込 Step の実行のうち ID が最大のものの値が全実行分の件数になる（全実行の値を足すと
 *       二重に数える）。再実行の Step の {@code ExecutionContext} が前回の写しで始まっても、写しも同じ累計を
 *       持つため、値を書いた実行は見ない</li>
 *   <li>件数 API の件数はその実行で取得した値である。リスタートで再実行する件数 Step の {@code ExecutionContext} は
 *       前回の実行の写しで始まるため、再実行が件数をコミットする前に失敗すると、写しの件数がその実行の件数として残る。
 *       そのため、件数を書いた StepExecution の ID（{@link ApiUserCountTasklet#COUNT_STEP_EXECUTION_ID_KEY}）が
 *       その実行自身の ID と一致するものだけを候補にし、その中で ID が最大のものの値を使う。ID のキーが無い実行は
 *       改修前のコードが書いた記録として、自身の書いたものとみなす（Issue #141 と同じ扱い）</li>
 * </ul>
 *
 * <p>ジョブパラメータ {@code inputFile} を指定した実行は件数 API を呼ばないため、突き合わせを行わずに終わる。
 * API から取り込む実行で件数 API の件数が見つからない時は、突き合わせを飛ばさず {@link SystemException} で
 * 異常終了する（件数 Step の値が失われた場合に、突き合わせを飛ばして正常終了しないため。Issue #139）。</p>
 */
public class ApiUserCountCheckTasklet implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(ApiUserCountCheckTasklet.class);

    private final JobRepository jobRepository;

    private final String countStepName;

    private final String importStepName;

    private final String readCounterName;

    /**
     * Tasklet を作る。
     *
     * @param jobRepository   同じ JobInstance の全実行を読むための JobRepository
     * @param countStepName   件数 Step の名前
     * @param importStepName  取込 Step の名前
     * @param readCounterName 取得件数を数える {@link CountingItemStreamReader} の名前
     */
    public ApiUserCountCheckTasklet(JobRepository jobRepository, String countStepName, String importStepName,
            String readCounterName) {
        this.jobRepository = jobRepository;
        this.countStepName = countStepName;
        this.importStepName = importStepName;
        this.readCounterName = readCounterName;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws Exception {
        JobExecution jobExecution = contribution.getStepExecution().getJobExecution();
        if (InputSourceDecider.isFileInput(jobExecution.getJobParameters().getString("inputFile"))) {
            // inputFile 指定時は件数 API を呼ばないため、突き合わせる相手が無い
            log.info("件数APIを呼んでいないため、件数の突き合わせを行いません");
            return RepeatStatus.FINISHED;
        }
        Iterable<JobExecution> executions = jobRepository.getJobExecutions(jobExecution.getJobInstance());
        long apiUserCount = apiUserCount(executions);
        long readCount = readCount(executions);
        // 取得件数が件数 API の件数と一致すること（最小＝最大＝API の件数）。取りこぼしを正常終了で見逃さない
        return new TableCountCheckTasklet("APIユーザーの取得件数", () -> readCount, apiUserCount, apiUserCount)
                .execute(contribution, chunkContext);
    }

    /**
     * 件数 Step の実行のうち、件数を自分で書いたもので ID が最大のものの件数 API の件数を返す。
     */
    private long apiUserCount(Iterable<JobExecution> executions) {
        StepExecution latest = null;
        for (JobExecution execution : executions) {
            for (StepExecution step : execution.getStepExecutions()) {
                if (countStepName.equals(step.getStepName())
                        && step.getExecutionContext().containsKey(ApiUserCountTasklet.COUNT_KEY)
                        && writtenBySelf(step)
                        && (latest == null || step.getId() > latest.getId())) {
                    latest = step;
                }
            }
        }
        if (latest == null) {
            throw new SystemException("件数APIの件数が見つかりません。件数の突き合わせを行えないため異常終了します: step="
                    + countStepName);
        }
        return latest.getExecutionContext().getLong(ApiUserCountTasklet.COUNT_KEY);
    }

    /**
     * 取込 Step の実行のうち、取得件数のキーを持つもので ID が最大のものの取得件数（累計）を返す。
     */
    private long readCount(Iterable<JobExecution> executions) {
        String key = CountingItemStreamReader.countKey(readCounterName);
        Long latestId = null;
        long latestCount = 0L;
        for (JobExecution execution : executions) {
            for (StepExecution step : execution.getStepExecutions()) {
                if (importStepName.equals(step.getStepName())
                        && step.getExecutionContext().get(key) instanceof Number count
                        && (latestId == null || step.getId() > latestId)) {
                    latestId = step.getId();
                    latestCount = count.longValue();
                }
            }
        }
        if (latestId == null) {
            // 取込 Step が件数をコミットせずに終わることは突き合わせ Step まで進む実行では無い。
            // 無いのは名前の不一致などの設定の誤りで、件数の不一致だけでは原因が分からないため知らせる
            log.warn("取込Stepの取得件数が見つかりません。取得件数を0件とします: counterName={}", readCounterName);
            return 0L;
        }
        return latestCount;
    }

    /**
     * 件数 Step の実行の件数が、その実行自身の書いたものかを返す。
     *
     * <p>件数を書いた実行の ID のキーが無い（改修前のコードが書いた）時は、自身の書いたものとして扱う。</p>
     */
    private static boolean writtenBySelf(StepExecution step) {
        ExecutionContext context = step.getExecutionContext();
        String idKey = ApiUserCountTasklet.COUNT_STEP_EXECUTION_ID_KEY;
        if (!context.containsKey(idKey)) {
            return true;
        }
        return context.getLong(idKey) == step.getId();
    }
}
