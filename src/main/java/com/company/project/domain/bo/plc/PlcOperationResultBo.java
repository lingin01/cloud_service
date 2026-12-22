package com.company.project.domain.bo.plc;

import java.time.Instant;

/** 校验后的操作写结果。超时可能已写入，部分写入不做自动回滚或重发。 */
public record PlcOperationResultBo(PlcOperationBo operation, boolean success, boolean uncertain,
                                   int confirmedWrites, String code, boolean requestSent, Instant completedAt,
                                   boolean readbackScheduled, PlcParameterMapping.WriteEvidence parameterWrites,
                                   String detail) {
    public static final String COMMIT_CONFIRMED = "PLC_PARAMETERS_M20_CONFIRMED";
    public static final String COMMIT_UNKNOWN = "PLC_PARAMETERS_M20_UNCONFIRMED";
    public static final String NOT_SUBMITTED = "PLC_PARAMETERS_NOT_SUBMITTED";

    public PlcOperationResultBo(PlcOperationBo operation, boolean success, boolean uncertain, int confirmedWrites,
                                String code, boolean requestSent, Instant completedAt, boolean readbackScheduled,
                                PlcParameterMapping.WriteEvidence parameterWrites) {
        this(operation, success, uncertain, confirmedWrites, code, requestSent, completedAt, readbackScheduled,
                parameterWrites, null);
    }
    public PlcOperationResultBo(PlcOperationBo operation, boolean success, boolean uncertain, int confirmedWrites,
                                String code, boolean requestSent, Instant completedAt, boolean readbackScheduled) {
        this(operation,success,uncertain,confirmedWrites,code,requestSent,completedAt,readbackScheduled,null);
    }
    public PlcOperationResultBo(PlcOperationBo operation, boolean success, boolean uncertain,
                                int confirmedWrites, String code, boolean requestSent) {
        this(operation, success, uncertain, confirmedWrites, code, requestSent, Instant.now(), false);
    }
    public PlcOperationResultBo withReadback(boolean scheduled) {
        return withReadback(scheduled,parameterWrites);
    }
    public PlcOperationResultBo withReadback(boolean scheduled, PlcParameterMapping.WriteEvidence evidence) {
        return new PlcOperationResultBo(operation, success, uncertain, confirmedWrites, code, requestSent,
                completedAt, scheduled, evidence, detail);
    }
    public PlcOperationResultBo(PlcOperationBo operation, boolean success, boolean uncertain,
                                int confirmedWrites, String code) {
        this(operation, success, uncertain, confirmedWrites, code, success || confirmedWrites > 0);
    }
}
