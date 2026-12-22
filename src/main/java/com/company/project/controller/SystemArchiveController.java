package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.repository.device.SystemArchiveRepository;
import com.company.project.repository.device.SystemArchiveRepository.SystemArchive;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 高级管理员及超级管理员查看档案，维护由安全链限制为超级管理员。 */
@RestController
@RequestMapping({"/api/advanced/systems", "/api/super/systems", "/api/admin/systems"})
public class SystemArchiveController {
    private final SystemArchiveRepository repository;

    public SystemArchiveController(SystemArchiveRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public Result<List<SystemArchive>> list() {
        return Result.success(repository.list());
    }

    @PutMapping("/{systemId}")
    public Result<Void> update(@PathVariable String systemId, @Valid @RequestBody UpdateSystem request) {
        repository.update(systemId, request.systemCode(), request.systemName().strip(), request.ordinaryLogEnabled());
        return Result.success();
    }

    public record UpdateSystem(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,64}") String systemCode,
            @NotBlank @Size(max = 128) String systemName,
            @NotNull Boolean ordinaryLogEnabled) { }
}
