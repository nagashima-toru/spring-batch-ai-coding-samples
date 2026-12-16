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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.TestPropertySource;

/**
 * 続きから再開する Step が、再開位置より前の入力が増減していたらリスタートで止まることの結合テスト
 * （Issue #135。architecture.md §6.1）。
 *
 * <p>行の位置だけで再開すると、処理済みの行が消えた入力では未処理の行を読み飛ばす。チャンクサイズ1・Skip 上限1で
 * 「途中まで処理して異常終了」の状態を作り、処理済みの行を消してからリスタートし、行を読み飛ばさずに止まることを
 * 確かめる。</p>
 */
@TestPropertySource(properties = {"sample.chunk-size=1", "sample.skip-limit=1"})
class ResumeKeyCheckAcrossRestartIT extends AbstractJobIT {

    private static final String INPUT_CHANGED_MESSAGE = "前回の実行から入力が変わったため";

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

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app." + table, Long.class);
    }

    /** 失敗した Step の例外（原因を含む）に、入力が変わったことを示すメッセージがあるか。 */
    private static boolean failedBecauseInputChanged(JobExecution execution) {
        return execution.getStepExecutions().stream()
                .flatMap(step -> step.getFailureExceptions().stream())
                .anyMatch(ResumeKeyCheckAcrossRestartIT::messageChainContainsInputChanged);
    }

    private static boolean messageChainContainsInputChanged(Throwable throwable) {
        for (Throwable t = throwable; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(INPUT_CHANGED_MESSAGE)) {
                return true;
            }
        }
        return false;
    }

    // ---- サンプル01（CSV 取込）----

    private Path writeCsv(String body) throws Exception {
        return Files.writeString(tempDir.resolve("customers.csv"), "customer_code,name,email\n" + body);
    }

    @Test
    void 処理済みの行を消してからCSV取込をリスタートした場合_読み飛ばさずに異常終了する() throws Exception {
        truncateAppTable("customer");
        String rest = """
                ,名無しx,invalid-mail
                C002,鈴木花子,hanako@example.com
                ,名無しy,invalid-mail
                C003,佐藤次郎,jiro@example.com
                """;
        Path input = writeCsv("C001,山田太郎,taro@example.com\n" + rest);
        JobParameters params = uniqueParameters()
                .addString("inputFile", input.toString())
                .addString("errorFile", tempDir.resolve("customers_error.txt").toString())
                .toJobParameters();

        // 1回目: C001 を登録、x を Skip、C002 を登録、y で Skip 上限を超えて失敗（再開位置は C002 の3行目）
        JobExecution failed = jobOperator.start(sample01Job, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("customer")).isEqualTo(2);

        // 処理済みの C001 の行を消す。行の位置だけで再開すると、3行目の y を読み飛ばして C003 から読んでしまう
        writeCsv(rest);

        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(failedBecauseInputChanged(restarted)).isTrue();
        assertThat(count("customer")).isEqualTo(2); // C003 は取り込まれない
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
    void 処理済みの通知対象が減ってからお知らせ通知をリスタートした場合_読み飛ばさずに異常終了する() throws Exception {
        prepareAnnouncementData();
        JobParameters params = uniqueParameters()
                .addLocalDateTime("scheduledTime", LocalDateTime.now())
                .addString("errorFile", tempDir.resolve("announce_error.txt").toString())
                .toJobParameters();

        // 1回目: 101 を Skip、102 を登録、103 で Skip 上限を超えて Step3 が失敗（再開位置は 102 の2件目）
        JobExecution failed = jobOperator.start(announcementJob, params);
        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(count("mail_send")).isEqualTo(1);

        // 処理済みの 101 が退会して通知対象から外れる。件数の位置だけで再開すると 103 を読み飛ばして 104 から読む
        jdbcTemplate.update("DELETE FROM app.app_user WHERE user_id = 101");

        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(failedBecauseInputChanged(restarted)).isTrue();
        assertThat(count("mail_send")).isEqualTo(1); // 104 は登録されない
    }
}
