package com.example.batch.core.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.skip.SkipLimitExceededException;
import org.springframework.batch.infrastructure.item.ExecutionContext;

class CumulativeBusinessSkipPolicyTest {

    private final CumulativeBusinessSkipPolicy policy = new CumulativeBusinessSkipPolicy(1);

    private final ExecutionContext stepContext = new ExecutionContext();

    private final ExecutionContext jobContext = new ExecutionContext();

    private StepExecution stepExecution(long skipCount) {
        StepExecution step = mock(StepExecution.class);
        JobExecution job = mock(JobExecution.class);
        when(step.getSkipCount()).thenReturn(skipCount);
        when(step.getExecutionContext()).thenReturn(stepContext);
        when(step.getStepName()).thenReturn("importStep");
        when(step.getJobExecution()).thenReturn(job);
        when(job.getExecutionContext()).thenReturn(jobContext);
        return step;
    }

    private void start(StepExecution step) {
        policy.beforeStep(step);
        policy.open(stepContext);
    }

    @Test
    void 初回実行では今回の件数だけで上限を判定する() {
        start(stepExecution(0));

        assertThat(policy.getPreviousSkipCount()).isZero();
        assertThat(policy.shouldSkip(new BusinessException("入力不正"), 0)).isTrue();
        assertThatThrownBy(() -> policy.shouldSkip(new BusinessException("入力不正"), 1))
                .isInstanceOf(SkipLimitExceededException.class);
    }

    @Test
    void リスタートでは前回までの累計を足して上限を判定する() {
        // 前回の実行がコミット済みのチャンクで1件 Skip した（Spring Batch が Step の ExecutionContext を引き継ぐ）
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 1L);

        start(stepExecution(0));

        assertThat(policy.getPreviousSkipCount()).isEqualTo(1);
        // 今回の件数は 0 でも、累計 1 が上限 1 に達しているため Skip せず異常終了させる（Issue #128）
        assertThatThrownBy(() -> policy.shouldSkip(new BusinessException("入力不正"), 0))
                .isInstanceOf(SkipLimitExceededException.class);
    }

    @Test
    void 件数なしの問い合わせでは累計が上限を超えていてもSkip対象かだけを答える() {
        // 書き込みエラー時に Spring Batch はスキャンへ入るかを shouldSkip(例外, -1) で問い合わせる
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 2L);
        start(stepExecution(0));

        assertThat(policy.shouldSkip(new BusinessException("入力不正"), -1)).isTrue();
        assertThat(policy.shouldSkip(new IllegalStateException("想定外"), -1)).isFalse();
    }

    @Test
    void Skip対象外の例外は累計にかかわらずSkipしない() {
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 5L);
        start(stepExecution(0));

        assertThat(policy.shouldSkip(new SystemException("DB断"), 0)).isFalse();
    }

    @Test
    void コミットのたびに前回までの累計と今回の件数の合計を保存する() {
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 2L);
        start(stepExecution(3));

        policy.update(stepContext);

        assertThat(stepContext.getLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY)).isEqualTo(5L);
    }

    @Test
    void Stepの終了時＿JobのExecutionContextに累計を書かない() {
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 2L);
        StepExecution step = stepExecution(3);
        start(step);
        policy.update(stepContext);

        assertThat(policy.afterStep(step)).isNull();

        // 累計は Step の ExecutionContext にだけ残り、Job の ExecutionContext には何も書かない（方式設計 §5.3・§6.1）
        assertThat(stepContext.getLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY)).isEqualTo(5L);
        assertThat(jobContext.isEmpty()).isTrue();
    }

    /**
     * Issue #138 の、{@code afterStep} で累計を Job の ExecutionContext に書く実装に戻ることを防ぐ。
     *
     * <p>Job の ExecutionContext は Step の終了後に別に保存されるため、その間に落ちると累計が失われる。
     * 今の実装の {@code afterStep} は何もしないが、戻すと最後の {@code jobContext} が空であることの確認で落ちる。</p>
     */
    @Test
    void チャンクのコミット前に失敗した場合＿StepのExecutionContextに前回までの累計を残す() {
        // 今回の実行はチャンクをコミットしていない（ロールバックしたチャンクの Skip 4件は数えない）
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 2L);
        StepExecution step = stepExecution(4);
        start(step);

        policy.afterStep(step);

        assertThat(stepContext.getLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY)).isEqualTo(2L);
        assertThat(jobContext.isEmpty()).isTrue();
    }

    @Test
    void 次のStep実行の開始時に前回の状態を持ち越さない() {
        stepContext.putLong(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY, 1L);
        start(stepExecution(0));

        // 同じインスタンスで別の JobInstance の Step を実行する（ExecutionContext は空）
        stepContext.remove(CumulativeBusinessSkipPolicy.SKIP_COUNT_KEY);
        start(stepExecution(0));

        assertThat(policy.getPreviousSkipCount()).isZero();
        assertThat(policy.shouldSkip(new BusinessException("入力不正"), 0)).isTrue();
    }

    @Test
    void streamに登録されていないとSkip判定で例外にする() {
        policy.beforeStep(stepExecution(0));

        assertThatThrownBy(() -> policy.shouldSkip(new BusinessException("入力不正"), 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stream");
    }

    @Test
    void streamに登録されていない時にSkip対象外の例外が起きた場合＿登録漏れの例外にせずSkipしない() {
        // open を呼ばない（stream への登録漏れ）。登録漏れの例外を投げると、元の失敗原因（DB断）が隠れる
        policy.beforeStep(stepExecution(0));

        assertThat(policy.shouldSkip(new SystemException("DB断"), 0)).isFalse();
    }

    @Test
    void listenerに登録されていないとコミット時に例外にする() {
        policy.open(stepContext);

        assertThatThrownBy(() -> policy.update(stepContext))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("listener");
    }

    @Test
    void 負のskipLimitは指定できない() {
        assertThatThrownBy(() -> new CumulativeBusinessSkipPolicy(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
