package com.example.batch.sample.job_announcement_notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;

/**
 * ANNOUNCE-001 Step2: 通知区域が郵便番号マスタに1件も展開できないお知らせをエラーへ更新する Tasklet。
 *
 * <p>更新件数は本 Step の {@code ExecutionContext}（Step レベル）へ記録する。Tasklet Step は
 * お知らせの更新と同じトランザクションの中で Step の {@code ExecutionContext} を保存するため、
 * 「お知らせは '9' に更新されたが件数は残っていない」状態が起きない。Job レベルの
 * {@code ExecutionContext} は Step が終わった後に別に保存されるので、その間にプロセスが落ちると
 * 件数だけが失われ、リスタート後に警告が出なかった（Issue #136）。</p>
 *
 * <p>Step2 は一度 {@code COMPLETED} するとリスタートで再実行されないため、警告の判定は
 * {@link RegionErrorWarningJobExecutionListener} が JobInstance の最後の Step2 の実行から
 * 件数を読んで行う（詳細設計書 §2 Step2・§5）。</p>
 */
public class AnnouncementRegionCheckTasklet implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(AnnouncementRegionCheckTasklet.class);

    /** Step レベル ExecutionContext に区域展開不能件数を記録するキー。 */
    static final String STEP_CONTEXT_KEY_REGION_ERROR_COUNT = "regionErrorCount";

    private final AnnouncementMapper announcementMapper;

    public AnnouncementRegionCheckTasklet(AnnouncementMapper announcementMapper) {
        this.announcementMapper = announcementMapper;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        int regionErrorCount = announcementMapper.markRegionUnresolved();

        // お知らせの更新と同じトランザクションで保存される（TaskletStep がコミット前に保存する）
        ExecutionContext stepContext = chunkContext.getStepContext().getStepExecution().getExecutionContext();
        stepContext.putInt(STEP_CONTEXT_KEY_REGION_ERROR_COUNT, regionErrorCount);

        if (regionErrorCount > 0) {
            log.warn("通知区域が郵便番号に展開できないお知らせを検出しました: 件数={}", regionErrorCount);
        } else {
            log.info("区域展開エラーのお知らせはありませんでした");
        }
        return RepeatStatus.FINISHED;
    }
}
