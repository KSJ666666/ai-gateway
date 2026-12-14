package cn.ksj.gateway.auth;

import cn.ksj.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * API Key 的存储，两份：
 *
 * <pre>
 * Redis   {prefix}:apikey:{sha256(明文)} → Hash(name / qps / enabled / created_at)   鉴权读路径，每次请求一次 HGETALL
 * MySQL   api_key(name PK, key_hash UNIQUE, qps, enabled, created_at)                恢复来源，Redis 重启后由它加载回来
 * </pre>
 *
 * 为什么只存 SHA-256 摘要而不是加密明文：Key 是 256 位的随机数，没有可被字典攻击的低熵空间，
 * 摘要足以完成"校验"这一唯一用途；数据库或 Redis 泄露时，拿不到任何可用的明文 Key。
 *
 * <p>lite 配置档没有 MySQL：此时 Key 只在 Redis 里，管理接口签发的 Key 会随 Redis 重启丢失，
 * 配置文件预置的 Key 会在下次启动时重新写入。
 */
@Component
public class ApiKeyStore {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyStore.class);

    private static final String UPSERT = """
            INSERT INTO api_key (name, key_hash, qps, enabled, created_at)
            VALUES (?, ?, ?, 1, NOW(3))
            ON DUPLICATE KEY UPDATE key_hash = VALUES(key_hash), qps = VALUES(qps), enabled = 1
            """;
    private static final String UPDATE = "UPDATE api_key SET qps = ?, enabled = ? WHERE name = ?";
    private static final String DELETE = "DELETE FROM api_key WHERE name = ?";
    private static final String LOAD_ALL = "SELECT name, key_hash, qps, enabled, created_at FROM api_key ORDER BY name";

    private final StringRedisTemplate redis;
    private final String prefix;
    private final GatewayProperties properties;
    private final ObjectProvider<JdbcTemplate> jdbcProvider;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyStore(StringRedisTemplate redis, GatewayProperties properties, ObjectProvider<JdbcTemplate> jdbcProvider) {
        this.redis = redis;
        this.properties = properties;
        this.prefix = properties.getKeyPrefix() + ":apikey:";
        this.jdbcProvider = jdbcProvider;
    }

    private JdbcTemplate jdbc() {
        return jdbcProvider.getIfAvailable();
    }

    /**
     * 启动时同步两份存储：先把配置文件里预置的 Key 写入 Redis（有 MySQL 时同时登记），再把 MySQL 里的全部 Key
     * 加载回 Redis —— 这一步让管理接口签发的 Key 在 Redis 重启后仍然有效。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void seedConfiguredKeys() {
        int count = 0;
        for (GatewayProperties.ApiKeyConfig config : properties.getApiKeys()) {
            if (config.getKey() == null || config.getKey().isBlank()) {
                log.warn("api key '{}' has no key value, skipped", config.getName());
                continue;
            }
            save(config.getName(), config.getKey(), config.getQps());
            count++;
        }
        log.info("seeded {} configured api key(s) into redis", count);
        JdbcTemplate jdbc = jdbc();
        if (jdbc != null) {
            List<ApiKeyRecord> restored = jdbc.query(LOAD_ALL, (rs, i) -> fromRow(
                    rs.getString("name"), rs.getString("key_hash"), rs.getDouble("qps"), rs.getInt("enabled") == 1,
                    rs.getTimestamp("created_at").toInstant()));
            for (ApiKeyRecord record : restored) {
                writeToRedis(record);
            }
            log.info("restored {} api key(s) from mysql into redis", restored.size());
        }
    }

    /** 保存或覆盖一个 Key：Redis 立即可用，有 MySQL 时同步登记。 */
    public ApiKeyRecord save(String name, String rawKey, double qps) {
        String digest = digest(rawKey);
        ApiKeyRecord record = new ApiKeyRecord(name, qps, digest, true, Instant.now());
        writeToRedis(record);
        JdbcTemplate jdbc = jdbc();
        if (jdbc != null) {
            jdbc.update(UPSERT, name, digest, qps);
        }
        return record;
    }

    /** 签发一个新 Key：明文只在这个方法的返回值里出现一次。 */
    public IssuedApiKey issue(String name, double qps) {
        if (findByName(name).isPresent()) {
            throw cn.ksj.gateway.error.GatewayException.badRequest("An API key named '" + name + "' already exists.");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String rawKey = "sk-" + HexFormat.of().formatHex(bytes);
        ApiKeyRecord saved = save(name, rawKey, qps);
        return new IssuedApiKey(saved, rawKey);
    }

    /** 用明文 Key 查找调用方。停用的 Key 与不存在的 Key 同样返回 empty。 */
    public Optional<ApiKeyRecord> find(String rawKey) {
        Map<Object, Object> hash = redis.opsForHash().entries(prefix + digest(rawKey));
        if (hash.isEmpty() || !"1".equals(String.valueOf(hash.get("enabled")))) {
            return Optional.empty();
        }
        return Optional.of(fromHash(hash, digest(rawKey)));
    }

    /** 按名称查找。有 MySQL 走主键查询；没有则 SCAN Redis。 */
    public Optional<ApiKeyRecord> findByName(String name) {
        JdbcTemplate jdbc = jdbc();
        if (jdbc != null) {
            List<ApiKeyRecord> rows = jdbc.query("SELECT name, key_hash, qps, enabled, created_at FROM api_key WHERE name = ?",
                    (rs, i) -> fromRow(rs.getString("name"), rs.getString("key_hash"), rs.getDouble("qps"),
                            rs.getInt("enabled") == 1, rs.getTimestamp("created_at").toInstant()), name);
            return rows.stream().findFirst();
        }
        return scanByName(name);
    }

    /** 修改限额或启停。两份存储同时更新；返回更新后的记录，不存在返回 empty。 */
    public Optional<ApiKeyRecord> update(String name, Double qps, Boolean enabled) {
        Optional<ApiKeyRecord> existing = findByName(name);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        ApiKeyRecord before = existing.get();
        ApiKeyRecord updated = new ApiKeyRecord(name,
                qps == null ? before.qps() : qps,
                before.digest(),
                enabled == null ? before.enabled() : enabled,
                before.createdAt());
        writeToRedis(updated);
        JdbcTemplate jdbc = jdbc();
        if (jdbc != null) {
            jdbc.update(UPDATE, updated.qps(), updated.enabled() ? 1 : 0, name);
        }
        return Optional.of(updated);
    }

    /** 吊销：两份存储都删除，之后这个 Key 等于从未存在。 */
    public boolean revoke(String name) {
        Optional<ApiKeyRecord> existing = findByName(name);
        if (existing.isEmpty()) {
            return false;
        }
        redis.delete(prefix + existing.get().digest());
        JdbcTemplate jdbc = jdbc();
        if (jdbc != null) {
            jdbc.update(DELETE, name);
        }
        return true;
    }

    /** 列出全部 Key（含已停用的），不含摘要，更不含明文。 */
    public List<ApiKeyRecord> list() {
        JdbcTemplate jdbc = jdbc();
        List<ApiKeyRecord> result = new ArrayList<>();
        if (jdbc != null) {
            result.addAll(jdbc.query(LOAD_ALL, (rs, i) -> fromRow(
                    rs.getString("name"), rs.getString("key_hash"), rs.getDouble("qps"), rs.getInt("enabled") == 1,
                    rs.getTimestamp("created_at").toInstant())));
        } else {
            // 不用 KEYS：它会阻塞 Redis 单线程遍历整个键空间，Key 一多就是一次全服卡顿
            try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(prefix + "*").count(200).build())) {
                while (cursor.hasNext()) {
                    String key = cursor.next();
                    Map<Object, Object> hash = redis.opsForHash().entries(key);
                    if (!hash.isEmpty()) {
                        result.add(fromHash(hash, key.substring(prefix.length())));
                    }
                }
            }
        }
        result.sort((a, b) -> a.name().compareTo(b.name()));
        return result;
    }

    private Optional<ApiKeyRecord> scanByName(String name) {
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(prefix + "*").count(200).build())) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                Map<Object, Object> hash = redis.opsForHash().entries(key);
                if (!hash.isEmpty() && name.equals(String.valueOf(hash.get("name")))) {
                    return Optional.of(fromHash(hash, key.substring(prefix.length())));
                }
            }
        }
        return Optional.empty();
    }

    private void writeToRedis(ApiKeyRecord record) {
        redis.opsForHash().putAll(prefix + record.digest(), Map.of(
                "name", record.name(),
                "qps", String.valueOf(record.qps()),
                "enabled", record.enabled() ? "1" : "0",
                "created_at", record.createdAt().toString()));
    }

    private static ApiKeyRecord fromHash(Map<Object, Object> hash, String digest) {
        Instant createdAt;
        try {
            createdAt = Instant.parse(String.valueOf(hash.get("created_at")));
        } catch (Exception e) {
            createdAt = Instant.EPOCH;
        }
        return new ApiKeyRecord(
                String.valueOf(hash.get("name")),
                Double.parseDouble(String.valueOf(hash.get("qps"))),
                digest,
                "1".equals(String.valueOf(hash.get("enabled"))),
                createdAt);
    }

    private static ApiKeyRecord fromRow(String name, String digest, double qps, boolean enabled, Instant createdAt) {
        return new ApiKeyRecord(name, qps, digest, enabled, createdAt);
    }

    public static String digest(String rawKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(rawKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 签发结果：record 是存储的元数据，rawKey 是只出现一次的明文。 */
    public record IssuedApiKey(ApiKeyRecord record, String rawKey) {
    }
}
