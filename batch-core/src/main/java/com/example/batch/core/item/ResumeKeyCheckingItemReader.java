package com.example.batch.core.item;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.ParseException;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.item.support.AbstractItemCountingItemStreamItemReader;
import org.springframework.batch.infrastructure.item.util.ExecutionContextUserSupport;

import com.example.batch.core.exception.BusinessException;

/**
 * リスタートで続きから読むとき、再開位置の要素のキーを照合する ItemStreamReader デコレータ。
 *
 * <p><b>用途:</b> Spring Batch 標準の Reader はリスタート時、保存した「何件目まで読んだか」の件数だけ
 * 入力を読み飛ばして再開する。件数で位置を合わせるため、失敗からリスタートまでの間に再開位置より前の
 * 要素が消えたり増えたりすると、後ろの要素を読まないまま正常終了してしまう（Issue #135）。本クラスは
 * コミットごとに「最後に読んだ要素の位置とキー」を保存し、リスタートでは先頭から読み直してその位置の
 * 要素のキーを照合する。一致すれば続きから読み、違えば {@link ItemStreamException} で Step を失敗させる
 * （入力が変わったことを知らせ、取りこぼしたまま正常終了させないため。ただし、業務キーを持たない要素には下の限界がある）。</p>
 *
 * <p>照合するのは再開位置の1件（とアンカー、下記）だけ。再開位置より前で消えた件数と増えた件数がちょうど同じで、
 * かつ再開位置の要素が変わらなかった場合は一致とみなす。このとき、再開位置の要素が業務キーを持っていれば、
 * もとからあった要素はすべて前回の実行で処理済みか、これから読む側にあるため取りこぼさない（前に増えた要素は読まない）。
 * 再開位置より前の不正な行をその場で直すだけ（件数もキーも変わらない）ならリスタートできる。</p>
 *
 * <p>業務キーを持たない行どうしは区別できないことがあるため、次の場合は取りこぼしを検出できない（Issue #172）。</p>
 * <ul>
 *   <li>アンカー（下記）と再開位置の間のキー無しの行が2件以上消えると、後ろの業務キーを持つ行が再開位置より前にずれて、
 *       読まれないことがありうる</li>
 *   <li>再開位置のキー無しの行が消え、別のキー無しの行がその位置に来ると、その行を読まないことがありうる</li>
 * </ul>
 *
 * <p><b>キー:</b> キーは要素を一意に表す値（業務キー）にする。{@code keyOf} は、キーが無ければ null を返す。
 * 空文字・空白だけの値（{@link String#isBlank()} が真）を返した場合も、キー無しとして扱う。
 * それ以外の値は加工せず（前後の空白も削らず）照合する。業務キーを持たない要素は次のキーで照合する。</p>
 * <ul>
 *   <li>パースできなかった行（{@link FlatFileParseException}）: 行の内容のハッシュ（SHA-256。行の内容そのものは保存しない）</li>
 *   <li>キー無しの要素（業務キーが空の不正行など）: キー無しを表す決まった値</li>
 *   <li>それ以外の読込例外（{@link ParseException}・{@link BusinessException}）: キー不明。照合しない（警告ログを出す）</li>
 * </ul>
 * <p>これらは一意とは限らない（同じ内容の不正行が並ぶ等）。そのため、再開位置の要素が業務キーを持たない場合は、
 * それより前で最後に業務キーを持っていた要素（アンカー）の位置とキーも保存して照合する。</p>
 *
 * <p><b>使い方:</b> 委譲先 Reader は読込位置を保存しない設定（{@code saveState(false)}）にして包む。
 * 位置合わせは本クラスが行う。{@code @StepScope} の Reader Bean の戻り値で包む。</p>
 * <pre>{@code
 * @Bean
 * @StepScope
 * ItemStreamReader<CustomerCsvRecord> reader(@Value("#{jobParameters['inputFile']}") String file) {
 *     FlatFileItemReader<CustomerCsvRecord> delegate = CsvItemReaderFactory.create(...);
 *     delegate.setSaveState(false);
 *     return new ResumeKeyCheckingItemReader<>("customerResume", delegate, CustomerCsvRecord::customerCode);
 * }
 * }</pre>
 *
 * <p><b>注意:</b></p>
 * <ul>
 *   <li>名前は委譲先の Reader 名と別の名前にする（キーの衝突を避ける）</li>
 *   <li>リスタートでは再開位置まで要素を読み直してマッピングする（標準 Reader の読み飛ばしより遅い）。
 *       読み直しの途中で {@link ParseException}・{@link BusinessException} が出た位置は、前回 Skip した要素として
 *       1件進める。それ以外の例外ではリスタートを失敗させる（位置がずれたまま読まない）</li>
 *   <li>再開位置の要素そのものが不正行で、それを直してからリスタートすると、キーが変わるため照合に失敗する。
 *       この場合は別のパラメータで先頭から実行し直す</li>
 *   <li>本クラスを使う前の版で保存した実行（委譲先の {@code <Reader 名>.read.count} だけがある）は、
 *       続きから読めないためリスタートを失敗させる</li>
 *   <li>空文字・空白だけの値をキー無しとして扱う前の版が、その値を再開位置のキーやアンカーのキーとして
 *       保存した実行は、照合に失敗してリスタートが止まりうる。この場合は別のパラメータで先頭から実行し直す</li>
 *   <li>2回目以降のリスタートでアンカーが失われる不具合（Issue #161）を直す前の版が、
 *       アンカーを失った状態で保存した実行は検出できない</li>
 *   <li>スレッドセーフではない。マルチスレッド Step では使わない</li>
 * </ul>
 *
 * @param <T> 読み込む要素の型
 */
public class ResumeKeyCheckingItemReader<T> implements ItemStreamReader<T> {

    private static final Logger log = LoggerFactory.getLogger(ResumeKeyCheckingItemReader.class);

    /** 位置キーの後ろの部分（{@code <名前>.position}）。 */
    public static final String POSITION_KEY_SUFFIX = "position";

    /** 照合キーの後ろの部分（{@code <名前>.last.key}）。 */
    public static final String LAST_KEY_SUFFIX = "last.key";

    /** アンカーの位置キーの後ろの部分（{@code <名前>.anchor.position}）。 */
    public static final String ANCHOR_POSITION_KEY_SUFFIX = "anchor.position";

    /** アンカーの照合キーの後ろの部分（{@code <名前>.anchor.key}）。 */
    public static final String ANCHOR_KEY_SUFFIX = "anchor.key";

    /** パースできなかった行のキーの前置き（後ろは行の内容の SHA-256）。 */
    static final String UNPARSABLE_PREFIX = "unparsable:";

    /**
     * キー無しの要素（{@code keyOf} が null・空文字・空白だけの値を返す。業務キーが空の不正行など。
     * Processor で Skip される）に使うキー。
     * 業務キーと重ならないよう、制御文字で始める。
     */
    static final String NULL_KEY = "\u0000null";

    /** 標準 Reader（{@link AbstractItemCountingItemStreamItemReader}）の読込件数キーの後ろの部分。 */
    private static final String LEGACY_READ_COUNT_SUFFIX = ".read.count";

    private final String name;
    private final ItemStreamReader<T> delegate;
    private final Function<T, String> keyOf;

    /** 委譲先の read を呼んだ回数（null・例外も1回と数える。標準 Reader の件数と同じ数え方）。 */
    private long position;
    private long lastKeyPosition;
    private @Nullable String lastKey;
    private long anchorPosition;
    private @Nullable String anchorKey;

    /**
     * @param name     位置と照合キーの保存に使う名前（委譲先の Reader 名とは別の名前にする）
     * @param delegate 包む Reader（読込位置を保存しない設定にする）
     * @param keyOf    要素から照合キー（業務キー）を取り出す関数。キーが無ければ null を返す
     *                 （空文字・空白だけの値もキー無しとして扱う）
     */
    public ResumeKeyCheckingItemReader(String name, ItemStreamReader<T> delegate, Function<T, String> keyOf) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name は必須です（空白のみ不可）");
        }
        if (delegate == null) {
            throw new IllegalArgumentException("delegate は必須です");
        }
        if (keyOf == null) {
            throw new IllegalArgumentException("keyOf は必須です");
        }
        if (delegate instanceof AbstractItemCountingItemStreamItemReader<?> counting && counting.isSaveState()) {
            throw new IllegalArgumentException(
                    "delegate は読込位置を保存しない設定（saveState=false）にしてください。位置合わせは本クラスが行います");
        }
        this.name = name;
        this.delegate = delegate;
        this.keyOf = keyOf;
    }

    /**
     * 位置の保存キーを返す。
     *
     * @param name コンストラクタに渡した名前
     * @return {@code <名前>.position}
     */
    public static String positionKey(String name) {
        return new ExecutionContextUserSupport(name).getKey(POSITION_KEY_SUFFIX);
    }

    /**
     * 照合キーの保存キーを返す。
     *
     * @param name コンストラクタに渡した名前
     * @return {@code <名前>.last.key}
     */
    public static String lastKeyKey(String name) {
        return new ExecutionContextUserSupport(name).getKey(LAST_KEY_SUFFIX);
    }

    /**
     * アンカーの位置の保存キーを返す。
     *
     * @param name コンストラクタに渡した名前
     * @return {@code <名前>.anchor.position}
     */
    public static String anchorPositionKey(String name) {
        return new ExecutionContextUserSupport(name).getKey(ANCHOR_POSITION_KEY_SUFFIX);
    }

    /**
     * アンカーの照合キーの保存キーを返す。
     *
     * @param name コンストラクタに渡した名前
     * @return {@code <名前>.anchor.key}
     */
    public static String anchorKeyKey(String name) {
        return new ExecutionContextUserSupport(name).getKey(ANCHOR_KEY_SUFFIX);
    }

    @Override
    public @Nullable T read() throws Exception {
        position++;
        try {
            T item = delegate.read();
            if (item != null) {
                String key = businessKeyOf(item);
                lastKey = key == null ? NULL_KEY : key;
                lastKeyPosition = position;
                if (key != null) {
                    anchorKey = key;
                    anchorPosition = position;
                }
            }
            return item;
        } catch (FlatFileParseException e) {
            lastKey = unparsableKey(e);
            lastKeyPosition = position;
            throw e;
        } catch (Exception e) {
            lastKey = null;
            lastKeyPosition = position;
            throw e;
        }
    }

    @Override
    public void open(ExecutionContext executionContext) {
        delegate.open(executionContext);
        position = 0L;
        lastKeyPosition = 0L;
        lastKey = null;
        anchorPosition = 0L;
        anchorKey = null;
        if (!executionContext.containsKey(positionKey(name))) {
            rejectLegacyState(executionContext);
            return;
        }
        long savedPosition = executionContext.getLong(positionKey(name));
        if (savedPosition <= 0) {
            return;
        }
        String savedKey = getStringOrNull(executionContext, lastKeyKey(name));
        long savedAnchorPosition = executionContext.getLong(anchorPositionKey(name), 0L);
        String savedAnchorKey = getStringOrNull(executionContext, anchorKeyKey(name));

        for (long i = 1; i < savedPosition; i++) {
            ReadResult result = readOne(savedPosition);
            if (result.ended()) {
                throw inputChanged(savedPosition, "入力が再開位置より短い");
            }
            if (i == savedAnchorPosition && savedAnchorKey != null && !savedAnchorKey.equals(result.key())) {
                throw inputChanged(savedPosition, "再開位置より前の要素のキーが前回と違う");
            }
        }
        ReadResult atResume = readOne(savedPosition);
        if (atResume.ended()) {
            throw inputChanged(savedPosition, "入力が再開位置より短い");
        }
        if (savedKey == null) {
            log.warn("再開位置の要素のキーが保存されていないため、照合せずに続きから読みます: reader={}, position={}",
                    name, savedPosition);
        } else if (!savedKey.equals(atResume.key())) {
            throw inputChanged(savedPosition, "再開位置の要素のキーが前回と違う");
        }
        lastKeyPosition = savedPosition;
        lastKey = savedKey;
        if (savedKey != null && atResume.businessKey()) {
            // 再開位置の要素が業務キーを持つ時は、それ自体がアンカー（update() は別に保存しない）
            anchorPosition = savedPosition;
            anchorKey = savedKey;
        } else {
            anchorPosition = savedAnchorKey == null ? 0L : savedAnchorPosition;
            anchorKey = savedAnchorKey;
        }
        log.info("再開位置の要素を照合し、続きから読みます: reader={}, position={}", name, savedPosition);
    }

    @Override
    public void update(ExecutionContext executionContext) {
        delegate.update(executionContext);
        executionContext.putLong(positionKey(name), lastKeyPosition);
        putOrRemove(executionContext, lastKeyKey(name), lastKey);
        // 再開位置の要素が業務キーを持つ時は、それ自体がアンカーなので保存しない
        boolean needAnchor = anchorKey != null && anchorPosition < lastKeyPosition;
        if (needAnchor) {
            executionContext.putLong(anchorPositionKey(name), anchorPosition);
        } else {
            executionContext.remove(anchorPositionKey(name));
        }
        putOrRemove(executionContext, anchorKeyKey(name), needAnchor ? anchorKey : null);
    }

    @Override
    public void close() {
        delegate.close();
    }

    /**
     * 読み直しで1件読んだ結果。{@code key} が null ならキー不明。
     * {@code businessKey} は、{@code key} が要素の業務キーの時に true。
     */
    private record ReadResult(boolean ended, @Nullable String key, boolean businessKey) {
    }

    /** リスタートの位置合わせで1件読み、照合用のキーを返す。 */
    private ReadResult readOne(long savedPosition) {
        position++;
        try {
            T item = delegate.read();
            if (item == null) {
                return new ReadResult(true, null, false);
            }
            String key = businessKeyOf(item);
            return new ReadResult(false, key == null ? NULL_KEY : key, key != null);
        } catch (FlatFileParseException e) {
            return new ReadResult(false, unparsableKey(e), false);
        } catch (ParseException | BusinessException e) {
            // 前回の実行で Skip した要素。もう一度失敗しても、位置は1つ進む
            return new ReadResult(false, null, false);
        } catch (Exception e) {
            throw new ItemStreamException("再開位置まで読み直す途中で失敗しました: reader=" + name
                    + ", position=" + position + ", 再開位置=" + savedPosition, e);
        }
    }

    /** 要素の業務キーを返す。キー無し（null・空文字・空白だけ）なら null。 */
    private @Nullable String businessKeyOf(T item) {
        String key = keyOf.apply(item);
        return key == null || key.isBlank() ? null : key;
    }

    /** 本クラスを使う前の版が保存した、委譲先の読込件数だけが残っている実行は続きから読めないため止める。 */
    private void rejectLegacyState(ExecutionContext executionContext) {
        for (var entry : executionContext.entrySet()) {
            if (entry.getKey().endsWith(LEGACY_READ_COUNT_SUFFIX)
                    && entry.getValue() instanceof Number count && count.longValue() > 0) {
                throw new ItemStreamException("再開位置が本部品の形式で保存されていないため、続きから再開できません: reader="
                        + name + ", 保存キー=" + entry.getKey()
                        + "。別のパラメータで先頭から実行し直してください");
            }
        }
    }

    private static String unparsableKey(FlatFileParseException e) {
        String input = e.getInput() == null ? "" : e.getInput();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return UNPARSABLE_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 が使えません", ex);
        }
    }

    private static @Nullable String getStringOrNull(ExecutionContext context, String key) {
        return context.containsKey(key) ? context.getString(key) : null;
    }

    private static void putOrRemove(ExecutionContext context, String key, @Nullable String value) {
        if (value != null) {
            context.putString(key, value);
        } else {
            context.remove(key);
        }
    }

    /** 照合に失敗した例外を作る。キーの値（業務データ）はメッセージに入れない。 */
    private ItemStreamException inputChanged(long savedPosition, String reason) {
        return new ItemStreamException("前回の実行から入力が変わったため、続きから再開できません（" + reason
                + "）: reader=" + name + ", position=" + savedPosition
                + "。入力を元に戻してリスタートするか、別のパラメータで先頭から実行し直してください");
    }
}
