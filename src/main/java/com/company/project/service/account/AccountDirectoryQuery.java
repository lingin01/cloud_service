package com.company.project.service.account;

import com.company.project.domain.AccountProjections.DirectoryAccount;
import com.company.project.dto.account.AccountRequests.UserListQuery;
import com.company.project.service.UserService;
import com.company.project.vo.account.AccountResponses.UserListItem;
import com.company.project.vo.account.AccountResponses.UserListResponse;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 三种角色的只读账号列表使用相同的目录投影。 */
@Service
public class AccountDirectoryQuery {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private final UserService users;

    public AccountDirectoryQuery(UserService users) {
        this.users = users;
    }

    public UserListResponse list(UserListQuery query) {
        var page = users.pageDirectory(query.page(), query.pageSize(), query.keyword());
        return new UserListResponse(page.getRecords().stream().map(AccountDirectoryQuery::item).toList(),
                page.getTotal(), query.page(), query.pageSize(), OffsetDateTime.now(BUSINESS_ZONE));
    }

    private static UserListItem item(DirectoryAccount user) {
        return new UserListItem(user.id().toString(), user.username(), user.displayName(),
                businessTime(user.lastLoginAt()), user.lastLoginAt() == null ? "UNKNOWN" : "RECORDED",
                businessTime(user.createdAt()));
    }

    private static OffsetDateTime businessTime(LocalDateTime utcTime) {
        return utcTime == null ? null : utcTime.atOffset(ZoneOffset.UTC).atZoneSameInstant(BUSINESS_ZONE).toOffsetDateTime();
    }
}
