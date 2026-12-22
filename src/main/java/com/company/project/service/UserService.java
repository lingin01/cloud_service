package com.company.project.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.project.domain.User;
import com.company.project.domain.AccountProjections.*;

/** 用户账号认证、资料查询和账号维护接口。 */
public interface UserService {
    /**
     * 验证账号和密码并签发访问令牌。
     *
     * @param username 登录用户名
     * @param password 登录密码
     * @return 登录成功后签发的访问令牌
     */
    String login(String username, String password);
    SessionAccount findSessionAccountByUsername(String username);

    Page<DirectoryAccount> pageDirectory(int page, int size, String keyword);

    ManagedAccount findManagedById(long id);

    /**
     * 新增用户账号并保存账号资料。
     *
     * @param user 需要新增或修改的用户资料
     */
    void save(User user);
    /**
     * 修改用户资料、启用状态和角色等信息。
     *
     * @param user 需要新增或修改的用户资料
     */
    void update(User user);
    /**
     * 按用户ID逻辑删除账号。
     *
     * @param id 目标用户ID
     */
    void delete(Long id);
    /**
     * 核对原密码并为指定用户保存新密码。
     *
     * @param userId 目标用户ID
     * @param oldPassword 当前原密码
     * @param newPassword 需要设置的新密码
     */
    void updatePassword(Long userId, String oldPassword, String newPassword);
}
