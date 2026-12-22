package com.company.project.controller;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.AlarmRuleStore;
import com.company.project.repository.cleaning.AlarmRuleStore.DraftSave;
import com.company.project.repository.cleaning.AlarmRuleStore.Publication;
import com.company.project.repository.cleaning.AlarmRuleStore.Rules;
import com.company.project.security.CurrentAccountRole;
import jakarta.validation.Valid;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/super/systems/{systemCode}/alarm-rules")
public class AlarmRuleController {
    private final PageAccess access;
    private final AlarmRuleStore rules;

    public AlarmRuleController(PageAccess access,AlarmRuleStore rules) { this.access=access; this.rules=rules; }

    @GetMapping
    public Result<Rules> list(@PathVariable String systemCode,Authentication auth) {
        var context=authorized(systemCode,auth);
        return Result.success(rules.list(context.deviceId()));
    }

    @PutMapping
    public Result<Rules> publish(@PathVariable String systemCode,@Valid @RequestBody Publication request,Authentication auth) {
        var context=authorized(systemCode,auth);
        requireWrite(context);
        return Result.success(rules.publish(context.deviceId(),context.operatorId(),request));
    }

    @PutMapping("/draft")
    public Result<Rules> saveDraft(@PathVariable String systemCode,@Valid @RequestBody DraftSave request,Authentication auth) {
        var context=authorized(systemCode,auth);
        requireWrite(context);
        return Result.success(rules.saveDraft(context.deviceId(),context.operatorId(),request));
    }

    private static void requireWrite(com.company.project.domain.param.cleaning.CleaningOperationContext context) {
        if (!context.permissions().contains("alarm:write"))
            throw new AccessDeniedException("当前账号无权修改告警资料");
    }

    private com.company.project.domain.param.cleaning.CleaningOperationContext authorized(String systemCode,Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new AccessDeniedException("只有超级管理员可以管理告警资料");
        return access.resolve(systemCode,null,"admin:read",auth).context();
    }
}
