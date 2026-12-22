package com.company.project.service.cleaning;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** 仅管理每个用例独占的历史暂存子目录，外层目录仍由 JUnit 检查和清理。 */
abstract class HistorySpoolTestSupport {
    Path directory;

    @BeforeEach void createSpool(@TempDir Path root) throws IOException {
        directory=Files.createTempDirectory(root,"history-");
    }

    @AfterEach void removeSpool() throws IOException, InterruptedException {
        if (directory==null) return;
        // Windows 上文件关闭后目录项可能稍后才消失。先关闭遍历句柄，再自下而上删除。
        // walk 默认不跟随符号链接。只重试短暂占用，持续失败仍使测试失败。
        java.util.List<Path> paths;
        try (var stream=Files.walk(directory)) {
            paths=stream.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path path:paths) {
            for (int attempt=0;;attempt++) {
                try {
                    Files.deleteIfExists(path);
                    break;
                } catch (DirectoryNotEmptyException | AccessDeniedException busy) {
                    if (java.io.File.separatorChar!='\\' || attempt>=6) throw busy;
                    Thread.sleep(25L << attempt);
                }
            }
        }
    }
}
