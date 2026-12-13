package com.toonflow.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.toonflow.server.entity.StorageObject;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

public interface StorageObjectMapper extends BaseMapper<StorageObject> {
    @Update("UPDATE storage_object SET ref_count = ref_count + 1 WHERE id = #{id}")
    int incrementRefCount(@Param("id") String id);

    @Update("UPDATE storage_object SET ref_count = ref_count - 1 WHERE id = #{id} AND ref_count > 0")
    int decrementRefCount(@Param("id") String id);

    @Update("DELETE FROM storage_object WHERE id = #{id} AND ref_count = 0")
    int deleteIfUnreferenced(@Param("id") String id);
}
