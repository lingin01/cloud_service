package com.company.project.repository.device;

import com.company.project.domain.exception.PageApiException;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import org.springframework.beans.factory.ObjectProvider;
import com.company.project.domain.bo.plc.RuntimeConfigurationRefresh;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 系统档案只写新表；修改展示编号不改变稳定主键与历史关联。 */
@Repository
public class SystemArchiveRepository {
    private final JdbcTemplate jdbc;
    private final ObjectProvider<RuntimeHistoryDao> runtime;
    private final PageSystemRegistry systems;
    private final RuntimeConfigurationRefresh statistics;

    public SystemArchiveRepository(JdbcTemplate jdbc, ObjectProvider<RuntimeHistoryDao> runtime, PageSystemRegistry systems,
                                   RuntimeConfigurationRefresh statistics) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        this.systems = systems;
        this.statistics = statistics;
    }

    public List<SystemArchive> list() {
        return jdbc.query("""
                SELECT s.id, s.system_code, s.system_name, s.tank_name, s.ordinary_log_enabled,
                        COUNT(w.id) AS winch_count
                FROM site_system s
                LEFT JOIN power_device w ON w.system_id=s.id AND w.deleted=0
                WHERE s.deleted=0
                GROUP BY s.id, s.system_code, s.system_name, s.tank_name, s.ordinary_log_enabled
                ORDER BY s.system_code, s.id
                """, (rs, index) -> new SystemArchive(rs.getString("id"), rs.getString("system_code"),
                rs.getString("system_name"), rs.getString("tank_name"), rs.getInt("winch_count"),
                rs.getBoolean("ordinary_log_enabled")));
    }

    public synchronized void update(String systemId, String code, String name, boolean ordinaryLogEnabled) {
        var device = jdbc.query("SELECT d.source_code FROM data_source d JOIN site_system s ON s.id=d.system_id WHERE s.id=? AND s.deleted=0 AND d.deleted=0",
                (rs, index) -> rs.getString(1), systemId).stream().findFirst()
                .orElseThrow(() -> new PageApiException(404, "SYSTEM_NOT_FOUND", "找不到系统档案"));
        try {
            int updated = jdbc.update("""
                    UPDATE site_system SET system_code=?, system_name=?, ordinary_log_enabled=?,updated_at=UTC_TIMESTAMP(3)
                    WHERE id=? AND deleted=0
                    """, code, name, ordinaryLogEnabled, systemId);
            if (updated == 0) throw new PageApiException(404, "SYSTEM_NOT_FOUND", "找不到系统档案");
        } catch (DuplicateKeyException conflict) {
            throw new PageApiException(409, "SYSTEM_CODE_DUPLICATE", "系统编号已存在");
        }
        runtime.ifAvailable(dao -> systems.refresh(dao.readConfiguredTopology()));
        statistics.refreshRuntimeConfiguration(device);
    }

    public record SystemArchive(String id, String systemCode, String systemName, String tankId,
                                int deviceCount, boolean ordinaryLogEnabled) { }
}
