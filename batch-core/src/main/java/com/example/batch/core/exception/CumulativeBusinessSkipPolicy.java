package com.example.batch.core.exception;

import org.jspecify.annotations.Nullable;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.skip.SkipLimitExceededException;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStream;

/**
 * Skip 上限をリスタートをまたいだ累計で判定する {@link BusinessSkipPolicy}。
 *
 * <p><b>用途:</b> 方式設計（docs/architecture.md §5.2）の「{@code skipLimit} は同一 JobInstance の実行と
 * そのリスタートを通した Skip 件数の累計と比べる」を実現する。Spring Batch は Skip 件数を Step の実行
 * （StepExecution）ごとに数え、リスタートで 0 に戻す。そのため続きから再開する Chunk Step で
 * {@link BusinessSkipPolicy} を使うと、上限で異常終了した後のリスタートで残りの不正レコードを
 * Skip して完走できてしまう（Issue #128）。本クラスはこれを防ぐ。</p>
 *
 * <p><b>仕組み:</b></p>
 * <ul>
 *   <li>チャンクのコミットごとに、前回までの累計と今回の実行の Skip 件数の合計を、Step の
 *       {@link ExecutionContext}（キー {@link #SKIP_COUNT_KEY}）に保存する。Reader の読取位置と同じ
 *       トランザクションで保存されるため、ロールバックしたチャンクの Skip は数えない</li>
 *   <li>リスタート時は Spring Batch が前回の Step の {@link ExecutionContext} を引き継ぐ。その値を前回までの
 *       累計として読み、今回の件数に足して上限と比べる</li>
 *   <li>Step の終了時に累計を Job の {@link ExecutionContext}（キー {@link #JOB_SKIP_COUNT_KEY_PREFIX}＋Step 名）にも
 *       書く。{@code LoggingJobExecutionListener} がこれを見て、前回の実行で Skip しリスタートでは Skip しなかった
 *       場合も警告終了にする（方式設計 §5.3）</li>
 * </ul>
 *
 * <p><b>使い方:</b> {@code skipPolicy} に加えて {@code stream} と {@code listener} にも登録する。
 * 登録漏れは最初の Skip 判定（{@code stream} の漏れ）か最初のコミット（{@code listener} の漏れ）で
 * {@link IllegalStateException} になる。</p>
 * <pre>{@code
 * CumulativeBusinessSkipPolicy skipPolicy = new CumulativeBusinessSkipPolicy(10);
 * new StepBuilder("step", jobRepository).<In, Out>chunk(100)
 *     .reader(reader).processor(processor).writer(writer)
 *     .transactionManager(txManager)
 *     .faultTolerant()
 *     .skipPolicy(skipPolicy)
 *     .stream(skipPolicy)
 *     .listener(skipPolicy)
 *     .build();
 * }</pre>
 *
 * <p><b>拡張ポイント:</b> Skip 対象例外を追加したい場合は {@link #isSkippable(Throwable)} を
 * オーバーライドする（{@link BusinessSkipPolicy} と同じ）。</p>
 *
 * <p><b>使ってはいけない Step:</b></p>
 * <ul>
 *   <li>リスタートで Step を先頭からやり直す Step（Reader の {@code saveState(false)} 等）。前回 Skip した行を今回も
 *       読み直して Skip するため、累計すると二重に数える。{@link BusinessSkipPolicy} を使う</li>
 *   <li>パーティション分割した Step。1インスタンスが1つの StepExecution の状態を持つため</li>
 * </ul>
 * <p>1インスタンスを複数の Step で共有しない（Step の Bean メソッドの中で生成する）。同じジョブを1つの JVM で
 * 同時に実行しない（Step の Bean は1つなので、同時に動く実行どうしが累計を上書きし合う。ECS では1実行=1プロセス）。</p>
 */
public class CumulativeBusinessSkipPolicy extends BusinessSkipPolicy
        implements ItemStream, StepExecutionListener {

    /** Step の ExecutionContext に保存する、コミット済みのチャンクで Skip した件数の累計のキー。 */
    public static final String SKIP_COUNT_KEY = "cumulativeBusinessSkipPolicy.skipCount";

    /** Job の ExecutionContext に Step ごとの累計を書くキーの接頭辞（後ろに Step 名が付く）。 */
    public static final String JOB_SKIP_COUNT_KEY_PREFIX = "cumulativeBusinessSkipPolicy.skipCount.";

    private @Nullable StepExecution stepExecution;

    private long previousSkipCount;

    private boolean opened;

    /**
     * @param skipLimit Skip 上限件数（リスタートをまたいだ累計がこの件数を超えるとジョブは異常終了する）
     */
    public CumulativeBusinessSkipPolicy(int skipLimit) {
        super(skipLimit);
    }

    @Override
    public void beforeStep(StepExecution stepExecution) {
        this.stepExecution = stepExecution;
        this.previousSkipCount = 0;
        this.opened = false;
    }

    @Override
    public void open(ExecutionContext executionContext) {
        // 初回実行では 0。リスタートでは前回の Step の ExecutionContext が引き継がれ、前回までの累計が入っている
        this.previousSkipCount = executionContext.getLong(SKIP_COUNT_KEY, 0L);
        this.opened = true;
    }

    @Override
    public void update(ExecutionContext executionContext) {
        // チャンクのコミット直前に呼ばれ、Reader の読取位置と同じトランザクションで保存される
        executionContext.putLong(SKIP_COUNT_KEY, previousSkipCount + requireStepExecution().getSkipCount());
    }

    @Override
    public @Nullable ExitStatus afterStep(StepExecution stepExecution) {
        // 失敗した実行では、ロールバックしたチャンクの Skip を除くため、最後にコミットした累計（update で書いた値）を使う
        long cumulative = stepExecution.getExecutionContext().getLong(SKIP_COUNT_KEY, previousSkipCount);
        stepExecution.getJobExecution().getExecutionContext()
                .putLong(JOB_SKIP_COUNT_KEY_PREFIX + stepExecution.getStepName(), cumulative);
        return null;
    }

    @Override
    public boolean shouldSkip(Throwable t, long skipCount) throws SkipLimitExceededException {
        if (!isSkippable(t)) {
            return false;
        }
        if (!opened) {
            throw new IllegalStateException(
                    "CumulativeBusinessSkipPolicy が stream と listener に登録されていません（StepBuilder の"
                            + " .stream(policy).listener(policy) が必要です）");
        }
        // 負の件数（-1）は、件数を伴わない「Skip 対象か」の問い合わせ（書き込みエラー時のスキャン判定や、
        // リスタート時に読取位置を合わせる途中の読込エラーで Spring Batch が呼ぶ）。上限判定ではないので累計を足さない
        return super.shouldSkip(t, skipCount < 0 ? skipCount : previousSkipCount + skipCount);
    }

    /**
     * 前回までの実行でコミット済みのチャンクで Skip した件数の累計を返す（テスト・ログ用）。
     *
     * @return 前回までの累計。初回実行では 0
     */
    public long getPreviousSkipCount() {
        return previousSkipCount;
    }

    private StepExecution requireStepExecution() {
        StepExecution current = stepExecution;
        if (current == null) {
            throw new IllegalStateException(
                    "CumulativeBusinessSkipPolicy が listener に登録されていません（StepBuilder の .listener(policy) が必要です）");
        }
        return current;
    }
}
