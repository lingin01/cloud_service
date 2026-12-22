package com.company.project.service.cleaning;

import java.io.*;
import java.math.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 只读的本机设备端。只有测量组的所有报文和结尾模式读都应答后才切换样本。 */
final class MeterPlcScript implements AutoCloseable {
    static final int INVALID = Short.MIN_VALUE;
    static final int[] ZERO = {810518, 114606, 710827, 716125};
    static final int[] ASCENT = {106,110,120,130,136,140,150,160,170,180,190,200};
    static final int[] DESCENT = {199,197,193,182,172,158,154,139,122,109,100};
    enum Force { ALL, FIRST_ROPE, NONE }
    record Frame(String label, int cm, int direction, boolean auto, int marker, Force force, int speed, int bottomCm) {
        Frame(String label, int cm, int direction, boolean auto, int marker, Force force, int speed) {
            this(label, cm, direction, auto, marker, force, speed, 100);
        }
        int count(int slot) {
            double meters = (cm - bottomCm) / 100.0;
            double turns = meters <= 12.516 ? meters / 1.043
                    : meters <= 25.7988 ? 12 + (meters - 12.516) / 1.1069
                    : 24 + (meters - 25.7988) / 1.171;
            // 最高位取限位内最近的整计数，防止模拟器的量化误差越过上限。
            int pulses = cm == 2720 ? (int)Math.floor(turns * 8192) : (int)Math.round(turns * 8192);
            return ZERO[slot] + pulses;
        }
        BigDecimal height() {
            var turns = BigDecimal.valueOf(count(0)-ZERO[0]).divide(BigDecimal.valueOf(8192));
            var displacement = turns.doubleValue() <= 12 ? turns.multiply(new BigDecimal("1.043"))
                    : turns.doubleValue() <= 24 ? new BigDecimal("12.516").add(turns.subtract(BigDecimal.valueOf(12)).multiply(new BigDecimal("1.1069")))
                    : new BigDecimal("25.7988").add(turns.subtract(BigDecimal.valueOf(24)).multiply(new BigDecimal("1.171")));
            return BigDecimal.valueOf(bottomCm, 2).add(displacement);
        }
        int word(int address) {
            if (address == 200) return direction > 0 ? 1 : direction < 0 ? 3 : cm > bottomCm ? 2 : 0;
            if (address == 201) return !auto ? 3 : cm == bottomCm && direction == 0 ? 2 : 1;
            if (address >= 30 && address < 38) {
                int channel = address - 30;
                if (!auto && channel >= 2 || force == Force.NONE || force == Force.FIRST_ROPE && channel != 0) return INVALID;
                return 400 + marker + channel * 10;
            }
            if (address >= 70 && address < 74) {
                int slot = address - 70;
                if (!auto && slot > 0 || force != Force.ALL) return INVALID;
                return marker + 998 + slot; // B02 的 D70 原字为 1000。
            }
            if (address >= 53 && address <= 60) {
                int slot = (address - 53) / 2;
                int value = !auto && slot > 0 ? 0 : count(slot);
                return (address - 53) % 2 == 0 ? value & 65535 : value >>> 16;
            }
            if (address >= 80 && address < 84) return speed;
            throw new IllegalArgumentException("未编排的 D" + address);
        }
        boolean bit(int address) {
            if (address == 10) return auto;
            if (address == 106) return auto && !(cm == bottomCm && direction == 0);
            if (address == 204) return label.startsWith("END");
            if (address >= 402 && address <= 409)
                return (auto || address < 404) && direction == ((address - 402) % 2 == 0 ? 1 : -1);
            throw new IllegalArgumentException("未编排的 M" + address);
        }
    }

    static List<Frame> script() {
        var frames = new ArrayList<Frame>();
        for (boolean auto : List.of(false,true)) {
            String prefix = auto ? "A" : "M";
            int offset = auto ? 100 : 0;
            for (int i=0; i<4; i++) frames.add(new Frame(prefix+"-idle"+i,100,0,auto,offset+50+i,Force.ALL,0));
            for (int i=0; i<ASCENT.length; i++)
                frames.add(new Frame(prefix+"-B"+String.format(Locale.ROOT,"%02d",i+1),ASCENT[i],1,
                        auto,offset+i+1,Force.ALL,i==0 ? 36 : i==1 ? 24 : INVALID));
            frames.add(new Frame(prefix+"-T1",204,1,auto,offset+13,Force.ALL,INVALID));
            frames.add(new Frame(prefix+"-T2",210,1,auto,offset+14,Force.ALL,INVALID));
            frames.add(new Frame(prefix+"-T3",212,1,auto,offset+15,Force.ALL,INVALID));
            for (int i=0; i<3; i++) frames.add(new Frame(prefix+"-top"+i,212,0,auto,offset+20+i,Force.ALL,0));
            // 换向首批没有实测速。不能沿用上行速度或跨段估速。
            frames.add(new Frame(prefix+"-turn",206,-1,auto,offset+25,Force.ALL,INVALID));
            for (int i=0; i<DESCENT.length; i++) {
                Force valid = switch (i) {
                    case 3,4,7,8 -> Force.NONE;
                    case 10 -> Force.FIRST_ROPE;
                    default -> Force.ALL;
                };
                // 相邻的 D1 和 D2 返回相同力值，但编码器计数、时间和采集身份不同。
                frames.add(new Frame(prefix+"-D"+(i+1),DESCENT[i],-1,auto,offset+30+Math.max(1,i),valid,INVALID));
            }
            for (int i=0; i<4; i++) frames.add(new Frame((auto?"END":prefix+"-bottom")+i,100,0,auto,offset+60+i,Force.ALL,0));
        }
        // 独立手动缺口：断线前后仍取同一上行方向。恢复首批缺少单机速度，下一批应能重新估速。
        frames.add(new Frame("G-idle",100,0,false,191,Force.NONE,0));
        frames.add(new Frame("G-before",105,1,false,192,Force.NONE,30));
        frames.add(new Frame("G-after",109,1,false,193,Force.ALL,INVALID));
        frames.add(new Frame("G-valid",115,1,false,194,Force.ALL,INVALID));
        frames.add(new Frame("G-return",108,-1,false,195,Force.NONE,INVALID));
        frames.add(new Frame("G-park",100,0,false,196,Force.NONE,0));
        return List.copyOf(frames);
    }

    static List<Frame> fullTravel() {
        var frames = new ArrayList<Frame>();
        for (boolean auto : List.of(false, true)) {
            String phase = auto ? "自动" : "手动";
            for (int i=0; i<5; i++) append(frames, phase+"出发前", 120, 0, auto);
            for (int cm=130; cm<=2720; cm+=10) append(frames, phase+"上行", cm, 1, auto);
            for (int i=0; i<5; i++) append(frames, phase+"顶部停稳", 2720, 0, auto);
            for (int cm=2710; cm>=120; cm-=10) append(frames, phase+"下行", cm, -1, auto);
            for (int i=0; i<5; i++) append(frames, auto?"END回底":"手动回底", 120, 0, auto);
        }
        return List.copyOf(frames);
    }

    private static void append(List<Frame> frames, String phase, int cm, int direction, boolean auto) {
        int marker = frames.size()+1;
        frames.add(new Frame(phase+"-"+marker, cm, direction, auto, marker, Force.ALL, direction==0?0:60, 120));
    }

    private final List<Frame> frames;
    private final ServerSocket server;
    private final Thread worker;
    private volatile Socket connection;
    private volatile boolean closed;
    private volatile Throwable failure;
    private int index, block;
    private boolean started, done, modeSeen, disconnected;
    private final Map<String,List<String>> trace = new LinkedHashMap<>();
    private final Map<String,String> stateReads = new LinkedHashMap<>();
    private final List<String> window = new ArrayList<>();
    private static final int[][] BLOCKS = {{30,8},{70,4},{53,8},{80,4}};

    MeterPlcScript() throws IOException {
        this(script());
    }
    MeterPlcScript(List<Frame> frames) throws IOException {
        this.frames = List.copyOf(frames);
        server = new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
        worker = new Thread(this::serve,"meter-it-plc");
        worker.setDaemon(true);
        worker.start();
    }
    int port() { return server.getLocalPort(); }
    synchronized void startTravel() { started=true; }
    synchronized String last() {
        return frames.get(index).label()+" block="+block+" "+(window.isEmpty() ? trace.get(frames.get(index).label()) : window)
                +(failure==null ? "" : " PLC 网络故障 "+failure);
    }
    synchronized String evidence(String label) { return label+" "+trace.get(label); }
    synchronized void awaitTravel() throws Exception {
        long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(Math.max(180,frames.size()*4L));
        int seen=index;
        long advancedAt=System.nanoTime();
        while (!done && failure==null && System.nanoTime()<limit) {
            wait(250);
            if (seen!=index) {
                seen=index; advancedAt=System.nanoTime();
                if (frames.size()>100 && index%100==0)
                    System.out.printf("PLC 已应答 %d/%d 批，当前 %s，%.2f m%n",index,frames.size(),frames.get(index).label(),frames.get(index).cm()/100.0);
            } else if (System.nanoTime()-advancedAt>TimeUnit.SECONDS.toNanos(75)) break;
        }
        if (failure!=null || !done) throw new AssertionError("PLC 网络回放未完成 "+last(),failure);
        for (var frame : frames) if (!trace.containsKey(frame.label()))
            throw new AssertionError("缺少原始网络应答 "+frame.label());
    }

    synchronized void awaitPolling() throws InterruptedException {
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
        while (trace.isEmpty() && failure==null && System.nanoTime()<deadline) wait(250);
        if (trace.isEmpty()) throw new AssertionError("日常后端尚未完成模拟 PLC 的首批网络采集。检查 prod、数据库点表及后端日志。"+last(),failure);
    }

    private void serve() {
        try {
            while (!closed) {
                try (Socket peer=server.accept()) { serveSession(peer); }
            }
        } catch (Exception e) {
            synchronized (this) { if (!closed && !done) failure=e; notifyAll(); }
        }
    }

    private void serveSession(Socket peer) throws IOException {
            connection=peer;
            peer.setTcpNoDelay(true);
            var in=new DataInputStream(peer.getInputStream());
            var out=new DataOutputStream(peer.getOutputStream());
            while (!closed) {
                int tx=in.readUnsignedShort();
                if (in.readUnsignedShort()!=0 || in.readUnsignedShort()!=6 || in.readUnsignedByte()!=1)
                    throw new IOException("Modbus MBAP 长度、协议或站号不符");
                int fc=in.readUnsignedByte(), address=in.readUnsignedShort(), count=in.readUnsignedShort();
                synchronized (this) {
                    Frame f=frames.get(index);
                    if (count<1 || count>125 || fc!=1 && fc!=3) throw new IOException("未预期的 Modbus 请求 "+fc+"/"+address+"/"+count);
                    if ("G-after".equals(f.label()) && fc==3 && address==30 && !disconnected) {
                        disconnected=true; block=0; modeSeen=false; window.clear();
                        return; // 本次读取无应答，生产客户端自己重连并重新读取整批。
                    }
                    byte[] payload=new byte[fc==1 ? (count+7)/8 : 2*count];
                    for (int i=0;i<count;i++) {
                        if (fc==1) {
                            if (f.bit(address+i)) payload[i/8] |= (byte)(1<<(i%8));
                        } else {
                            int value=f.word(address+i);
                            payload[2*i]=(byte)(value>>>8);
                            payload[2*i+1]=(byte)value;
                        }
                    }
                    out.writeShort(tx); out.writeShort(0); out.writeShort(payload.length+3);
                    out.writeByte(1); out.writeByte(fc); out.writeByte(payload.length); out.write(payload); out.flush();
                    String observed=(fc==1?"M":"D")+address+"/"+count+"="+HexFormat.of().formatHex(payload);
                    if (fc==3 && address<100) {
                        if (!modeSeen || block>=BLOCKS.length || address!=BLOCKS[block][0] || count!=BLOCKS[block][1])
                            throw new IOException("测量组顺序异常 "+f.label()+" "+observed+" block="+block);
                        window.add(observed);
                        block++;
                    } else if (fc==1 && address==10 && count==1) {
                        if (block==BLOCKS.length) {
                            window.add(observed);
                            var replies=new ArrayList<>(stateReads.values());
                            replies.addAll(window);
                            trace.put(f.label(),List.copyOf(replies));
                            stateReads.clear();
                            window.clear(); block=0; modeSeen=false;
                            if (started && index<frames.size()-1) index++;
                            else if (started) done=true;
                            notifyAll();
                        } else if (block==0) {
                            modeSeen=true;
                            window.clear(); window.add(observed);
                        } else throw new IOException("模式读提前结束 "+f.label()+" "+window);
                    } else stateReads.put(fc+"/"+address,observed);
                }
            }
    }
    @Override public void close() throws IOException {
        closed=true;
        server.close();
        if (connection!=null) connection.close();
    }
}
