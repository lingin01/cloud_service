package com.company.project.service.diagnostics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/** 按北京时间开轮分钟命名，同分钟重名才追加编号。调用方持有来源锁，只在切换轮次时访问索引。 */
final class RoundCsvFiles {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuu.M.d.HH.mm", Locale.ROOT)
            .withZone(BEIJING);
    private static final Pattern RUN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern OLD_NAME = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})_\\d{2}-\\d{2}-\\d{2}_第(\\d{3,9})轮\\.csv");
    private static final String HEADER = "轮次标识\t诊断文件";

    private RoundCsvFiles() {}

    static Path resolve(Path source, String run, Instant started, boolean allowNew) throws IOException {
        if (!RUN.matcher(run).matches()) throw new IOException("无效轮次标识");
        String date = started.atZone(BEIJING).toLocalDate().toString();
        Path day = source.resolve(date);
        Path legacy = source.resolve(run + ".csv");
        Path index = day.resolve("round-index.tsv");
        boolean legacyExists = Files.isRegularFile(legacy);
        if (!allowNew && !legacyExists && Files.notExists(index)) return null;

        var entries = new ArrayList<>(Files.notExists(index)
                ? List.of(HEADER) : Files.readAllLines(index, StandardCharsets.UTF_8));
        if (entries.isEmpty() || !HEADER.equals(entries.get(0))) throw new IOException("逐轮 CSV 索引表头无效 " + index);
        String prefix = started.atZone(BEIJING).toLocalDate().format(DateTimeFormatter.ofPattern("uuuu.M.d", Locale.ROOT));
        Pattern current = Pattern.compile(Pattern.quote(prefix) + "[.](?:[01][0-9]|2[0-3])[.][0-5][0-9](?:-[0-9]{2,9})?[.]csv");
        Set<String> names = new HashSet<>();
        Set<String> runs = new HashSet<>();
        String name = null;
        for (int i = 1; i < entries.size(); i++) {
            String[] fields = entries.get(i).split("\t", -1);
            if (fields.length != 2 || !RUN.matcher(fields[0]).matches()) throw new IOException("逐轮 CSV 索引行无效 " + index);
            var old = OLD_NAME.matcher(fields[1]);
            if (!(current.matcher(fields[1]).matches() || old.matches() && date.equals(old.group(1))))
                throw new IOException("逐轮 CSV 索引文件名无效 " + index);
            if (!names.add(fields[1]) || !runs.add(fields[0]))
                throw new IOException("逐轮 CSV 索引重复，保留原件待核对 " + index);
            if (run.equals(fields[0])) name = fields[1];
        }
        if (legacyExists) {
            if (name != null) throw new IOException("同轮存在两份诊断记录，保留原件待核对");
            return legacy;
        }
        if (name == null) {
            if (!allowNew) return null;
            Files.createDirectories(day);
            String minute = STAMP.format(started);
            for (int number = 1; ; number++) {
                if (number > 999999999) throw new IOException("同分钟诊断文件编号已用尽");
                name = minute + (number == 1 ? "" : String.format(Locale.ROOT,"-%02d",number)) + ".csv";
                if (!names.contains(name) && Files.notExists(day.resolve(name), LinkOption.NOFOLLOW_LINKS)
                        && Files.notExists(RoundCsvView.details(day.resolve(name)),LinkOption.NOFOLLOW_LINKS)) break;
            }
            entries.add(run + "\t" + name);
            Path temp = Files.createTempFile(day, "round-index-", ".tmp");
            try {
                Files.write(temp, entries, StandardCharsets.UTF_8);
                Files.move(temp, index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return day.resolve(name);
    }
}
