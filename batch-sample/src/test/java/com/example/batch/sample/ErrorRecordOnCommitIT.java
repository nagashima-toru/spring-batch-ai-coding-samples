package com.example.batch.sample;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.support.ListItemReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import com.example.batch.core.exception.BusinessException;
import com.example.batch.core.exception.BusinessSkipPolicy;
import com.example.batch.core.exception.ErrorRecordSkipListener;
import com.example.batch.core.execution.BatchExitCodes;

/**
 * エラーレコードファイルにコミットしたチャンクの行だけを書くことの結合テスト（Issue #133。architecture.md §5.2）。
 *
 * <p>チャンクサイズ3・Skip 上限2にして、「1つ目のチャンクで1件 Skip してコミット→2つ目のチャンクで1件 Skip した後、
 * 3件目で上限超過してロールバック」の状態を作る。2つ目のチャンクで Skip した行は取り込まれておらず、リスタートで
 * 読み直されるため、エラーレコードファイルに書かれていないことを確かめる。</p>
 */
@TestPropertySource(properties = {"sample.chunk-size=3", "sample.skip-limit=2"})
class ErrorRecordOnCommitIT extends AbstractJobIT {

    @Autowired
    private JobOperator jobOperator;

    @Autowired
    @Qualifier("sample01CsvImportJob")
    private Job sample01Job;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @TempDir
    Path tempDir;

    private long customerCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM app.customer", Long.class);
    }

    /** 1つ目のチャンク: 正常・不正 x・正常、2つ目のチャンク: y・z・正常。 */
    private Path writeCsv(String yRow, String zRow) throws Exception {
        return Files.writeString(tempDir.resolve("customers.csv"), """
                customer_code,name,email
                C001,山田太郎,taro@example.com
                ,名無しx,invalid-mail
                C002,鈴木花子,hanako@example.com
                %s
                %s
                C003,佐藤次郎,jiro@example.com
                """.formatted(yRow, zRow));
    }

    @Test
    void Skip上限超過でチャンクがロールバックした場合＿そのチャンクでSkipした行をエラーレコードファイルに書かない() throws Exception {
        truncateAppTable("customer");
        Path input = writeCsv(",名無しy,invalid-mail", ",名無しz,invalid-mail");
        Path errorFile = tempDir.resolve("customers_error.txt");
        JobParameters params = uniqueParameters()
                .addString("inputFile", input.toString())
                .addString("errorFile", errorFile.toString())
                .toJobParameters();

        // 1回目: 1つ目のチャンクは x を Skip してコミット。2つ目のチャンクは y を Skip した後、z で上限超過してロールバック
        JobExecution failed = jobOperator.start(sample01Job, params);

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(customerCount()).isEqualTo(2);
        assertThat(Files.readAllLines(errorFile)).hasSize(1)
                .allSatisfy(line -> assertThat(line).contains("名無しx"));

        // y と z を直してリスタートする。2つ目のチャンクを読み直し、すべて取り込んで完走する
        writeCsv("C004,高橋一郎,ichiro@example.com", "C005,伊藤三郎,saburo@example.com");
        JobExecution restarted = jobOperator.restart(failed);

        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(restarted.getExitStatus().getExitCode())
                .isEqualTo(BatchExitCodes.COMPLETED_WITH_WARNING.getExitCode());
        assertThat(customerCount()).isEqualTo(5);
        // 取り込まれた y の行はエラーレコードファイルに無い。取り込まれなかった x の行だけが残る
        assertThat(Files.readAllLines(errorFile)).hasSize(1)
                .allSatisfy(line -> assertThat(line).contains("名無しx"));
    }

    @Test
    void 直さずにリスタートした場合＿同じ行をエラーレコードファイルに二重に書かない() throws Exception {
        truncateAppTable("customer");
        Path input = writeCsv(",名無しy,invalid-mail", ",名無しz,invalid-mail");
        Path errorFile = tempDir.resolve("customers_error.txt");
        JobParameters params = uniqueParameters()
                .addString("inputFile", input.toString())
                .addString("errorFile", errorFile.toString())
                .toJobParameters();

        JobExecution failed = jobOperator.start(sample01Job, params);
        JobExecution restarted = jobOperator.restart(failed);

        // 前回の x の1件を引き継ぐため、リスタートは y の時点で上限に達し z で異常終了する（Issue #128）
        assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(customerCount()).isEqualTo(2);
        assertThat(Files.readAllLines(errorFile)).hasSize(1)
                .allSatisfy(line -> assertThat(line).contains("名無しx"));
    }

    @Test
    void 加工時Skipの後に同じチャンクの書込が失敗した場合＿書き直しの後で加工時Skipの行も書く() throws Exception {
        // 書込の失敗では、Spring Batch はチャンクをロールバックし、読み直さずに1件ずつ書き直す（スキャン）。
        // 加工時に Skip した X は読み直されないため、ロールバックで捨てると退避されずに消える
        Path errorFile = tempDir.resolve("scan_error.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        Step step = new StepBuilder("errorRecordScanStep", jobRepository)
                .<String, String>chunk(5)
                .reader(new ListItemReader<>(List.of("A", "X", "B", "W", "C")))
                .processor(item -> {
                    if (item.equals("X")) {
                        throw new BusinessException("加工で不正");
                    }
                    return item;
                })
                .writer(chunk -> {
                    if (chunk.getItems().contains("W")) {
                        throw new BusinessException("書込で不正");
                    }
                })
                .transactionManager(transactionManager)
                .faultTolerant()
                .skipPolicy(new BusinessSkipPolicy(10))
                .skipListener(listener)
                .listener(listener)
                .build();
        Job job = new JobBuilder("errorRecordScanJob", jobRepository).start(step).build();

        JobExecution execution = jobOperator.start(job, uniqueParameters().toJobParameters());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(Files.readAllLines(errorFile)).containsExactlyInAnyOrder("X\t加工で不正", "W\t書込で不正");
    }
}
