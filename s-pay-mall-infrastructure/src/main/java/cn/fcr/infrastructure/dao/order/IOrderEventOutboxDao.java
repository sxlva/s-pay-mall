package cn.fcr.infrastructure.dao.order;

import cn.fcr.infrastructure.dao.order.po.OrderEventOutbox;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 订单事件 Outbox 数据访问接口。
 *
 * @author 傅崇睿
 */
@Mapper
public interface IOrderEventOutboxDao {

    @Insert("INSERT INTO order_event_outbox " +
            "(event_id, event_type, topic, aggregate_id, payload, status, next_retry_time) " +
            "VALUES (#{event.eventId}, #{event.eventType}, #{event.topic}, #{event.aggregateId}, " +
            "#{event.payload}, 'PENDING', NOW(3))")
    int insert(@Param("event") OrderEventOutbox event);

    @Select("<script>" +
            "SELECT event_id AS eventId, event_type AS eventType, topic, aggregate_id AS aggregateId, " +
            "payload, retry_count AS retryCount FROM order_event_outbox " +
            "WHERE (status = 'PENDING' AND next_retry_time &lt;= NOW(3)) " +
            "OR (status = 'PROCESSING' AND lease_expire_time &lt;= NOW(3)) " +
            "ORDER BY next_retry_time, created_at, event_id LIMIT #{limit}" +
            "</script>")
    List<OrderEventOutbox> findDueEvents(@Param("limit") int limit);

    @Update("UPDATE order_event_outbox SET status = 'PROCESSING', owner_token = #{ownerToken}, " +
            "lease_expire_time = TIMESTAMPADD(SECOND, #{leaseSeconds}, NOW(3)), updated_at = NOW(3) " +
            "WHERE event_id = #{eventId} AND " +
            "((status = 'PENDING' AND next_retry_time <= NOW(3)) " +
            "OR (status = 'PROCESSING' AND lease_expire_time <= NOW(3)))")
    int claim(@Param("eventId") String eventId, @Param("ownerToken") String ownerToken,
              @Param("leaseSeconds") int leaseSeconds);

    @Update("UPDATE order_event_outbox SET status = 'DONE', owner_token = NULL, lease_expire_time = NULL, " +
            "last_error = NULL, updated_at = NOW(3) " +
            "WHERE event_id = #{eventId} AND status = 'PROCESSING' AND owner_token = #{ownerToken} " +
            "AND lease_expire_time > NOW(3)")
    int markDone(@Param("eventId") String eventId, @Param("ownerToken") String ownerToken);

    @Update("UPDATE order_event_outbox SET status = 'PENDING', retry_count = retry_count + 1, " +
            "next_retry_time = TIMESTAMPADD(SECOND, #{retryDelaySeconds}, NOW(3)), " +
            "owner_token = NULL, lease_expire_time = NULL, last_error = #{error}, updated_at = NOW(3) " +
            "WHERE event_id = #{eventId} AND status = 'PROCESSING' AND owner_token = #{ownerToken} " +
            "AND lease_expire_time > NOW(3)")
    int scheduleRetry(@Param("eventId") String eventId, @Param("ownerToken") String ownerToken,
                      @Param("retryDelaySeconds") long retryDelaySeconds, @Param("error") String error);
}
