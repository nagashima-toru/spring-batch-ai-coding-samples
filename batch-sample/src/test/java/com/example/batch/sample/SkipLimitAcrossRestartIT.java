package com.example.batch.sample;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.TestPropertySource;

import com.example.batch.core.exception.CumulativeBusinessSkipPolicy;
import com.example.batch.core.execution.BatchExitCodes;

/**
 * Skip 上限をリスタートをまたいだ累計で判定することの結合テスト（Issue #128。architecture.md §5.2・§5.3）。
 *
 * <p>Skip 件数を Step の実行ごとに数えると、上限で異常終了した後のリスタートで件数が 0 に戻り、上限を超える
 * 不正レコードを取り込めてしまう。チャンクサイズ1・Skip 上限1にして、「1件 Skip してコミット→2件目で上限超過」の
 * 状態を作り、リスタートが前回の Skip 件数を引き継ぐことを確かめる。</p>
 */
@TestPropertySource(properties = {"sample.chunk-size=1", "sample.skip-limit=1"})
class SkipLimitAcrossRestartIT extends AbstractJobIT {

    @Autowired
    private JobOperator jobOperator;

    @Autowired
    @Qualifier("sample01CsvImportJob")
    private Job sample01Job;

    @Autowired
    @Qualifier("announcementNotifyJob")
    private Job announcementJob;

    @TempDir
    Path tempDir;

    private static StepExecution step(JobExecution execution, String stepName) {
        return execution.getStepExecutions().stream()
                .filter(s -> s.getStepName().equals(stepName))
                .findFirst()
                .orElseThrow();
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app." + table, Long.class);
    }

    // ---- サンプル01（CSV 取込）----

    private JobParameters sample01Parameters(Path input, Path error) {
        return uniqueParameters()
                .addString("inputFile", input.toString())
                .addString("errorFile", error.toString())
                .toJobParameters();
    }

    /** 正常 a・不正 x・正常 b・不正 y・正常 c（Issue #128 の再現手順の入力）。 */
    private Path writeCsvWithTwoInvalidRows(String yRow) throws Exception {
        return Files.writeString(tempDir.resolve("customers.csv"), """
                customer_code,name,email
                C001,山田太郎,taro@example.com
                ,名無しx,invalid-mail
                C002,鈴木花子,hanako@example.com
                %s
                C003,佐藤次郎,jiro@example.com
                """.formatted(yRow));
    }

    @Test
    void Skip上限で異常終了したCSV取込をリスタートしても前回のSkip件数を引き継ぎ異常終了する() throws Exception {
        truncateAppTable("customer");
        Path input = writeCsvWithTwoInvalidRows(",名無しy,invalid-mail");
        JobParameters params = sample01Parameters(input, tempDir.resolve("customers_error.txt"));

        // 1回目: a を登録、x を Skip（1件）、b を登録、y で累計2件目となり上限超過で失敗
        JobExecution failed = jobOperator.start(sample01Job, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("customer")).isEqualTo(2);
        assertThat(step(failed, "sample01.01ImportStep").getExecutionContext()
                .getLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY)).isEqualTo(1L);
        assertThat(failed.getExecutionContext().getLong(
                CumulativeBusinessSkipPolicy.JOB_SKIP_COUNT_KEY_PREFIX + "sample01.01ImportStep")).isEqualTo(1L);

        // 2回目: リスタート。Reader は b の次（y）から再開するが、前回の1件を引き継ぐため y で上限超過になる
        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("customer")).isEqualTo(2); // c は取り込まれない
    }

    @Test
    void 不正行を直してリスタートした場合は完走し前回のSkipにより警告終了する() throws Exception {
        truncateAppTable("customer");
        Path input = writeCsvWithTwoInvalidRows(",名無しy,invalid-mail");
        JobParameters params = sample01Parameters(input, tempDir.resolve("customers_error.txt"));

        JobExecution failed = jobOperator.start(sample01Job, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);

        // y の行を直す（行数は変えない。Reader は保存した行位置から再開する）
        writeCsvWithTwoInvalidRows("C004,高橋一郎,ichiro@example.com");

        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        // 今回の実行は Skip していないが、前回 x を Skip しているため警告終了（architecture.md §5.3）
        assertThat(step(restarted, "sample01.01ImportStep").getSkipCount()).isZero();
        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(count("customer")).isEqualTo(4); // a・b・y（修正後）・c
    }

    // ---- お知らせ通知（ANNOUNCE-001）----

    private void prepareAnnouncementData() {
        truncateAppTable("mail_send");
        truncateAppTable("family_relation");
        truncateAppTable("announcement_region");
        truncateAppTable("announcement");
        truncateAppTable("app_user");
        truncateAppTable("zip_code_master");
        jdbcTemplate.update("INSERT INTO app.zip_code_master (zip_code, prefecture_code, city_code) "
                + "VALUES ('1000001', '13', '13101')");
        jdbcTemplate.update("INSERT INTO app.announcement (announcement_id, title, body, status, created_at) "
                + "VALUES (1, 'お知らせ', '本文', '0', CURRENT_TIMESTAMP)");
        jdbcTemplate.update("INSERT INTO app.announcement_region "
                + "(announcement_id, region_seq, prefecture_code, city_code) VALUES (1, 1, '13', '13101')");
        // user_id 順に読まれる: 101 不正・102 正常・103 不正・104 正常
        insertUser(101, "形式不正101", "bad-mail-101");
        insertUser(102, "正常102", "u102@example.com");
        insertUser(103, "形式不正103", "bad-mail-103");
        insertUser(104, "正常104", "u104@example.com");
    }

    private void insertUser(long id, String name, String email) {
        jdbcTemplate.update("INSERT INTO app.app_user (user_id, user_name, email, zip_code) VALUES (?, ?, ?, ?)",
                id, name, email, "1000001");
    }

    @Test
    void Skip上限で異常終了したお知らせ通知をリスタートしても前回のSkip件数を引き継ぎ異常終了する() throws Exception {
        prepareAnnouncementData();
        JobParameters params = uniqueParameters()
                .addLocalDateTime("scheduledTime", LocalDateTime.now())
                .addString("errorFile", tempDir.resolve("announce_error.txt").toString())
                .toJobParameters();

        // 1回目: 101 を Skip（1件）、102 を登録、103 で累計2件目となり Step3 が上限超過で失敗
        JobExecution failed = jobOperator.start(announcementJob, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("mail_send")).isEqualTo(1);

        // 2回目: リスタート。カーソルは 102 の次（103）から再開するが、前回の1件を引き継ぐため上限超過になる
        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("mail_send")).isEqualTo(1); // 104 は登録されない
    }
}
