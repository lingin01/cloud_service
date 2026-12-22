package com.company.project.controller;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.account.AccountRequests.UserListQuery;
import com.company.project.security.CurrentAccountRole;
import com.company.project.service.account.AdvancedAccountQueryService;
import com.company.project.service.account.NormalAccountQueryService;
import com.company.project.service.account.SuperAccountQueryService;
import com.company.project.vo.account.AccountResponses.UserListResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReadOnlyUserController {
    private final NormalAccountQueryService normal;
    private final AdvancedAccountQueryService advanced;
    private final SuperAccountQueryService superAdmin;

    public ReadOnlyUserController(NormalAccountQueryService normal, AdvancedAccountQueryService advanced,
                                  SuperAccountQueryService superAdmin) {
        this.normal = normal;
        this.advanced = advanced;
        this.superAdmin = superAdmin;
    }

    @GetMapping("/api/normal/users")
    public Result<UserListResponse> normalUsers(@Valid @ModelAttribute UserListQuery query) {
        return Result.success(normal.pageUsers(query));
    }

    @GetMapping("/api/advanced/users")
    public Result<UserListResponse> advancedUsers(@Valid @ModelAttribute UserListQuery query) {
        return Result.success(advanced.pageUsers(query));
    }

    @GetMapping("/api/super/users")
    public Result<UserListResponse> superUsers(@Valid @ModelAttribute UserListQuery query) {
        return Result.success(superAdmin.pageUsers(query));
    }

    /** 旧前端过渡入口，按当前认证角色调用正式接口。 */
    @GetMapping("/api/users")
    public Result<UserListResponse> users(@Valid @ModelAttribute UserListQuery query, Authentication authentication) {
        return switch (CurrentAccountRole.require(authentication)) {
            case AccountRoles.NORMAL -> normalUsers(query);
            case AccountRoles.ADVANCED -> advancedUsers(query);
            case AccountRoles.SUPER -> superUsers(query);
            default -> throw new PageApiException(403, "FORBIDDEN", "当前账号没有查看用户的权限");
        };
    }
}
