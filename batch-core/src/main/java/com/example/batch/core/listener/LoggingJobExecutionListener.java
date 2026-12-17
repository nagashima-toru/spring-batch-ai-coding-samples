package com.example.batch.core.listener;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

import com.example.batch.core.exception.CumulativeBusinessSkipPolicy;
import com.example.batch.core.execution.BatchExitCodes;

/**
 * ジョブ開始・終了の標準ログ出力＋警告終了判定リスナー。
 *
 * <p><b>用途:</b> 全ジョブ共通の運用ログ（方式設計 §8）を出力する。個別ジョブで
 * 開始終了ログを実装してはならない（コーディング規約 §4.2）。</p>
 * <ul>
 *   <li>開始時: ジョブ名・パラメータを INFO 出力し、MDC に {@code jobName}・
 *       {@code jobExecutionId} を設定（以降の全ログに付与される）</li>
 *   <li>終了時: ステータス・所要時間・読取/書込/Skip 件数の合計を INFO 出力</li>
 *   <li>Skip が1件以上あり完走した場合、ExitStatus を
 *       {@code COMPLETED_WITH_WARNING} へ変更（警告終了＝終了コード2。方式設計 §5.3）。
 *       {@link CumulativeBusinessSkipPolicy} を使う Step は、{@link JobRepository} から読む同じ JobInstance の
 *       全実行の Step の ExecutionContext の累計（リスタートをまたいだ累計）でも判定する</li>
 *   <li>失敗時は失敗例外を ERROR 出力</li>
 * </ul>
 *
 * <p><b>使い方:</b> auto-configuration で Bean 登録される（{@link JobRepository} を注入する）。
 * 全ジョブの listener に追加する。</p>
 * <pre>{@code
 * new JobBuilder("importJob", jobRepository)
 *         .listener(loggingJobExecutionListener)
 *         .start(step).build();
 * }</pre>
 *
 * <p><b>拡張ポイント:</b> 警告終了の判定条件を変えたい場合は
 * {@link #isWarning(JobExecution)} をオーバーライドした Bean を業務側で定義する。</p>
 */
public class LoggingJobExecutionListener implements JobExecutionListener {

    private static final Logger log = LoggerFactory.getLogger(LoggingJobExecutionListener.class);

    private static final String MDC_JOB_NAME = "jobName";
    private static final String MDC_JOB_EXECUTION_ID = "jobExecutionId";

    private final JobRepository jobRepository;

    /**
     * @param jobRepository 同じ JobInstance の全実行の Step の ExecutionContext（Skip の累計）を読むための JobRepository
     */
    public LoggingJobExecutionListener(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    @Override
    public void beforeJob(JobExecution jobExecution) {
        MDC.put(MDC_JOB_NAME, jobExecution.getJobInstance().getJobName());
        MDC.put(MDC_JOB_EXECUTION_ID, String.valueOf(jobExecution.getId()));
        log.info("ジョブ開始: jobName={} executionId={} parameters={}",
                jobExecution.getJobInstance().getJobName(), jobExecution.getId(), jobExecution.getJobParameters());
    }

    @Override
    public void afterJob(JobExecution jobExecution) {
        try {
            long readCount = 0;
            long writeCount = 0;
            long skipCount = 0;
            for (StepExecution step : jobExecution.getStepExecutions()) {
                readCount += step.getReadCount();
                writeCount += step.getWriteCount();
                skipCount += step.getSkipCount();
            }

            if (jobExecution.getStatus() == BatchStatus.COMPLETED && isWarning(jobExecution)
                    && ExitStatus.COMPLETED.getExitCode().equals(jobExecution.getExitStatus().getExitCode())) {
                jobExecution.setExitStatus(BatchExitCodes.COMPLETED_WITH_WARNING);
                // 前回の実行でだけ Skip した場合は今回の skipCount が 0 になるため、リスタートをまたいだ累計も出す
                log.warn("Skipが発生したため警告終了とします: skipCount={} cumulativeSkipCount={}",
                        skipCount, cumulativeSkipCount(jobExecution));
            }

            log.info("ジョブ終了: jobName={} executionId={} status={} exitCode={} "
                            + "readCount={} writeCount={} skipCount={} elapsedMs={}",
                    jobExecution.getJobInstance().getJobName(), jobExecution.getId(),
                    jobExecution.getStatus(), jobExecution.getExitStatus().getExitCode(),
                    readCount, writeCount, skipCount, elapsedMillis(jobExecution));

            if (jobExecution.getStatus() != BatchStatus.COMPLETED) {
                jobExecution.getAllFailureExceptions()
                        .forEach(t -> log.error("ジョブ失敗原因: {}", t.getMessage(), t));
            }
        } finally {
            MDC.remove(MDC_JOB_NAME);
            MDC.remove(MDC_JOB_EXECUTION_ID);
        }
    }

    /**
     * 警告終了とすべきかを判定する。既定では Skip 件数が1件以上の場合に警告とする。
     *
     * <p>今回の実行の Step の Skip 件数に加え、{@link CumulativeBusinessSkipPolicy} が Step の ExecutionContext に
     * 保存した Skip の累計を {@link JobRepository} から読んで見る。完了済みでリスタートでは再実行されない Step の累計も
     * {@link JobRepository} に残っているため、前回の実行で Skip しリスタートでは Skip しなかった場合も警告になる
     * （方式設計 §5.3・§6.1）。</p>
     *
     * @param jobExecution 完走したジョブの実行情報
     * @return 警告終了とする場合 true
     */
    protected boolean isWarning(JobExecution jobExecution) {
        long currentSkipCount = jobExecution.getStepExecutions().stream()
                .mapToLong(StepExecution::getSkipCount)
                .sum();
        return currentSkipCount > 0 || cumulativeSkipCount(jobExecution) > 0;
    }

    /**
     * {@link CumulativeBusinessSkipPolicy} が Step の ExecutionContext に保存した Skip の累計（前回までの実行を含む）を、
     * 同じ JobInstance の全実行から読んで全 Step 分を合計して返す。同ポリシーを使わないジョブでは 0。
     *
     * <p>Step 名ごとに、キー {@link CumulativeBusinessSkipPolicy#SKIP_COUNT_KEY} を持つ StepExecution のうち ID が最大のもの
     * の値だけを使う。Skip の累計はリスタートで前回の値を引き継いで足していく累計で、最後にコミットした値がそのまま
     * 全実行分の値になるため。Spring Batch 6.1 は再実行の Step の ExecutionContext を前回の写しで作り、Step を動かす前に
     * 保存するが、写しも同じ累計を持つので、値を書いた実行の ID は記録しない。全実行の値を足すと写しを二重に数える
     * （方式設計 §5.3・§6.1、Issue #138）。</p>
     */
    private long cumulativeSkipCount(JobExecution jobExecution) {
        // Step 名 → その Step 名で累計を持つ StepExecution のうち ID が最大のもの
        Map<String, StepExecution> latestByStepName = new HashMap<>();
        for (JobExecution execution : jobRepository.getJobExecutions(jobExecution.getJobInstance())) {
            for (StepExecution step : execution.getStepExecutions()) {
                if (!step.getExecutionContext().containsKey(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY)) {
                    continue;
                }
                latestByStepName.merge(step.getStepName(), step,
                        (current, candidate) -> candidate.getId() > current.getId() ? candidate : current);
            }
        }
        long total = 0;
        for (StepExecution step : latestByStepName.values()) {
            ExecutionContext context = step.getExecutionContext();
            total += context.getLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY);
        }
        return total;
    }

    private long elapsedMillis(JobExecution jobExecution) {
        LocalDateTime start = jobExecution.getStartTime();
        if (start == null) {
            return 0;
        }
        LocalDateTime end = jobExecution.getEndTime() != null ? jobExecution.getEndTime() : LocalDateTime.now();
        return Duration.between(start, end).toMillis();
    }
}
