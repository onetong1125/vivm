package com.ttt.vivm.dao.operation.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface CreationNameMapper {
    @Insert("""
            INSERT INTO creation_name_reservation (resource_type, resource_name, operation_id)
            VALUES (#{type}, #{name}, #{operationId})
            """)
    void reserve(@Param("type") String type, @Param("name") String name, @Param("operationId") String operationId);

    @Select("SELECT EXISTS (SELECT 1 FROM vm WHERE vm_name = #{name})")
    boolean vmExists(String name);

    @Select("SELECT EXISTS (SELECT 1 FROM pool WHERE name = #{name})")
    boolean poolExists(String name);

    @Select("""
            SELECT p.id FROM pool p JOIN img_pool ip ON ip.pool_id = p.id
            WHERE ip.img_id = #{imageId} FOR UPDATE
            """)
    int lockImagePool(int imageId);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM pool p JOIN creation_name_reservation r
                ON r.resource_type = 'POOL' AND r.resource_name = p.name WHERE p.id = #{poolId})
            """)
    boolean poolBeingCreated(int poolId);

    @Delete("DELETE FROM creation_name_reservation WHERE operation_id = #{operationId}")
    void release(String operationId);
}
