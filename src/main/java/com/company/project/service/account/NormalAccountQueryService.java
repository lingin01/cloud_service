package com.company.project.service.account;

import com.company.project.dto.account.AccountRequests.UserListQuery;
import com.company.project.vo.account.AccountResponses.UserListResponse;
import org.springframework.stereotype.Service;

@Service
public class NormalAccountQueryService {
    private final AccountDirectoryQuery directory;

    public NormalAccountQueryService(AccountDirectoryQuery directory) {
        this.directory = directory;
    }

    public UserListResponse pageUsers(UserListQuery query) {
        return directory.list(query);
    }
}
