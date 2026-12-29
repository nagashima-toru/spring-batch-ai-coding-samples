package com.example.batch.core.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

import com.example.batch.core.exception.CumulativeBusinessSkipPolicy;
import com.example.batch.core.execution.BatchExitCodes;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class LoggingJobExecutionListenerTest {

    private final JobRepository jobRepository = mock(JobRepository.class);

    private final LoggingJobExecutionListener listener = new LoggingJobExecutionListener(jobRepository);

    private final JobInstance instance = mock(JobInstance.class);

    private JobExecution jobExecution(BatchStatus status, ExitStatus exitStatus, long skipCount) {
        JobExecution execution = mock(JobExecution.class);
        StepExecution step = mock(StepExecution.class);
        when(instance.getJobName()).thenReturn("testJob");
        when(execution.getJobInstance()).thenReturn(instance);
        when(execution.getId()).thenReturn(1L);
        when(execution.getJobParameters()).thenReturn(new JobParameters());
        when(execution.getStatus()).thenReturn(status);
        when(execution.getExitStatus()).thenReturn(exitStatus);
        when(execution.getStartTime()).thenReturn(LocalDateTime.now().minusSeconds(1));
        when(execution.getEndTime()).thenReturn(LocalDateTime.now());
        when(step.getSkipCount()).thenReturn(skipCount);
        when(step.getStepName()).thenReturn("importStep");
        when(step.getExecutionContext()).thenReturn(new ExecutionContext());
        when(execution.getStepExecutions()).thenReturn(List.of(step));
        when(execution.getAllFailureExceptions()).thenReturn(List.of());
        when(execution.getExecutionContext()).thenReturn(new ExecutionContext());
        return execution;
    }

    /** JobRepository が返す前回の実行（取込 Step の ExecutionContext に Skip の累計を持つ）を作る。 */
    private static JobExecution previousExecution(long cumulativeSkipCount) {
        JobExecution previous = new JobExecution(0L, new JobInstance(1L, "testJob"), new JobParameters());
        previous.setStatus(BatchStatus.FAILED);
        previous.setExitStatus(ExitStatus.FAILED);
        StepExecution importStep = new StepExecution(10L, "importStep", previous);
        importStep.getExecutionContext().putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, cumulativeSkipCount);
        importStep.getExecutionContext().putLong("otherKey", 5L);
        previous.addStepExecution(importStep);
        return previous;
    }

    /** 読取・書込・Skip の件数を持つ Step の実行を作る。 */
    private static StepExecution stepExecution(long id, String stepName, JobExecution jobExecution,
            long readCount, long writeCount, long skipCount) {
        StepExecution step = new StepExecution(id, stepName, jobExecution);
        step.setReadCount(readCount);
        step.setWriteCount(writeCount);
        step.setProcessSkipCount(skipCount);
        return step;
    }

    /** 対象リスナーのロガーに出た INFO の整形済みメッセージを取り込む。 */
    private static List<String> captureInfos(Runnable action) {
        return messages(captureEvents(action), Level.INFO);
    }

    private static List<String> messages(List<ILoggingEvent> events, Level level) {
        return events.stream()
                .filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static List<ILoggingEvent> errors(List<ILoggingEvent> events) {
        return events.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .toList();
    }

    /** 対象リスナーのロガーに出たログを取り込む。 */
    private static List<ILoggingEvent> captureEvents(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingJobExecutionListener.class);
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

    private void givenReadingCumulativeSkipFails() {
        when(jobRepository.getJobExecutions(instance)).thenThrow(new IllegalStateException("読み込み失敗"));
    }

    private static void verifyWarningExitStatus(JobExecution execution) {
        ArgumentCaptor<ExitStatus> captor = ArgumentCaptor.forClass(ExitStatus.class);
        verify(execution).setExitStatus(captor.capture());
        assertThat(captor.getValue().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void Skipが発生した完走ジョブは警告ExitStatusへ変更する() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 3);

        listener.afterJob(execution);

        ArgumentCaptor<ExitStatus> captor = ArgumentCaptor.forClass(ExitStatus.class);
        verify(execution).setExitStatus(captor.capture());
        assertThat(captor.getValue().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void Skipなしの完走ジョブはExitStatusを変更しない() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 前回の実行でSkipしリスタートではSkipしなかった完走ジョブは警告ExitStatusへ変更する() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        // 前回の実行の取込 Step が Step の ExecutionContext に累計2件を残している（今回の実行では再実行されない）
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(execution, previousExecution(2L)));

        listener.afterJob(execution);

        ArgumentCaptor<ExitStatus> captor = ArgumentCaptor.forClass(ExitStatus.class);
        verify(execution).setExitStatus(captor.capture());
        assertThat(captor.getValue().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
    }

    @Test
    void 累計のSkip件数が0の完走ジョブはExitStatusを変更しない() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        // 前回の実行の取込 Step の累計は0件（累計のキー以外の値は数えない）
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(execution, previousExecution(0L)));

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 失敗ジョブはExitStatusを変更しない() {
        JobExecution execution = jobExecution(BatchStatus.FAILED, ExitStatus.FAILED, 5);

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void Skipがありstatusが完走でない場合＿ExitStatusがCOMPLETEDでも変更しない() {
        JobExecution execution = jobExecution(BatchStatus.STOPPED, ExitStatus.COMPLETED, 3);

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void Skipがあり完走したが業務が独自のExitStatusを設定している場合＿上書きしない() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.NOOP, 3);

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 複数のStepがある場合＿終了ログに読取と書込とSkipの件数の合計を出す() {
        LocalDateTime start = LocalDateTime.now().minusMinutes(1);
        JobExecution execution = new JobExecution(1L, new JobInstance(1L, "testJob"), new JobParameters());
        execution.setStatus(BatchStatus.COMPLETED);
        execution.setExitStatus(ExitStatus.COMPLETED);
        execution.setStartTime(start);
        execution.setEndTime(start.plusSeconds(30));
        execution.addStepExecution(stepExecution(10L, "importStep", execution, 100, 97, 3));
        execution.addStepExecution(stepExecution(11L, "nextStep", execution, 50, 48, 2));

        List<String> infos = captureInfos(() -> listener.afterJob(execution));

        assertThat(infos).singleElement().asString()
                .startsWith("ジョブ終了: ")
                .contains(" readCount=150 writeCount=145 skipCount=5 ");
    }

    @Test
    void beforeJobでMDCを設定しafterJobで解除する() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);

        listener.beforeJob(execution);
        assertThat(MDC.get("jobName")).isEqualTo("testJob");
        assertThat(MDC.get("jobExecutionId")).isEqualTo("1");

        listener.afterJob(execution);
        assertThat(MDC.get("jobName")).isNull();
        assertThat(MDC.get("jobExecutionId")).isNull();
    }

    @Test
    void 累計の読み込みが例外で今回のSkipが0件の場合＿警告ExitStatusへ変更する() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        givenReadingCumulativeSkipFails();

        listener.afterJob(execution);

        verifyWarningExitStatus(execution);
    }

    @Test
    void 累計の読み込みが例外で今回のSkipがある場合＿警告ExitStatusへ変更する() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 3);
        givenReadingCumulativeSkipFails();

        listener.afterJob(execution);

        verifyWarningExitStatus(execution);
    }

    @Test
    void 累計の読み込みが例外の場合＿ERRORログを1回だけ出し今回の件数で終了ログを出す() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 3);
        givenReadingCumulativeSkipFails();

        List<ILoggingEvent> events = captureEvents(() -> listener.afterJob(execution));

        assertThat(errors(events)).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).startsWith("Skip累計の読み込みに失敗しました");
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("読み込み失敗");
        });
        assertThat(messages(events, Level.WARN))
                .containsExactly("Skip累計を読み込めなかったため警告終了とします: skipCount=3");
        assertThat(messages(events, Level.INFO)).singleElement().asString()
                .startsWith("ジョブ終了: ")
                .contains(" skipCount=3 ");
    }

    @Test
    void 累計の読み込みが例外で業務が独自のExitStatusを設定している場合＿上書きしない() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.NOOP, 0);
        givenReadingCumulativeSkipFails();

        listener.afterJob(execution);

        verify(execution, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 今回Skipした場合＿JobRepositoryの読み込みは1回だけ() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 3);

        listener.afterJob(execution);

        verify(jobRepository, times(1)).getJobExecutions(instance);
    }

    @Test
    void 前回の実行でだけSkipした場合＿JobRepositoryの読み込みは1回だけ() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(execution, previousExecution(2L)));

        listener.afterJob(execution);

        verify(jobRepository, times(1)).getJobExecutions(instance);
    }

    @Test
    void isWarningをオーバーライドした場合＿その判定に従う() {
        JobExecution withoutSkip = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        JobExecution withSkip = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 3);

        overriding(true).afterJob(withoutSkip);
        overriding(false).afterJob(withSkip);

        verifyWarningExitStatus(withoutSkip);
        verify(withSkip, never()).setExitStatus(org.mockito.ArgumentMatchers.any());
    }

    /** isWarning が常に指定の値を返すリスナーを作る。 */
    private LoggingJobExecutionListener overriding(boolean warning) {
        return new LoggingJobExecutionListener(jobRepository) {
            @Override
            protected boolean isWarning(JobExecution jobExecution) {
                return warning;
            }
        };
    }

    @Test
    void 失敗ジョブの場合＿失敗原因ごとにERRORログを出す() {
        JobExecution execution = jobExecution(BatchStatus.FAILED, ExitStatus.FAILED, 0);
        when(execution.getAllFailureExceptions())
                .thenReturn(List.of(new IllegalStateException("原因1"), new IllegalArgumentException("原因2")));

        List<ILoggingEvent> events = captureEvents(() -> listener.afterJob(execution));

        assertThat(errors(events))
                .extracting(ILoggingEvent::getFormattedMessage, event -> event.getThrowableProxy().getClassName())
                .containsExactly(
                        tuple("ジョブ失敗原因: 原因1", IllegalStateException.class.getName()),
                        tuple("ジョブ失敗原因: 原因2", IllegalArgumentException.class.getName()));
    }

    @Test
    void 完走ジョブに失敗例外が残っている場合＿失敗原因のERRORログを出さない() {
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED, 0);
        when(execution.getAllFailureExceptions()).thenReturn(List.of(new IllegalStateException("原因1")));

        List<ILoggingEvent> events = captureEvents(() -> listener.afterJob(execution));

        assertThat(errors(events)).isEmpty();
    }
}
