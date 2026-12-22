package com.company.project.repository;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.project.domain.AccountProjections.*;
import com.company.project.domain.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 用户数据访问接口，继承基础数据操作，并提供按用户名查询未删除账号的方法。 */
@Mapper
public interface UserMapper extends BaseMapper<User> {

    @Select("""
            SELECT id, username, password_hash AS passwordHash, role, enabled
            FROM user_account WHERE username = #{username} AND deleted = 0
            """)
    AuthenticationAccount findAuthenticationByUsername(@Param("username") String username);

    @Select("""
            SELECT id, username, role, enabled
            FROM user_account WHERE username = #{username} AND deleted = 0
            """)
    SessionAccount findSessionAccountByUsername(@Param("username") String username);

    @Select("""
            SELECT id, enabled, password_hash AS passwordHash
            FROM user_account WHERE id = #{id} AND deleted = 0
            """)
    PasswordAccount findPasswordAccountById(@Param("id") long id);

    @Select("""
            SELECT id, username, display_name AS displayName, last_login_at AS lastLoginAt, created_at AS createdAt
            FROM user_account ${ew.customSqlSegment}
            """)
    Page<DirectoryAccount> pageDirectory(Page<DirectoryAccount> page,
                                         @Param("ew") Wrapper<User> filter);

    @Select("""
            SELECT id, username, display_name AS realName, role AS roleCode, enabled AS status,
                   last_login_at AS lastLoginAt, created_at AS createTime
            FROM user_account WHERE id = #{id} AND deleted = 0 AND role <> 'SUPER'
            """)
    ManagedAccount findManagedById(@Param("id") long id);

    @org.apache.ibatis.annotations.Update("""
            UPDATE user_account SET last_login_at = #{at}, updated_at = updated_at
            WHERE id = #{id} AND deleted = 0 AND enabled = 1
              AND (last_login_at IS NULL OR last_login_at < #{at})
            """)
    int recordLogin(@Param("id") long id, @Param("at") java.time.LocalDateTime at);
}
