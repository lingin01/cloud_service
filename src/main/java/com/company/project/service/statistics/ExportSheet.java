package com.company.project.service.statistics;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** 一个分表对应一个样本。列名、宽度和取值一起移动，Excel 和 CSV 共用同一列顺序。 */
record ExportSheet<T>(String name, String kind, boolean filter, String title, List<Column<T>> columns) {
    ExportSheet(String name, String kind, boolean filter, List<Column<T>> columns) {
        this(name, kind, filter, null, columns);
    }
    ExportSheet {
        columns = List.copyOf(columns);
        if (columns.isEmpty()) throw new IllegalArgumentException("分表至少需要一列");
    }

    record Column<T>(String label, int width, Integer decimals, Function<T, ?> value) {
        Column {
            if (label == null || label.isBlank() || width < 1 || width > 255)
                throw new IllegalArgumentException("列标题或宽度无效");
            if (decimals != null && (decimals < 0 || decimals > 10))
                throw new IllegalArgumentException("小数位数应在 0 到 10 之间");
            Objects.requireNonNull(value);
        }
    }

    static <T> Column<T> column(String label, int width, Function<T, ?> value) {
        return new Column<>(label, width, null, value);
    }

    static <T> Column<T> column(String label, int width, int decimals, Function<T, ?> value) {
        return new Column<>(label, width, decimals, value);
    }

    Object[] values(T source) {
        Object[] fields = new Object[columns.size()];
        for (int i = 0; i < fields.length; i++) fields[i] = columns.get(i).value().apply(source);
        return fields;
    }
}
