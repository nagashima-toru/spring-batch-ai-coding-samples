package com.example.batch.sample.job_announcement_notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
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

    /** JobInstance の最後の Step2 の実行（前回の JobExecution のもの）に件数を置く。 */
    private void lastRegionCheck(int regionErrorCount) {
        JobExecution previous = new JobExecution(1L, jobInstance, new JobParameters());
        StepExecution regionCheck = new StepExecution(1L, STEP_NAME, previous);
        regionCheck.getExecutionContext()
                .putInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, regionErrorCount);
        when(jobRepository.getLastStepExecution(jobInstance, STEP_NAME)).thenReturn(regionCheck);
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
    void Step2の実行が無い場合はExitStatusを変更しない() {
        when(jobRepository.getLastStepExecution(jobInstance, STEP_NAME)).thenReturn(null);
        JobExecution execution = jobExecution(BatchStatus.COMPLETED, ExitStatus.COMPLETED);

        listener.afterJob(execution);

        assertThat(execution.getExitStatus().getExitCode()).isEqualTo(ExitStatus.COMPLETED.getExitCode());
    }
}
