package com.example.batch.sample.job_announcement_notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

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
 * Step2 がリスタートで再実行され、その実行の件数は0になるため（詳細設計書 §5、Issue #136）。</p>
 *
 * <p><b>件数を書いた実行の区別:</b> リスタートで再実行する Step2 の {@code ExecutionContext} は、前回の実行の
 * {@code ExecutionContext} の写しで始まる。再実行の Step2 が件数をコミットする前に失敗すると、写しの件数が
 * その実行の件数として残り、そのまま合計すると前回の件数を二重に数える。そのため、Step2 が件数と一緒に記録する
 * 「件数を書いた StepExecution の ID」がその Step2 の実行自身の ID と一致するものだけを合計する。ID のキーが無い
 * 実行（改修前のコードが書いたもの）は、リリースをまたいだリスタートで警告を失わないよう件数をそのまま数える
 * （詳細設計書 §3・§5、Issue #141）。</p>
 *
 * <p><b>読み込みが例外になった場合:</b> {@link JobRepository} の読み込みが例外になったら ERROR 出力し、
 * 完走したジョブは件数が分からないため警告終了とする。例外は投げ直さない（Spring Batch は {@code afterJob} の例外を
 * 握りつぶすため、投げても正常終了のままになる）。業務が独自の ExitStatus を設定した場合と失敗したジョブでは、
 * 読み込み自体をしないため ExitStatus は変わらない（詳細設計書 §3、Issue #165）。</p>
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
        int regionErrorCount;
        try {
            regionErrorCount = regionErrorCount(jobExecution);
        } catch (RuntimeException e) {
            log.error("区域エラーの件数の読み込みに失敗しました: jobName={} executionId={}",
                    jobExecution.getJobInstance().getJobName(), jobExecution.getId(), e);
            jobExecution.setExitStatus(BatchExitCodes.COMPLETED_WITH_WARNING);
            log.warn("区域エラーの件数を読み込めなかったため警告終了とします");
            return;
        }
        if (regionErrorCount > 0) {
            jobExecution.setExitStatus(BatchExitCodes.COMPLETED_WITH_WARNING);
            log.warn("区域展開不能のお知らせが発生したため警告終了とします: regionErrorCount={}", regionErrorCount);
        }
    }

    private int regionErrorCount(JobExecution jobExecution) {
        int total = 0;
        for (JobExecution execution : jobRepository.getJobExecutions(jobExecution.getJobInstance())) {
            for (StepExecution step : execution.getStepExecutions()) {
                if (regionCheckStepName.equals(step.getStepName()) && writtenBySelf(step)) {
                    total += step.getExecutionContext()
                            .getInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, 0);
                }
            }
        }
        return total;
    }

    /**
     * Step2 の実行の件数が、その実行自身の書いたものかを返す。
     *
     * <p>件数を書いた実行の ID のキーが無い（改修前のコードが書いた）時は、自身の書いたものとして扱う。</p>
     */
    private static boolean writtenBySelf(StepExecution step) {
        ExecutionContext context = step.getExecutionContext();
        String idKey = AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT_STEP_EXECUTION_ID;
        if (!context.containsKey(idKey)) {
            return true;
        }
        return context.getLong(idKey) == step.getId();
    }
}
