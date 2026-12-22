package com.company.project.controller;

import com.company.project.vo.page.PageResponses.HomeSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.util.Objects;
import java.util.regex.Pattern;

/** 只记录经原首页流程鉴权且已生成响应的补拉。客户端字段仅作对照，不参与选源或采集。 */
final class HomeStallDiagnostics {
    private static final Logger LOG = LoggerFactory.getLogger(HomeStallDiagnostics.class);
    private static final Pattern BASELINE = Pattern.compile(
            "(raw|capture)~([A-Za-z0-9._:-]{0,80})~([A-Za-z0-9._:-]{1,80})~([0-9]{1,19})");
    private static final Pattern SEQUENCE = Pattern.compile("[0-9]{1,19}");

    private HomeStallDiagnostics() {}

    static void record(String probe, HomeSnapshot snapshot) {
        if (probe == null || probe.length() > 189 || snapshot == null) return;
        var baseline = BASELINE.matcher(probe);
        if (!baseline.matches()) return;
        String kind = baseline.group(1), source = baseline.group(2), session = baseline.group(3), sequence = baseline.group(4);
        String returnedSession = "raw".equals(kind) ? snapshot.acquisitionSessionId() : snapshot.captureId();
        String outcome;
        if (snapshot.acquisitionSessionId() == null || snapshot.sequence() == null || !SEQUENCE.matcher(snapshot.sequence()).matches())
            outcome = "NO_MEASUREMENT_ID";
        else if ((!source.isEmpty() && !Objects.equals(source, snapshot.sourceCode())) || !session.equals(returnedSession))
            outcome = "DIFFERENT_SOURCE_OR_SESSION";
        else {
            int order = new BigInteger(snapshot.sequence()).compareTo(new BigInteger(sequence));
            outcome = order > 0 ? "NEWER_SEQUENCE" : order < 0 ? "OLDER_SEQUENCE" : "SAME_SEQUENCE";
        }
        LOG.info("home-stall-snapshot system={} baselineKind={} baselineSource={} baselineSession={} baselineSeq={} "
                + "returnedSource={} returnedSession={} returnedCapture={} returnedSeq={} sampledAt={} serverOutcome={}",
                snapshot.systemCode(), kind, source, session, sequence, snapshot.sourceCode(), snapshot.acquisitionSessionId(),
                snapshot.captureId(), snapshot.sequence(), snapshot.updatedAt(), outcome);
    }
}
