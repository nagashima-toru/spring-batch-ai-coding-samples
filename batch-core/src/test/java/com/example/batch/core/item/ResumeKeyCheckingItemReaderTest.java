package com.example.batch.core.item;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemStreamException;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.item.support.AbstractItemCountingItemStreamItemReader;
import org.springframework.core.io.FileSystemResource;

import com.example.batch.core.exception.BusinessException;

class ResumeKeyCheckingItemReaderTest {

    @TempDir
    Path tempDir;

    /** 呼ぶたびに今のリストを先頭から返す Reader（API や DB の抽出結果が実行の間に変わる様子を表す）。 */
    private static final class ListReader extends AbstractItemCountingItemStreamItemReader<String> {

        private final List<String> items;
        private int index;

        ListReader(List<String> items) {
            this.items = items;
            setName("listReader");
            setSaveState(false);
        }

        @Override
        protected @Nullable String doRead() {
            if (index >= items.size()) {
                return null;
            }
            String item = items.get(index++);
            if (item.startsWith("!biz")) {
                throw new BusinessException("業務エラー: " + item);
            }
            if (item.startsWith("!sys")) {
                throw new IllegalStateException("システムエラー: " + item);
            }
            return item;
        }

        @Override
        protected void doOpen() {
            index = 0;
        }

        @Override
        protected void doClose() {
            // 何もしない
        }
    }

    private static ResumeKeyCheckingItemReader<String> checking(List<String> items) {
        return new ResumeKeyCheckingItemReader<>("resume", new ListReader(items), item -> item);
    }

    /** 1回目の実行で count 件読んでコミットした時の ExecutionContext を返す。 */
    private static ExecutionContext commitAfter(List<String> items, int count) throws Exception {
        var reader = checking(items);
        var context = new ExecutionContext();
        reader.open(context);
        for (int i = 0; i < count; i++) {
            reader.read();
        }
        reader.update(context);
        reader.close();
        return context;
    }

    private static List<String> readAll(ResumeKeyCheckingItemReader<String> reader) throws Exception {
        List<String> read = new ArrayList<>();
        for (String item = reader.read(); item != null; item = reader.read()) {
            read.add(item);
        }
        return read;
    }

    @Test
    void 初回実行でコミットした場合＿最後に読んだ要素の位置とキーを保存する() throws Exception {
        ExecutionContext context = commitAfter(List.of("1", "2", "3", "4"), 3);

        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(3L);
        assertThat(context.getString(ResumeKeyCheckingItemReader.lastKeyKey("resume"))).isEqualTo("3");
    }

    @Test
    void 入力が変わらない場合＿リスタートで続きから読む() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2", "3", "4", "5"));
        ExecutionContext context = commitAfter(items, 3);

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("4", "5");
    }

    @Test
    void 再開位置より前の要素が消えている場合＿リスタートは失敗する() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2", "3", "4", "5"));
        ExecutionContext context = commitAfter(items, 3);
        items.remove("2");

        var restarted = checking(items);

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void 前で1件消え後ろに1件増えて件数が同じ場合＿リスタートは失敗する() throws Exception {
        // 件数の突き合わせでは気付けない組み合わせ（Issue #135 の sample05 の例）
        List<String> items = new ArrayList<>(List.of("1", "2", "3", "4"));
        ExecutionContext context = commitAfter(items, 3);
        items.remove("2");
        items.add("8");

        var restarted = checking(items);

        assertThatThrownBy(() -> restarted.open(context)).isInstanceOf(ItemStreamException.class);
    }

    @Test
    void 再開位置より前で1件消え1件増え再開位置の要素が同じ場合＿取りこぼさずに続きから読む() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2", "3", "4"));
        ExecutionContext context = commitAfter(items, 3);
        items.remove("2");
        items.add(1, "1.5");

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("4");
    }

    @Test
    void 再開位置より後ろに要素が増えた場合＿増えた要素も読む() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2", "3"));
        ExecutionContext context = commitAfter(items, 3);
        items.add("9");

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("9");
    }

    @Test
    void 入力が再開位置より短くなっている場合＿リスタートは失敗する() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2", "3"));
        ExecutionContext context = commitAfter(items, 3);
        items.remove("1");

        var restarted = checking(items);

        assertThatThrownBy(() -> restarted.open(context)).isInstanceOf(ItemStreamException.class);
    }

    @Test
    void 終端まで読んだ後に止まった場合＿最後の要素の位置を保存しリスタートで終端を返す() throws Exception {
        List<String> items = new ArrayList<>(List.of("1", "2"));
        var reader = checking(items);
        var context = new ExecutionContext();
        reader.open(context);
        readAll(reader); // 終端の null まで読む
        reader.update(context);

        var restarted = checking(items);
        restarted.open(context);

        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(2L);
        assertThat(restarted.read()).isNull();
    }

    @Test
    void キーが無い要素で止まった場合＿その要素を照合しリスタートで続きから読む() throws Exception {
        List<String> items = List.of("1", "", "3");
        var first = new ResumeKeyCheckingItemReader<>("resume", new ListReader(items),
                item -> item.isEmpty() ? null : item);
        var context = new ExecutionContext();
        first.open(context);
        first.read();
        first.read();
        first.update(context);
        first.close();

        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(items),
                item -> item.isEmpty() ? null : item);
        restarted.open(context);

        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(2L);
        assertThat(readAll(restarted)).containsExactly("3");
    }

    @Test
    void キーが無い要素の位置に別の要素が来ている場合＿リスタートは失敗する() throws Exception {
        var first = new ResumeKeyCheckingItemReader<>("resume", new ListReader(List.of("1", "", "3")),
                item -> item.isEmpty() ? null : item);
        var context = new ExecutionContext();
        first.open(context);
        first.read();
        first.read();
        first.update(context);
        first.close();

        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(List.of("", "3")),
                item -> item.isEmpty() ? null : item);

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    /** 1回目の実行で count 回 read（例外は握りつぶす）してコミットした時の ExecutionContext を返す。 */
    private static ExecutionContext commitAfterIgnoringErrors(List<String> items, int count,
            Function<String, String> keyOf) {
        var reader = new ResumeKeyCheckingItemReader<>("resume", new ListReader(items), keyOf);
        var context = new ExecutionContext();
        reader.open(context);
        for (int i = 0; i < count; i++) {
            try {
                reader.read();
            } catch (Exception e) {
                // Skip した扱い
            }
        }
        reader.update(context);
        reader.close();
        return context;
    }

    private static String nullIfEmpty(String item) {
        return item.isEmpty() ? null : item;
    }

    @Test
    void キーが無い要素が並ぶ位置で止まった後に前の要素が消えている場合＿アンカーの照合でリスタートは失敗する() {
        // 2行目・3行目がキー無し。2行目まで処理して止まり、1行目が消えると3行目が再開位置に来てキーが一致してしまう
        ExecutionContext context = commitAfterIgnoringErrors(List.of("1", "", "", "4"), 2,
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        assertThat(context.getLong(ResumeKeyCheckingItemReader.anchorPositionKey("resume"))).isEqualTo(1L);

        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(List.of("", "", "4")),
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void 再開位置の要素が業務キーを持つ場合＿アンカーを保存しない() throws Exception {
        ExecutionContext context = commitAfter(List.of("1", "2", "3"), 2);

        assertThat(context.containsKey(ResumeKeyCheckingItemReader.anchorPositionKey("resume"))).isFalse();
        assertThat(context.containsKey(ResumeKeyCheckingItemReader.anchorKeyKey("resume"))).isFalse();
    }

    @Test
    void 読み直しで前回Skipした業務例外が出た場合＿1件進めて続きから読む() throws Exception {
        List<String> items = List.of("1", "!biz2", "3", "4");
        ExecutionContext context = commitAfterIgnoringErrors(items, 3, item -> item);

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("4");
    }

    @Test
    void 業務例外の位置で止まった場合＿キー不明のまま照合せずに続きから読む() throws Exception {
        List<String> items = List.of("1", "!biz2", "3");
        ExecutionContext context = commitAfterIgnoringErrors(items, 2, item -> item);
        assertThat(context.containsKey(ResumeKeyCheckingItemReader.lastKeyKey("resume"))).isFalse();

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("3");
    }

    @Test
    void 読み直しで業務例外以外の例外が出た場合＿リスタートは失敗する() {
        ExecutionContext context = commitAfterIgnoringErrors(List.of("1", "2", "3"), 2, item -> item);

        var restarted = checking(List.of("!sys1", "2", "3"));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("読み直す途中で失敗");
    }

    @Test
    void 以前の版で委譲先の読込件数だけが保存された場合＿リスタートを失敗させる() {
        var context = new ExecutionContext();
        context.putLong("listReader.read.count", 3L);

        var restarted = checking(List.of("1", "2", "3", "4"));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("先頭から実行し直して");
    }

    @Test
    void 保存した位置が無い場合＿照合せずに先頭から読む() throws Exception {
        var reader = checking(List.of("1", "2"));
        reader.open(new ExecutionContext());

        assertThat(readAll(reader)).containsExactly("1", "2");
    }

    @Test
    void 委譲先が読込位置を保存する設定の場合＿受け付けない() {
        var delegate = new ListReader(List.of("1"));
        delegate.setSaveState(true);

        assertThatThrownBy(() -> new ResumeKeyCheckingItemReader<>("resume", delegate, item -> item))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("saveState=false");
    }

    @Test
    void 名前が空白の場合＿受け付けない() {
        assertThatThrownBy(() -> new ResumeKeyCheckingItemReader<>(" ", new ListReader(List.of()), item -> item))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 2回以上のリスタート（Issue #161） ----

    private static ResumeKeyCheckingItemReader<String> checkingNullable(List<String> items) {
        return new ResumeKeyCheckingItemReader<>("resume", new ListReader(items),
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);
    }

    /** context からリスタートし、1件読んでコミットする。 */
    private static void restartReadOneAndCommit(List<String> items, ExecutionContext context) throws Exception {
        var reader = checkingNullable(items);
        reader.open(context);
        reader.read();
        reader.update(context);
        reader.close();
    }

    @Test
    void 業務キーを持つ要素から再開しキー無し要素でコミット後に入力が変わった場合＿次のリスタートは失敗する() throws Exception {
        List<String> items = List.of("1", "2", "", "3", "");
        ExecutionContext context = commitAfterIgnoringErrors(items, 2, ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        restartReadOneAndCommit(items, context);
        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(3L);

        var restarted = checkingNullable(List.of("", "3", ""));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void キーが無い要素から再開しキー無し要素でコミット後に入力が変わった場合＿次のリスタートは失敗する() throws Exception {
        List<String> items = List.of("1", "", "", "3", "");
        ExecutionContext context = commitAfterIgnoringErrors(items, 2, ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        restartReadOneAndCommit(items, context);
        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(3L);

        var restarted = checkingNullable(List.of("", "", "", "3"));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void 入力を変えず1件ずつコミットとリスタートを繰り返した場合＿全要素を1回ずつ順に読む() throws Exception {
        List<String> items = List.of("1", "2", "", "3", "", "", "4");
        var context = new ExecutionContext();
        List<String> read = new ArrayList<>();

        String item;
        do {
            var reader = checkingNullable(items);
            reader.open(context);
            item = reader.read();
            if (item != null) {
                read.add(item);
                reader.update(context);
            }
            reader.close();
        } while (item != null);

        assertThat(read).containsExactlyElementsOf(items);
    }

    @Test
    void 修正前の版の保存状態から再開しキー無し要素でコミットした場合＿アンカーを保存する() throws Exception {
        var context = new ExecutionContext();
        context.putLong("resume.position", 2L);
        context.putString("resume.last.key", "2");

        restartReadOneAndCommit(List.of("1", "2", "", "3"), context);

        assertThat(context.getLong("resume.anchor.position")).isEqualTo(2L);
        assertThat(context.getString("resume.anchor.key")).isEqualTo("2");
    }

    @Test
    void 再開位置がキー不明の場合＿リスタート後も保存済みのアンカーを使う() throws Exception {
        List<String> items = List.of("1", "!biz2", "", "3");
        ExecutionContext context = commitAfterIgnoringErrors(items, 2, ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        assertThat(context.containsKey(ResumeKeyCheckingItemReader.lastKeyKey("resume"))).isFalse();

        restartReadOneAndCommit(items, context);

        assertThat(context.getLong(ResumeKeyCheckingItemReader.anchorPositionKey("resume"))).isEqualTo(1L);
        assertThat(context.getString(ResumeKeyCheckingItemReader.anchorKeyKey("resume"))).isEqualTo("1");
    }

    // ---- 再開位置の境目とリスタートを重ねる場合 ----

    @Test
    void 一件も読まずに保存した位置0からリスタートした場合＿先頭から読む() throws Exception {
        List<String> items = List.of("1", "2", "3");
        ExecutionContext context = commitAfter(items, 0);

        var restarted = checking(items);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("1", "2", "3");
    }

    @Test
    void リスタート後に続きを読んで保存した場合＿次のリスタートはその続きから読む() throws Exception {
        List<String> items = List.of("1", "2", "3", "4", "5", "6");
        ExecutionContext context = commitAfter(items, 2);
        var second = checking(items);
        second.open(context);
        second.read();
        second.read();
        second.update(context);
        second.close();

        var third = checking(items);
        third.open(context);

        assertThat(context.getLong(ResumeKeyCheckingItemReader.positionKey("resume"))).isEqualTo(4L);
        assertThat(readAll(third)).containsExactly("5", "6");
    }

    @Test
    void リスタート後に読まずに保存した場合＿アンカーの位置とキーは失われない() {
        List<String> items = List.of("1", "2", "", "4");
        ExecutionContext context = commitAfterIgnoringErrors(items, 3,
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(items),
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        restarted.open(context);
        var saved = new ExecutionContext();

        restarted.update(saved);

        assertThat(saved.getLong(ResumeKeyCheckingItemReader.anchorPositionKey("resume"))).isEqualTo(2L);
        assertThat(saved.getString(ResumeKeyCheckingItemReader.anchorKeyKey("resume"))).isEqualTo("2");
    }

    @Test
    void アンカーより前の要素のキーがアンカーと違うが入力が同じ場合＿続きから読む() throws Exception {
        List<String> items = List.of("1", "2", "", "4");
        ExecutionContext context = commitAfterIgnoringErrors(items, 3,
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);

        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(items),
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);
        restarted.open(context);

        assertThat(readAll(restarted)).containsExactly("4");
    }

    @Test
    void 業務例外の位置で止まった後に入力が短くなっている場合＿リスタートは失敗する() {
        ExecutionContext context = commitAfterIgnoringErrors(List.of("1", "!biz2"), 2, item -> item);

        var restarted = checking(List.of("1"));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が再開位置より短い");
    }

    @Test
    void キーが無くアンカーも無い位置に別の要素が来ている場合＿リスタートは失敗する() {
        ExecutionContext context = commitAfterIgnoringErrors(List.of(""), 1,
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);

        var restarted = new ResumeKeyCheckingItemReader<>("resume", new ListReader(List.of("9")),
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("再開位置の要素のキーが前回と違う");
    }

    // ---- 保存の形式と委譲先 ----

    @Test
    void ExecutionContextに保存する場合＿キー名は決まった文字列である() {
        // キー名が変わると、前の版で保存した実行を再開できない
        ExecutionContext context = commitAfterIgnoringErrors(List.of("1", ""), 2,
                ResumeKeyCheckingItemReaderTest::nullIfEmpty);

        assertThat(context.getLong("resume.position")).isEqualTo(2L);
        assertThat(context.containsKey("resume.last.key")).isTrue();
        assertThat(context.getLong("resume.anchor.position")).isEqualTo(1L);
        assertThat(context.getString("resume.anchor.key")).isEqualTo("1");
    }

    @Test
    void 委譲先が標準Readerの基底クラスを継承しない場合＿updateとcloseを呼ぶ() {
        @SuppressWarnings("unchecked")
        ItemStreamReader<String> delegate = mock(ItemStreamReader.class);
        var reader = new ResumeKeyCheckingItemReader<>("resume", delegate, item -> item);
        var context = new ExecutionContext();

        reader.update(context);
        reader.close();

        verify(delegate).update(context);
        verify(delegate).close();
    }

    @Test
    void 委譲先の読込件数が0件の場合＿リスタートを失敗させず先頭から読む() throws Exception {
        var context = new ExecutionContext();
        context.putLong("listReader.read.count", 0L);
        var reader = checking(List.of("1", "2"));

        reader.open(context);

        assertThat(readAll(reader)).containsExactly("1", "2");
    }

    @Test
    void 読込件数ではないキーに正の数がある場合＿リスタートを失敗させず先頭から読む() throws Exception {
        var context = new ExecutionContext();
        context.putLong("listReader.other.count", 3L);
        var reader = checking(List.of("1", "2"));

        reader.open(context);

        assertThat(readAll(reader)).containsExactly("1", "2");
    }

    @Test
    void 読込件数のキーの値が数でない場合＿リスタートを失敗させず先頭から読む() throws Exception {
        var context = new ExecutionContext();
        context.putString("listReader.read.count", "3");
        var reader = checking(List.of("1", "2"));

        reader.open(context);

        assertThat(readAll(reader)).containsExactly("1", "2");
    }

    // ---- ファイル（パースできない行を含む） ----

    private record Row(String code, String name) {
    }

    private ResumeKeyCheckingItemReader<Row> fileReader(Path file) {
        FlatFileItemReader<Row> delegate = CsvItemReaderFactory.create("rowReader", new FileSystemResource(file),
                Row.class, StandardCharsets.UTF_8, 1, "code", "name");
        delegate.setSaveState(false);
        return new ResumeKeyCheckingItemReader<>("rowResume", delegate, Row::code);
    }

    private static void write(Path file, String... lines) throws Exception {
        Files.write(file, List.of(lines), StandardCharsets.UTF_8);
    }

    @Test
    void 最後に読んだ行がパースできない行の場合＿その行の内容を照合しリスタートで続きから読む() throws Exception {
        Path file = tempDir.resolve("in.csv");
        write(file, "code,name", "A,a", "B,b,extra", "C,c");
        var reader = fileReader(file);
        var context = new ExecutionContext();
        reader.open(context);
        reader.read();
        assertThatThrownBy(reader::read).isInstanceOf(FlatFileParseException.class);
        reader.update(context); // パースできない行を Skip してコミットした状態
        reader.close();

        var restarted = fileReader(file);
        restarted.open(context);

        assertThat(restarted.read()).isEqualTo(new Row("C", "c"));
    }

    @Test
    void パースできない行のキーを保存する場合＿行の内容を保存せずハッシュを保存する() throws Exception {
        Path file = tempDir.resolve("in.csv");
        write(file, "code,name", "A,a", "SECRET,b,extra");
        var reader = fileReader(file);
        var context = new ExecutionContext();
        reader.open(context);
        reader.read();
        assertThatThrownBy(reader::read).isInstanceOf(FlatFileParseException.class);
        reader.update(context);
        reader.close();

        String savedKey = context.getString(ResumeKeyCheckingItemReader.lastKeyKey("rowResume"));
        assertThat(savedKey).startsWith(ResumeKeyCheckingItemReader.UNPARSABLE_PREFIX).doesNotContain("SECRET");
        assertThat(context.getString(ResumeKeyCheckingItemReader.anchorKeyKey("rowResume"))).isEqualTo("A");
    }

    @Test
    void 不正な行をその場で直して行数が同じ場合＿リスタートで続きから読む() throws Exception {
        Path file = tempDir.resolve("in.csv");
        write(file, "code,name", "A,a", "B,b,extra", "C,c", "D,d,extra", "E,e");
        var reader = fileReader(file);
        var context = new ExecutionContext();
        reader.open(context);
        reader.read();
        assertThatThrownBy(reader::read).isInstanceOf(FlatFileParseException.class);
        reader.read();
        reader.update(context); // A・B（Skip）・C をコミット。D で失敗した状態
        reader.close();
        write(file, "code,name", "A,a", "B,b,extra", "C,c", "D,d", "E,e"); // D を直す

        var restarted = fileReader(file);
        restarted.open(context);

        assertThat(restarted.read()).isEqualTo(new Row("D", "d"));
    }

    @Test
    void 処理済みの不正な行を消した場合＿リスタートは失敗する() throws Exception {
        // Issue #135 の再現例: Skip 済みの B を消し D を直してリスタートすると、直した D を読み飛ばしていた
        Path file = tempDir.resolve("in.csv");
        write(file, "code,name", "A,a", "B,b,extra", "C,c", "D,d,extra", "E,e");
        var reader = fileReader(file);
        var context = new ExecutionContext();
        reader.open(context);
        reader.read();
        assertThatThrownBy(reader::read).isInstanceOf(FlatFileParseException.class);
        reader.read();
        reader.update(context);
        reader.close();
        write(file, "code,name", "A,a", "C,c", "D,d", "E,e");

        var restarted = fileReader(file);

        assertThatThrownBy(() -> restarted.open(context)).isInstanceOf(ItemStreamException.class);
    }

    // ---- 空文字・空白だけのキー（Issue #171） ----

    @Test
    void 空文字のキーの位置で止まった後に前の要素が消えていれば＿リスタートは失敗する() throws Exception {
        ExecutionContext context = commitAfter(List.of("1", "", "3", ""), 2);

        var restarted = checking(List.of("3", ""));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void 空白だけのキーの位置で止まった後に前の要素が消えていれば＿リスタートは失敗する() throws Exception {
        ExecutionContext context = commitAfter(List.of("1", " \t　", "3", " \t　"), 2);

        var restarted = checking(List.of("3", " \t　"));

        assertThatThrownBy(() -> restarted.open(context))
                .isInstanceOf(ItemStreamException.class)
                .hasMessageContaining("入力が変わった");
    }

    @Test
    void 空文字と空白だけのキーを読んだ場合＿キー無しを保存しアンカーにしない() throws Exception {
        for (String blank : List.of("", " \t　")) {
            ExecutionContext context = commitAfter(List.of("1", blank), 2);

            assertThat(context.getString(ResumeKeyCheckingItemReader.lastKeyKey("resume")))
                    .isEqualTo(ResumeKeyCheckingItemReader.NULL_KEY);
            assertThat(context.getLong(ResumeKeyCheckingItemReader.anchorPositionKey("resume"))).isEqualTo(1L);
            assertThat(context.getString(ResumeKeyCheckingItemReader.anchorKeyKey("resume"))).isEqualTo("1");
        }
    }

    @Test
    void 空文字と空白だけのキーを読み直した場合＿キー無しとして照合し続きから読む() throws Exception {
        for (String blank : List.of("", " \t　")) {
            List<String> items = List.of("1", blank, "3");
            ExecutionContext context = commitAfter(items, 2);
            var restarted = checking(items);
            restarted.open(context);
            var saved = new ExecutionContext();

            restarted.update(saved);

            assertThat(saved.getString(ResumeKeyCheckingItemReader.lastKeyKey("resume")))
                    .isEqualTo(ResumeKeyCheckingItemReader.NULL_KEY);
            assertThat(saved.getString(ResumeKeyCheckingItemReader.anchorKeyKey("resume"))).isEqualTo("1");
            assertThat(readAll(restarted)).containsExactly("3");
        }
    }

    @Test
    void 前後に空白があるキーの場合＿加工せずに保存する() throws Exception {
        ExecutionContext context = commitAfter(List.of(" 1 "), 1);

        assertThat(context.getString(ResumeKeyCheckingItemReader.lastKeyKey("resume"))).isEqualTo(" 1 ");
    }

    @Test
    void 前の版が空文字か空白だけの値を再開位置のキーに保存した場合＿リスタートは失敗する() {
        for (String blank : List.of("", " \t　")) {
            var context = new ExecutionContext();
            context.putLong("resume.position", 2L);
            context.putString("resume.last.key", blank);

            var restarted = checking(List.of("1", blank, "3"));

            assertThatThrownBy(() -> restarted.open(context))
                    .isInstanceOf(ItemStreamException.class)
                    .hasMessageContaining("再開位置の要素のキーが前回と違う");
        }
    }

    @Test
    void 前の版が空文字か空白だけの値をアンカーのキーに保存した場合＿リスタートは失敗する() {
        for (String blank : List.of("", " \t　")) {
            var context = new ExecutionContext();
            context.putLong("resume.position", 2L);
            context.putLong("resume.anchor.position", 1L);
            context.putString("resume.anchor.key", blank);

            var restarted = checking(List.of(blank, "!biz2", "3"));

            assertThatThrownBy(() -> restarted.open(context))
                    .isInstanceOf(ItemStreamException.class)
                    .hasMessageContaining("再開位置より前の要素のキーが前回と違う");
        }
    }
}
