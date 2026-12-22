package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 每次在 JUnit 临时目录初始化独立 MySQL 8，完全由本次测试拥有。 */
public final class MeterTestDatabase implements AutoCloseable {
    static final String SITE="METER-E2E", SOURCE="meter-plc", USER="meter-reader";
    private static final List<String> MIGRATIONS=List.of(
            "V20261116__create_refactor_schema","V20261116_02__connect_runtime_schema",
            "V20261117__force_modes_and_saved_points","V20261118__runtime_sample_origin",
            "V20261118_02__run_commit_recovery","V20261118_03__daily_trend_rollup","V20261118_04__trend_backfill_and_basis",
            "V20261120__device_force_totals","V20261120_02__system_work_time","V20261122__alarm_event_feed_and_run_code",
            "V20261122_03__work_timing_settlement","V20261122_04__system_work_periods",
            "V20261123__historical_height_period_work","V20261123_02__meter_force_detail",
            "V20261124__force_detail_v2_and_representatives","V20261129__device_force_total_actual_kg",
            "V20261214__run_visibility");
    final String url;
    final DriverManagerDataSource reader;
    final JdbcTemplate db;
    private final Process server;
    private final Path dataDirectory;

    public MeterTestDatabase(Path root) throws Exception {
        this(root,"meter_e2e");
    }

    MeterTestDatabase(Path root, String schema) throws Exception {
        if (!"meter_e2e".equals(schema) && !"plan08_test".equals(schema))
            throw new IllegalArgumentException("只允许独立测试库");
        String binary=System.getenv().getOrDefault("METER_IT_MYSQLD","mysqld");
        Path data=Files.createDirectory(root.resolve("mysql")), log=root.resolve("mysql.log");
        dataDirectory=data;
        Process init;
        try {
            init=new ProcessBuilder(binary,"--no-defaults","--initialize-insecure","--datadir="+data)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        } catch (IOException e) {
            throw new IOException("无法启动 mysqld。请安装 MySQL 8 并将 mysqld 加入 PATH，或配置 METER_IT_MYSQLD。",e);
        }
        if (!init.waitFor(90,TimeUnit.SECONDS)) {
            init.destroyForcibly().waitFor();
            throw new IOException("初始化独立 MySQL 超时 "+log);
        }
        if (init.exitValue()!=0) throw new IOException("初始化独立 MySQL 失败 "+Files.readString(log));
        int port;
        try (var reserved=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) { port=reserved.getLocalPort(); }
        var args=new ArrayList<>(List.of(binary,"--no-defaults","--datadir="+data,"--bind-address=127.0.0.1",
                "--port="+port,"--mysqlx=OFF","--skip-log-bin","--default-time-zone=+00:00"));
        if (!System.getProperty("os.name").startsWith("Windows")) args.add("--socket="+root.resolve("mysql.sock"));
        else args.addAll(List.of("--no-monitor","--console"));
        server=new ProcessBuilder(args)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        String base="jdbc:mysql://127.0.0.1:"+port+"/";
        String options="?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&allowPublicKeyRetrieval=true&sslMode=DISABLED&connectTimeout=1000&socketTimeout=5000";
        url=base+schema+options;
        reader=new DriverManagerDataSource(url,"root","");
        db=new JdbcTemplate(reader);
        try {
            long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            SQLException last=null;
            boolean ready=false;
            while (server.isAlive() && System.nanoTime()<deadline) {
                try (var connection=DriverManager.getConnection(base+options,"root",""); var statement=connection.createStatement()) {
                    try (var r=statement.executeQuery("SELECT @@datadir")) {
                        if (!r.next() || !Files.isSameFile(data,Path.of(r.getString(1)))) throw new IOException("连接未命中本次临时 MySQL");
                    }
                    statement.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
                    ready=true; break;
                } catch (SQLException e) { last=e; Thread.sleep(150); }
            }
            if (!ready) throw new IOException("独立 MySQL 未就绪。检查本机回环 TCP 及 MySQL 8。"+log+
                    "\n"+Files.readString(log,StandardCharsets.UTF_8),last);
            try (var connection=reader.getConnection()) {
                for (String script:MIGRATIONS) {
                    var path=Path.of("docs/database/migrations",script+".sql");
                    ScriptUtils.executeSqlScript(connection,new EncodedResource(new FileSystemResource(path),StandardCharsets.UTF_8));
                }
            }
            if (db.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_schema=DATABASE() AND constraint_name='ck_meter_force_detail' AND enforced='YES'",Integer.class)!=1)
                throw new IllegalStateException("缺少逐米留样约束 ck_meter_force_detail");
        } catch (Exception | Error failure) { close(); throw failure; }
    }

    /** 只补齐全新测试库的采集日期表和独立明细约束，不执行现场历史回填。 */
    void installDetailSchema() throws IOException {
        var migrations=Path.of("docs/database/migrations");
        var days=Files.readString(migrations.resolve("V20261125__force_collection_days.sql"));
        db.execute(days.substring(0,days.indexOf("-- Direct SQL maintenance")));
        for(var script:List.of("V20261127_02__independent_force_detail",
                "V20261127_03__allow_manual_detail_missing_speed","V20261128__confirmed_motion_stop"))
            db.execute(Files.readString(migrations.resolve(script+".sql")));
    }

    void publish(int plcPort) throws Exception {
        db.update("INSERT INTO user_account(username,display_name,role,password_hash,enabled) VALUES(?,?,'NORMAL','fixture-only',1)",USER,USER);
        db.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled,archive_snapshot) VALUES(?,?,?,1,JSON_OBJECT('allowedUsernames',JSON_ARRAY(?)))",SITE,SITE,SITE,USER);
        long site=db.queryForObject("SELECT id FROM site_system WHERE system_code=?",Long.class,SITE);
        db.update("INSERT INTO data_source(system_id,source_code,source_name,source_kind,protocol,enabled) VALUES(?,?,?,'PLC','MODBUS_TCP',1)",site,SOURCE,SOURCE);
        long source=db.queryForObject("SELECT id FROM data_source WHERE system_id=?",Long.class,site);
        Device mapping=mapping(plcPort);
        createDevices(db, site);
        var json=new ObjectMapper().writeValueAsString(configuration(source,mapping));
        db.update("INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,published_by,published_at) SELECT ?,1,'PUBLISHED',?,id,id,UTC_TIMESTAMP(3) FROM user_account WHERE username=?",site,json,USER);
    }

    static Map<String,Object> configuration(long source, Device mapping) {
        return Map.of("plcSources",Map.of(Long.toString(source),mapping),
                "forceDisplaySettings",Map.of("version",1,"sensorLowerKg",1,"sensorUpperKg",3000,"upperTrigger","ABOVE","lowerPolicy","ACTUAL"));
    }

    public DriverManagerDataSource dataSource() { return reader; }

    public static void createDevices(JdbcTemplate db, long site) {
        for (int slot=1;slot<=4;slot++) {
            String w="W"+slot;
            db.update("INSERT INTO power_device(system_id,device_code,runtime_key,device_name,slot_no,enabled) VALUES(?,?,?,?,?,1)",site,w,w,w,slot);
            long device=db.queryForObject("SELECT id FROM power_device WHERE system_id=? AND slot_no=?",Long.class,site,slot);
            for (int rope=1;rope<=2;rope++) {
                int i=(slot-1)*2+rope;
                db.update("INSERT INTO device_component(device_id,component_type,slot_no,component_code,runtime_key,rope_key,component_name,enabled) VALUES(?,'TENSION_SENSOR',?,?,?,?,?,1)",device,rope,"S"+i,"S"+i,"R"+i,"S"+i);
            }
            db.update("INSERT INTO device_component(device_id,component_type,slot_no,component_code,runtime_key,component_name,enabled) VALUES(?,'DRIVE_MOTOR',1,?,?,?,1)",device,"M"+slot,"M"+slot,"M"+slot);
        }
    }

    static Device fullTravelMapping(int port, long revision) {
        Device device = mapping(port);
        device.setHeightMin(new BigDecimal("1.20"));
        device.setEncoderReferenceHeight(device.getHeightMin());
        device.setHeightMax(new BigDecimal("27.20"));
        device.setConfigurationVersion(revision);
        return device;
    }

    static Device mapping(int port) {
        var d=new Device();
        d.setId(SOURCE); d.setEnabled(true); d.setHost("127.0.0.1"); d.setPort(port);
        d.setConfigurationVersion(1L); d.setOperationModeCoversForceBatch(true);
        d.setRuntimeIntervalMs(1000L); d.setAlarmIntervalMs(120); d.setMotorForceDivisor(BigDecimal.valueOf(100));
        d.setEncoderReferenceHeight(BigDecimal.ONE); d.setHeightMin(BigDecimal.ONE); d.setHeightMax(new BigDecimal("2.121"));
        point(d,"automaticRunState",1,200,null,DataType.INT16);
        point(d,"systemState",1,201,null,DataType.INT16);
        point(d,"operationMode",1,10,null,DataType.BOOLEAN);
        point(d,"automaticCycleActive",1,106,null,DataType.BOOLEAN);
        point(d,"cycleCompleted",1,204,null,DataType.BOOLEAN);
        for (int slot=0;slot<4;slot++) {
            String w="W"+(slot+1);
            d.getEncoderBottomCounts().put(slot+1,BigDecimal.valueOf(MeterPlcScript.ZERO[slot]));
            point(d,"winchUp",slot+1,402+2*slot,w,DataType.BOOLEAN);
            point(d,"winchDown",slot+1,403+2*slot,w,DataType.BOOLEAN);
            var encoder=point(d,"encoderCount",slot+1,53+2*slot,w,DataType.INT32);
            encoder.setByteOrder(ByteOrder.CDAB);
            var speed=point(d,"winchSpeed",slot+1,80+slot,w,DataType.INT16);
            speed.setScale(new BigDecimal("0.1"));
            speed.setUnit("m/min"); speed.setInvalidValue(BigDecimal.valueOf(MeterPlcScript.INVALID));
            var motor=point(d,"winchTorque",slot+1,70+slot,w,DataType.INT16);
            motor.setUnit("kg"); motor.setScale(new BigDecimal("36.37895267497055569435026232199579"));
            motor.setInvalidValue(BigDecimal.valueOf(MeterPlcScript.INVALID));
            for (int rope=0;rope<2;rope++) {
                int i=2*slot+rope;
                var p=point(d,"ropeTension",i+1,30+i,w,DataType.INT16);
                p.setUnit("kg"); p.setSensorId("S"+(i+1)); p.setRopeId("R"+(i+1));
                p.setInvalidValue(BigDecimal.valueOf(MeterPlcScript.INVALID));
            }
        }
        return d;
    }
    static Point point(Device d,String field,int index,int address,String winch,DataType type) {
        var p=new Point();
        p.setId(field+"-"+index); p.setField(field); p.setIndex(index); p.setWinchId(winch);
        p.setDataType(type); p.setAddress(address); p.setFunctionCode(type==DataType.BOOLEAN ? 1 : 3);
        p.setSymbol((type==DataType.BOOLEAN?"M":"D")+address); p.setEnabled(true);
        d.getPoints().add(p);
        return p;
    }
    @Override public void close() throws InterruptedException {
        if (!server.isAlive()) return;
        try (var connection=reader.getConnection();var statement=connection.createStatement()) {
            boolean sameDirectory;
            try (var rows=statement.executeQuery("SELECT @@datadir")) {
                sameDirectory=rows.next() && Files.isSameFile(dataDirectory,Path.of(rows.getString(1)));
            }
            if (sameDirectory) {
                statement.execute("SHUTDOWN");
                if (server.waitFor(10,TimeUnit.SECONDS)) return;
            }
        } catch(SQLException|IOException unavailable) {
            // Startup or shutdown failures still belong to the process this fixture launched.
        }
        server.destroy();
        if (!server.waitFor(10,TimeUnit.SECONDS)) server.destroyForcibly().waitFor();
    }
}
