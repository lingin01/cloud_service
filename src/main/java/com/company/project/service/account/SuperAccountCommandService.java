package com.company.project.service.account;

import com.company.project.domain.User;
import com.company.project.service.UserService;
import org.springframework.stereotype.Service;

@Service
public class SuperAccountCommandService {
    private final UserService users;

    public SuperAccountCommandService(UserService users) {
        this.users = users;
    }

    public void createUser(User user) {
        users.save(user);
    }

    public void updateUser(long id, User user) {
        user.setId(id);
        users.update(user);
    }

    public void deleteUser(long id) {
        users.delete(id);
    }

    public void changePassword(long id, String oldPassword, String newPassword) {
        users.updatePassword(id, oldPassword, newPassword);
    }
}
