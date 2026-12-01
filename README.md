# anime-ai

番剧 AI 服务（Java 21 + Spring Boot 4 + LangChain4j），位于 `anime-chat` 单仓（`client/` + `server/`）之后，只负责检索与模型编排，不接触业务数据。

完整工程文档位于主仓 `../anime-chat/docs/`：
- [`AI.md`](../anime-chat/docs/AI.md) — AI 架构、SSE 协议、5 个工具、话题守卫与 RAG
- [`api-contract.md`](../anime-chat/docs/api-contract.md) §4 — 网关与前端接口契约
- [`PROJECT_MEMORY.md`](../anime-chat/docs/PROJECT_MEMORY.md) — 进度看板与修复记录
- [`eval/README.md`](./eval/README.md) — RAG 离线评测与对照实验

## 核心能力

- `POST /internal/ai/chat`：DeepSeek 流式 SSE 对话（无状态，历史窗口由 `anime-chat/server` 传入）
- 5 个工具：`browse_anime` / `search_anime`（Bangumi）、`search_knowledge`（Qdrant + BGE-M3 `hybrid` 检索）、`series_outline` / `find_character_episodes`（TMDB 分集简介）
- 前置话题守卫（`TopicScopeGuard`，越界 0 token 回绝）与全局 `/internal/**` 令牌校验（`InternalTokenInterceptor`）

## 快速启动

```bash
cp .env.example .env         # 至少填写 AI_CHAT_API_KEY；AI_INTERNAL_TOKEN 需与 anime-chat/server 一致
mvn spring-boot:run          # 监听 8013（自动加载工作目录下的 .env）
```

自检：

```bash
curl -X POST http://127.0.0.1:8013/internal/ai/ping \
  -H "X-Internal-Token: $AI_INTERNAL_TOKEN"

curl -N -X POST http://127.0.0.1:8013/internal/ai/chat \
  -H 'Content-Type: application/json' \
  -H "X-Internal-Token: $AI_INTERNAL_TOKEN" \
  -d '{"message":"推荐几部科幻番"}'
```

## 请求契约

`POST /internal/ai/chat` 支持两种入参（二选一，全空返回 400）：

```jsonc
// 多轮（推荐）：最后一条必须为本轮 user，userAnime 可选
{
  "conversationId": "c1",
  "messages": [
    { "role": "user", "content": "我想看科幻" },
    { "role": "assistant", "content": "好的" },
    { "role": "user", "content": "推荐几部" }
  ],
  "userAnime": "【在看】400602:葬送的芙莉莲"
}

// 单轮（调试便捷写法）
{ "message": "推荐几部科幻番" }
```

SSE 事件格式（`text-delta` / `tool-call` / `tool-result` / `usage` / `error` / `done`，`data:` 无空格且恒为单行 JSON，其中 `done` 含 `model`）详见 [`AI.md`](../anime-chat/docs/AI.md) §2.2 与 [`SseEvent.java`](./src/main/java/com/animeai/chat/SseEvent.java)。

## 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `AI_CHAT_API_KEY` | 空 | **必填**，DeepSeek API Key |
| `AI_CHAT_BASE_URL` | `https://api.deepseek.com/v1` | OpenAI 兼容对话端点 |
| `AI_CHAT_MODEL` | `deepseek-flash` | 对话模型（另可选 `deepseek-v4-pro`） |
| `AI_INTERNAL_TOKEN` | 空 | 服务间共享密钥（与 `anime-chat/server` 一致；留空仅限本地跳过） |
| `AI_EMBEDDING_API_KEY` | 空 | SiliconFlow Key（DeepSeek 无 embedding 接口；配了才启用 RAG） |
| `AI_EMBEDDING_BASE_URL` | `https://api.siliconflow.cn/v1` | 向量模型端点 |
| `AI_EMBEDDING_MODEL` | `BAAI/bge-m3` | 1024 维向量模型 |
| `AI_QDRANT_URL` | `http://127.0.0.1:6333` | Qdrant REST 地址 |
| `AI_QDRANT_COLLECTION` | `anime_knowledge` | 向量集合名 |
| `AI_RETRIEVAL_STRATEGY` | `hybrid` | 默认检索策略：`vector` / `hybrid` / `rrf` / `hybrid-rrf` |
| `AI_RETRIEVAL_ENABLED` | `true` | RAG 总开关（`false` 时直接跳过检索与标签补全） |
| `AI_CORPUS_META_TAGS_WEIGHT` | `2` | 入库时 `meta_tags` 重复加权倍数（1–3） |
| `AI_CORPUS_JDBC_URL` | 空 | 可选，只读本地 `anime` 表（`characterEncoding` 须写 `UTF-8`） |
| `AI_CORPUS_DB_USERNAME` / `PASSWORD` | 空 | 本地语料库凭据 |
| `AI_BANGUMI_BASE_URL` | `https://api.bgm.tv` | Bangumi API 地址（生产需配 Cloudflare 反代） |
| `AI_BANGUMI_UA` | `anime-ai/0.1 …` | Bangumi 必填 `User-Agent` |
| `AI_BANGUMI_TIMEOUT` | `30s` | Bangumi 读超时（客户端另有 1 次重试） |
| `AI_TMDB_TOKEN` | 空 | 可选，TMDB v4 Read Access Token（启用分集/角色工具） |
| `AI_TMDB_BASE_URL` / `AI_TMDB_LANGUAGE` | `https://api.themoviedb.org/3` / `zh-CN` | TMDB 端点与语言 |

## RAG 知识库与 Qdrant

集合 `anime_knowledge` 以 Bangumi `subject_id` 为 point id，保存 BGE-M3 1024 维向量与元数据（含 `content_hash` 用于增量导入，单部番剧不切 chunk）。

```bash
# 启停 Qdrant（down -v 会清空向量卷，普通 stop/down 保留数据）
docker compose -f docker-compose.rag.yml up -d
docker compose -f docker-compose.rag.yml stop

# 从 Bangumi 导入 3000 条（限速 1 req/s，重复执行仅重算变更项）
curl -X POST http://127.0.0.1:8013/internal/knowledge/ingest \
  -H 'Content-Type: application/json' -H "X-Internal-Token: $AI_INTERNAL_TOKEN" \
  -d '{"source":"bangumi","limit":3000}'

# 纯检索接口（供离线评测）
curl -X POST http://127.0.0.1:8013/internal/retrieve \
  -H 'Content-Type: application/json' -H "X-Internal-Token: $AI_INTERNAL_TOKEN" \
  -d '{"query":"时间循环 悬疑","topK":5}'
```

## 测试与开发红线

```bash
mvn -q -B clean compile   # 验证编译必须带 clean
mvn test                  # 运行全部单测（BangumiClientTest 会请求真实 Bangumi API）
```

> Jackson 2/3 并存、无状态 `ChatMemory` 槽位预留、Bangumi/TMDB 实测约束等详见 [`AGENTS.md`](./AGENTS.md)。

## 技术栈

Spring Boot 4.0.8 · Java 21 · LangChain4j 1.20.0 · Qdrant · Maven
