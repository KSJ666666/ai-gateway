#!/usr/bin/env python3
"""OpenAI SDK 兼容性检查：调用方只改 base_url 和 api_key，其余代码与直连厂商时完全一样。

需要安装 openai 包：  pip install openai
运行：                python scripts/sdk_compat_check.py [--base-url http://127.0.0.1:8090] [--key sk-test-0002]

项目一的客服中枢用 LangChain 的 init_chat_model(model_provider="openai") 调用大模型，
它底层就是这个 SDK；这里直接用 SDK 验证，结论对 LangChain 同样成立。
"""

import argparse
import os
import sys
import time

from openai import OpenAI, APIStatusError


def main():
    parser = argparse.ArgumentParser(description="verify the gateway with the official OpenAI SDK")
    parser.add_argument("--base-url", default=os.environ.get("GATEWAY_BASE_URL", "http://127.0.0.1:8090"))
    parser.add_argument("--key", default="sk-test-0002", help="smoke 配置档里的高限额 Key")
    parser.add_argument("--model", default="failover", help="smoke 配置档里的虚拟模型名")
    args = parser.parse_args()

    # 与直连厂商唯一的差别：base_url 指向网关，api_key 换成网关签发的 Key
    client = OpenAI(base_url=args.base_url + "/v1", api_key=args.key, max_retries=0)
    failures = []

    def check(title, ok, detail):
        print("[%s] %s  %s" % ("PASS" if ok else "FAIL", title, detail))
        if not ok:
            failures.append(title)

    models = [m.id for m in client.models.list().data]
    check("GET /v1/models", args.model in models, "%d models: %s" % (len(models), ",".join(models)))

    # 与 LangChain ChatOpenAI 默认会带的字段一致：temperature、max_tokens（SDK 新版叫 max_completion_tokens）
    started = time.perf_counter()
    reply = client.chat.completions.create(
        model=args.model,
        messages=[{"role": "system", "content": "你是电商客服"}, {"role": "user", "content": "你好"}],
        temperature=0.3,
        max_completion_tokens=64,
    )
    cost = (time.perf_counter() - started) * 1000
    check("非流式 chat.completions.create",
          reply.choices[0].message.content == "pong" and reply.usage.total_tokens == 8,
          "content=%r usage=%s in %dms" % (reply.choices[0].message.content, reply.usage.model_dump(), cost))

    started = time.perf_counter()
    first_ms = None
    pieces = []
    stream = client.chat.completions.create(model=args.model, messages=[{"role": "user", "content": "讲个笑话"}],
                                            stream=True, stream_options={"include_usage": True})
    for chunk in stream:
        if first_ms is None:
            first_ms = (time.perf_counter() - started) * 1000
        if chunk.choices:
            pieces.append(chunk.choices[0].delta.content or "")
        elif chunk.usage:
            pieces.append("[usage:%d]" % chunk.usage.total_tokens)
    check("流式 stream=True", "".join(pieces) == "tok0 tok1 tok2 tok3 tok4 [usage:8]",
          "pieces=%r first_chunk=%dms" % ("".join(pieces), first_ms or -1))

    try:
        client.chat.completions.create(model="no-such-model", messages=[{"role": "user", "content": "hi"}])
        check("未知模型 -> 404", False, "no error raised")
    except APIStatusError as e:
        # SDK 能按 OpenAI 的规则把网关的错误体解析成异常对象
        check("未知模型 -> 404", e.status_code == 404 and e.code == "model_not_found",
              "status=%s code=%s message=%s" % (e.status_code, e.code, e.message[:60]))

    try:
        client.chat.completions.create(model=args.model, messages=[{"role": "user", "content": "hi"}],
                                       extra_headers={"Authorization": "Bearer sk-not-issued"})
        check("错误 Key -> 401", False, "no error raised")
    except APIStatusError as e:
        check("错误 Key -> 401", e.status_code == 401 and e.code == "invalid_api_key",
              "status=%s code=%s" % (e.status_code, e.code))

    print("%d/%d checks passed" % (5 - len(failures), 5))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
