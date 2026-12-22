package com.company.project;

import com.company.project.config.PageAccessProperties;
import com.company.project.config.RuntimeEnvironmentGuard;
import com.company.project.domain.exception.StartupCheckException;
import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StartupFailureDiagnosticsTest {
    @Test
    void reportsMissingProductionPlcInErrorSummary() {
        var environment = new MockEnvironment()
                .withProperty("COMPOSE_PROFILES", "prod")
                .withProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1/diagnostics")
                .withProperty("spring.datasource.username", "test")
                .withProperty("spring.datasource.password", "test")
                .withProperty("jwt.secret", "diagnostics-fixture-32-byte-secret");
        environment.setActiveProfiles("prod");
        var guard = new RuntimeEnvironmentGuard();
        guard.setEnvironment(environment);

        var failure = assertThrows(StartupCheckException.class, () -> guard.postProcessBeanFactory(null));
        assertTrue(Application.startupFailureSummary(failure).contains("PLC 数据库配置及总开关"));
        environment.withProperty("cleaning.plc.enabled","true")
                .withProperty("cleaning.plc.database-configuration","true");
        assertDoesNotThrow(()->guard.postProcessBeanFactory(null));
    }

    @Test
    void reportsPartialMigrationAndAcceptsCompletedMigration() {
        var jdbc = new NamedParameterJdbcTemplate(new DriverManagerDataSource()) {
            private long metricIndexCount;
            private long trendColumns;
            private long visibilityColumns;

            @Override
            public <T> T queryForObject(String sql, SqlParameterSource parameters, Class<T> requiredType) {
                // 逐项模拟缺少运行隐藏字段、拉力索引和周期回补字段。
                if (sql.contains("table_name='run_record' AND column_name='deleted'"))
                    return requiredType.cast(visibilityColumns);
                if (sql.contains("table_name='device_force_total'") || sql.contains("table_name='force_collection_day'")
                        || sql.contains("constraint_name='ck_meter_force_detail'")
                        || sql.contains("table_name='system_work_settlement'") || sql.contains("table_name='system_work_period'")
                        || sql.contains("column_name='actual_height_rebuild_pending'")) return requiredType.cast(1L);
                if (sql.contains("'detail_height_m'") || sql.contains("'system_work_cursor'")
                        || sql.contains("'alarm_change_sequence'")) return requiredType.cast(4L);
                if (sql.contains("'representative_height_m'")) return requiredType.cast(9L);
                if (sql.contains("'uk_force_representative_sample'")) return requiredType.cast(5L);
                if (sql.contains("'work_timing_cutover_ms'")) return requiredType.cast(3L);
                if (sql.contains("column_name='record_key'")) return requiredType.cast(1L);
                if (sql.contains("column_name='operation_mode'")) return requiredType.cast(3L);
                if (sql.contains("index_name='uk_run_metric'")) return requiredType.cast(metricIndexCount);
                if (sql.contains("column_name='runtime_pending_owner'") || sql.contains("table_name='run_number_reservation'")
                        || sql.contains("index_name='ix_component_period_range'")) return requiredType.cast(1L);
                if (sql.contains("trend_backfill_verified_at")) return requiredType.cast(trendColumns);
                throw new AssertionError("Unexpected startup query: " + sql);
            }

            @Override
            public <T> List<T> queryForList(String sql, Map<String, ?> parameters, Class<T> elementType) {
                assertTrue(sql.contains("FROM data_source"));
                return List.of(elementType.cast("plc-001"));
            }
        };
        var dao = new JdbcRuntimeHistoryDao(jdbc, new ObjectMapper(), new PageAccessProperties());

        var missingVisibility = assertThrows(StartupCheckException.class, dao::prepare);
        assertTrue(Application.startupFailureSummary(missingVisibility).contains("V20261214__run_visibility.sql"));
        jdbc.visibilityColumns = 1;
        var failure = assertThrows(StartupCheckException.class, dao::prepare);
        var wrapped = new BeanCreationException("cleaningStatisticsServiceImpl", "初始化失败", failure);
        assertTrue(Application.startupFailureSummary(wrapped).contains("V20261117__force_modes_and_saved_points.sql"));
        jdbc.metricIndexCount = 1;
        var missingTrend=assertThrows(StartupCheckException.class,dao::prepare);
        assertTrue(Application.startupFailureSummary(missingTrend).contains("V20261118_04__trend_backfill_and_basis.sql"));
        jdbc.trendColumns = 3;
        assertDoesNotThrow(dao::prepare);
    }

    @Test
    void invalidSnapshotReportsFieldAndTypeWithoutEchoingValues() {
        var failure=assertThrows(com.fasterxml.jackson.databind.exc.InvalidFormatException.class,()->
                new ObjectMapper().findAndRegisterModules().readValue(
                        "{\"faultDetails\":{\"start\":\"private-value\"}}",
                        com.company.project.domain.bo.telemetry.RunHistoryBo.Event.class));
        var summary=Application.startupFailureSummary(new IllegalStateException("private-wrapper",failure));
        assertTrue(summary.contains("faultDetails.start"),summary);
        assertTrue(summary.contains("BigDecimal"));
        assertFalse(summary.contains("private"));
    }

    @Test
    void keepsUnexpectedExceptionDetailsOutOfErrorSummary() {
        var unexpected = new IllegalStateException("internal connection details");
        String summary = Application.startupFailureSummary(unexpected);
        assertTrue(summary.contains("IllegalStateException"));
        assertFalse(summary.contains(unexpected.getMessage()));
    }
}
