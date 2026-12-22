package com.company.project.service.statistics;
import com.company.project.infrastructure.logging.MaintenanceLog;


import com.company.project.domain.bo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.repository.cleaning.ForceDataQueries.Cursor;
import com.company.project.repository.cleaning.ForceDataQueries.ForceFilter;
import com.company.project.repository.cleaning.ForceManagementData;
import com.company.project.repository.device.PageSystemRegistry;
import java.io.*;
import java.math.BigDecimal;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** 单实例受限导出器：一致数据库快照、逐批输出、完成后原子发布。 */
final class ExportJobs implements AutoCloseable {
    private static final int PAGE_SIZE = 500;
    // 运行快照和原始帧远大于扁平读数，独立限制每批驻留内存。
    static final int SNAPSHOT_PAGE = 64;
    private final java.util.function.BooleanSupplier available;

    private static final class RealtimePending extends RuntimeException {}

    private void beforePage() {
        if (available.getAsBoolean()) return;
        // 短暂并发允许提交线程先排空。持续积压则退出只读快照并回队，不持有长事务等待。
        long start=System.nanoTime();
        do {
            if (Thread.currentThread().isInterrupted()) throw new RealtimePending();
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
            if (available.getAsBoolean()) return;
        } while (System.nanoTime()-start < 1_200_000_000L);
        throw new RealtimePending();
    }
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    @FunctionalInterface
    private interface Report {
        long write(ExportJobs jobs, ExportTaskBo task, ExportRows writer) throws IOException;
    }

    // 每个业务类型只有一个构建入口。任务校验、列表权限和执行共用这份清单。
    private static final Map<String, Report> REPORTS = Map.ofEntries(
            Map.entry("RUN_ARCHIVE", ExportJobs::writeRunArchive),
            Map.entry("FORCE_DATA", ExportJobs::writeForceData),
            Map.entry("TOTAL_FORCE_RUNS", ExportJobs::writeTotalRuns),
            Map.entry("TOTAL_FORCE_HEIGHTS", ExportJobs::writeTotalHeights),
            Map.entry("FORCE_READINGS", ExportJobs::writeForceReadings),
            Map.entry("DEVICE_FORCE_TOTALS", ExportJobs::writeDeviceForceTotals),
            Map.entry("RUN_SIMPLE", ExportJobs::writeRunSimple),
            Map.entry("RUN_FULL", ExportJobs::writeRunFull),
            Map.entry("RUN_DETAIL", ExportJobs::writeRunDetail),
            Map.entry("PERIOD_STATISTICS", ExportJobs::writePeriodHeights),
            Map.entry("PERIOD_RUN_STATISTICS", ExportJobs::writePeriods),
            Map.entry("RUN_LIST", ExportJobs::writeRuns),
            Map.entry("RUN_MERGED", ExportJobs::writeMergedRuns),
            Map.entry("RUN_SAMPLES", ExportJobs::writeSamples),
            Map.entry("EXCEPTIONS", ExportJobs::writeEvents));
    private static final Set<String> TEMPLATES = REPORTS.keySet();

    long writeReport(ExportTaskBo task, ExportRows writer) throws IOException {
        Report report = REPORTS.get(task.exportType());
        if (report == null) throw new IllegalArgumentException("导出类型不支持");
        return report.write(this, task, writer);
    }
    private final RuntimeHistoryDao dao;
    private final ForceDataQueries forceData;
    private final PageSystemRegistry systems;
    private final Path root;
    private final String storeId;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final MergedExportCache mergedFiles;
    private static final Path HISTORY_EPOCH = Path.of("/run/smartwash-history-export-epoch");
    ExportJobs(RuntimeHistoryDao dao,PageSystemRegistry systems,String directory) {
        this(dao, systems, directory, null);
    }
    ExportJobs(RuntimeHistoryDao dao, PageSystemRegistry systems, String directory, ForceDataQueries forceData) {
        this(dao,systems,directory,forceData,()->true);
    }
    ExportJobs(RuntimeHistoryDao dao, PageSystemRegistry systems, String directory, ForceDataQueries forceData,
               java.util.function.BooleanSupplier available) {
        this.available=Objects.requireNonNull(available);
        this.dao=dao;this.systems=systems;this.forceData=forceData;
        try {
            root=Path.of(directory).toAbsolutePath().normalize();Files.createDirectories(root);
            mergedFiles = new MergedExportCache(root, System::nanoTime);
            lockChannel=FileChannel.open(root.resolve(".lock"),CREATE,WRITE);lock=lockChannel.tryLock();
            if(lock==null){lockChannel.close();throw new IOException("导出目录已被其他后端占用");}
            // 持久化目录标识，重启后可定位属于本目录的未完成任务。
            Path identity=root.resolve(".store-id");
            if(!Files.exists(identity))Files.writeString(identity,UUID.randomUUID().toString(),StandardCharsets.US_ASCII,CREATE_NEW);
            storeId=UUID.fromString(Files.readString(identity,StandardCharsets.US_ASCII).trim()).toString();
        } catch(IOException failure){throw new IllegalStateException("导出文件存储不可用",failure);}
    }
    /** 处理本存储目录遗留的运行中任务。 */
    void initialize() { dao.recoverExports(storeId,Instant.now()); }
    /** 创建与当前设备和账号绑定的任务入口。 */
    ExportAccess access(CleaningOperationContext context) {
        var system=systems.all().stream().filter(s->s.deviceId().equals(context.deviceId())).findFirst()
                .orElseThrow(()->new PageApiException(503,"SYSTEM_MAPPING_NOT_READY","系统档案未配置"));
        return new ExportAccess() {
            /** 按导出类型校验权限、筛选组合和数据规模，再持久化任务。 */
            public ExportTaskBo create(String request,String type,String unit,ExportTaskBo.Selection filters) {
                requirePermission(context,type);
                if (!TEMPLATES.contains(type)) throw new IllegalArgumentException("导出类型不支持");
                String content = newExportContent(context.deviceId(), type, unit, filters);
                if (Set.of("FORCE_DATA", "TOTAL_FORCE_RUNS", "TOTAL_FORCE_HEIGHTS", "RUN_ARCHIVE").contains(type)) {
                    businessData();
                    if (filters.startTime() != null && Duration.between(filters.startTime(), filters.endTime())
                            .compareTo(Duration.ofDays(366)) > 0)
                        throw new PageApiException(400, "EXPORT_LIMIT_EXCEEDED", "一次最多导出366天");
                }
                if("RUN_ARCHIVE".equals(type)) {
                    if(filters.direction()!=null||filters.motionRole()!=null||filters.levels()!=null||filters.period()!=null||filters.metric()!=null&&!"TENSION".equals(filters.metric()))
                        throw new PageApiException(400,"FILTER_NOT_SUPPORTED","运行高度明细只支持上行拉力及设备来源筛选");
                    if ("TOTAL_TENSION".equals(filters.tensionMetric()) && filters.scopeId() != null)
                        throw new PageApiException(400, "FILTER_NOT_SUPPORTED", "总拉力高度导出使用同一系统的已保存总力点");
                    if(filters.startTime()!=null&&dao.runs(context.deviceId(),filters.startTime(),filters.endTime(),filters.runResult(),0,1).total()>20000)
                        throw new PageApiException(422,"EXPORT_LIMIT_EXCEEDED","一次最多导出20000轮，请缩小范围");
                }
                if (Set.of("PERIOD_STATISTICS", "PERIOD_RUN_STATISTICS").contains(type)) validatePeriod(filters);
                if(!Set.of("t","kg").contains(unit))throw new IllegalArgumentException("导出单位不支持");
                if(filters.motionRole()!=null&&!Set.of("ALL_UP","PRODUCTION_UP").contains(filters.motionRole()))
                    throw new PageApiException(400,"MOTION_ROLE_NOT_SUPPORTED","当前PLC未提供恢复/检修上行角色，历史仅保存自动上行");
                if("RUN_LIST".equals(type)&&(filters.direction()!=null||filters.motionRole()!=null))
                    throw new PageApiException(400,"FILTER_NOT_SUPPORTED","运行列表按整轮结果筛选；方向及上行角色用于采样导出");
                if(Set.of("RUN_LIST","RUN_SAMPLES").contains(type)&&(filters.levels()!=null||filters.metric()!=null||filters.tensionMetric()!=null||filters.period()!=null)
                        ||"EXCEPTIONS".equals(type)&&(filters.runResult()!=null||filters.motionRole()!=null||filters.metric()!=null||filters.tensionMetric()!=null||filters.period()!=null)
                        ||Set.of("PERIOD_STATISTICS","PERIOD_RUN_STATISTICS").contains(type)&&(filters.runResult()!=null||filters.direction()!=null||filters.motionRole()!=null||filters.levels()!=null)
                        || "PERIOD_RUN_STATISTICS".equals(type) && (filters.tensionMetric() != null || filters.metric() != null))
                    throw new PageApiException(400,"FILTER_NOT_SUPPORTED","导出筛选条件不适用于当前导出类型");
                if(filters.recordCode()!=null && !ExportTaskBo.isSingleRunExport(type))requireRun(context.deviceId(),filters.recordCode());
                for(String code:filters.recordCodes())requireRun(context.deviceId(),code);
                for (String code : filters.eventCodes()) {
                    dao.event(context.deviceId(), code).filter(Event::alarm).orElseThrow(ExportJobs::missing);
                }
                return dao.createExport(ExportTaskBo.builder().taskCode("EXP-"+UUID.randomUUID()).requestId(request)
                        .systemCode(system.systemCode()).deviceId(context.deviceId()).operatorId(context.operatorId())
                        .exportContent(content)
                        .exportType(type).unit(unit).filters(filters).templateVersion(ExportTaskBo.currentTemplateVersion(type)).state("QUEUED").phase("QUEUED").createdAt(Instant.now()).build());
            }
            public Page<ExportTaskBo> list(String type,String state,int offset,int limit) {
                if (type != null) {
                    requirePermission(context, type);
                    return dao.exports(context.deviceId(), context.operatorId(), type, state, offset, limit);
                }
                var allowed = TEMPLATES.stream().filter(value -> context.permissions().contains(permission(value))).toList();
                return dao.exportsForTypes(context.deviceId(), context.operatorId(), allowed, state, offset, limit);
            }
            public ExportTaskBo task(String code) {
                var task=dao.export(context.deviceId(),context.operatorId(),code).orElseThrow(ExportJobs::missing);
                requirePermission(context,task.exportType());return task;
            }
            /** 仅开放成功任务的已发布文件，并核对路径和长度。 */
            public Download download(String task,String file) {
                var value=task(task);
                if(!"SUCCESS".equals(value.state()))throw new PageApiException(409,"EXPORT_NOT_FINISHED","文件尚未完整生成");
                if (!value.hasCurrentFileTemplate())
                    throw new PageApiException(409, "EXPORT_TEMPLATE_CHANGED", "请按当前展示口径重新生成该导出");
                var info=value.files().stream().filter(f->f.fileCode().equals(file)).findFirst().orElseThrow(ExportJobs::missing);
                try {
                    Path path=root.resolve(info.relativePath()).normalize();
                    if(!path.startsWith(root)||!path.toRealPath().startsWith(root.toRealPath())||!Files.isRegularFile(path))
                        throw missing();
                    if(Files.size(path)!=info.sizeBytes())throw new PageApiException(409,"EXPORT_FILE_CHANGED","导出文件与发布信息不一致");
                    return new Download(path,info.fileName(),info.mediaType(),info.sizeBytes());
                }catch(IOException unavailable){throw missing();}
            }
        };
    }
    /** 异常导出使用告警读取权限，其他类型使用设备读取权限。 */
    private static void requirePermission(CleaningOperationContext context,String type) {
        if (!context.permissions().contains(permission(type)))
            throw new org.springframework.security.access.AccessDeniedException("没有导出权限");
    }
    private static String permission(String type) {
        return switch (type) {
            case "RUN_SAMPLES" -> "diagnostics:read";
            case "EXCEPTIONS" -> "alarm:read";
            default -> "device:read";
        };
    }
    private Run requireRun(String device,String code) {return dao.run(device,code).orElseThrow(ExportJobs::missing);}
    private static PageApiException missing(){return new PageApiException(404,"EXPORT_NOT_FOUND","任务、文件或源记录不存在或不属于当前账号/系统");}
    // 同一目录只有一个工作线程。提交确认丢失时，先在下一轮回查并补记，不能删除可能已发布的文件。
    private ExportTaskBo pendingResult;

    private void saveResult(ExportTaskBo result) {
        pendingResult=result;
        dao.updateExport(result);
        pendingResult=null;
    }

    /** 版本核验与正文读取使用同一个只读事务。命中时连临时工作簿也不创建。 */
    private final class Generation implements AutoCloseable {
        private ExportRows writer;
        private MergedExportCache.Key key;
        private ExportTaskBo reused;
        private long rows;

        void read(ExportTaskBo task) {
            boolean merged = "RUN_MERGED".equals(task.exportType());
            if (merged) {
                beforePage();
                var epoch = MergedExportCache.epoch(HISTORY_EPOCH);
                if (epoch != null) {
                    var version = businessData().management().mergedExportVersion(task.deviceId(),
                            task.filters().startTime(), cutoff(task.filters().endTime(), task.snapshotAt()));
                    key = MergedExportCache.key(task, epoch, version);
                    reused = mergedFiles.reuse(key, task);
                    if (reused != null) return;
                }
            }
            try {
                writer = new ExportRows(root, ExportTaskBo.isRunWorkbook(task.exportType()) || merged);
                rows = writeReport(task, writer);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        ExportTaskBo publish(ExportTaskBo task) throws IOException {
            if (reused != null) return reused;
            var result = writer.finish();
            String relative = task.taskCode() + result.extension();
            Path destination = root.resolve(relative);
            try {
                Files.move(result.path(), destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(result.path(), destination);
            }
            var info = new ExportTaskBo.File(UUID.randomUUID().toString(), downloadName(task, result.extension()),
                    relative, result.mediaType(), Files.size(destination), rows, task.exportType());
            return task.toBuilder().state("SUCCESS").phase("PUBLISHED").finishedAt(Instant.now())
                    .processedRows(rows).outputRows(rows).files(List.of(info)).tableCounts(result.tables()).build();
        }

        @Override public void close() throws IOException {
            if (writer != null) writer.close();
        }
    }

    /** 领取一项导出，按数据库快照生成临时文件，再发布结果。 */
    synchronized void cycle() {
        if (pendingResult!=null) {
            dao.retryExportResult(pendingResult);
            pendingResult=null;
        }
        if (!available.getAsBoolean()) return;
        var claimed=dao.claimExport(storeId);if(claimed.isEmpty())return;
        ExportTaskBo task=claimed.get().toBuilder().templateVersion(ExportTaskBo.currentTemplateVersion(claimed.get().exportType())).snapshotAt(Instant.now()).phase("GENERATING").build();
        ExportTaskBo completed=null;
        long count = 0;
        var generation = new Generation();
        try (generation) {
            dao.updateExport(task);
            dao.exportSnapshot(() -> generation.read(task));
            count = generation.rows;
            completed = generation.publish(task);
        // 周期统计未就绪时重新排队，超过等待上限后结束任务。
        } catch(RealtimePending pending) {
            // writer 已关闭并清理半成品。下次重新领取同一任务、建立新的一致快照，不接续半个工作簿。
            saveResult(task.toBuilder().state("QUEUED").phase("QUEUED").snapshotAt(null)
                    .processedRows(0).outputRows(0).files(List.of()).build());
            return;
        } catch(StatisticsPending pending) {
            if(Duration.between(task.createdAt(),Instant.now()).compareTo(Duration.ofMinutes(20))>0)
                saveResult(task.toBuilder().state("FAILED").phase("FAILED").finishedAt(Instant.now()).errorCode("STATISTICS_TIMEOUT").errorMessage("对应周期统计尚未准备好，请稍后重新导出").outputRows(0).files(List.of()).build());
            else saveResult(task.toBuilder().state("QUEUED").phase("WAITING_STATISTICS").build());
            return;
        } catch(Exception failure) {
            if (completed == null) {
                saveResult(task.toBuilder().state("FAILED").phase("FAILED").finishedAt(Instant.now()).processedRows(count)
                        .outputRows(0).files(List.of()).errorCode(failure instanceof PageApiException api?api.errorCode():"EXPORT_FAILED")
                        .errorMessage(failure instanceof PageApiException api?api.getMessage():"导出未完成，请核对数据及存储后重新创建任务").build());
                org.slf4j.LoggerFactory.getLogger(ExportJobs.class).error("导出任务失败 {}",task.taskCode(),failure);
                return;
            }
            MaintenanceLog.BUSINESS.warn("导出成品已生成，临时文件清理失败，任务 {}",task.taskCode(),failure);
        }
        saveResult(completed);
        if (generation.reused == null) {
            mergedFiles.remember(generation.key, completed);
            MaintenanceLog.BUSINESS.info("导出文件已生成，任务 {}，类型 {}，输出 {} 行",task.taskCode(),task.exportType(),count);
        } else {
            MaintenanceLog.BUSINESS.info("导出文件已复用，任务 {}，行数 {}",task.taskCode(),completed.outputRows());
        }
    }
    static String downloadName(ExportTaskBo task, String extension) {
        boolean merged = "RUN_MERGED".equals(task.exportType());
        if (merged || ExportTaskBo.isRunWorkbook(task.exportType())) {
            String report = merged ? "合并总表" : "单次运行记录";
            var date = task.createdAt().atZone(BUSINESS_ZONE).toLocalDate();
            return "rp310自清洁智能体装备_" + report + "_" + date + extension;
        }
        if (task.exportContent() != null) {
            String content = task.exportContent().replaceAll("[^\\p{L}\\p{N} ._（）-]", "_").strip();
            if (content.codePointCount(0, content.length()) > 55)
                content = content.substring(0, content.offsetByCodePoints(0,55));
            return task.createdAt().atZone(BUSINESS_ZONE).toLocalDate() + "（" + content + "）" + extension;
        }
        var zone = ZoneId.of("Asia/Shanghai");
        var dateTime = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(zone);
        var filters = task.filters();
        String range = filters.startDate() != null ? filters.startDate() + "至" + filters.endDate().minusDays(1)
                : filters.startTime() != null ? filters.startTime().atZone(zone).toLocalDate() + "至"
                        + filters.endTime().minusNanos(1).atZone(zone).toLocalDate()
                : filters.recordCode() != null ? filters.recordCode() : "所选记录";
        String business = switch (task.exportType()) {
            case "RUN_LIST" -> "运行记录";
            case "RUN_ARCHIVE", "FORCE_DATA" -> "拉力明细";
            case "TOTAL_FORCE_RUNS" -> "总拉力概要";
            case "TOTAL_FORCE_HEIGHTS" -> "总拉力高度明细";
            case "PERIOD_RUN_STATISTICS" -> "周期运行统计";
            case "RUN_SAMPLES" -> "采样诊断";
            case "EXCEPTIONS" -> "告警记录";
            default -> "高度统计";
        };
        String shortCode = task.taskCode().substring(task.taskCode().length() - 8);
        String name = String.join("_", task.systemCode(), business, range, dateTime.format(task.snapshotAt()), shortCode);
        return name.replaceAll("[^\\p{L}\\p{N}._-]", "_") + extension;
    }

    private ForceDataQueries businessData() {
        if (forceData == null)
            throw new PageApiException(503, "FORCE_DATA_NOT_READY", "已保存拉力查询尚未就绪");
        return forceData;
    }

    private static String mergedRange(ExportTaskBo.Selection selection) {
        var start=selection.startTime().atZone(BUSINESS_ZONE).toLocalDate();
        var last=selection.endTime().atZone(BUSINESS_ZONE).toLocalDate().minusDays(1);
        return start.equals(last)?start.toString():start+"至"+last;
    }

    private String newExportContent(String scope, String type, String unit, ExportTaskBo.Selection selection) {
        if ("RUN_MERGED".equals(type)) {
            var from=selection.startTime();
            var to=selection.endTime();
            if (!"t".equals(unit) || from==null || to==null || !from.isBefore(to)
                    || !LocalTime.MIDNIGHT.equals(from.atZone(BUSINESS_ZONE).toLocalTime())
                    || !LocalTime.MIDNIGHT.equals(to.atZone(BUSINESS_ZONE).toLocalTime()))
                throw new PageApiException(400,"INVALID_DATE_RANGE","请选择有效的北京时间日期范围");
            // 界面含起止当天，接口的结束时间是最后一天的次日零点。
            var endExclusive = from.atZone(BUSINESS_ZONE).toLocalDate().plusMonths(2);
            if (to.atZone(BUSINESS_ZONE).toLocalDate().isAfter(endExclusive))
                throw new PageApiException(400, "EXPORT_LIMIT_EXCEEDED",
                        "运行记录一次最多导出 2 个月，结束日期最晚可选 " + endExclusive.minusDays(1));
            businessData();
            return "单次运行记录合并总表-"+mergedRange(selection);
        }
        boolean runDetail = ExportTaskBo.isSingleRunExport(type);
        if (!runDetail && !ExportTaskBo.isForceManagementType(type)) return null;
        if (!"t".equals(unit)) throw new PageApiException(400,"INVALID_FORCE_UNIT","此导出使用吨");
        if (!runDetail) return null; // 管理导出的校验和名称在首次任务登记时生成。
        var data = businessData().management();
        if (selection.recordCode() == null) throw new PageApiException(400,"RUN_REQUIRED","请选择运行记录");
        var run = data.run(scope, selection.recordCode()).orElseThrow(ExportJobs::missing);
        if (ExportTaskBo.isRunWorkbook(type)) {
            String start = run.startedAt() == null ? "" : java.time.format.DateTimeFormatter
                    .ofPattern("yyyyMMdd-HHmmss").withZone(BUSINESS_ZONE).format(run.startedAt());
            return "单次运行记录-" + ("RUN_SIMPLE".equals(type) ? "简洁版" : "明细版")
                    + (start.isEmpty() ? "" : "-" + start);
        }
        return "运行记录" + Objects.toString(run.runNo(), run.recordCode()) + "详情";
    }

    private static ForceManagementData.Filter managementFilter(ExportTaskBo.Selection filters) {
        ForceManagementData.requireManagementWindow(filters.startTime(),filters.endTime());
        return new ForceManagementData.Filter(filters.startTime(),filters.endTime(),filters.deviceId(),filters.sourceKey(),null);
    }

    private long writeForceReadings(ExportTaskBo task, ExportRows writer) throws IOException {
        var filter = managementFilter(task.filters());
        var output = writer.open(ManagementSheets.readings());
        return writeManagementPages(after -> businessData().management()
                        .rows(task.deviceId(), filter, false, after, 0, PAGE_SIZE, false).entries(),
                (index, row) -> output.write(new ManagementSheets.Reading(index, row)));
    }

    private long writeDeviceForceTotals(ExportTaskBo task, ExportRows writer) throws IOException {
        var filter = managementFilter(task.filters());
        var output = writer.open(ManagementSheets.deviceTotals());
        return writeManagementPages(after -> businessData().management()
                        .rows(task.deviceId(), filter, true, after, 0, PAGE_SIZE, false).entries(),
                (index, row) -> output.write(new ManagementSheets.Reading(index, row)));
    }

    @FunctionalInterface
    private interface ReadingWriter {
        void write(long index, ForceManagementData.Row row) throws IOException;
    }

    static void requireExportSpace(long usable){
        if(usable<1024L*1024*1024)throw new PageApiException(503,"EXPORT_DISK_LOW",
                "导出盘或临时盘可用空间不足 1 GiB，请联系维护人员");
    }
    private long writeManagementPages(
            java.util.function.Function<ForceManagementData.Cursor,List<ForceManagementData.Row>> page,
            ReadingWriter output)throws IOException{
        long started=System.nanoTime();
        var storage=Files.getFileStore(root);
        var temporary=Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir")));
        return writePages(after->{
            if(Thread.currentThread().isInterrupted() || System.nanoTime()-started>Duration.ofMinutes(5).toNanos())
                throw new PageApiException(503,"EXPORT_TIME_LIMIT","本次拉力导出耗时过长，请缩短日期或选择单台设备");
            try{
                requireExportSpace(storage.getUsableSpace());
                requireExportSpace(temporary.getUsableSpace());
            }catch(IOException error){throw new UncheckedIOException(error);}
            return page.apply(after);
        },output);
    }

    private long writePages(
            java.util.function.Function<ForceManagementData.Cursor, List<ForceManagementData.Row>> page,
            ReadingWriter output) throws IOException {
        ForceManagementData.Cursor after = null;
        long count = 0;
        while (true) {
            beforePage();
            var rows = page.apply(after);
            for (var row : rows) output.write(++count, row);
            if (rows.size() < PAGE_SIZE) return count;
            after = rows.get(rows.size() - 1).cursor();
        }
    }

    private Run exportRun(ExportTaskBo task) {
        return businessData().management().run(task.deviceId(), task.filters().recordCode())
                .orElseThrow(ExportJobs::missing);
    }

    private List<com.company.project.domain.bo.page.PageSystemBo.Winch> selectedWinches(ExportTaskBo task) {
        var devices = system(task).winches();
        var slots = task.filters().winchSlots();
        if (slots == null) return devices;
        var selected = devices.stream().filter(w -> slots.contains(w.groupNo()))
                .sorted(Comparator.comparing(w -> w.groupNo())).toList();
        if (selected.size() != slots.size())
            throw new PageApiException(400, "INVALID_WINCH_SELECTION", "所选动力设备已变化，请重新选择");
        return selected;
    }

    private long writeRunSimple(ExportTaskBo task, ExportRows writer) throws IOException {
        Run run = exportRun(task);
        long count = writeSingleRunOverview(writer, singleRunOverview(task, run));
        for (var winch : selectedWinches(task))
            count += RunWorkbookSheets.simple(businessData().management(), task.deviceId(), run.recordCode(), winch.groupNo(), writer);
        return count;
    }

    private long writeRunFull(ExportTaskBo task, ExportRows writer) throws IOException {
        Run run = exportRun(task);
        var items = singleRunOverview(task, run);
        // 明细版首页汇总整轮所有传感器，勾选设备只限制后续动力分表。
        for (var winch : system(task).winches()) {
            int slot = winch.groupNo();
            for (int rope = 1; rope <= 2; rope++) {
                var metric = run.displayedForce("W" + slot, "ROPE" + rope);
                String label = "传感器" + slot + "-" + rope;
                boolean valid = metric != null;
                items.add(new RunWorkbookSheets.Item(label + "最大拉力（吨）", valid ? ForceReadingPrecision.tonnes(metric.maximum()) : null));
                items.add(new RunWorkbookSheets.Item(label + "最小拉力（吨）", valid ? ForceReadingPrecision.tonnes(metric.minimum()) : null));
            }
        }
        long count = writeSingleRunOverview(writer, items);
        for (var winch : selectedWinches(task))
            count += RunWorkbookSheets.full(businessData().management(), task.deviceId(), run.recordCode(), winch.groupNo(), writer);
        return count;
    }

    private record Speeds(BigDecimal up,BigDecimal down) {}
    private Speeds appliedSpeeds(ExportTaskBo task, Run run) {
        var settings = run.configuration().get("settingsApplied");
        var up = settingNumber(settings, "groupSpeedMetersPerMinute");
        var down = settingNumber(settings, "downSpeedMetersPerMinute");
        if (up == null || down == null) {
            var archived = businessData().management().archivedSpeeds(task.deviceId(), run.recordCode())
                    .orElse(new ForceManagementData.ArchivedSpeeds(null, null, false));
            if (up == null) up = archived.up();
            if (down == null) down = archived.down();
            down = HistoricalExportValues.down(task.systemCode(), run.recordCode(), up, down, archived.independent());
        }
        return new Speeds(ForceReadingPrecision.speed(up),ForceReadingPrecision.speed(down));
    }

    private List<RunWorkbookSheets.Item> singleRunOverview(ExportTaskBo task, Run run) {
        var timing = HistoricalExportValues.timing(task.systemCode(), run);
        var speeds=appliedSpeeds(task,run);
        // 代表高度曲线的极值和均值可能与整轮不同。优先取同一批次已归档的整机总力统计。
        var total = run.displayedTotal();
        boolean valid = total != null;
        return new ArrayList<>(List.of(
                new RunWorkbookSheets.Item("实际开始时间（北京时间）", run.startedAt() == null ? null
                        : LocalDateTime.ofInstant(run.startedAt(), BUSINESS_ZONE).withNano(0)),
                new RunWorkbookSheets.Item("本轮运行用时（上行＋下行）", timing.motion().exported()),
                new RunWorkbookSheets.Item("本轮等待用时", timing.waiting().exported()),
                new RunWorkbookSheets.Item("运行结果", runResultLabel(run)),
                new RunWorkbookSheets.Item("设定上行速度（米/分）", speeds.up()),
                new RunWorkbookSheets.Item("设定下行速度（米/分）", speeds.down()),
                new RunWorkbookSheets.Item("传感器最大总拉力（吨）", valid ? ForceReadingPrecision.tonnes(total.maximum()) : null),
                new RunWorkbookSheets.Item("传感器最小总拉力（吨）", valid ? ForceReadingPrecision.tonnes(total.minimum()) : null),
                new RunWorkbookSheets.Item("传感器平均总拉力（吨）", valid ? ForceReadingPrecision.tonnes(total.average()) : null)));
    }

    private static long writeSingleRunOverview(ExportRows writer, List<RunWorkbookSheets.Item> items) throws IOException {
        var summary = writer.open(RunWorkbookSheets.overview());
        for (var item : items) summary.write(item);
        return items.size();
    }
    private long writeRunDetail(ExportTaskBo task, ExportRows writer) throws IOException {
        Run run = exportRun(task);
        long overview = writeRunOverview(task, run, writer);
        var filter = new ForceManagementData.Filter(null, null, null, null, run.recordCode());
        var readings = writer.open(ManagementSheets.runRepresentatives());
        long details = writePages(after -> businessData().management()
                        .representativeRows(task.deviceId(), filter, after, PAGE_SIZE).entries(),
                (index, row) -> readings.write(new ManagementSheets.Reading(index, row)));
        var totals = writer.open(ManagementSheets.runTotals());
        long devices = writePages(after -> businessData().management()
                        .rows(task.deviceId(), filter, true, after, 0, PAGE_SIZE, false).entries(),
                (index, row) -> totals.write(ManagementSheets.Total.device(index, row)));
        return overview + details + writeRunSystemTotals(task, run, devices, totals);
    }
    private long writeRunOverview(ExportTaskBo task, Run run, ExportRows writer) throws IOException {
        writer.table("运行概况", "RUN_OVERVIEW", false, 40, 62);
        writer.row("项目", "内容");
        var settings = run.configuration().get("settingsApplied");
        var total = run.displayedTotal();
        writer.row("运行编号", run.runNo());
        writer.row("实际开始时间（北京时间）", run.startedAt());
        writer.row("实际结束时间（北京时间）", run.endedAt());
        var timing = HistoricalExportValues.timing(task.systemCode(), run);
        writer.row("本轮运行用时", timing.motion().exported());
        writer.row("本轮等待用时", timing.waiting().exported());
        writer.row("运行结果", runResultLabel(run));
        writer.row("设定速度（米/分）", ForceReadingPrecision.speed(settingNumber(settings,"groupSpeedMetersPerMinute")));
        writer.row("运行间隔（秒）", settingNumber(settings,"intervalSeconds"));
        writer.row("系统总最大拉力（吨）", total == null ? null : ForceReadingPrecision.tonnes(total.maximum()));
        writer.row("系统总最小拉力（吨）", total == null ? null : ForceReadingPrecision.tonnes(total.minimum()));
        long count = 10;
        for (var winch : system(task).winches()) {
            for (String source : List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL")) {
                var metric = run.displayedForce("W" + winch.groupNo(), source);
                if (metric == null) continue;
                String label = winch.winchName() + " " + metricLabel(source);
                writer.row(label + "最大拉力（吨）", ForceReadingPrecision.tonnes(metric.maximum()));
                writer.row(label + "最小拉力（吨）", ForceReadingPrecision.tonnes(metric.minimum()));
                count += 2;
            }
        }
        return count;
    }

    private static BigDecimal settingNumber(Object settings, String field) {
        if (settings instanceof CleaningSettingsBo value) {
            if ("downSpeedMetersPerMinute".equals(field)) return value.downSpeedMetersPerMinute();
            if (!"intervalSeconds".equals(field)) return value.groupSpeedMetersPerMinute();
            return value.intervalSeconds() == null ? null : BigDecimal.valueOf(value.intervalSeconds());
        }
        if (settings instanceof Map<?,?> values && values.get(field) instanceof Number value) {
            return new BigDecimal(value.toString());
        }
        return null;
    }

    private long writeRunSystemTotals(ExportTaskBo task, Run run, long count,
                                      ExportRows.Rows<ManagementSheets.Total> writer) throws IOException {
        long after = 0;
        for (;;) {
            beforePage();
            var heights = businessData().management().systemTotals(task.deviceId(), run.recordCode(), after, PAGE_SIZE);
            for (var row : heights) {
                String basis = "COMMON_UP_V1".equals(row.basis()) ? "同批八绳代表高度" : ForceDataQueries.SAVED_TOTAL_BASIS.equals(row.basis()) ? "已存同步代表高度" : "已存运行参与设备高度";
                writer.write(new ManagementSheets.Total(++count, "系统", "系统总拉力",
                        row.heightM(), row.forceT(), null, row.sampledAt(), basis));
            }
            if (heights.size() < PAGE_SIZE) return count;
            after = heights.get(heights.size() - 1).id();
        }
    }

    private long writeForceData(ExportTaskBo task, ExportRows csv) throws IOException {
        var selection = task.filters();
        forceHeader(task, csv);
        var filter = new ForceFilter(selection.startTime(), cutoff(selection.endTime(), task.snapshotAt()),
                selection.operationMode(), selection.source(), selection.deviceId(), selection.componentId(),
                selection.recordCode(), selection.heightMin(), selection.heightMax(), null, null);
        long rows = forceRows(task, csv, filter, selection.sampleIds());
        if (!selection.sampleIds().isEmpty() && rows != selection.sampleIds().size())
            throw new PageApiException(404, "EXPORT_SELECTION_UNAVAILABLE", "所选记录不存在、已作废或超出查询范围");
        return rows;
    }

    /** 兼容现有运行页入口，旧请求的设备编号和来源仅用于筛选已保存的业务行。 */
    private long writeRunArchive(ExportTaskBo task, ExportRows csv) throws IOException {
        var selection = task.filters();
        boolean systemTotal = "TOTAL_TENSION".equals(selection.tensionMetric());
        if (systemTotal) totalHeightHeader(task, csv);
        else forceHeader(task, csv);
        long rows = 0;
        for (int offset = 0; ; offset += SNAPSHOT_PAGE) {
            var records = selectedRuns(task, offset);
            for (Run run : records) {
                if (!matches(run,selection.runResult())) continue;
                if (!run.startedAt().isBefore(task.snapshotAt())) continue;
                if (systemTotal) {
                    rows += totalHeightRows(task, csv, run.recordCode(), run.runNo());
                } else {
                    String source = "SERVO_TENSION".equals(selection.tensionMetric()) ? "MOTOR" : "SENSOR";
                    Integer slot = switch (Objects.toString(selection.tensionMetric(), "")) {
                        case "WINCH_TENSION" -> 1;
                        case "TRACTION_ROPE_TENSION" -> 2;
                        default -> null;
                    };
                    var filter = new ForceFilter(selection.startTime(), cutoff(selection.endTime(), task.snapshotAt()),
                            null, source, null, null, run.recordCode(), null, null, selection.scopeId(), slot);
                    rows += forceRows(task, csv, filter, List.of());
                }
            }
            if (records.size() < SNAPSHOT_PAGE) return rows;
        }
    }

    private static void forceHeader(ExportTaskBo task, ExportRows csv) throws IOException {
        csv.row("系统编号", "记录编号", "运行编号", "动力设备", "部件", "来源", "操作模式", "采样时间（北京时间）",
                "高度（m）", "拉力（" + task.unit() + "）", "速度（m/min）");
    }

    private long forceRows(ExportTaskBo task, ExportRows csv, ForceFilter filter, List<Long> selected) throws IOException {
        if (filter.from() != null && !filter.from().isBefore(filter.to())) return 0;
        Cursor after = null;
        long count = 0;
        for (;;) {
            beforePage();
            var rows = businessData().forces(task.deviceId(), filter, selected, after, 0, PAGE_SIZE).entries();
            for (var row : rows) {
                csv.row(row.systemCode(), row.forceNo(), row.runNo(), row.deviceName(), row.componentName(),
                        sourceLabel(row.source()), modeLabel(row.operationMode()), row.sampledAt(), row.heightM(),
                        force(row.displayValue(), task.unit()), row.speedMPerMinute());
                count++;
            }
            if (rows.size() < PAGE_SIZE) return count;
            var last = rows.get(rows.size() - 1);
            after = new Cursor(last.sampledAt(), Long.parseLong(last.id()));
        }
    }

    private long writeTotalRuns(ExportTaskBo task, ExportRows csv) throws IOException {
        csv.row("系统编号", "运行编号", "开始时间（北京时间）", "运行结果", "最大总拉力（" + task.unit() + "）",
                "最大值高度（m）", "最小总拉力（" + task.unit() + "）", "最小值高度（m）",
                "平均总拉力（" + task.unit() + "）", "数据截止时间（北京时间）");
        var selection = task.filters();
        List<String> codes = selection.recordCode() == null ? selection.recordCodes() : List.of(selection.recordCode());
        Instant end = cutoff(selection.endTime(), task.snapshotAt());
        if (selection.startTime() != null && !selection.startTime().isBefore(end)) return 0;
        Cursor after = null;
        long count = 0;
        for (;;) {
            beforePage();
            var rows = businessData().totals(task.deviceId(), selection.startTime(), end, codes,
                    selection.runResult(), after, 0, PAGE_SIZE).entries();
            for (var row : rows) {
                csv.row(row.systemCode(), row.runNo(), row.startedAt(), runResultLabel(row.result()),
                        force(row.maximum(), task.unit()), row.maximumHeightM(), force(row.minimum(), task.unit()),
                        row.minimumHeightM(), force(row.average(), task.unit()), row.asOf());
                count++;
            }
            if (rows.size() < PAGE_SIZE) return count;
            var last = rows.get(rows.size() - 1);
            after = new Cursor(last.startedAt(), Long.parseLong(last.id()));
        }
    }

    private long writeTotalHeights(ExportTaskBo task, ExportRows csv) throws IOException {
        Run run = requireRun(task.deviceId(), task.filters().recordCode());
        totalHeightHeader(task, csv);
        return totalHeightRows(task, csv, run.recordCode(), run.runNo());
    }

    private static void totalHeightHeader(ExportTaskBo task, ExportRows csv) throws IOException {
        csv.row("系统编号", "运行编号", "高度（m）", "总拉力（" + task.unit() + "）", "采样时间（北京时间）");
    }

    private long totalHeightRows(ExportTaskBo task, ExportRows csv, String recordCode, String runNo) throws IOException {
        Long after = null;
        long count = 0;
        for (;;) {
            beforePage();
            var rows = businessData().totalHeights(task.deviceId(), recordCode, task.filters().heightMin(),
                    task.filters().heightMax(), after, PAGE_SIZE);
            for (var row : rows) {
                if (row.sampledAt() == null || row.sampledAt().isBefore(task.snapshotAt())) {
                    csv.row(task.systemCode(), runNo, row.heightM(), force(row.displayValue(), task.unit()), row.sampledAt());
                    count++;
                }
            }
            if (rows.size() < PAGE_SIZE) return count;
            after = Long.valueOf(rows.get(rows.size() - 1).id());
        }
    }

    private static Instant cutoff(Instant end, Instant snapshot) {
        return end != null && end.isBefore(snapshot) ? end : snapshot;
    }

    private static String sourceLabel(String source) {
        return "MOTOR".equals(source) ? "电机" : "SENSOR".equals(source) ? "传感器" : null;
    }

    private static String modeLabel(String mode) {
        return "AUTO".equals(mode) ? "自动" : "MANUAL".equals(mode) ? "手动" : null;
    }

    private static String runResultLabel(Run run) {
        if (com.company.project.domain.bo.telemetry.RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())
                || com.company.project.domain.bo.telemetry.RunHistoryBo.ASCENT_BEFORE_GAP.equals(run.endReason()))
            return "上行已完成";
        return runResultLabel(run.result());
    }

    private static String runResultLabel(String result) {
        if (result == null) return null;
        return switch (result) {
            case "NORMAL_COMPLETED" -> "正常完成";
            case "ABNORMAL_COMPLETED" -> "异常完成";
            case "ABNORMAL_ENDED" -> "异常结束";
            default -> null;
        };
    }

    /** 按指定轮次或时间条件分页取数，供运行类导出共用。 */
    /** 对显式指定的编号按原顺序只遍历一次。过滤放在读取本批之后，空结果批也继续翻页。 */
    private List<Run> selectedRuns(ExportTaskBo task,int offset) {
        beforePage();
        var filter=task.filters();
        if(filter.recordCode()!=null)return offset==0?List.of(requireRun(task.deviceId(),filter.recordCode())):List.of();
        if(!filter.recordCodes().isEmpty()) {
            var codes=filter.recordCodes();
            return codes.subList(offset,Math.min(codes.size(),offset+SNAPSHOT_PAGE)).stream()
                    .map(c->requireRun(task.deviceId(),c)).toList();
        }
        int limit=SNAPSHOT_PAGE;
        if(filter.startTime()==null||filter.endTime()==null)throw new IllegalArgumentException("缺少明确的运行时间范围");
        var end = cutoff(filter.endTime(), task.snapshotAt());
        if (!filter.startTime().isBefore(end)) return List.of();
        if ("RUN_LIST".equals(task.exportType()))
            return dao.endedRuns(task.deviceId(),filter.startTime(),end,filter.runResult(),offset,limit).entries();
        return dao.runs(task.deviceId(),filter.startTime(),end,filter.runResult(),offset,limit).entries();
    }
    private static boolean matches(Run run,String result) {
        return result==null||"COMPLETED".equals(result)&&Set.of("NORMAL_COMPLETED","ABNORMAL_COMPLETED").contains(run.result()==null?"":run.result())
                ||Set.of("INCOMPLETE","FAULT_TERMINATED").contains(result)&&"ABNORMAL_ENDED".equals(run.result())||result.equals(run.result());
    }
    private com.company.project.domain.bo.page.PageSystemBo system(ExportTaskBo task) {
        return systems.all().stream().filter(system -> system.deviceId().equals(task.deviceId())).findFirst()
                .orElseThrow(() -> new PageApiException(503, "SYSTEM_MAPPING_NOT_READY", "系统档案未配置"));
    }
    private String scopeCode(ExportTaskBo task,String scope) {
        var system=system(task);
        return system.winches().stream().filter(w->w.winchId().equals(scope)).map(w->w.winchCode()).findFirst().orElse(system.systemCode());
    }
    /** 与历史列表使用相同的可见范围。在同一导出快照内从最早一页反向遍历，按开始时间升序输出。 */
    private long writeMergedRuns(ExportTaskBo task, ExportRows writer) throws IOException {
        var from=task.filters().startTime();
        var to=cutoff(task.filters().endTime(), task.snapshotAt());
        var scope=task.deviceId();
        long remaining=from.isBefore(to)?dao.historyRuns(scope,from,to,null,"ALL",false,0,1).total():0;
        if (remaining==0) throw new PageApiException(422,"NO_HISTORY_RUNS","所选日期范围暂无可导出的运行记录");
        if (remaining>1_000_000) throw new PageApiException(422,"EXPORT_LIMIT_EXCEEDED","运行记录过多，请缩小日期范围");
        var data=businessData().management();
        var book=writer.mergedWorkbook();
        while (remaining>0) {
            beforePage();
            int size=(int)Math.min(remaining,SNAPSHOT_PAGE);
            remaining-=size;
            var page=dao.historyRuns(scope,from,to,null,"ALL",false,(int)remaining,size).entries();
            if (page.size()!=size) throw new IOException("运行记录快照不完整");
            for (int i=size-1;i>=0;i--) {
                beforePage();
                var run=page.get(i);
                var start=LocalDateTime.ofInstant(run.startedAt(),BUSINESS_ZONE);
                var speeds=appliedSpeeds(task,run);
                String result=runResultLabel(run);
                if (result==null && "INTERRUPTED".equals(run.state())) result="通信中断";
                book.summary(run,start,result,speeds.up(),speeds.down(),HistoricalExportValues.timing(task.systemCode(),run));
                for (int slot=1;slot<=4;slot++) {
                    beforePage();
                    for (var line:RunWorkbookSheets.representatives(data,scope,run.recordCode(),slot))
                        book.point(start,slot,line);
                }
            }
        }
        return book.complete();
    }

    /** 输出轮次时间、结果和运行汇总。 */
    private long writeRuns(ExportTaskBo task,ExportRows csv) throws IOException {
        csv.row("系统编号", "运行编号", "开始时间（北京时间）", "结束时间（北京时间）", "运行结果",
                "本轮运行用时", "本轮等待用时",
                "最小总拉力（" + task.unit() + "）", "最大总拉力（" + task.unit() + "）");
        long rows=0;
        for(int offset=0;;offset+=SNAPSHOT_PAGE) {
            var records=selectedRuns(task,offset);
            for(var run:records) {
                if(!matches(run,task.filters().runResult())) continue;
                if (!"ENDED".equals(run.state()) || run.result()==null || !run.startedAt().isBefore(task.snapshotAt())) continue;
                var metric=run.displayedTotal();
                var timing = HistoricalExportValues.timing(task.systemCode(), run);
                csv.row(task.systemCode(),run.runNo(),run.startedAt(),run.endedAt(),runResultLabel(run),
                        timing.motion().exported(),timing.waiting().exported(),
                        metric==null?null:force(metric.minimum(),task.unit()),metric==null?null:force(metric.maximum(),task.unit()));
                rows++;
            }
            if(records.size()<SNAPSHOT_PAGE)break;
        }
        return rows;
    }
    /** 按轮次逐页输出采样明细。 */
    private long writeSamples(ExportTaskBo task,ExportRows csv) throws IOException {
        List<Object> header=new ArrayList<>(List.of("systemCode","recordCode","sampleKey","sequence","sampledAt","systemTotalForce","forceUnit"));
        for(int i=1;i<=4;i++)for(String field:List.of("winchCode","heightNode","targetHeight","actualHeight","direction","encoderRaw","axisSeconds","sensor1Code","sensor1Raw","sensor1Force",
                "sensor2Code","sensor2Raw","sensor2Force","totalForce","motorRaw","motorEquivalentForce","speedMPerMinute"))header.add("w"+i+"_"+field);
        header.add("systemState");header.add("M106");header.add("M60");header.add("M61");header.add("faultCode");
        csv.row(header.toArray());long count=0;
        var filter=task.filters();
        if(filter.startTime()!=null&&filter.recordCode()==null&&filter.recordCodes().isEmpty()) {
            for(int offset=0;;offset+=SNAPSHOT_PAGE) {
                beforePage();
                var frames=dao.framesByTime(task.deviceId(),filter.startTime(),filter.endTime(),filter.runResult(),offset,SNAPSHOT_PAGE);
                for(var frame:frames)if(writeFrame(task,frame,csv))count++;
                if(frames.size()<SNAPSHOT_PAGE)break;
            }
        } else for(int offset=0;;offset+=SNAPSHOT_PAGE) {
            var runs=selectedRuns(task,offset);
            for(var run:runs) if(matches(run,filter.runResult())) count+=writeRunSamples(task,run,csv,false);
            if(runs.size()<SNAPSHOT_PAGE)break;
        }
        return count;
    }
    private long writeRunSamples(ExportTaskBo task,Run run,ExportRows csv,boolean timeFilter) throws IOException {
        long count=0;
        for(int offset=0;;offset+=SNAPSHOT_PAGE) {
            beforePage();
            var frames=dao.frames(task.deviceId(),run.recordCode(),offset,SNAPSHOT_PAGE);
            for(var frame:frames) {
                if(timeFilter&&(frame.sampledAt().isBefore(task.filters().startTime())||!frame.sampledAt().isBefore(task.filters().endTime())))continue;
                if(writeFrame(task,frame,csv))count++;
            }
            if(frames.size()<SNAPSHOT_PAGE)break;
        }
        return count;
    }
    /** 根据导出筛选和留点标记组织当前采样。 */
    private boolean writeFrame(ExportTaskBo task,SavedFrame frame,ExportRows csv)throws IOException {
        var f=task.filters();
        boolean matching=false;
        for(var w:frame.sample().winches())if((f.scopeId()==null||f.scopeId().equals(w.winchId()))
                &&(f.direction()==null||f.direction().equals(w.direction()))&&(f.motionRole()==null||"UP".equals(w.direction())))matching=true;
        if(!matching)return false;
        var system=system(task);
        List<Object> row=new ArrayList<>(Arrays.asList(task.systemCode(),frame.recordCode(),frame.sampleKey(),frame.sequence(),frame.sampledAt(),force(frame.sample().systemTotalTension(),task.unit()),task.unit()));
        for(int i=1;i<=4;i++) {
            var w=frame.sample().winches().get(i-1);var selected=frame.selections().get(i);
            final int slot=i;
            var identity=system.winches().stream().filter(v->v.groupNo()==slot).findFirst().orElseThrow();
            String sensor1=identity.sensors().stream().filter(s->s.ropeNo()==1).findFirst().orElseThrow().sensorCode();
            String sensor2=identity.sensors().stream().filter(s->s.ropeNo()==2).findFirst().orElseThrow().sensorCode();
            row.addAll(Arrays.asList(identity.winchCode(),selected!=null&&selected.heightNode(),selected==null?null:selected.targetHeight(),w.heightMeters(),
                    w.direction(),raw(frame,"encoderCount",i),raw(frame,"axisRunSeconds",i),sensor1,raw(frame,"ropeTension",(i-1)*2+1),
                    force(frame.sample().ropes().get((i-1)*2).tension(),task.unit()),sensor2,raw(frame,"ropeTension",(i-1)*2+2),
                    force(frame.sample().ropes().get((i-1)*2+1).tension(),task.unit()),force(w.totalTension(),task.unit()),
                    raw(frame,"winchTorque",i),force(w.torqueKg(),task.unit()),ForceReadingPrecision.nonnegativeSpeed(w.speed())));
        }
        row.add(raw(frame,"systemState",1));row.add(raw(frame,"automaticCycleActive",1));row.add(raw(frame,"cycleAbnormal",1));
        row.add(raw(frame,"cycleAbnormalEnd",1));row.add(raw(frame,"faultCode",1));csv.row(row.toArray());return true;
    }
    /** 输出筛选范围内的告警和异常事件。 */
    private long writeEvents(ExportTaskBo task,ExportRows csv) throws IOException {
        csv.row("systemCode","eventCode","recordCode","winchSlot","part","faultCode","severity","content","firstObservedAt","endedAt","direction");
        long rows=0;var filter=task.filters();
        boolean levels=filter.levels()!=null&&!filter.levels().isBlank();
        Set<String> selectedLevels=levels?new HashSet<>(Arrays.asList(filter.levels().split(","))):null;
        for(int offset=0;;offset+=500) {
            beforePage();
            List<Event> values=filter.eventCodes().isEmpty()
                    ?dao.events(task.deviceId(),filter.startTime(),filter.endTime(),true,filter.winchSlot(),null,filter.direction(),selectedLevels,offset,500).entries()
                    :filter.eventCodes().stream().skip(offset).limit(500).map(c->dao.event(task.deviceId(),c).orElseThrow(ExportJobs::missing)).toList();
            for(var event:values) {
                if(!event.alarm()||levels&&!selectedLevels.contains(event.severity())||filter.direction()!=null&&!filter.direction().equals(event.direction())||filter.winchSlot()!=null&&filter.winchSlot()!=event.winchSlot())continue;
                csv.row(task.systemCode(),event.eventCode(),event.runCode(),event.winchSlot(),event.part(),event.faultCode(),event.severity(),event.content(),event.firstObservedAt(),event.endedAt(),event.direction());rows++;
            }
            if(values.size()<500)break;
        }
        return rows;
    }
    /** 周期高度导出只取高度统计行，运行统计版本仅用于判断读取是否就绪。 */
    private long writePeriodHeights(ExportTaskBo task, ExportRows csv) throws IOException {
        var filter = task.filters();
        String type = statisticsType(filter);
        requireStatistics(task, type);
        boolean speedMetric = "SPEED".equals(filter.metric());
        List<String> selected = selectedSources(task);
        csv.row("统计周期", "统计开始时间（北京时间）", "统计结束时间（北京时间）", "系统编号", "动力设备", "数据来源",
                "高度（m）", speedMetric ? "平均速度（m/min）" : "平均拉力（" + task.unit() + "）",
                "有效运行次数", "测量截止时间（北京时间）");
        long count = 0;
        for (LocalDate start = filter.startDate(); start.isBefore(filter.endDate()); start = periodEnd(start, type)) {
            Instant from = businessTime(start);
            Instant to = businessTime(periodEnd(start, type));
            for (String scope : periodScopes(task)) {
                beforePage();
                for (Height value : dao.heights(task.deviceId(), type, from, scope)) {
                    if (speedMetric ? !"SPEED".equals(value.source()) : !selected.contains(value.source())) continue;
                    String identity = scopeCode(task, value.scopeId());
                    BigDecimal average = value.value().average();
                    csv.row(periodLabel(type), from, to, task.systemCode(), identity, metricLabel(value.source()),
                            value.targetHeight(), speedMetric ? average : force(average, task.unit()),
                            value.contributingRuns(), value.value().lastAt());
                    count++;
                }
            }
        }
        if (count == 0) throw noStatistics();
        return count;
    }

    /** 周期运行统计读运行汇总表，不加载关联拉力和运行记录。 */
    private long writePeriods(ExportTaskBo task, ExportRows csv) throws IOException {
        var filter = task.filters();
        String type = statisticsType(filter);
        requireStatistics(task, type);
        Instant from = businessTime(filter.startDate());
        Instant to = businessTime(filter.endDate());
        var scopes = periodScopes(task);
        if (scopes.stream().anyMatch(Objects::isNull) && !dao.systemWorkPeriodsReady(task.deviceId(), type, from, to))
            throw new StatisticsPending();
        csv.row("统计周期", "统计开始时间（北京时间）", "统计结束时间（北京时间）", "系统编号", "动力设备",
                "开始次数", "正常完成次数", "异常完成次数", "异常结束次数", "进行中次数",
                "运行时长（秒）", "整机工作时长（秒）", "计算时间（北京时间）");
        long count = 0;
        for (String scope : scopes) {
            beforePage();
            var periods = dao.periods(task.deviceId(), type, from, to, scope);
            for (Period period : periods) {
                boolean hasRunSummary = period.version() > 0;
                csv.row(periodLabel(type), period.start(), period.end(), task.systemCode(), scopeCode(task, period.scopeId()),
                        hasRunSummary ? period.started() : null, hasRunSummary ? period.normalCompleted() : null,
                        hasRunSummary ? period.abnormalCompleted() : null, hasRunSummary ? period.abnormalEnded() : null,
                        hasRunSummary ? period.running() : null, hasRunSummary ? BigDecimal.valueOf(period.motionMillis(), 3) : null,
                        period.systemWorkMillis() == null ? null : BigDecimal.valueOf(period.systemWorkMillis(), 3), period.computedAt());
                count++;
            }
        }
        if (count == 0) throw noStatistics();
        return count;
    }

    private static String statisticsType(ExportTaskBo.Selection selection) {
        return "WEEK".equals(selection.period()) ? "DAY" : selection.period();
    }

    private void requireStatistics(ExportTaskBo task, String type) {
        Instant from = businessTime(task.filters().startDate());
        Instant to = businessTime(task.filters().endDate());
        if (!dao.statisticsReady(task.deviceId(), type, from, to)
                || (!"DAY".equals(type) && !dao.statisticsReady(task.deviceId(), "DAY", from, to)))
            throw new StatisticsPending();
    }

    private List<String> periodScopes(ExportTaskBo task) {
        var filter = task.filters();
        if (filter.scopeId() != null) return List.of(filter.scopeId());
        var scopes = new ArrayList<String>();
        if ("TOTAL_TENSION".equals(filter.tensionMetric()) || "PERIOD_RUN_STATISTICS".equals(task.exportType()))
            scopes.add(null);
        system(task).winches().forEach(winch -> scopes.add(winch.winchId()));
        return scopes;
    }

    private static Instant businessTime(LocalDate day) {
        return day.atStartOfDay(BUSINESS_ZONE).toInstant();
    }

    private static LocalDate periodEnd(LocalDate start, String type) {
        return switch (type) {
            case "DAY" -> start.plusDays(1);
            case "MONTH" -> start.plusMonths(1);
            case "QUARTER" -> start.plusMonths(3);
            case "HALF_YEAR" -> start.plusMonths(6);
            case "YEAR" -> start.plusYears(1);
            default -> throw new IllegalArgumentException("统计周期不支持");
        };
    }

    private static String metricLabel(String source) {
        return switch (source) {
            case "ROPE1" -> "一号钢绳";
            case "ROPE2" -> "二号钢绳";
            case "SERVO" -> "电机拉力";
            case "SPEED" -> "运行速度";
            case "ROPE_TOTAL" -> "传感器总拉力";
            default -> null;
        };
    }

    private static PageApiException noStatistics() {
        return new PageApiException(422, "NO_STATISTICS", "所选周期和数据来源没有已生成的有效统计数据");
    }
    private static List<String> selectedSources(ExportTaskBo task) {
        String metric=task.filters().tensionMetric();
        if(metric==null||"ROPE_TENSION".equals(metric))return List.of("ROPE1","ROPE2");
        return switch(metric){case "SERVO_TENSION"->List.of("SERVO");case "WINCH_TENSION"->List.of("ROPE1");case "TRACTION_ROPE_TENSION"->List.of("ROPE2");case "TOTAL_TENSION"->List.of("ROPE_TOTAL");default->throw new PageApiException(400,"EXPORT_SOURCE_INVALID","请选择钢绳或伺服电机拉力");};
    }
    private static String periodLabel(String type){return switch(type){case "DAY"->"日";case "MONTH"->"月";case "QUARTER"->"季度";case "HALF_YEAR"->"半年";case "YEAR"->"年";default->type;};}
    /** 校验周期类型、日期范围和业务日边界。 */
    private static void validatePeriod(ExportTaskBo.Selection f) {
        if(f.startDate()==null||f.endDate()==null||f.period()==null||!f.startDate().isBefore(f.endDate()))throw new PageApiException(400,"EXPORT_PERIOD_INVALID","请提供有效统计周期范围");
        if(f.startDate().isBefore(LocalDate.of(2026,1,1))||f.startDate().isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))))throw new PageApiException(400,"EXPORT_PERIOD_INVALID","请选择已有数据的统计周期");
        if(!periodBoundary(f.startDate(),f.period())||!periodBoundary(f.endDate(),f.period()))throw new PageApiException(400,"EXPORT_PERIOD_BOUNDARY","统计起止日期必须与所选自然周期边界一致，结束边界不包含当天");
        if(f.endDate().isAfter(f.startDate().plusYears(10)))throw new PageApiException(400,"EXPORT_LIMIT_EXCEEDED","一次最多导出十年的统计数据");
    }
    private static boolean periodBoundary(LocalDate date,String type){return switch(type){case "DAY","WEEK"->true;case "MONTH"->date.getDayOfMonth()==1;case "QUARTER"->date.getDayOfMonth()==1&&(date.getMonthValue()-1)%3==0;case "HALF_YEAR"->date.getDayOfMonth()==1&&(date.getMonthValue()==1||date.getMonthValue()==7);case "YEAR"->date.getDayOfYear()==1;default->false;};}
    private static final class StatisticsPending extends RuntimeException { }
    private static Object raw(SavedFrame frame,String field,int index) {
        return frame.raw().points().stream().filter(p->p.field().equals(field)&&p.index()==index)
                .map(p->p.rawValue()!=null?p.rawValue():Set.of("ropeTension","winchTorque").contains(field)&&"kg".equals(p.unit())?null:p.value())
                .filter(Objects::nonNull).findFirst().orElse(null);
    }
    private static BigDecimal force(BigDecimal value,String unit){return value==null?null:"t".equals(unit)?value.movePointLeft(3):value;}
    @Override public void close() throws IOException {if(lock.isValid())lock.release();lockChannel.close();}
}
