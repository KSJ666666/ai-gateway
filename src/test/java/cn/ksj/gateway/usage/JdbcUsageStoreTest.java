package cn.ksj.gateway.usage;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 用真实 MySQL 验证 schema.sql（可重复执行）、批量插入和按维度动态拼接的聚合 SQL。
 *
 * <p>连接参数：-Ddb.test.url / -Ddb.test.password（默认本机 3306，账号 root，库 ai_gateway_test）。
 * 没有给密码或连不上时整类跳过，而不是让构建失败。
 */
class JdbcUsageStoreTest {

    private static final String URL = System.getProperty("db.test.url",
            "jdbc:mysql://127.0.0.1:3306/ai_gateway_test?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
    private static final String PASSWORD = System.getProperty("db.test.password", System.getenv().getOrDefault("DB_PASSWORD", null));

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void connect() {
        assumeTrue(PASSWORD != null && !PASSWORD.isBlank(), "no MySQL password given (-Ddb.test.password), skipped");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(URL, "root", PASSWORD);
        try (Connection ignored = dataSource.getConnection()) {
            jdbc = new JdbcTemplate(dataSource);
        } catch (SQLException e) {
            assumeTrue(false, "MySQL not reachable at " + URL + ": " + e.getMessage());
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection connection = jdbc.getDataSource().getConnection()) {
            // 执行两次：验证 schema.sql 可重复执行
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
        }
        jdbc.update("DELETE FROM usage_record");
    }

    @Test
    void savesBatchesAndAggregatesPerDay() {
        Instant t = Instant.parse("2026-12-14T10:00:00Z");
        store().saveBatch(List.of(
                record("r1", "cs", "general", "deepseek", UsageRecord.STATUS_SUCCESS, 8, 120, t),
                record("r2", "cs", "general", "deepseek", UsageRecord.STATUS_SUCCESS, 6, 130, t.plusSeconds(60)),
                record("r3", "cs", "general", "dashscope", UsageRecord.STATUS_FAILED, 0, null, t.plusSeconds(120))));
        store().saveBatch(List.of(record("r4", "demo", "qwen-plus", "dashscope", UsageRecord.STATUS_SUCCESS, 9, 200, t.plusSeconds(86400))));

        List<UsageAggregate> all = store().aggregate(UsageStore.UsageQuery.DEFAULT_GROUP_BY, t.minusSeconds(3600), t.plusSeconds(2 * 86400));
        assertEquals(3, all.size());
        UsageAggregate deepseek = all.stream().filter(a -> a.provider().equals("deepseek")).findFirst().orElseThrow();
        assertEquals(2, deepseek.requests());
        assertEquals(2, deepseek.successRequests());
        assertEquals(14, deepseek.totalTokens());
        assertEquals(125.0, deepseek.avgFirstTokenMs());
        assertEquals(130, deepseek.p95FirstTokenMs());

        List<UsageAggregate> onlyFailed = store().aggregate(UsageStore.UsageQuery.DEFAULT_GROUP_BY, t.minusSeconds(3600), t.plusSeconds(3600),
                "cs", "general", "dashscope", "failed");
        assertEquals(1, onlyFailed.size());
        assertEquals(1, onlyFailed.get(0).requests());
        assertEquals(0, onlyFailed.get(0).successRequests());
        assertNull(onlyFailed.get(0).avgFirstTokenMs());

        List<UsageAggregate> none = store().aggregate(UsageStore.UsageQuery.DEFAULT_GROUP_BY, t.minusSeconds(7200), t.minusSeconds(3600));
        assertTrue(none.isEmpty());
    }

    @Test
    void groupsByEndpointAndDayOnly() {
        Instant t = Instant.now();
        store().saveBatch(List.of(
                record("e1", "cs", "embed-ok", "mock", UsageRecord.STATUS_SUCCESS, 5, null, t, UsageRecord.ENDPOINT_EMBEDDINGS),
                record("e2", "cs", "ok", "mock", UsageRecord.STATUS_CANCELLED, 0, 100, t, UsageRecord.ENDPOINT_CHAT),
                record("e3", "cs", "ok", "mock", UsageRecord.STATUS_SUCCESS, 5, 300, t, UsageRecord.ENDPOINT_CHAT)));

        List<UsageAggregate> byEndpoint = store().aggregate(Set.of(UsageStore.GROUP_ENDPOINT), t.minusSeconds(3600), t.plusSeconds(3600));
        assertEquals(2, byEndpoint.size());
        UsageAggregate chat = byEndpoint.stream().filter(a -> "chat".equals(a.endpoint())).findFirst().orElseThrow();
        assertEquals(2, chat.requests());
        assertEquals(1, chat.cancelledRequests());
        assertEquals(300, chat.p95FirstTokenMs());
        assertNull(byEndpoint.stream().filter(a -> "embeddings".equals(a.endpoint())).findFirst().orElseThrow().day());

        List<UsageAggregate> byDay = store().aggregate(Set.of(UsageStore.GROUP_DAY), t.minusSeconds(3600), t.plusSeconds(3600));
        assertEquals(1, byDay.size());
        assertEquals(LocalDate.ofInstant(t, java.time.ZoneOffset.UTC), byDay.get(0).day());
        assertEquals(3, byDay.get(0).requests());
    }

    private JdbcUsageStore store() {
        return new JdbcUsageStore(jdbc);
    }

    private static UsageRecord record(String id, String key, String model, String provider, String status, int tokens,
                                      Integer firstTokenMs, Instant at) {
        return record(id, key, model, provider, status, tokens, firstTokenMs, at, UsageRecord.ENDPOINT_CHAT);
    }

    private static UsageRecord record(String id, String key, String model, String provider, String status, int tokens,
                                      Integer firstTokenMs, Instant at, String endpoint) {
        return new UsageRecord(id, key, model, provider, model, endpoint, firstTokenMs != null, status,
                status.equals("success") ? 200 : status.equals("cancelled") ? 499 : 502,
                tokens / 2, tokens - tokens / 2, tokens, "provider", firstTokenMs, 500, null, at);
    }
}
