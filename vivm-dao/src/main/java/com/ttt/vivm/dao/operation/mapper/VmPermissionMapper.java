package com.ttt.vivm.dao.operation.mapper;

import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface VmPermissionMapper {
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM `user` u
                LEFT JOIN user_vm uv ON uv.user_id = u.user_id AND uv.vm_id = #{vmId}
                LEFT JOIN pool_permission pp ON pp.user_id = u.user_id AND pp.pool_id = #{poolId}
                                            AND pp.permission = #{permission}
                WHERE u.user_id = #{actorId} AND u.account_status = 'ACTIVE'
                  AND (uv.vm_id IS NOT NULL OR pp.user_id IS NOT NULL)
            )
            """)
    boolean canOperateVm(@Param("actorId") int actorId, @Param("vmId") int vmId,
                         @Param("poolId") int poolId, @Param("permission") OperationType permission);
}
