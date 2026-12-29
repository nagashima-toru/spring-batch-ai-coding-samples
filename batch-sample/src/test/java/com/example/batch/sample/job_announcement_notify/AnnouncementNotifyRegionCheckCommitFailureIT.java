package com.example.batch.sample.job_announcement_notify;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.example.batch.core.execution.BatchExitCodes;
import com.example.batch.sample.AbstractJobIT;

/**
 * ANNOUNCE-001（お知らせ通知）の Step2 のコミット結果が不明な場合の結合テスト（Issue #143）。
 *
 * <p>Step2 のコミットを実際にロールバックまたはコミットしてから例外を投げ、結果が不明な状態を作る。
 * 是正してリスタートした後、警告ログの区域エラーの件数が実際の件数と等しいことを確かめる（詳細設計書 §5）。</p>
 *
 * <p>DataSource を差し替えるとアプリケーションコンテキストが別になるため、
 * {@link AnnouncementNotifyJobIT} とは別のクラスにする。</p>
 */
class AnnouncementNotifyRegionCheckCommitFailureIT extends AbstractJobIT {

    @Autowired
    private JobOperator jobOperator;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    @Qualifier("announcementNotifyJob")
    private Job job;

    @Autowired
    private CommitFailureInjector injector;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        injector.reset();
        truncateAppTable("mail_send");
        truncateAppTable("family_relation");
        truncateAppTable("announcement_region");
        truncateAppTable("announcement");
        truncateAppTable("app_user");
        truncateAppTable("zip_code_master");
        jdbcTemplate.update("INSERT INTO app.zip_code_master (zip_code, prefecture_code, city_code) "
                + "VALUES ('1000001', '13', '13101')");
        jdbcTemplate.update("INSERT INTO app.app_user (user_id, user_name, email, zip_code) "
                + "VALUES (101, '区域内本人', 'taro@example.com', '1000001')");
        // 正常なお知らせ1と、郵便番号に展開できないお知らせ2・3（実際の区域エラーは2件）
        insertAnnouncement(1, "13", "13101");
        insertAnnouncement(2, "99", "99999");
        insertAnnouncement(3, "99", "99999");
    }

    @Test
    void Step2のコミットが結果不明で実際はロールバックしていた場合＿リスタート後の警告ログの件数が実際の件数と等しい() throws Exception {
        injector.arm(Outcome.ROLLED_BACK);

        JobExecution first = jobOperator.start(job, parameters());

        assertThat(injector.fired()).isTrue();
        assertThat(first.getStatus()).isEqualTo(BatchStatus.UNKNOWN);
        assertThat(announcementStatus(2)).isEqualTo("1");
        assertThat(announcementStatus(3)).isEqualTo("1");
        StepExecution regionCheck = lastRegionCheckStep(first);
        assertThat(regionCheck.getStatus()).isEqualTo(BatchStatus.UNKNOWN);
        assertThat(regionCheck.getExecutionContext().containsKey(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT)).isFalse();
        assertThat(regionCheck.getExecutionContext().containsKey(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT_STEP_EXECUTION_ID)).isFalse();

        assertRestartLogsActualRegionErrorCount(first);
    }

    @Test
    void Step2のコミットが結果不明で実際はコミット済みの場合＿リスタート後の警告ログの件数が実際の件数と等しい() throws Exception {
        injector.arm(Outcome.COMMITTED);

        JobExecution first = jobOperator.start(job, parameters());

        assertThat(injector.fired()).isTrue();
        assertThat(first.getStatus()).isEqualTo(BatchStatus.UNKNOWN);
        assertThat(announcementStatus(2)).isEqualTo("9");
        assertThat(announcementStatus(3)).isEqualTo("9");
        StepExecution regionCheck = lastRegionCheckStep(first);
        assertThat(regionCheck.getStatus()).isEqualTo(BatchStatus.STARTED);
        assertThat(regionCheck.getExecutionContext().getInt(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT)).isEqualTo(2);
        assertThat(regionCheck.getExecutionContext().getLong(
                AnnouncementRegionCheckTasklet.STEP_CONTEXT_KEY_REGION_ERROR_COUNT_STEP_EXECUTION_ID))
                .isEqualTo(regionCheck.getId());

        assertRestartLogsActualRegionErrorCount(first);
    }

    /** 1回目の実行を是正してリスタートし、完走・警告終了・警告ログの件数を検証する。 */
    private void assertRestartLogsActualRegionErrorCount(JobExecution first) throws Exception {
        markAsFailed(first);
        Logger logger = (Logger) LoggerFactory.getLogger(RegionErrorWarningJobExecutionListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        JobExecution restarted;
        try {
            restarted = jobOperator.restart(jobRepository.getJobExecution(first.getId()));
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        long actualRegionErrorCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM app.announcement WHERE status = '9'", Long.class);
        assertThat(actualRegionErrorCount).isEqualTo(2);
        List<String> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(warnings).containsExactly(
                "区域展開不能のお知らせが発生したため警告終了とします: regionErrorCount=" + actualRegionErrorCount);
    }

    /** 運用の是正手順と同じく、完了していない Step の実行とジョブの実行を FAILED にする。 */
    private void markAsFailed(JobExecution execution) {
        jdbcTemplate.update("UPDATE batch.batch_step_execution "
                + "SET status = 'FAILED', exit_code = 'FAILED', end_time = now() "
                + "WHERE job_execution_id = ? AND status <> 'COMPLETED'", execution.getId());
        jdbcTemplate.update("UPDATE batch.batch_job_execution "
                + "SET status = 'FAILED', exit_code = 'FAILED', end_time = now() "
                + "WHERE job_execution_id = ?", execution.getId());
    }

    private StepExecution lastRegionCheckStep(JobExecution execution) {
        return Objects.requireNonNull(jobRepository.getLastStepExecution(
                execution.getJobInstance(), AnnouncementNotifyJobConfig.REGION_CHECK_STEP_NAME));
    }

    private JobParameters parameters() {
        return uniqueParameters()
                .addLocalDateTime("scheduledTime", LocalDateTime.now())
                .addString("errorFile", tempDir.resolve("announce_error.txt").toString())
                .toJobParameters();
    }

    private void insertAnnouncement(long id, String prefectureCode, String cityCode) {
        jdbcTemplate.update("INSERT INTO app.announcement (announcement_id, title, body, status, created_at) "
                + "VALUES (?, 'お知らせ', '本文', '0', CURRENT_TIMESTAMP)", id);
        jdbcTemplate.update("INSERT INTO app.announcement_region "
                + "(announcement_id, region_seq, prefecture_code, city_code) VALUES (?, 1, ?, ?)",
                id, prefectureCode, cityCode);
    }

    private String announcementStatus(long id) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM app.announcement WHERE announcement_id = ?", String.class, id);
    }

    /** コミットが例外になった時の、実際の DB 側の結果。 */
    enum Outcome {
        ROLLED_BACK,
        COMMITTED
    }

    /**
     * DataSource を包み、Step2 の更新を含むトランザクションのコミットに1回だけ失敗を注入する。
     */
    static class CommitFailureInjector implements BeanPostProcessor {

        private static final String REGION_CHECK_SQL_FRAGMENT = "SET status = '9'";

        private final AtomicReference<Outcome> armed = new AtomicReference<>();

        private final AtomicBoolean fired = new AtomicBoolean();

        void arm(Outcome outcome) {
            armed.set(outcome);
        }

        void reset() {
            armed.set(null);
            fired.set(false);
        }

        boolean fired() {
            return fired.get();
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof DataSource dataSource)) {
                return bean;
            }
            return new DelegatingDataSource(dataSource) {
                @Override
                public Connection getConnection() throws SQLException {
                    return wrap(super.getConnection());
                }
            };
        }

        private Connection wrap(Connection target) {
            AtomicBoolean regionCheck = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[] {Connection.class },
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName())
                                && ((String) args[0]).contains(REGION_CHECK_SQL_FRAGMENT)) {
                            regionCheck.set(true);
                        }
                        if ("commit".equals(method.getName()) && regionCheck.get()) {
                            failCommitIfArmed(target);
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        private void failCommitIfArmed(Connection target) throws SQLException {
            Outcome outcome = armed.getAndSet(null);
            if (outcome == null) {
                return;
            }
            if (outcome == Outcome.COMMITTED) {
                target.commit();
            } else {
                target.rollback();
            }
            fired.set(true);
            throw new SQLException("テストで注入したコミットの失敗: " + outcome);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CommitFailureConfig {

        @Bean
        static CommitFailureInjector commitFailureInjector() {
            return new CommitFailureInjector();
        }
    }
}
