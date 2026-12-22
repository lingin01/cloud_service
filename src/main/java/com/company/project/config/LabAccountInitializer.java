package com.company.project.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import jakarta.annotation.PostConstruct;
import java.time.*;

/** 只在专用联调库预置15个模拟账号，重复启动不重置密码。 */
@Component
@ConditionalOnProperty(prefix="cleaning.lab",name="seed-accounts",havingValue="true")
public final class LabAccountInitializer {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    public LabAccountInitializer(JdbcTemplate jdbc,PasswordEncoder encoder){this.jdbc=jdbc;this.encoder=encoder;}
    /** 再次核对联调库身份，按固定编号补齐缺少的模拟账号。 */
    @PostConstruct public void initialize() {
        if(!"smartwash_field_lab".equals(jdbc.queryForObject("SELECT DATABASE()",String.class)))
            throw new IllegalStateException("联调账号只能写入smartwash_field_lab数据库");
        var now=LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        String password=encoder.encode("123456");
        for(int i=0;i<15;i++) {
            String name=i==0?"admin":String.format(java.util.Locale.ROOT,"user%02d",i);
            jdbc.update("INSERT INTO user_account(username,password_hash,display_name,enabled,role,created_at,updated_at,deleted) VALUES(?,?,?,1,?,?,?,0) ON DUPLICATE KEY UPDATE username=VALUES(username)",
                    name,password,i==0?"联调管理员":"用户"+i,i==0?"SUPER":"NORMAL",now,now);
        }
    }
}
