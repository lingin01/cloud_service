package com.company.project.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import static org.junit.jupiter.api.Assertions.*;

/** 沿用应用的配置导入规则和前置检查，用临时目录隔离 .env、模拟配置和正式配置。 */
class SimulationProfileTest {
    @Configuration(proxyBeanMethods=false)
    @Import(RuntimeEnvironmentGuard.class)
    static class ConfigOnly { }

    @TempDir Path root;

    @BeforeEach void prepareConfiguration() throws Exception {
        // 使用真实入口文件，仅把其中的相对导入指向当前测试目录。
        for (String name : java.util.List.of("application.yml", "application-prod.yml", "application-field-lab.yml")) {
            var template = new ClassPathResource(name).getContentAsString(StandardCharsets.UTF_8);
            assertTrue(template.contains("file:./"), name);
            Files.writeString(root.resolve(name), template.replace("file:./", root.toUri().toString()));
        }
        Files.writeString(root.resolve(".env"), "COMPOSE_PROFILES=prod\n");
        copyFixture("prod-profile.yml", "application-local.yml");
        copyFixture("lab-profile.yml", "tools/plc-field-lab/config/application-field-lab.yml");
    }

    private void copyFixture(String resource, String relative) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        try (var stream = new ClassPathResource("sw22-fixtures/" + resource).getInputStream()) {
            Files.copy(stream, file);
        }
    }

    private SpringApplication application() {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new MapPropertySource("test-config", Map.of(
                "spring.config.location", root.resolve("application.yml").toUri().toString(),
                "fixture.password", UUID.randomUUID().toString(),
                "fixture.jwt", UUID.randomUUID().toString())));
        var app = new SpringApplication(ConfigOnly.class);
        app.setEnvironment(environment);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        app.setRegisterShutdownHook(false);
        app.setListeners(app.getListeners().stream().filter(listener -> !(listener instanceof LoggingApplicationListener)).toList());
        return app;
    }

    @Test void fieldLabAloneLoadsItsOwnSettingsWithoutDevOrRootLocalFile() {
        var app = application();
        try(var context=app.run("--COMPOSE_PROFILES=field-lab","--cleaning.plc.enabled=true")) {
            var env=context.getEnvironment();
            assertEquals(java.util.List.of("field-lab"),Arrays.asList(env.getActiveProfiles()));
            assertTrue(env.getProperty("spring.datasource.url","").contains("/smartwash_field_lab?"));
            assertEquals("127.0.0.1",env.getProperty("cleaning.plc.devices[0].host"));
            assertEquals("1502",env.getProperty("cleaning.plc.devices[0].port"));
            assertEquals("Asia/Shanghai",env.getProperty("cleaning.history.database-time-zone"));
            assertTrue(env.getProperty("jwt.secret","").length()>=32);
            for(var source:env.getPropertySources()) {
                assertFalse(source.getName().contains("application-dev.yml"));
                assertFalse(source.getName().contains("application-local.yml"));
                assertFalse(source.getName().replace('\\', '/').contains("field-config/plc.yml"));
            }
        }
    }

    @Test void containerSimulationLoadsServiceAddressAndSeparateDatabase() {
        var app = application();
        try(var context=app.run("--COMPOSE_PROFILES=field-lab","--cleaning.plc.enabled=true",
                "--SMARTWASH_CONTAINER=true","--LAB_PLC_HOST=plc-simulator",
                "--spring.datasource.url=jdbc:mysql://database:3306/smartwash_field_lab")) {
            assertEquals("plc-simulator",context.getEnvironment().getProperty("cleaning.plc.devices[0].host"));
            assertEquals("true",context.getEnvironment().getProperty("cleaning.lab.container-mode"));
        }
    }

    @Test void sameSwitchSelectsProductionWithoutLoadingSimulationFiles() {
        var app = application();
        try(var context=app.run("--COMPOSE_PROFILES=prod","--cleaning.plc.enabled=true")) {
            var env=context.getEnvironment();
            assertEquals(java.util.List.of("prod"),Arrays.asList(env.getActiveProfiles()));
            assertEquals("false",env.getProperty("cleaning.lab.enabled"));
            assertEquals("false",env.getProperty("cleaning.lab.seed-accounts"));
            assertEquals("502",env.getProperty("cleaning.plc.devices[0].port"));
            assertTrue(java.util.stream.StreamSupport.stream(env.getPropertySources().spliterator(),false)
                    .anyMatch(source->source.getName().contains("application-local.yml")));
            for(var source:env.getPropertySources()) {
                assertFalse(source.getName().contains("application-dev.yml"));
                assertFalse(source.getName().replace('\\', '/').contains("tools/plc-field-lab/config"));
            }
        }
    }

    @Test void ordinaryStartReadsTheRootFileWithoutProfileArguments() throws Exception {
        for (var mode : java.util.List.of("field-lab", "prod")) {
            Files.writeString(root.resolve(".env"), "COMPOSE_PROFILES=" + mode + "\n");
            try (var context = application().run("--cleaning.plc.enabled=true")) {
                assertArrayEquals(new String[]{mode}, context.getEnvironment().getActiveProfiles());
            }
        }
    }
}
