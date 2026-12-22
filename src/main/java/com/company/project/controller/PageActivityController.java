package com.company.project.controller;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;

/** 页面诊断与控制审计分开。客户端只提供分类和数值，账号由已认证请求确定。 */
@RestController
public final class PageActivityController {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger("smartwash.page.activity");
    private static final Set<String> TYPES=Set.of("open","click","change","navigation","render","script",
            "resource","promise","request","cache","retry","blank","drop","ready");
    private static final Set<String> PAGES=Set.of("home","history","detail","forces","totals","winch","settings",
            "users","logs","alarms","inspection","analysis","login","other");
    private static final Set<String> ACTIONS=Set.of("进入","首页","历史记录","数据管理","查看详情","查询","重试","重新加载",
            "返回","上一页","下一页","分页","导出","关闭","取消","确认","保存","设置参数","用户管理","历史巡检",
            "拉力数据管理","总拉力管理","现场点位日志","实时点位","补齐行为日志读点","退出登录","刷新","切换选项","选择日期","按钮","链接","菜单",
            "表格行","其他控件","历史列表","历史详情","日期索引","拉力筛选","拉力列表","总拉力筛选","总拉力列表",
            "页面资源","页面渲染","页面跳转","页面空白","脚本异常","异步异常","丢弃数量","使用缓存","更新缓存",
            "TypeError","ReferenceError","RangeError","SyntaxError","网络异常","请求超时","请求取消","响应异常",
            "列表已应用","详情已应用","运行参数","提交参数","急停请求","导出任务","下载文件","页面已显示","登录完成","弹窗","切换页签","展开","收起","清空","重置","下载","编辑","删除","新增","长按急停");
    private static final ZoneId BJ=ZoneId.of("Asia/Shanghai");
    private final ObjectMapper json;
    private final Map<String,Integer> rates=new HashMap<>();
    private long second;
    private int batches;
    private record ActivityKey(String user,long tab,int sequence,String trace,String phase,long at) {}
    private final Set<ActivityKey> received=new LinkedHashSet<>();

    synchronized boolean firstReport(String user,JsonNode item) {
        var key=new ActivityKey(user,item.path("tab").asLong(),item.path("seq").asInt(),
                item.path("trace").asText(),item.path("phase").asText(),item.path("at").asLong());
        if (!received.add(key)) return false;
        if (received.size()>8192) received.remove(received.iterator().next());
        return true;
    }

    public PageActivityController(ObjectMapper json) { this.json=json; }

    private synchronized boolean allow(String user,long now) {
        if (second!=now) { rates.clear(); second=now; batches=0; }
        if (batches>=64 || rates.getOrDefault(user,0)>=4) return false;
        batches++;
        rates.merge(user,1,Integer::sum);
        return true;
    }

    @PostMapping(path="/api/page-activity", consumes="application/json")
    public ResponseEntity<Void> collect(Authentication auth,HttpServletRequest request) throws IOException {
        if (auth==null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken)
            return ResponseEntity.status(401).build();
        if (!allow(auth.getName(),Instant.now().getEpochSecond())) return ResponseEntity.status(429).build();
        if (request.getContentLengthLong()>12288) return ResponseEntity.status(413).build();
        byte[] body=request.getInputStream().readNBytes(12289);
        if (body.length>12288) return ResponseEntity.status(413).build();
        JsonNode items;
        try { items=json.readTree(body); }
        catch (IOException malformed) { return ResponseEntity.badRequest().build(); }
        if (items==null || !items.isArray() || items.isEmpty() || items.size()>24)
            return ResponseEntity.badRequest().build();
        for (var item:items) if (!valid(item)) return ResponseEntity.badRequest().build();
        var user=json.writeValueAsString(auth.getName());
        for (var item:items) {
            if (!firstReport(user,item)) continue;
            String detail=readable(user,item);
            MaintenanceLog.PAGE_DETAIL.info("{} {}，接收于 {}",MaintenanceLog.time(Instant.ofEpochMilli(item.path("at").asLong())),
                    detail.substring("客户端 yyyy-MM-dd HH:mm:ss.SSS ".length()),MaintenanceLog.time(Instant.now()));
            String daily=daily(item,detail,auth.getName());
            if(daily!=null)MaintenanceLog.PAGE.info("{}",daily);
            LOG.info("PAGE user={} at={} tab={} seq={} page={} type={} action={} status={} ms={} line={} column={} count={} run={} asset={}",
                    user,Instant.ofEpochMilli(item.path("at").asLong()).atZone(BJ).toOffsetDateTime(),
                    item.path("tab").asLong(),item.path("seq").asInt(),item.path("page").asText(),
                    item.path("type").asText(),item.path("action").asText(),item.path("status").asInt(),
                    item.path("ms").asInt(),item.path("line").asInt(),item.path("column").asInt(),item.path("count").asInt(),
                    item.path("run").asText("-"),item.path("asset").asText("-"));
        }
        return ResponseEntity.noContent().build();
    }

    private static boolean valid(JsonNode n) {
        if (!TYPES.contains(n.path("type").asText()) || !PAGES.contains(n.path("page").asText())
                || !ACTIONS.contains(n.path("action").asText())) return false;
        if (n.has("run") && !n.path("run").asText().matches("20[0-9]{9}")) return false;
        if (n.has("asset") && !n.path("asset").asText().matches("[a-zA-Z0-9_-]{1,80}-[a-zA-Z0-9_-]{8}\\.js")) return false;
        if(n.has("viewResult")&&!n.path("viewResult").isBoolean())return false;
        if(n.has("fromPage")&&!PAGES.contains(n.path("fromPage").asText()))return false;
        if(n.has("startedAt")&&!number(n,"startedAt",4102444800000L))return false;
        if(n.has("cachedAt")&&!number(n,"cachedAt",4102444800000L))return false;
        if(n.has("refresh")&&!n.path("refresh").isBoolean())return false;
        if(n.has("trace")&&!n.path("trace").asText().matches("[A-Za-z0-9._:-]{1,80}"))return false;
        for(String key:List.of("business","rows","total"))if(n.has(key)&&!number(n,key,9007199254740991L))return false;
        if(n.has("phase")&&!Set.of("begin","end","network","timeout","cancel","ignored").contains(n.path("phase").asText()))return false;
        if(n.has("filters")){
            if(!n.path("filters").isObject())return false;
            for(var it=n.path("filters").fields();it.hasNext();){
                var item=it.next();
                if(!FILTERS.containsKey(item.getKey())||!item.getValue().asText().matches("[a-zA-Z0-9_.:+-]{1,72}"))return false;
            }
        }
        if(n.has("field")&&(!UNITS.containsKey(n.path("field").asText())||!numeric(n.path("before").asText())||!numeric(n.path("after").asText())))return false;
        return number(n,"at",4102444800000L) && number(n,"tab",4294967295L) && number(n,"seq",Integer.MAX_VALUE)
                && number(n,"status",999) && number(n,"ms",86400000) && number(n,"line",10000000)
                && number(n,"column",10000000) && number(n,"count",1000000);
    }

    private static final Map<String,String> FILTERS=Map.ofEntries(
        Map.entry("systemCode","系统"),Map.entry("winchCode","动力"),Map.entry("deviceId","设备"),
        Map.entry("sourceKey","来源"),Map.entry("startTime","开始"),Map.entry("endTime","截止"),
        Map.entry("fromAt","开始"),Map.entry("toAt","截止"),Map.entry("page","页码"),Map.entry("pageSize","每页"),
        Map.entry("taskCode","导出任务"),Map.entry("recordCode","记录"),Map.entry("exportType","导出类型"));
    private static final Map<String,String> UNITS=Map.of("startTime","启动时间","intervalMinutes","运行间隔（分钟）",
        "speedMPerMinute","上行速度（米/分）","downSpeedMPerMinute","下行速度（米/分）","topDwellSeconds","顶部停留（秒）");
    private static boolean numeric(String s){return s.matches("[0-9:.+-]{1,24}|未知");}
    static String readable(String user,JsonNode n){
        String page=switch(n.path("page").asText()){
            case "home"->"首页";case "history"->"历史记录";case "detail"->"运行详情";
            case "forces"->"拉力明细";case "totals"->"设备合力";case "settings"->"设置参数";
            case "logs"->"日志";case "inspection"->"历史巡检";case "analysis"->"数据分析";
            case "alarms"->"告警";case "winch"->"动力详情";case "users"->"用户管理";case "login"->"登录";default->"其他页面";};
        String type=n.path("type").asText(),phase=n.path("phase").asText();
        String action=switch(type){
            case "ready"->"定时检查时已发现页面内容";case "blank"->"检查时页面仍为空";
            case "click"->"点击"+n.path("action").asText();case "open"->"进入页面";
            case "request"->n.path("action").asText()+switch(phase){
                case "ignored"->"返回已忽略";case "begin"->"发起请求";case "timeout"->"请求超时";case "network"->"未取得响应";case "cancel"->"请求取消";default->"请求返回";};
            default->n.path("action").asText();};
        var s=new StringBuilder("客户端 ").append(MaintenanceLog.time(Instant.ofEpochMilli(n.path("at").asLong())))
                .append(" ").append(user).append(" 在").append(page).append("，").append(action);
        if(n.hasNonNull("run"))s.append("，轮号 ").append(n.path("run").asText());
        n.path("filters").fields().forEachRemaining(x->s.append("，").append(FILTERS.get(x.getKey())).append(" ").append(x.getValue().asText()));
        if(n.has("field"))s.append("，拟提交 ").append(UNITS.get(n.path("field").asText())).append(" ").append(n.path("before").asText()).append("→").append(n.path("after").asText());
        if("request".equals(type)&&n.path("status").asInt()>0)s.append(phase.isEmpty()?"，旧版响应码 ":"，HTTP ").append(n.path("status").asInt());
        if(n.has("business"))s.append("，业务码 ").append(n.path("business").asLong());
        if(n.has("rows"))s.append("，本页 ").append(n.path("rows").asLong()).append(" 条");
        if(n.has("total"))s.append("，共 ").append(n.path("total").asLong()).append(" 条");
        if(n.path("ms").asLong()>0)s.append("，").append("ready".equals(type)||"blank".equals(type)?"检查时已过 ":"耗时 ").append(n.path("ms").asLong()).append(" 毫秒");
        if("drop".equals(type))s.append("，丢弃 ").append(n.path("count").asLong()).append(" 条");
        if(n.has("asset"))s.append("，资源 ").append(n.path("asset").asText());
        for(String k:List.of("line","column"))if(n.path(k).asInt()>0)s.append(" ").append(k).append("=").append(n.path(k).asInt());
        if(n.has("cachedAt"))s.append("，缓存生成于 ").append(MaintenanceLog.time(Instant.ofEpochMilli(n.path("cachedAt").asLong())));
        if(n.has("refresh"))s.append(n.path("refresh").asBoolean()?"，继续刷新":"，复用缓存");
        if(n.has("startedAt"))s.append("，实际启动 ").append(MaintenanceLog.time(Instant.ofEpochMilli(n.path("startedAt").asLong())));
        if(n.has("fromPage"))s.append("，来自 ").append(n.path("fromPage").asText());
        if(n.has("trace"))s.append("，请求 ").append(n.path("trace").asText());
        return MaintenanceLog.clean(s.append(" [").append(n.path("tab").asLong()).append("/").append(n.path("seq").asLong()).append("]").toString());
    }

    static String daily(JsonNode n,String detail){
        return daily(n,detail,"");
    }

    // 列表的结束日期是开区间。只在有明确的日历范围时写出日期。
    private static String range(JsonNode n){
        var f=n.path("filters");
        try{
            var first=LocalDate.parse(f.path("startTime").asText());
            var last=LocalDate.parse(f.path("endTime").asText()).minusDays(1);
            if(!last.isBefore(first))return " "+first+(last.equals(first)?"":" 至 "+last)+" 的";
        }catch(DateTimeException ignored){ /* 旧网页没有上报日期 */ }
        return "";
    }

    static String daily(JsonNode n,String detail,String user){
        String type=n.path("type").asText(),phase=n.path("phase").asText(),action=n.path("action").asText();
        String page=n.path("page").asText(),from=n.path("fromPage").asText();
        boolean history="history".equals(page)||"detail".equals(page);
        String prefix=MaintenanceLog.time(Instant.ofEpochMilli(n.path("at").asLong()))+" 用户 "+MaintenanceLog.clean(user)+" ";
        if("open".equals(type)&&"home".equals(page)&&Set.of("history","detail").contains(from))
            return prefix+"返回首页。";
        if("click".equals(type)&&history&&Set.of("选择日期","返回","分页","上一页","下一页").contains(action))return null;
        boolean cache="cache".equals(type)&&n.has("refresh")&&!n.path("refresh").asBoolean();
        if("history".equals(page)&&(("render".equals(type)&&"列表已应用".equals(action)&&n.path("viewResult").asBoolean())
                ||cache&&"使用缓存".equals(action))){
            String count=n.has("total")?"，共 "+n.path("total").asLong()+" 条":"";
            int index=n.path("filters").path("page").asInt();
            return prefix+(cache?"查看":"查询")+range(n)+"历史记录"+count+(index>1?"，第 "+index+" 页":"")
                    +(cache?"（使用缓存）":"")+"。";
        }
        if("detail".equals(page)&&("render".equals(type)||cache)&&"详情已应用".equals(action)&&n.path("viewResult").asBoolean()){
            String when=n.has("startedAt")?" "+MaintenanceLog.time(Instant.ofEpochMilli(n.path("startedAt").asLong()))+" 启动的":"";
            return prefix+"查看"+when+"运行详情"+(n.has("rows")?"，已显示 "+n.path("rows").asLong()+" 个数据点":"")
                    +(cache?"（使用缓存）":"")+"。";
        }
        // 只有新版页面明确接管成功结果时才隐藏分页响应。错误、超时和重试仍逐项保留。
        if("request".equals(type)&&"end".equals(phase)&&n.path("viewResult").asBoolean()
                && ("history".equals(page)&&"历史列表".equals(action)||"detail".equals(page)&&"历史详情".equals(action))
                && n.path("status").asInt()>=200&&n.path("status").asInt()<300&&n.path("business").asInt()==200)return null;
        if(Set.of("ready","cache","open").contains(type))return null;
        if("render".equals(type)||"navigation".equals(type)){
            if(Set.of("列表已应用","详情已应用","页面已显示").contains(action))return null;
            if("响应异常".equals(action)&&"detail".equals(page))return prefix+"查看运行详情失败，返回的数据无法显示。";
            return prefix+("navigation".equals(type)?"页面跳转":"页面显示")+"异常，详情见页面操作明细。";
        }
        if("click".equals(type)&&Set.of("查询","查看详情","导出","下载","刷新","登录","提交参数").contains(action))return null;
        if("request".equals(type)&&"begin".equals(phase))return null;
        if("request".equals(type)&&"ignored".equals(phase))return null;
        String text=detail.replaceFirst("^客户端 ","").replaceFirst("，请求 [A-Za-z0-9._:-]+(?= \\[)","")
                .replaceFirst(" \\[\\d+/\\d+\\]$","");
        if("request".equals(type)&&"end".equals(phase)){
            int status=n.path("status").asInt();
            String result=status<200||status>=300?"请求失败":!n.has("business")?"业务结果待确认":
                    n.path("business").asLong()==200?"成功":"业务失败";
            text=text.replace("请求返回",result);
        }
        return text;
    }

    private static boolean number(JsonNode n,String key,long max) {
        var v=n.path(key);
        return v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>=0 && v.longValue()<=max;
    }
}
