package cn.fcr.infrastructure.dao.mall;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 库存缓存全局状态数据访问接口。
 *
 * @author 傅崇睿
 */
@Mapper
public interface IStockCacheStateDao {

    @Select("SELECT status FROM stock_cache_state WHERE id = 1 FOR UPDATE")
    String selectStatus();

    @Update("UPDATE stock_cache_state SET status = #{status}, updated_at = NOW(3) WHERE id = 1")
    int updateStatus(@Param("status") String status);
}
