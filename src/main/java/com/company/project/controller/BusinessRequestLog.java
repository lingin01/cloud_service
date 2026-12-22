package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.presentation.web.ForceDisplayQueryService.ManagementPage;
import com.company.project.vo.page.PageResponses.*;
import static com.company.project.infrastructure.logging.MaintenanceLog.*;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.*;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/** 只观察业务接口，绝不复制请求体、响应体、令牌或任意查询参数。 */
@RestControllerAdvice
public class BusinessRequestLog implements HandlerInterceptor, WebMvcConfigurer, ResponseBodyAdvice<Object> {
    private static final String KEY=BusinessRequestLog.class.getName();
    private static final Map<String,String> FILTERS=Map.ofEntries(
        Map.entry("systemCode","系统"),Map.entry("recordCode","记录"),Map.entry("winchCode","动力"),
        Map.entry("deviceId","设备"),Map.entry("sourceKey","来源"),Map.entry("startTime","开始"),
        Map.entry("endTime","截止"),Map.entry("fromAt","开始"),Map.entry("toAt","截止"),
        Map.entry("page","页码"),Map.entry("pageSize","每页"),Map.entry("runResult","结果筛选"),
        Map.entry("resolution","视图"),Map.entry("stateRange","范围"),Map.entry("forceUnit","单位"));
    private record Request(long at,String description,String id){}
    @Override public void addInterceptors(InterceptorRegistry registry){
        registry.addInterceptor(this).addPathPatterns("/api/command-center/**","/api/normal/**",
                "/api/advanced/**","/api/super/**");
    }
    static String action(String path,String method){
        if(path.endsWith("/history/list"))return "查询历史记录";
        if(path.endsWith("/history/detail"))return "读取运行详情";
        if(path.endsWith("/history/point"))return "读取曲线点";
        if(path.endsWith("/force-readings"))return "查询拉力明细";
        if(path.endsWith("/device-force-totals"))return "查询设备合力";
        if(path.endsWith("/exports"))return "POST".equals(method)?"创建导出任务":"查询导出任务";
        if(path.contains("/exports/") && (path.contains("/files/")||path.endsWith("/download")))return "请求下载导出文件";
        if(!"GET".equals(method)&&path.contains("/parameter-settings"))return "提交参数处理";
        if(path.endsWith("/emergency-stop"))return "提交远程急停请求";
        return null;
    }
    @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse resp,Object handler){
        String action=action(req.getRequestURI(),req.getMethod());
        if(action==null || req.getAttribute(KEY)!=null)return true;
        String id=req.getHeader("X-Request-Id");
        if(id==null||!id.matches("[A-Za-z0-9._:-]{1,80}"))id=UUID.randomUUID().toString();
        var user=req.getUserPrincipal();
        var text=new StringBuilder(user==null?"未取得账号":clean(user.getName())).append(" ").append(action);
        if("GET".equals(req.getMethod()))new TreeMap<>(FILTERS).forEach((key,label)->{
            String v=req.getParameter(key);
            if(v!=null&&v.matches("[a-zA-Z0-9_.:+-]{1,72}"))text.append("，").append(label).append(" ").append(v);
        });
        resp.setHeader("X-Request-Id",id);
        req.setAttribute(KEY,new Request(System.nanoTime(),text.toString(),id));
        SYSTEM_DETAIL.info("收到请求，{}，请求 {}",text,id);
        return true;
    }
    @Override public boolean supports(MethodParameter type,Class<? extends HttpMessageConverter<?>> converter){
        return Result.class.isAssignableFrom(type.getParameterType())
                || ResponseEntity.class.isAssignableFrom(type.getParameterType());
    }
    @Override public Object beforeBodyWrite(Object body,MethodParameter type,MediaType media,
            Class<? extends HttpMessageConverter<?>> converter,ServerHttpRequest request,ServerHttpResponse response){
        if(request instanceof ServletServerHttpRequest servlet && servlet.getServletRequest().getAttribute(KEY)!=null
                && body instanceof Result<?> r){
            String result;
            try { result=describe(r); }
            catch(RuntimeException invalid){ result="响应摘要不可用，业务结果待核对"; }
            servlet.getServletRequest().setAttribute(KEY+".result",result);
        }
        return body;
    }
    static String describe(Result<?> r){
        if(r.getCode()!=200)return "业务返回码 "+r.getCode();
        String out="业务接口返回成功";
        if(r.getData() instanceof RunListResponse v)return out+page(v.page(),v.pageSize(),v.entries(),v.total());
        if(r.getData() instanceof ManagementPage v)return out+page(v.page(),v.pageSize(),v.entries(),v.total());
        if(r.getData() instanceof RunDetailResponse v)return out+(v.entry()!=null&&v.entry().runNo()!=null?"，轮号 "+v.entry().runNo():"")
                +(v.loadedPointCount()==null?"":"，已加载 "+v.loadedPointCount()+" 点")+(v.complete()?"，数据完整":"，仍有分批数据");
        if(r.getData() instanceof ExportTaskResponse v){
            String s=out+"，任务 "+v.taskCode()+"，类型 "+v.exportType()+"，状态 "+v.state();
            if(v.filters()!=null){
                var f=v.filters();
                if(f.startTime()!=null)s+="，开始 "+time(f.startTime());
                if(f.endTime()!=null)s+="，截止 "+time(f.endTime());
                if(f.recordCode()!=null)s+="，记录 "+clean(f.recordCode());
                if(f.recordCodes()!=null)s+="，选中 "+f.recordCodes().size()+" 轮";
            }
            return s;
        }
        return out;
    }
    private static String page(int page,int size,List<?> rows,long total){
        return "，第 "+page+" 页，每页 "+size+(rows==null?"":"，本页 "+rows.size()+" 条")+(total<0?"":"，共 "+total+" 条");
    }
    @Override public void afterCompletion(HttpServletRequest req,HttpServletResponse resp,Object handler,Exception ex){
        if(!(req.getAttribute(KEY) instanceof Request r))return;
        String result=ex==null?Objects.toString(req.getAttribute(KEY+".result"),"响应结束，未取得业务码"):"处理异常 "+ex.getClass().getSimpleName();
        SYSTEM_DETAIL.info("{}，HTTP {}，{}，后台耗时 {} 毫秒，请求 {}",r.description(),resp.getStatus(),result,(System.nanoTime()-r.at())/1000000,r.id());
    }
}
