package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 高低位与顶部停留拟定配置。待现场用途、单位及点位确认后才能发布为有效运行参数。 */
@Repository
public class TravelDraftStore {
    private static final String KEY = "travelDraft";
    private static final String REQUEST = "travelDraftRequest";
    private final SchemaJdbc db;

    public TravelDraftStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.db = new SchemaJdbc(jdbc,mapper);
    }

    public Draft current(String source) {
        long site = db.site(source);
        return read(configs(site, null).stream().findFirst().orElseGet(Map::of));
    }

    @Transactional
    public Draft save(String source, String username, String requestId, long expected,
                      BigDecimal min, BigDecimal max, Integer dwellSeconds) {
        long site = db.site(source);
        db.lockSite(site);
        long operator = db.id("SELECT id FROM user_account WHERE username=:name AND deleted=0 AND enabled=1",
                args("name",username));
        var replay = configs(site,requestId);
        if (!replay.isEmpty()) {
            var original = replay.get(0);
            var request = (Map<?, ?>) original.get(REQUEST);
            var stored = read(original);
            if (!Long.toString(operator).equals(String.valueOf(request.get("operator")))
                    || !Long.toString(expected).equals(String.valueOf(request.get("baseVersion")))
                    || !same(min,stored.heightMinM()) || !same(max,stored.heightMaxM())
                    || !java.util.Objects.equals(dwellSeconds,stored.topDwellSeconds()))
                throw new PageApiException(409,"REQUEST_ID_REUSED","请求编号已被其他修改使用");
            return stored;
        }
        if (db.id("SELECT COUNT(*) FROM system_config_version WHERE system_id=:s AND status='PUBLISHED'",
                args("s",site)) == 0)
            throw new PageApiException(503,"CONFIGURATION_NOT_READY","系统配置尚未发布");
        var config = configs(site,null).stream().findFirst().orElseGet(java.util.LinkedHashMap::new);
        Draft prior = read(config);
        if (prior.version() != expected)
            throw new PageApiException(409,"VERSION_CONFLICT","拟定参数已有更新，请重新加载");
        Draft next = new Draft(Math.addExact(expected,1),min,max,dwellSeconds);
        config.put(KEY,next);
        config.put(REQUEST,Map.of("id",requestId,"operator",operator,"baseVersion",expected));
        long version = db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",
                args("s",site));
        var at = time(Instant.now());
        db.jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,change_note)
                VALUES(:s,:v,'DRAFT',:cfg,:operator,:at,'平台保存拟定行程参数，待确认')
                """, args("s",site,"v",version,"cfg",db.json(config),"operator",operator,"at",at));
        return next;
    }

    private List<Map<String,Object>> configs(long site, String request) {
        String filter = request == null ? "" :
                " AND JSON_UNQUOTE(JSON_EXTRACT(config_json,'$.travelDraftRequest.id'))=:request";
        return db.jdbc.query("SELECT config_json FROM system_config_version WHERE system_id=:s AND status='DRAFT' "
                + " AND JSON_CONTAINS_PATH(config_json,'one','$.travelDraft')" + filter + " ORDER BY version_no DESC LIMIT 1",args("s",site,"request",request),
                (r,n) -> db.map(r.getString(1)));
    }

    private Draft read(Map<String,Object> config) {
        return config.get(KEY) == null ? new Draft(0,null,null,null) : db.mapper.convertValue(config.get(KEY),Draft.class);
    }

    private static boolean same(BigDecimal first, BigDecimal second) {
        return first == null ? second == null : second != null && first.compareTo(second) == 0;
    }

    public record Draft(long version,BigDecimal heightMinM,BigDecimal heightMaxM,Integer topDwellSeconds) { }
}
