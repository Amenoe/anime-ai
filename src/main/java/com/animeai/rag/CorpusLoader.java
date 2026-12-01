package com.animeai.rag;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

import com.animeai.config.AiProperties;
import com.animeai.tool.BangumiClient;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 从 Bangumi（默认）或只读 MySQL {@code anime} 表构造检索文档；不写业务库。 */
@Component
public class CorpusLoader {
    private final AiProperties props;
    private final BangumiClient bangumi;

    public CorpusLoader(AiProperties props, BangumiClient bangumi) {
        this.props = props;
        this.bangumi = bangumi;
    }

    public List<KnowledgeDocument> loadFromMySql(Integer requestedLimit) {
        AiProperties.Corpus config = props.corpus();
        if (config.jdbcUrl() == null || config.jdbcUrl().isBlank()) {
            // 调用方要求用 mysql 源，但服务端没启用它 —— 这是「该 source 不可用」，不是服务端故障
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "未配置 AI_CORPUS_JDBC_URL，或直接在请求中传 documents");
        }
        int limit = requestedLimit == null || requestedLimit <= 0 ? 3000 : Math.min(requestedLimit, 10000);
        String sql = "SELECT anime_id,title,category,pub_time,description,season,rank,region,status FROM anime ORDER BY anime_id LIMIT ?";
        List<KnowledgeDocument> documents = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(config.jdbcUrl(), config.username(), config.password());
                var statement = connection.prepareStatement(sql)) {
            statement.setInt(1, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long id = rows.getLong("anime_id");
                    String title = text(rows.getString("title"));
                    String description = text(rows.getString("description"));
                    String content = "[标题] " + title + "\n[类型] " + text(rows.getString("category"))
                            + "\n[年份] " + text(rows.getString("pub_time")) + "\n[季度] " + text(rows.getString("season"))
                            + "\n[地区] " + text(rows.getString("region")) + "\n[状态] " + text(rows.getString("status"))
                            + "\n[排名] " + text(rows.getString("rank")) + "\n[简介] " + description;
                    documents.add(new KnowledgeDocument(id, content, Map.of(
                            "subject_id", id,
                            "name", title,
                            "year", year(rows.getString("pub_time")),
                            "text", content)));
                }
            }
        } catch (Exception e) {
            /*
             * 连同 root cause 一起说出来。这里最容易踩的坑是 URL 里的 characterEncoding：
             * 写成 utf8mb4（MySQL 的字符集名）会得到 UnsupportedEncodingException，
             * 而只回一句「读取 anime 表失败」根本看不出问题在哪。
             */
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "读取 anime 表失败：" + root.getClass().getSimpleName()
                            + (root.getMessage() == null ? "" : " - " + root.getMessage()),
                    e);
        }
        return documents;
    }

    /** Bangumi 排名浏览接口完整分页；限速 1 req/s，最多导入 3000 条。 */
    public List<KnowledgeDocument> loadFromBangumi(Integer requestedLimit) {
        int limit = requestedLimit == null || requestedLimit <= 0 ? 3000 : Math.min(requestedLimit, 3000);
        List<KnowledgeDocument> documents = new ArrayList<>(limit);
        for (int offset = 0; offset < limit; offset += 100) {
            if (offset > 0) {
                try { Thread.sleep(1000); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Bangumi 语料分页被中断", e);
                }
            }
            List<BangumiClient.Subject> subjects = bangumi.browseKnowledgeSubjects(Math.min(100, limit - offset), offset);
            if (subjects.isEmpty()) break;
            int weight = resolveMetaTagsWeight();
            for (BangumiClient.Subject subject : subjects) documents.add(toDocument(subject, weight));
            if (subjects.size() < 100) break;
        }
        return documents;
    }

    private int resolveMetaTagsWeight() {
        Integer configured = props.corpus() == null ? null : props.corpus().metaTagsWeight();
        if (configured == null) return 2;
        return Math.max(1, Math.min(configured, 3));
    }

    static KnowledgeDocument toDocument(BangumiClient.Subject subject, int metaTagsWeight) {
        String name = text(subject.name());
        String nameCn = text(subject.nameCn());
        List<String> tags = subject.tags() == null ? List.of() : subject.tags().stream()
                .map(BangumiClient.Tag::name).filter(value -> value != null && !value.isBlank()).toList();
        List<String> metaTags = subject.metaTags() == null ? List.of() : subject.metaTags();
        int weight = Math.max(1, Math.min(metaTagsWeight, 3));
        List<String> weightedMetaTags = new ArrayList<>(metaTags.size() * weight);
        for (int i = 0; i < weight; i++) {
            weightedMetaTags.addAll(metaTags);
        }
        String summary = text(subject.summary());
        int year = year(subject.date());
        Double rating = subject.rating() == null ? null : subject.rating().score();
        Integer rank = subject.rating() == null ? null : subject.rating().rank();
        String cover = subject.images() == null ? null : subject.images().small();
        String content = "[标题] " + (nameCn.isBlank() ? name : nameCn)
                + (nameCn.isBlank() || nameCn.equals(name) ? "" : " / " + name)
                + "\n[类型] 动画 " + String.join("、", weightedMetaTags)
                + "\n[标签] " + String.join("、", tags)
                + "\n[年份] " + year + " [评分] " + (rating == null ? "" : rating)
                + " [排名] " + (rank == null ? "" : rank)
                + "\n[简介] " + summary;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subject_id", subject.id());
        payload.put("name", name.isBlank() ? nameCn : name);
        payload.put("name_cn", nameCn.isBlank() ? name : nameCn);
        payload.put("tags", tags);
        // payload 保持原始 meta_tags，不重复，避免污染结构化过滤与前端展示
        payload.put("meta_tags", metaTags);
        payload.put("year", year);
        payload.put("rating", rating);
        payload.put("rank", rank);
        payload.put("date", subject.date());
        payload.put("cover", cover);
        return new KnowledgeDocument(subject.id(), content, payload);
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }

    private static int year(String value) {
        if (value == null || value.length() < 4) return 0;
        try { return Integer.parseInt(value.substring(0, 4)); } catch (NumberFormatException e) { return 0; }
    }
}
