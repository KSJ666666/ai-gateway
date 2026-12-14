#!/usr/bin/env python3
"""网关端到端验证脚本，只用 Python 标准库。

前提：网关以 smoke 配置档启动（--spring.profiles.active=lite,smoke），模拟上游已在运行：
    python mock-provider/mock_provider.py
    java -jar target/ai-gateway-0.1.0.jar --spring.profiles.active=lite,smoke
    python scripts/verify_gateway.py

每一项检查对应开发文档"验证要点"里的一条验收标准；任何一项失败，脚本以非零状态退出。
"""

import argparse
import json
import os
import socket
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from urllib.parse import urlparse

CHAT = "/v1/chat/completions"
# 这些状态码在进入中继之前就返回了，不会被用量统计记录
PRE_RELAY = {401, 403, 404, 429}


class Response:
    def __init__(self, status, headers, raw):
        self.status = status
        self.headers = headers
        self.text = raw.decode("utf-8", "replace")

    def json(self):
        return json.loads(self.text) if self.text else {}


class Stream:
    """一次流式请求。events() 逐条产出 data 负载；close() 由调用方主动断开。"""

    def __init__(self, host, port, path, body, headers, timeout):
        self.conn = HTTPConnection(host, port, timeout=timeout)
        payload = json.dumps(body)
        hdrs = {"Content-Type": "application/json", "Accept": "text/event-stream"}
        hdrs.update(headers or {})
        self.started = time.perf_counter()
        self.conn.request("POST", path, body=payload, headers=hdrs)
        self.resp = self.conn.getresponse()
        self.status = self.resp.status
        self.headers = {k.lower(): v for k, v in self.resp.getheaders()}
        self.first_ms = None
        self.total_ms = None

    def events(self):
        while True:
            line = self.resp.readline()
            if not line:
                self.total_ms = (time.perf_counter() - self.started) * 1000
                return
            text = line.decode("utf-8", "replace").rstrip("\r\n")
            if not text or text.startswith(":"):
                continue  # 空行或心跳注释
            if self.first_ms is None:
                self.first_ms = (time.perf_counter() - self.started) * 1000
            yield text[5:].lstrip() if text.startswith("data:") else text

    def read_all(self):
        events = list(self.events())
        self.close()
        return events

    def close(self):
        try:
            self.resp.close()
        except Exception:
            pass
        try:
            # 先 shutdown 再 close：内核会对后续到达的数据直接回 RST，服务端下一次写就会感知到断开
            if self.conn.sock:
                self.conn.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.conn.close()


class Context:
    def __init__(self, args):
        url = urlparse(args.base_url)
        self.host, self.port = url.hostname, url.port or 80
        self.mock = urlparse(args.mock_url)
        self.key, self.wide_key, self.admin_token = args.key, args.wide_key, args.admin_token
        self.tester10_key, self.bench_key = args.tester10_key, args.bench_key
        self.relay_calls = 0

    # ---- 网关 ----

    def request(self, method, path, body=None, headers=None, timeout=30):
        conn = HTTPConnection(self.host, self.port, timeout=timeout)
        payload = None if body is None else (body if isinstance(body, str) else json.dumps(body))
        hdrs = {"Content-Type": "application/json"} if payload is not None else {}
        hdrs.update(headers or {})
        try:
            conn.request(method, path, body=payload, headers=hdrs)
            resp = conn.getresponse()
            raw = resp.read()
            return Response(resp.status, {k.lower(): v for k, v in resp.getheaders()}, raw)
        finally:
            conn.close()

    def chat(self, model, key=None, stream=False, auth=True):
        headers = bearer(key or self.wide_key) if auth else {}
        r = self.request("POST", CHAT, chat_body(model, stream), headers)
        if r.status not in PRE_RELAY:
            self.relay_calls += 1
        return r

    def open_stream(self, model, key=None):
        s = Stream(self.host, self.port, CHAT, chat_body(model, True), bearer(key or self.wide_key), timeout=30)
        if s.status not in PRE_RELAY:
            self.relay_calls += 1
        return s

    # ---- 模拟上游 ----

    def mock_stats(self):
        conn = HTTPConnection(self.mock.hostname, self.mock.port or 80, timeout=10)
        try:
            conn.request("GET", "/stats")
            resp = conn.getresponse()
            return json.loads(resp.read().decode("utf-8"))
        finally:
            conn.close()


def chat_body(model, stream):
    return {"model": model, "stream": stream, "messages": [{"role": "user", "content": "hello " + uuid.uuid4().hex[:8]}]}


def bearer(key):
    return {"Authorization": "Bearer " + key}


def error_code(r):
    return r.json().get("error", {}).get("code")


# ---------------- 检查项 ----------------


def check_health(ctx):
    r = ctx.request("GET", "/actuator/health")
    return r.status == 200 and r.json().get("status") == "UP", "GET /actuator/health -> %s %s" % (r.status, r.text[:60])


def check_auth(ctx):
    missing = ctx.chat("ok", auth=False)
    wrong = ctx.chat("ok", key="sk-not-issued")
    ok = missing.status == 401 and error_code(missing) == "invalid_api_key" and wrong.status == 401
    return ok, "missing key -> %s (%s), wrong key -> %s" % (missing.status, error_code(missing), wrong.status)


def check_models(ctx):
    r = ctx.request("GET", "/v1/models", headers=bearer(ctx.wide_key))
    ids = [m.get("id") for m in r.json().get("data", [])] if r.status == 200 else []
    return r.status == 200 and {"ok", "failover"} <= set(ids), "GET /v1/models -> %s, %d models: %s" % (r.status, len(ids), ",".join(ids))


def check_passthrough_and_rewrite(ctx):
    before = ctx.mock_stats()["models"]
    r = ctx.chat("failover")
    after = ctx.mock_stats()["models"]
    body = r.json()
    content = body.get("choices", [{}])[0].get("message", {}).get("content")
    ok = (r.status == 200 and content == "pong" and body.get("usage", {}).get("total_tokens") == 8
          and r.headers.get("x-gateway-provider") == "mock" and bool(r.headers.get("x-request-id"))
          and after.get("ok", 0) == before.get("ok", 0) + 1 and after.get("failover") is None)
    return ok, "status=%s content=%s usage.total_tokens=%s provider=%s requestId=%s upstream models: ok+1=%s failover seen=%s" % (
        r.status, content, body.get("usage", {}).get("total_tokens"), r.headers.get("x-gateway-provider"),
        r.headers.get("x-request-id", "")[:8], after.get("ok", 0) == before.get("ok", 0) + 1, "failover" in after)


def check_key_not_leaked(ctx):
    seen = ctx.mock_stats()["auth_headers"]
    leaked = [h for h in seen if ctx.wide_key in h or ctx.key in h]
    ok = "Bearer mock-key" in seen and not leaked
    return ok, "upstream saw Authorization headers %s; caller keys leaked: %s" % (seen, bool(leaked))


def check_stream(ctx):
    s = ctx.open_stream("ok")
    events = s.read_all()
    provider = s.headers.get("x-gateway-provider")
    ok = (s.status == 200 and len(events) >= 6 and events[-1] == "[DONE]"
          and all(e.startswith("{") for e in events[:-1]) and any('"usage"' in e for e in events)
          and provider == "mock")
    return ok, "status=%s events=%d first_token=%dms total=%dms usage_frame=%s provider_header=%s" % (
        s.status, len(events), s.first_ms or -1, s.total_ms or -1, any('"usage"' in e for e in events), provider)


def check_first_token_timeout(ctx):
    before = ctx.mock_stats()["models"].get("slowfirst", 0)
    s = ctx.open_stream("ft-timeout")
    events = s.read_all()
    slowfirst_hits = ctx.mock_stats()["models"].get("slowfirst", 0) - before
    done = s.status == 200 and bool(events) and events[-1] == "[DONE]"
    if slowfirst_hits == 1:
        # 冷启动：首选候选被打到，等待 1500ms 首字超时后切换，第二候选完成
        ok = done and 1400 <= (s.total_ms or 0) < 4000
        return ok, "slowfirst hit, abandoned after its first-token timeout, second candidate finished in %dms, [DONE]=%s" % (
            s.total_ms or -1, done)
    # 同一网关进程上重复运行：首选候选的熔断器可能已经打开（3 次失败后保持 60 秒），此时应被直接跳过
    ok = done and slowfirst_hits == 0 and (s.total_ms or 0) < 1000
    return ok, "first candidate skipped (breaker OPEN from previous runs), second candidate finished in %dms, [DONE]=%s" % (
        s.total_ms or -1, done)


def check_4xx_passthrough(ctx):
    before = ctx.mock_stats()["models"]
    r = ctx.chat("badreq-first")
    after = ctx.mock_stats()["models"]
    ok = (r.status == 400 and "mock says the request is invalid" in r.text
          and after.get("ok", 0) == before.get("ok", 0) and after.get("badreq", 0) == before.get("badreq", 0) + 1)
    return ok, "status=%s body_has_upstream_message=%s second_attempt=%s" % (
        r.status, "mock says the request is invalid" in r.text, after.get("ok", 0) != before.get("ok", 0))


def check_429_failover(ctx):
    before = ctx.mock_stats()["models"]
    r = ctx.chat("err429-first")
    after = ctx.mock_stats()["models"]
    served = r.status == 200 and r.headers.get("x-gateway-provider") == "mock"
    if after.get("err429", 0) == before.get("err429", 0) + 1:
        ok = served and after.get("ok", 0) == before.get("ok", 0) + 1
    else:
        # 同一网关进程上重复运行时，首选候选的熔断器可能已打开：应被直接跳过，由第二候选服务
        ok = served and after.get("err429", 0) == before.get("err429", 0) and after.get("ok", 0) == before.get("ok", 0) + 1
    return ok, "upstream 429 -> gateway %s via provider %s (err429 hits %d, second candidate hits %d)" % (
        r.status, r.headers.get("x-gateway-provider"), after.get("err429", 0) - before.get("err429", 0),
        after.get("ok", 0) - before.get("ok", 0))


def check_500_failover(ctx):
    r = ctx.chat("err500-first")
    return r.status == 200 and r.headers.get("x-gateway-provider") == "mock", "upstream 500 -> gateway %s via provider %s" % (
        r.status, r.headers.get("x-gateway-provider"))


def check_all_down(ctx):
    sync = ctx.chat("all-down")
    streaming = ctx.chat("all-down", stream=True)
    code = error_code(sync)
    request_id = sync.json().get("error", {}).get("request_id")
    ok = (sync.status == 502 and streaming.status == 502 and code == "upstream_unavailable"
          and error_code(streaming) == "upstream_unavailable" and bool(request_id))
    return ok, "sync=%s stream=%s code=%s request_id=%s" % (sync.status, streaming.status, code, request_id)


def check_midfail(ctx):
    s = ctx.open_stream("midfail")
    events = s.read_all()
    ok = s.status == 200 and len(events) == 3 and "stream_interrupted" in events[-1]
    return ok, "events=%d last_event=%s" % (len(events), events[-1][:70] if events else None)


def check_client_cancel(ctx):
    before = ctx.mock_stats()["streams_aborted"]
    s = ctx.open_stream("slowchunks")
    it = s.events()
    for _ in range(3):
        next(it)
    closed_at = time.perf_counter()
    s.close()
    deadline = closed_at + 5
    aborted = before
    while time.perf_counter() < deadline:
        aborted = ctx.mock_stats()["streams_aborted"]
        if aborted > before:
            break
        time.sleep(0.05)
    detect_ms = (time.perf_counter() - closed_at) * 1000
    ok = aborted > before and detect_ms < 2000
    return ok, "upstream noticed the gateway closing %dms after the caller left (aborted=%d)" % (detect_ms, aborted - before)


def check_issue_key(ctx):
    name = "verify-%d" % int(time.time())
    r = ctx.request("POST", "/admin/api-keys", {"name": name, "qps": 10}, {"X-Admin-Token": ctx.admin_token})
    key = r.json().get("key", "")
    used = ctx.chat("ok", key=key) if key else None
    listing = ctx.request("GET", "/admin/api-keys", headers={"X-Admin-Token": ctx.admin_token})
    names = [item.get("name") for item in listing.json()] if listing.status == 200 else []
    denied = ctx.request("GET", "/admin/api-keys")
    ok = (r.status == 200 and key.startswith("sk-") and len(key) >= 32 and used is not None and used.status == 200
          and name in names and not any("key" in item for item in listing.json()) and denied.status == 403)
    return ok, "issued %s..., call with it -> %s, listed=%s, plaintext_in_listing=%s, no_admin_token -> %s" % (
        key[:6], used.status if used else None, name in names,
        any("key" in item for item in listing.json()) if listing.status == 200 else None, denied.status)


def usage_sums(items):
    """(请求数, 成功数, Token 总数)。"""
    return (sum(i.get("requests", 0) for i in items),
            sum(i.get("success_requests", 0) for i in items),
            sum(i.get("total_tokens", 0) for i in items))


def fetch_usage(ctx, admin_token, api_key=None):
    path = "/usage?from=%s&to=%s" % (
        time.strftime("%Y-%m-%d", time.localtime(time.time() - 86400)), time.strftime("%Y-%m-%d"))
    if api_key:
        path += "&apiKey=" + api_key
    r = ctx.request("GET", path, headers={} if admin_token is None else {"X-Admin-Token": admin_token})
    items = r.json().get("items", []) if r.status == 200 else []
    return r, items, sum(i.get("requests", 0) for i in items)


def check_usage(ctx):
    # 用量是异步批量写入的：等连续两次读数相同，再核对"一条请求恰好记录一次"
    items, total, report, same = [], 0, None, 0
    deadline = time.time() + 8
    while time.time() < deadline:
        report, items, read = fetch_usage(ctx, ctx.admin_token)
        same = same + 1 if read == total else 0
        total = read
        if total - ctx.baseline >= ctx.relay_calls and same >= 1:
            break
        time.sleep(0.25)
    recorded = total - ctx.baseline
    tokens = sum(i.get("total_tokens", 0) for i in items)
    failed = sum(i.get("requests", 0) - i.get("success_requests", 0) for i in items)
    denied, _, _ = fetch_usage(ctx, None)
    fields_ok = bool(items) and all(
        "api_key_name" in i and "prompt_tokens" in i and "avg_first_token_ms" in i and i.get("provider") for i in items)
    ok = (report.status == 200 and recorded == ctx.relay_calls and tokens > 0 and failed >= 1
          and fields_ok and denied.status == 403)
    detail = "status=%s recorded=%d (relay calls=%d, baseline=%d) tokens=%d failed=%d snake_case_fields=%s no_admin_token=%s" % (
        report.status, recorded, ctx.relay_calls, ctx.baseline, tokens, failed, fields_ok, denied.status)
    detail += "\n      " + "\n      ".join(
        "%(day)s key=%(api_key_name)s model=%(virtual_model)s provider=%(provider)s requests=%(requests)s ok=%(success_requests)s tokens=%(total_tokens)s" % i
        for i in items)
    return ok, detail


def check_rate_limit(ctx):
    def one(_):
        return ctx.chat("ok", key=ctx.key)

    with ThreadPoolExecutor(30) as pool:
        results = list(pool.map(one, range(30)))
    ok200 = [r for r in results if r.status == 200]
    limited = [r for r in results if r.status == 429]
    ok = (5 <= len(ok200) <= 10 and len(limited) >= 1 and len(ok200) + len(limited) == 30
          and all(r.headers.get("retry-after") == "1" for r in limited))
    return ok, "5 QPS key, 30 concurrent: allowed=%d limited=%d other=%d Retry-After=%s" % (
        len(ok200), len(limited), 30 - len(ok200) - len(limited),
        ",".join(sorted({r.headers.get("retry-after", "-") for r in limited})))


def check_rate_limit_acceptance(ctx):
    """验收标准：限 10 QPS 时，50 并发突发的 200 响应数不超过 11。"""
    def one(_):
        return ctx.chat("ok", key=ctx.tester10_key)

    with ThreadPoolExecutor(50) as pool:
        results = list(pool.map(one, range(50)))
    ok200 = [r for r in results if r.status == 200]
    limited = [r for r in results if r.status == 429]
    ok = 10 <= len(ok200) <= 11 and len(ok200) + len(limited) == 50
    return ok, "10 QPS key, 50 concurrent burst: allowed=%d (limit 11) limited=%d other=%d" % (
        len(ok200), len(limited), 50 - len(ok200) - len(limited))


def check_token_reconciliation(ctx):
    """验收标准：100 次请求后记录的 Token 总数与供应商返回一致。模拟上游每次固定返回 8 个 Token。"""
    _, items, _ = fetch_usage(ctx, ctx.admin_token, api_key="bench")
    base = usage_sums(items)
    latencies = []
    lock = threading.Lock()

    def one(_):
        started = time.perf_counter()
        r = ctx.chat("ok", key=ctx.bench_key)
        ms = (time.perf_counter() - started) * 1000
        with lock:
            latencies.append((r.status, ms))

    with ThreadPoolExecutor(20) as pool:
        list(pool.map(one, range(100)))
    good = sorted(ms for status, ms in latencies if status == 200)
    if not good:
        return False, "no successful request among 100: %s" % latencies[:3]
    p50 = good[len(good) // 2]
    p99 = good[min(len(good) - 1, int(len(good) * 0.99))]
    # 用量是异步批量写入的，等这一批 100 条全部落下来再对账
    delta = (0, 0, 0)
    deadline = time.time() + 8
    while time.time() < deadline:
        _, items, _ = fetch_usage(ctx, ctx.admin_token, api_key="bench")
        delta = tuple(a - b for a, b in zip(usage_sums(items), base))
        if delta[0] >= 100:
            break
        time.sleep(0.25)
    ok = len(good) == 100 and tuple(delta) == (100, 100, 800)
    return ok, "100 requests, 20 concurrent: http200=%d recorded=%d success=%d tokens=%d (expected 100/100/800) P50=%dms P99=%dms" % (
        len(good), delta[0], delta[1], delta[2], p50, p99)


def check_circuit_breaker(ctx):
    # 单一候选、首字超时且没有其他候选：网关按设计返回 504；熔断打开后候选被跳过：返回 502
    before = ctx.mock_stats()["models"].get("slowfirst", 0)
    runs = []
    for _ in range(4):
        s = ctx.open_stream("cb-slow")
        s.read_all()
        runs.append((s.status, s.total_ms or 0))
    upstream_hits = ctx.mock_stats()["models"].get("slowfirst", 0) - before
    # 慢调用 = 真正打到上游并等到首字超时（504）；快调用 = 被熔断器直接拒绝（502），不触达上游
    slow = [i for i, (status, ms) in enumerate(runs) if status == 504 and ms >= 1400]
    fast = [i for i, (status, ms) in enumerate(runs) if status == 502 and ms < 700]
    # 不变式：每次慢调用恰好对应一次上游请求；快调用一次都不触达上游；熔断一旦打开就不再恢复（本轮内）
    ok = (upstream_hits == len(slow) and len(slow) + len(fast) == 4 and fast == list(range(len(slow), 4)))
    return ok, "%d call(s) reached upstream and timed out -> %s in %s ms; %d rejected by the open breaker -> %s in %s ms; upstream hits %d" % (
        len(slow), [runs[i][0] for i in slow], [int(runs[i][1]) for i in slow],
        len(fast), [runs[i][0] for i in fast], [int(runs[i][1]) for i in fast], upstream_hits)


def check_embeddings(ctx):
    """POST /v1/embeddings：透传上游返回，并把 prompt-only 的 usage 记入用量。"""
    r = ctx.request("POST", "/v1/embeddings", {"model": "embed-ok", "input": "hello"}, bearer(ctx.wide_key))
    ctx.relay_calls += 1
    data = r.json().get("data") if r.status == 200 else None
    denied = ctx.request("POST", "/v1/embeddings", {"model": "embed-ok", "input": "hello"})
    bad = ctx.request("POST", "/v1/embeddings", {"model": "embed-ok"}, bearer(ctx.wide_key))
    ok = (r.status == 200 and bool(data) and "embedding" in data[0] and denied.status == 401 and bad.status == 400)
    return ok, "status=%s vectors=%s no_key=%s missing_input=%s" % (
        r.status, len(data) if data else None, denied.status, bad.status)


def check_error_frame(ctx):
    """首选供应商 200 + 首帧 error：网关应在提交前识别、取消上游并切换到第二候选，调用方只看到正常内容。"""
    s = ctx.open_stream("errframe-first")
    events = s.read_all()
    leaked = [e for e in events if e.startswith("{") and '"error"' in e]
    ok = (s.status == 200 and events and not leaked and any("content" in e for e in events))
    return ok, "status=%s frames=%d error_frames_leaked=%d" % (s.status, len(events), len(leaked))


def check_key_lifecycle(ctx):
    """签发 → 改限额 → 停用（401）→ 启用（200）→ 吊销（401）。"""
    name = "verify-lc-%d" % int(time.time())
    admin = {"X-Admin-Token": ctx.admin_token}
    issued = ctx.request("POST", "/admin/api-keys", {"name": name, "qps": 10}, admin)
    key = issued.json().get("key", "")
    duplicate = ctx.request("POST", "/admin/api-keys", {"name": name, "qps": 10}, admin)
    limited = ctx.request("PATCH", "/admin/api-keys/" + name, {"qps": 100}, admin)
    disabled = ctx.request("PATCH", "/admin/api-keys/" + name, {"enabled": False}, admin)
    rejected = ctx.chat("ok", key=key)
    enabled = ctx.request("PATCH", "/admin/api-keys/" + name, {"enabled": True}, admin)
    allowed = ctx.chat("ok", key=key)
    revoked = ctx.request("DELETE", "/admin/api-keys/" + name, headers=admin)
    gone = ctx.chat("ok", key=key)
    listing = ctx.request("GET", "/admin/api-keys", headers=admin)
    missing = ctx.request("PATCH", "/admin/api-keys/no-such-key", {"enabled": True}, admin)
    names = [i.get("name") for i in listing.json()] if listing.status == 200 else []
    ok = (issued.status == 200 and duplicate.status == 400 and limited.status == 200 and limited.json().get("qps") == 100
          and disabled.status == 200 and rejected.status == 401 and enabled.status == 200 and allowed.status == 200
          and revoked.status == 204 and gone.status == 401 and name not in names and missing.status == 400)
    return ok, "issued=%s duplicate=%s patch_qps=%s disabled=%s->%s enabled=%s->%s revoked=%s->%s still_listed=%s patch_missing=%s" % (
        issued.status, duplicate.status, limited.json().get("qps"), disabled.status, rejected.status,
        enabled.status, allowed.status, revoked.status, gone.status, name in names, missing.status)


def check_circuit_breaker_admin(ctx):
    """上一个用例已把 mock-cb 打开：管理接口应看到 OPEN，reset 后 CLOSED，force-open 后再次 OPEN。"""
    admin = {"X-Admin-Token": ctx.admin_token}

    def state():
        r = ctx.request("GET", "/admin/circuit-breakers", headers=admin)
        return r.status, {i.get("provider"): i.get("state") for i in r.json()} if r.status == 200 else {}

    status, before = state()
    reset = ctx.request("POST", "/admin/circuit-breakers/mock-cb/reset", headers=admin)
    _, after_reset = state()
    forced = ctx.request("POST", "/admin/circuit-breakers/mock-cb/force-open", headers=admin)
    _, after_force = state()
    ctx.request("POST", "/admin/circuit-breakers/mock-cb/reset", headers=admin)
    unknown = ctx.request("POST", "/admin/circuit-breakers/nope/reset", headers=admin)
    denied = ctx.request("GET", "/admin/circuit-breakers")
    ok = (status == 200 and before.get("mock-cb") in ("OPEN", "HALF_OPEN") and reset.status == 200
          and after_reset.get("mock-cb") == "CLOSED" and forced.status == 200
          and after_force.get("mock-cb") in ("FORCED_OPEN", "OPEN")
          and unknown.status == 400 and denied.status == 403)
    return ok, "list=%s before=%s reset->%s force_open->%s unknown=%s no_admin_token=%s" % (
        status, before.get("mock-cb"), after_reset.get("mock-cb"), after_force.get("mock-cb"), unknown.status, denied.status)


def check_prometheus(ctx):
    """/actuator/prometheus：自定义请求计数、首字延迟、用量丢弃三类指标都要出现。"""
    r = ctx.request("GET", "/actuator/prometheus")
    text = r.text
    names = ("gateway_requests_total", "gateway_first_token_seconds", "gateway_usage_dropped_total")
    found = [n for n in names if n in text]
    ok = r.status == 200 and len(found) == 3 and 'endpoint="chat"' in text and 'endpoint="embeddings"' in text
    return ok, "status=%s metrics=%s chat_series=%s embeddings_series=%s" % (
        r.status, found, 'endpoint="chat"' in text, 'endpoint="embeddings"' in text)


CHECKS = [
    ("健康检查", check_health),
    ("鉴权：缺少/错误的 Key 返回 401", check_auth),
    ("模型列表 GET /v1/models", check_models),
    ("非流式透传 + 模型名改写 + 首选不可用时转移", check_passthrough_and_rewrite),
    ("调用方 Key 不会泄漏到上游", check_key_not_leaked),
    ("流式逐块透传 + usage 帧", check_stream),
    ("首字超时后切换供应商", check_first_token_timeout),
    ("上游 4xx 原样透传、不转移", check_4xx_passthrough),
    ("上游 429 触发转移", check_429_failover),
    ("上游 500 触发转移", check_500_failover),
    ("流式首帧 error：提交前切换供应商", check_error_frame),
    ("全部供应商失败：结构化 502", check_all_down),
    ("流式首字后中断：以错误事件结束", check_midfail),
    ("调用方断开后取消上游", check_client_cancel),
    ("向量化 POST /v1/embeddings", check_embeddings),
    ("签发 Key 并调用", check_issue_key),
    ("Key 改限额 / 停用 / 启用 / 吊销", check_key_lifecycle),
    ("用量聚合 GET /usage", check_usage),
    ("按 Key 限流", check_rate_limit),
    ("限 10 QPS：50 并发突发不超过 11 个 200", check_rate_limit_acceptance),
    ("100 次请求的 Token 对账与延迟", check_token_reconciliation),
    ("熔断器打开后快速失败", check_circuit_breaker),
    ("熔断器管理接口：查看 / 重置 / 强制打开", check_circuit_breaker_admin),
    ("Prometheus 指标端点", check_prometheus),
]


def main():
    parser = argparse.ArgumentParser(description="ai-gateway end-to-end verification (smoke profile)")
    parser.add_argument("--base-url", default=os.environ.get("GATEWAY_BASE_URL", "http://127.0.0.1:8090"))
    parser.add_argument("--mock-url", default=os.environ.get("MOCK_BASE_URL", "http://127.0.0.1:8091/v1"))
    parser.add_argument("--key", default="sk-test-0001", help="QPS=5 的 Key（限流用例）")
    parser.add_argument("--wide-key", default="sk-test-0002", help="高限额 Key（其余用例）")
    parser.add_argument("--tester10-key", default="sk-test-0003", help="QPS=10 的 Key（限流验收示例）")
    parser.add_argument("--bench-key", default="sk-test-0004", help="Token 对账用例专用 Key")
    parser.add_argument("--admin-token", default=os.environ.get("GATEWAY_ADMIN_TOKEN", "admin-change-me"))
    args = parser.parse_args()
    ctx = Context(args)

    print("gateway=%s  mock=%s" % (args.base_url, args.mock_url))
    failures, started = [], time.perf_counter()
    # 同一网关进程可以重复运行脚本：用量用例只核对"本轮新增"的记录
    ctx.baseline = fetch_usage(ctx, ctx.admin_token)[2]
    for title, check in CHECKS:
        began = time.perf_counter()
        try:
            ok, detail = check(ctx)
        except Exception as e:  # 单项异常不应中断整轮验证
            ok, detail = False, "%s: %s" % (type(e).__name__, e)
        cost = (time.perf_counter() - began) * 1000
        print("[%s] %-34s %5dms  %s" % ("PASS" if ok else "FAIL", title, cost, detail))
        if not ok:
            failures.append(title)
    total = (time.perf_counter() - started) * 1000
    print("-" * 100)
    print("%d/%d checks passed in %dms" % (len(CHECKS) - len(failures), len(CHECKS), total))
    if failures:
        print("failed: " + "; ".join(failures))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
