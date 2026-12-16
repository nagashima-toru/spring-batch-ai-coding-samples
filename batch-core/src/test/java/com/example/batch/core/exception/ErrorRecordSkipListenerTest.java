package com.example.batch.core.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void 加工時Skipの場合＿コミットまで書かずコミット時に書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        new TransactionTemplate(new ResourcelessTransactionManager()).executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            listener.onSkipInRead(new FlatFileParseException("パース失敗", "bad,line"));
            assertThat(errorFile).doesNotExist();
        });

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1", "bad,line\tパース失敗");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    @Test
    void チャンクがロールバックした場合＿Skipした行を書かない() {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        var tx = new TransactionTemplate(new ResourcelessTransactionManager());

        List<String> logs = captureLogs(() -> assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            listener.onSkipInRead(new FlatFileParseException("パース失敗", "bad,line"));
            throw new IllegalStateException("Skip 上限を超えた");
        })).isInstanceOf(IllegalStateException.class));

        assertThat(errorFile).doesNotExist();
        assertThat(logs).last().asString().contains("書きませんでした").contains("2 件");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    @Test
    void ロールバックしたチャンクの後のチャンクがコミットした場合＿後のチャンクの行だけを書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        var tx = new TransactionTemplate(new ResourcelessTransactionManager());

        tx.executeWithoutResult(status -> {
            listener.onSkipInProcess("A001", new BusinessException("不正1"));
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(status -> listener.onSkipInProcess("A002", new BusinessException("不正2")));
        tx.executeWithoutResult(status -> listener.onSkipInProcess("A003", new BusinessException("不正3")));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A002\t不正2", "A003\t不正3");
    }

    @Test
    void 書込時Skipの場合＿その行のトランザクションがロールバックしても書く() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        new TransactionTemplate(new ResourcelessTransactionManager()).executeWithoutResult(status -> {
            listener.onSkipInWrite("R1", new BusinessException("重複"));
            status.setRollbackOnly();
        });

        assertThat(Files.readAllLines(errorFile)).containsExactly("R1\t重複");
    }

    @Test
    void コミット時にファイルへ書けない場合＿例外にしてチャンクをロールバックさせる() throws Exception {
        Path errorFile = tempDir.resolve("dir");
        Files.createDirectories(errorFile);
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        var tx = new TransactionTemplate(new ResourcelessTransactionManager());

        assertThatThrownBy(() -> tx.executeWithoutResult(
                status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("エラーレコードファイルの書込に失敗しました");
        assertThat(TransactionSynchronizationManager.getResource(listener)).isNull();
    }

    @Test
    void ファイルへ書いた後でコミットが失敗した場合＿書いた行が残ることをログに出す() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);
        var failingCommit = new ResourcelessTransactionManager() {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                throw new TransactionSystemException("コミット失敗");
            }
        };

        List<String> logs = captureLogs(() -> assertThatThrownBy(() -> new TransactionTemplate(failingCommit)
                .executeWithoutResult(status -> listener.onSkipInProcess("A001", new BusinessException("不正1"))))
                .isInstanceOf(TransactionSystemException.class));

        assertThat(Files.readAllLines(errorFile)).containsExactly("A001\t不正1");
        assertThat(logs).last().asString().contains("コミットが失敗しました").contains("1 件");
    }

    @Test
    void トランザクションを中断して再開した場合＿ためた行を中断中は外し再開で戻す() throws Exception {
        Path errorFile = tempDir.resolve("skipped.txt");
        var listener = new ErrorRecordSkipListener<String, String>(errorFile, r -> r, r -> r);

        new TransactionTemplate(new ResourcelessTransactionManager()).executeWithoutResult(status -> {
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
