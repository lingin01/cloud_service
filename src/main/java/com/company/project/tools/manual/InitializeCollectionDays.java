package com.company.project.tools.manual;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 显式手动迁移及回填入口，不启动采集器。之后只核对可填 inspect，修正日期可填 repair。 */
public final class InitializeCollectionDays {
    public static void main(String[] args) throws Exception {
        String action=args.length==0?"initialize":args[0];
        if(args.length>1 || !List.of("initialize","inspect","repair").contains(action))
            throw new IllegalArgumentException("参数为 initialize / inspect / repair，默认 initialize");
        Path root=Path.of(System.getenv().getOrDefault("BACKFILL_PROJECT_ROOT",".")).toAbsolutePath().normalize();
        while(root!=null&&!Files.isRegularFile(root.resolve("tools/database/collection_days_20261125.py")))root=root.getParent();
        if(root==null)throw new IllegalArgumentException("工作目录应位于后端项目内");
        var process=new ProcessBuilder(System.getenv().getOrDefault("BACKFILL_PYTHON","python"),
                root.resolve("tools/database/collection_days_20261125.py").toString(),action)
                .directory(root.toFile()).inheritIO();
        process.environment().put("PYTHONIOENCODING","utf-8");
        if(process.start().waitFor()!=0)throw new IllegalStateException("采集日期初始化／核对未完成，请查看回执");
    }
}
