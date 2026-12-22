package com.company.project.service.account;

import com.company.project.dto.account.AccountRequests.UserListQuery;
import com.company.project.vo.account.AccountResponses.UserListResponse;
import org.springframework.stereotype.Service;

@Service
public class SuperAccountQueryService {
    private final AccountDirectoryQuery directory;

    public SuperAccountQueryService(AccountDirectoryQuery directory) {
        this.directory = directory;
    }

    public UserListResponse pageUsers(UserListQuery query) {
        return directory.list(query);
    }
}
