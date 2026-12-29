package com.example.batch.sample.job_announcement_notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;

import com.example.batch.core.execution.BatchExitCodes;

class RegionErrorWarningJobExecutionListenerTest {

    private static final String STEP_NAME = "announcementNotify.02RegionCheckStep";

    private final JobRepository jobRepository = mock(JobRepository.class);

    private final RegionErrorWarningJobExecutionListener listener =
            new RegionErrorWarningJobExecutionListener(jobRepository, STEP_NAME);

    private final JobInstance jobInstance = new JobInstance(1L, "announcementNotifyJob");

    private JobExecution jobExecution(BatchStatus status, ExitStatus exitStatus) {
        JobExecution execution = new JobExecution(2L, jobInstance, new JobParameters());
        execution.setStatus(status);
        execution.setExitStatus(exitStatus);
        return execution;
    }

    /** JobInstance の実行ごとに、Step2 の件数（null は Step2 を実行していない実行）を置く。 */
    private void regionChecks(Integer... countsPerExecution) {
        List<JobExecution> executions = new ArrayList<>();
        long id = 1L;
        for (Integer count : countsPerExecution) {
            JobExecution execution = new JobExecution(id, jobInstance, new JobParameters());
            if (count != null) {
                StepExecution regionCheck = new StepExecution(id, STEP_NAME, execution);
                regionCheck.getExecutionContext()
                        .putInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, count);
                execution.addStepExecution(regionCheck);
            }
            execution.addStepExecution(new StepExecution(id + 100, "announcementNotify.03RegisterMailStep", execution));
            executions.add(execution);
            id++;
        }
        when(jobRepository.getJobExecutions(jobInstance)).thenReturn(executions);
    }

    private void lastRegionCheck(int regionErrorCount) {
        regionChecks(regionErrorCount, null);
    }

    @Test
    void 区域展開不能が0件の場合はExitStatusを変更しない() {
        lastRegionCheck(0);
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.COMPLETED.getExitCode());
    }

    @Test
    void 区域展開不能が1件以上の完走ジョブは警告ExitStatusへ変更する() {
        lastRegionCheck(1);
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void 区域展開不能があっても失敗ジョブのExitStatusは変更しない() {
        lastRegionCheck(1);
        JobExecution execution = jobExecution(BatchStatus.FAILED, ExitStatus.FAILED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
    }

    @Test
    void 今回の実行のJobのExecutionContextに件数が無くても前回のStep2の件数で警告ExitStatusへ変更する() {
        // Step2 の完了後、Job の ExecutionContext を保存する前にプロセスが落ちた後のリスタート（Issue #136）
        lastRegionCheck(2);
        JobExecution restarted = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(restarted);

        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void Step2がコミット後に完了を記録できず再実行された場合も最初の実行の件数で警告ExitStatusへ変更する() {
        // 1回目の Step2 が件数をコミットした後に落ち、リスタートで再実行された Step2 は0件になる（Issue #136）
        regionChecks(3, 0);
        JobExecution restarted = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(restarted);

        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void Step2の実行が無い場合はExitStatusを変更しない() {
        regionChecks((Integer) null);
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.COMPLETED.getExitCode());
    }

    @Test
    void Step2の再実行がコミット前に失敗し前回の件数の写しが残った場合＿区域エラーの件数を二重に数えない() {
        // 1回目の Step2 が件数3をコミットした後、完了の記録の前に落ちる。リスタートの Step2 は前回の
        // ExecutionContext の写し（件数3、書いた実行の ID 11）で始まり、件数をコミットする前に失敗する。
        // もう一度リスタートした Step2 は残りが無く0件で完走する。件数は3件だけ（Issue #141）
        JobExecution first = regionCheckExecution(1L, 11L, 3, 11L);
        first.setStatus(BatchStatus.FAILED);
        first.setExitStatus(ExitStatus.FAILED);
        JobExecution second = regionCheckExecution(2L, 12L, 3, 11L);
        second.setStatus(BatchStatus.FAILED);
        second.setExitStatus(ExitStatus.FAILED);
        JobExecution third = regionCheckExecution(3L, 13L, 0, 13L);
        third.setStatus(BatchStatus.COMPLETED);
        third.setExitStatus(ExitStatus.COMPLETED);
        when(jobRepository.getJobExecutions(jobInstance)).thenReturn(List.of(first, second, third));

        List<String> warnings = captureWarnings(() -> listener.afterJob(third));

        assertThat(third.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(warnings).containsExactly("区域展開不能のお知らせが発生したため警告終了とします: regionErrorCount=3");
    }

    @Test
    void Step2の件数に書いた実行のIDが無い場合＿改修前の記録として件数を数える() {
        // 改修前のコードが書いた Step2 の ExecutionContext には件数だけがあり、書いた実行の ID が無い。
        // リリースをまたいだリスタートで警告を失わないよう、件数をそのまま数える（詳細設計書 §3）
        regionChecks(2, null);
        JobExecution restarted = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        List<String> warnings = captureWarnings(() -> listener.afterJob(restarted));

        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(warnings).containsExactly("区域展開不能のお知らせが発生したため警告終了とします: regionErrorCount=2");
    }

    @Test
    void JobRepositoryの読み込みが例外の場合＿警告ExitStatusへ変更しERRORログとWARNログを出す() {
        givenReadingExecutionsFails();
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        List<ILoggingEvent> events = captureEvents(() -> listener.afterJob(execution));

        assertThat(execution.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(events).filteredOn(event -> event.getLevel() == Level.ERROR).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage())
                    .isEqualTo("区域エラーの件数の読み込みに失敗しました: jobName=announcementNotifyJob executionId=2");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("読み込み失敗");
        });
        assertThat(events).filteredOn(event -> event.getLevel() == Level.WARN)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("区域エラーの件数を読み込めなかったため警告終了とします");
    }

    @Test
    void JobRepositoryの読み込みが例外で業務が独自のExitStatusを設定している場合＿上書きしない() {
        givenReadingExecutionsFails();
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.NOOP);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.NOOP.getExitCode());
    }

    @Test
    void JobRepositoryの読み込みが例外で失敗ジョブの場合＿ExitStatusを変更しない() {
        givenReadingExecutionsFails();
        JobExecution execution = jobExecution(BatchStatus.FAILED, ExitStatus.FAILED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
    }

    private void givenReadingExecutionsFails() {
        when(jobRepository.getJobExecutions(jobInstance)).thenThrow(new IllegalStateException("読み込み失敗"));
    }

    /**
     * Step2 の実行を1つ持つ JobExecution を組み立てる。
     *
     * @param jobExecutionId        JobExecution の ID
     * @param stepExecutionId       Step2 の StepExecution の ID
     * @param regionErrorCount      Step2 の ExecutionContext の件数
     * @param writerStepExecutionId 件数を書いた Step2 の実行の ID（ExecutionContext に記録された値）
     */
    private JobExecution regionCheckExecution(
            long jobExecutionId, long stepExecutionId, int regionErrorCount, long writerStepExecutionId) {
        JobExecution execution = new JobExecution(jobExecutionId, jobInstance, new JobParameters());
        StepExecution regionCheck = new StepExecution(stepExecutionId, STEP_NAME, execution);
        regionCheck.getExecutionContext()
                .putInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, regionErrorCount);
        regionCheck.getExecutionContext().putLong(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT_STEP_EXECUTION_ID,
                writerStepExecutionId);
        execution.addStepExecution(regionCheck);
        return execution;
    }

    /** 対象リスナーのロガーに出た WARN の整形済みメッセージを取り込む。 */
    private static List<String> captureWarnings(Runnable action) {
        return captureEvents(action).stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    /** 対象リスナーのロガーに出たログを取り込む。 */
    private static List<ILoggingEvent> captureEvents(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(RegionErrorWarningJobExecutionListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return List.copyOf(appender.list);
    }
}
