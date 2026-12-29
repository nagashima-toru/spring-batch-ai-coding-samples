package com.example.batch.core.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.example.batch.core.config.BatchCoreAutoConfiguration;
import com.example.batch.core.exception.CumulativeBusinessSkipPolicy;
import com.example.batch.core.execution.BatchExitCodes;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * {@link LoggingJobExecutionListener} の、リスタートをまたいだ警告終了の判定の単体テスト（Issue #138）。
 *
 * <p>リスナーは {@code new} せず、自動構成からモックの {@link JobRepository} とともに得る
 * （リスナーが前回までの実行を {@link JobRepository} から読む形に変わっても、このテストを書き換えずに使えるようにするため）。</p>
 */
class LoggingJobExecutionListenerAcrossRestartTest {

    private static final String IMPORT_STEP = "importStep";

    private static final String NEXT_STEP = "nextStep";

    private final JobRepository jobRepository = mock(JobRepository.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(BatchCoreAutoConfiguration.class))
            .withBean(JobRepository.class, () -> jobRepository);

    @Test
    void Skipした取込Stepの完了の記録後にJobのExecutionContextを保存する前に落ちた場合＿リスタートで完走すると警告終了にする() {
        JobInstance instance = new JobInstance(1L, "testJob");
        LocalDateTime start = LocalDateTime.now().minusMinutes(10);

        // 前回の実行：取込 Step は Skip 1件で COMPLETED を記録し、その累計は Step の ExecutionContext に残っている。
        // Job の ExecutionContext に累計を保存する前に落ち、是正手順で FAILED に直された
        JobExecution previous = new JobExecution(1L, instance, new JobParameters());
        previous.setStatus(BatchStatus.FAILED);
        previous.setExitStatus(ExitStatus.FAILED);
        previous.setStartTime(start);
        previous.setEndTime(start.plusMinutes(1));
        StepExecution previousImport = new StepExecution(10L, IMPORT_STEP, previous);
        previousImport.setStatus(BatchStatus.COMPLETED);
        previousImport.setExitStatus(ExitStatus.COMPLETED);
        previousImport.setStartTime(start);
        previousImport.setEndTime(start.plusSeconds(30));
        previousImport.getExecutionContext().putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 1L);
        previous.addStepExecution(previousImport);

        // 今回の実行（リスタート）：取込 Step は完了済みのため飛ばされ、後続の Step（Skip 0件）だけが動いて完走した。
        // Job の ExecutionContext には累計が無い
        JobExecution current = new JobExecution(2L, instance, new JobParameters());
        current.setStatus(BatchStatus.COMPLETED);
        current.setExitStatus(ExitStatus.COMPLETED);
        current.setStartTime(start.plusMinutes(5));
        current.setEndTime(start.plusMinutes(6));
        StepExecution currentNext = new StepExecution(11L, NEXT_STEP, current);
        currentNext.setStatus(BatchStatus.COMPLETED);
        currentNext.setExitStatus(ExitStatus.COMPLETED);
        currentNext.setStartTime(start.plusMinutes(5));
        currentNext.setEndTime(start.plusMinutes(6));
        current.addStepExecution(currentNext);

        // JobRepository は同じ JobInstance の実行を新しい順に返す
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(current, previous));

        runner.run(context -> {
            LoggingJobExecutionListener listener = context.getBean(LoggingJobExecutionListener.class);

            listener.afterJob(current);

            assertThat(current.getExitStatus().getExitCode())
                    .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        });
    }

    @Test
    void 再実行のStepがコミット前に失敗し前回の累計の写しが残った場合＿累計を二重に数えない() {
        JobInstance instance = new JobInstance(1L, "testJob");
        LocalDateTime start = LocalDateTime.now().minusMinutes(30);

        // 1回目：取込 Step は Skip 1件のチャンクをコミットし（累計1）、完了の記録前に落ちた
        JobExecution first = failedExecution(1L, instance, start);
        first.addStepExecution(importStepExecution(10L, first, BatchStatus.FAILED, 1L, 0L));

        // 2回目：取込 Step の ExecutionContext は1回目の写し（累計1）で始まり、チャンクをコミットする前に失敗した
        JobExecution second = failedExecution(2L, instance, start.plusMinutes(5));
        second.addStepExecution(importStepExecution(20L, second, BatchStatus.FAILED, 1L, 0L));

        // 3回目：取込 Step は今回 Skip せずに完走した（累計は前回の1を引き継いで1のまま）
        JobExecution current = new JobExecution(3L, instance, new JobParameters());
        current.setStatus(BatchStatus.COMPLETED);
        current.setExitStatus(ExitStatus.COMPLETED);
        current.setStartTime(start.plusMinutes(10));
        current.setEndTime(start.plusMinutes(11));
        current.addStepExecution(importStepExecution(30L, current, BatchStatus.COMPLETED, 1L, 0L));

        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(current, second, first));

        runner.run(context -> {
            LoggingJobExecutionListener listener = context.getBean(LoggingJobExecutionListener.class);

            List<String> warnings = captureWarnings(() -> listener.afterJob(current));

            assertThat(current.getExitStatus().getExitCode())
                    .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
            // 3つの実行の値（1＋1＋1）を足さず、最後の実行の累計1だけを数える
            assertThat(warnings).containsExactly(
                    "Skipが発生したため警告終了とします: skipCount=0 cumulativeSkipCount=1");
        });
    }

    @Test
    void リスタートで累計が増えた場合＿最後の実行の累計だけを使う() {
        JobInstance instance = new JobInstance(1L, "testJob");
        JobExecution previous = previousExecutionWithOneSkip(instance);
        JobExecution current = currentExecutionWithThreeSkipsInTotal(instance);
        // JobRepository は同じ JobInstance の実行を新しい順に返す
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(current, previous));

        runner.run(context -> {
            LoggingJobExecutionListener listener = context.getBean(LoggingJobExecutionListener.class);

            List<String> warnings = captureWarnings(() -> listener.afterJob(current));

            // 前回の累計1でも、足した4でもなく、最後の実行の累計3
            assertThat(warnings).containsExactly(
                    "Skipが発生したため警告終了とします: skipCount=2 cumulativeSkipCount=3");
        });
    }

    @Test
    void リスタートで累計が増えJobRepositoryが実行を古い順に返す場合＿最後の実行の累計だけを使う() {
        JobInstance instance = new JobInstance(1L, "testJob");
        JobExecution previous = previousExecutionWithOneSkip(instance);
        JobExecution current = currentExecutionWithThreeSkipsInTotal(instance);
        // 最後の実行は返る順ではなく StepExecution の ID で決まる（方式設計 §5.3）
        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(previous, current));

        runner.run(context -> {
            LoggingJobExecutionListener listener = context.getBean(LoggingJobExecutionListener.class);

            List<String> warnings = captureWarnings(() -> listener.afterJob(current));

            assertThat(warnings).containsExactly(
                    "Skipが発生したため警告終了とします: skipCount=2 cumulativeSkipCount=3");
        });
    }

    @Test
    void 累計を持つStepの実行が無く今回のSkipも0件の場合＿警告終了にしない() {
        JobInstance instance = new JobInstance(1L, "testJob");
        LocalDateTime start = LocalDateTime.now().minusMinutes(10);

        // 前回の実行：CumulativeBusinessSkipPolicy を使わない Step（累計のキーを持たない）が失敗した
        JobExecution previous = failedExecution(1L, instance, start);
        StepExecution previousStep = new StepExecution(10L, NEXT_STEP, previous);
        previousStep.setStatus(BatchStatus.FAILED);
        previousStep.setExitStatus(ExitStatus.FAILED);
        previousStep.getExecutionContext().putLong("otherKey", 5L);
        previous.addStepExecution(previousStep);

        // 今回の実行（リスタート）：Skip 0件で完走した
        JobExecution current = new JobExecution(2L, instance, new JobParameters());
        current.setStatus(BatchStatus.COMPLETED);
        current.setExitStatus(ExitStatus.COMPLETED);
        current.setStartTime(start.plusMinutes(5));
        current.setEndTime(start.plusMinutes(6));
        StepExecution currentStep = new StepExecution(11L, NEXT_STEP, current);
        currentStep.setStatus(BatchStatus.COMPLETED);
        currentStep.setExitStatus(ExitStatus.COMPLETED);
        current.addStepExecution(currentStep);

        when(jobRepository.getJobExecutions(instance)).thenReturn(List.of(current, previous));

        runner.run(context -> {
            LoggingJobExecutionListener listener = context.getBean(LoggingJobExecutionListener.class);

            listener.afterJob(current);

            assertThat(current.getExitStatus().getExitCode()).isEqualTo(ExitStatus.COMPLETED.getExitCode());
        });
    }

    /** 前回の実行：取込 Step が Skip 1件のチャンクをコミットした後（累計1）で失敗した。 */
    private static JobExecution previousExecutionWithOneSkip(JobInstance instance) {
        JobExecution previous = failedExecution(1L, instance, LocalDateTime.now().minusMinutes(10));
        previous.addStepExecution(importStepExecution(10L, previous, BatchStatus.FAILED, 1L, 1L));
        return previous;
    }

    /** 今回の実行（リスタート）：取込 Step が続きから動いて2件 Skip し（累計は前回の1と合わせて3）、完走した。 */
    private static JobExecution currentExecutionWithThreeSkipsInTotal(JobInstance instance) {
        LocalDateTime start = LocalDateTime.now().minusMinutes(5);
        JobExecution current = new JobExecution(2L, instance, new JobParameters());
        current.setStatus(BatchStatus.COMPLETED);
        current.setExitStatus(ExitStatus.COMPLETED);
        current.setStartTime(start);
        current.setEndTime(start.plusMinutes(1));
        current.addStepExecution(importStepExecution(20L, current, BatchStatus.COMPLETED, 3L, 2L));
        return current;
    }

    private static JobExecution failedExecution(long id, JobInstance instance, LocalDateTime start) {
        JobExecution execution = new JobExecution(id, instance, new JobParameters());
        execution.setStatus(BatchStatus.FAILED);
        execution.setExitStatus(ExitStatus.FAILED);
        execution.setStartTime(start);
        execution.setEndTime(start.plusMinutes(1));
        return execution;
    }

    /** 取込 Step の実行（Step の ExecutionContext に Skip の累計を持つ）を作る。 */
    private static StepExecution importStepExecution(long id, JobExecution jobExecution, BatchStatus status,
            long cumulativeSkipCount, long skipCount) {
        StepExecution step = new StepExecution(id, IMPORT_STEP, jobExecution);
        step.setStatus(status);
        step.setExitStatus(status == BatchStatus.COMPLETED ? ExitStatus.COMPLETED : ExitStatus.FAILED);
        step.setProcessSkipCount(skipCount);
        step.getExecutionContext().putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, cumulativeSkipCount);
        return step;
    }

    /** 対象リスナーのロガーに出た WARN の整形済みメッセージを取り込む。 */
    private static List<String> captureWarnings(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingJobExecutionListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}
