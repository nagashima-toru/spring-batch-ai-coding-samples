package com.example.batch.sample.job_announcement_notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.scope.context.StepContext;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;

class AnnouncementRegionCheckTaskletTest {

    private static final long STEP_EXECUTION_ID = 7L;

    private final AnnouncementMapper announcementMapper = mock(AnnouncementMapper.class);

    private final AnnouncementRegionCheckTasklet tasklet = new AnnouncementRegionCheckTasklet(announcementMapper);

    private ChunkContext chunkContext() {
        JobExecution jobExecution = new JobExecution(1L, new JobInstance(1L, "announcementNotifyJob"),
                new JobParameters());
        // StepExecution の ID は JobExecution の ID と違う値にして、記録する ID の取り違えを見分けられるようにする
        StepExecution stepExecution =
                new StepExecution(STEP_EXECUTION_ID, "announcementNotify.02RegionCheckStep", jobExecution);
        return new ChunkContext(new StepContext(stepExecution));
    }

    private int savedCount(ChunkContext chunkContext) {
        return chunkContext.getStepContext().getStepExecution().getExecutionContext()
                .getInt(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT, -1);
    }

    @Test
    void 展開不能なお知らせが0件ならStepのExecutionContextに0を記録して正常終了する() throws Exception {
        when(announcementMapper.markRegionUnresolved()).thenReturn(0);
        ChunkContext chunkContext = chunkContext();

        RepeatStatus result = tasklet.execute(null, chunkContext);

        assertThat(result).isEqualTo(RepeatStatus.FINISHED);
        assertThat(savedCount(chunkContext)).isZero();
    }

    @Test
    void 展開不能なお知らせがある場合はStepのExecutionContextへ件数を記録する() throws Exception {
        when(announcementMapper.markRegionUnresolved()).thenReturn(3);
        ChunkContext chunkContext = chunkContext();

        tasklet.execute(null, chunkContext);

        assertThat(savedCount(chunkContext)).isEqualTo(3);
    }

    @Test
    void 件数はJobのExecutionContextには記録しない() throws Exception {
        // Job の ExecutionContext は Step の後に別に保存され、その間に落ちると件数が失われる（Issue #136）
        when(announcementMapper.markRegionUnresolved()).thenReturn(3);
        ChunkContext chunkContext = chunkContext();

        tasklet.execute(null, chunkContext);

        assertThat(chunkContext.getStepContext().getStepExecution().getJobExecution().getExecutionContext()
                .containsKey(AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT)).isFalse();
    }

    @Test
    void 区域エラーを更新した場合＿件数を書いたStepExecutionのIDも記録する() throws Exception {
        // リスタートの Step2 は前回の実行の写しで始まるため、件数を書いた実行の ID で区別する（Issue #141）
        when(announcementMapper.markRegionUnresolved()).thenReturn(3);
        ChunkContext chunkContext = chunkContext();

        tasklet.execute(null, chunkContext);

        StepExecution stepExecution = chunkContext.getStepContext().getStepExecution();
        assertThat(stepExecution.getExecutionContext().getLong(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT_STEP_EXECUTION_ID))
                .isEqualTo(stepExecution.getId())
                .isEqualTo(STEP_EXECUTION_ID)
                .isNotEqualTo(stepExecution.getJobExecution().getId());
    }
}
