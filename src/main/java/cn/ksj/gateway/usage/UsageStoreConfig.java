package cn.ksj.gateway.usage;

import cn.ksj.gateway.mapper.UsageRecordMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 根据 gateway.usage.persist 选择用量存储实现。 */
@Configuration
public class UsageStoreConfig {

    @Bean
    @ConditionalOnProperty(prefix = "gateway.usage", name = "persist", havingValue = "true", matchIfMissing = true)
    public UsageStore myBatisUsageStore(UsageRecordMapper usageRecordMapper) {
        return new MyBatisUsageStore(usageRecordMapper);
    }

    @Bean
    @ConditionalOnProperty(prefix = "gateway.usage", name = "persist", havingValue = "false")
    public UsageStore inMemoryUsageStore() {
        return new InMemoryUsageStore();
    }
}
