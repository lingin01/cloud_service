package com.company.project.controller;

import com.company.project.domain.AccountProjections.ManagedAccount;
import com.company.project.domain.PageResult;
import com.company.project.domain.Result;
import com.company.project.domain.User;
import com.company.project.service.UserService;
import com.company.project.service.account.SuperAccountCommandService;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.Map;

/** 管理员账号维护接口，提供用户查询、创建、修改、逻辑删除及密码修改。 */
@RestController
@RequestMapping({"/api/super/accounts", "/api/admin/user"})
public class UserController {

    private final UserService userService;

    private final SuperAccountCommandService commands;

    public UserController(UserService userService, SuperAccountCommandService commands) {
        this.userService = userService;
        this.commands = commands;
    }

    /**
     * 管理员分页查询账号，支持按用户名、姓名及角色关键字搜索。
     * <p>请求：GET /api/admin/user/page。</p>
     *
     * @param page 页码，默认1
     * @param size 每页条数，默认10
     * @param keyword 可选搜索关键字，用于匹配用户名、姓名或角色
     * @return 统一账号目录的精简列表、总条数及分页信息
     */
    @GetMapping("/page")
    public Result<PageResult<AccountListItem>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(required = false) String keyword
    ) {
        var result = userService.pageDirectory(page, size, keyword);
        var accounts = result.getRecords().stream()
                .map(user -> new AccountListItem(user.id(), user.username(), user.displayName(), user.lastLoginAt(), user.createdAt()))
                .toList();
        return Result.success(
                PageResult.of(result.getTotal(), result.getCurrent(),
                result.getSize(), accounts)
        );
    }

    public record AccountListItem(Long id, String username, String realName,
                                  LocalDateTime lastLoginAt, LocalDateTime createTime) { }

    /**
     * 管理员按用户ID查询账号资料，返回前移除密码。
     * <p>请求：GET /api/admin/user/{id}。</p>
     *
     * @param id 需要操作的用户ID
     * @return 移除密码后的用户资料；用户不存在时数据为空
     */
    @GetMapping("/{id}")
    public Result<ManagedAccount> getById(@PathVariable Long id) {
        return Result.success(userService.findManagedById(id));
    }

    /**
     * 管理员创建用户账号并保存账号资料。
     * <p>请求：POST /api/admin/user。</p>
     *
     * @param user 需要创建的用户账号资料
     * @return 创建用户的操作回执
     */
    @PostMapping
    public Result<?> save(@RequestBody User user) {
        commands.createUser(user);
        return Result.success();
    }

    /**
     * 管理员按路径用户ID修改账号资料、启用状态或角色，密码由独立接口修改。
     * <p>请求：PUT /api/admin/user/{id}。</p>
     *
     * @param id 需要操作的用户ID
     * @param user 需要更新的账号资料、启用状态和角色等字段
     * @return 修改用户的操作回执
     */
    @PutMapping("/{id}")
    public Result<?> update(@PathVariable Long id, @RequestBody User user) {
        commands.updateUser(id, user);
        return Result.success();
    }

    /**
     * 管理员按用户ID逻辑删除账号。
     * <p>请求：DELETE /api/admin/user/{id}。</p>
     *
     * @param id 需要操作的用户ID
     * @return 逻辑删除账号的操作回执
     */
    @DeleteMapping("/{id}")
    public Result<?> delete(@PathVariable Long id) {
        commands.deleteUser(id);
        return Result.success();
    }

    /**
     * 管理员核对原密码后，为指定用户设置新密码。
     * <p>请求：PUT /api/admin/user/{id}/password。</p>
     *
     * @param id 需要操作的用户ID
     * @param body oldPassword原密码与newPassword新密码
     * @return 修改密码的操作回执
     */
    @PutMapping("/{id}/password")
    public Result<?> updatePassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        commands.changePassword(id, body.get("oldPassword"), body.get("newPassword"));
        return Result.success();
    }
}
