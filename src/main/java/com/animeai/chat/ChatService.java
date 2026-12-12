package com.animeai.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.animeai.chat.dto.ChatRequest;
import com.animeai.config.AiProperties;
import com.animeai.model.AnimeCard;
import com.animeai.support.Json;
import com.animeai.rag.KnowledgeService;
import com.animeai.tool.AnimeTools;
import com.animeai.tool.KnowledgeTools;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 把 {@link TokenStream} 的回调桥接成 SSE 事件。
 *
 * <p>事件映射关系：
 * <pre>
 *   onPartialResponse   → text-delta
 *   beforeToolExecution → tool-call
 *   onToolExecuted      → tool-result   （携带结构化番剧列表，前端直接渲染卡片）
 *   onCompleteResponse  → usage + done
 *   onError             → error + 关闭
 * </pre>
 *
 * <p><b>无状态设计</b>：每次请求用上游传来的历史临时构造一份 ChatMemory，只服务于本次调用，
 * 不跨请求保留。历史窗口由上游（anime-chat/server）决定，这里不再二次裁剪，
 * 避免两处各裁一次导致上下文莫名丢失。
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** SSE 连接总时限，比模型侧 60s 超时留出余量 */
    private static final long EMITTER_TIMEOUT_MS = 120_000L;

    /**
     * 单轮对话最多允许多少次工具往返。
     *
     * 与记忆窗口大小是一对：窗口按它预留槽位，它则防止失控循环把窗口顶掉。
     * 取值与 ../anime-chat/docs/AI.md §2.5 的「maxToolRounds 默认 5」一致。
     */
    private static final int MAX_TOOL_ROUNDS = 5;

    /**
     * 越界拒答单独用一个 finishReason，而不是伪装成 {@code STOP}。
     *
     * <p>理由：这一轮**没有调用模型**，把「被守卫拦下」混进正常回答里，看板上就分不出
     * 「模型答的」和「前端式回绝」，也就无法评估守卫的命中率与误伤率。
     * 上游 NestJS 网关只把 finishReason 当字符串透传进埋点（前端忽略未知值），
     * 所以新增取值是向后兼容的。
     */
    private static final String FINISH_REASON_SCOPE_REJECTED = "SCOPE_REJECTED";

    /** 被拦截时只记前 60 字，避免把整段用户输入写进日志 */
    private static final int LOG_SNIPPET_MAX = 60;

    private final StreamingChatModel streamingChatModel;
    private final AnimeTools animeTools;
    private final KnowledgeTools knowledgeTools;
    private final KnowledgeService knowledgeService;
    private final AiProperties props;

    public ChatService(
            StreamingChatModel streamingChatModel,
            AnimeTools animeTools,
            KnowledgeTools knowledgeTools,
            ObjectProvider<KnowledgeService> knowledgeService,
            AiProperties props) {
        this.streamingChatModel = streamingChatModel;
        this.animeTools = animeTools;
        this.knowledgeTools = knowledgeTools;
        this.knowledgeService = knowledgeService.getIfAvailable();
        this.props = props;
    }

    public SseEmitter stream(ChatRequest request) {
        String conversationId = StringUtils.hasText(request.conversationId())
                ? request.conversationId()
                : UUID.randomUUID().toString();

        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        SseWriter writer = new SseWriter(emitter);

        emitter.onTimeout(() -> {
            writer.send(SseEvent.ERROR, Map.of("message", "请求超时"));
            writer.complete();
        });
        emitter.onError(e -> log.debug("SSE 连接异常: {}", e.toString()));

        List<ChatRequest.ChatMessageDto> messages = request.resolveMessages();
        if (messages.isEmpty()) {
            writer.send(SseEvent.ERROR, Map.of("message", "messages 与 message 不能同时为空"));
            writer.complete();
            return emitter;
        }

        String prompt = messages.get(messages.size() - 1).content();

        // 话题范围守卫：在**发起模型调用之前**判定，命中就直接回绝 —— 全程 0 token。
        //
        // 只把「本轮用户输入」交给守卫，不看 history：把历史拉进来会让规则不再可判定
        // （任何跑题请求都能靠「上一轮聊过番」混过去），详见 TopicScopeGuard 的类注释。
        TopicScopeGuard.Decision scope = TopicScopeGuard.judge(prompt);
        if (!scope.allowed()) {
            log.info(
                    "话题范围拦截 conversationId={} reason={} 输入长度={}",
                    conversationId, scope.reason(), prompt.length());
            log.debug("被拦截的输入片段: {}", abbreviate(prompt));
            writeScopeRejection(writer, conversationId, scope.reason());
            return emitter;
        }

        try {
            List<ChatMessage> history = toHistory(messages.subList(0, messages.size() - 1));

            // 窗口必须覆盖「历史 + 本轮 user (1) + 全部工具往返 (2 * MAX_TOOL_ROUNDS：ai(toolCall) + toolResult)」。
            // 若窗口过小，toolResult 进入会把本轮 user 挤出，导致模型答非所问。
            int window = history.size() + 1 + 2 * MAX_TOOL_ROUNDS;
            MessageWindowChatMemory memory = MessageWindowChatMemory.withMaxMessages(window);
            if (!history.isEmpty()) {
                memory.set(history);
            }

            List<Object> registeredTools = new ArrayList<>(2);
            registeredTools.add(animeTools);
            if (knowledgeTools.isAvailable()) {
                registeredTools.add(knowledgeTools);
            }

            AnimeAssistant assistant = AiServices.builder(AnimeAssistant.class)
                    .streamingChatModel(streamingChatModel)
                    .chatMemory(memory)
                    .tools(registeredTools)
                    // 限制最大工具往返轮数，与上方窗口预留配对，防止失控循环顶掉上下文
                    .maxToolCallingRoundTrips(MAX_TOOL_ROUNDS)
                    // 工具异常时向模型返回可读指令而非原始异常（如上游 500 HTML），
                    // 避免模型看不懂报错而反复重试直至撞上工具上限。
                    .toolExecutionErrorHandler((error, context) -> {
                        String tool = context.toolExecutionRequest() == null
                                ? "番剧工具"
                                : context.toolExecutionRequest().name();
                        log.warn("工具 {} 执行失败，改为向模型返回可读提示: {}", tool, error.toString());
                        return ToolErrorHandlerResult.text(
                                "调用 " + tool + " 失败（上游数据服务异常：" + briefReason(error) + "）。"
                                        + "请直接告诉用户「番剧数据服务暂时不可用，请稍后再试」，"
                                        + "不要重复调用同一个工具，也不要编造番剧信息来填补空缺。");
                    })
                    .build();

            log.debug(
                    "stream conversationId={} 历史 {} 条，本轮长度 {}",
                    conversationId, history.size(), prompt.length());

            // 追番摘要由 NestJS 拼好传来；为空时给一句明确文案，避免提示词里出现空段
            String userAnime = StringUtils.hasText(request.userAnime())
                    ? annotateTags(request.userAnime().trim())
                    : "（这位用户还没有收藏记录，或未登录）";

            TokenStream stream = assistant.chat(java.time.LocalDate.now().toString(), userAnime, prompt);
            stream.onPartialResponse(text -> writer.send(SseEvent.TEXT_DELTA, Map.of("text", text)))
                    .beforeToolExecution(before -> writer.send(
                            SseEvent.TOOL_CALL,
                            Map.of(
                                    "name", before.request().name(),
                                    "args", jsonOrRaw(before.request().arguments()))))
                    .onToolExecuted(exec -> writer.send(SseEvent.TOOL_RESULT, toolResultPayload(exec)))
                    .onCompleteResponse(response -> {
                        writer.send(SseEvent.USAGE, usagePayload(response));
                        writer.send(SseEvent.DONE, donePayload(conversationId, response));
                        writer.complete();
                    })
                    .onError(error -> {
                        log.warn("模型流式返回错误: {}", error.toString());
                        writer.send(SseEvent.ERROR, Map.of("message", safeMessage(error)));
                        writer.complete();
                    })
                    .start();
        } catch (Exception e) {
            // 兜底：例如没配 API key 时会在发起阶段就抛，必须转成 SSE 错误事件，
            // 否则客户端拿到一个不结束的空连接，比直接报错更难排查。
            log.error("发起对话失败", e);
            writer.send(SseEvent.ERROR, Map.of("message", safeMessage(e)));
            writer.complete();
        }

        return emitter;
    }

    /**
     * 走**正常 SSE 流**把拒答文案发出去 —— 不是 HTTP 4xx，也不发 {@code error} 事件。
     *
     * <p>三点都是刻意的：
     * <ol>
     *   <li><b>不是错误</b>：拒答是正常业务结果。走 4xx 的话前端只有一套「出错了」的展示，
     *       而网关还会把它记成 {@code status=error} 的埋点，把「守卫拦下」污染成「服务故障」。</li>
     *   <li><b>仍然发 usage</b>：前端与网关都按「text-delta → usage → done」认定一轮完整结束。
     *       值全是 0 —— 这一轮确实一个 token 都没花，这正是前置拦截的意义。</li>
     *   <li><b>done 里 model 为 null</b>：没有调用任何模型。填上配置里的模型名会让人误以为
     *       模型参与过（网关那边只在 {@code typeof model === 'string'} 时取值，null 会被自然忽略）。</li>
     * </ol>
     */
    private void writeScopeRejection(
            SseWriter writer, String conversationId, TopicScopeGuard.Reason reason) {
        writer.send(SseEvent.TEXT_DELTA, Map.of("text", scopeRejectionText(reason)));
        writer.send(
                SseEvent.USAGE,
                Map.of("promptTokens", 0, "completionTokens", 0, "totalTokens", 0));
        writer.send(SseEvent.DONE, scopeDonePayload(conversationId));
        writer.complete();
    }

    private Map<String, Object> scopeDonePayload(String conversationId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("conversationId", conversationId);
        payload.put("finishReason", FINISH_REASON_SCOPE_REJECTED);
        payload.put("model", null);
        return payload;
    }

    /**
     * 拒答文案：简短说明只聊动漫，并给出可执行引导。
     *
     * <p>仅拦截类 reason（{@code INJECTION_ATTEMPT} / {@code IDENTITY_PROBE} / {@code OUT_OF_SCOPE}）
     * 会走到这里。
     */
    private static String scopeRejectionText(TopicScopeGuard.Reason reason) {
        return switch (reason) {
            case INJECTION_ATTEMPT, IDENTITY_PROBE ->
                    "我只聊动漫相关的事，别的设定就不参与了～"
                            + "想找番的话，直接说类型、年份或「类似某某」就行。";
            default ->
                    "我只能聊动漫相关的话题～想看什么类型？"
                            + "给个关键词或年份就行，比如「2020 年之后的恋爱番」。";
        };
    }

    private static String abbreviate(String text) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= LOG_SNIPPET_MAX
                ? flat
                : flat.substring(0, LOG_SNIPPET_MAX) + "…";
    }

    /** 上游传来的 role/content 映射为 LangChain4j 的消息类型；未知 role 当作用户消息。 */
    private static List<ChatMessage> toHistory(List<ChatRequest.ChatMessageDto> messages) {
        List<ChatMessage> history = new ArrayList<>(messages.size());
        for (ChatRequest.ChatMessageDto m : messages) {
            if ("assistant".equalsIgnoreCase(m.role())) {
                history.add(AiMessage.from(m.content()));
            } else {
                history.add(UserMessage.from(m.content()));
            }
        }
        return history;
    }

    /** 工具结果：列表型结果额外挂到 subjects 字段，前端可直接当卡片数组用。 */
    private Map<String, Object> toolResultPayload(ToolExecution execution) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", execution.request().name());
        payload.put("failed", execution.hasFailed());

        Object result = execution.resultObject();
        if (result == null) {
            result = jsonOrRaw(execution.result());
        }
        if (result instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof AnimeCard) {
            payload.put("subjects", list);
        } else if (result instanceof AnimeTools.AnimeDetail detail && detail.card() != null) {
            payload.put("subjects", List.of(detail.card()));
        } else {
            payload.put("result", result);
        }
        return payload;
    }

    private Map<String, Object> usagePayload(ChatResponse response) {
        TokenUsage usage = response.tokenUsage();
        Map<String, Object> payload = new LinkedHashMap<>();
        if (usage != null) {
            payload.put("promptTokens", usage.inputTokenCount());
            payload.put("completionTokens", usage.outputTokenCount());
            payload.put("totalTokens", usage.totalTokenCount());
        }
        return payload;
    }

    private Map<String, Object> donePayload(String conversationId, ChatResponse response) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("conversationId", conversationId);
        payload.put(
                "finishReason",
                response.finishReason() == null ? null : response.finishReason().name());
        // 带上模型名：上游（NestJS 网关）要做用量统计，但它自己不知道实际用的是哪个模型，
        // 只有这里知道。前端忽略多余字段，所以加它不影响既有解析。
        payload.put("model", props.chat().model());
        return payload;
    }

    /**
     * 把异常压成短文本，避免大段 HTML/堆栈挤占模型上下文。
     */
    private static String briefReason(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String name = root.getClass().getSimpleName();
        String message = root.getMessage();
        if (message == null || message.isBlank()) return name;
        String trimmed = message.replaceAll("\\s+", " ").trim();
        return name + ": " + trimmed.substring(0, Math.min(80, trimmed.length()));
    }

    /** 把 JSON 字符串还原成对象，避免在 SSE 里嵌套一层转义字符串。 */
    private Object jsonOrRaw(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return Json.MAPPER.readTree(json);
        } catch (Exception e) {
            return json;
        }
    }

    /**
     * 给追番摘要补上题材标签：`【在看】400602:葬送的芙莉莲` → `【在看】葬送的芙莉莲(奇幻/治愈/冒险)`。
     *
     * <p>为什么要这一步：模型即使知道「这人看过芙莉莲」，也只能靠自己的记忆猜它是什么类型；
     * 而知识库里的 {@code meta_tags} 是清洗过的题材词，拿它拼进上下文，
     * 推荐才有**可核对**的口味依据，而不是模型的印象。
     *
     * <p>取不到标签时原样返回（保留标题），绝不因为查标签失败让对话失败。
     */
    private String annotateTags(String raw) {
        if (!StringUtils.hasText(raw) || knowledgeService == null) return raw;
        try {
            List<Integer> ids = new ArrayList<>();
            for (String line : raw.split("\\R")) {
                int close = line.indexOf('】');
                if (close < 0) continue;
                for (String item : line.substring(close + 1).split("[;；]")) {
                    String trimmed = item.trim();
                    int colon = trimmed.indexOf(':');
                    if (colon <= 0) continue;
                    String idPart = trimmed.substring(0, colon).trim();
                    if (idPart.matches("\\d{1,9}")) ids.add(Integer.parseInt(idPart));
                }
            }
            if (ids.isEmpty()) return raw;

            Map<Integer, List<String>> tags = knowledgeService.tagsOf(ids);
            if (tags.isEmpty()) return raw;

            StringBuilder out = new StringBuilder();
            for (String line : raw.split("\\R")) {
                int close = line.indexOf('】');
                if (close < 0) {
                    out.append(line).append('\n');
                    continue;
                }
                out.append(line, 0, close + 1);
                List<String> parts = new ArrayList<>();
                for (String item : line.substring(close + 1).split("[;；]")) {
                    String trimmed = item.trim();
                    if (trimmed.isEmpty()) continue;
                    int colon = trimmed.indexOf(':');
                    String idPart = colon > 0 ? trimmed.substring(0, colon).trim() : "";
                    String title = colon > 0 ? trimmed.substring(colon + 1).trim() : trimmed;
                    List<String> tagList = idPart.matches("\\d{1,9}")
                            ? tags.get(Integer.parseInt(idPart))
                            : null;
                    // 标签最多留 4 个：再多只是重复信息，白占 token
                    parts.add(tagList == null || tagList.isEmpty()
                            ? title
                            : title + "(" + String.join("/", tagList.subList(0, Math.min(4, tagList.size()))) + ")");
                }
                out.append(String.join("；", parts)).append('\n');
            }
            return out.toString().trim();
        } catch (RuntimeException e) {
            log.debug("补追番标签失败，按原文处理: {}", e.toString());
            return raw;
        }
    }

    /**
     * 把异常转成**用户能看懂的原因**，而不是把英文原文甩给前端。
     *
     * <p>之前「exceeded 5 tool calling round trips」这种字符串会原样出现在界面上，
     * 用户只看到一段红字和一句英文，既不知道发生了什么、也不知道能不能继续。
     */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null ? "" : error.getMessage();
        String lower = raw.toLowerCase();
        if (raw.contains("maxToolCallingRoundTrips") || raw.contains("tool calling round trips")) {
            return "这轮查得太久了（工具调用次数超限），没能给出完整结果。"
                    + "换个更具体的问法、或者缩小范围再试试。";
        }
        if (lower.contains("timeout") || lower.contains("timed out")) {
            return "上游服务响应超时，这轮没答完。稍等一下再问一次。";
        }
        if (lower.contains("rate limit") || raw.contains("429")) {
            return "上游服务限流了，稍等一会儿再问。";
        }
        // 上游鉴权失败：原文是 "Authentication Fails, Your api key: ****test is invalid"，
        // 既对用户无意义，还会把 key 尾部片段泄露到前端，必须转译。
        if (lower.contains("authentication")
                || lower.contains("invalid api key")
                || lower.contains("unauthorized")
                || raw.contains("401")) {
            return "上游服务鉴权失败（API key 无效或已失效），请联系管理员。";
        }
        if (lower.contains("connection") || lower.contains("connect")) {
            return "连不上上游服务，这轮没答完。检查网络后再试。";
        }
        return raw.isBlank() ? error.getClass().getSimpleName() : raw;
    }
}
