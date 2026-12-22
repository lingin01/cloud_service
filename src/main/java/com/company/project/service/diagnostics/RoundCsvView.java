package com.company.project.service.diagnostics;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

/** 仅为旧的主表和诊断明细双文件续写。新轮直接写一份含点位的完整 CSV。 */
final class RoundCsvView {
    private static final String HEADER = header();
    private final Path file;
    private final Map<String,Integer> columns = new HashMap<>();

    private static String header() {
        var fields = new ArrayList<>(List.of("采集时间（北京时间）","模式","状态","方向","速度(m/min)"));
        for (int i=1; i<=4; i++) {
            String name=i+"号";
            Collections.addAll(fields,name+"高度(m)",name+"绳1拉力(kg)",name+"绳2拉力(kg)",name+"电机等效力(kg)");
        }
        return "\ufeff"+String.join(",",fields);
    }

    static Path details(Path file) {
        return file.getParent().resolve("诊断明细").resolve(file.getFileName());
    }

    static Path selectDetails(Path file) throws IOException {
        Path details=details(file);
        if (Files.notExists(file) && Files.notExists(details)) return file;
        if (Files.exists(file)) {
            try (var in=Files.newBufferedReader(file)) {
                if (!HEADER.equals(in.readLine())) {
                    if (Files.exists(details)) throw new IOException("逐轮主表表头异常，保留原件");
                    return file; // 旧轮继续使用原来的单文件格式。
                }
            }
            if (!Files.isRegularFile(details)) throw new IOException("逐轮诊断明细缺失，保留主表");
        }
        Files.createDirectories(details.getParent());
        return details;
    }

    private RoundCsvView(Path file, String header) {
        this.file=file;
        var names=header.split(",",-1);
        for (int i=0;i<names.length;i++) columns.put(names[i],i);
    }

    /** 只在打开或恢复一轮时重建，包含开轮前的底部点和上次中断时已写入的明细。 */
    static RoundCsvView open(Path file, Path details) throws IOException {
        if (file.equals(details)) return null;
        Path temp=Files.createTempFile(file.getParent(),"round-view-",".tmp");
        try {
            RoundCsvView view;
            try (var in=Files.newBufferedReader(details); var out=Files.newBufferedWriter(temp)) {
                view=new RoundCsvView(file,in.readLine());
                out.write(HEADER+"\r\n");
                String line;
                while ((line=in.readLine())!=null) out.write(view.render(line));
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            return view;
        } finally { Files.deleteIfExists(temp); }
    }

    /** 停车末帧可能在下一次切换时重试。主表暂时不可写时，避免把明细再追加一遍。 */
    static EndpointCsvSampler.Append append(Path details, RoundCsvView view, Supplier<String> data) {
        return new EndpointCsvSampler.Append() {
            private boolean saved;
            public void write() throws IOException {
                String line=data.get();
                if (!saved) {
                    Files.writeString(details,line,StandardOpenOption.APPEND);
                    saved=true;
                }
                if (view!=null) Files.writeString(view.file,view.render(line.stripTrailing()),StandardOpenOption.APPEND);
            }
        };
    }

    // 诊断行的会话、来源等文本可含逗号和双引号，不能按逗号直接取固定列号。
    private static String[] cells(String line) throws IOException {
        if (line.indexOf('"')<0) return line.split(",",-1);
        var values=new ArrayList<String>();
        var field=new StringBuilder();
        boolean quoted=false;
        for (int i=0;i<line.length();i++) {
            char ch=line.charAt(i);
            if (ch=='"') {
                if (quoted && i+1<line.length() && line.charAt(i+1)=='"') { field.append(ch); i++; }
                else quoted=!quoted;
            } else if (ch==',' && !quoted) {
                values.add(field.toString());
                field.setLength(0);
            } else field.append(ch);
        }
        if (quoted) throw new IOException("逐轮诊断行引号不完整");
        values.add(field.toString());
        return values.toArray(String[]::new);
    }

    private String value(String[] row, String name) {
        Integer index=columns.get(name);
        return index==null ? "" : row[index];
    }
    private static String number(String text, int scale) {
        return text.isEmpty() ? "" : new BigDecimal(text).setScale(scale,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private String render(String line) throws IOException {
        var row=cells(line);
        if (row.length!=columns.size()) throw new IOException("逐轮诊断行列数异常");
        try {
            var fields=new ArrayList<String>();
            // 文字后缀让电子表格按文本打开，保留日期、时分秒和三位毫秒，不执行公式。
            fields.add(value(row,"采集时间（北京时间）")+" 北京时间");
            String mode=value(row,"运行模式");
            var operation=mode.isEmpty() ? null : OperationMode.fromFeedback(new BigDecimal(mode));
            fields.add(operation==null ? "" : operation==OperationMode.AUTO ? "自动" : "手动");
            String state=value(row,"D201");
            var status=state.isEmpty() ? null : SystemRealtimeStatusBo.Status.fromD201(new BigDecimal(state).intValueExact());
            fields.add(status==null ? "" : status.textZh());
            var directions=new LinkedHashSet<String>();
            var byAxis=new StringJoiner(" / ");
            var speeds=new StringJoiner(" / ");
            BigDecimal sum=BigDecimal.ZERO;
            int count=0;
            boolean conflictingStop=false;
            for (int i=1;i<=4;i++) {
                String axis="轴"+i+"_";
                String direction=switch (value(row,axis+"方向")) {
                    case "UP" -> "上行";
                    case "DOWN" -> "下行";
                    case "STOP" -> "停止";
                    default -> "";
                };
                if (!direction.isEmpty()) {
                    directions.add(direction);
                    byAxis.add(i+"号"+direction);
                }
                String speed;
                if (columns.containsKey(axis+"有效速度")) {
                    speed=switch (value(row,axis+"速度来源")) {
                        case "MEASURED","HEIGHT_DELTA","CONFIRMED_STOP" -> value(row,axis+"有效速度");
                        default -> "";
                    };
                } else speed="1".equals(value(row,axis+"速度有效")) ? value(row,axis+"速度(m/min)") : "";
                if (!speed.isEmpty() && !direction.isEmpty()) {
                    var reading=new BigDecimal(speed);
                    if ("停止".equals(direction) && reading.signum()!=0) {
                        conflictingStop=true;
                        continue;
                    }
                    if (!"停止".equals(direction) && reading.signum()<=0) continue;
                    sum=sum.add(reading);
                    count++;
                    speeds.add(i+"号 "+number(speed,3));
                }
            }
            fields.add(directions.size()==1 ? directions.iterator().next() : byAxis.toString());
            if (conflictingStop && directions.size()==1) fields.add("");
            else if (operation==OperationMode.AUTO && directions.size()==1 && count>0) {
                fields.add(sum.divide(BigDecimal.valueOf(count),3,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString());
            } else fields.add(speeds.toString());
            for (int i=1;i<=4;i++) {
                String axis="轴"+i+"_";
                fields.add(number(value(row,axis+"高度(m)"),3));
                for (String name:List.of("绳1拉力(kg)","绳2拉力(kg)","转矩等效力(kg)"))
                    fields.add(number(value(row,axis+name),2));
            }
            return String.join(",",fields)+"\r\n";
        } catch (NumberFormatException | ArithmeticException badValue) {
            throw new IOException("逐轮诊断数值异常，保留明细",badValue);
        }
    }
}
