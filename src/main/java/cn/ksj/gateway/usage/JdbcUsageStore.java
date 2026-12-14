package cn.ksj.gateway.usage;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 用量明细的 MySQL 实现（JdbcTemplate，批量插入；聚合查询直接按明细 GROUP BY，不建汇总表）。
 *
 * <p>P95 没有让 MySQL 算：MySQL 8 算分组百分位要套窗口函数，SQL 很长且难读。
 * 这里先做一次分组聚合，再对有首字记录的分组拉一次明细、在 Java 里用最近秩法算。
 * 数据量到了明细拉不动的时候，再换成按小时预聚合的汇总表。
 */
public class JdbcUsageStore implements UsageStore {

    private static final String INSERT = """
            INSERT INTO usage_record
              (request_id, api_key_name, virtual_model, provider, upstream_model, endpoint, stream, status, http_status,
               prompt_tokens, completion_tokens, total_tokens, usage_source, first_token_ms, duration_ms, error_code, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;

    public JdbcUsageStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void saveBatch(List<UsageRecord> records) {
        jdbc.batchUpdate(INSERT, records, records.size(), (ps, r) -> {
            ps.setString(1, r.requestId());
            ps.setString(2, r.apiKeyName());
            ps.setString(3, r.virtualModel());
            ps.setString(4, r.provider());
            ps.setString(5, r.upstreamModel());
            ps.setString(6, r.endpoint());
            ps.setInt(7, r.stream() ? 1 : 0);
            ps.setString(8, r.status());
            ps.setInt(9, r.httpStatus());
            ps.setInt(10, r.promptTokens());
            ps.setInt(11, r.completionTokens());
            ps.setInt(12, r.totalTokens());
            ps.setString(13, r.usageSource());
            if (r.firstTokenMs() == null) {
                ps.setNull(14, java.sql.Types.INTEGER);
            } else {
                ps.setInt(14, r.firstTokenMs());
            }
            ps.setLong(15, r.durationMs());
            ps.setString(16, r.errorCode());
            ps.setTimestamp(17, Timestamp.from(r.createdAt()));
        });
    }

    @Override
    public List<UsageAggregate> aggregate(UsageQuery query) {
        List<String> dims = new ArrayList<>();
        if (query.groupedBy(GROUP_DAY)) {
            dims.add("DATE(created_at) AS usage_day");
        }
        if (query.groupedBy(GROUP_KEY)) {
            dims.add("api_key_name");
        }
        if (query.groupedBy(GROUP_MODEL)) {
            dims.add("virtual_model");
        }
        if (query.groupedBy(GROUP_PROVIDER)) {
            dims.add("provider");
        }
        if (query.groupedBy(GROUP_ENDPOINT)) {
            dims.add("endpoint");
        }
        String dimCols = dims.isEmpty() ? "" : String.join(", ", dims) + ", ";
        String groupBy = dims.isEmpty() ? "" : " GROUP BY " + String.join(", ",
                dims.stream().map(d -> d.contains(" AS ") ? d.substring(0, d.indexOf(" AS ")) : d).toList());

        List<Object> args = new ArrayList<>();
        String where = where(query, args);
        String sql = "SELECT " + dimCols + """
                COUNT(*) AS requests,
                       SUM(CASE WHEN status = 'success' THEN 1 ELSE 0 END) AS success_requests,
                       SUM(CASE WHEN status = 'cancelled' THEN 1 ELSE 0 END) AS cancelled_requests,
                       SUM(prompt_tokens) AS prompt_tokens,
                       SUM(completion_tokens) AS completion_tokens,
                       SUM(total_tokens) AS total_tokens,
                       AVG(first_token_ms) AS avg_first_token_ms
                FROM usage_record
                """ + where + groupBy + " ORDER BY " + (dims.isEmpty() ? "1" : String.join(", ",
                dims.stream().map(d -> d.contains(" AS ") ? "usage_day" : d).toList()));
        List<UsageAggregate> rows = jdbc.query(sql, (rs, i) -> {
            int c = 1;
            LocalDate day = null;
            String apiKey = null, model = null, provider = null, endpoint = null;
            if (query.groupedBy(GROUP_DAY)) {
                day = rs.getDate(c++).toLocalDate();
            }
            if (query.groupedBy(GROUP_KEY)) {
                apiKey = rs.getString(c++);
            }
            if (query.groupedBy(GROUP_MODEL)) {
                model = rs.getString(c++);
            }
            if (query.groupedBy(GROUP_PROVIDER)) {
                provider = rs.getString(c++);
            }
            if (query.groupedBy(GROUP_ENDPOINT)) {
                endpoint = rs.getString(c++);
            }
            return new UsageAggregate(day, apiKey, model, provider, endpoint,
                    rs.getLong("requests"), rs.getLong("success_requests"), rs.getLong("cancelled_requests"),
                    rs.getLong("prompt_tokens"), rs.getLong("completion_tokens"), rs.getLong("total_tokens"),
                    rs.getObject("avg_first_token_ms") == null ? null : rs.getDouble("avg_first_token_ms"),
                    null);
        }, args.toArray());

        Map<List<String>, List<Integer>> firstTokensByGroup = firstTokensByGroup(query, where, args);
        List<UsageAggregate> result = new ArrayList<>();
        for (UsageAggregate row : rows) {
            int[] values = firstTokensByGroup.getOrDefault(groupKeyOf(row, query), List.of()).stream().mapToInt(Integer::intValue).sorted().toArray();
            result.add(new UsageAggregate(row.day(), row.apiKeyName(), row.virtualModel(), row.provider(), row.endpoint(),
                    row.requests(), row.successRequests(), row.cancelledRequests(),
                    row.promptTokens(), row.completionTokens(), row.totalTokens(),
                    row.avgFirstTokenMs(), UsageAggregate.p95(values)));
        }
        return result;
    }

    /** 有首字记录的分组才需要拉明细；一条都没有时直接返回空表，省一次查询。 */
    private Map<List<String>, List<Integer>> firstTokensByGroup(UsageQuery query, String where, List<Object> baseArgs) {
        Map<List<String>, List<Integer>> result = new HashMap<>();
        Long withFirstToken = jdbc.queryForObject("SELECT COUNT(*) FROM usage_record" + where
                + (where.contains(" WHERE ") ? " AND" : " WHERE") + " first_token_ms IS NOT NULL", Long.class, baseArgs.toArray());
        if (withFirstToken == null || withFirstToken == 0) {
            return result;
        }
        List<String> dims = new ArrayList<>();
        if (query.groupedBy(GROUP_DAY)) {
            dims.add("DATE(created_at)");
        }
        if (query.groupedBy(GROUP_KEY)) {
            dims.add("api_key_name");
        }
        if (query.groupedBy(GROUP_MODEL)) {
            dims.add("virtual_model");
        }
        if (query.groupedBy(GROUP_PROVIDER)) {
            dims.add("provider");
        }
        if (query.groupedBy(GROUP_ENDPOINT)) {
            dims.add("endpoint");
        }
        String dimCols = dims.isEmpty() ? "" : String.join(", ", dims) + ", ";
        List<Object> args = new ArrayList<>(baseArgs);
        String sql = "SELECT " + dimCols + "first_token_ms FROM usage_record" + where
                + (where.contains(" WHERE ") ? " AND" : " WHERE") + " first_token_ms IS NOT NULL";
        jdbc.query(sql, rs -> {
            List<String> key = new ArrayList<>();
            for (int i = 1; i <= dims.size(); i++) {
                Object value = rs.getObject(i);
                if (value instanceof java.sql.Date date) {
                    key.add(date.toLocalDate().toString());
                } else {
                    key.add(value == null ? "" : value.toString());
                }
            }
            result.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getInt(dims.size() + 1));
        }, args.toArray());
        return result;
    }

    private static List<String> groupKeyOf(UsageAggregate row, UsageQuery query) {
        List<String> key = new ArrayList<>();
        if (query.groupedBy(GROUP_DAY)) {
            key.add(row.day() == null ? "" : java.sql.Date.valueOf(row.day()).toString());
        }
        if (query.groupedBy(GROUP_KEY)) {
            key.add(row.apiKeyName() == null ? "" : row.apiKeyName());
        }
        if (query.groupedBy(GROUP_MODEL)) {
            key.add(row.virtualModel() == null ? "" : row.virtualModel());
        }
        if (query.groupedBy(GROUP_PROVIDER)) {
            key.add(row.provider() == null ? "" : row.provider());
        }
        if (query.groupedBy(GROUP_ENDPOINT)) {
            key.add(row.endpoint() == null ? "" : row.endpoint());
        }
        return key;
    }

    private static String where(UsageQuery query, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE created_at >= ? AND created_at < ?");
        args.add(Timestamp.from(query.from()));
        args.add(Timestamp.from(query.to()));
        if (query.apiKey() != null && !query.apiKey().isBlank()) {
            sql.append(" AND api_key_name = ?");
            args.add(query.apiKey().trim());
        }
        if (query.model() != null && !query.model().isBlank()) {
            sql.append(" AND virtual_model = ?");
            args.add(query.model().trim());
        }
        if (query.provider() != null && !query.provider().isBlank()) {
            sql.append(" AND provider = ?");
            args.add(query.provider().trim());
        }
        if (query.status() != null && !query.status().isBlank()) {
            sql.append(" AND status = ?");
            args.add(query.status().trim());
        }
        return sql.toString();
    }
}
