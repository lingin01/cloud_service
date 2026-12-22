package com.company.project.controller;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** 只在显式联调配置出现；观察工具先核对目标，避免向正式环境发起场景操作。 */
@RestController
@ConditionalOnProperty(prefix="cleaning.lab",name="enabled",havingValue="true")
public final class FieldLabStatusController {
    private final JdbcTemplate jdbc;private final PlcAccessProperties plc;private final String zone;
    public FieldLabStatusController(JdbcTemplate jdbc,PlcAccessProperties plc,@Value("${cleaning.history.database-time-zone:UTC}") String zone){this.jdbc=jdbc;this.plc=plc;this.zone=zone;}
    /**
     * 读取联调环境的库名、PLC目标、写入开关和数据库时区，仅在显式启用联调配置时开放。
     * <p>请求：GET /api/command-center/field-lab/status。</p>
     *
     * @return 联调目标数据库名称、PLC地址和端口、写入开关及数据库时区
     */
    @GetMapping({"/api/super/field-lab/status", "/api/command-center/field-lab/status"}) public Result<Map<String,Object>> status(){
        var device=plc.activeDevice("plc-001").orElseThrow();
        return Result.success(Map.of("database",jdbc.queryForObject("SELECT DATABASE()",String.class),"deviceHost",device.getHost(),
                "devicePort",device.getPort(),"writesEnabled",device.isWritesEnabled(),"databaseTimeZone",zone));
    }
}
