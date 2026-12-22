package com.company.project.presentation.web;

import com.company.project.domain.bo.telemetry.RunHistoryBo.AverageWindow;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Height;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedAverage;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.WinchAverageQuery;
import com.company.project.vo.page.PageResponses.AveragePeriod;
import com.company.project.vo.page.PageResponses.AveragePoint;
import com.company.project.vo.page.PageResponses.AverageSeries;
import com.company.project.vo.page.PageResponses.WinchAverageResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.TransactionException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/** 单台动力详情按钮共用的已发布曲线投影。 */
final class WinchAveragePageQueries {
    private static final ZoneId BUSINESS_ZONE=ZoneId.of("Asia/Shanghai");
    private static final Logger log=LoggerFactory.getLogger(WinchAveragePageQueries.class);
    private final PageAccess access;

    WinchAveragePageQueries(PageAccess access) {
        this.access=access;
    }

    WinchAverageResponse query(WinchAverageQuery query, Authentication auth, String requestId) {
        LocalDate today=LocalDate.now(BUSINESS_ZONE);
        var periods=periods(query.getComparisonView(),today);
        var sources=new LinkedHashSet<>(Arrays.asList(query.getSources().split(",")));
        try {
            var resolved=access.resolve(query.getSystemCode(),requestId,"device:read",auth);
            var winch=access.winch(resolved.system(),query.getWinchCode());
            var reader=access.history(resolved);
            if (reader==null) throw new IllegalStateException("正式历史尚未启用");
            var saved=reader.displayAverages(winch.winchId(),periods.stream().map(ComparisonPeriod::window).toList(),sources);
            var result=new ArrayList<AveragePeriod>();
            boolean unresolved=false;
            for (var period:periods) {
                var summary=saved.get(period.window());
                if (summary==null || summary.unresolvedReason()!=null) {
                    unresolved=true;
                    log.info("Winch average pending requestId={} system={} winch={} view={} sources={} period={} start={} computed={} requested={} reason={}",
                            requestId,query.getSystemCode(),query.getWinchCode(),query.getComparisonView(),sources,period.window().periodType(),period.window().startDate(),
                            summary==null?null:summary.computedVersion(),summary==null?null:summary.requestedVersion(),
                            summary==null?"SUMMARY_NOT_RETURNED":summary.unresolvedReason());
                }
                if (summary!=null && summary.dataThrough()!=null && !summary.heights().isEmpty()) {
                    var available=response(period,summary,sources);
                    if (!available.series().isEmpty()) result.add(available);
                }
            }
            if (result.isEmpty() && unresolved) throw unavailable();
            return new WinchAverageResponse(List.copyOf(result));
        } catch (PageApiException failure) {
            if (failure.status()!=503 || "AVERAGE_COMPARISON_UNAVAILABLE".equals(failure.errorCode())) throw failure;
            log.warn("Winch average unavailable requestId={} system={} winch={} view={} sources={} reason={}",
                    requestId,query.getSystemCode(),query.getWinchCode(),query.getComparisonView(),sources,failure.errorCode());
            throw unavailable();
        } catch (DataAccessException | TransactionException | IllegalStateException | UnsupportedOperationException failure) {
            log.warn("Winch average read failed requestId={} system={} winch={} view={} sources={}",
                    requestId,query.getSystemCode(),query.getWinchCode(),query.getComparisonView(),sources,failure);
            throw unavailable();
        }
    }

    private static AveragePeriod response(ComparisonPeriod period, SavedAverage summary, LinkedHashSet<String> sources) {
        var series=new ArrayList<AverageSeries>();
        for (var source:sources) {
            var points=summary.heights().stream().filter(height->source.equals(height.source()))
                    .sorted(Comparator.comparing(Height::targetHeight)).map(WinchAveragePageQueries::point).toList();
            if (!points.isEmpty()) series.add(new AverageSeries(source,points));
        }
        return new AveragePeriod(period.id(),period.name(),period.window().periodType(),period.window().startDate(),
                summary.dataThrough().atZone(BUSINESS_ZONE).toOffsetDateTime(),
                HistoryPageQueries.dataDateRange(summary.heights()),List.copyOf(series));
    }

    private static AveragePoint point(Height height) {
        var saved=HistoryPageQueries.heightPoint(height);
        return new AveragePoint(saved.height(),saved.value().movePointLeft(3),saved.value(),saved.speed());
    }

    private static List<ComparisonPeriod> periods(String view, LocalDate today) {
        var month=today.withDayOfMonth(1);
        var year=today.withDayOfYear(1);
        var thisMonth=new ComparisonPeriod("MONTH","本月平均",new AverageWindow("MONTH",month));
        var thisYear=new ComparisonPeriod("YEAR","本年平均",new AverageWindow("YEAR",year));
        return switch (view) {
            case "DAY" -> List.of(new ComparisonPeriod("TODAY","本日平均",new AverageWindow("DAY",today)),
                    new ComparisonPeriod("YESTERDAY","昨日平均",new AverageWindow("DAY",today.minusDays(1))),
                    new ComparisonPeriod("PREVIOUS_MONTH_DAILY","上月日平均",new AverageWindow("MONTH",month.minusMonths(1),true)));
            case "MONTH" -> List.of(thisMonth,
                    new ComparisonPeriod("PREVIOUS_MONTH","上月平均",new AverageWindow("MONTH",month.minusMonths(1))),
                    new ComparisonPeriod("PREVIOUS_YEAR","去年同月平均",new AverageWindow("MONTH",month.minusYears(1))));
            case "YEAR" -> List.of(thisYear,
                    new ComparisonPeriod("PREVIOUS_YEAR","去年平均",new AverageWindow("YEAR",year.minusYears(1))));
            default -> throw new PageApiException(400,"INVALID_PERIOD","周期无效");
        };
    }

    private static PageApiException unavailable() {
        return new PageApiException(503,"AVERAGE_COMPARISON_UNAVAILABLE","平均曲线暂时不可用，请稍后重试");
    }

    private record ComparisonPeriod(String id, String name, AverageWindow window) {}
}
