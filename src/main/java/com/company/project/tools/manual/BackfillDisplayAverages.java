package com.company.project.tools.manual;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** IDEA 手动入口；没有 Spring 启动或调度注册，只登记现有后台统计任务。 */
public final class BackfillDisplayAverages {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String DATABASE = "cloud_service", SYSTEM = "ZQJ-01";

    record Options(Path root, Path evidence, long systemId, String python, String apiBase,
                   String token, boolean apiOnly, Duration timeout, Duration stall, Duration poll) {
        static Options environment(Map<String, String> env) throws IOException {
            Path root = Path.of(env.getOrDefault("BACKFILL_PROJECT_ROOT", ".")).toAbsolutePath().normalize();
            while (!Files.isRegularFile(root.resolve("tools/database/trend_backfill_20261118.py"))) {
                root = root.getParent();
                if (root == null) throw new IllegalArgumentException("请将工作目录设为 SmartWashCloud-Server 项目根目录");
            }
            String existing = env.get("BACKFILL_EVIDENCE_DIR");
            Path evidence;
            if (existing == null || existing.isBlank()) {
                Path parent = root.resolve("outputs/display-average-backfill");
                Files.createDirectories(parent);
                evidence = Files.createDirectory(parent.resolve(Instant.now().toString().replace(':', '-') + "-" + UUID.randomUUID()));
            } else {
                evidence = root.resolve(existing).normalize();
                if (!Files.isDirectory(evidence)) throw new IllegalArgumentException("续做目录不存在：" + evidence);
            }
            long id = Long.parseLong(env.getOrDefault("BACKFILL_SYSTEM_ID", "1"));
            if (id <= 0) throw new IllegalArgumentException("系统内部 ID 必须为正数");
            return new Options(root, evidence, id, env.getOrDefault("BACKFILL_PYTHON", "python"),
                    env.getOrDefault("BACKFILL_API_BASE_URL", "http://127.0.0.1:8080").replaceAll("/+$", ""),
                    env.getOrDefault("BACKFILL_API_TOKEN", ""), Boolean.parseBoolean(env.getOrDefault("BACKFILL_API_ONLY", "false")),
                    seconds(env, "BACKFILL_TIMEOUT_SECONDS", 900), seconds(env, "BACKFILL_STALL_SECONDS", 120),
                    seconds(env, "BACKFILL_POLL_SECONDS", 3));
        }

        private static Duration seconds(Map<String, String> env, String name, long fallback) {
            long value = Long.parseLong(env.getOrDefault(name, Long.toString(fallback)));
            if (value <= 0) throw new IllegalArgumentException(name + " 必须大于 0");
            return Duration.ofSeconds(value);
        }
    }

    @FunctionalInterface interface Tool { JsonNode call(String action, String... flags) throws Exception; }
    @FunctionalInterface interface Pages { JsonNode read(String view) throws Exception; }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("本入口使用运行配置的环境变量，不接收位置参数");
        Options options = Options.environment(System.getenv());
        System.out.println("目标：" + DATABASE + " / " + SYSTEM + "，系统内部 ID=" + options.systemId());
        System.out.println("证据目录：" + options.evidence());
        try (var channel = FileChannel.open(options.evidence().resolve("runner.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IllegalStateException("该证据目录已有程序正在运行");
            ObjectNode result = run(options, new ProcessTool(options), pages(options), System.out);
            if (!result.path("databaseVerified").asBoolean() || !result.path("apiVerified").asBoolean())
                throw new IllegalStateException("补算未全部验收通过，详见证据目录的 run-status.json；数据库和页面状态分别记录");
        }
    }

    static ObjectNode run(Options options, Tool tool, Pages pages, PrintStream out) throws Exception {
        Path stateFile = options.evidence().resolve("run-status.json");
        ObjectNode state = Files.exists(stateFile) ? (ObjectNode) JSON.readTree(stateFile.toFile()) : JSON.createObjectNode();
        if (!state.isEmpty() && (!DATABASE.equals(state.path("database").asText())
                || !SYSTEM.equals(state.path("systemCode").asText()) || options.systemId() != state.path("systemId").asLong()))
            throw new IllegalStateException("续做目录不属于所选数据库和系统");
        state.put("database", DATABASE).put("systemCode", SYSTEM).put("systemId", options.systemId());
        state.put("databaseVerified", state.path("databaseVerified").asBoolean());
        state.put("apiVerified", false);
        state.remove("error");
        try {
            if (options.apiOnly() && !state.path("databaseVerified").asBoolean())
                throw new IllegalStateException("仅查接口需要同一目录中已有的数据库核验成功记录");
            if (!options.apiOnly() && !state.path("databaseVerified").asBoolean()) {
                stage(stateFile, state, "INSPECT");
                JsonNode initial = tool.call("inspect");
                check(initial, options, state.get("identity"));
                state.set("identity", identity(initial));
                save(stateFile, state);
                Path baseline = options.evidence().resolve("display-before.json");
                if (!Files.exists(baseline)) {
                    stage(stateFile, state, "SNAPSHOT");
                    tool.call("snapshot-display", "--baseline", baseline.toString());
                }
                if (!state.path("queueAttempted").asBoolean()) {
                    stage(stateFile, state, "AUDIT_BEFORE");
                    tool.call("audit-nov10", "--evidence", fresh(options, "nov10-before").toString());
                    // 先记录意图：进程在提交回执前中断时，续做只观察，不盲目再次登记。
                    state.put("queueAttempted", true);
                    stage(stateFile, state, "QUEUE");
                    state.set("queueResult", tool.call("queue", "--baseline", baseline.toString()));
                    save(stateFile, state);
                }
                stage(stateFile, state, "WAIT_BACKGROUND");
                await(options, tool, stateFile, state, out);
                stage(stateFile, state, "AUDIT_AFTER");
                tool.call("audit-nov10", "--evidence", fresh(options, "nov10-after").toString());
                stage(stateFile, state, "VERIFY");
                Path verification = fresh(options, "verification");
                JsonNode verified = tool.call("verify", "--baseline", baseline.toString(), "--evidence", verification.toString());
                if (!verified.path("verified").asBoolean()) throw new IllegalStateException("历史工具未返回 verified=true");
                // verify 已提交后使用新的 Python 进程／数据库连接读回。
                JsonNode readback = tool.call("inspect");
                check(readback, options, state.get("identity"));
                if (!complete(readback) || readback.path("system").path("trend_backfill_verified_at").asText("").isBlank())
                    throw new IllegalStateException("核验提交后的独立查询仍有待办或核验时间为空");
                state.put("databaseVerified", true).put("verificationFile", verification.toString());
                state.set("databaseReadback", readback);
                save(stateFile, state);
                out.println("数据库：核验通过，展示汇总已提交；原始点和 ACTUAL 统计由正式工具对照。");
            }
            stage(stateFile, state, "PAGE_READBACK");
            var results = JSON.createArrayNode();
            boolean apiOk = true;
            for (String view : List.of("DAY", "MONTH", "YEAR")) {
                JsonNode result;
                try { result = pages.read(view); }
                catch (Exception failure) {
                    if (failure instanceof InterruptedException) { Thread.currentThread().interrupt(); throw failure; }
                    result = JSON.createObjectNode().put("view", view).put("success", false).put("error", message(failure));
                }
                results.add(result);
                apiOk &= result.path("success").asBoolean();
                out.println("页面 " + view + "：" + result);
            }
            Path pageEvidence = fresh(options, "page-readback");
            save(pageEvidence, results);
            state.put("apiVerified", apiOk).put("pageEvidence", pageEvidence.toString());
            stage(stateFile, state, apiOk ? "COMPLETE" : "DATABASE_VERIFIED_API_PENDING");
            out.println("数据库已核验=" + state.path("databaseVerified").asBoolean() + "，页面已验收=" + apiOk);
            return state;
        } catch (Exception failure) {
            state.put("error", message(failure));
            save(stateFile, state);
            out.println("未完成阶段：" + state.path("stage").asText() + "；" + message(failure));
            out.println("保留此目录续做：设置 BACKFILL_EVIDENCE_DIR=" + options.evidence());
            throw failure;
        }
    }

    static void await(Options options, Tool tool, Path stateFile, ObjectNode state, PrintStream out) throws Exception {
        long started = System.nanoTime(), changed = started;
        String last = null;
        while (true) {
            JsonNode inspected = tool.call("inspect");
            check(inspected, options, state.get("identity"));
            state.set("lastInspection", inspected);
            save(stateFile, state);
            if (complete(inspected)) return;
            // 当前 inspect 包含每个周期请求／完成版本和截止时间，均可作为进展依据。
            String progress = inspected.path("registered_periods").toString()
                    + inspected.path("repair") + inspected.path("parents_to_refresh") + inspected.path("pending")
                    + inspected.path("actual_height_pending");
            if (!progress.equals(last)) {
                changed = System.nanoTime(); last = progress;
                out.println("等待后台提交：" + progress);
            }
            long now = System.nanoTime();
            if (now - started >= options.timeout().toNanos() || now - changed >= options.stall().toNanos())
                throw new IllegalStateException("后台统计超时或长期无进展；卡住周期见 lastInspection。请检查日常后端的统计任务及日志，保留基线续做");
            Thread.sleep(options.poll().toMillis());
        }
    }

    static void check(JsonNode inspected, Options options, JsonNode previous) {
        JsonNode site = inspected.path("system");
        if (!inspected.path("ready").asBoolean() || !DATABASE.equals(site.path("database_name").asText())
                || !SYSTEM.equals(site.path("system_code").asText()) || options.systemId() != site.path("id").asLong()
                || site.path("server_uuid").asText("").isBlank())
            throw new IllegalStateException("数据库实例／系统身份或统计结构不符合目标，禁止登记补算");
        if (!"0".equals(site.path("trend_history_importing").asText()))
            throw new IllegalStateException("该系统正在导入历史数据，禁止同时补算");
        if (previous != null && !previous.equals(identity(inspected)))
            throw new IllegalStateException("数据库实例或系统身份在执行期间发生变化");
        for (String name : List.of("repair", "parents_to_refresh", "pending", "actual_height_pending"))
            if (!inspected.path(name).isArray()) throw new IllegalStateException("inspect 缺少待办数组：" + name);
    }

    static boolean complete(JsonNode inspected) {
        return List.of("repair", "parents_to_refresh", "pending", "actual_height_pending").stream()
                .allMatch(name -> inspected.path(name).isArray() && inspected.path(name).isEmpty());
    }

    private static JsonNode identity(JsonNode inspected) {
        var result = JSON.createObjectNode();
        for (String name : List.of("database_name", "server_uuid", "id", "system_code"))
            result.put(name, inspected.path("system").path(name).asText());
        return result;
    }

    private static final class ProcessTool implements Tool {
        private final Options options;
        ProcessTool(Options options) { this.options = options; }
        public JsonNode call(String action, String... flags) throws Exception {
            var command = new ArrayList<>(List.of(options.python(), options.root().resolve("tools/database/trend_backfill_20261118.py").toString(),
                    "--database", DATABASE, "--system-id", Long.toString(options.systemId()), action));
            command.addAll(List.of(flags));
            Path stdout = fresh(options, action + "-stdout"), stderr = fresh(options, action + "-stderr");
            var builder = new ProcessBuilder(command).directory(options.root().toFile())
                    .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
            builder.environment().put("PYTHONUTF8", "1");
            builder.environment().put("PYTHONIOENCODING", "utf-8");
            Process process = builder.start();
            try {
                if (!process.waitFor(360, TimeUnit.SECONDS)) throw new IOException("历史工具执行超时：" + action);
                if (process.exitValue() != 0)
                    throw new IOException("历史工具 " + action + " 退出码=" + process.exitValue() + "；" + Files.readString(stderr, StandardCharsets.UTF_8));
                return JSON.readTree(stdout.toFile());
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        }
    }

    static Pages pages(Options options) {
        return view -> {
            if (options.token().isBlank()) return JSON.createObjectNode().put("view", view).put("success", false)
                    .put("error", "未提供 BACKFILL_API_TOKEN；数据库核验结果已保留，可配置有系统查看权限的令牌后仅重查接口");
            // 到页面验收阶段才初始化网络客户端，接口环境失败不能阻断前面的数据库工作。
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
            String query = "/api/command-center/winch/tension/average-comparison?systemCode=ZQJ-01&winchCode=WJ-01&sources=ROPE1&comparisonView=" + view;
            var request = HttpRequest.newBuilder(URI.create(options.apiBase() + query)).timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + options.token()).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return summarizePage(view, response.statusCode(), response.headers().firstValue("X-Request-Id").orElse(""),
                    JSON.readTree(response.body()));
        };
    }

    static ObjectNode summarizePage(String view, int status, String requestId, JsonNode response) {
        var result = JSON.createObjectNode().put("view", view).put("httpStatus", status).put("requestId", requestId);
        boolean valid = status == 200 && response.path("code").asInt() == 200 && response.path("data").path("periods").isArray();
        var periods = result.putArray("periods");
        if (valid) for (JsonNode period : response.path("data").path("periods")) {
            var item = periods.addObject();
            for (String name : List.of("id", "name", "periodType", "startDate", "dataThrough")) item.set(name, period.path(name));
            var series = item.putArray("series");
            if (!period.path("series").isArray()) valid = false;
            for (JsonNode curve : period.path("series")) {
                if (!curve.path("points").isArray()) valid = false;
                series.addObject().put("source", curve.path("source").asText()).put("points", curve.path("points").size());
            }
        }
        result.put("success", valid && !requestId.isBlank());
        if (!valid) result.put("error", "平均曲线接口失败或响应格式不完整：" + response.path("message").asText());
        else if (requestId.isBlank()) result.put("error", "接口缺少 X-Request-Id，尚未完成验收记录");
        return result;
    }

    private static Path fresh(Options options, String prefix) { return options.evidence().resolve(prefix + "-" + UUID.randomUUID() + ".json"); }
    private static String message(Exception failure) { return Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()); }
    private static void stage(Path file, ObjectNode state, String stage) throws IOException {
        state.put("stage", stage).put("updatedAt", Instant.now().toString()); save(file, state);
    }
    private static void save(Path file, JsonNode value) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "state-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), value);
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
}
