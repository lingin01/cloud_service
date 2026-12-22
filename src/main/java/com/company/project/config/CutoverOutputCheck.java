package com.company.project.config;

import com.company.project.domain.bo.plc.PlcPointEvidence.LogMode;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.StartupCheckException;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 切换预览只用正式采集器的点表解析逻辑验收数据库中的配置，不创建 PLC 连接。 */
@Component
@Profile("prod & cutover")
public class CutoverOutputCheck implements ApplicationRunner {
    private static final String SOURCE = "smartwash.cutover.output-source-id";
    private static final String VERSION = "smartwash.cutover.mapping-version";
    private static final int BASE = 0xFC00;

    private final PlcAccessProperties plc;
    private final NamedParameterJdbcTemplate jdbc;
    private final PlcPublishedConfigurationStore configurations;

    public CutoverOutputCheck(PlcAccessProperties plc, NamedParameterJdbcTemplate jdbc,
                              PlcPublishedConfigurationStore configurations) {
        this.plc = plc;
        this.jdbc = jdbc;
        this.configurations = configurations;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!args.containsOption(SOURCE) && !args.containsOption(VERSION)) return;
        long sourceId = positiveOption(args, SOURCE);
        long version = positiveOption(args, VERSION);
        if (plc.isEnabled() || plc.isDatabaseConfiguration())
            throw new StartupCheckException("点表切换验收必须关闭 PLC 采集和数据库调度");

        // active() 以来源编号为键。即使其他系统恰好存在同名来源，也不能借用其点表通过验收。
        var codes = jdbc.queryForList("""
                SELECT d.source_code FROM data_source d JOIN site_system s ON s.id=d.system_id
                WHERE d.enabled=1 AND d.deleted=0 AND d.protocol='MODBUS_TCP'
                  AND s.enabled=1 AND s.deleted=0
                GROUP BY d.source_code
                HAVING COUNT(*)=1 AND MIN(d.id)=:sourceId AND MIN(d.source_kind)='PLC'
                """, Map.of("sourceId", sourceId), String.class);
        if (codes.size() != 1)
            throw new StartupCheckException("切换验收未找到唯一启用的 PLC 来源");
        String code = codes.get(0);
        var definition = configurations.active().get(code);
        if (definition == null || !definition.device().isEnabled() || !code.equals(definition.device().getId())
                || !Long.valueOf(version).equals(definition.device().getConfigurationVersion()))
            throw new StartupCheckException("切换验收的正式点表来源或映射版本不匹配");

        var device = definition.device();
        var group = definition.policy().group(PlcReadGroup.FAULT_STATUS);
        if (!group.enabled() || group.pointIds() == null)
            throw new StartupCheckException("切换验收的状态读取组未启用或未展开");
        for (int i = 0; i < 5; i++) {
            String symbol = "Y" + i;
            int address = BASE + i;
            var matches = device.getPoints().stream().filter(point -> symbol.equalsIgnoreCase(point.getSymbol())
                    || point.getFunctionCode() == 1 && Integer.valueOf(address).equals(point.getAddress())).toList();
            if (matches.size() != 1)
                throw new StartupCheckException("切换验收发现 " + symbol + " 缺失或读址冲突");
            var point = matches.get(0);
            if (!point.isEnabled() || !symbol.equalsIgnoreCase(point.getSymbol())
                    || !Integer.valueOf(address).equals(point.getAddress()) || point.getFunctionCode() != 1
                    || point.getDataType() != PlcAccessProperties.DataType.BOOLEAN || point.getLogMode() != LogMode.CHANGE
                    || !("fieldEvent_" + symbol).equals(point.getField())
                    || point.getReadGroupKey() != PlcReadGroup.FAULT_STATUS || !group.pointIds().contains(point.getId()))
                throw new StartupCheckException("切换验收发现 " + symbol + " 的读点、采集组或变化记录配置错误");
        }
        if (device.getParameters().stream().anyMatch(CutoverOutputCheck::writesOutput)
                || writesOutput(device.getParameterCommit()) || writesOutput(device.getEmergencyStop()))
            throw new StartupCheckException("切换验收发现 Y0～Y4 存在写入映射");
        LoggerFactory.getLogger(CutoverOutputCheck.class).info(
                "切换验收通过，来源 {}，映射版本 {}，Y0～Y4 只读采集与变化日志已配置", sourceId, version);
    }

    private static boolean writesOutput(PlcAccessProperties.Point p) {
        return p != null && p.isEnabled() && (p.getSymbol() != null && p.getSymbol().strip().matches("(?i)Y[0-4]")
                || p.getFunctionCode() == 5 && p.getAddress() != null && p.getAddress() >= BASE && p.getAddress() < BASE + 5);
    }

    private static long positiveOption(ApplicationArguments args, String key) {
        var values = args.getOptionValues(key);
        if (values != null && values.size() == 1 && values.get(0).matches("[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(values.get(0));
            } catch (NumberFormatException tooLarge) {
                // 不在日志中输出未验证的命令行值。
            }
        }
        throw new StartupCheckException("切换验收参数 --" + key + " 须提供一个正整数");
    }
}
