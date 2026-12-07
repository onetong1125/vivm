package com.ttt.vivm.dao.operation.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.resource.machine.repo.VmLifecycleRepository.VmOperationTarget;
import com.ttt.vivm.dao.operation.record.VmRecord;
import java.util.Optional;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface VmLifecycleMapper extends BaseMapper<VmRecord> {
    @Insert("INSERT INTO user_vm (user_id, vm_id) VALUES (#{userId}, #{vmId})")
    void linkUser(@Param("userId") int userId, @Param("vmId") int vmId);

    @Insert("INSERT INTO img_vm (img_id, vm_id) VALUES (#{imageId}, #{vmId})")
    void linkImage(@Param("imageId") int imageId, @Param("vmId") int vmId);

    @Select("SELECT vm_id FROM vm WHERE vm_name = #{name}")
    Optional<Integer> findVmId(@Param("name") String name);

    @Select("""
            SELECT v.vm_id AS vmId, v.vm_name AS vmName, ip.pool_id AS poolId, t.command_snapshot AS startHolder
            FROM operation_task t
            JOIN vm v ON v.vm_id = CAST(t.resource_id AS SIGNED)
            JOIN img_vm iv ON iv.vm_id = v.vm_id
            JOIN img_pool ip ON ip.img_id = iv.img_id
            WHERE t.id = #{id} AND t.actor_id = #{actorId} AND t.operation_type = #{type}
            """)
    Optional<VmOperationTarget> findVmOperationTarget(@Param("id") String operationId, @Param("actorId") int actorId,
                                                       @Param("type") OperationType type);

    @Update("UPDATE vm SET vm_status = 1, vm_vnc = #{vnc} WHERE vm_id = #{id}")
    int markRunning(@Param("id") int id, @Param("vnc") String vnc);

    @Update("""
            UPDATE img SET status = 0 WHERE img_id IN
                (SELECT image_id FROM image_occupancy WHERE holder_id = #{holder} AND mode = 'WRITE')
            """)
    void markLegacyImageLocked(@Param("holder") String holder);

    @Update("""
            UPDATE vm SET vm_status = 0, vm_vnc = NULL WHERE vm_id = #{vmId}
              AND EXISTS (SELECT 1 FROM image_occupancy
                          WHERE vm_id = #{vmId} AND holder_id = #{holder} AND mode = 'WRITE')
            """)
    int markStopped(@Param("vmId") int vmId, @Param("holder") String startHolder);

    @Update("""
            UPDATE img SET status = 1 WHERE img_id IN
                (SELECT image_id FROM image_occupancy
                 WHERE vm_id = #{vmId} AND holder_id = #{holder} AND mode = 'WRITE')
            """)
    void markLegacyImageUnlocked(@Param("vmId") int vmId, @Param("holder") String startHolder);

    @Update("UPDATE image_occupancy SET vm_id = #{vmId} WHERE holder_id = #{holder} AND vm_id IS NULL")
    int bindCreationOccupancy(@Param("holder") String holder, @Param("vmId") int vmId);

    @Delete("DELETE FROM image_occupancy WHERE holder_id = #{holder} AND vm_id IS NULL")
    void releaseCreationOccupancy(String holder);

    @Delete("DELETE FROM pool_admission WHERE operation_id = #{holder}")
    void releasePool(@Param("holder") String holder);
}
