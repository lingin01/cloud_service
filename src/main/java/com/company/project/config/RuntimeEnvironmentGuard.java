package com.company.project.config;

import com.company.project.domain.exception.StartupCheckException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 在数据源、账号初始化及PLC客户端创建之前核对环境边界。 */
@Component
public class RuntimeEnvironmentGuard implements BeanFactoryPostProcessor, EnvironmentAware {
    private Environment environment;

    @Override public void setEnvironment(Environment environment) { this.environment=environment; }

    /** 根据启用的运行环境提前校验数据库、账号及 PLC 目标。 */
    @Override public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        String selected=environment.getProperty("COMPOSE_PROFILES");
        if(selected!=null&&!Set.of("field-lab","prod").contains(selected))
            throw new StartupCheckException("根目录.env中的COMPOSE_PROFILES只填写field-lab（模拟）或prod（正式）");
        var profiles=Arrays.asList(environment.getActiveProfiles());
        boolean prod=profiles.contains("prod"), lab=profiles.contains("field-lab");
        boolean preview=profiles.contains("cutover");
        if(preview && !prod)
            throw new StartupCheckException("切换验收必须同时使用正式配置");
        if(!prod&&!lab)return; // 保留旧dev入口，便于逐步切换。
        if(prod&&(lab||profiles.contains("dev")))
            throw new StartupCheckException("正式环境只启用prod，不能同时启用dev或field-lab");
        var plc=Binder.get(environment).bind("cleaning.plc",PlcAccessProperties.class).orElseGet(PlcAccessProperties::new);
        // 联调环境只连接专用模拟端口和联调数据库。
        if(lab) {
            validateLabPlc(environment,plc);
            if(!"smartwash_field_lab".equals(databaseName(environment.getProperty("spring.datasource.url",""))))
                throw new StartupCheckException("field-lab只能使用smartwash_field_lab数据库");
        }
        // 正式环境要求专用配置和启用的 PLC，并禁止指向模拟目标。
        if(prod) {
            if(environment.getProperty("cleaning.lab.enabled",Boolean.class,false)
                    ||environment.getProperty("cleaning.lab.seed-accounts",Boolean.class,false)
                    ||environment.getProperty("cleaning.lab.container-mode",Boolean.class,false))
                throw new StartupCheckException("prod禁止启用模拟模式及测试账号初始化");
            String url=required("spring.datasource.url");
            String database=databaseName(url);
            if(database.isBlank() || database.startsWith("smartwash_rehearsal_") || database.startsWith("smartwash_restore_")
                    || Set.of("smartwash_field_lab","smartwash_field_test").contains(database))
                throw new StartupCheckException("prod不能使用联调或现场测试数据库");
            required("spring.datasource.username");required("spring.datasource.password");
            String secret=required("jwt.secret");
            if(secret.getBytes(StandardCharsets.UTF_8).length<32||secret.contains("field-lab-only"))
                throw new StartupCheckException("prod必须使用至少32字节的正式私有JWT密钥");
            if(preview) {
                if(!"127.0.0.1".equals(environment.getProperty("server.address"))
                        || !url.startsWith("jdbc:mysql://127.0.0.1:")
                        || !"never".equals(environment.getProperty("spring.sql.init.mode"))
                        || plc.isEnabled() || plc.isDatabaseConfiguration()
                        || !"OFF".equals(environment.getProperty("cleaning.plc.segment-retention.mode"))
                        || environment.getProperty("cleaning.history.evidence-retention.cleanup-enabled",Boolean.class,true))
                    throw new StartupCheckException("切换验收仅允许回环服务和本机库，须关闭采集、初始化及清理");
            } else if(!plc.isEnabled()||!plc.isDatabaseConfiguration())
                throw new StartupCheckException("prod 需要启用 PLC 数据库配置及总开关");
            if(plc.getDevices().stream().filter(PlcAccessProperties.Device::isEnabled)
                    .anyMatch(PlcAccessProperties.Device::targetsLabSimulator))
                throw new StartupCheckException("prod不能启用联调模拟器地址");
        }
    }

    /** 宿主机联调用回环地址，容器联调用模拟器服务名。 */
    public static void validateLabPlc(Environment environment,PlcAccessProperties plc) {
        var allowed=environment.getProperty("cleaning.lab.container-mode",Boolean.class,false)
                ?Set.of("plc-simulator"):Set.of("127.0.0.1","localhost");
        if(!environment.getProperty("cleaning.lab.enabled",Boolean.class,false)||!plc.isEnabled()
                ||plc.getDevices().stream().noneMatch(PlcAccessProperties.Device::isEnabled)
                ||plc.getDevices().stream().filter(PlcAccessProperties.Device::isEnabled)
                .anyMatch(d->!allowed.contains(d.getHost())||d.getPort()!=1502))
            throw new StartupCheckException("field-lab只允许本机1502；容器模式只允许plc-simulator:1502，拒绝连接现场PLC");
    }

    private String required(String key) {
        String value=environment.getProperty(key,"");
        if(value.isBlank()||value.contains("CHANGE_ME"))
            throw new StartupCheckException("请在application-local.yml填写正式配置："+key);
        return value;
    }

    /** 从 MySQL JDBC URL 中提取数据库名，供环境隔离校验。 */
    private static String databaseName(String url) {
        try {
            if(!url.startsWith("jdbc:mysql://"))return "";
            String path=URI.create(url.substring(5)).getPath();
            return path==null?"":path.replaceFirst("^/","");
        } catch(IllegalArgumentException failure) { return ""; }
    }
}
