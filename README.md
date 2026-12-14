# AI 网关（ai-gateway）

一个 **OpenAI 兼容的大模型统一入口**，Java 21 + Spring Boot 3 实现。调用方（例如另一个项目的客服中枢）只要把 `base_url` 指向网关，就能获得统一的鉴权、限流、多供应商路由与故障转移、用量统计，业务代码不需要改动。

网关不理解 AI，只收发 HTTP：把请求转发给 DeepSeek、通义千问等 OpenAI 兼容的供应商，把响应原样返回。

这是一个个人学习 / 简历项目，不是生产级组件：没有多租户、审计、告警与容量治理，接入线上流量前需要自行加固。

设计与决策的完整说明见 [`docs/AI网关开发文档-v1.0.md`](docs/AI网关开发文档-v1.0.md)。

想跟着代码读一遍（项目定位 → 目录地图 → 核心流程 → 逐行解释 → 面试题），打开 [`docs/AI网关-互动学习文档.html`](docs/AI网关-互动学习文档.html)（单文件离线网页，悬停代码行看解释）；同一份内容的可保存版本在 [`docs/AI网关-学习文档.md`](docs/AI网关-学习文档.md)。

## 它做了什么

```
调用方 ──POST /v1/chat/completions (Bearer <网关签发的 Key>)──▶
  ① 鉴权：SHA-256(明文 Key) 在 Redis 中查找调用方          → 不认识：401
  ② 限流：Redis + Lua 令牌桶，按调用方的 QPS                 → 超限：429 + Retry-After
  ③ 路由：请求里的虚拟模型名 → 有序的供应商候选列表           → 没有路由：404
  ④ 转发：带供应商自己的 Key 调用上游；流式逐块推送给调用方
  ⑤ 容错：连接失败 / 5xx / 429 / 首字超时 → 切换下一个候选；
          某供应商连续失败 → 熔断，一段时间内直接跳过
  ⑥ 计量：解析 usage（Token 数），异步批量写入 MySQL，可按天聚合查询
```

| 能力 | 说明 |
|---|---|
| OpenAI 兼容 | `POST /v1/chat/completions`（流式与非流式）、`POST /v1/embeddings`、`GET /v1/models`；官方 `openai` SDK 只改 `base_url` 和 `api_key` 即可调用 |
| 多供应商路由 | 虚拟模型名映射到有序候选列表，例如 `general → deepseek-chat, qwen-plus` |
| 流式透传 | `SseEmitter` + JDK `HttpClient`，边收边推；心跳保活；调用方断开后立即取消上游请求；响应头 `X-Gateway-Provider` 标明实际接手的供应商 |
| 故障转移 | 只在收到第一个数据块之前切换供应商；上游的 4xx 原样返回，不切换；上游以「200 + 首帧 error 对象」表示失败时同样切换，不会把错误帧泄露给调用方 |
| 熔断 | Resilience4j，按供应商计数；打开后请求不再触达该供应商；管理接口可查看、重置、强制打开 |
| 限流 | 令牌桶状态保存在 Redis，多个网关实例共享同一个桶 |
| 鉴权 | 网关签发 Key，Redis 中只存 SHA-256 摘要，MySQL 持久化登记（Redis 重启后自动恢复）；支持改限额、停用 / 启用、吊销；管理接口需要单独的口令 |
| 用量统计 | 一条请求一行记录，记录接口类型、Token 数、首字延迟、成功 / 失败 / 取消；`GET /usage` 支持按天、调用方、模型、供应商、接口任意组合分组，输出 P95 首字延迟 |
| 监控 | `/actuator/prometheus` 暴露请求数（按接口 / 供应商 / 模型 / 结果）、首字延迟直方图、用量丢弃计数 |

## 快速开始

### 环境

| 需要 | 用途 |
|---|---|
| JDK 21 及以上、Maven 3.9 及以上 | 构建与运行 |
| Redis | 鉴权与限流。本机没有的话可以用 `docker compose up -d redis`（映射到本机 16379 端口） |
| Python 3.8 及以上 | 模拟上游和验证脚本，只用标准库 |
| MySQL 8（可选） | 保存用量。不提供时使用 `lite` 配置档，用量只存内存 |
| Docker（可选） | 一键启动完整环境 |

两个常见前置：`java -version` 显示的不是 21 时，先把 `JAVA_HOME` 指向 JDK 21（Windows 示例：`set JAVA_HOME=C:\Users\<你>\.jdks\openjdk-23.0.1`，并用同一个 JDK 的 `bin` 里的 `java` 启动）；`python` 命令不可用时换成 `py`。

### 本地运行与验证（不需要 MySQL）

```bash
# 1. 构建并运行测试（测试默认连接 127.0.0.1:16379 的 Redis；本机 Redis 在 6379 且有密码时：
#    mvn package -Dredis.test.port=6379 -Dredis.test.password=<密码>）
#    另有 -Ddb.test.password=<MySQL 密码> 时，JdbcUsageStoreTest 会改用真实 MySQL（库 ai_gateway_test），否则跳过
mvn package

# 2. 启动模拟上游（默认监听 127.0.0.1:8091）
python mock-provider/mock_provider.py

# 3. 启动网关（另开一个终端）。Redis 不在 6379 端口时追加 --spring.data.redis.port=<端口>
java -jar target/ai-gateway-0.1.0.jar --spring.profiles.active=lite,smoke

# 4. 端到端验证：24 项检查，任何一项失败都会以非零状态退出
python scripts/verify_gateway.py

# 5. （可选）用官方 openai SDK 验证兼容性，需要先 pip install openai
python scripts/sdk_compat_check.py
```

三步都是前台进程，用完在各终端按 `Ctrl+C` 结束即可；网关退出时会把队列里剩余的用量记录刷一次。

### 本机已有 MySQL 和 Redis（不使用 Docker）

```bash
# 先建库（表由网关启动时自动创建）
mysql -uroot -p -e "CREATE DATABASE IF NOT EXISTS ai_gateway DEFAULT CHARSET utf8mb4"

# 密码一律走环境变量，不写进配置文件
export DB_PASSWORD=<MySQL 密码> REDIS_PASSWORD=<Redis 密码> DASHSCOPE_API_KEY=<供应商 Key>
java -jar target/ai-gateway-0.1.0.jar                      # 默认配置档：真实供应商 + MySQL 落库
java -jar target/ai-gateway-0.1.0.jar --spring.profiles.active=smoke   # 验证用路由，同样落库
```

试着发一条请求：

```bash
curl http://127.0.0.1:8090/v1/chat/completions \
  -H "Authorization: Bearer sk-test-0002" -H "Content-Type: application/json" \
  -d '{"model":"ok","messages":[{"role":"user","content":"你好"}]}'

# 流式：加 -N 关闭 curl 缓冲，可以看到数据逐块到达
curl -N http://127.0.0.1:8090/v1/chat/completions \
  -H "Authorization: Bearer sk-test-0002" -H "Content-Type: application/json" \
  -d '{"model":"ok","stream":true,"messages":[{"role":"user","content":"讲个笑话"}]}'
```

`smoke` 配置档内置了一组用来验证的路由（`ok`、`failover`、`ft-timeout`、`err429-first`、`all-down`、`slowchunks`、`midfail`、`cb-slow`、`embed-ok`、`errframe-first` 等），请求体的 `model` 字段写哪个，就会走到对应的场景。

### 完整环境（Docker Compose）

```bash
cp .env.example .env            # 按需修改口令和 Key
docker compose --profile smoke up -d
# 8090：生产配置的网关（用量写入 MySQL）
# 8092：使用 smoke 配置档的验证实例
# 8091：模拟上游

python scripts/verify_gateway.py --base-url http://127.0.0.1:8092 --mock-url http://127.0.0.1:8091/v1
```

国内网络构建镜像时可以指定 Maven 镜像：`docker compose build --build-arg MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public`。

### 接入真实供应商

在环境变量或 `.env` 中设置 `DEEPSEEK_API_KEY`、`DASHSCOPE_API_KEY`，用默认配置启动（不带 `smoke`），然后请求 `general` 或 `qwen-plus` 模型。供应商的 Key 只保存在网关一侧，调用方使用的是网关签发的 Key。

2026-12-14 已用通义千问（DashScope 兼容模式）完成一次联调：非流式与流式各一次，均由 `dashscope` 接手，用量落库 2 条，记录的 Token 数（33 / 5）与供应商返回的 usage 一致，流式首字延迟 P95 = 305ms。

### 让另一个项目接入

以「电商 AI 三方联调」的客服中枢为例，它通过 `.env` 中的三项配置访问大模型，改成下面这样即可，不需要改代码：

```ini
LLM_MODEL=qwen-plus
LLM_BASE_URL=http://127.0.0.1:8090/v1
LLM_API_KEY=<网关签发的 Key>
```

网关的路由表里已经有名为 `qwen-plus` 的虚拟模型，所以模型名不用改。

## 接口

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| POST | `/v1/chat/completions` | `Authorization: Bearer <Key>` | 与 OpenAI 相同的请求和响应格式；`stream=true` 时返回 SSE |
| GET | `/v1/models` | 同上 | 可用的虚拟模型名 |
| GET | `/usage?from=2026-12-01&to=2026-12-14&apiKey=demo&model=general&provider=deepseek&status=failed&groupBy=day,model` | `X-Admin-Token` | 用量聚合。`apiKey` / `model` / `provider` / `status` 可选；`groupBy` 是 `day,key,model,provider,endpoint` 的子集，默认 `day,key,model,provider`。路径 `/admin/usage` 等价 |
| POST | `/admin/api-keys` | `X-Admin-Token` | 签发 Key：`{"name":"mobile-app","qps":20}`，明文只在这次响应中返回；名称重复返回 400 |
| GET | `/admin/api-keys` | `X-Admin-Token` | 列出全部 Key 的名称、QPS、是否启用、创建时间 |
| PATCH | `/admin/api-keys/{name}` | `X-Admin-Token` | 改限额或启停：`{"qps":20,"enabled":false}`，两个字段都可选；停用后该 Key 立即 401，可重新启用 |
| DELETE | `/admin/api-keys/{name}` | `X-Admin-Token` | 吊销，返回 204；之后该 Key 等于从未存在 |
| GET | `/admin/circuit-breakers` | `X-Admin-Token` | 每个供应商的熔断器状态、失败率、窗口内调用数、被拒绝数 |
| POST | `/admin/circuit-breakers/{provider}/reset` | `X-Admin-Token` | 关闭熔断器并清空统计 |
| POST | `/admin/circuit-breakers/{provider}/force-open` | `X-Admin-Token` | 强制打开，直到手动 reset；未知供应商返回 400 |
| GET | `/actuator/prometheus` | 无 | Prometheus 格式的指标：`gateway_requests_total`、`gateway_first_token_seconds`、`gateway_usage_dropped_total` |
| GET | `/actuator/health` | 无 | 健康检查 |

响应头 `X-Request-Id` 是本次请求的编号，出错时错误体里也带同一个值，便于在日志中定位。`X-Gateway-Provider` 说明这次请求实际由哪个供应商接手（流式与非流式都有）。

错误响应沿用 OpenAI 的结构，`code` 字段说明原因：

| HTTP | `code` | 含义 |
|---|---|---|
| 400 | `invalid_request` | 请求体不合法 |
| 401 | `invalid_api_key` | 缺少 Key，或 Key 不是网关签发的 |
| 404 | `model_not_found` | 虚拟模型名没有路由 |
| 429 | `rate_limit_exceeded` | 调用方超过自己的 QPS |
| 429 | `upstream_rate_limited` | 所有候选供应商都在限流 |
| 502 | `upstream_unavailable` | 所有候选供应商都不可用 |
| 504 | `upstream_timeout` | 上游响应超时 |
| 503 | `gateway_busy` | 网关繁忙，或 Redis 不可用 |

上游返回的其他 4xx 会原样透传，`code` 为 `upstream_rejected`。完整的错误码表见开发文档 6.3 节。

## 配置

全部配置以 `gateway.` 开头，定义在 `src/main/resources/application.yml`，每一项都有注释。最常改的几项：

```yaml
gateway:
  admin-token: ${GATEWAY_ADMIN_TOKEN:admin-change-me}   # 管理接口口令
  api-keys:                 # 预置的调用方
    - name: customer-service
      key: ${GATEWAY_KEY_CUSTOMER_SERVICE:sk-local-customer-service-0001}
      qps: 10
  providers:                # 供应商：OpenAI 兼容的根地址
    - id: deepseek
      base-url: https://api.deepseek.com/v1
      api-key: ${DEEPSEEK_API_KEY:}
  routes:                   # 虚拟模型 → 候选列表，书写顺序即优先级
    - virtual-model: general
      candidates:
        - provider: deepseek
          model: deepseek-chat
        - provider: dashscope
          model: qwen-plus
  timeouts:
    first-token-ms: 30000   # 等待第一个数据块的上限，超过则切换候选
```

`providers`、`routes`、`api-keys` 是列表。新增一个配置档时如果需要修改它们，必须写出完整列表，因为不同配置来源之间的列表是整体替换的。

三个配置档：默认（需要 MySQL 和 Redis）；`lite`（不需要 MySQL，用量存内存）；`smoke`（验证用的路由表，与 `lite` 或默认配置档组合使用）。

## 设计取舍

**为什么用 Spring MVC 而不是 WebFlux**
目标是用有限的 Java 经验在短时间内做出可讲解、可验证的实现。MVC 的线程模型直观：Tomcat 线程负责接入，中继线程负责转发，每个进行中的请求占用一个中继线程。线程池上限就是并发上限，池满时直接返回 503，而不是让请求排队到超时。

**流式请求的线程模型**
控制器立即返回 `SseEmitter`，Tomcat 线程随之释放。中继线程用 JDK `HttpClient` 逐行读取上游的 SSE，每读到一行就推送给调用方。

**三类超时各管一件事**

| 超时 | 默认值 | 管什么 |
|---|---|---|
| 连接 | 3 秒 | TCP 建连 |
| 首字 | 30 秒 | 发出请求到收到第一个数据块。超过后放弃当前供应商，切换下一个候选 |
| 空闲 | 60 秒 | 流式响应中两个数据块之间的间隔。超过后中断请求，避免连接还在、数据不来的请求长期占用线程 |

**故障转移只在首字之前**
一旦向调用方写出过数据，就不能再切换供应商，否则会出现内容重复。首字之后上游中断，只能向调用方发送一条错误事件。

**上游的 4xx 不切换供应商**
参数错误、上下文超长这类问题换个供应商也一样，所以原样返回。429 例外：它说明供应商在限流，换一家可能成功。

**不对同一个供应商重试**
429 时对方正在限流，5xx 时立即重试很可能再次失败，重试会放大故障期间的流量。切换到下一个候选是更有效的做法。

**熔断器按供应商计数，不做同供应商重试也不用时间窗口**
它保护的是“到某个供应商的连接”，与请求内容无关。统计方式是最近 10 次调用中、至少 5 次调用后失败率达到 50% 则打开，10 秒后半开。低流量时按时间窗口统计样本太少，判断不稳定。

**令牌桶的时间取自 Redis**
补充令牌的依据是“距上次访问过了多久”。各实例取自己的时钟，多台机器时钟不一致时会多放行；取 Redis 的 `TIME` 则只有一个时间源。读、补、判、扣在一段 Lua 脚本里完成，Redis 单线程执行，不存在“先读后写”的竞态。

**调用方的 Key 只存摘要**
Key 是 32 字节的随机串，无法用字典攻击，所以用 SHA-256 而不需要慢哈希。摘要直接作为 Redis 的键，每次请求一次读取即可完成查找。

**用量统计不碰主链路**
请求线程只把记录放进内存队列。单独的线程定时批量写入 MySQL，数据库变慢不会拖慢请求。代价是进程崩溃时会丢失尚未写入的那部分记录，对用量统计来说可以接受。

**一个适配器适配所有供应商**
DeepSeek 和通义千问都提供 OpenAI 兼容接口，差别只在地址、Key 和模型名。请求体中 `temperature`、`max_tokens` 等字段原样转发，网关只读取 `model`、`messages`、`stream`、`stream_options` 四个字段。

**自己写了一个返回值处理器**
同一个接口在流式时返回 `SseEmitter`，非流式时返回 `DeferredResult`。Spring MVC 按方法声明的返回类型选择处理器，声明为 `Object` 时两个处理器都不会接管。`PolymorphicAsyncResultHandler` 按返回值的实际类型，把处理委托给 Spring 自己的实现。

## 验证

### 自动化测试

```bash
mvn test     # 25 个用例（含真实 MySQL 时；没有 MySQL 时 JdbcUsageStoreTest 的 2 个用例跳过）
```

| 测试类 | 用例数 | 覆盖内容 |
|---|---|---|
| `GatewayIntegrationTest` | 16 | 真实 HTTP 请求经过网关到达模拟上游：透传、模型名改写、故障转移、首字超时、流式、首帧 error 切换、断开取消、限流、鉴权、熔断、熔断器管理接口、Key 生命周期、向量化、用量 |
| `ChatRequestParserTest` | 4 | 请求体校验 |
| `TokenBucketRateLimiterTest` | 2 | 令牌桶 |
| `JdbcUsageStoreTest` | 2 | 真实 MySQL 上的批量写入、schema 重复执行、按维度动态聚合、状态过滤、P95（H2 已移除） |
| `TokenEstimatorTest` | 1 | Token 估算 |

### 端到端验证

`scripts/verify_gateway.py` 对运行中的网关执行 24 项检查，每项对应开发文档中的一条验收标准。

下表是 2026-12-14 在本机的一次实测结果：网关使用 `smoke` 配置档 + 真实 MySQL 落库，上游是模拟上游。模拟上游每次固定返回 8 个 Token。这些数字只说明功能正确；真实供应商下的性能和 JMeter 压测数据需要另行测量。

| 检查项 | 结果 |
|---|---|
| 鉴权、模型列表、健康检查 | 通过 |
| 非流式透传与模型名改写；调用方 Key 不会发给上游 | 通过 |
| 流式逐块转发，含 usage 帧 | 通过，首字 14ms |
| 首字超时后切换供应商 | 通过，首字超时阈值 1500ms，第二候选在约 1.77 秒完成 |
| 上游 4xx 原样返回；429、500 切换候选 | 通过 |
| 上游 200 + 首帧 error 对象 | 通过，切换到第二候选，错误帧 0 条泄露给调用方 |
| 全部供应商失败 | 502，带请求 ID，约 50ms 返回 |
| 流式首字后中断；调用方断开后取消上游 | 通过，上游在调用方离开后约 0.65 秒感知 |
| 向量化 `POST /v1/embeddings` | 通过，无 Key 401、缺 `input` 400，用量记为 `embeddings` |
| 签发 Key 并调用；用量聚合 | 通过，记录数与请求数相等（含向量化请求） |
| Key 改限额 / 停用 / 启用 / 吊销 | 通过：停用后 401，启用后 200，吊销后 401，重名签发 400 |
| Key 持久化 | 通过：清空 Redis 中的 Key 后调用 401，重启网关后从 MySQL 恢复 6 个 Key，调用 200 |
| 熔断器管理接口 | 通过：查看 OPEN → reset 为 CLOSED → force-open 为 FORCED_OPEN |
| 限流：5 QPS 的 Key，30 并发 | 放行 5，限流 25 |
| 限流：10 QPS 的 Key，50 并发突发 | 放行 10（要求不超过 11） |
| 100 次非流式请求，20 并发 | 全部成功；Token 合计 800，与上游一致；P50 = 20ms，P99 = 36ms |
| 熔断 | 连续 3 次失败后打开；第 4 次请求 5ms 内被拒绝，没有到达上游 |
| Prometheus 指标 | 通过，三类指标齐全，chat / embeddings 两个接口各有序列 |

另外用官方 `openai` SDK（2.32.0）做了兼容性检查，5 项全部通过：模型列表、非流式调用、流式调用，以及 SDK 能把网关的 404 和 401 正确解析为带状态码的异常。

### 压测对比表

以下四行需要你在自己的环境中测量后填写。测量方法：用 JMeter 或其他压测工具以模拟上游为目标，分别关闭和打开限流、关闭和打开落库。

| 场景 | QPS | P50 | P99 | 首字延迟 P50 | 首字延迟 P99 |
|---|---|---|---|---|---|
| 非流式，限流关闭，落库关闭 | 【待填】 | 【待填】 | 【待填】 | — | — |
| 非流式，限流关闭，落库开启 | 【待填】 | 【待填】 | 【待填】 | — | — |
| 非流式，限流 10 QPS | 【待填】 | 【待填】 | 【待填】 | — | — |
| 流式 | 【待填】 | 【待填】 | 【待填】 | 【待填】 | 【待填】 |

## 目录结构

```
ai-gateway/
├── src/main/java/cn/ksj/gateway/
│   ├── api/          接口：chat、models、usage、管理；返回值处理器
│   ├── auth/         鉴权过滤器、Key 存储、管理口令
│   ├── ratelimit/    Redis + Lua 令牌桶
│   ├── routing/      虚拟模型 → 候选列表
│   ├── upstream/     供应商 HTTP 调用、失败分类
│   ├── resilience/   熔断器
│   ├── chat/         请求解析与改写、非流式中继、流式中继、带供应商头的 SseEmitter
│   ├── embeddings/   向量化请求与中继
│   ├── usage/        用量提取、记录、批量落库、多维聚合、Prometheus 指标
│   ├── error/        统一错误与异常处理
│   └── config/       配置项、HttpClient、线程池
├── src/main/resources/
│   ├── application.yml          默认配置
│   ├── application-lite.yml     不需要 MySQL
│   ├── application-smoke.yml    验证用路由表
│   ├── schema.sql               api_key、usage_record 建表语句
│   └── lua/token_bucket.lua     令牌桶脚本
├── src/test/java/               25 个测试用例
├── mock-provider/mock_provider.py   模拟上游（chat / embeddings / 各类故障）
├── scripts/verify_gateway.py        端到端验证（24 项）
├── scripts/sdk_compat_check.py      OpenAI SDK 兼容性检查
├── Dockerfile、docker-compose.yml、.env.example、.gitignore
└── docs/
    ├── AI网关开发文档-v1.0.md       设计决策、接口、验证结果
    ├── AI网关-互动学习文档.html     互动式源码学习文档（单文件，悬停逐行解释）
    └── AI网关-学习文档.md           同一份内容的可保存 markdown 版
```

`docs/.build/` 是生成上面两份学习文档的模板与脚本，属于本地工具，不纳入版本库。

## 简历条目

以下表述中的数字均来自 2026-12-14 本机实测（见「验证」一节），换机器复现后请以自己的结果为准。

- 实现 OpenAI 兼容的轻量 AI 网关（Java 21、Spring Boot 3），统一对接 DeepSeek、通义千问 2 家供应商，提供鉴权、限流、路由与故障转移、用量统计、Prometheus 指标；调用方只修改 `base_url` 即可接入，支持 `chat/completions` 与 `embeddings` 两类接口。
- 基于 `SseEmitter` 与 JDK `HttpClient` 实现流式透传，通过首字超时检测、心跳保活和断开取消，把供应商异常时的切换时间控制在 2 秒内（首字超时阈值 1.5 秒，第二候选约 1.8 秒完成）；调用方断开后 0.7 秒内停止上游请求。识别「200 + 首帧 error」的上游失败并在提交前切换供应商，不向调用方泄露错误帧。
- 使用 Redis + Lua 实现按调用方的令牌桶限流，以 Redis 服务端时间为唯一时间源保证多实例一致；限流 10 QPS 时，50 并发突发仅放行 10 个请求。
- 引入按供应商计数的熔断器（Resilience4j），供应商连续失败后自动打开，请求在 5 毫秒内快速失败，并提供查看 / 重置 / 强制打开的管理接口。
- 调用方 Key 只存 SHA-256 摘要，Redis 为读路径、MySQL 为持久化，Redis 丢失数据后重启自动恢复；支持改限额、停用 / 启用、吊销。
- 用量数据通过内存队列异步批量写入 MySQL，支持按天 / 调用方 / 模型 / 供应商 / 接口任意组合聚合并计算 P95 首字延迟；编写 25 个自动化测试和 24 项端到端验证，全部通过。

## 待办

- [x] 用真实供应商的 Key 完成一次联调（通义千问，2026-12-14）
- [x] 真实 MySQL / Redis 环境下的测试与端到端验证（25 + 24 项全绿，Key 持久化与恢复已验证）
- [ ] 启动 Docker 后执行 `docker compose --profile smoke up`，确认完整环境可用（当前只做了配置文件校验）
- [ ] 在带 MySQL 的环境中测量开启落库前后的 P99
- [ ] JMeter 压测并填写“压测对比表”
- [ ] 让「电商 AI 三方联调」项目经网关运行 `verify_e2e.py --full`
- [ ] 录制演示视频
