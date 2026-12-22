package com.company.project.domain.bo.plc;

import java.math.BigDecimal;

/** 读取和解码时固定的点表证据，随原值一同流转。 */
public record PlcPointEvidence(PlcReadGroup group,String symbol,Integer address,int functionCode,
                               String dataType,String rawUnit,String encoding,LogMode logMode,
                               BigDecimal encoderHeightM,String byteOrder,BigDecimal scale,BigDecimal offset) {
    public PlcPointEvidence(PlcReadGroup group,String symbol,Integer address,int functionCode,
                            String dataType,String rawUnit,String encoding,LogMode logMode,BigDecimal encoderHeightM) {
        this(group,symbol,address,functionCode,dataType,rawUnit,encoding,logMode,encoderHeightM,null,null,null);
    }
    public enum LogMode { CHANGE, PERIODIC, NONE }
}
