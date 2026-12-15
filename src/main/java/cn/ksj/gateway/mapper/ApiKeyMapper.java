package cn.ksj.gateway.mapper;

import cn.ksj.gateway.auth.ApiKeyRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * api_key 表的 MyBatis Mapper。SQL 在 resources/mapper/ApiKeyMapper.xml。
 *
 * <p>仍然保留原来的分工：Redis 是鉴权读路径，MySQL 是持久化与 Redis 重启后的恢复来源；
 * lite 配置档没有数据源时这个 Mapper 不会被创建，{@code ApiKeyStore} 通过 ObjectProvider 判空跳过。
 */
@Mapper
public interface ApiKeyMapper {

    int upsert(@Param("name") String name, @Param("digest") String digest, @Param("qps") double qps);

    int update(@Param("name") String name, @Param("qps") double qps, @Param("enabled") boolean enabled);

    int deleteByName(@Param("name") String name);

    List<ApiKeyRecord> findAll();

    ApiKeyRecord findByName(@Param("name") String name);
}
