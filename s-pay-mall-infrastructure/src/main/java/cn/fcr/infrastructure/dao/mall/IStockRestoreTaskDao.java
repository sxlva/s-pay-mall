package cn.fcr.infrastructure.dao.mall;

import cn.fcr.infrastructure.dao.mall.po.StockRestoreTaskPO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 库存恢复任务数据访问接口。
 *
 * @author 傅崇睿
 */
@Mapper
public interface IStockRestoreTaskDao {

    @Insert("INSERT INTO stock_restore_task " +
            "(task_id, order_no, order_item_id, product_id, quantity, status, next_retry_time) " +
            "VALUES (#{task.taskId}, #{task.orderNo}, #{task.orderItemId}, #{task.productId}, " +
            "#{task.quantity}, 'PENDING', NOW(3))")
    int insert(@Param("task") StockRestoreTaskPO task);

    @Select("<script>" +
            "SELECT task_id AS taskId, order_no AS orderNo, order_item_id AS orderItemId, " +
            "product_id AS productId, quantity, retry_count AS retryCount FROM stock_restore_task " +
            "WHERE ((status = 'PENDING' AND next_retry_time &lt;= NOW(3)) " +
            "OR (status = 'PROCESSING' AND lease_expire_time &lt;= NOW(3))) " +
            "<if test='orderNo != null'>AND order_no = #{orderNo} </if>" +
            "ORDER BY next_retry_time, task_id LIMIT #{limit}" +
            "</script>")
    List<StockRestoreTaskPO> findDueTasks(@Param("limit") int limit, @Param("orderNo") String orderNo);

    @Update("UPDATE stock_restore_task SET status = 'PROCESSING', owner_token = #{ownerToken}, " +
            "lease_expire_time = TIMESTAMPADD(SECOND, #{leaseSeconds}, NOW(3)), updated_at = NOW(3) " +
            "WHERE task_id = #{taskId} AND " +
            "((status = 'PENDING' AND next_retry_time <= NOW(3)) " +
            "OR (status = 'PROCESSING' AND lease_expire_time <= NOW(3)))")
    int claim(@Param("taskId") String taskId, @Param("ownerToken") String ownerToken,
              @Param("leaseSeconds") int leaseSeconds);

    @Update("UPDATE stock_restore_task SET status = 'DONE', owner_token = NULL, lease_expire_time = NULL, " +
            "last_error = NULL, updated_at = NOW(3) " +
            "WHERE task_id = #{taskId} AND status = 'PROCESSING' AND owner_token = #{ownerToken} " +
            "AND lease_expire_time > NOW(3)")
    int markDone(@Param("taskId") String taskId, @Param("ownerToken") String ownerToken);

    @Update("UPDATE stock_restore_task SET status = 'PENDING', retry_count = retry_count + 1, " +
            "next_retry_time = TIMESTAMPADD(SECOND, #{retryDelaySeconds}, NOW(3)), " +
            "owner_token = NULL, lease_expire_time = NULL, " +
            "last_error = #{error}, updated_at = NOW(3) " +
            "WHERE task_id = #{taskId} AND status = 'PROCESSING' AND owner_token = #{ownerToken} " +
            "AND lease_expire_time > NOW(3)")
    int scheduleRetry(@Param("taskId") String taskId, @Param("ownerToken") String ownerToken,
                      @Param("retryDelaySeconds") long retryDelaySeconds, @Param("error") String error);

    @Select("SELECT DISTINCT product_id FROM stock_restore_task WHERE status <> 'DONE'")
    List<Long> findProductIdsNotDone();

    @Select("SELECT task_id FROM stock_restore_task " +
            "WHERE status = 'DONE' AND updated_at < DATE_SUB(NOW(3), INTERVAL 30 DAY) " +
            "ORDER BY updated_at LIMIT #{limit}")
    List<String> findDoneTaskIdsBefore(@Param("limit") int limit);

    @Select("SELECT COUNT(*) > 0 FROM stock_restore_task")
    boolean hasAnyTasks();
}
