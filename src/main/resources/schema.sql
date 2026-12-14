-- 调用方 Key 的登记表。Redis 是鉴权时的读路径（每次请求一次 HGETALL），这张表是 Redis 重启后的恢复来源：
-- 启动时把全部行加载回 Redis。只存 SHA-256 摘要，不存明文。
CREATE TABLE IF NOT EXISTS api_key (
    name         VARCHAR(64)  NOT NULL COMMENT '调用方标识，唯一',
    key_hash     CHAR(64)     NOT NULL COMMENT 'sha256(明文 key)，鉴权时用它查找',
    qps          DOUBLE       NOT NULL DEFAULT 10,
    enabled      TINYINT      NOT NULL DEFAULT 1,
    created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (name),
    UNIQUE KEY uk_key_hash (key_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- 用量明细表。由 Spring Boot 在启动时执行（schema.sql，可重复执行）。
-- 不建汇总表：聚合查询直接按明细 GROUP BY，当前数据量下足够；需要时再加。
-- 已有旧表时需手动补列：ALTER TABLE usage_record ADD COLUMN endpoint VARCHAR(16) NOT NULL DEFAULT 'chat' AFTER upstream_model;
CREATE TABLE IF NOT EXISTS usage_record (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id       VARCHAR(40)  NOT NULL,
    api_key_name     VARCHAR(64)  NOT NULL,
    virtual_model    VARCHAR(64)  NOT NULL,
    provider         VARCHAR(32)  NOT NULL,
    upstream_model   VARCHAR(64)  NOT NULL,
    -- chat = /v1/chat/completions；embeddings = /v1/embeddings
    endpoint         VARCHAR(16)  NOT NULL DEFAULT 'chat',
    stream           TINYINT      NOT NULL DEFAULT 0,
    -- success / failed / cancelled
    status           VARCHAR(16)  NOT NULL,
    http_status      INT          NOT NULL,
    prompt_tokens    INT          NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    total_tokens     INT          NOT NULL DEFAULT 0,
    -- provider = 供应商返回的 usage；estimated = 供应商未返回，按字符估算；none = 失败或已取消且无法估算
    usage_source     VARCHAR(16)  NOT NULL,
    -- 首字延迟（毫秒），仅流式且成功收到第一个数据块时有值
    first_token_ms   INT          NULL,
    duration_ms      INT          NOT NULL DEFAULT 0,
    error_code       VARCHAR(32)  NULL,
    created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_key_time (api_key_name, created_at),
    KEY idx_time (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
