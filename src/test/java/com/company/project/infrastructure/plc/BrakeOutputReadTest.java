package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcPointEvidence;
import com.company.project.domain.bo.plc.PlcReadGroup;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 只使用本机临时端口。每轮读取五个输出位，验证真实请求、位序和日志证据。 */
class BrakeOutputReadTest {
    @Test void readsFiveOutputCoilsTogetherAndKeepsBothEdges() throws Exception {
        try (var cabinet = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            cabinet.setSoTimeout(5000);
            var device = new PlcAccessProperties.Device();
            device.setId("test-outputs");
            device.setEnabled(true);
            device.setHost("127.0.0.1");
            device.setPort(cabinet.getLocalPort());
            device.setConfigurationVersion(22L);
            device.setRequestTimeoutMs(5000);
            for (int i = 0; i < 5; i++) {
                var point = new PlcAccessProperties.Point();
                point.setId("event-Y" + i);
                point.setSymbol("Y" + i);
                point.setField("fieldEvent_Y" + i);
                point.setEnabled(true);
                point.setAddress(64512 + i);
                point.setFunctionCode(1);
                point.setDataType(PlcAccessProperties.DataType.BOOLEAN);
                point.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
                point.setLogMode(PlcPointEvidence.LogMode.CHANGE);
                PlcAccessProperties.validatePoint(point, false);
                device.getPoints().add(point);
            }
            var scheduler = new PlcReadScheduler(device);
            scheduler.apply(device.collectionPolicy(), 22L);
            int[] masks = {0, 0b10101, 0b01010, 0};
            var response = new FutureTask<Void>(() -> {
                try (var peer = cabinet.accept()) {
                    peer.setSoTimeout(5000);
                    var in = new DataInputStream(peer.getInputStream());
                    var out = new DataOutputStream(peer.getOutputStream());
                    for (int mask : masks) {
                        int transaction = in.readUnsignedShort();
                        assertEquals(0, in.readUnsignedShort());
                        assertEquals(6, in.readUnsignedShort());
                        assertEquals(device.getUnitId(), in.readUnsignedByte());
                        assertEquals(1, in.readUnsignedByte());
                        assertEquals(64512, in.readUnsignedShort());
                        assertEquals(5, in.readUnsignedShort());
                        out.writeShort(transaction);
                        out.writeShort(0);
                        out.writeShort(4);
                        out.writeByte(device.getUnitId());
                        out.writeByte(1);
                        out.writeByte(1);
                        out.writeByte(mask);
                        out.flush();
                    }
                }
                return null;
            });
            var worker = new Thread(response, "test-output-coils");
            worker.setDaemon(true);
            worker.start();
            try (var transport = scheduler.device) {
                long now = System.nanoTime();
                for (int mask : masks) {
                    var job = scheduler.periodicDue(now, false, true, false);
                    assertNotNull(job);
                    assertEquals(100, job.interval);
                    assertEquals(1, job.blocks.size());
                    var batch = scheduler.step(job);
                    if (response.isDone()) response.get();
                    assertNotNull(batch);
                    assertTrue(batch.online());
                    assertTrue(batch.eventOnly());
                    assertEquals(22L, batch.acquisition().mappingVersion());
                    assertEquals(5, batch.points().size());
                    for (int i = 0; i < 5; i++) {
                        var point = batch.points().get(i);
                        assertTrue(point.valid());
                        assertEquals("event-Y" + i, point.pointId());
                        assertEquals("fieldEvent_Y" + i, point.field());
                        assertEquals((mask >>> i) & 1, point.rawValue().intValueExact());
                        assertEquals("Y" + i, point.evidence().symbol());
                        assertEquals(64512 + i, point.evidence().address());
                        assertEquals(1, point.evidence().functionCode());
                        assertEquals(PlcReadGroup.FAULT_STATUS, point.evidence().group());
                        assertEquals(PlcPointEvidence.LogMode.CHANGE, point.evidence().logMode());
                    }
                    now = job.due;
                    assertNull(scheduler.periodicDue(now - 1, false, true, false));
                }
                response.get(5, TimeUnit.SECONDS);
            }
        }
    }
}
