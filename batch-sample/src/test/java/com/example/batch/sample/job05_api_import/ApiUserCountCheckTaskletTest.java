package com.example.batch.sample.job05_api_import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;

import com.example.batch.core.exception.BusinessException;
import com.example.batch.core.exception.SystemException;
import com.example.batch.core.item.CountingItemStreamReader;

/**
 * {@link ApiUserCountCheckTasklet} の単体テスト。
 *
 * <p>{@link JobRepository} はモックにし、同じ JobInstance の実行（JobExecution・StepExecution）は実物で作る。</p>
 */
class ApiUserCountCheckTaskletTest {

    private static final String READ_COUNT_KEY = CountingItemStreamReader.countKey(
            Sample05JobConfig.USER_READ_COUNTER_NAME);

    private static final String COUNT_CHECK_STEP_NAME = "sample05.02CountCheckStep";

    private final JobRepository jobRepository = mock(JobRepository.class);

    private final ApiUserCountCheckTasklet tasklet = new ApiUserCountCheckTasklet(jobRepository,
            Sample05JobConfig.USER_COUNT_STEP_NAME, Sample05JobConfig.IMPORT_STEP_NAME,
            Sample05JobConfig.USER_READ_COUNTER_NAME);

    private final JobInstance jobInstance = new JobInstance(1L, "sample05ApiImportJob");

    /** 同じ JobInstance の実行（古い順）。最後の実行で突き合わせ Step を動かす。 */
    private final List<JobExecution> executions = new ArrayList<>();

    private final Logger taskletLogger = (Logger) LoggerFactory.getLogger(ApiUserCountCheckTasklet.class);

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void setUp() {
        appender.start();
        taskletLogger.addAppender(appender);
        when(jobRepository.getJobExecutions(jobInstance)).thenReturn(executions);
    }

    @AfterEach
    void tearDown() {
        taskletLogger.detachAppender(appender);
    }

    private JobExecution addJobExecution(long id, JobParameters parameters) {
        JobExecution execution = new JobExecution(id, jobInstance, parameters);
        executions.add(execution);
        return execution;
    }

    private JobExecution addJobExecution(long id) {
        return addJobExecution(id, new JobParameters());
    }

    /** 件数 Step の実行を足す。{@code writtenBy} が null なら件数を書いた実行の ID を記録しない（改修前の記録）。 */
    private StepExecution addCountStep(JobExecution execution, long id, long count, Long writtenBy) {
        StepExecution step = new StepExecution(id, Sample05JobConfig.USER_COUNT_STEP_NAME, execution);
        step.getExecutionContext().putLong(ApiUserCountTasklet.COUNT_KEY, count);
        if (writtenBy != null) {
            step.getExecutionContext().putLong(ApiUserCountTasklet.COUNT_STEP_EXECUTION_ID_KEY, writtenBy);
        }
        execution.addStepExecution(step);
        return step;
    }

    /** 取込 Step の実行を足す。{@code readCount} が null なら取得件数のキーを持たない。 */
    private StepExecution addImportStep(JobExecution execution, long id, Long readCount) {
        StepExecution step = new StepExecution(id, Sample05JobConfig.IMPORT_STEP_NAME, execution);
        if (readCount != null) {
            step.getExecutionContext().putLong(READ_COUNT_KEY, readCount);
        }
        execution.addStepExecution(step);
        return step;
    }

    /** 最後の実行で突き合わせ Step を動かす。 */
    private RepeatStatus runCountCheck(JobExecution execution, long stepId) throws Exception {
        StepExecution step = new StepExecution(stepId, COUNT_CHECK_STEP_NAME, execution);
        execution.addStepExecution(step);
        return tasklet.execute(new StepContribution(step), null);
    }

    private List<String> warnMessages() {
        return appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void 件数APIの件数と取得件数が一致する場合＿FINISHEDを返す() throws Exception {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 5L, 1L);
        addImportStep(execution, 2L, 5L);

        assertThat(runCountCheck(execution, 3L)).isEqualTo(RepeatStatus.FINISHED);
        assertThat(warnMessages()).isEmpty();
    }

    @Test
    void 取込Stepが複数回実行された場合＿IDが最大の実行の取得件数で突き合わせる() throws Exception {
        // 1回目：件数 Step が5件を取得し、取込 Step は3件をコミットして失敗
        JobExecution first = addJobExecution(1L);
        addCountStep(first, 1L, 5L, 1L);
        addImportStep(first, 2L, 3L);
        // 2回目（リスタート）：取込 Step は前回の3件を引き継いで続きを数え、累計5件
        JobExecution second = addJobExecution(2L);
        addImportStep(second, 4L, 5L);

        // 累計なので合計8件では比べず、ID が最大の実行の5件で比べて通る
        assertThat(runCountCheck(second, 5L)).isEqualTo(RepeatStatus.FINISHED);
    }

    @Test
    void 件数Stepの再実行がコミット前に失敗し前回の件数の写しが残った場合＿件数を書いた実行の件数で突き合わせる()
            throws Exception {
        // 1回目：件数 Step が5件を書いて ID を記録した
        JobExecution first = addJobExecution(1L);
        addCountStep(first, 1L, 5L, 1L);
        // 2回目：再実行の件数 Step は件数をコミットする前に失敗し、前回の写し（5件・ID は1回目）が残った
        JobExecution second = addJobExecution(2L);
        addCountStep(second, 3L, 5L, 1L);
        // 3回目：取込 Step が5件を取得した
        JobExecution third = addJobExecution(3L);
        addImportStep(third, 5L, 5L);

        assertThat(runCountCheck(third, 6L)).isEqualTo(RepeatStatus.FINISHED);
    }

    @Test
    void 件数Stepの再実行が件数を書き直した場合＿IDが最大の自分の記録の件数で突き合わせる() throws Exception {
        JobExecution first = addJobExecution(1L);
        addCountStep(first, 1L, 5L, 1L);
        // 2回目：再実行の件数 Step が自分で6件を書いた
        JobExecution second = addJobExecution(2L);
        addCountStep(second, 3L, 6L, 3L);
        addImportStep(second, 4L, 6L);

        assertThat(runCountCheck(second, 5L)).isEqualTo(RepeatStatus.FINISHED);
    }

    @Test
    void 件数を書いた実行のIDの記録が無い場合＿改修前の記録として件数を使う() throws Exception {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 5L, null);
        addImportStep(execution, 2L, 5L);

        assertThat(runCountCheck(execution, 3L)).isEqualTo(RepeatStatus.FINISHED);
    }

    @Test
    void API取込で件数APIの件数が見つからない場合＿突き合わせを飛ばさず異常終了する() {
        JobExecution execution = addJobExecution(1L);
        addImportStep(execution, 2L, 5L);

        assertThatThrownBy(() -> runCountCheck(execution, 3L))
                .isInstanceOf(SystemException.class)
                .hasMessageContaining("件数APIの件数が見つかりません");
    }

    @Test
    void 件数APIの件数と取得件数が一致しない場合＿BusinessExceptionをスローする() {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 6L, 1L);
        addImportStep(execution, 2L, 5L);

        assertThatThrownBy(() -> runCountCheck(execution, 3L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("APIユーザーの取得件数");
    }

    @Test
    void readCountとコミット済みの件数が異なる場合＿CountingItemStreamReaderの件数で突き合わせる() throws Exception {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 3L, 1L);
        StepExecution importStep = addImportStep(execution, 2L, 3L);
        importStep.setReadCount(99);

        assertThat(runCountCheck(execution, 3L)).isEqualTo(RepeatStatus.FINISHED);
    }

    @Test
    void 取得件数のキーが無い場合＿0件として突き合わせ警告ログを出す() throws Exception {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 0L, 1L);
        StepExecution importStep = addImportStep(execution, 2L, null);
        importStep.getExecutionContext().putLong("otherCounter.item.count", 4L);

        assertThat(runCountCheck(execution, 3L)).isEqualTo(RepeatStatus.FINISHED);
        assertThat(warnMessages()).anyMatch(m -> m.contains("取込Stepの取得件数が見つかりません。取得件数を0件とします"));
    }

    @Test
    void 取得件数のキーが無く件数APIの件数が1件以上の場合＿0件として比べ異常終了する() {
        JobExecution execution = addJobExecution(1L);
        addCountStep(execution, 1L, 5L, 1L);
        addImportStep(execution, 2L, null);

        assertThatThrownBy(() -> runCountCheck(execution, 3L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("件数 0");
    }

    @Test
    void inputFileを指定した場合＿件数を読まずにFINISHEDを返す() throws Exception {
        JobExecution execution = addJobExecution(1L, new JobParametersBuilder()
                .addString("inputFile", "batch-sample/data/in/api-users.json")
                .toJobParameters());
        addImportStep(execution, 1L, 2L);

        assertThat(runCountCheck(execution, 2L)).isEqualTo(RepeatStatus.FINISHED);
        verify(jobRepository, never()).getJobExecutions(any());
    }
}
