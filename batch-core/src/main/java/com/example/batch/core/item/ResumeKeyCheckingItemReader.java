package com.example.batch.core.item;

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

/**
 * リスタートで続きから読むとき、再開位置の要素のキーを照合する ItemStreamReader デコレータ。
 *
 * <p><b>用途:</b> Spring Batch 標準の Reader はリスタート時、保存した「何件目まで読んだか」の件数だけ
 * 入力を読み飛ばして再開する。件数で位置を合わせるため、失敗からリスタートまでの間に再開位置より前の
 * 要素が消えたり増えたりすると、後ろの要素を読まないまま正常終了してしまう（Issue #135）。本クラスは
 * コミットごとに「最後に読んだ要素の位置とキー」を保存し、リスタートでは先頭から読み直してその位置の
 * 要素のキーを照合する。一致すれば続きから読み、違えば {@link ItemStreamException} で Step を失敗させる
 * （入力が変わったことを知らせ、取りこぼしたまま正常終了させない）。</p>
 *
 * <p>照合するのは再開位置の1件だけ。再開位置より前で消えた件数と増えた件数がちょうど同じで、
 * かつ再開位置の要素が変わらなかった場合は一致とみなす。このとき、もとからあった要素はすべて
 * 前回の実行で処理済みか、これから読む側にあるため取りこぼさない（前に増えた要素は読まない）。
 * 不正な行をその場で直すだけ（件数もキーも変わらない）ならリスタートできる。</p>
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
 * <p>キーは要素を一意に表す値（業務キー）にする。キーが null の要素（業務キーが空の不正行など）は
 * null を表す決まった値で照合する。Reader がパースできなかった行
 * （{@link FlatFileParseException}）は行の内容をキーにする。それ以外の読込例外で終わった位置は
 * キーが分からないため、次のリスタートでは照合せずに読み飛ばす（警告ログを出す）。</p>
 *
 * <p><b>注意:</b></p>
 * <ul>
 *   <li>名前は委譲先の Reader 名と別の名前にする（キーの衝突を避ける）</li>
 *   <li>リスタートでは再開位置まで要素を読み直してマッピングする（標準 Reader の読み飛ばしより遅い）。
 *       読み直しの途中のパース例外（前回 Skip した行）は無視する</li>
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

    /** パースできなかった行のキーの前置き。 */
    static final String UNPARSABLE_PREFIX = "unparsable:";

    /**
     * キーが null の要素（業務キーが空の不正行など。Processor で Skip される）に使うキー。
     * 業務キーと重ならないよう、制御文字で始める。
     */
    static final String NULL_KEY = "\u0000null";

    private final String name;
    private final ItemStreamReader<T> delegate;
    private final Function<T, String> keyOf;

    /** 委譲先の read を呼んだ回数（null・例外も1回と数える。標準 Reader の件数と同じ数え方）。 */
    private long position;
    private long lastKeyPosition;
    private @Nullable String lastKey;

    /**
     * @param name     位置と照合キーの保存に使う名前（委譲先の Reader 名とは別の名前にする）
     * @param delegate 包む Reader（読込位置を保存しない設定にする）
     * @param keyOf    要素から照合キー（業務キー）を取り出す関数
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

    @Override
    public @Nullable T read() throws Exception {
        position++;
        try {
            T item = delegate.read();
            if (item != null) {
                lastKey = keyFor(item);
                lastKeyPosition = position;
            }
            return item;
        } catch (FlatFileParseException e) {
            lastKey = UNPARSABLE_PREFIX + e.getInput();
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
        long savedPosition = executionContext.containsKey(positionKey(name))
                ? executionContext.getLong(positionKey(name)) : 0L;
        String savedKey = executionContext.containsKey(lastKeyKey(name))
                ? executionContext.getString(lastKeyKey(name)) : null;
        position = 0L;
        lastKeyPosition = 0L;
        lastKey = null;
        if (savedPosition <= 0) {
            return;
        }
        for (long i = 1; i < savedPosition; i++) {
            if (!skipOne()) {
                throw inputChanged(savedPosition, "入力が再開位置より短い");
            }
        }
        String actualKey = readKeyAtResumePosition(savedPosition);
        if (savedKey == null) {
            log.warn("再開位置の要素のキーが保存されていないため、照合せずに続きから読みます: reader={}, position={}",
                    name, savedPosition);
        } else if (!savedKey.equals(actualKey)) {
            throw inputChanged(savedPosition, "再開位置の要素のキーが前回と違う");
        }
        lastKeyPosition = savedPosition;
        lastKey = savedKey;
        log.info("再開位置の要素を照合し、続きから読みます: reader={}, position={}", name, savedPosition);
    }

    @Override
    public void update(ExecutionContext executionContext) {
        delegate.update(executionContext);
        executionContext.putLong(positionKey(name), lastKeyPosition);
        if (lastKey != null) {
            executionContext.putString(lastKeyKey(name), lastKey);
        } else {
            executionContext.remove(lastKeyKey(name));
        }
    }

    @Override
    public void close() {
        delegate.close();
    }

    private String keyFor(T item) {
        String key = keyOf.apply(item);
        return key == null ? NULL_KEY : key;
    }

    /** 前回処理済みの要素を1件読み捨てる。入力が尽きていれば false。 */
    private boolean skipOne() {
        position++;
        try {
            return delegate.read() != null;
        } catch (ParseException e) {
            // 前回の実行で Skip した行。もう一度パースに失敗しても、位置は1つ進む
            return true;
        } catch (Exception e) {
            throw new ItemStreamException("再開位置まで読み直す途中で失敗しました: reader=" + name, e);
        }
    }

    /** 再開位置の要素を読み、照合キーを返す（入力が尽きていれば null）。 */
    private @Nullable String readKeyAtResumePosition(long savedPosition) {
        position++;
        try {
            T item = delegate.read();
            return item == null ? null : keyFor(item);
        } catch (FlatFileParseException e) {
            return UNPARSABLE_PREFIX + e.getInput();
        } catch (ParseException e) {
            return null;
        } catch (Exception e) {
            throw new ItemStreamException("再開位置の要素を読めませんでした: reader=" + name
                    + ", position=" + savedPosition, e);
        }
    }

    /** 照合に失敗した例外を作る。キーの値（業務データ）はメッセージに入れない。 */
    private ItemStreamException inputChanged(long savedPosition, String reason) {
        return new ItemStreamException("前回の実行から入力が変わったため、続きから再開できません（" + reason
                + "）: reader=" + name + ", position=" + savedPosition
                + "。入力を元に戻してリスタートするか、別のパラメータで先頭から実行し直してください");
    }
}
