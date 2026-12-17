package com.example.batch.core.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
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
}
