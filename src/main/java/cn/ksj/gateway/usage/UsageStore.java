package cn.ksj.gateway.usage;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 用量存储的抽象。持久化实现写 MySQL；本地演示或压测时用内存实现，不依赖 MySQL。 */
public interface UsageStore {

    /** 分组维度名：与 /usage 的 groupBy 参数一一对应。 */
    String GROUP_DAY = "day";
    String GROUP_KEY = "key";
    String GROUP_MODEL = "model";
    String GROUP_PROVIDER = "provider";
    String GROUP_ENDPOINT = "endpoint";

    /** 批量保存一批明细。 */
    void saveBatch(List<UsageRecord> records);

    /**
     * 按查询条件聚合。
     *
     * @param query 时间范围、过滤条件和分组维度；见 {@link UsageQuery}
     */
    List<UsageAggregate> aggregate(UsageQuery query);

    /** 只按时间范围聚合，其余条件不限。 */
    default List<UsageAggregate> aggregate(Set<String> groupBy, Instant from, Instant to) {
        return aggregate(new UsageQuery(from, to, null, null, null, null, groupBy));
    }

    /** 带全部可选过滤条件的聚合；参数为 null 表示不限。 */
    default List<UsageAggregate> aggregate(Set<String> groupBy, Instant from, Instant to, String apiKey, String model,
                                           String provider, String status) {
        return aggregate(new UsageQuery(from, to, apiKey, model, provider, status, groupBy));
    }

    /**
     * 用量查询条件。
     *
     * @param from     开始时间（含）
     * @param to       结束时间（不含）
     * @param apiKey   只看这个调用方；null 表示全部
     * @param model    只看这个虚拟模型；null 表示全部
     * @param provider 只看这个供应商；null 表示全部
     * @param status   只看这种结果（success / failed / cancelled）；null 表示全部
     * @param groupBy  分组维度，是 GROUP_* 的子集，不能为空
     */
    record UsageQuery(Instant from, Instant to, String apiKey, String model, String provider, String status,
                      Set<String> groupBy) {

        public static final Set<String> DEFAULT_GROUP_BY = Set.of(GROUP_DAY, GROUP_KEY, GROUP_MODEL, GROUP_PROVIDER);

        public boolean groupedBy(String dimension) {
            return groupBy.contains(dimension);
        }
    }
}
