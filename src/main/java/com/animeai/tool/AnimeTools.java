package com.animeai.tool;

import java.util.List;

import com.animeai.model.AnimeCard;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 暴露给大模型的常驻番剧工具（见 ../anime-chat/docs/AI.md §2.3）：
 * <ul>
 *   <li>Bangumi 结构化查询：{@code browse_anime} / {@code search_anime} / {@code get_anime_detail}</li>
 *   <li>TMDB 分集检索：{@code series_outline} / {@code find_character_episodes}</li>
 * </ul>
 *
 * <p>向量语义检索 {@code search_knowledge} 位于 {@link KnowledgeTools}，仅在知识库可用时注册。
 */
@Component
public class AnimeTools {

    private static final Logger log = LoggerFactory.getLogger(AnimeTools.class);

    private static final int DEFAULT_LIMIT = 8;
    private static final int MAX_LIMIT = 20;
    /** keyword 为空时的兜底：Bangumi 空串关键词会 400，必须给一个非空值 */
    private static final String FALLBACK_KEYWORD = "动画";

    private final BangumiClient bangumi;
    private final SeriesKnowledge series;

    public AnimeTools(BangumiClient bangumi, SeriesKnowledge series) {
        this.bangumi = bangumi;
        this.series = series;
    }

    @Tool(name = "search_anime", value = """
            按**标题关键词**检索番剧（数据来自 Bangumi）。
            适用场景：用户说出了番剧名字（或名字的一部分），想找到它/相关作品。
            不适用场景：用户想「按题材/标签发现番剧」——本接口的 keyword 是标题字面匹配，
            不含语义与标签召回，用题材当关键词会返回大量无关条目。这种情况请改用 browse_anime。
            keyword 必填非空；tags/metaTags 只作为附加过滤，且必须与标题关键词同时成立才会收窄结果。
            """)
    public List<AnimeCard> searchAnime(
            @P("检索关键词，必填非空，应为番剧标题或其中一部分。例如「命运石之门」「进击的巨人」") String keyword,
            @P(value = "中文标签，如 科幻、悬疑、治愈。作为附加过滤，可省略", required = false) List<String> tags,
            @P(value = "公共标签，如 TV、WEB、OVA、剧场版、原创、漫画改。作为附加过滤，可省略", required = false) List<String> metaTags,
            @P(value = "最低评分（含），如 8.0。作为附加过滤，可省略", required = false) Double minRating,
            @P(value = "最早放送年份（含），如 2020。作为附加过滤，可省略", required = false) Integer yearFrom,
            @P(value = "排序：rank=排名 heat=热度 score=评分 match=匹配度。默认 match", required = false) String sort,
            @P(value = "返回条数，默认 8，最多 20", required = false) Integer limit) {

        String effectiveKeyword = resolveKeyword(keyword);
        int effectiveLimit = normalizeLimit(limit);

        log.debug(
                "searchAnime keyword={} tags={} metaTags={} minRating={} yearFrom={} sort={} limit={}",
                effectiveKeyword, tags, metaTags, minRating, yearFrom, sort, effectiveLimit);

        List<AnimeCard> cards = bangumi.searchSubjects(
                effectiveKeyword, tags, metaTags, minRating, yearFrom, sort, effectiveLimit, 0);
        log.debug("searchAnime 命中 {} 条", cards.size());
        return cards;
    }

    @Tool(name = "get_anime_detail", value = """
            按 Bangumi 条目 ID 获取单部番剧的完整简介、完整标签、集数与主要角色列表。
            适用场景：在模糊找番或确认候选时，列表里的简介不够详细，需要核对完整世界观、女主/主角名字或设定细节。
            注意：subjectId 必须来自前面 search_anime / browse_anime / search_knowledge 返回的真实 id，不要凭记忆填 id；
            单轮里只对最可疑的 1–2 部调用即可，避免过多外部请求拖慢回复。
            """)
    public AnimeDetail getAnimeDetail(
            @P("Bangumi 条目 ID，必须来自前面工具返回结果中的 id") long subjectId) {
        log.debug("getAnimeDetail subjectId={}", subjectId);
        return bangumi.getSubjectDetail(subjectId)
                .map(detail -> {
                    AnimeCard card = detail.card();
                    return new AnimeDetail(
                            card.id(),
                            card.name(),
                            card.nameCn(),
                            card.date(),
                            detail.episodes(),
                            card.score(),
                            card.rank(),
                            detail.metaTags(),
                            detail.allTags(),
                            detail.fullSummary(),
                            detail.characters(),
                            null,
                            card);
                })
                .orElseGet(() -> AnimeDetail.notFound(subjectId));
    }

    @Tool(
            name = "find_character_episodes",
            value =
                    """
            查询某个角色在某部番里出现在哪些集。用户问「XX 第几集出场」「XX 什么时候出现」
            「XX 在哪几集」时用它。

            依据是 TMDB 每集**剧情简介的文本匹配**，不是画面识别。所以回答必须说明
            「剧情简介里提到的集」，不要断言「只有这些集有她」。
            已知作品名+角色名时用它；只知道剧情片段时用 search_knowledge。
            """)
    public String findCharacterEpisodes(
            @P("作品名，例如「无职转生」") String title,
            @P("角色名，例如「艾莉丝」") String character,
            @P(value = "最多查几季，默认 2", required = false) Integer seasons) {
        return series.findCharacterEpisodes(title, character, seasons);
    }

    @Tool(
            name = "series_outline",
            value =
                    """
            获取一部番**各季各集**的剧情简介，用来回答「第一季讲了什么」「前两季讲了什么」。
            返回的是分集素材，需要你**按季归纳主线**，不要逐集复述。

            已知作品名时用它；**想不起名字、只有剧情描述**时用 search_knowledge 先找作品。
            """)
    public String seriesOutline(
            @P("作品名，例如「无职转生」") String title,
            @P(value = "只看某一季，例如 2。用户明确说「第二季/第三季」时传它，避免把其它季也拉进来",
                            required = false) Integer season,
            @P(value = "取前几季（未指定 season 时生效），默认 2", required = false) Integer seasons) {
        return series.seriesOutline(title, season, seasons);
    }

    /**
     * 给模型看的单番详情结果；附带 {@code @JsonIgnore} 的 {@link AnimeCard} 供 SSE 事件透传给前端渲染封面卡片，
     * 避免模型跨轮次直接调用 {@code get_anime_detail} 时当轮缺少卡片。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AnimeDetail(
            Long id,
            String name,
            String nameCn,
            String date,
            Integer episodes,
            Double score,
            Integer rank,
            List<String> metaTags,
            List<String> tags,
            String fullSummary,
            List<BangumiClient.CharacterBrief> characters,
            String message,
            @JsonIgnore AnimeCard card) {

        static AnimeDetail notFound(long subjectId) {
            return new AnimeDetail(
                    subjectId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "未查到 id=" + subjectId + " 的番剧条目，请确认 id 来自前面的工具返回，不要编造 id。",
                    null);
        }
    }

    @Tool(name = "browse_anime", value = """
            按年份/季度浏览高质量番剧（数据来自 Bangumi 的排名榜）。
            这是「推荐番剧」的首选工具：sort=rank 返回的是真正的经典高分作品，
            配合 year（可加 month）可以得到「2023 年」「2023 年 10 月」这类季度榜单。
            用户说「推荐几部高分番」「2023 年有什么好看的」「上季新番」时都应该用它。
            返回值已按排名从高到低，直接取前几部推荐即可。
            """)
    public List<AnimeCard> browseAnime(
            @P(value = "放送年份，如 2023。可省略，省略则返回历史总榜", required = false) Integer year,
            @P(value = "放送月份 1-12，如 10 表示十月番。仅在给了 year 时生效，可省略", required = false) Integer month,
            @P(value = "排序：rank=按排名（推荐）/ date=按放送日期。默认 rank", required = false) String sort,
            @P(value = "返回条数，默认 8，最多 20", required = false) Integer limit) {

        int effectiveLimit = normalizeLimit(limit);
        Integer effectiveMonth = (year == null) ? null : month;

        log.debug("browseAnime year={} month={} sort={} limit={}", year, effectiveMonth, sort, effectiveLimit);

        List<AnimeCard> cards = bangumi.browseSubjects(year, effectiveMonth, sort, effectiveLimit, 0);
        log.debug("browseAnime 命中 {} 条", cards.size());
        return cards;
    }

    private static int normalizeLimit(Integer limit) {
        return (limit == null || limit <= 0) ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
    }

    /** Bangumi 空关键词会直接 400，兜底为宽泛词。 */
    private static String resolveKeyword(String keyword) {
        return (keyword == null || keyword.isBlank()) ? FALLBACK_KEYWORD : keyword.trim();
    }
}
