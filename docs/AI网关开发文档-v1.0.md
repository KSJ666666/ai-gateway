# AI 网关开发文档 v1.0

| 项目 | 内容 |
|---|---|
| 文档状态 | v1.0，设计与实现已对齐；验证结果见第 9 节 |
| 更新日期 | 2026-12-14 |
| 上一版本 | 《AI 网关开发文档（初稿 v0.1）》 |
| 对应方案 | 《实习简历第二项目选型方案》方案 A：轻量 AI 网关 |
| 代码位置 | `ai-gateway/`（Java 21 / Spring Boot 3.5.16 / Maven） |

本版相对初稿的变化：初稿中的 21 个【待确认】问题全部给出决策（第 7 节）；补齐了初稿缺失的接口定义、错误码体系、数据结构、线程与超时取值、配置项和文件范围；记录了实现过程中实际解决的问题（第 8 节）和已完成的验证（第 9 节）。仍需你本人执行的事项集中列在第 10 节。

---

## 1. 项目定位与目标

### 1.1 定位

一个 **OpenAI 兼容的大模型统一入口**。调用方（项目一的客服中枢，或其他任何使用 OpenAI SDK 的程序）把 `base_url` 指向网关，即可获得统一的鉴权、限流、多供应商路由与故障转移、用量统计，而无需改动业务代码。

网关不理解 AI：它只收发 HTTP 请求，不生成内容。

### 1.2 目标与达成情况

| 目标 | 状态 | 说明 |
|---|---|---|
| OpenAI 兼容入口，调用方零改动接入 | 已实现并实测 | 用官方 `openai` SDK 只改 `base_url`、`api_key` 调用，5 项检查全部通过 |
| 多供应商路由，单家异常时自动转移 | 已实现并实测 | 连接失败、5xx、429、首字超时均会切换下一候选 |
| 流式（SSE）与非流式两种模式 | 已实现并实测 | 流式逐块转发，断开后自动取消上游 |
| 按调用方鉴权与限流，记录 Token 用量 | 已实现并实测 | Redis + Lua 令牌桶；用量异步批量落库并可聚合查询 |
| 可演示、可验证、可写进简历 | 部分完成 | 20 个自动化测试、19 项端到端验证已通过；压测数字、真实供应商联调、演示视频待你本人执行 |

---

## 2. 功能范围

### 2.1 范围内

| 编号 | 功能 | 实现要点 | 状态 |
|---|---|---|---|
| F1 | OpenAI 兼容接口 | `POST /v1/chat/completions`，`stream=true/false`；另有 `GET /v1/models` | 完成 |
| F2 | 多供应商路由 | 虚拟模型名 → 有序候选列表；一个 `OpenAiCompatProvider` 适配所有 OpenAI 兼容厂商 | 完成 |
| F3 | SSE 流式透传 | 边收边推、心跳保活、三类超时、客户端断开时取消上游 | 完成 |
| F4 | 故障转移与熔断 | 首字前的连接失败 / 5xx / 429 / 超时切换下一候选；Resilience4j 熔断器按供应商计数 | 完成 |
| F5 | 限流与鉴权 | 网关签发 Key（只存 SHA-256 摘要）；按 Key 的 Redis + Lua 令牌桶 | 完成 |
| F6 | 用量统计 | 解析 `usage`，内存队列 + 单线程定时批量落库，`GET /usage` 聚合 | 完成 |
| F7 | 管理接口 | 签发 / 列出 Key，查询用量，均需 `X-Admin-Token` | 完成（初稿未列，见决策 5） |

### 2.2 范围外（明确不做）

语义缓存、控制台前端、Prompt 管理、计费、WebSocket、MCP、WebFlux、多租户隔离、模型评测，以及 **按 Key 的日配额**（见决策 7）。

---

## 3. 整体架构

### 3.1 请求路径

```
调用方（项目一客服中枢 / 任何 OpenAI SDK）
  │  POST /v1/chat/completions   Authorization: Bearer <网关签发的 Key>
  ▼
ApiKeyAuthFilter（Tomcat 线程）
  ├─ 生成 X-Request-Id
  ├─ SHA-256(明文 Key) → Redis 查元数据        ── 不匹配 → 401
  └─ Redis + Lua 令牌桶（按 Key 的 QPS）        ── 超限 → 429 + Retry-After
  ▼
ChatController → ChatRequestParser（校验 model / messages / stream）
  ▼                                                    ┌─────────────────────────────┐
  ├─ stream=false → 中继线程池 → ChatGatewayService     │ JDK HttpClient（HTTP/1.1）   │
  │                              逐个候选同步调用       │  Authorization: Bearer      │
  └─ stream=true  → 返回 SseEmitter（Tomcat 线程释放）  │    <供应商真实 Key>         │
                   中继线程池 → StreamRelay             └─────────────────────────────┘
                              逐行读取上游 SSE                │
                              SseEmitter.send 逐块推送        ▼
                                            DeepSeek / 通义千问（OpenAI 兼容）
  ▲
  │  响应：非流式 JSON / 流式 SSE
  ▼
调用方                        同时：UsageRecord → 内存队列 → 定时批量 → MySQL
```

### 3.2 技术栈（与初稿一致，补充了具体取值）

| 层次 | 选型 | 说明 |
|---|---|---|
| 语言与框架 | Java 21、Spring Boot 3.5.16、Spring MVC | 阻塞式 MVC，不引入 WebFlux |
| 接入线程 | Tomcat，`threads.max=200` | 只负责接入、分派、写回，不等待上游 |
| 中继线程池 | `ThreadPoolExecutor(200)`，`SynchronousQueue` + `AbortPolicy` | 每个进行中的请求占用一个线程；池满直接返回 503，不排队 |
| HTTP 客户端 | JDK `HttpClient` + `BodyHandlers.ofLines()` | 逐行读取上游 SSE |
| 流式输出 | `SseEmitter` | 请求线程立即返回，由中继线程推送 |
| 缓存与限流 | Lettuce、Lua 脚本 | 令牌桶的读、补、判、扣在脚本内原子完成 |
| 容错 | Resilience4j CircuitBreaker 2.3.0 | 只用熔断器；超时由网关自己控制，不做同供应商重试 |
| 存储 | MySQL 8 + Spring `JdbcTemplate` | 只有一张明细表、两种 SQL |
| 部署 | Docker Compose（gateway / redis / mysql / mock） | 文件已提供并通过 `docker compose config` 校验 |
| 验证 | JUnit 5 + Spring Boot Test；Python 标准库脚本 | 不依赖 JMeter 即可完成功能验收 |

### 3.3 约束

- 不用 Spring AI、LangChain4j 等 AI 框架；网关只处理 HTTP。
- 供应商真实 Key 只存在于网关配置，不会下发调用方，也不会被调用方的 Key 替换（已实测：上游只见到供应商 Key）。
- 调用方的明文 Key 不落盘，Redis 中只有 SHA-256 摘要。

---

## 4. 模块划分与文件范围

主代码 39 个 Java 文件、2782 行；测试 6 个文件、820 行。包根：`cn.ksj.gateway`。

| 包 / 文件 | 职责 | 关键点 |
|---|---|---|
| `api/ChatController` | 接收 `/v1/chat/completions`，按 `stream` 分派 | 方法级标记 `@GatewayAsyncResult` |
| `api/PolymorphicAsyncResultHandler` | 按返回值**实际类型**分派给 Spring 的 SseEmitter / DeferredResult / HttpEntity 处理器 | 解决“同一方法返回多种异步类型”的问题，见 8.1 |
| `api/ModelsController` | `GET /v1/models` | OpenAI 列表格式 |
| `api/UsageController` | `GET /usage` 聚合查询 | 需管理口令 |
| `api/AdminApiKeyController` | 签发、列出调用方 Key | 明文只返回一次 |
| `auth/ApiKeyAuthFilter` | 生成请求 ID、校验 Key、限流 | 只作用于 `/v1/**` |
| `auth/ApiKeyStore` | Key 的保存与查找 | Redis Hash，只存摘要 |
| `auth/AdminGuard` | 管理接口口令校验 | 常量时间比较，避免时序侧信道 |
| `ratelimit/TokenBucketRateLimiter` | 执行 Lua 令牌桶 | 时间取 Redis `TIME` |
| `routing/ModelRouter` | 虚拟模型 → 候选列表 | 未知模型 → 404 |
| `chat/ChatRequestParser` | 校验并解析请求体 | 只读 4 个字段 |
| `chat/ChatRequest` | 请求体改写（只改 `model`，流式补 `include_usage`） | 其余字段原样保留 |
| `chat/ChatGatewayService` | 非流式：候选循环、4xx 透传、用量记录 | 在中继线程中执行 |
| `chat/StreamRelay` | 流式：候选循环、首字看门狗、心跳、取消、用量记录 | 最核心的类 |
| `upstream/OpenAiCompatProvider` | 构造上游请求、同步调用、打开流 | 所有厂商共用 |
| `upstream/ProviderRegistry` | 按 id 查找供应商 | — |
| `upstream/UpstreamFailure`、`FailureKind` | 失败分类、转成对调用方的错误 | 决定“透传”还是“转移” |
| `resilience/ProviderCircuitBreakers` | 每个供应商一个熔断器 | 手动记录成功 / 失败 |
| `usage/UsageRecorder` | 内存队列 + 定时批量写入 | 请求线程只做入队，永不阻塞 |
| `usage/UsageStore`、`JdbcUsageStore`、`InMemoryUsageStore` | 用量存储 | 有 MySQL 用 JDBC，否则用内存 |
| `usage/UsageExtractor`、`TokenEstimator` | 解析供应商 `usage`；缺失时按字符估算 | 估算值单独标记 |
| `usage/UsageAggregate` | 聚合结果行 | 序列化为 snake_case |
| `error/GatewayException`、`ErrorBody`、`GlobalExceptionHandler` | OpenAI 风格错误 | 直接写 JSON，绕过内容协商 |
| `error/RequestIds` | 请求 ID 生成与传递 | — |
| `config/GatewayProperties` | 全部 `gateway.*` 配置 | 每个字段有注释 |
| `config/GatewayInfrastructureConfig` | `HttpClient`、中继线程池、调度线程 | 线程为守护线程 |
| `config/MvcReturnValueConfig` | 注册自定义返回值处理器 | — |
| `resources/application.yml` | 生产配置 | 环境变量覆盖 |
| `resources/application-lite.yml` | 无 MySQL 的本地模式 | 排除数据源，用量存内存 |
| `resources/application-smoke.yml` | 验证用路由表 | 配合 `scripts/verify_gateway.py` |
| `resources/schema.sql` | `usage_record` 建表 | 启动时执行，可重复 |
| `resources/lua/token_bucket.lua` | 令牌桶脚本 | — |
| `test/.../GatewayIntegrationTest` | 12 个端到端用例 | 需要本机 Redis |
| `test/.../MockUpstream` | 测试用模拟上游 | JDK 自带 HttpServer |
| `test/...`（其余 4 个测试类） | 解析、估算、令牌桶、JDBC 落库 | 共 8 个用例 |
| `mock-provider/mock_provider.py` | 独立部署的模拟上游 | 仅标准库，带 `/stats` |
| `scripts/verify_gateway.py` | 19 项端到端验证 | 仅标准库 |
| `scripts/sdk_compat_check.py` | OpenAI SDK 兼容性检查 | 5 项 |
| `Dockerfile`、`docker-compose.yml`、`.env.example` | 容器化 | 多阶段构建 |

---

## 5. 关键流程

### 5.1 非流式

1. 过滤器校验 Key 并限流；解析请求体。
2. 中继线程按候选顺序调用供应商，等待完整响应（上限 `total-ms`）。
3. 2xx：原样返回响应体，响应头加 `X-Gateway-Provider`、`X-Request-Id`；记录用量。
4. 4xx（非 429）：**原样透传状态码和错误体，不切换候选**——这是请求本身的问题，换供应商也没用。
5. 连接失败 / 5xx / 429 / 超时：记入该供应商的熔断统计，切换下一候选。
6. 全部失败：返回结构化错误（见 6.3）。

### 5.2 流式

1. `ChatController` 立即返回 `SseEmitter`，Tomcat 线程结束；中继线程开始工作。
2. 每个候选：打开到上游的流，等待响应头和**第一个数据块**，上限 `first-token-ms`。
3. 收到第一个数据块即“提交”：之后不再切换供应商（已经向调用方写出过数据，切换会造成内容重复）。
4. 逐行转发；距上次写出超过 `heartbeat-ms` 时发送一条 SSE 注释行保活。
5. 收到 `[DONE]` 后结束并记录用量。
6. 首字之后上游中断：状态码已是 200，只能向调用方发送一条错误事件，然后结束。
7. 调用方断开：下一次写失败或容器回调时感知，立即取消上游请求并关闭连接，记录为 `cancelled`。

### 5.3 故障转移与熔断

- 可转移的失败：连接失败、IO 错误、首字超时、5xx、429。
- 429 不对同一供应商重试：对方已经限流，立即重试只会继续被拒；切换候选，并把对方的 `Retry-After` 用于最终响应。
- 熔断器按**供应商**计数。候选被熔断器拒绝时直接跳过，不产生网络请求。
- 转移只发生在首字之前。

### 5.4 用量统计

- 请求线程只调用 `UsageRecorder.record()`，即一次非阻塞入队。
- 单线程每 `flush-interval-ms` 或每 `batch-size` 条批量写入。
- 一条请求恰好一行记录，包含成功、失败、取消三种状态。
- 非流式读取响应体的 `usage`；流式由网关补 `stream_options.include_usage` 获取最后一帧；都拿不到时按字符估算并标记 `estimated`。

---

## 6. 接口与数据结构

### 6.1 对外接口

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| POST | `/v1/chat/completions` | `Authorization: Bearer <Key>` | 主接口，OpenAI 兼容 |
| GET | `/v1/models` | 同上 | 路由表中的虚拟模型名 |
| GET | `/actuator/health` | 无 | 健康检查 |
| GET | `/usage` | `X-Admin-Token` | 用量聚合，见 6.2 |
| POST | `/admin/api-keys` | `X-Admin-Token` | 签发 Key，请求体 `{"name":"...","qps":10}`，明文只在本次响应返回 |
| GET | `/admin/api-keys` | `X-Admin-Token` | 列出 Key 的名称、QPS、创建时间，不含明文和摘要 |

### 6.2 `/usage`

- 查询参数：`from`、`to`（`YYYY-MM-DD`，包含两端，默认最近 7 天）；可选过滤 `apiKey`、`model`、`provider`。
- 分组粒度：天 × 调用方 × 虚拟模型 × 供应商。
- 响应：

```json
{
  "from": "2026-12-08", "to": "2026-12-14",
  "items": [
    {"day": "2026-12-14", "api_key_name": "wide", "virtual_model": "ok", "provider": "mock",
     "requests": 100, "success_requests": 100,
     "prompt_tokens": 500, "completion_tokens": 300, "total_tokens": 800,
     "avg_first_token_ms": 12.5}
  ]
}
```

### 6.3 错误响应

响应体统一为 OpenAI 的 `error` 结构：

```json
{"error": {"message": "No upstream provider could serve the request: ...", "type": "api_error",
           "code": "upstream_unavailable", "param": null, "request_id": "c2ae2060..."}}
```

| HTTP | `type` | `code` | 触发条件 |
|---|---|---|---|
| 400 | invalid_request_error | `invalid_request` | 请求体不是 JSON、缺 `model`、`messages` 为空、`stream` 不是布尔值 |
| 401 | authentication_error | `invalid_api_key` | 未带 Key，或 Key 不是网关签发的 |
| 403 | permission_error | `invalid_admin_token` | 管理接口口令缺失或错误 |
| 404 | invalid_request_error | `model_not_found` | 虚拟模型名没有路由 |
| 400 等 | invalid_request_error | `upstream_rejected` | 上游返回 4xx（非 429），状态码和 message 原样透传 |
| 429 | rate_limit_error | `rate_limit_exceeded` | 调用方超过自己的 QPS，带 `Retry-After: 1` |
| 429 | rate_limit_error | `upstream_rate_limited` | 所有候选都返回限流，带上游的 `Retry-After` |
| 502 | api_error | `upstream_unavailable` | 所有候选都失败（连接失败、5xx、被熔断拒绝） |
| 504 | api_error | `upstream_timeout` | 最后一个候选因超时失败且无其他候选 |
| 503 | api_error | `gateway_busy` | 中继线程池已满，或 Redis 不可用导致无法鉴权；带 `Retry-After: 1` |
| 504 | api_error | `request_timeout` | 流式连接超过 `emitter-ms` 总时长 |

说明：超时类失败返回 504，不可用类失败返回 502；流式请求在首字之前失败时，同样返回这些 HTTP 状态码和 JSON 错误体。

### 6.4 请求体处理

网关只读取 `model`、`messages`、`stream`、`stream_options` 四个字段，用于路由、校验和计量。`temperature`、`max_tokens`、`tools` 等其他字段**原样转发**给供应商，不需要逐个适配。

### 6.5 内部接口

```java
// 所有 OpenAI 兼容厂商共用一个类。地址和 Key 来自供应商配置，上游模型名由改写后的请求体携带
public class OpenAiCompatProvider {
    public HttpRequest buildRequest(byte[] body, boolean stream);                     // 构造到上游的请求
    public HttpResponse<byte[]> call(byte[] body);                                    // 非流式
    public CompletableFuture<HttpResponse<Stream<String>>> openStream(byte[] body);   // 流式
}

record ModelRouter.Candidate(String providerId, String upstreamModel) {}   // 路由表中的一个候选
record Usage(int promptTokens, int completionTokens, int totalTokens, Source source) {}  // Source: PROVIDER / ESTIMATED / NONE
```

### 6.6 Redis 数据

| 键 | 类型 | 字段 | 说明 |
|---|---|---|---|
| `aigw:apikey:{SHA-256(明文 Key)}` | Hash | `name`、`qps`、`enabled`、`created_at` | 不存明文；用摘要做键，每次请求一次读取即可完成查找 |
| `aigw:ratelimit:{Key 名称}` | Hash | `tokens`、`ts_us` | 令牌桶状态；过期时间为补满所需时间的 2 倍（至少 5 秒） |

### 6.7 MySQL `usage_record`

| 字段 | 说明 |
|---|---|
| `id` | 自增主键 |
| `request_id` | 请求 ID，与响应头 `X-Request-Id` 一致 |
| `api_key_name` | 调用方名称 |
| `virtual_model` / `provider` / `upstream_model` | 请求的虚拟模型、实际使用的供应商及其模型名 |
| `stream` | 是否流式 |
| `status` | `success` / `failed` / `cancelled` |
| `http_status` | 返回给调用方的状态码 |
| `prompt_tokens` / `completion_tokens` / `total_tokens` | 用量 |
| `usage_source` | `provider`（供应商返回）/ `estimated`（估算）/ `none` |
| `first_token_ms` | 首字延迟，仅流式成功时非空 |
| `duration_ms` | 总耗时 |
| `error_code` | 失败原因 |
| `created_at` | 时间（毫秒精度） |

索引：`(api_key_name, created_at)` 支撑按调用方查询，`(created_at)` 支撑按时间范围聚合。

### 6.8 主要配置项（`gateway.*`）

| 配置 | 默认值 | 说明 |
|---|---|---|
| `admin-token` | 环境变量 `GATEWAY_ADMIN_TOKEN` | 管理接口口令 |
| `api-keys[]` | `customer-service`、`demo`，各 10 QPS | 预置调用方 Key |
| `providers[]` | `deepseek`、`dashscope`、`mock` | 供应商地址与 Key |
| `routes[]` | `general`、`qwen-plus`、`mock-chat` | 虚拟模型 → 候选列表 |
| `timeouts.connect-ms` | 3000 | TCP 连接上限 |
| `timeouts.first-token-ms` | 30000 | 首字上限，超过则切换候选 |
| `timeouts.idle-ms` | 60000 | 流式两个数据块之间的最大间隔 |
| `timeouts.total-ms` | 60000 | 非流式等待完整响应的上限 |
| `timeouts.emitter-ms` | 600000 | 流式连接总时长上限 |
| `heartbeat-ms` | 15000 | 心跳间隔 |
| `circuit-breaker.*` | 窗口 10、最小调用 5、失败率 50%、打开 10000ms、半开放行 3 | 按供应商计数 |
| `usage.persist` | `true` | `false` 时用量只存内存 |
| `usage.force-stream-usage` | `true` | 是否为流式请求补 `include_usage` |
| `usage.flush-interval-ms` / `batch-size` / `queue-size` | 500 / 200 / 10000 | 批量写入参数；队列满时丢弃并计数，不阻塞请求 |
| `pools.relay-threads` | 200 | 中继线程数，即并发上限 |

---

## 7. 设计决策：初稿 21 个待确认问题

### A. 接口与协议

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 1 | 是否需要 `GET /v1/models` | 需要，已实现 | 成本很低；SDK 的 `client.models.list()` 可直接使用，调用方据此选择模型 |
| 2 | 是否支持 `temperature`、`max_tokens` 等字段 | 支持，采用“透传”而非逐个适配 | 网关只解析 4 个字段，其余原样转发；新增字段不需要改网关。已用 SDK 带 `temperature`、`max_completion_tokens` 实测 |
| 3 | 错误码与响应体 | 沿用 OpenAI 的 `error` 结构，网关自定义 `code` | 调用方不必为网关单独写错误解析；完整列表见 6.3 |
| 4 | 请求 ID 格式，是否透传给供应商 | 32 位十六进制，由网关生成，放在响应头 `X-Request-Id` 和错误体中；**不**传给供应商，也不接受调用方指定 | 它是网关与调用方之间的排障凭证；供应商有自己的请求 ID。只信网关自己生成的值，避免伪造 |
| （1.2） | 是否对 LangChain `ChatOpenAI` 完全透明 | 是 | 项目一通过 LangChain 的 openai provider 调用，底层是 `openai` SDK；已用该 SDK 实测 |

### B. 鉴权与限流

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 5 | Key 如何签发 | 两种都支持：配置文件预置 + 管理接口 `POST /admin/api-keys`。签发权限归持有 `X-Admin-Token` 的管理员 | 预置满足开发调试；管理接口满足运行期新增调用方。本期不做审批流程 |
| 6 | Key 放在哪个请求头 | `Authorization: Bearer <Key>` | 与 OpenAI SDK 默认行为一致，调用方零改动 |
| 7 | 是否实现日配额 | 本期不做 | 与初稿裁剪顺序一致；明细表已记录每次请求，后续可在其之上实现 |
| 8 | 限流是否需要集群维度 | 限流是集群的；熔断是单实例的 | 令牌桶状态在 Redis，多个网关实例共享同一个桶。熔断保护的是“本实例到供应商”的连接，各实例独立判断即可，无需同步 |
| （2.2） | 日配额是否纳入本期 | 否 | 同 7 |

### C. 供应商与容错

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 9 | 虚拟模型命名规则 | 不带供应商名的“能力名”：`general`、`qwen-plus`、`mock-chat`；小写字母、数字、连字符 | 调用方按需要的能力选模型，不关心由谁提供。`qwen-plus` 与项目一的 `LLM_MODEL` 同名，接入时不必改模型名 |
| 10 | 候选顺序与选择策略 | 配置中的书写顺序即优先级，按序尝试；不做权重或随机 | 行为可预测，故障转移语义清晰，便于讲解 |
| 11 | 熔断、超时、重试的取值 | 熔断：最近 10 次调用、至少 5 次调用后、失败率 ≥ 50% 打开，10 秒后半开，半开放行 3 次。超时：连接 3s、首字 30s、空闲 60s、非流式总计 60s、流式连接 600s。重试：不对同一供应商重试 | 与初稿示例的差异：按“调用次数窗口”而非“10 秒时间窗口”统计。低流量时时间窗口内的样本太少，判断不稳定；次数窗口对突发故障反应更直接。不做同供应商重试：429 时对方已在限流，5xx 时立即重试大概率再次失败，都会放大故障期间的流量；切换候选就是最有效的重试 |
| 12 | 流式 `usage` 缺失时的降级 | 接受按字符估算：一个汉字约 1 Token，其他字符约 4 个 1 Token；记录标记为 `estimated` | 网关会主动为流式请求补 `stream_options.include_usage`，主流厂商都会返回；估算只作兜底，并与真实值区分 |
| （4） | 是否为每家供应商写一个适配器 | 否，一个 `OpenAiCompatProvider` 适配所有厂商 | 两家都是 OpenAI 兼容协议，差异只有地址、Key 和模型名，全部来自配置 |
| （3.2） | MySQL 访问方式 | Spring `JdbcTemplate` | 见 13 |

### D. 数据与存储

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 13 | JDBC 还是 MyBatis-Plus | `JdbcTemplate` | 只有一张表、两种 SQL（批量插入、按天聚合）；引入 ORM 没有收益，SQL 写在明处更便于讲解 |
| 14 | 表结构、索引、保留时长、汇总表 | 明细表 `usage_record`（见 6.7）；两个索引；不建汇总表；本期不做自动清理 | 当前数据量下直接按天分组足够快；保留与归档可在上线前按需增加 |
| 15 | `/usage` 的参数、粒度、格式 | 见 6.2 | 字段名与表一致（snake_case），报表可直接与日志、账单对照 |
| 16 | Redis 中 Key 元数据的字段 | Hash：`name`、`qps`、`enabled`、`created_at` | 限流直接按 `name` 建桶；`enabled` 预留停用能力 |

### E. 流式实现

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 17 | `SseEmitter` 超时与心跳 | 连接总时长 600 秒；心跳 15 秒；另有空闲超时 60 秒 | 长回答可能持续数分钟；心跳防止中间代理因空闲断开连接；空闲超时避免“连接在、数据不来”的请求长期占用线程 |
| 18 | 两个线程池的大小 | 中继线程池 200，池满即拒绝；用量落库单线程定时批量 | 每个进行中的请求占用一个中继线程，上限即并发上限。拒绝优于排队：排队会让请求在拿到首字前就超时。落库是顺序写，单线程足够 |

### F. 工程与验收

| # | 问题 | 决策 | 理由 |
|---|---|---|---|
| 19 | mock 供应商的实现 | Python 标准库 `http.server`，单文件，无依赖；请求体的 `model` 字段决定行为 | 不选 FastAPI（要装依赖）、WireMock（要额外进程和配置文件）。另有一个 Java 版用于集成测试 |
| 20 | 项目一如何接入 | 只改 `.env` 三项：`LLM_BASE_URL=http://127.0.0.1:8090/v1`、`LLM_API_KEY=<网关签发的 Key>`、`LLM_MODEL=qwen-plus`；不改代码 | 项目一从 `.env` 读取这三项；网关已配置同名虚拟模型 |
| 21 | 演示视频的内容范围 | 本期未录制。建议 3 分钟：背景 30 秒 → 架构与请求路径 40 秒 → 现场演示 80 秒（切换模型、供应商故障转移、流式与断开取消、限流、用量报表）→ 验证结果 30 秒 | 重点展示“故障发生时网关做了什么” |

---

## 8. 实现过程中解决的问题

这些问题在初稿中没有预见到，是实际编码和验证时暴露出来的，也是面试中最容易被追问的地方。

### 8.1 同一个接口要返回两种异步结果

**现象**：`ChatController.chat()` 在流式时返回 `SseEmitter`，非流式时返回 `DeferredResult<ResponseEntity<byte[]>>`。最初把返回类型声明为 `Object`，结果流式请求结束后 Spring 尝试按请求路径渲染一个不存在的页面，报 `NoResourceFoundException`。

**原因**：Spring MVC 按**方法声明的返回类型**选择返回值处理器。声明为 `Object` 时，两个处理器都认为不支持，于是被“模型属性”处理器认领。

**解决**：新增 `PolymorphicAsyncResultHandler`，注册在处理器列表首位，只接管标注了 `@GatewayAsyncResult` 的方法，再按返回值的实际类型委托给 Spring 自己的 SseEmitter、DeferredResult、HttpEntity 处理器。处理逻辑全部复用 Spring 的实现，自己只负责“选对处理器”。

### 8.2 客户端断开不应记为网关故障

**现象**：调用方在流式输出中途断开后，日志出现一条 ERROR 级别的“未处理异常”和完整堆栈。

**原因**：写响应失败产生的 `IOException` 被 Spring 在异步分发时重新抛给异常处理器，落入“兜底 500”分支。此时对方早已断开，写错误体也没有意义。

**解决**：中继在感知到断开时主动结束 `SseEmitter`；异常处理器新增一类，专门处理“客户端已断开”的异常，只记一条 debug 日志。修复后整轮验证的网关日志中 ERROR 为 0。

### 8.3 一条请求被记录了三次

**现象**：端到端验证中，用量报表里“调用方断开”场景的记录数是实际请求数的 3 倍。

**原因**：断开后，“写失败”“onCompletion 回调”“容器错误回调”会先后触发停止逻辑，而停止逻辑没有把请求标记为终态，每次触发都记了一次账。

**解决**：调用方离开即视为终态，后续触发直接返回。同时把集成测试从“存在一条取消记录”加强为“该请求恰好记录一次”，防止回归。

### 8.4 熔断器按供应商计数，故障场景会互相干扰

**现象**：验证脚本前几个故障场景（首字超时、429、500）都指向同一个模拟供应商，累计 3 次失败后该供应商被熔断，后面的“流式中断”“断开取消”场景还没发出请求就被拒绝。

**解决**：验证用的路由表把同一个模拟地址注册成多个供应商 id，每个会产生失败的场景独占一个。这件事本身说明了熔断器的作用范围：**它保护的是到某个供应商的连接，与请求的内容无关**。

### 8.5 列表型配置在不同来源之间不会合并

`providers`、`routes`、`api-keys` 是列表。Spring Boot 绑定列表时，不同配置来源（例如主配置和验证配置档）之间是整体替换，而不是按下标合并。因此 `application-smoke.yml` 给出了一份完整的路由表，而不是只写差异项。

### 8.6 令牌桶的时间来源

令牌桶需要知道“距上次补充过了多久”。如果由各网关实例取自己的时钟，多台机器时钟不一致时会多放行。脚本改为取 Redis 服务端的 `TIME`，以 Redis 为唯一时间源；同时兼容 Redis 7 之前对“先读时间再写”的复制限制。

### 8.7 Redis 不可用时的取舍

- 鉴权需要查询 Key 的元数据，Redis 不可用时无法确认调用方身份，返回 503 `gateway_busy`。
- 鉴权已通过但限流检查失败时，选择放行。故障出在网关自己的依赖上，不应让所有已通过鉴权的请求都被拒绝。

---

## 9. 验证结果

以下均为 2026-12-14 在本机实际运行的结果：网关以 `lite,smoke` 配置档启动，上游为 Python 模拟上游，Redis 为本机临时实例。

### 9.1 自动化测试

`mvn test`：**20 个用例全部通过**，整轮日志无 ERROR。

| 测试类 | 用例数 | 覆盖内容 |
|---|---|---|
| `GatewayIntegrationTest` | 12 | 透传与模型名改写、首字超时转移、全部失败的结构化错误、流式逐块转发、4xx 透传不转移、断开取消上游且只记账一次、流式中断、按 Key 限流、鉴权、未知模型 404、熔断打开后快速失败、用量记录与聚合 |
| `ChatRequestParserTest` | 4 | 请求体校验 |
| `TokenBucketRateLimiterTest` | 2 | 令牌桶放行与限流（需 Redis） |
| `JdbcUsageStoreTest` | 1 | 批量写入与按天聚合（H2 的 MySQL 兼容模式） |
| `TokenEstimatorTest` | 1 | Token 估算规则 |

### 9.2 端到端验证

`python scripts/verify_gateway.py`：**19 项全部通过**，耗时 9.1 秒（冷启动）；在同一网关进程上立即重跑也全部通过。

| 检查项 | 实测结果 |
|---|---|
| 健康检查 | 200，`UP` |
| 鉴权 | 缺少 Key、错误 Key 均返回 401 `invalid_api_key` |
| 非流式透传与模型名改写 | 200，内容与 `usage` 与上游一致；上游只见到改写后的模型名 |
| 调用方 Key 不泄漏到上游 | 上游只见到供应商 Key `Bearer mock-key` |
| 流式逐块转发 | 7 个事件，首字 14ms，含 usage 帧，以 `[DONE]` 结束 |
| 首字超时后切换供应商 | 首选候选在 1500ms 被放弃，第二候选在约 1.77 秒完成 |
| 上游 4xx | 400 原样透传，未发起第二次请求 |
| 上游 429 / 500 | 均切换到第二候选并返回 200 |
| 全部供应商失败 | 非流式、流式均返回 502 `upstream_unavailable`，带请求 ID |
| 流式首字后中断 | 收到 2 个数据块和 1 条 `stream_interrupted` 错误事件后结束 |
| 调用方断开 | 上游在调用方离开后约 0.6 秒感知到连接被网关关闭 |
| 签发 Key | 新 Key 可立即调用；列表不含明文；无管理口令返回 403 |
| 用量聚合 | 记录数与到达中继的请求数完全相等（11 = 11） |
| 限流（5 QPS） | 30 并发：放行 5，限流 25，均带 `Retry-After: 1` |
| 限流验收示例（10 QPS） | 50 并发突发：放行 10（要求不超过 11），限流 40 |
| 100 次请求对账 | 记录 100、成功 100、Token 800，与上游返回一致；P50 = 11ms，P99 = 18ms（20 并发，非流式，模拟上游） |
| 熔断 | 前 3 次请求到达上游并在约 1.5 秒超时（504）；第 4 次 5ms 内被拒绝（502），未触达上游 |

`python scripts/sdk_compat_check.py`（官方 `openai` SDK 2.32.0）：**5 项全部通过**——模型列表、非流式调用（含额外字段透传与 `usage` 解析）、流式调用（含 `stream_options.include_usage`）、未知模型被解析为 404 `model_not_found`、错误 Key 被解析为 401 `invalid_api_key`。

### 9.3 对照初稿第 8 节验收标准

| 阶段 | 验收标准 | 状态 |
|---|---|---|
| P0 | 健康检查 200 | 已通过 |
| P0 | 经网关拿到 DeepSeek 的真实回答 | 待执行：需要你的 `DEEPSEEK_API_KEY` |
| P1 | 改 `model` 即切换供应商 | 已通过 |
| P1 | 供应商不可用时在超时前返回结构化错误 | 已通过（约 20ms 返回 502） |
| P2 | 流式逐块输出 | 已通过 |
| P2 | 断开后 1 秒内取消上游 | 已通过（约 0.6 秒） |
| P3 | 首选供应商不可用时请求仍成功 | 已通过 |
| P3 | 连续失败触发熔断，之后快速失败 | 已通过 |
| P3 | 打开 10 秒后半开 | 按配置实现；半开状态下的转移未单独断言 |
| P4 | 限 10 QPS，50 并发不超过 11 个 200 | 已通过（10 个） |
| P4 | JMeter 50 线程零超发 | 待执行 |
| P5 | 100 次请求后 Token 总数一致 | 已通过（800） |
| P5 | 开启落库后 P99 增幅小于 5ms | 待执行：需要 MySQL 环境 |
| P6 | 项目一 `verify_e2e.py --full` 经网关通过 | 待执行：需要在项目一的环境中运行 |
| P6 | README 压测对比表 | 表已给出；JMeter 数字待填 |
| P7 | `docker compose up` 可用 | 待执行：文件已通过 `docker compose config` 校验，但本机 Docker 未启动，未实际运行 |
| P7 | 演示视频 | 未录制 |

---

## 10. 需要你本人完成的事项

1. **真实供应商联调**：在 `.env` 中填入 `DEEPSEEK_API_KEY` 或 `DASHSCOPE_API_KEY`，用 `general` 或 `qwen-plus` 模型发一条请求。
2. **容器化运行**：启动 Docker Desktop 后执行 `docker compose --profile smoke up -d`，再运行验证脚本（指定 `--base-url http://127.0.0.1:8092`）。
3. **落库延迟对比**：在带 MySQL 的环境中，分别以 `USAGE_PERSIST=false` 和 `true` 运行验证脚本，记录“100 次请求”一项的 P99。
4. **JMeter 压测**：非流式 QPS 与 P99、流式首字延迟、限流开关前后的对比，把数字填入 README 的表格。
5. **项目一联调**：按决策 20 修改项目一的 `.env`，运行 `python verify_e2e.py --full`。
6. **演示视频**：按决策 21 的范围录制。
7. **简历数字**：以上各项完成后，把 README 中的【待填】替换为你自己测得的数字。
