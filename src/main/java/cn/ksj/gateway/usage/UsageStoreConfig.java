package cn.ksj.gateway.usage;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** 根据 gateway.usage.persist 选择用量存储实现。 */
@Configuration
public class UsageStoreConfig {

    @Bean
    @ConditionalOnProperty(prefix = "gateway.usage", name = "persist", havingValue = "true", matchIfMissing = true)
    public UsageStore jdbcUsageStore(JdbcTemplate jdbcTemplate) {
        return new JdbcUsageStore(jdbcTemplate);
    }

    @Bean
    @ConditionalOnProperty(prefix = "gateway.usage", name = "persist", havingValue = "false")
    public UsageStore inMemoryUsageStore() {
        return new InMemoryUsageStore();
    }
}
