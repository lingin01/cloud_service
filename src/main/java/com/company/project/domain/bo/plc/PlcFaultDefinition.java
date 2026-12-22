package com.company.project.domain.bo.plc;

import java.math.BigDecimal;
import com.company.project.domain.bo.TelemetrySample;
import java.util.LinkedHashMap;
import java.util.Map;

/** 用户确认的D3定义；只解释PLC事实，不执行重试、停机或告警复位。 */
public record PlcFaultDefinition(int code, int winchSlot, String part, String title, String message,
                                 String driverField, int driverRegister) {
    /** 按 D3 报码区间确定设备槽位、故障部位和可选驱动器明细寄存器。 */
    public static PlcFaultDefinition of(int code) {
        if (code >= 10 && code <= 13) return motor(code, code - 9, true);
        if (code >= 15 && code <= 18) return motor(code, code - 14, false);
        if (code >= 20 && code <= 27) return new PlcFaultDefinition(code, (code - 20) / 2 + 1,
                "钢绳/连接", "钢绳" + ((code - 20) / 2 + 1) + "-" + ((code - 20) % 2 + 1) + "拉力异常",
                "现场控制系统上报钢绳" + ropeName(code - 20) + "拉力异常。", null, -1);
        if (code >= 28 && code <= 35) return new PlcFaultDefinition(code, (code - 28) / 2 + 1,
                "拉力传感器", "钢绳" + ropeName(code - 28) + "拉力传感器故障",
                "现场控制系统反馈钢绳" + ropeName(code - 28) + "拉力传感器故障，请核查该传感器及其接线、供电和信号。", null, -1);
        if (code >= 40 && code <= 43) return new PlcFaultDefinition(code, code - 39,
                "编码器", "编码器" + (code - 39) + "读数异常",
                "现场控制系统反馈编码器" + (code - 39) + "读数异常，请核查对应编码器情况。", null, -1);
        if (code == 50) return new PlcFaultDefinition(code, 0, "系统运行", "多次尝试后仍无法移动",
                "罐体内部结疤过多，导致清理部件多次尝试后仍无法移动。", null, -1);
        return new PlcFaultDefinition(code, 0, "状态信息", code == 0 ? "无故障" : "现场状态码" + code, "", null, -1);
    }

    /** 只将现场已确认的D3定义识别为故障，未映射的非零值仅保留原始数据。 */
    public boolean mapped(){return code>=10&&code<=13||code>=15&&code<=18||code>=20&&code<=35||code>=40&&code<=43||code==50;}
    /** 只有已定义的报码可产生告警，50 保留为状态信息。 */
    public boolean alarmEnabled(){return mapped()&&code!=50;}
    public boolean tensionAnomaly(){return code>=20&&code<=27;}
    public boolean winchFault(){return driverField!=null||code>=40&&code<=43;}
    /** 从触发时的有效测量取对应钢绳拉力，供告警文案使用。 */
    public BigDecimal triggerTension(TelemetrySample sample) {
        if(!tensionAnomaly()||sample==null||sample.ropes().size()<=code-20)return null;
        var rope=sample.ropes().get(code-20);
        return rope.valid()&&rope.tension()!=null&&rope.tension().signum()>=0?rope.tension():null;
    }
    /** 根据触发拉力区分偏高、偏低和一般异常。 */
    public String tensionAlarmText(BigDecimal kg) {
        String rope="钢绳 "+ropeName(code-20)+" 拉力";
        if(kg==null)return rope+"异常";
        String category=kg.compareTo(BigDecimal.valueOf(1200))>=0?"偏高":kg.compareTo(BigDecimal.valueOf(60))<0?"偏低":"异常";
        return rope+category;
    }
    public String eventType(){return tensionAnomaly()?"拉力异常":winchSlot==0?"系统告警":"动力设备故障";}
    private static String ropeName(int index){return (index/2+1)+"-"+(index%2+1);}

    private static PlcFaultDefinition motor(int code, int slot, boolean enable) {
        int register = (enable ? 300 : 304) + slot - 1;
        String phase = enable ? "使能" : "运行";
        return new PlcFaultDefinition(code, slot, "电机/驱动器", "电机" + slot + phase + "故障",
                "请检查现场电机情况。",
                enable ? "motorEnableFaultCode" : "motorRunningFaultCode", register);
    }

    public String driverKey() { return driverField == null ? null : driverField + "/" + winchSlot; }

    /** 兼容旧事件中的八路详情，仅投影与本故障对应的一路；缺读不丢已留存ID。 */
    public Map<String, BigDecimal> driverDetails(Map<String, BigDecimal> previous) {
        if (driverField == null) return Map.of();
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        values.put("driverRegister", BigDecimal.valueOf(driverRegister));
        for (String key : new String[]{driverKey(), "firstNonZeroDriverErrorId", "lastNonZeroDriverErrorId"}) {
            BigDecimal value = previous.get(key);
            if (value != null) values.put(key, value);
        }
        BigDecimal observed = values.get(driverKey());
        if (observed != null && observed.signum() != 0)
            values.putIfAbsent("lastNonZeroDriverErrorId", observed);
        return values;
    }

    /** 更新当前驱动器报码，另保留第一次和最近一次非零错误 ID。 */
    public Map<String, BigDecimal> observeDriverError(Map<String, BigDecimal> previous, BigDecimal observed) {
        Map<String, BigDecimal> values = new LinkedHashMap<>(driverDetails(previous));
        if (driverField != null && observed != null) {
            values.put(driverKey(), observed);
            if (observed.signum() != 0) {
                values.putIfAbsent("firstNonZeroDriverErrorId", observed);
                values.put("lastNonZeroDriverErrorId", observed);
            }
        }
        return Map.copyOf(values);
    }
}
