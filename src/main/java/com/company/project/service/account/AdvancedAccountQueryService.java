package com.company.project.service.account;

import com.company.project.dto.account.AccountRequests.UserListQuery;
import com.company.project.vo.account.AccountResponses.UserListResponse;
import org.springframework.stereotype.Service;

@Service
public class AdvancedAccountQueryService {
    private final AccountDirectoryQuery directory;

    public AdvancedAccountQueryService(AccountDirectoryQuery directory) {
        this.directory = directory;
    }

    public UserListResponse pageUsers(UserListQuery query) {
        return directory.list(query);
    }
}
