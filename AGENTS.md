# AGENTS.md

`anime-ai` 仓库协作规则与工程导览。AI 系统总览、SSE 协议、工具矩阵与 RAG 架构见
[`../anime-chat/docs/AI.md`](../anime-chat/docs/AI.md)。

## 通用规则

- 修改前检查 Git 状态、相关实现与跨仓契约；保留已有的未提交改动。
- **守住架构边界**：本仓只负责检索与模型编排，不碰用户/房间/配额等业务数据（归 `anime-chat/server`），仅在配置 `AI_CORPUS_JDBC_URL` 时只读 `anime` 表。
- 不读取、输出或提交 API key、内部令牌、真实用户对话和 `.env` 文件；联网测试需留意请求范围。
- 修改后务必执行 `mvn -q -B clean compile` 与相关单测；改动 SSE 协议时同步检查 `anime-chat/server` 网关、`anime-chat/client` 解析器及 `docs/AI.md` / `docs/api-contract.md`。

## 项目定位与调用链

`anime-chat/client`（Vue 3）→ `anime-chat/server`（NestJS，鉴权/配额/转发）→ `anime-ai`（本仓，Spring Boot 4 + LangChain4j）→ DeepSeek / Bangumi / Qdrant / TMDB

## 常用命令

```bash
mvn spring-boot:run          # 启动服务（8013）
mvn -q -B clean compile      # 全量编译（必须带 clean，避免 target 旧 class 掩盖编译错误）
mvn test                     # 全部单测（BangumiClientTest 会请求真实 Bangumi API）
mvn -B package -DskipTests   # 打包
```

> Maven 不在默认 `PATH` 时：`export PATH="$PATH:/Users/rain/Java/apache-maven-3.9.9/bin"`。

## 配置与风格

- `cp .env.example .env` 后填写 `AI_CHAT_API_KEY`；`application.yml` 通过 `spring.config.import` 自动加载当前工作目录下的 `.env`（无需手动 `export`；异地运行 jar 时需用绝对路径）。
- `AI_INTERNAL_TOKEN` 必须与 `anime-chat/server` 一致，否则转发返回 401；`.env` 永不提交。
- 注释、日志、commit、文案一律中文；commit 使用 emoji 前缀 Angular 风格（`🌟feat(scope): subject`）。

## 关键架构与踩坑红线（改动前必读）

1. **手工装配 Bean，不用 `langchain4j-spring-boot4-starter`**
   该 starter 处于 beta 线，配置键与自动装配易变动；统一在 `AiConfig` 显式声明。

2. **服务无状态，严禁把会话记忆做成单例 Bean**
   会话历史由 `anime-chat/server` 的 MySQL 持有并随请求传入，`ChatService` 按请求新建 `MessageWindowChatMemory` 与 `AnimeAssistant`。
   - ⚠️ 窗口容量必须预留为 `history.size() + 1 + 2 * MAX_TOOL_ROUNDS`（1 个本轮 `user` + 每轮工具往返占 `ai(toolCall)` 与 `toolResult` 2 槽），并与 `maxToolCallingRoundTrips(MAX_TOOL_ROUNDS)` 成对维护，否则工具返回会把本轮用户问题挤出上下文。

3. **Jackson 2 / Jackson 3 并存**
   - Spring Boot 4 默认 Jackson 3（`tools.jackson.*`），LangChain4j 1.20.0 仍用 Jackson 2（`com.fasterxml.jackson.*`）。
   - Boot 4 不再自动装配 `com.fasterxml.jackson.databind.ObjectMapper`，注入会导致启动失败。
   - **对策**：自有序列化/反序列化统一走 `com.animeai.support.Json.MAPPER`（Jackson 2），并在外部响应 DTO 上使用 Jackson 2 注解；Spring MVC 的 REST DTO 不加 Jackson 注解，交给 Boot 4 默认处理。

4. **内部鉴权由 `InternalTokenInterceptor` 统一兜底**
   `WebConfig` 将 `InternalTokenInterceptor` 挂载到 `/internal/**`，新增内部端点默认受保护，无需在 Controller 重复校验；`AI_INTERNAL_TOKEN` 留空时仅本地跳过。

5. **话题守卫（`TopicScopeGuard`）是 fail-open、无状态、不按长度豁免的**
   - 判定在调模型之前完成（命中即 0 token 回绝），只看本轮输入不读历史；拒答需正面证据，放行不需要，避免误伤正常动漫提问。
   - 改词表前先跑离线单测 `TopicScopeGuardTest`；守卫与系统提示词分层兜底，细节见 `docs/AI.md` §2.4。

6. **数据源与工具实测结论**
   - **Bangumi**：`POST /v0/search/subjects` 的 `keyword` 仅为标题字面匹配（空串报 400，已由 `resolveKeyword` 兜底）；推荐番剧走 `browse_anime`（`GET /v0/subjects?sort=rank`）。另有必带 `User-Agent`、`rating.count` 为对象、`name_cn` 可能为空串、批量同步限速 1 req/s 等约束。
   - **TMDB（分集/角色）**：Bangumi 分集简介覆盖率仅 17%，故改用 TMDB。须遵守 ToS：应用内署名、**缓存不超过 6 个月**（`TmdbClient` 内置 24h TTL，切勿改成永久缓存）、速率约 40 req/s 遇 429 退避；输出须注明「基于剧情简介匹配，不等于画面出场」；`series_outline` 受 6000 字预算限制。
   - **RAG 知识库**：Qdrant 集合 `anime_knowledge`（BGE-M3 1024 维 + content hash 增量导入），默认 `hybrid` 策略（12 条基线 HitRate@10 100% / MRR 0.8056，评测集已扩至 24 条 v2）；不配 `AI_EMBEDDING_API_KEY` 时对话链路仍可独立启动。
