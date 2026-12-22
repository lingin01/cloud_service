package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.SystemQuery;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.TravelDraftStore;
import com.company.project.repository.cleaning.TravelDraftStore.Draft;
import com.company.project.security.ParameterPageAccess;
import com.company.project.security.RolePermissionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping({"/api/normal/parameter-settings/travel-draft", "/api/advanced/parameter-settings/travel-draft",
        "/api/super/parameter-settings/travel-draft", "/api/command-center/parameter-settings/travel-draft"})
public class TravelDraftController {
    private final PageAccess access;
    private final ParameterPageAccess password;
    private final TravelDraftStore store;

    public TravelDraftController(PageAccess access,ParameterPageAccess password,TravelDraftStore store) {
        this.access=access;
        this.password=password;
        this.store=store;
    }

    @GetMapping
    public Result<View> read(@Valid @ModelAttribute SystemQuery query, Authentication auth,
                             @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String token) {
        var ctx = access.resolve(query.getSystemCode(),null,RolePermissionService.MANAGE_PARAMETER_CONFIG,auth).context();
        password.require(ctx.deviceId(),auth,token);
        return Result.success(view(store.current(ctx.deviceId())));
    }

    @PutMapping
    public Result<View> save(@Valid @RequestBody Update request, Authentication auth,
                             @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String token) {
        var ctx = access.resolve(request.systemCode(),request.requestId(),RolePermissionService.MANAGE_PARAMETER_CONFIG,auth).context();
        password.require(ctx.deviceId(),auth,token);
        if (request.heightMinM()!=null && request.heightMaxM()!=null
                && request.heightMinM().compareTo(request.heightMaxM())>=0)
            throw new PageApiException(400,"INVALID_HEIGHT_RANGE","最低位必须小于最高位");
        long version;
        try { version=Long.parseLong(request.expectedVersion()); }
        catch (NumberFormatException invalid) { throw new PageApiException(400,"INVALID_VERSION","配置版本无效"); }
        return Result.success(view(store.save(ctx.deviceId(),ctx.operatorId(),ctx.requestId(),version,
                request.heightMinM(),request.heightMaxM(),request.topDwellSeconds())));
    }

    private static View view(Draft draft) {
        return new View(Long.toString(draft.version()),draft.heightMinM(),draft.heightMaxM(),draft.topDwellSeconds(),
                true, "平台拟定值，现场配置及生效待确认");
    }

    public record View(String version,BigDecimal heightMinM,BigDecimal heightMaxM,
                       Integer topDwellSeconds,boolean canEdit,String message) { }
    public record Update(@NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,64}") String systemCode,
                         @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,128}") String requestId,
                         @NotBlank @Pattern(regexp="[0-9]{1,19}") String expectedVersion,
                         @DecimalMin("0") @Digits(integer=6,fraction=6) BigDecimal heightMinM,
                         @DecimalMin("0") @Digits(integer=6,fraction=6) BigDecimal heightMaxM,
                         @PositiveOrZero Integer topDwellSeconds) { }
}
