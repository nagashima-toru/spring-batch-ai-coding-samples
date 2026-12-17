package com.example.batch.sample.job05_api_import;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.ExecutionContext;

import com.example.batch.core.exception.SystemException;
import com.example.batch.core.http.BatchHttpClient;
import com.example.batch.core.tasklet.AbstractApiCallTasklet;

/**
 * 取込前にユーザー件数を取得する Tasklet。
 *
 * <p>件数 API を1回呼び出し、件数を Step の ExecutionContext に {@code apiUserCount} として保存する。
 * HTTP の例外変換・リトライは {@link BatchHttpClient} が行うため、ここでは捕捉しない。</p>
 *
 * <p>件数と一緒に、件数を書いた StepExecution の ID を同じ ExecutionContext に保存する（Tasklet のコミットと
 * 同じトランザクション）。リスタートで再実行する Step の ExecutionContext は前回の実行の写しで始まるため、
 * 再実行が件数をコミットする前に失敗すると写しの件数がその実行の件数として残る。突き合わせ Step
 * （{@link ApiUserCountCheckTasklet}）はこの ID で、写しの件数とその実行で書いた件数を区別する（Issue #139・#141）。
 * Job の ExecutionContext には写さない（architecture.md §6.1）。</p>
 */
public class ApiUserCountTasklet extends AbstractApiCallTasklet<ApiUserCountResponse> {

    /** ExecutionContext に件数を保存するキー。 */
    public static final String COUNT_KEY = "apiUserCount";

    /** ExecutionContext に、件数を書いた StepExecution の ID を保存するキー。 */
    public static final String COUNT_STEP_EXECUTION_ID_KEY = "apiUserCountStepExecutionId";

    private static final Logger log = LoggerFactory.getLogger(ApiUserCountTasklet.class);

    private final String baseUrl;

    private final String token;

    /**
     * コンストラクタ。
     *
     * @param httpClient HTTP Client 基盤
     * @param baseUrl    API のベース URL
     * @param token      認証トークン
     */
    public ApiUserCountTasklet(BatchHttpClient httpClient, String baseUrl, String token) {
        super(httpClient);
        this.baseUrl = baseUrl;
        this.token = token;
    }

    @Override
    protected @Nullable ApiUserCountResponse callApi(BatchHttpClient client) {
        return client.get(baseUrl + "/users/count", ApiUserCountResponse.class,
                Map.of("Authorization", "Bearer " + token));
    }

    @Override
    protected void handleResponse(@Nullable ApiUserCountResponse response, StepContribution contribution) {
        if (response == null) {
            throw new SystemException("件数APIのレスポンスが空です");
        }
        log.info("API側のユーザー件数を取得しました: count={}", response.count());
        StepExecution stepExecution = contribution.getStepExecution();
        ExecutionContext stepContext = stepExecution.getExecutionContext();
        stepContext.putLong(COUNT_KEY, response.count());
        // 前回の実行の写しの件数と区別するため、件数を書いた実行の ID を記録する（Issue #139・#141）
        stepContext.putLong(COUNT_STEP_EXECUTION_ID_KEY, stepExecution.getId());
    }
}
