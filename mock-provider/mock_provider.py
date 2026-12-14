#!/usr/bin/env python3
"""模拟上游（OpenAI 兼容），只用 Python 标准库。

请求体里的 model 字段决定行为，所以一个进程、一条地址就能模拟各种供应商状态：

  ok          正常：非流式返回带 usage 的 JSON；流式返回 5 个数据块 + [DONE]
  slowfirst   5 秒后才发第一个数据块（用来触发网关的首字超时）
  slowchunks  每 200ms 一个数据块，共 100 个（用来验证"调用方断开后网关取消上游"）
  midfail     发 2 个数据块后直接关闭连接（首字之后的上游中断）
  err500 / err429 / badreq    对应状态码 + OpenAI 风格错误体；err429 带 Retry-After: 2
  其他        按 ok 处理

观测接口：
  GET /healthz  存活检查
  GET /stats    计数器：请求数、各模型的请求次数、流的中断次数、收到过的 Authorization 头

用法：
  python mock_provider.py [--host 127.0.0.1] [--port 8091]
"""

import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

USAGE = {"prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8}


class Stats:
    """线程安全的计数器，供验证脚本通过 /stats 读取。"""

    def __init__(self):
        self._lock = threading.Lock()
        self._reset()

    def _reset(self):
        self.requests_total = 0
        self.models = {}
        self.streams_started = 0
        self.streams_finished = 0
        self.streams_aborted = 0
        self.last_abort_after_chunks = None
        self.auth_headers = set()

    def request(self, model, auth):
        with self._lock:
            self.requests_total += 1
            self.models[model] = self.models.get(model, 0) + 1
            if auth:
                self.auth_headers.add(auth)

    def stream_started(self):
        with self._lock:
            self.streams_started += 1

    def stream_finished(self):
        with self._lock:
            self.streams_finished += 1

    def stream_aborted(self, chunks_sent):
        with self._lock:
            self.streams_aborted += 1
            self.last_abort_after_chunks = chunks_sent

    def snapshot(self):
        with self._lock:
            return {
                "requests_total": self.requests_total,
                "models": dict(self.models),
                "streams_started": self.streams_started,
                "streams_finished": self.streams_finished,
                "streams_aborted": self.streams_aborted,
                "last_abort_after_chunks": self.last_abort_after_chunks,
                "auth_headers": sorted(self.auth_headers),
            }


STATS = Stats()


def chunk(i):
    return {"id": "chatcmpl-mock", "object": "chat.completion.chunk",
            "choices": [{"index": 0, "delta": {"content": "tok%d " % i}, "finish_reason": None}]}


def completion():
    return {"id": "chatcmpl-mock", "object": "chat.completion",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": "pong"}, "finish_reason": "stop"}],
            "usage": dict(USAGE)}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "mock-provider/1.0"

    def log_message(self, fmt, *args):
        print("%s %s" % (time.strftime("%H:%M:%S"), fmt % args), flush=True)

    # ---- GET ----

    def do_GET(self):
        if self.path == "/healthz":
            self._json(200, {"status": "ok"})
        elif self.path == "/stats":
            self._json(200, STATS.snapshot())
        elif self.path == "/v1/models":
            self._json(200, {"object": "list", "data": [
                {"id": m, "object": "model", "owned_by": "mock"}
                for m in ("ok", "slowfirst", "slowchunks", "midfail")]})
        else:
            self._json(404, {"error": {"message": "not found: %s" % self.path, "type": "invalid_request_error"}})

    # ---- POST /v1/chat/completions ----

    def do_POST(self):
        if self.path not in ("/v1/chat/completions", "/v1/embeddings"):
            self._json(404, {"error": {"message": "not found: %s" % self.path, "type": "invalid_request_error"}})
            return
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length).decode("utf-8") if length else ""
        try:
            payload = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            payload = {}
        model = str(payload.get("model") or "unknown")
        stream = bool(payload.get("stream"))
        include_usage = bool((payload.get("stream_options") or {}).get("include_usage"))
        STATS.request(model, self.headers.get("Authorization"))
        self.log_message("POST %s model=%s stream=%s", self.path, model, stream)

        if self.path == "/v1/embeddings":
            # 向量化：model=ok / embed-ok 正常返回，其他 model 当作供应商故障
            if model in ("ok", "embed-ok"):
                self._json(200, {"object": "list", "model": model,
                                 "data": [{"object": "embedding", "index": 0, "embedding": [0.1, 0.2, 0.3]}],
                                 "usage": {"prompt_tokens": 5, "total_tokens": 5}})
            else:
                self._json(500, {"error": {"message": "mock embedding failure", "type": "server_error"}})
            return

        if model == "slowfirst":
            time.sleep(5)
            self._sse(5, 0.05, include_usage)
        elif model == "slowchunks":
            self._sse(100, 0.2, False)
        elif model == "midfail":
            self._sse(2, 0.05, False, terminate=True)
        elif model == "errframe":
            # 上游用 200 + 首帧 error 表示失败（部分厂商的习惯），网关应在提交前识别并切换供应商
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            self.wfile.write(b"data: {\"error\":{\"message\":\"mock stream error\",\"type\":\"server_error\",\"code\":\"server_error\"}}\n\n")
            self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        elif model == "err500":
            self._json(500, {"error": {"message": "mock internal error", "type": "server_error", "code": "server_error"}})
        elif model == "err429":
            self.send_response(429)
            self.send_header("Retry-After", "2")
            self._send_json_body({"error": {"message": "mock rate limit", "type": "rate_limit_error", "code": "rate_limit"}})
        elif model == "badreq":
            self._json(400, {"error": {"message": "mock says the request is invalid", "type": "invalid_request_error",
                                       "code": "invalid_request"}})
        elif stream:
            self._sse(5, 0.05, include_usage)
        else:
            self._json(200, completion())

    # ---- helpers ----

    def _sse(self, chunks, interval, with_usage, terminate=False):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        STATS.stream_started()
        sent = 0
        try:
            for i in range(chunks):
                self.wfile.write(("data: %s\n\n" % json.dumps(chunk(i))).encode("utf-8"))
                self.wfile.flush()
                sent += 1
                if interval:
                    time.sleep(interval)
            if terminate:
                # 模拟首字之后上游断开：不加 [DONE]，直接关连接
                self.close_connection = True
                return
            if with_usage:
                self.wfile.write(("data: %s\n\n" % json.dumps(
                    {"id": "chatcmpl-mock", "object": "chat.completion.chunk", "choices": [], "usage": USAGE})).encode("utf-8"))
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            STATS.stream_finished()
        except OSError:
            # 写失败说明调用方（网关）已经关闭连接
            STATS.stream_aborted(sent)

    def _json(self, status, body):
        self.send_response(status)
        self._send_json_body(body)

    def _send_json_body(self, body):
        data = json.dumps(body).encode("utf-8")
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def main():
    parser = argparse.ArgumentParser(description="OpenAI-compatible mock provider")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8091)
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    print("mock provider listening on http://%s:%d/v1" % (args.host, args.port), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
