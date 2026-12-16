package com.example.batch.sample.job_announcement_notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;

import com.example.batch.core.execution.BatchExitCodes;

/**
 * ANNOUNCE-001 専用: 区域展開不能（Step2）による警告終了判定リスナー。
 *
 * <p><b>用途:</b> 共通の {@code loggingJobExecutionListener}（Skip 発生時の警告判定）に加えて、
 * 「通知区域が郵便番号マスタに1件も展開できないお知らせが発生した」場合も警告終了（終了コード2）
 * とする（詳細設計書 §3）。共通 Bean {@code LoggingJobExecutionListener} を継承する実装は、
 * Uber-jar 構成で全ジョブ Config が単一 Spring コンテキストに同居するため
 * {@code @ConditionalOnMissingBean} の型衝突を起こし他ジョブの Bean 解決を壊すおそれがある
 * （設計レビューで検出）。そのため本クラスは {@link JobExecutionListener} を直接実装し、
 * 共通リスナーと**併用**する。</p>
 *
 * <p><b>使い方:</b> {@code loggingJobExecutionListener} とあわせて Job の {@code .listener()} に
 * 追加する。区域展開不能件数は {@link AnnouncementRegionCheckTasklet} が Step2 の
 * {@code ExecutionContext} へ、お知らせの更新と同じトランザクションで記録する。Step2 は一度完了すると
 * リスタートで再実行されず、リスタートの {@code JobExecution} には Step2 の実行が含まれないため、
 * 本クラスは {@link JobRepository#getJobExecutions} で JobInstance のすべての実行を読み、Step2 の実行ごとの
 * 件数を合計する。最後の実行だけを読まないのは、Step2 のコミット後・完了の記録前にプロセスが落ちると
 * Step2 がリスタートで再実行され、その実行の件数は0になるため（再実行の更新は {@code status='1'} の残りだけが
 * 対象なので、実行ごとの件数は重ならない。詳細設計書 §5、Issue #136）。</p>
 */
public class RegionErrorWarningJobExecutionListener implements JobExecutionListener {

    private static final Logger log = LoggerFactory.getLogger(RegionErrorWarningJobExecutionListener.class);

    private final JobRepository jobRepository;
    private final String regionCheckStepName;

    /**
     * @param jobRepository       Step2 の実行を読むための JobRepository
     * @param regionCheckStepName Step2（区域展開チェック）の Step 名
     */
    public RegionErrorWarningJobExecutionListener(JobRepository jobRepository, String regionCheckStepName) {
        this.jobRepository = jobRepository;
        this.regionCheckStepName = regionCheckStepName;
    }

    @Override
    public void afterJob(JobExecution jobExecution) {
        if (jobExecution.getStatus() != BatchStatus.COMPLETED
                || !ExitStatus.COMPLETED.getExitCode().equals(jobExecution.getExitStatus().getExitCode())) {
            return;
        }
        int regionErrorCount = regionErrorCount(jobExecution);
        if (regionErrorCount > 0) {
            jobExecution.setExitStatus(BatchExitCodes.COMPLETED_WITH_WARNING);
            log.warn("区域展開不能のお知らせが発生したため警告終了とします: regionErrorCount={}", regionErrorCount);
        }
    }

    private int regionErrorCount(JobExecution jobExecution) {
        int total = 0;
        for (JobExecution execution : jobRepository.getJobExecutions(jobExecution.getJobInstance())) {
            for (StepExecution step : execution.getStepExecutions()) {
                if (regionCheckStepName.equals(step.getStepName())) {
                    total += step.getExecutionContext()
                            .getInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, 0);
                }
            }
        }
        return total;
    }
}
