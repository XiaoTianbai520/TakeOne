package com.toonflow.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.toonflow.server.entity.SysUser;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface SysUserMapper extends BaseMapper<SysUser> {
    @Select("SELECT * FROM sys_user WHERE id = #{id} FOR UPDATE")
    SysUser selectForUpdate(@Param("id") long id);

    /**
     * 通过 advisory 事务锁串行化「首个管理员判定 + 注册」，
     * 避免多实例下两个首个注册用户都拿到 admin。
     */
    /** 返回 text 形态的锁结果；pg_advisory_xact_lock 本身返回 void，直接 SELECT 成字符串便于 MyBatis 映射。 */
    @Select("SELECT pg_advisory_xact_lock(#{key})::text")
    String lockRegistration(@Param("key") long key);

    @Select("SELECT count(*) FROM sys_user WHERE role = 'admin' AND status = 'active'")
    long countActiveAdmins();
}
