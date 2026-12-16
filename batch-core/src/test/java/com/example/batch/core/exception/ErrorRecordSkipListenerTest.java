package com.example.batch.core.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.support.transaction.ResourcelessTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class ErrorRecordSkipListenerTest {

    @TempDir
    Path tempDir;

    @Test
    void 加工時Skipのレコードをフォーマットして退避する() throws Exception {
        Path errorFile = tempDir.resolve("error/skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> "record=" + r, r -> "out=" + r);

        listener.onSkipInProcess("A001", new BusinessException("金額が不正"));

        assertThat(Files.readAllLines(errorFile))
                .containsExactly("record=A001\t金額が不正");
    }

    @Test
    void 読取時Skipは元の行を退避する() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        listener.onSkipInRead(new FlatFileParseException("パース失敗", "bad,csv,line"));

        assertThat(Files.readAllLines(errorFile))
                .containsExactly("bad,csv,line\tパース失敗");
    }

    @Test
    void 読取時Skipの場合＿WARNログに行の内容を含めず行番号を出す() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"), r -> r, r -> r);
        var e = new FlatFileParseException("Parsing error at line: 3 in resource=[x], input=[秘密,行]",
                new BusinessException("固定長レコードのバイト長が不正です: expected=5 actual=11"), "秘密,行", 3);

        List<String> logs = captureLogs(() -> listener.onSkipInRead(e));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("line=3").contains("固定長レコードのバイト長が不正です: expected=5 actual=11")
                .doesNotContain("秘密");
    }

    @Test
    void 読取時Skipで原因がBusinessExceptionでない場合＿原因のクラス名だけを出す() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"), r -> r, r -> r);
        var e = new FlatFileParseException("Parsing error at line: 3 in resource=[x], input=[秘密,行]",
                new IllegalStateException("値=秘密"), "秘密,行", 3);

        List<String> logs = captureLogs(() -> listener.onSkipInRead(e));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("line=3").contains("IllegalStateException").doesNotContain("秘密");
    }

    @Test
    void 加工時Skipで原因がBusinessExceptionの場合＿WARNログにメッセージを出しレコードの内容を出さない() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"),
                r -> "秘密:" + r, r -> r);

        List<String> logs = captureLogs(
                () -> listener.onSkipInProcess("A001", new BusinessException("入力チェックエラー: email 形式が不正です")));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("cause=入力チェックエラー: email 形式が不正です").doesNotContain("秘密");
    }

    @Test
    void 加工時Skipで原因がBusinessExceptionでない場合＿原因のクラス名だけを出す() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"), r -> r, r -> r);

        List<String> logs = captureLogs(
                () -> listener.onSkipInProcess("A001", new IllegalStateException("値=秘密")));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("cause=IllegalStateException").doesNotContain("秘密");
    }

    @Test
    void 書込時Skipで原因がBusinessExceptionでない場合＿原因のクラス名だけを出す() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"), r -> r, r -> r);

        List<String> logs = captureLogs(() -> listener
                .onSkipInWrite("R1", new IllegalArgumentException("Key (code)=(秘密) already exists")));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("cause=IllegalArgumentException").doesNotContain("秘密");
    }

    @Test
    void 読取時SkipでFlatFileParseException以外の場合＿原因のクラス名だけを出す() {
        var listener = new ErrorRecordSkipListener<String, String>(tempDir.resolve("skipped.txt"), r -> r, r -> r);

        List<String> logs = captureLogs(() -> listener.onSkipInRead(new IllegalStateException("値=秘密")));

        assertThat(logs).hasSize(1);
        assertThat(logs.get(0)).contains("cause=IllegalStateException").doesNotContain("秘密");
    }

    private static List<String> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(ErrorRecordSkipListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void 加工時Skipで理由に改行とタブを含む場合＿空白に置き換えて1行で退避する() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        listener.onSkipInProcess("A001", new BusinessException("1行目\r\n2行目\t3行目"));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t1行目  2行目 3行目");
    }

    @Test
    void 読取時Skipで理由に改行を含む場合＿空白に置き換えて1行で退避する() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        listener.onSkipInRead(new FlatFileParseException("パース\n失敗", "bad,line"));

        assertThat(Files.readAllLines(errorFile)).containsExactly("bad,line\tパース 失敗");
    }

    @Test
    void 書込時Skipも退避され複数件は追記される() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        listener.onSkipInWrite("R1", new BusinessException("重複"));
        listener.onSkipInWrite("R2", new BusinessException("重複"));

        assertThat(Files.readAllLines(errorFile)).hasSize(2);
    }

    // --- チャンクのトランザクションとの関係（Issue #133） ---

    private final TransactionTemplate tx = new TransactionTemplate(new ResourcelessTransactionManager());

    private static StepExecution stepExecution(BatchStatus status) {
        StepExecution step = mock(StepExecution.class);
        when(step.getStatus()).thenReturn(status);
        return step;
    }

    private ErrorRecordSkipListener<String, String> startedListener(Path errorFile) {
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        listener.beforeStep(stepExecution(BatchStatus.STARTED));
        return listener;
    }

    @Test
    void 読取時と加工時のSkipの場合＿コミットまで書かずコミット時に書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        tx.executeWithoutResult(status -> {
            listener.onSkipInRead(new FlatFileParseException("パース失敗", "bad,line"));
            listener.beforeChunk(new Chunk<>());
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            assertThat(errorFile).doesNotExist();
        });

        assertThat(Files.readAllLines(errorFile)).containsExactly("bad,line\tパース失敗", "A001\t不正1");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    @Test
    void チャンクがロールバックしStepが失敗した場合＿Skipした行を書かない() {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        List<String> logs = captureLogs(() -> {
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                listener.onSkipInProcess("A001", new BusinessException("不正1"));
                listener.onSkipInRead(new FlatFileParseException("パース失敗", "bad,line"));
                throw new IllegalStateException("Skip 上限を超えた");
            })).isInstanceOf(IllegalStateException.class);
            listener.afterStep(stepExecution(BatchStatus.FAILED));
        });

        assertThat(errorFile).doesNotExist();
        assertThat(logs).last().asString().contains("書きませんでした").contains("2 件");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    @Test
    void 書込の失敗でロールバックし書き直しのチャンクが始まった場合＿持ち越した行をすぐ書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        // 加工時に A001 を Skip した後、書込が失敗してロールバック（Spring Batch は読み直さず1件ずつ書き直す）
        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            status.setRollbackOnly();
        });
        assertThat(errorFile).doesNotExist();
        // 書き直し1件目: 書込に失敗した行を Skip し、その行のトランザクションはロールバック
        tx.executeWithoutResult(status -> {
            listener.beforeChunk(new Chunk<>());
            listener.onSkipInWrite("R1", new BusinessException("重複"));
            status.setRollbackOnly();
        });
        listener.afterStep(stepExecution(BatchStatus.COMPLETED));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1", "R1\t重複");
    }

    @Test
    void Stepの終了時に持ち越した行を書けない場合＿Stepを失敗にする() throws Exception {
        Path errorFile = tempDir.resolve("dir");
        Files.createDirectories(errorFile);
        var listener = startedListener(errorFile);
        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            status.setRollbackOnly();
        });
        StepExecution step = stepExecution(BatchStatus.COMPLETED);

        ExitStatus exitStatus = listener.afterStep(step);

        assertThat(exitStatus).isNotNull();
        assertThat(exitStatus.getExitCode()).isEqualTo(ExitStatus.FAILED.getExitCode());
        verify(step).setStatus(BatchStatus.FAILED);
    }

    @Test
    void 持ち越した行を書くコミットが無いままStepが完了した場合＿Stepの終了時に書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            status.setRollbackOnly();
        });
        listener.afterStep(stepExecution(BatchStatus.COMPLETED));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1");
    }

    @Test
    void 前のStepの持ち越しがある場合＿次のStepの開始時に捨てる() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);
        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            status.setRollbackOnly();
        });

        listener.beforeStep(stepExecution(BatchStatus.STARTED));
        listener.afterStep(stepExecution(BatchStatus.COMPLETED));

        assertThat(errorFile).doesNotExist();
    }

    @Test
    void 書込時Skipの場合＿その行のトランザクションがロールバックしてもすぐ書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        tx.executeWithoutResult(status -> {
            listener.onSkipInWrite("R1", new BusinessException("重複"));
            status.setRollbackOnly();
        });

        assertThat(Files.readAllLines(errorFile)).containsExactly("R1\t重複");
    }

    @Test
    void listenerに登録されていない場合＿トランザクションの中のSkipで例外にする() {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        assertThatThrownBy(() -> tx.executeWithoutResult(
                status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(".listener(listener)");
        assertThat(errorFile).doesNotExist();
    }

    @Test
    void コミット時にファイルへ書けない場合＿例外にしてチャンクをロールバックさせる() throws Exception {
        Path errorFile = tempDir.resolve("dir");
        Files.createDirectories(errorFile);
        var listener = startedListener(errorFile);

        assertThatThrownBy(() -> tx.executeWithoutResult(
                status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("エラーレコードファイルの書込に失敗しました");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    private static ResourcelessTransactionManager failingCommit(boolean rollbackOnCommitFailure) {
        var manager = new ResourcelessTransactionManager() {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                throw new TransactionSystemException("コミット失敗");
            }
        };
        manager.setRollbackOnCommitFailure(rollbackOnCommitFailure);
        return manager;
    }

    @Test
    void ファイルへ書いた後でコミットが失敗しロールバックした場合＿書いた行が残ることをログに出す() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        List<String> logs = captureLogs(() -> assertThatThrownBy(() -> new TransactionTemplate(failingCommit(true))
                .executeWithoutResult(status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(TransactionSystemException.class));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1");
        assertThat(logs).last().asString().contains("コミットが失敗しました").contains("1 件");
    }

    @Test
    void ファイルへ書いた後でコミットの結果が分からない場合＿取り込まれていない可能性をログに出す() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        List<String> logs = captureLogs(() -> assertThatThrownBy(() -> new TransactionTemplate(failingCommit(false))
                .executeWithoutResult(status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(TransactionSystemException.class));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1");
        assertThat(logs).last().asString().contains("結果が分からなく").contains("可能性");
    }

    @Test
    void トランザクションを中断して再開した場合＿ためた行を中断中は外し再開で戻す() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = startedListener(errorFile);

        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            Object pending = TransactionSynchronizationManager.getResource(listener);
            var synchronizations = TransactionSynchronizationManager.getSynchronizations();

            synchronizations.forEach(TransactionSynchronization::suspend);
            assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
            synchronizations.forEach(TransactionSynchronization::resume);
            assertThat(TransactionSynchronizationManager.getResource(listener)).isSameAs(pending);
        });

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1");
    }
}
