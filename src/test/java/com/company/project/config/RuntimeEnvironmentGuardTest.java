package com.company.project.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeEnvironmentGuardTest {
    private MockEnvironment environment(String profile,String host,String database) {
        var env=new MockEnvironment();env.setActiveProfiles(profile);
        return env.withProperty("spring.datasource.url","jdbc:mysql://database:3306/"+database+"?serverTimezone=Asia/Shanghai")
                .withProperty("spring.datasource.username","smartwash").withProperty("spring.datasource.password","private-password")
                .withProperty("jwt.secret","production-private-random-key-at-least-32-bytes")
                .withProperty("cleaning.plc.enabled","true")
                .withProperty("cleaning.plc.database-configuration",String.valueOf(profile.equals("prod")))
                .withProperty("cleaning.plc.devices[0].id","plc-001")
                .withProperty("cleaning.plc.devices[0].enabled","true")
                .withProperty("cleaning.plc.devices[0].host",host)
                .withProperty("cleaning.plc.devices[0].port",profile.equals("field-lab")?"1502":"502")
                .withProperty("cleaning.lab.enabled",String.valueOf(profile.equals("field-lab")));
    }
    private void check(MockEnvironment env) {
        var guard=new RuntimeEnvironmentGuard();guard.setEnvironment(env);
        guard.postProcessBeanFactory(new DefaultListableBeanFactory());
    }
    @Test void productionAcceptsRealTargets() { assertDoesNotThrow(()->check(environment("prod","192.168.1.88","smartwash_cloud"))); }
    @Test void cutoverOnlyAllowsLocalNonCollectingPreviewAndKeepsProductionGuard() {
        var env=environment("prod","192.168.1.88","cloud_service")
                .withProperty("spring.datasource.url","jdbc:mysql://127.0.0.1:3307/cloud_service")
                .withProperty("server.address","127.0.0.1").withProperty("spring.sql.init.mode","never")
                .withProperty("cleaning.plc.enabled","false").withProperty("cleaning.plc.database-configuration","false")
                .withProperty("cleaning.plc.segment-retention.mode","OFF")
                .withProperty("cleaning.history.evidence-retention.cleanup-enabled","false");
        assertThrows(IllegalStateException.class,()->check(env));
        env.setActiveProfiles("prod","cutover");
        assertDoesNotThrow(()->check(env));
        for(String property:java.util.List.of("cleaning.plc.enabled","cleaning.plc.database-configuration",
                "cleaning.history.evidence-retention.cleanup-enabled")) {
            assertThrows(IllegalStateException.class,()->check(env.withProperty(property,"true")));
            env.withProperty(property,"false");
        }
        assertThrows(IllegalStateException.class,()->check(env.withProperty("server.address","0.0.0.0")));
        env.setActiveProfiles("cutover");
        assertThrows(IllegalStateException.class,()->check(env));
    }
    @Test void productionRejectsDisabledDatabaseConfiguration() {
        assertThrows(IllegalStateException.class,()->check(environment("prod","192.168.1.88","smartwash_cloud")
                .withProperty("cleaning.plc.database-configuration","false")));
    }
    @Test void switchRejectsUnknownOrCombinedValues() {
        for(String mode:new String[]{"production","dev","prod,field-lab",""})
            assertThrows(IllegalStateException.class,()->check(environment("prod","192.168.1.88","smartwash_cloud")
                    .withProperty("COMPOSE_PROFILES",mode)));
    }
    @Test void productionRejectsBothTestDatabases() {
        for(String database:new String[]{"smartwash_field_lab","smartwash_field_test"})
            assertThrows(IllegalStateException.class,()->check(environment("prod","192.168.1.88",database)));
    }
    @Test void productionRejectsMixedProfilesAndTestInitializers() {
        for(String profile:new String[]{"dev","field-lab"}) {
            var env=environment("prod","192.168.1.88","smartwash_cloud");env.setActiveProfiles("prod",profile);
            assertThrows(IllegalStateException.class,()->check(env));
        }
        for(String flag:new String[]{"enabled","seed-accounts","container-mode"}) {
            var env=environment("prod","192.168.1.88","smartwash_cloud").withProperty("cleaning.lab."+flag,"true");
            assertThrows(IllegalStateException.class,()->check(env));
        }
    }
    @Test void productionRejectsSimulatorAndUnfilledCredentials() {
        assertThrows(IllegalStateException.class,()->check(environment("prod","plc-simulator","smartwash_cloud")));
        assertThrows(IllegalStateException.class,()->check(environment("prod","127.0.0.1","smartwash_cloud").withProperty("cleaning.plc.devices[0].port","1502")));
        for(String key:new String[]{"spring.datasource.url","spring.datasource.username","spring.datasource.password","jwt.secret"})
            assertThrows(IllegalStateException.class,()->check(environment("prod","192.168.1.88","smartwash_cloud").withProperty(key,"CHANGE_ME")));
        assertThrows(IllegalStateException.class,()->check(environment("prod","192.168.1.88","smartwash_cloud").withProperty("jwt.secret","field-lab-only-do-not-use-in-production-20261031")));
    }
    @Test void labAcceptsOnlyItsOwnDeviceAndDatabase() {
        assertDoesNotThrow(()->check(environment("field-lab","127.0.0.1","smartwash_field_lab")));
        assertDoesNotThrow(()->check(environment("field-lab","plc-simulator","smartwash_field_lab").withProperty("cleaning.lab.container-mode","true")));
        assertThrows(IllegalStateException.class,()->check(environment("field-lab","192.168.1.88","smartwash_field_lab")));
        assertThrows(IllegalStateException.class,()->check(environment("field-lab","plc-simulator","smartwash_field_lab")));
        assertThrows(IllegalStateException.class,()->check(environment("field-lab","127.0.0.1","smartwash_cloud")));
        assertThrows(IllegalStateException.class,()->check(environment("field-lab","192.168.1.88","smartwash_field_lab").withProperty("cleaning.lab.container-mode","true")));
    }
}
