package com.animeai.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import com.animeai.tool.BangumiClient;

import org.junit.jupiter.api.Test;

/** 语料文档构造单测（不联网、不启 Spring）。 */
class CorpusLoaderTest {

    private static BangumiClient.Subject sampleSubject() {
        return new BangumiClient.Subject(
                10380L,
                "Steins;Gate",
                "命运石之门",
                new BangumiClient.Images(null, null, null, "https://example.com/s.jpg", null),
                new BangumiClient.Rating(12, 10000, 8.8),
                "2011-04-06",
                24,
                24,
                List.of(new BangumiClient.Tag("轮回", 100), new BangumiClient.Tag("悬疑", 80)),
                List.of("TV", "科幻", "游戏改"),
                "秋叶原的微波炉时间机器。");
    }

    @Test
    void repeatsMetaTagsInTextWithoutMutatingPayload() {
        KnowledgeDocument doc = CorpusLoader.toDocument(sampleSubject(), 2);

        assertTrue(doc.text().contains("[类型] 动画 TV、科幻、游戏改、TV、科幻、游戏改"));
        assertEquals(List.of("TV", "科幻", "游戏改"), doc.payload().get("meta_tags"));
    }

    @Test
    void clampsWeightWithinOneToThree() {
        KnowledgeDocument low = CorpusLoader.toDocument(sampleSubject(), 0);
        KnowledgeDocument high = CorpusLoader.toDocument(sampleSubject(), 9);

        assertTrue(low.text().contains("[类型] 动画 TV、科幻、游戏改\n"));
        assertTrue(high.text().contains("[类型] 动画 TV、科幻、游戏改、TV、科幻、游戏改、TV、科幻、游戏改\n"));
    }
}
