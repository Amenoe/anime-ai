package com.animeai.rag;

import java.util.List;
import java.util.Map;

import com.animeai.config.AiProperties;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** RAG 管理入口：索引构建与纯检索，与对话生成链路解耦。 */
@RestController
@RequestMapping("/internal")
@ConditionalOnExpression("'${ai.embedding.api-key:}' != ''")
public class KnowledgeController {
    private final KnowledgeService knowledge;
    private final CorpusLoader corpus;
    private final AiProperties props;

    public KnowledgeController(KnowledgeService knowledge, CorpusLoader corpus, AiProperties props) {
        this.knowledge = knowledge;
        this.corpus = corpus;
        this.props = props;
    }

    @PostMapping("/retrieve")
    public RetrieveResponse retrieve(@Valid @RequestBody RetrieveRequest request) {
        int topK = request.topK() == null ? props.qdrant().topK() : request.topK();
        List<Map<String, Object>> hits = knowledge.retrieve(
                        request.query(), topK, request.filters(), request.strategy())
                .stream().map(hit -> Map.<String, Object>of(
                        "subject_id", hit.subjectId(), "score", hit.score(), "text", hit.text(), "payload", hit.payload()))
                .toList();
        return new RetrieveResponse(hits);
    }

    @PostMapping("/knowledge/ingest")
    public Map<String, Object> ingest(@RequestBody IngestRequest request) {
        boolean suppliedDocuments = request.documents() != null;
        // 传了空数组是**调用方的意图矛盾**：不传才会走默认语料源。
        // 不报错的话它会静默走默认源（甚至真的导入成功），与调用方预期不符。
        if (suppliedDocuments && request.documents().isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "documents 为空数组；不传该字段才会走默认语料源（bangumi/mysql）");
        }
        boolean useBangumi = "bangumi".equalsIgnoreCase(request.source())
                || (!StringUtils.hasText(request.source()) && !StringUtils.hasText(props.corpus().jdbcUrl()));
        String source = suppliedDocuments ? "request" : useBangumi ? "bangumi" : "mysql";
        List<KnowledgeDocument> documents = suppliedDocuments
                ? request.documents()
                : useBangumi ? corpus.loadFromBangumi(request.limit()) : corpus.loadFromMySql(request.limit());
        // 0 条必须报错，避免与「全部命中 hash 幂等跳过（upserted=0）」混淆
        if (documents.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "语料源 " + source + " 返回 0 条，未导入任何数据；请检查 ai.corpus 配置或语料源是否可达");
        }
        return Map.of("upserted", knowledge.ingest(documents), "loaded", documents.size(), "source", source);
    }

    /**
     * @param strategy 检索策略，留空时走 {@code ai.retrieval.strategy}（默认 {@code hybrid}）。
     *                 可选 vector / hybrid / rrf / hybrid-rrf，便于同一语料跑对照实验。
     */
    public record RetrieveRequest(
            @NotBlank String query, Integer topK, Map<String, Object> filters, String strategy) {}

    public record RetrieveResponse(List<Map<String, Object>> hits) {}

    public record IngestRequest(Integer limit, String source, List<KnowledgeDocument> documents) {}
}
