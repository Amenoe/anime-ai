package com.animeai.tool;

import java.util.List;
import java.util.Map;

import com.animeai.config.AiProperties;
import com.animeai.model.AnimeCard;
import com.animeai.rag.KnowledgeHit;
import com.animeai.rag.KnowledgeService;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 向量知识库检索工具（独立注册单元）。
 *
 * <p>为什么从 {@link AnimeTools} 拆出来：当未配置 embedding 或 {@code ai.retrieval.enabled=false}，
 * 或 Qdrant 刚发生异常处于短暂熔断窗口时，{@link com.animeai.chat.ChatService} 可以直接不向模型注册本工具，
 * 避免模型在「知识库本就不可用」的情况下连试两次空跑、白白浪费工具往返轮次。
 */
@Component
public class KnowledgeTools {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeTools.class);

    private static final int DEFAULT_LIMIT = 8;
    private static final int MAX_LIMIT = 20;
    /** 运行时异常后的短暂熔断时间，避免 Qdrant 挂掉时每轮对话都反复超时重试 */
    private static final long FAILURE_COOLDOWN_MS = 60_000L;

    private final KnowledgeService knowledge;
    private final AiProperties props;
    private volatile long degradedUntilMs = 0L;

    public KnowledgeTools(ObjectProvider<KnowledgeService> knowledge, AiProperties props) {
        this.knowledge = knowledge.getIfAvailable();
        this.props = props;
    }

    /** 当前是否应把 {@code search_knowledge} 暴露给模型。 */
    public boolean isAvailable() {
        if (knowledge == null) {
            return false;
        }
        if (props.retrieval() != null && Boolean.FALSE.equals(props.retrieval().enabled())) {
            return false;
        }
        return System.currentTimeMillis() >= degradedUntilMs;
    }

    @Tool(name = "search_knowledge", value = """
            用语义向量检索番剧简介和标签，适合用户想不起作品名、只记得人物设定、剧情或氛围的场景。
            例如「主角是红发剑士，结局很虐」「时间循环的悬疑番」。
            已知作品名、评分、年份或榜单排序请使用 search_anime / browse_anime。
            注意：知识库以经典高排名番为主，近期新番或具体招式细节可能未收录；
            若调用一次后返回空或没有明显沾边的条目，**不要换说法重复调用本工具**，
            请立刻改用「按自身记忆联想候选番名 + search_anime 核验」。
            """)
    public List<AnimeCard> searchKnowledge(
            @P("自然语言描述，例如「时间循环 悬疑」或「红发剑士 结局很虐」") String query,
            @P(value = "返回条数，默认 8，最多 20", required = false) Integer limit) {
        if (knowledge == null) {
            log.warn("search_knowledge 被调用但 embedding 未配置");
            return List.of();
        }
        if (props.retrieval() != null && Boolean.FALSE.equals(props.retrieval().enabled())) {
            log.warn("search_knowledge 已被 ai.retrieval.enabled=false 关闭，跳过检索");
            return List.of();
        }
        int effectiveLimit = (limit == null || limit <= 0) ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        try {
            List<KnowledgeHit> hits = knowledge.retrieve(query, effectiveLimit, Map.of());
            degradedUntilMs = 0L;
            return hits.stream().map(KnowledgeTools::toCard).toList();
        } catch (RuntimeException e) {
            degradedUntilMs = System.currentTimeMillis() + FAILURE_COOLDOWN_MS;
            log.warn("search_knowledge 检索失败，降级为空结果并熔断 {}s（对话继续）: {}",
                    FAILURE_COOLDOWN_MS / 1000, e.toString());
            return List.of();
        }
    }

    private static AnimeCard toCard(KnowledgeHit hit) {
        Map<String, Object> p = hit.payload();
        return new AnimeCard(
                hit.subjectId(),
                stringValue(p.get("name"), "#" + hit.subjectId()),
                stringValue(p.get("name_cn"), stringValue(p.get("name"), "#" + hit.subjectId())),
                stringValue(p.get("cover"), null),
                numberValue(p.get("rating")),
                integerValue(p.get("rank")),
                stringValue(p.get("date"), null),
                stringList(p.get("tags")),
                hit.text());
    }

    private static String stringValue(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private static Double numberValue(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    private static Integer integerValue(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().map(String::valueOf).toList();
    }
}
