package com.example.batch.core.exception;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.listener.ChunkListener;
import org.springframework.batch.core.listener.SkipListener;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Skip されたレコードをエラーレコードファイルへ退避する共通リスナー。
 *
 * <p><b>用途:</b> 方式設計（docs/architecture.md §5.2）の「Skip したレコードは
 * 元レコード＋エラー理由をファイルへ退避し、手動リカバリを可能にする」を実現する。
 * 出力形式は「{@code 元レコード<TAB>エラー理由}」の1行1レコード。
 * エラー理由に含まれる改行（CR・LF）とタブは半角空白に置き換え、1行1レコードを保つ。</p>
 *
 * <p><b>使い方:</b> Chunk Step の {@code skipListener} と {@code listener} の両方に登録する（{@code listener} は
 * 下の「書くタイミング」のため。登録漏れはチャンクの中で最初に Skip した時点で例外にする）。読取・加工時の Skip は
 * 入力型 {@code T}、書込時の Skip は変換後の出力型 {@code S} で通知されるため、それぞれのフォーマッタを渡す。</p>
 * <pre>{@code
 * ErrorRecordSkipListener<CustomerCsv, Customer> errorRecordListener = new ErrorRecordSkipListener<>(
 *         Path.of("/data/error/customer_error.txt"),
 *         csv -> String.join(",", csv.code(), csv.name()),   // 読取・加工時（入力レコード）
 *         entity -> entity.toString());                      // 書込時（変換後エンティティ）
 * ...
 * .faultTolerant()
 * .skipPolicy(new BusinessSkipPolicy(10))
 * .skipListener(errorRecordListener)
 * .listener(errorRecordListener)
 * }</pre>
 *
 * <p>読取時 Skip（パースエラー）は例外から元の行文字列を取得して出力する。
 * WARN ログにはレコードの内容を出さず、原因（{@code BusinessException} ならメッセージ、それ以外は例外のクラス名）だけを出す。
 * 読込時のパースエラーなら行番号も出す（レコードの内容はエラーレコードファイルにだけ残る）。</p>
 *
 * <p><b>書くタイミング（Issue #133）:</b> 読取・加工時の Skip は、チャンクのトランザクションの間ためておき、
 * コミットの直前（{@link TransactionSynchronization#beforeCommit(boolean)}）にまとめて追記する。ファイルへの書込に
 * 失敗した場合は例外でチャンクをロールバックさせ、退避できなかった行を取りこぼさない。</p>
 * <ul>
 *   <li>チャンクがロールバックした場合は、ためた行をまだ書かずに持ち越す。Skip 上限の超過などで Step が失敗した場合は、
 *       Step の終了時に捨てる（その行はリスタートで読み直されるため。書くと取り込まれた行や二重の行が残る）</li>
 *   <li>書込の失敗でロールバックした場合、Spring Batch はチャンクを読み直さず、加工結果のある行を1件ずつ書き直す
 *       （スキャン）。持ち越した行は読み直されないため、次のチャンク（書き直し）の開始時（{@code beforeChunk}）に
 *       すぐ書く。チャンクが始まらないまま Step が完了した場合は Step の終了時に書く。書き直しの途中で Step が
 *       失敗した場合は、リスタートで同じ行がもう一度書かれうる（取りこぼすより重複を選ぶ）</li>
 *   <li>書込時の Skip は Skip の時点で追記する。スキャンで失敗した行は、その行のトランザクションをロールバックしてから
 *       Skip が確定するため</li>
 *   <li>Step の終了時の書込に失敗した場合は、Step を失敗にする</li>
 *   <li>ファイルへ書いた後で DB のコミット自体が失敗した場合に限り、取り込まれていない行が残りうる（WARN ログに出す）</li>
 *   <li>トランザクションの同期が無いスレッドでの呼出し（並列処理の Step のワーカースレッドでの加工時 Skip、
 *       単体テストなど）は、Skip の時点で追記する。並列処理の Step では Issue #133 の問題が残る</li>
 * </ul>
 *
 * <p>持ち越した行は Step を実行するスレッドごとに持つ。1つのインスタンスを同時に動く複数の Step（パーティションなど）で
 * 共有してもよいが、Step ごとに作る（{@code @StepScope} の Bean にする）ことを勧める。</p>
 *
 * <p><b>拡張ポイント:</b> 出力形式はフォーマッタ関数で調整する。出力先をファイル以外
 * （DB等）にしたい場合は {@link SkipListener} を直接実装した別クラスを作成する。</p>
 *
 * @param <T> 読取・加工時の入力レコード型
 * @param <S> 書込時の出力（変換後）型
 */
public class ErrorRecordSkipListener<T, S>
        implements SkipListener<T, S>, ChunkListener<T, S>, StepExecutionListener {

    private static final Logger log = LoggerFactory.getLogger(ErrorRecordSkipListener.class);

    private final Path errorFile;
    private final Function<T, String> inputFormatter;
    private final Function<S, String> outputFormatter;
    private final Charset charset;

    /** ロールバックしたチャンクで Skip し、まだ書いていない行（Step を実行するスレッドごと）。 */
    private final ThreadLocal<List<String>> carriedLines = ThreadLocal.withInitial(ArrayList::new);

    /** {@code listener} にも登録されているか（{@link #beforeStep} が呼ばれたか）。 */
    private volatile boolean registeredAsListener;

    /**
     * UTF-8 でエラーレコードファイルを出力するリスナーを作成する。
     *
     * @param errorFile       退避先ファイルパス（親ディレクトリが無ければ作成する）
     * @param inputFormatter  入力レコードを1行の文字列へ変換する関数（読取・加工時 Skip 用）
     * @param outputFormatter 出力レコードを1行の文字列へ変換する関数（書込時 Skip 用）
     */
    public ErrorRecordSkipListener(Path errorFile, Function<T, String> inputFormatter,
            Function<S, String> outputFormatter) {
        this(errorFile, inputFormatter, outputFormatter, StandardCharsets.UTF_8);
    }

    public ErrorRecordSkipListener(Path errorFile, Function<T, String> inputFormatter,
            Function<S, String> outputFormatter, Charset charset) {
        this.errorFile = errorFile;
        this.inputFormatter = inputFormatter;
        this.outputFormatter = outputFormatter;
        this.charset = charset;
    }

    @Override
    public void beforeStep(StepExecution stepExecution) {
        registeredAsListener = true;
        carriedLines.get().clear();
    }

    /**
     * 前のチャンクから持ち越した行をすぐ書く。ロールバックの後にチャンクが始まるのは、書込の失敗による書き直しの
     * 時だけ（それ以外のロールバックでは Step が失敗する）で、持ち越した行は読み直されないため。
     */
    @Override
    public void beforeChunk(Chunk<T> chunk) {
        List<String> carried = carriedLines.get();
        if (!carried.isEmpty()) {
            append(carried);
            carried.clear();
        }
    }

    @Override
    public @Nullable ExitStatus afterStep(StepExecution stepExecution) {
        List<String> carried = carriedLines.get();
        carriedLines.remove();
        if (carried.isEmpty()) {
            return null;
        }
        if (stepExecution.getStatus() != BatchStatus.COMPLETED) {
            log.warn("Step が完了しなかったため、ロールバックしたチャンクで Skip した {} 件をエラーレコードファイルへ"
                    + "書きませんでした（リスタートで読み直します）: file={}", carried.size(), errorFile);
            return null;
        }
        try {
            append(carried);
            return null;
        } catch (UncheckedIOException e) {
            // afterStep の例外は Spring Batch がログに出すだけで Step は完了のままになるため、Step を失敗にする
            log.error("Skip した {} 件をエラーレコードファイルへ書けませんでした: file={}", carried.size(), errorFile, e);
            stepExecution.setStatus(BatchStatus.FAILED);
            return ExitStatus.FAILED.addExitDescription(e);
        }
    }

    @Override
    public void onSkipInRead(Throwable t) {
        String record = t instanceof FlatFileParseException parseError ? parseError.getInput() : "(読取失敗)";
        String reason = t instanceof FlatFileParseException parseError
                ? readReason(parseError) : "cause=" + describe(t);
        writeOnCommit(errorLine(record, t), reason);
    }

    @Override
    public void onSkipInProcess(T item, Throwable t) {
        writeOnCommit(errorLine(inputFormatter.apply(item), t), "cause=" + describe(t));
    }

    @Override
    public void onSkipInWrite(S item, Throwable t) {
        // スキャン中の書込 Skip は、その行のトランザクションをロールバックしてから確定するため、ためずにすぐ書く
        log.warn("レコードをSkipしました。エラーレコードファイルへ退避します: file={} reason={}",
                errorFile, "cause=" + describe(t));
        append(List.of(errorLine(outputFormatter.apply(item), t)));
    }

    /**
     * チャンクのトランザクションがあれば、コミットの直前に書くようためる。無ければすぐ書く。
     */
    private void writeOnCommit(String line, String logReason) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            log.warn("レコードをSkipしました。エラーレコードファイルへ退避します: file={} reason={}", errorFile, logReason);
            append(List.of(line));
            return;
        }
        if (!registeredAsListener) {
            throw new IllegalStateException("ErrorRecordSkipListener が listener に登録されていません（StepBuilder の"
                    + " .skipListener(listener) に加えて .listener(listener) が必要です）");
        }
        log.warn("レコードをSkipしました。チャンクのコミット時にエラーレコードファイルへ退避します: file={} reason={}",
                errorFile, logReason);
        pendingLines().lines.add(line);
    }

    /** このトランザクションでためている行を返す（無ければ作り、コミット時に書くよう登録する）。 */
    private PendingLines pendingLines() {
        PendingLines pending = (PendingLines) TransactionSynchronizationManager.getResource(this);
        if (pending == null) {
            pending = new PendingLines();
            TransactionSynchronizationManager.bindResource(this, pending);
            TransactionSynchronizationManager.registerSynchronization(new FlushOnCommit(pending));
        }
        return pending;
    }

    /** ログ用の理由（行の内容を含まない）。 */
    private static String readReason(FlatFileParseException e) {
        Throwable cause = e.getCause();
        String detail = cause == null
                ? FlatFileParseException.class.getSimpleName() : describe(cause);
        return "line=" + e.getLineNumber() + " cause=" + detail;
    }

    /** 原因の表記。BusinessException ならメッセージ、それ以外ならクラスの単純名だけを返す。 */
    private static @Nullable String describe(Throwable t) {
        return t instanceof BusinessException ? t.getMessage() : t.getClass().getSimpleName();
    }

    /** エラーレコードファイル用に、CR・LF・タブを半角空白1文字ずつへ置き換える（null は "null"）。 */
    private static String singleLine(@Nullable String message) {
        return String.valueOf(message).replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
    }

    /** エラーレコードファイルの1行（改行を含む）。 */
    private static String errorLine(String record, Throwable t) {
        return record + "\t" + singleLine(t.getMessage()) + System.lineSeparator();
    }

    /** 行をまとめて追記する（1回の書込で書く）。 */
    private synchronized void append(List<String> lines) {
        try {
            Path parentDir = errorFile.getParent();
            if (parentDir != null) {
                Files.createDirectories(parentDir);
            }
            Files.writeString(errorFile, String.join("", lines), charset,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("エラーレコードファイルの書込に失敗しました: " + errorFile, e);
        }
    }

    /** 1つのトランザクションの間にためた行。 */
    private static final class PendingLines {
        private final List<String> lines = new ArrayList<>();
        private boolean written;
    }

    /** コミットの直前にためた行を書き、トランザクションの終了時に後始末する。 */
    private final class FlushOnCommit implements TransactionSynchronization {

        private final PendingLines pending;

        FlushOnCommit(PendingLines pending) {
            this.pending = pending;
        }

        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResourceIfPossible(ErrorRecordSkipListener.this);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(ErrorRecordSkipListener.this, pending);
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            if (pending.lines.isEmpty()) {
                return;
            }
            append(pending.lines);
            pending.written = true;
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(ErrorRecordSkipListener.this);
            if (status == STATUS_COMMITTED || pending.lines.isEmpty()) {
                pending.lines.clear();
                return;
            }
            if (!pending.written) {
                carriedLines.get().addAll(pending.lines);
                log.info("チャンクがロールバックしたため、Skip した {} 件はまだエラーレコードファイルへ書いていません"
                        + "（書込の失敗による書き直しが始まるか Step が完了したら書き、Step が失敗したら書きません）: file={}",
                        pending.lines.size(), errorFile);
            } else if (status == STATUS_UNKNOWN) {
                log.warn("エラーレコードファイルへ書いた後で、チャンクのコミットの結果が分からなくなりました。"
                        + "書いた {} 件が取り込まれていない可能性があります: file={}", pending.lines.size(), errorFile);
            } else {
                log.warn("エラーレコードファイルへ書いた後でチャンクのコミットが失敗しました。"
                        + "取り込まれていない {} 件がファイルに残っています: file={}", pending.lines.size(), errorFile);
            }
            pending.lines.clear();
        }
    }
}
