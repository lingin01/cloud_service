package com.company.project.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.project.domain.User;
import com.company.project.domain.AccountProjections.*;
import com.company.project.domain.AccountRoles;
import com.company.project.repository.UserMapper;
import com.company.project.security.JwtTokenProvider;
import com.company.project.service.UserService;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 处理账号登录、分页检索、资料维护和密码变更。 */
@Service
public class UserServiceImpl implements UserService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;

    public UserServiceImpl(UserMapper userMapper, PasswordEncoder passwordEncoder,
                           JwtTokenProvider jwtTokenProvider) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
    }

    @Override
    // 先检查账号启用状态并核对密码摘要，成功后签发访问令牌。
    public String login(String username, String password) {
        var user = userMapper.findAuthenticationByUsername(username);
        if (user == null) {
            throw new BadCredentialsException("用户名或密码错误");
        }
        if (!Integer.valueOf(1).equals(user.enabled())) {
            throw new BadCredentialsException("账户已被禁用");
        }
        if (!passwordEncoder.matches(password, user.passwordHash())) {
            throw new BadCredentialsException("用户名或密码错误");
        }
        String role = AccountRoles.canonical(user.role());
        if (role == null) throw new BadCredentialsException("账户角色不可用");
        if (user.id() != null) userMapper.recordLogin(user.id(),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        return jwtTokenProvider.generateToken(user.username(), role);
    }

    @Override
    public SessionAccount findSessionAccountByUsername(String username) {
        return userMapper.findSessionAccountByUsername(username);
    }

    @Override
    public Page<DirectoryAccount> pageDirectory(int page, int size, String keyword) {
        return userMapper.pageDirectory(new Page<>(page, size), accountFilter(keyword));
    }

    @Override
    public ManagedAccount findManagedById(long id) {
        return userMapper.findManagedById(id);
    }

    private LambdaQueryWrapper<User> accountFilter(String keyword) {
        var wrapper = new LambdaQueryWrapper<User>().eq(User::getDeleted, 0)
                .ne(User::getRoleCode, AccountRoles.SUPER);
        if (StringUtils.hasText(keyword)) {
            String term = keyword.strip();
            var matchingRoles = AccountRoles.matchingCodes(term);
            wrapper.and(w -> {
                w.like(User::getUsername, term)
                        .or().like(User::getRealName, term)
                        .or().like(User::getRoleCode, term);
                if (!matchingRoles.isEmpty()) w.or().in(User::getRoleCode, matchingRoles);
            });
        }
        wrapper.orderByAsc(User::getCreateTime, User::getUsername, User::getId);
        return wrapper;
    }

    @Override
    // 检查用户名占用，保存前把明文密码转为摘要。
    public void save(User user) {
        user.setRoleCode(user.getRoleCode() == null ? AccountRoles.NORMAL : AccountRoles.requireCanonical(user.getRoleCode()));
        user.setId(null);
        user.setDeleted(null);
        user.setCreateTime(null);
        user.setUpdateTime(null);
        user.setLastLoginAt(null);
        var existing = userMapper.findSessionAccountByUsername(user.getUsername());
        if (existing != null) {
            throw new IllegalArgumentException("用户名已存在");
        }
        user.setPassword(passwordEncoder.encode(user.getPassword()));
        userMapper.insert(user);
    }

    @Override
    // 普通资料更新清除输入对象的密码字段，密码修改走专用入口。
    public void update(User user) {
        if (user.getRoleCode() != null) AccountRoles.requireCanonical(user.getRoleCode());
        user.setDeleted(null);
        user.setCreateTime(null);
        user.setUpdateTime(null);
        user.setLastLoginAt(null);
        user.setPassword(null);
        userMapper.updateById(user);
    }

    @Override
    // 删除方式由 User 实体的逻辑删除配置控制。
    public void delete(Long id) {
        userMapper.deleteById(id);
    }

    @Override
    // 核对旧密码后重新生成密码摘要。
    public void updatePassword(Long userId, String oldPassword, String newPassword) {
        var user = userMapper.findPasswordAccountById(userId);
        if (user == null) {
            throw new IllegalArgumentException("用户不存在");
        }
        if (!Integer.valueOf(1).equals(user.enabled())) {
            throw new IllegalArgumentException("账户已被禁用");
        }
        if (!passwordEncoder.matches(oldPassword, user.passwordHash())) {
            throw new IllegalArgumentException("原密码错误");
        }
        var change = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<User>()
                .eq(User::getId, userId).eq(User::getStatus, 1)
                .eq(User::getPassword, user.passwordHash())
                .set(User::getPassword, passwordEncoder.encode(newPassword));
        if (userMapper.update(null, change) != 1)
            throw new IllegalArgumentException("账号密码已变化，请刷新后重试");
    }
}
