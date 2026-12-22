package com.company.project.cleaning;

import com.company.project.Application;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import java.math.BigDecimal;
import java.util.ArrayList;
import com.company.project.domain.AccountProjections.SessionAccount;
import com.company.project.security.JwtTokenProvider;
import com.company.project.service.CleaningLobbyService;
import com.company.project.service.UserService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = Application.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"cleaning.plc.enabled=false", "cleaning.realtime.push-interval-ms=100",
                "spring.profiles.active=offline-test","spring.datasource.url=jdbc:mysql://127.0.0.1:9/offline_test",
                "spring.datasource.username=offline","spring.datasource.password=offline",
                "jwt.secret=offline-unit-tests-secret-at-least-32-bytes","jwt.expiration=86400000"})
class RealtimePushIntegrationTest {
    @LocalServerPort int port;
    @Autowired JwtTokenProvider tokens;
    @Autowired CleaningLobbyService lobby;
    @Autowired ObjectMapper json;
    @MockBean UserService users;
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void account() {
        enabled.set(true);
        // 推送线程也会读取用户。先准备好两个账号，避免在读流期间并发修改同一个 mock。
        when(users.findSessionAccountByUsername("statsReader")).thenReturn(
                new SessionAccount(43L,"statsReader","SUPER",1));
        when(users.findSessionAccountByUsername("alice")).thenAnswer(invocation ->
                new SessionAccount(42L, "alice", "NORMAL", enabled.get() ? 1 : 0));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5));
    }

    private String nextEvent(BufferedReader reader) throws Exception {
        var read = CompletableFuture.supplyAsync(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) if (line.startsWith("data:")) return line.substring(5).trim();
                return null;
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        });
        return read.get(5, TimeUnit.SECONDS);
    }

    @Test void authenticatedStreamReceivesFactsAndStopsAfterAccountIsDisabled() throws Exception {
        String token = tokens.generateToken("alice", "VIEWER");
        var response = client.send(request("/api/cleaning/devices/plc-001/realtime/stream")
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        try (var body = response.body(); var reader = new BufferedReader(new InputStreamReader(body))) {
            JsonNode initial = json.readTree(nextEvent(reader));
            assertFalse(initial.path("data").path("available").asBoolean());
            // 在推送连接打开期间插入一批页面操作。该请求不得产生设备采样。
            String batch="""
                    [{"at":1796347200000,"tab":1,"seq":1,"page":"history","type":"click","action":"查询",
                      "status":0,"ms":0,"line":0,"column":0,"count":0}]
                    """;
            var logged=client.send(request("/api/page-activity").header("Authorization","Bearer "+token)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(batch)).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(204,logged.statusCode());
            // 只有同批确认手动模式，展示拉力才直接等于实测。保留原来的 321 kg 断言。
            var sample=BusinessOwnershipTest.snapshot(1,"321",true);
            var points=new ArrayList<>(sample.points());
            points.removeIf(p->"manualMode".equals(p.field()));
            points.add(new PlcDeviceSnapshotBo.Point("mode","operationMode",1,null,null,null,"",
                    BigDecimal.ONE,BigDecimal.ZERO,true,BigDecimal.ZERO,sample.sampledAt()));
            lobby.acceptDeviceSnapshot(new PlcDeviceSnapshotBo(sample.deviceId(),true,1,sample.sampledAt(),points,true,sample.sampledAt()));
            JsonNode update = json.readTree(nextEvent(reader));
            assertTrue(update.path("data").path("available").asBoolean());
            assertEquals(321, update.path("data").path("data").path("ropes").get(0).path("tension").asInt());
            // 统计只对 SUPER 开放，读流和写页面日志仍使用普通账号。
            assertEquals(403,client.send(request("/api/cleaning/devices/plc-001/statistics")
                    .header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
            var statistics = client.send(request("/api/cleaning/devices/plc-001/statistics")
                    .header("Authorization", "Bearer " + tokens.generateToken("statsReader","SUPER")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, statistics.statusCode());
            assertEquals(1, json.readTree(statistics.body()).path("data").path("acceptedSamples").asLong());
            enabled.set(false);
            var denied=client.send(request("/api/cleaning/devices/plc-001/realtime")
                    .header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.discarding());
            assertEquals(401,denied.statusCode());
            assertNull(nextEvent(reader), "disabled accounts must not continue receiving measurements");
        }
    }

    @Test void anonymousStreamIsRejectedBeforeOpeningConnection() throws Exception {
        var response = client.send(request("/api/cleaning/devices/plc-001/realtime/stream").GET().build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(401, response.statusCode());
    }
}
