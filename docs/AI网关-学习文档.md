# 一条 HTTP 请求，读进一套流式代理 ai-gateway 源码拆解

这个项目是一个 OpenAI 兼容的「大模型统一入口」：调用方只改 `base_url`，就获得鉴权、限流、多供应商路由、故障转移和用量统计。本文档从"它在做什么"讲到每一行关键代码、每个取舍背后的理由，最后给出紧扣这份代码的面试题。

`☕ Java 21 / Spring Boot 3.5` · `🧩 **45** 个主代码类 · 约 **3750** 行` · `✅ **25** 个自动化测试` · `🔎 **24** 项端到端检查` · `⏱ 精读约 60 分钟`

**阅读路线**
- **15 MIN**（只想知道它干嘛）：读第 1、2 章 + 词汇表，建立"请求怎么走过网关"的整体图。
- **40 MIN**（准备面试）：第 3、4、6、7 章 + 第 12 章面试题，配合第 10 章的框架坑。
- **90 MIN**（从头到尾读代码）：按顺序读完，每个代码块都悬停看逐行解释，再跑一遍验证脚本。

## 01 它在做什么：把"直连厂商"换成"打总机"

*本章目标：不写代码也能说清这个网关的存在理由，以及它替调用方做了哪五件事。*

> 💡 **类比：公司前台总机**
>
> 原来的客服系统自己有每个客户的号码（每家厂商的地址和 Key），谁要打给谁、打不通怎么办、这个月打了多少分钟，都得各业务自己管。换成总机以后，员工只记一个分机号（虚拟模型名），*总机负责认识你是谁、你一分钟能打几通、这通电话转给谁、对方占线就换一个、月底出账*。网关就是这层总机。

更准确地说：调用方发送的是 **OpenAI 格式**的请求，网关把它转发给某家同样兼容 OpenAI 协议的供应商，再把响应原样送回来。网关**不生成内容**、不解析 Prompt 语义，它只做 HTTP 层面的分派与治理。这也是为什么调用方"零改动"：只要把 SDK 的 `base_url` 指过来、把 Key 换成网关签发的，业务代码一行都不用动。

> **图 1-1 · 网关在系统中的位置与五项职责**
>
> 图注：调用方只看到网关；网关持有多家供应商的真实 Key，按 **虚拟模型名** 选候选、按顺序尝试，并把每次请求记成一行用量。
>
> *（示意图见 HTML 互动版）*

| 职责 | 一次请求里发生什么 | 代码落点 |
| --- | --- | --- |
| 鉴权 | 取 `Authorization: Bearer`，算 SHA-256，去 Redis 查这个摘要是否登记过、是否启用 | `ApiKeyAuthFilter` + `ApiKeyStore.find` |
| 限流 | 以 Key 名称为桶，扣一个令牌；桶空返回 429 和 `Retry-After` | `TokenBucketRateLimiter` + `token_bucket.lua` |
| 路由 | 请求里的 `model` 是虚拟名，映射成有序候选，如 `general → [deepseek/deepseek-chat, dashscope/qwen-plus]` | `ModelRouter` |
| 转发与容错 | 按候选顺序调上游；改写的只有 `model` 字段；首字前失败就换下一家，某家连续失败则熔断跳过 | `ChatGatewayService` / `StreamRelay` / `ProviderCircuitBreakers` |
| 用量 | 解析上游返回的 `usage`；拿不到就按字符估算并标记来源；内存队列 + 定时批量写库 | `UsageRecorder` / `UsageExtractor` / `JdbcUsageStore` |

> 🔍 **先记住这句话**
>
> **网关的所有复杂度，都来自"它要在流式响应中间做判断"。** 非流式只要等完整响应、失败换一家；流式一旦已经向调用方写出第一个字节，状态码就定死为 200，再想换供应商就晚了。第 4、5、6 章全部围绕这一条展开。

**📌 第 1 章小结**
- 网关 = OpenAI 兼容的总机：鉴权、限流、路由、转发与容错、记账。
- "调用方零改动"来自保持 OpenAI 的请求/响应格式，只改 `base_url` 与 Key。
- 真正的难点不是转发，而是流式响应"已提交"之后不能再换供应商。

## 02 目录地图与一条请求的旅程

*本章目标：拿到任何一个类名，能说出它在哪个环节、和谁协作；理解两条线程是如何分工的。*

主代码 45 个类按职责分包，没有为"未来可能要的扩展"预埋抽象，只有一个例外：用量存储抽了 `UsageStore` 接口，因为要同时支持"写 MySQL"和"只存内存"两种运行方式。

| 包 | 类（数量） | 职责一句话 |
| --- | --- | --- |
| `api` | ChatController、EmbeddingsController、ModelsController、UsageController、AdminApiKeyController、AdminCircuitBreakerController、GatewayAsyncResult、PolymorphicAsyncResultHandler | 对外 HTTP 接口，以及"同一方法返回多种异步结果"的返回值分派 |
| `auth` | ApiKeyAuthFilter、ApiKeyStore、ApiKeyRecord、AdminGuard | 鉴权过滤器、Key 的存储与生命周期、管理口令校验 |
| `ratelimit` | TokenBucketRateLimiter | 执行 Lua 脚本，按 Key 扣令牌 |
| `routing` | ModelRouter | 虚拟模型名 → 有序候选 |
| `upstream` | OpenAiCompatProvider、ProviderRegistry、UpstreamFailure、FailureKind | 怎么调一家供应商、怎么描述一次失败 |
| `resilience` | ProviderCircuitBreakers | 每个供应商一个熔断器 + 管理接口需要的快照 |
| `chat` | ChatRequestParser、ChatRequest、ChatGatewayService、StreamRelay、ProviderHeaderSseEmitter | 解析与改写请求体；非流式与流式两条中继路径 |
| `embeddings` | EmbeddingsRequest、EmbeddingsGatewayService | 向量化接口，复用同一套鉴权/限流/路由/熔断 |
| `usage` | Usage、UsageRecord、UsageExtractor、TokenEstimator、UsageRecorder、UsageStore、JdbcUsageStore、InMemoryUsageStore、UsageAggregate、UsageStoreConfig、GatewayMetrics | 用量语义、异步落库、聚合查询、指标打点 |
| `error` | GatewayException、ErrorBody、RequestIds、GlobalExceptionHandler | OpenAI 风格错误体与统一异常出口 |
| `config` | GatewayProperties、GatewayInfrastructureConfig、MvcReturnValueConfig | 全部可调参数、HttpClient/线程池/调度器、返回值处理器注册 |

> **图 2-1 · 一次请求经过的线程与组件**
>
> 图注：Tomcat 线程只做"接请求、交任务、写回响应"；上游调用、流式推送都在 **relay 线程池**；首字超时、心跳、空闲检测由 **scheduler** 触发；落库由独立的 **usage-flusher** 单线程批量完成。
>
> *（示意图见 HTML 互动版）*

> 📌 **两种运行方式，两份配置档**
>
> `application.yml` 是完整配置（Redis + MySQL）；`application-lite.yml` 排除数据源、用量只存内存，适合本机演示；`application-smoke.yml` 是一张专门用于验证的路由表（把模拟上游地址注册成多个供应商 id，见第 6 章）。用哪个存储实现由 `UsageStoreConfig` 里的 `@ConditionalOnProperty(gateway.usage.persist)` 决定。

### 🤔 为什么用 Spring MVC，而不是 WebFlux？

这个项目的规则是"谁慢谁等"：上游可能几十秒才吐第一个字。WebFlux 能用少量事件循环线程承载大量并发连接，但代码会变成 Reactive 的链式写法，异常、取消、背压都要重新学一遍；而 MVC 的模型很直观——一个进行中的请求占用一个中继线程，池子大小就是并发上限，池满直接 503。

代价也清楚：并发流的上限是 200（`gateway.pools.relay-threads`），每个流占一个线程约几十 KB 栈。对"个人项目、几十路并发"完全够；要撑几千路长连接，WebFlux 或虚拟线程才是更合适的选择——这是可以在面试里主动说出的边界。

**📌 第 2 章小结**
- 11 个包、45 个类，职责边界按"请求经过的顺序"切开。
- Tomcat 线程 / relay 线程池 / scheduler / usage-flusher 四类线程各管一件事。
- MVC + 每流一线程 = 简单可讲，并发上限明确（200），这是有意识的取舍。

## 03 非流式：先把一条请求读通

*本章目标：能逐行讲清入口方法，以及中继线程里"逐个候选尝试"的循环。*

入口方法只有 31 行，但它同时承担了参数解析、路由、两种异步结果的创建、以及线程池满时的拒绝。**悬停下面每一行**可以看到逐行解释。

**`api/ChatController.java · 入口：按 stream 分派两种异步结果`**（每一行的解释见 HTML 互动版的悬停面板）

```java
    @GatewayAsyncResult
    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chat(@RequestBody byte[] body, HttpServletRequest request) {
        ApiKeyRecord apiKey = (ApiKeyRecord) request.getAttribute(ApiKeyAuthFilter.ATTRIBUTE_API_KEY);
        String requestId = String.valueOf(request.getAttribute(RequestIds.ATTRIBUTE));
        ChatRequest parsed = ChatRequestParser.parse(body, objectMapper);
        List<Candidate> candidates = router.resolve(parsed.virtualModel())
                .orElseThrow(() -> GatewayException.modelNotFound(parsed.virtualModel()));

        try {
            if (!parsed.stream()) {
                long asyncTimeout = properties.getTimeouts().getTotalMs() + 5000;
                DeferredResult<ResponseEntity<byte[]>> result = new DeferredResult<>(asyncTimeout);
                result.onTimeout(() -> result.setErrorResult(GatewayException.upstreamTimeout()));
                relayPool.execute(() -> {
                    try {
                        result.setResult(chatService.handleSync(parsed, apiKey, requestId, candidates));
                    } catch (RuntimeException e) {
                        result.setErrorResult(e);
                    }
                });
                return result;
            }
            SseEmitter emitter = new ProviderHeaderSseEmitter(properties.getTimeouts().getEmitterMs());
            relayPool.execute(() -> streamRelay.relay(parsed, apiKey, requestId, candidates, emitter));
            return emitter;
        } catch (RejectedExecutionException e) {
            log.warn("reqId={} relay pool saturated, rejecting request", requestId);
            throw GatewayException.gatewayBusy();
        }
    }
```

> 📌 **为什么非流式是 DeferredResult + 线程池，而不是直接同步返回？**
>
> 同步返回意味着 Tomcat 线程要等上游几十秒。用 `DeferredResult` 把结果"延迟交付"，Tomcat 线程立刻回去接下一个请求；真正干活的是 `relayPool` 里的线程。超时值取上游总超时再加 5 秒，是为了让网关自己的超时先发生（返回结构化的 504），而不是让容器先掐断。

### 中继线程里：候选循环

非流式的核心是一个 for 循环：**熔断器放行 → 调上游 → 2xx 就返回 → 可转移的失败就记一次失败、换下一家**。注意它只改写请求体的 `model` 字段，其他字段原样转发。

**`chat/ChatGatewayService.java · 候选循环与成功返回`**（每一行的解释见 HTML 互动版的悬停面板）

```java
        for (Candidate candidate : candidates) {
            lastCandidate = candidate;
            OpenAiCompatProvider provider = providers.get(candidate.providerId());
            if (!breakers.tryAcquire(candidate.providerId())) {
                log.info("reqId={} skip provider {} (circuit breaker {})", requestId, provider.id(),
                        breakers.state(provider.id()));
                last = UpstreamFailure.skipped();
                continue;
            }
            long callStartNs = System.nanoTime();
            UpstreamFailure failure;
            try {
                HttpResponse<byte[]> response = provider.call(
                        request.bodyFor(candidate.upstreamModel(), properties.getUsage().isForceStreamUsage()));
                int status = response.statusCode();
                if (status / 100 == 2) {
                    long durationMs = elapsedMs(callStartNs);
                    breakers.onSuccess(provider.id(), durationMs);
                    Usage usage = usageOrEstimate(UsageExtractor.fromResponse(readTree(response.body())), request, "");
                    record(request, apiKey, requestId, candidate, UsageRecord.STATUS_SUCCESS, status, usage, null,
                            elapsedMs(startNs), null);
                    log.info("reqId={} key={} model={} stream=false provider={} status={} durationMs={}",
                            requestId, apiKey.name(), request.virtualModel(), provider.id(), status, elapsedMs(startNs));
                    return ResponseEntity.ok()
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(RequestIds.HEADER, requestId)
                            .header(HEADER_PROVIDER, provider.id())
                            .body(response.body());
                }
```

循环之后还有两段关键逻辑（不在上面的代码块里）：**上游返回 4xx（非 429）时原样透传**——因为参数错误换一家也一样；**所有候选都失败时**把最后一个失败分类转换成 502 / 504 / 429，并记一行失败用量。

| 上游结果 | FailureKind | 是否换下一家 | 最终对外 |
| --- | --- | --- | --- |
| 连接失败 / 读写出错 | CONNECT / IO | 是 | 502 `upstream_unavailable` |
| 首字超时 / 整体超时 | TIMEOUT | 是 | 504 `upstream_timeout` |
| 5xx | SERVER_ERROR | 是 | 502 `upstream_unavailable` |
| 429 | RATE_LIMITED | 是 | 429 `upstream_rate_limited`，带上游 Retry-After |
| 其他 4xx | CLIENT_ERROR | 否，原样透传 | 上游的状态码 + 上游的错误 message |

### Q1 上游返回 400（参数错误）时，网关为什么不像 5xx 那样换下一家？
- 换一家可能就成功了，应该换
- **请求本身有问题，换供应商结果一样，只会白花一次调用**
- 因为 400 不在 FailureKind 枚举里

> **答案与解析：** 正确：`CLIENT_ERROR.failoverable()` 返回 false。这与 429 的处理正好相反——429 说明"这家在限流，换一家可能可以"。实现位置：`FailureKind` 与 `ChatGatewayService` 的 `!failure.kind().failoverable()` 分支。

> ⚠️ **坑：这个方法的返回类型为什么是 Object？**
>
> 因为它要么返回 `DeferredResult`、要么返回 `SseEmitter`。Spring MVC 是按**方法声明的返回类型**选择返回值处理器的，声明成 `Object` 会被"模型属性"处理器认领，流式结束后按请求路径去找一个不存在的视图——第 10 章详细讲。

**📌 第 3 章小结**
- 入口只做分派：非流式 `DeferredResult`、流式 `SseEmitter`，都交给 `relayPool`。
- 候选循环的三条分支：2xx 返回、4xx 透传、可转移失败换家。
- 失败分类 `FailureKind` 同时决定"换不换家"和"对外什么状态码"。

## 04 流式：提交的分水岭

*本章目标：理解 SSE 的转发方式，以及"已提交"这个标志为什么决定了后面所有分支。*

SSE（Server-Sent Events）就是一条长连接上不断写出的文本行：`data: {...}\n\n` 是一个事件，`data: [DONE]` 是结束标记，以 `:` 开头的行是注释（本项目用来做心跳保活）。网关做的事情是"上游来一行，就转发一行"。

> **图 4-1 · 一次流式请求的状态机**
>
> 图注：**未提交**时可以换供应商；一旦写出第一个数据块（`markCommitted`），状态码已经定死为 200，之后上游断了只能用一条错误事件收尾。
>
> *（示意图见 HTML 互动版）*

下面这个方法就是"分水岭"本身：它由第一个数据块触发，做四件事——置标志、记首字耗时、给熔断器记成功、启动心跳；并且趁响应头还没真正写出，把 `X-Gateway-Provider` 塞进去。

**`chat/StreamRelay.java · markCommitted：第一个数据块到达时`**（每一行的解释见 HTML 互动版的悬停面板）

```java
        /** 收到第一个数据块：此刻起响应已提交，不能再切换供应商。 */
        void markCommitted(OpenAiCompatProvider provider, long attemptStartNs) {
            committed = true;
            firstTokenMs = elapsedMs(attemptStartNs);
            lastChunkNs = System.nanoTime();
            lastWriteNs = lastChunkNs;
            if (firstTokenWatchdog != null) {
                firstTokenWatchdog.cancel(false);
            }
            breakers.onSuccess(provider.id(), elapsedMs(attemptStartNs));
            // 流式响应的响应头在第一次 send 时才真正写出；此刻供应商已确定，还来得及告诉调用方是谁接的
            if (emitter instanceof ProviderHeaderSseEmitter providerEmitter) {
                providerEmitter.setProvider(provider.id());
            }
            long heartbeatMs = properties.getHeartbeatMs();
            heartbeat = scheduler.scheduleAtFixedRate(this::heartbeatTick, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
            log.info("reqId={} key={} model={} stream=true provider={} firstTokenMs={}", requestId, apiKey.name(),
                    request.virtualModel(), provider.id(), firstTokenMs);
        }
```

每一行的转发都走同一个方法：写 `emitter.send(SseEmitter.event().data(payload))`，成功就更新"最后写出时间"；写失败（调用方已断开）就调用 `clientLeft("write-failed")` 并抛一个内部异常，把控制权直接交回入口方法，不再继续读上游。

> 🔍 **细节：为什么需要自定义 SseEmitter 子类？**
>
> 控制器返回 emitter 时，还不确定最终由哪家供应商服务（可能先试一家失败再换）。而供应商的 id 又必须在响应头里告诉调用方。Spring 的 `SseEmitter.extendResponse` 在初始化时把响应对象递过来，`ProviderHeaderSseEmitter` 就存下它；等 `markCommitted` 执行（此刻一定早于第一次真正写出）再 `setProvider`。这就是"响应头在第一次写出前才提交"这个 HTTP 细节的利用。

### Q2 流式响应已经吐出两个数据块后，上游连接断了。网关最合理的处理是？
- 重新从头请求一次，把完整回答发给调用方
- 切换下一个供应商，继续往后发
- **发一条 `stream_interrupted` 错误事件，然后结束**

> **答案与解析：** 正确。状态码已经是 200、前半段内容已经发出去了：重放会让内容重复，换家继续会拼接两段不同的回答。代码里 `UncheckedIOException` 分支先判断 `ctx.committed`，为真就 `finishInterrupted("stream_interrupted", …)`。

**📌 第 4 章小结**
- SSE 是逐行文本；网关逐行转发，并用注释行做心跳。
- `committed` 标志把所有分支分成"首字前"和"首字后"。
- 供应商响应头只能在第一次写出前设置，所以有了 `ProviderHeaderSseEmitter`。

## 05 超时、看门狗与"调用方悄悄走了"

*本章目标：分清四类超时各自防什么，理解取消上游为什么既省线程又省钱。*

| 超时 | 默认值 | 防的是什么 | 代码位置 |
| --- | --- | --- | --- |
| 连接超时 | 3 s | TCP 建连卡住（供应商宕机、网络不通） | HttpClient `connectTimeout` |
| 首字超时 | 30 s | 请求发出后一直没有第一个数据块；超时则**切换供应商** | `pending.get(waitMs)` + 看门狗 |
| 空闲超时 | 60 s | 流式期间两个数据块间隔过大（连接在、数据不来） | 心跳任务 `heartbeatTick` |
| emitter 总时长 | 600 s | 一次流式连接最长存活多久 | `new ProviderHeaderSseEmitter(emitterMs)` |
| 非流式总超时 | 60 s（+5 s 缓冲） | 等完整响应太久 | `HttpRequest.timeout` / DeferredResult |

所谓"看门狗"就是两个 `ScheduledFuture`：一个在首字超时时间点检查"如果还没提交，就判超时并取消上游"；另一个是周期任务，负责发心跳（`: keep-alive` 注释行）并顺带检查空闲超时。它们都跑在 `gateway-scheduler` 这两个线程上，不占用中继线程。

取消上游的唯一出口是 `cancelUpstream(reason)`：幂等（`cancelled` 标志），取消 `CompletableFuture` 并关闭响应流。调用方断开的感知有三条路：写数据失败、`onCompletion`/`onError`/`onTimeout` 回调、心跳写失败。它们可能对同一个请求先后触发，所以 `clientLeft` 里先把 `finished` 置真——**一条请求只记一次账**。

> ⚠️ **真实踩过的坑：一次断开记了三次账**
>
> 早期版本 `clientLeft` 只置了 `clientGone`、没置 `finished`，于是"写失败 → onCompletion → onError"三次回调各记了一行 `cancelled`，用量报表里取消数是实际的三倍。修复就是同步方法里加一行终态判断；端到端测试也从"存在一条取消记录"加强成"该请求恰好一行"。

> 📌 **为什么"写失败"等于"调用方走了"？**
>
> TCP 连接被对端关闭后，服务端下一次 `write` 会失败（Windows 上是 `ConnectionAborted`，Linux 上是 `Broken pipe`）。这就是最可靠的感知方式——不需要客户端主动发任何消息。写失败后立即取消上游，能避免继续为已经没人接收的内容付费。

### 🤔 首字超时和空闲超时能不能合成一个？

不能。它们的触发条件不同：首字超时是"从请求发出到第一个数据块的等待"，发生在**提交之前**，处理方式是换供应商；空闲超时是"两个数据块之间的间隔"，发生在**提交之后**，已经不能换供应商，只能中断并告知调用方。两者用同一个状态标志（`committed`）判断所处阶段，但动作完全不同。

**📌 第 5 章小结**
- 四类超时各管一段：连接、首字、空闲、总时长。
- 看门狗与心跳都在 scheduler 上，中继线程只负责读写。
- 断开感知以写失败为准；`clientLeft` 是终态，保证只记一次账。

## 06 故障转移与熔断：失败要分类，状态要计数

*本章目标：理解"什么时候换家、什么时候不换"，以及熔断器为什么按供应商计数。*

故障转移不是"出错就重试"。项目把失败分成 6 类（`FailureKind`），只有"可转移"的才换下一家：连接失败、IO 错误、超时、5xx、429 可转移；上游 4xx 不可转移。这是**把"请求的问题"和"供应商的问题"分开**——前者换谁都一样，后者换一家可能就好了。

熔断器用的是 Resilience4j，**每个供应商一个**（按 `provider.id`）。它的状态机是：CLOSED →（窗口内调用数达到下限且失败率超阈值）OPEN →（等待一段时间）HALF_OPEN →（试探成功）CLOSED。项目额外用到了 Resilience4j 的 `FORCED_OPEN` 状态，供管理接口手动打开。

**`resilience/ProviderCircuitBreakers.java · 熔断器配置与放行判断`**（每一行的解释见 HTML 互动版的悬停面板）

```java
    public ProviderCircuitBreakers(GatewayProperties properties) {
        GatewayProperties.CircuitBreakerSettings s = properties.getCircuitBreaker();
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(s.getSlidingWindowSize())
                .minimumNumberOfCalls(s.getMinCalls())
                .failureRateThreshold(s.getFailureRateThreshold())
                .waitDurationInOpenState(Duration.ofMillis(s.getWaitInOpenMs()))
                .permittedNumberOfCallsInHalfOpenState(s.getPermittedInHalfOpen())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.registry = CircuitBreakerRegistry.of(config);
    }

    private CircuitBreaker of(String providerId) {
        return registry.circuitBreaker(providerId);
    }

    /** 尝试获得一次调用许可：熔断打开时返回 false，路由直接跳过该供应商。 */
    public boolean tryAcquire(String providerId) {
        return of(providerId).tryAcquirePermission();
    }
```

| 参数 | 默认值 | 为什么是这个值 |
| --- | --- | --- |
| `sliding-window-size` | 10 | 按最近 10 次调用统计，而不是按时间窗口——低流量下时间窗口里样本太少，判断不稳定 |
| `min-calls` | 5 | 至少 5 次调用才计算失败率，避免刚启动时 1 次失败就熔断 |
| `failure-rate-threshold` | 50% | 一半都失败，说明这家此刻不可用 |
| `wait-in-open-ms` | 10000 | 打开 10 秒后允许试探，避免一直不用导致恢复不了 |
| `permitted-in-half-open` | 3 | 半开状态最多放 3 个试探请求，成功则关闭 |

关键的一个取舍：**熔断器只统计"首字之前"的失败**。连接失败、首字超时、5xx、429 会计入；流式响应写到一半上游断开不计入——那条 TCP 连接本身是通的，多半是单次请求的问题，算进熔断会让整个供应商被冤枉。

> 🎯 **一个由设计推出来的验证约束**
>
> 因为熔断器按**供应商 id** 计数，验证脚本如果把"首字超时、429、500、流式中断"都指向同一个模拟供应商，前三个场景就会把这个供应商熔断，后面两个根本发不出请求。所以 `application-smoke.yml` 把同一个模拟上游地址注册成多个 id（`mock` / `mock-slowfirst` / `mock-429` / `mock-500` / `mock-flaky` / `mock-cb`），每个故障场景独占一个。*这本身就是熔断器作用范围的一次实证*。

> 📌 **为什么不对同一家供应商重试？**
>
> 429 时对方正在限流，立刻重试大概率继续被拒；5xx 时对方正在故障，重试只会放大它的压力、也拖长自己的响应。把"重试"变成"换下一家候选"，是天然更有效的策略。这也是为什么 pom 里只有 `resilience4j-circuitbreaker`，没有引入 Retry 模块。

### Q3 熔断器按"供应商"而不是按"调用方 Key"或"虚拟模型"计数，最主要的好处是？
- **它保护的是"到某家供应商的连接"，这与具体调用方无关**
- 按 Key 计数会占用更多内存
- Resilience4j 只支持按字符串命名

> **答案与解析：** 正确。熔断的对象是"这条路通不通"。同一个 Key 的请求可能走不同供应商，同一个供应商也可能服务多个模型；只有按供应商计数，"这家挂了"这个事实才能被所有调用方共享。

**📌 第 6 章小结**
- 失败先分类：可转移的换家，请求本身的错误原样透传。
- 熔断按供应商 + 按调用次数窗口；只统计首字之前的失败。
- 管理接口提供查看、重置、强制打开，让"熔断"可演示、可排障。

## 07 鉴权、Key 的生命周期与限流

*本章目标：理解"只存摘要"的双存储设计，并能逐行读懂令牌桶 Lua 脚本。*

调用方拿到的 Key 形如 `sk-` + 32 字节随机数的十六进制。网关**不保存明文**，只保存它的 SHA-256 摘要：Redis 里是 `aigw:apikey:{摘要}` 这个 Hash（鉴权时的读路径），MySQL 里是 `api_key` 表（持久化来源）。启动时先把配置文件预置的 Key 写入 Redis，再把 MySQL 里的全部记录重放进 Redis——这样 Redis 重启后，管理接口签发的 Key 依然有效。

| 操作 | 接口 | 两份存储怎么变 |
| --- | --- | --- |
| 签发 | `POST /admin/api-keys` | 生成随机 Key，写 Redis 摘要；名称重复直接 400。明文只在本次响应里出现一次 |
| 改限额 / 启停 | `PATCH /admin/api-keys/{name}` | 先读旧记录合并，再同时更新 Redis 与 MySQL；`enabled=false` 后鉴权视为无效（401） |
| 吊销 | `DELETE /admin/api-keys/{name}` | 两份都删，等于从未存在 |
| 列表 | `GET /admin/api-keys` | 只返回名称、QPS、启用状态、创建时间；不含明文，也不含摘要 |

> 📌 **为什么用 SHA-256，而不是 bcrypt？**
>
> 慢哈希是为了对抗"低熵口令被字典穷举"。这里的 Key 是 256 位随机数，没有可利用的字典空间；而鉴权在每次请求上都要查一次，慢哈希会直接变成延迟。SHA-256 还有一个好处：摘要可以直接作为 Redis 的键，一次 `HGETALL` 就完成查找。

### 令牌桶：为什么逻辑要写进 Lua

限流的动作是"读当前令牌数 → 按流逝时间补充 → 判断够不够 → 扣减 → 写回"。如果分成多条 Redis 命令，两个并发请求会读到同一个旧值，都判"够"，就超发了。写成一段 Lua，Redis 单线程执行，整段是原子的。

**`resources/lua/token_bucket.lua · 令牌桶的原子实现`**（每一行的解释见 HTML 互动版的悬停面板）

```lua
local key = KEYS[1]
local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local ttl_ms = tonumber(ARGV[3])

local t = redis.call('TIME')
local now_us = t[1] * 1000000 + t[2]

local state = redis.call('HMGET', key, 'tokens', 'ts_us')
local tokens = tonumber(state[1])
local last_us = tonumber(state[2])
if tokens == nil or last_us == nil then
  tokens = capacity
  last_us = now_us
end

-- 按流逝时间补充令牌，最多补到桶容量
local elapsed_us = now_us - last_us
if elapsed_us > 0 then
  tokens = math.min(capacity, tokens + elapsed_us * rate / 1000000)
end

local allowed = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
end

redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts_us', tostring(now_us))
redis.call('PEXPIRE', key, ttl_ms)
return allowed
```

> **图 7-1 · 令牌桶：容量 = QPS，按时间连续补充**
>
> 图注：桶容量等于 QPS，等于"允许一次最多突发 QPS 个"；令牌按 `流逝时间 × rate` 连续补充，所以 5 QPS 的 Key 在 30 个并发突发里通常放行 5~6 个。
>
> *（示意图见 HTML 互动版）*

> 🔍 **两个容易被忽略的细节**
>
> ① 令牌的补充量按**微秒级流逝时间**计算（`elapsed_us * rate / 1000000`），不是"每秒加一次"，所以不会出现整秒跳变；② 桶键的过期时间设为"补满所需时间的 2 倍"，长期不来的调用方，它的桶会被自动清理，不需要额外的清理任务。

> ⚠️ **坑：Redis 挂了怎么办？这两种取舍不一样**
>
> 鉴权需要读 Key 元数据，Redis 不可用时无法确认身份，只能返回 503 `gateway_busy`；而限流检查失败时选择**放行**——故障出在网关自己的依赖上，不该让所有已通过鉴权的请求都被拒。两处都在 `ApiKeyAuthFilter` 里，注释写明了理由。

### Q4 某 Key 配置 5 QPS，用 30 路并发同时打过来，为什么通常只放行 5~6 个？
- 因为 Tomcat 默认只有 5 个线程
- **桶初始是满的（5 个），一次突发扣完后只能靠时间慢慢补，几百毫秒内补不到 1 个**
- 因为脚本把 QPS 当成了总请求数上限

> **答案与解析：** 正确。桶容量 = QPS = 5，初始满桶；30 个请求几乎同时到达，只能扣出 5 个。之后每秒补 5 个，所以第 6 个可能刚好赶上补充边界。集成测试的断言是 `ok >= 5 && ok <= 6`。

**📌 第 7 章小结**
- Key 只存 SHA-256 摘要；Redis 是读路径，MySQL 是恢复来源。
- 生命周期四件事：签发、改限额/启停、吊销、列表（永不回显明文）。
- 令牌桶整段放进 Lua 保证原子；时间取 Redis 服务端，避免多实例时钟漂移。

## 08 用量统计与可观测性：不拖慢主链路

*本章目标：理解"一条请求一行记录"的语义、异步批量落库的取舍，以及 P95 为什么不放在 SQL 里算。*

一次请求无论是成功、失败还是被调用方取消，都只记**一行** `usage_record`。字段设计里有几个刻意的选择：`status` 区分 `success` / `failed` / `cancelled`；`usage_source` 区分 `provider`（上游返回的真实 Token 数）/ `estimated`（按字符估算）/ `none`；`endpoint` 区分 `chat` 与 `embeddings`；`first_token_ms` 只在流式成功时非空。

**`usage/UsageRecorder.java · 入队不阻塞、定时批量写出`**（每一行的解释见 HTML 互动版的悬停面板）

```java
    /** 记录一次请求。队列满时丢弃并计数，绝不阻塞请求线程。指标在这里打点，所以即使明细被丢弃，请求数也不会少算。 */
    public void record(UsageRecord record) {
        metrics.requestCompleted(record);
        if (!queue.offer(record)) {
            long lost = dropped.incrementAndGet();
            metrics.usageDropped();
            if (lost == 1 || lost % 1000 == 0) {
                log.warn("usage queue full, dropped {} record(s) so far", lost);
            }
        }
    }

    /** 立即把队列里的记录全部写出（测试和关闭时使用）。 */
    public void flush() {
        List<UsageRecord> batch = new ArrayList<>();
        while (queue.drainTo(batch, batchSize) > 0) {
            save(batch);
            batch.clear();
        }
    }
```

写库由独立的 `usage-flusher` 单线程完成：每 500ms 或攒够 200 条就批量插入。队列有上限（10000），满了就丢弃并计数，**但绝不阻塞请求线程**。代价写得很清楚：进程崩溃时最多丢队列里那部分记录；换来的是数据库抖动完全不影响转发。

> 🔍 **P95 为什么在 Java 里算？**
>
> MySQL 8 求分组百分位要套窗口函数，SQL 又长又难读。实现改成两步：先用 `GROUP BY` 拿到每组的 `AVG(first_token_ms)`；再对"有首字记录"的分组拉一次明细，在 Java 里排序后用**最近秩法**取第 ⌈0.95×n⌉ 个。数据量再大就应该上按小时的预聚合表——这是留在注释里的演进方向。

| 指标（Micrometer → /actuator/prometheus） | 含义 | 为什么需要 |
| --- | --- | --- |
| `gateway_requests_total{endpoint, provider, model, status}` | 按接口、实际供应商、虚拟模型、结果计数 | 压测时能把 429 / 502 / 成功拆开看 |
| `gateway_first_token_seconds{provider}` | 首字延迟直方图 | JMeter 看不到网关侧的首字延迟 |
| `gateway_usage_dropped_total` | 队列满被丢弃的记录数 | 大于 0 说明落库跟不上 |

> 📌 **指标打点为什么放在 `UsageRecorder.record` 里？**
>
> 因为一条请求只经过那里一次，天然不会重复计数；即使这条明细随后被丢弃，请求数也不会少算。`gateway_usage_dropped_total` 还在构造器里先注册成 0——Prometheus 里"从未出现"和"一直是 0"是两回事，按名字配置的告警规则遇到前者会漏掉。

**📌 第 8 章小结**
- 一行一次请求，status / usage_source / endpoint 表达三类事实。
- 入队非阻塞 + 单线程批量 + 队列上限，是"不拖慢主链路"的完整方案。
- P95 用最近秩法在 Java 算；三类指标暴露在 Prometheus 端点。

## 09 向量化接口：一次"骨架复用"的检验

*本章目标：看新增的 /v1/embeddings 是如何在不复制鉴权/限流/路由的前提下接进来的。*

项目后来加了 `POST /v1/embeddings`（文本向量化）。它没有新写一套鉴权或限流——`ApiKeyAuthFilter` 作用于 `/v1/**`，新接口天然被覆盖；路由也用同一个 `ModelRouter`；候选循环、熔断、用量记账与对话接口同构，差别只有三点。

| 对比项 | /v1/chat/completions | /v1/embeddings |
| --- | --- | --- |
| 上游路径 | `{baseUrl}/chat/completions` | `{baseUrl}/embeddings` |
| 流式 | 支持 SSE | 永远非流式 |
| 请求字段 | 读 model / messages / stream / stream_options | 读 model / input（字符串或字符串数组） |
| usage | prompt + completion | 通常只有 prompt；拿不到就按输入文本估算 |
| 记账 | `endpoint=chat`，流式才有首字延迟 | `endpoint=embeddings`，`stream=false` |

> 🔍 **这个接口最能说明"边界在哪里"**
>
> 能复用，是因为 embeddings 和 chat 在网关眼里都只是"一次 POST 到某个 OpenAI 兼容路径、拿回 JSON 或 SSE"。不能完全复用，是因为两者的请求校验、usage 语义和记账字段不同。所以做法是：*共享横切能力（鉴权/限流/路由/熔断/记账队列），各自实现解析与中继循环*。这比"抽一个万能 Handler"更直白，也不会为了将来可能的第三种接口提前复杂化。

**📌 第 9 章小结**
- 过滤器按路径前缀生效，新 `/v1/*` 接口自动获得鉴权与限流。
- 复用的是横切能力；解析与中继循环各自一份，避免过度抽象。
- 向量化的 usage 以 prompt 为主，缺失时估算并标记来源。

## 10 三个框架层易错点：都是踩出来的

*本章目标：这三个坑在任何 "Spring MVC + 异步 + 流式" 的项目里都会遇到，值得单独记。*

| 现象 | 根因 | 解法 |
| --- | --- | --- |
| 流式结束后报 `NoResourceFoundException: v1/chat/completions` | 方法声明为 `Object`，Spring 按声明类型选处理器，被"模型属性"处理器认领，转而按路径渲染视图 | `@GatewayAsyncResult` + 自定义 `PolymorphicAsyncResultHandler`，插到处理器列表首位，按运行时类型委托 |
| 调用方断开后日志出现 ERROR 级"未处理异常"和堆栈 | 写响应失败的 `IOException` 在异步分发时被重新抛给异常处理器，落入兜底 500 分支 | 专门处理 `AsyncRequestNotUsableException` / `IOException`，只记 debug；中继侧主动 `complete` |
| 管理接口的 `@ExceptionHandler` 返回 void 后仍报视图错误 | Spring 对 void 返回值会按请求路径推导视图名并尝试渲染 | 返回 `ResponseEntity<Void>`（"请求已处理"），body 手动写 JSON |
| 验证配置档里的供应商列表出现 `id=null` | 列表属性在不同配置来源之间是整体替换，不按下标合并 | 整份列表写在同一个来源（`application-smoke.yml` 给完整路由表） |

> ⚠️ **还有一个更隐蔽的：错误体为什么手动写、不走内容协商**
>
> 流式请求的 `Accept` 是 `text/event-stream`。如果错误响应交给内容协商，Spring 会因为找不到能写 `application/json` 的转换器而拒绝写出。所以 `GlobalExceptionHandler` 直接向 `HttpServletResponse` 写 JSON，再返回一个没有 body 的 `ResponseEntity`：对象已经写了，标记"已处理"即可。

### 🤔 为什么把自定义处理器插到"首位"？

Spring 遍历处理器列表，第一个 `supportsReturnType` 返回 true 的就负责处理。`ModelAttributeMethodProcessor` 对几乎所有类型都返回 true（它把返回值当模型属性），所以自定义处理器必须排在它之前。项目里用 `MvcReturnValueConfig` 的 `@PostConstruct` 把它插到第 0 位。

**📌 第 10 章小结**
- 返回值类型决定处理器；异步 + 多态返回要自己分派。
- 异常处理器返回 `ResponseEntity` 而不是 void，避免视图渲染。
- 列表配置跨来源不合并；错误体手动写，绕开内容协商。

## 11 怎么验证它真的能用

*本章目标：知道这个项目用什么手段证明自己，以及每类测试覆盖什么。*

| 层次 | 手段 | 覆盖 |
| --- | --- | --- |
| 单元 | `ChatRequestParserTest`（4）、`TokenEstimatorTest`（1） | 请求校验、字段保留、估算口径 |
| 组件 + 真实依赖 | `TokenBucketRateLimiterTest`（2，需 Redis）、`JdbcUsageStoreTest`（2，需 MySQL，没有则跳过） | 令牌桶突发与多桶隔离；schema 可重复执行、动态分组、P95 |
| 端到端 | `GatewayIntegrationTest`（16，随机端口 + `MockUpstream`） | 透传与模型名改写、故障转移、首字超时、4xx 透传、断开取消且只记一次、流式中断、限流、鉴权、404、熔断、用量、向量化、首帧 error、Key 生命周期、熔断管理 |
| 部署后验证 | `scripts/verify_gateway.py`（24 项） | 对运行中的网关做黑盒检查，含限流验收（10 QPS / 50 并发 ≤ 11 个 200）、100 次请求 Token 对账、Prometheus 端点 |
| 兼容性 | `scripts/sdk_compat_check.py`（5 项） | 官方 `openai` SDK 只改 base_url / api_key 即可调用，错误体也能被 SDK 解析 |

README 里记录了 2026-12-14 的一次真实联调：用通义千问（DashScope 兼容模式）走了非流式与流式各一次，均由 `dashscope` 供应商接手，用量落库 2 条，Token 数（33 / 5）与供应商返回一致，流式首字延迟 P95 = 305 ms。这类"真实供应商的一次成功"很重要——模拟上游证明了逻辑，真实联调证明了协议兼容性。

> 🎯 **面试时怎么讲"测过"**
>
> 不要说"写了测试"，要说清分层：*单元测试管规则（校验/估算）、组件测试用真实 Redis/MySQL 管依赖行为、端到端用模拟上游管整条链路、部署后用脚本做黑盒验收*。再补一句取舍：MySQL 测试在没配置密码时会跳过而不是让构建失败——保证别人 clone 下来能直接跑。

**📌 第 11 章小结**
- 25 个测试分三层；24 项黑盒检查覆盖验收标准。
- 依赖缺失时跳过而非失败，保证可移植。
- 模拟上游证明逻辑，真实供应商联调证明兼容。

## 12 面试题与参考回答

*每道题都能在本项目的代码里找到落点；回答建议先给结论，再说取舍。*

### 1. 为什么故障转移只能在"第一个数据块"之前？

HTTP 响应是"先发状态行和头，再发 body"。状态码在第一次写出时就定了。如果在流出数据之后再换供应商：要么重发全部内容（调用方会收到重复前缀），要么接着另一家的内容往下写（两段回答拼接）。所以代码里用 `committed` 标志划界：首字前失败 → 记熔断、换下一候选；首字后中断 → 只能发一条 `stream_interrupted` 错误事件再结束。

### 2. SseEmitter 的线程模型是怎样的？为什么 Tomcat 线程不被阻塞？

控制器创建 `SseEmitter` 就返回，Spring 把它登记为异步请求，Tomcat 线程回到线程池。真正的上游调用与逐行推送在 `relayPool` 的线程里做；首字超时、心跳、空闲检测在 `gateway-scheduler` 上调度。因此 Tomcat 的 200 个线程只负责"接入"和"写出由容器完成的响应"，长连接不会耗尽它们。

### 3. 三类超时各防什么？首字看门狗怎么实现的？

连接超时防 TCP 建连卡死；首字超时防"连上了但一直不吐数据"（LLM 场景常见），超时即换供应商；空闲超时防"流到一半不再有数据"，此时已提交，只能中断。看门狗是 `scheduler.schedule(...)` 的任务，到点检查 `!committed && !finished`，成立就置 `firstTokenTimedOut` 并 `cancelUpstream`。

### 4. 调用方断开时，网关怎么知道？为什么要取消上游？

以写失败为准：对端关闭连接后，下一次 `emitter.send` 会抛 IO 异常；心跳写失败同理；此外容器还会触发 `onCompletion/onError/onTimeout` 回调。感知后立即 `cancelUpstream`：取消挂起的 `CompletableFuture`、关闭响应流。两个收益：不再为一个没人接收的流付费，也尽早释放中继线程。

### 5. 同一个接口要返回 SseEmitter 或 DeferredResult，Spring 为什么不支持？怎么解决？

Spring MVC 按**方法声明的返回类型**选择返回值处理器（`supportsReturnType`）。声明为 `Object` 时两个处理器都不认领，最后被"模型属性"处理器当成模型、按路径渲染视图。解决：自定义 `HandlerMethodReturnValueHandler`，只接管标注了 `@GatewayAsyncResult` 的方法，再按*运行时类型*委托给 Spring 自己的 SseEmitter / DeferredResult / HttpEntity 处理器，并注册到列表首位。

### 6. 为什么 `@ExceptionHandler` 要返回 `ResponseEntity<Void>` 而不是 void？

返回 void 时 Spring 认为"没有返回值需要写"，会走默认视图渲染逻辑，按请求路径推导视图名，找不到就报错。返回 `ResponseEntity` 会让框架标记"请求已处理"，不再尝试渲染。项目里 body 已经手动写进 `HttpServletResponse`（绕开内容协商，见第 10 章），所以返回一个空的 200/4xx/5xx 就够。

### 7. 熔断器为什么按供应商计数？为什么不做同供应商重试？

熔断保护的是"到某家供应商的链路"，与调用方和模型无关，所以按 `provider.id` 计数，所有调用方共享这个判断。不做同供应商重试：429 说明对方在限流、5xx 说明对方在故障，立刻重试只会加重对方压力并延长自己的响应；直接切到下一个候选，本身就是更有效的重试。

### 8. 令牌桶为什么必须用 Lua？为什么时间取 Redis 的 TIME？

"读-补-判-扣-写"五步如果拆成多条命令，并发请求会读到同一个旧值而超发；Lua 在 Redis 里单线程执行，整段原子。时间取 `redis.call('TIME')` 是为了多实例一致：各机器时钟有漂移时，用各自主机时间会导致同一秒内被多算或少算；以 Redis 为唯一时间源就没有这个问题。

### 9. 桶容量为什么等于 QPS？5 QPS 的 Key 为什么 30 并发只放行 5~6 个？

容量=QPS 表示"最多允许 1 秒量的突发"，同时稳态被压在 QPS，不需要额外参数。30 个并发几乎同时到达时，桶里只有 5 个令牌，扣完就只能按每秒 5 个补充；请求在几百毫秒内结束，所以通常放行 5~6 个，其余 429。

### 10. API Key 为什么只存 SHA-256 摘要？为什么不用 bcrypt？

Key 是 32 字节随机数，没有可被字典穷举的低熵空间，慢哈希没有收益；而鉴权在每次请求都要做，bcrypt 会直接变成延迟。SHA-256 摘要还正好可以当 Redis 的键，一次 `HGETALL` 完成查找。数据库泄露时，拿不到任何可用的明文 Key。

### 11. Key 存在 Redis 和 MySQL 两份，怎么保证一致？Redis 重启后怎么办？

定位是"Redis 是可重建的读缓存，MySQL 是事实来源"。写操作两边都写（签发/改限额/吊销）；启动时先把配置预置项写入 Redis，再把 MySQL 全量重放到 Redis。Redis 丢失数据不会丢 Key，只是重启期间鉴权不可用。这里接受"短时间内的不一致"，因为用户可感知的只是个别请求 401/503，而不是数据损坏。

### 12. 用量统计怎么做到不影响主链路？队列满了怎么办？

请求线程只做一次非阻塞 `queue.offer`；独立单线程每 500ms 批量插入（或攒够 200 条）。队列满时丢弃新记录并计数（`gateway_usage_dropped_total`），绝不阻塞。取舍是进程崩溃会丢尚未落库的部分——用量是辅助功能，可以接受；换来的是数据库再慢也不影响转发。

### 13. 上游用 200 + 首帧 error 表示失败，网关怎么处理？

这是部分厂商的习惯：HTTP 200，但第一帧 SSE 内容就是 `{"error":{...}}`。项目在 `relayLines` 里判断：如果还没提交且首帧是 error 对象，就抛 `UpstreamErrorFrameException`，按"首字前失败"处理——取消上游、记熔断、换下一候选。这样调用方永远不会看到上游的错误帧。

### 14. 为什么 P95 在 Java 里算，而不是让 MySQL 算？

MySQL 8 算分组百分位要写窗口函数（`PERCENT_RANK` 之类），SQL 长且难维护。项目先 `GROUP BY` 聚合出均值，再对"有首字记录"的分组拉明细，在 Java 里排序后用最近秩法取第 ⌈0.95n⌉ 个。数据量继续增长时，应该改成按小时预聚合的汇总表，而不是继续拉明细。

### 15. 这个网关的瓶颈在哪？要撑更高并发怎么办？

瓶颈是中继线程池：每个进行中的请求占一个线程（`relay-threads=200`），池满直接 503。撑更高并发有三条路：换虚拟线程（Java 21 的 Loom，改动最小）、换 WebFlux 全异步、或把"长连接"和"上游调用"拆成两层（接入层只做转发）。另外每个请求至少一次 Redis 读（鉴权）+ 一次 Lua（限流），Redis 的往返延迟也是下限。

### 16. 如果部署多个实例，哪些状态需要重新考虑？

限流：状态在 Redis，天然共享，正确；鉴权：Key 在 Redis，正确；用量：每个实例各自攒批、各自写库，不需要协调，只是 flush 时间不同；熔断：状态在每个实例的内存里（Resilience4j），不同实例可能对同一供应商判断不同——这是刻意的，熔断反映"本实例到供应商"的链路质量。要全局一致才需要额外的共享状态，代价是每次请求多一次远程调用。

**📌 第 12 章小结**
- 回答顺序：先给结论（一句话），再说为什么，最后补边界（什么情况下不适用）。
- 每个回答都能定位到类名或方法名，比背结论更可信。
- 主动说出取舍（线程模型、丢记录、按实例熔断），能体现真实动手经验。

## 附 词汇表

*点开看一句话定义，以及它在本项目里的落点。*
- **SSE（Server-Sent Events）**：服务器单向推送的事件流，格式是 `data: …` 加空行。本项目用它把上游的流式 token 原样转给调用方。
- **虚拟模型名**：调用方在 `model` 字段里填的名字（如 `general`），由 `ModelRouter` 映射到一组供应商候选。
- **候选（Candidate）**：`ModelRouter.Candidate(providerId, upstreamModel)`，表示"尝试哪家、把 model 改写成什么"。
- **提交（committed）**：网关已向调用方写出第一个数据块。此刻状态码定死为 200，不能再换供应商。
- **首字延迟**：从发出请求到收到第一个数据块的毫秒数，记录在 `first_token_ms`，并聚合出 P95。
- **看门狗（watchdog）**：调度器上的定时任务，到点检查是否超时；本项目有首字看门狗和周期性心跳两类。
- **熔断器**：统计最近调用失败率，超过阈值就"打开"，后续请求直接跳过该供应商，不产生网络请求。
- **半开（HALF_OPEN）**：熔断打开等待一段时间后的试探状态：放行少量请求，成功则关闭，失败则重新打开。
- **令牌桶**：按固定速率补令牌、每个请求扣一个的限流算法；本项目桶容量等于 QPS，状态放在 Redis。
- **背压（backpressure）**：下游处理不过来时的拒绝策略。这里体现为中继线程池无队列、满了直接 503，而不是排队到超时。
- **摘要（digest）**：Key 的 SHA-256 十六进制结果。Redis 键、MySQL 唯一索引都存它，不存明文。
- **usage**：OpenAI 响应里的 Token 用量对象（prompt / completion / total）；拿不到时按字符估算并标记 `estimated`。
- **P95（最近秩法）**：把样本排序后取第 ⌈0.95×n⌉ 个值。比插值法简单，结果一定是样本中的真实值。
- **DeferredResult**：Spring MVC 的异步返回值载体：控制器先返回它，稍后由别的线程 `setResult`。

---

*ai-gateway · 互动式学习文档（单文件，离线可用） 代码取自仓库当前版本 · 生成于 2026-12-14*
