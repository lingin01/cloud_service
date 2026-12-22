package com.company.project.domain.bo.plc;

import java.time.LocalDateTime;

/** D20/D21 在北京时间所属日期上的下一次排程。保留值仅用于展示。 */
public record NextStartReading(LocalDateTime scheduledFor, boolean retained, boolean dateConfirmed) {
    public NextStartReading(LocalDateTime scheduledFor, boolean retained) {
        this(scheduledFor,retained,true);
    }
}
