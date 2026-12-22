package com.company.project.service.cleaning;

import com.company.project.domain.bo.LastMeasuredHeight;
import java.util.HashMap;
import java.util.Map;

/** 按来源和动力保存最近有效显示高度，可来自同期正常轴。原始采集与归档不依赖此对象。 */
final class HomeMeasuredHeights {
    private final Map<String,Map<String,LastMeasuredHeight>> live=new HashMap<>();

    synchronized void observe(String source,Map<String,LastMeasuredHeight> readings) {
        if (readings.isEmpty()) return;
        var known=live.computeIfAbsent(source,id -> new HashMap<>());
        readings.forEach((id,height)->known.merge(id,height,LastMeasuredHeight::newest));
    }

    synchronized Map<String,LastMeasuredHeight> latest(String source,Map<String,LastMeasuredHeight> archived) {
        var current=live.getOrDefault(source,Map.of());
        if (current.isEmpty()) return archived;
        var merged=new HashMap<>(current);
        archived.forEach((id,h)->merged.merge(id,h,LastMeasuredHeight::newest));
        return Map.copyOf(merged);
    }
}
