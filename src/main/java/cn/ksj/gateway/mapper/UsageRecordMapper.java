package cn.ksj.gateway.mapper;

import cn.ksj.gateway.usage.FirstTokenRow;
import cn.ksj.gateway.usage.UsageAggregate;
import cn.ksj.gateway.usage.UsageRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * usage_record 表的 MyBatis Mapper。批量插入、动态聚合和 P95 样本查询的 SQL 在
 * resources/mapper/UsageRecordMapper.xml。
 */
@Mapper
public interface UsageRecordMapper {

    int insertBatch(@Param("records") List<UsageRecord> records);

    List<UsageAggregate> aggregate(@Param("from") Instant from, @Param("to") Instant to,
                                   @Param("apiKey") String apiKey, @Param("model") String model,
                                   @Param("provider") String provider, @Param("status") String status,
                                   @Param("groupBy") Set<String> groupBy);

    long countWithFirstToken(@Param("from") Instant from, @Param("to") Instant to,
                             @Param("apiKey") String apiKey, @Param("model") String model,
                             @Param("provider") String provider, @Param("status") String status);

    List<FirstTokenRow> selectFirstTokens(@Param("from") Instant from, @Param("to") Instant to,
                                          @Param("apiKey") String apiKey, @Param("model") String model,
                                          @Param("provider") String provider, @Param("status") String status);
}
