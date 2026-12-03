package cn.fcr.infrastructure.dao.order;

import cn.fcr.infrastructure.dao.order.po.OrderItem;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 订单详情数据访问接口（MyBatis-Plus BaseMapper）
 *
 * @author 傅崇睿
 */
@Mapper
public interface IOrderItemDao extends BaseMapper<OrderItem> {

    /**
     * 查询指定订单状态下订单项涉及的商品 ID。
     *
     * @param status 数据库订单状态
     * @return 商品 ID 列表
     */
    @Select("SELECT DISTINCT oi.product_id FROM order_item oi " +
            "INNER JOIN order_main om ON om.id = oi.order_id WHERE om.status = #{status}")
    List<Long> selectProductIdsByOrderStatus(@Param("status") String status);
}
