package cn.ksj.gateway.usage;

import cn.ksj.gateway.mapper.UsageRecordMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 用量明细的 MySQL 存储（MyBatis 实现）。
 *
 * <p>SQL 在 resources/mapper/UsageRecordMapper.xml：批量插入、动态聚合、P95 样本查询。
 * 聚合查询仍按明细 GROUP BY，不建汇总表；P95 仍先拉样本再在 Java 里用最近秩法算。
 */
public class MyBatisUsageStore implements UsageStore {

    private final UsageRecordMapper mapper;

    public MyBatisUsageStore(UsageRecordMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void saveBatch(List<UsageRecord> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        mapper.insertBatch(records);
    }

    @Override
    public List<UsageAggregate> aggregate(UsageQuery query) {
        String apiKey = blankToNull(query.apiKey());
        String model = blankToNull(query.model());
        String provider = blankToNull(query.provider());
        String status = blankToNull(query.status());
        List<UsageAggregate> rows = mapper.aggregate(query.from(), query.to(), apiKey, model, provider, status,
                query.groupBy());
        Map<List<String>, List<Integer>> firstTokensByGroup = firstTokensByGroup(query, apiKey, model, provider, status);
        List<UsageAggregate> result = new ArrayList<>();
        for (UsageAggregate row : rows) {
            int[] values = firstTokensByGroup.getOrDefault(groupKeyOf(row, query), List.of()).stream()
                    .mapToInt(Integer::intValue).sorted().toArray();
            result.add(new UsageAggregate(row.day(), row.apiKeyName(), row.virtualModel(), row.provider(), row.endpoint(),
                    row.requests(), row.successRequests(), row.cancelledRequests(),
                    row.promptTokens(), row.completionTokens(), row.totalTokens(),
                    row.avgFirstTokenMs(), UsageAggregate.p95(values)));
        }
        return result;
    }

    /** 有首字记录的分组才需要拉明细；一条都没有时直接返回空表，省一次查询。 */
    private Map<List<String>, List<Integer>> firstTokensByGroup(UsageQuery query, String apiKey, String model,
                                                                 String provider, String status) {
        Map<List<String>, List<Integer>> result = new HashMap<>();
        long withFirstToken = mapper.countWithFirstToken(query.from(), query.to(), apiKey, model, provider, status);
        if (withFirstToken == 0) {
            return result;
        }
        for (FirstTokenRow row : mapper.selectFirstTokens(query.from(), query.to(), apiKey, model, provider, status)) {
            List<String> key = new ArrayList<>();
            if (query.groupedBy(GROUP_DAY)) {
                key.add(row.day() == null ? "" : row.day().toString());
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
            result.computeIfAbsent(key, k -> new ArrayList<>()).add(row.firstTokenMs());
        }
        return result;
    }

    private static List<String> groupKeyOf(UsageAggregate row, UsageQuery query) {
        List<String> key = new ArrayList<>();
        if (query.groupedBy(GROUP_DAY)) {
            key.add(row.day() == null ? "" : row.day().toString());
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

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
