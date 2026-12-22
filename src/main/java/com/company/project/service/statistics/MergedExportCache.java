package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** 仅由串行导出线程使用。缓存已成功发布文件的元数据，用户身份、任务号和下载凭据不共享。 */
final class MergedExportCache {
    record Key(String systemId, String systemCode, String source, String unit, String template,
               ExportTaskBo.Selection filters, String epoch, String versions) {}
    private record Entry(long saved, Instant snapshot, String relative, String media, long bytes,
                         long rows, List<ExportTaskBo.TableCount> tables, FileTime modified, Object identity) {}
    private static final long TTL = Duration.ofMinutes(10).toNanos();
    private static final int LIMIT = 16;
    private final LinkedHashMap<Key,Entry> entries = new LinkedHashMap<>();
    private final LongSupplier nanos;
    private final Path root;

    MergedExportCache(Path root, LongSupplier nanos) {
        this.root = root;
        this.nanos = nanos;
    }

    // 外部历史修订可能直接改选点或速度。修订期间禁用复用，结束后切换独立的版本标记。
    static String epoch(Path marker) {
        try {
            String value = Files.readString(marker).strip();
            return value.matches("[0-9a-f]{32}") ? value : null;
        } catch (NoSuchFileException absent) {
            return "initial";
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
    }

    static Key key(ExportTaskBo task, String epoch, String versions) {
        if (!"RUN_MERGED".equals(task.exportType()) || epoch == null || versions == null || versions.isBlank()
                || task.systemId() == null || task.systemCode() == null || task.deviceId() == null
                || !task.hasCurrentFileTemplate()) return null;
        return new Key(task.systemId(), task.systemCode(), task.deviceId(), task.unit(),
                task.templateVersion(), task.filters(), epoch, versions);
    }

    private BasicFileAttributes attributes(String relative) throws IOException {
        Path path = root.resolve(relative).normalize();
        if (!root.equals(path.getParent()) || !path.toRealPath().startsWith(root.toRealPath()))
            throw new IOException("导出路径越界");
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    void remember(Key key, ExportTaskBo published) {
        if (key == null || !"SUCCESS".equals(published.state()) || published.files().size() != 1) return;
        var file = published.files().get(0);
        try {
            var attrs = attributes(file.relativePath());
            if (!attrs.isRegularFile() || attrs.size() != file.sizeBytes()) return;
            entries.remove(key);
            if (entries.size() >= LIMIT) entries.remove(entries.keySet().iterator().next());
            entries.put(key, new Entry(nanos.getAsLong(), published.snapshotAt(), file.relativePath(),
                    file.mediaType(), file.sizeBytes(), file.dataRows(), published.tableCounts(),
                    attrs.lastModifiedTime(), attrs.fileKey()));
        } catch (IOException | SecurityException ignored) {
            // 不影响已成功发布的任务。
        }
    }

    ExportTaskBo reuse(Key key, ExportTaskBo task) {
        if (key == null) return null;
        long now = nanos.getAsLong();
        entries.values().removeIf(entry -> now - entry.saved() >= TTL);
        var entry = entries.get(key);
        if (entry == null) return null;
        try {
            var attrs = attributes(entry.relative());
            if (attrs.isRegularFile() && attrs.size() == entry.bytes()
                    && attrs.lastModifiedTime().equals(entry.modified()) && Objects.equals(attrs.fileKey(), entry.identity())) {
                var file = new ExportTaskBo.File(UUID.randomUUID().toString(), ExportJobs.downloadName(task, ".xlsx"),
                        entry.relative(), entry.media(), entry.bytes(), entry.rows(), task.exportType());
                return task.toBuilder().state("SUCCESS").phase("PUBLISHED").finishedAt(Instant.now())
                        .snapshotAt(entry.snapshot()).processedRows(entry.rows()).outputRows(entry.rows())
                        .files(List.of(file)).tableCounts(entry.tables()).build();
            }
        } catch (IOException | SecurityException ignored) {
            // 文件已移走或不可用时重新生成。
        }
        entries.remove(key);
        return null;
    }
}
