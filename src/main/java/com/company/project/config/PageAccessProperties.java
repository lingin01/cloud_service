package com.company.project.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 从配置读取页面系统、PLC 和设备身份映射，以及允许访问各系统的账号名单。 */
@Data
@Component
@ConfigurationProperties(prefix = "cleaning.page")
public class PageAccessProperties {
    private List<SystemMapping> systems = new ArrayList<>();

    /** 系统公开编号、PLC 绑定、账号名单及动力设备档案。 */
    @Data
    public static class SystemMapping {
        private String systemCode;
        private String systemName;
        private String deviceId;
        private Set<String> allowedUsernames = new HashSet<>();
        private List<WinchMapping> winches = new ArrayList<>();
    }

    /** 绞机内部编号、页面编号及在系统中的固定槽位。 */
    @Data
    public static class WinchMapping {
        private String winchCode;
        private String winchName;
        private String winchId;
        private Integer groupNo;
        private List<SensorMapping> sensors = new ArrayList<>();
    }

    /** 两路传感器的公开编号、内部传感器编号与钢绳编号。 */
    @Data
    public static class SensorMapping {
        private String sensorCode;
        private String sensorName;
        private String sensorId;
        private String ropeId;
        private Integer ropeNo;
    }
}
