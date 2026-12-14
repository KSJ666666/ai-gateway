package cn.ksj.gateway.usage;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 内存实现：本地演示、压测和测试用。进程重启即清空。 */
public class InMemoryUsageStore implements UsageStore {

    private final List<UsageRecord> records = new CopyOnWriteArrayList<>();

    @Override
    public void saveBatch(List<UsageRecord> batch) {
        records.addAll(batch);
    }

    @Override
    public List<UsageAggregate> aggregate(UsageQuery query) {
        ZoneId zone = ZoneId.systemDefault();
        // 分组键：按 groupBy 里选中的维度依次拼接。TreeMap 保证结果按分组键有序。
        SortedMap<List<String>, List<UsageRecord>> groups = new TreeMap<>(Comparator.comparing(k -> String.join("\u0001", k)));
        for (UsageRecord r : records) {
            if (r.createdAt().isBefore(query.from()) || !r.createdAt().isBefore(query.to())) {
                continue;
            }
            if (notBlank(query.apiKey()) && !query.apiKey().trim().equals(r.apiKeyName())) {
                continue;
            }
            if (notBlank(query.model()) && !query.model().trim().equals(r.virtualModel())) {
                continue;
            }
            if (notBlank(query.provider()) && !query.provider().trim().equals(r.provider())) {
                continue;
            }
            if (notBlank(query.status()) && !query.status().trim().equals(r.status())) {
                continue;
            }
            groups.computeIfAbsent(groupKey(r, query, zone), k -> new ArrayList<>()).add(r);
        }
        List<UsageAggregate> result = new ArrayList<>();
        for (Map.Entry<List<String>, List<UsageRecord>> entry : groups.entrySet()) {
            result.add(toAggregate(entry.getKey(), entry.getValue(), query, zone));
        }
        return result;
    }

    private static List<String> groupKey(UsageRecord r, UsageQuery query, ZoneId zone) {
        List<String> key = new ArrayList<>();
        if (query.groupedBy(GROUP_DAY)) {
            key.add(LocalDate.ofInstant(r.createdAt(), zone).toString());
        }
        if (query.groupedBy(GROUP_KEY)) {
            key.add(r.apiKeyName());
        }
        if (query.groupedBy(GROUP_MODEL)) {
            key.add(r.virtualModel());
        }
        if (query.groupedBy(GROUP_PROVIDER)) {
            key.add(r.provider());
        }
        if (query.groupedBy(GROUP_ENDPOINT)) {
            key.add(r.endpoint());
        }
        return key;
    }

    static UsageAggregate toAggregate(List<String> key, List<UsageRecord> list, UsageQuery query, ZoneId zone) {
        UsageRecord first = list.get(0);
        int i = 0;
        LocalDate day = query.groupedBy(GROUP_DAY) ? LocalDate.parse(key.get(i++)) : null;
        String apiKeyName = query.groupedBy(GROUP_KEY) ? key.get(i++) : null;
        String model = query.groupedBy(GROUP_MODEL) ? key.get(i++) : null;
        String provider = query.groupedBy(GROUP_PROVIDER) ? key.get(i++) : null;
        String endpoint = query.groupedBy(GROUP_ENDPOINT) ? key.get(i) : null;

        long success = list.stream().filter(r -> UsageRecord.STATUS_SUCCESS.equals(r.status())).count();
        long cancelled = list.stream().filter(r -> UsageRecord.STATUS_CANCELLED.equals(r.status())).count();
        int[] firstTokens = list.stream().filter(r -> r.firstTokenMs() != null).mapToInt(UsageRecord::firstTokenMs).sorted().toArray();
        java.util.OptionalDouble avg = java.util.Arrays.stream(firstTokens).average();
        return new UsageAggregate(
                day, apiKeyName, model, provider, endpoint,
                list.size(), success, cancelled,
                list.stream().mapToInt(UsageRecord::promptTokens).sum(),
                list.stream().mapToInt(UsageRecord::completionTokens).sum(),
                list.stream().mapToInt(UsageRecord::totalTokens).sum(),
                avg.isPresent() ? avg.getAsDouble() : null,
                UsageAggregate.p95(firstTokens));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** 全部明细，供测试与调试读取。 */
    public List<UsageRecord> records() {
        return List.copyOf(records);
    }
}
