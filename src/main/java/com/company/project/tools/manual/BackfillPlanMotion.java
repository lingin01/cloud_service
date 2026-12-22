package com.company.project.tools.manual;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** IDEA 手动入口：按当轮已归档行程与速度补齐正常历史轮次，不启动采集器。 */
public final class BackfillPlanMotion {
    public static void main(String[] args) throws Exception {
        if (args.length > 1 || args.length == 1 && !"--preview".equals(args[0]))
            throw new IllegalArgumentException("不填参数则补录；--preview 只预览");
        Path root = Path.of(System.getenv().getOrDefault("BACKFILL_PROJECT_ROOT", ".")).toAbsolutePath().normalize();
        while (root != null && !Files.isRegularFile(root.resolve("tools/database/backfill_plan_motion_20261124.py")))
            root = root.getParent();
        if (root == null) throw new IllegalArgumentException("工作目录应位于后端项目内，或设置 BACKFILL_PROJECT_ROOT");
        var command = new ArrayList<>(List.of(System.getenv().getOrDefault("BACKFILL_PYTHON", "python"),
                root.resolve("tools/database/backfill_plan_motion_20261124.py").toString()));
        if (args.length == 0) command.add("--apply");
        System.out.println(args.length == 0 ? "补录 ZQJ-01 / plc-001，2026-11-04 至 11-10 的正常历史轮次参数估算耗时。"
                : "只读预览历史轮次参数估算耗时。");
        System.out.println("原始点、实测结算及整机区间／日账／总账不会被修改。");
        var builder = new ProcessBuilder(command).directory(root.toFile()).inheritIO();
        builder.environment().put("PYTHONIOENCODING", "utf-8");
        int code = builder.start().waitFor();
        if (code != 0) throw new IllegalStateException("历史耗时估算补录未完成，退出码=" + code);
    }
}
