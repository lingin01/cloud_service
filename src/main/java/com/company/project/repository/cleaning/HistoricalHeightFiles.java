package com.company.project.repository.cleaning;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 以完整、不可覆盖的本地文件保存回算报告和恢复凭证。 */
final class HistoricalHeightFiles {
    private static final Logger log = LoggerFactory.getLogger(HistoricalHeightFiles.class);

    private HistoricalHeightFiles() {}

    static String write(Path path, ObjectMapper mapper, Object value) {
        Path target = path.toAbsolutePath().normalize();
        Path temporary = null;
        try {
            Path parent = target.getParent();
            if (parent == null) throw new IOException("输出路径须指向文件");
            Files.createDirectories(parent);
            temporary = Files.createTempFile(parent, ".height-recalculation-", ".tmp");
            MessageDigest sha = sha256();
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE);
                 var stream = new DigestOutputStream(Channels.newOutputStream(channel), sha)) {
                writer(mapper).writeValue(stream, value);
                stream.flush();
                channel.force(true);
            }
            // 原子创建目标名称；ATOMIC_MOVE 在部分文件系统上可覆盖已经存在的目标。
            Files.createLink(target, temporary);
            return hexadecimal(sha);
        } catch (UnsupportedOperationException unavailable) {
            throw new UncheckedIOException(new IOException("输出文件系统不支持以硬链接原子创建文件：" + target, unavailable));
        } catch (IOException unavailable) {
            throw new UncheckedIOException("无法写入历史高度回算文件：" + target, unavailable);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanup) {
                    log.warn("无法删除历史高度回算临时文件：{}", temporary, cleanup);
                }
            }
        }
    }

    static <T> T read(Path path, ObjectMapper mapper, Class<T> type, String expectedSha) {
        try {
            byte[] content = Files.readAllBytes(path);
            if (expectedSha != null) {
                var sha = sha256();
                sha.update(content);
                if (!hexadecimal(sha).equalsIgnoreCase(expectedSha))
                    throw new IOException("文件 SHA-256 与指定摘要不一致");
            }
            return mapper.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(content);
        } catch (IOException invalid) {
            throw new UncheckedIOException("无法读取历史高度回算文件：" + path, invalid);
        }
    }

    static String digest(ObjectMapper mapper, Object value) {
        var sha = sha256();
        try (var stream = new DigestOutputStream(OutputStream.nullOutputStream(), sha)) {
            writer(mapper).writeValue(stream, value);
            return hexadecimal(sha);
        } catch (IOException invalid) {
            throw new UncheckedIOException("无法计算历史高度回算数据摘要", invalid);
        }
    }

    static Path receipts(Path report) {
        return report.resolveSibling(report.getFileName() + ".receipts");
    }

    private static ObjectWriter writer(ObjectMapper mapper) {
        return mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .without(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("运行环境缺少 SHA-256", impossible);
        }
    }

    private static String hexadecimal(MessageDigest sha) {
        return HexFormat.of().formatHex(sha.digest());
    }
}
