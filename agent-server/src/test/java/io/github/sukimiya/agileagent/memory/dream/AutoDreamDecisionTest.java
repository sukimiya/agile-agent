package io.github.sukimiya.agileagent.memory.dream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.github.sukimiya.agileagent.memory.dream.AutoDreamDecision.InvalidOutputException;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamDecision.Kind;

class AutoDreamDecisionTest {

    @Test
    void noChangeIsADecisionAndDropsAnyWriteFields() {
        var decision = AutoDreamDecision.parse("""
                {"decision":"NO_CHANGE","overview":"不要写","items":[{"content":"不要写"}],
                "indexNotes":[{"chunkId":"c","note":"不要写"}]}
                """);
        assertThat(decision.kind()).isEqualTo(Kind.NO_CHANGE);
        assertThat(decision.overview()).isNull();
        assertThat(decision.items()).isEmpty();
        assertThat(decision.indexNotes()).isEmpty();
    }

    @Test
    void writeParsesDerivedProductsOnly() {
        var decision = AutoDreamDecision.parse("""
                {"decision":"WRITE","overview":"全文","items":[{"itemType":"FACT","content":"工号是 W-5518",
                "assertion":"USER_STATED","sourceMessageIds":["m1"],"targetItemId":null,"expectedRevision":null}],
                "indexNotes":[{"chunkId":"c1","note":"更正"}]}
                """);
        assertThat(decision.kind()).isEqualTo(Kind.WRITE);
        assertThat(decision.overview()).isEqualTo("全文");
        assertThat(decision.items()).singleElement().satisfies(item -> {
            assertThat(item.content()).isEqualTo("工号是 W-5518");
            assertThat(item.assertion()).isEqualTo("USER_STATED");
            assertThat(item.sourceMessageIds()).containsExactly("m1");
        });
        assertThat(decision.indexNotes()).singleElement().satisfies(note -> {
            assertThat(note.chunkId()).isEqualTo("c1");
            assertThat(note.note()).isEqualTo("更正");
        });
    }

    @Test
    void unreadableOutputIsNotANoChangeDecision() {
        assertThatThrownBy(() -> AutoDreamDecision.parse("")).isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> AutoDreamDecision.parse("[]")).isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> AutoDreamDecision.parse("{\"decision\":\"MAYBE\"}"))
                .isInstanceOf(InvalidOutputException.class);
    }

    @Test
    void promptOffersAWritePathWithoutAMustMergeScript() {
        var instructions = AutoDreamPrompt.instructions();
        assertThat(instructions).contains("什么都不改").contains("NO_CHANGE").contains("WRITE");
        assertThat(instructions).doesNotContain("必须合并这些").doesNotContain("必须删除这些")
                .doesNotContain("必须合并以下").doesNotContain("必须删除以下");
        var body = AutoDreamPrompt.body(new AutoDreamMaterials(java.util.List.of(), java.util.List.of(),
                java.util.List.of(), java.util.List.of(), "库存全文", false));
        assertThat(body).contains("库存全文").contains("经历").contains("派生索引").contains("关键记忆");
    }
}
