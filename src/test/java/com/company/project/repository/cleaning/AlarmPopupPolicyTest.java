package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AlarmPopupPolicyTest {
    @Test void explicitlyTimedPopupsRequireValidDurationRegardlessOfSeverity() {
        var timed=AlarmRuleStore.resolvePopup(draft("NOTICE","RECOVERABLE",true,"5000"),null);
        assertEquals(5000,timed.dismissAfterMs());
        assertTrue(timed.autoDismiss());
        for (String value:List.of("0","-1","0.5","2147483648"))
            assertThrows(PageApiException.class,()->AlarmRuleStore.resolvePopup(draft("NOTICE","RECOVERABLE",true,value),null));
        var seriousTimed=AlarmRuleStore.resolvePopup(draft("SERIOUS","RECOVERABLE",true,"5000"),null);
        assertEquals(timed,seriousTimed);
        assertThrows(PageApiException.class,()->AlarmRuleStore.resolvePopup(draft("SERIOUS","SERIOUS",false,"5000"),null));
    }

    @Test void olderClientsRetainExplicitStrategyWithoutInferringFromSeverity() {
        var timed=AlarmRuleStore.resolvePopup(draft("NOTICE","RECOVERABLE",true,"5000"),null);
        assertEquals(timed,AlarmRuleStore.resolvePopup(draft("NOTICE",null,false,null),timed));
        assertNull(AlarmRuleStore.resolvePopup(draft("NOTICE",null,false,null),null));
        assertEquals(timed,AlarmRuleStore.resolvePopup(draft("SERIOUS",null,false,null),timed));
        assertNull(AlarmRuleStore.resolvePopup(draft("SERIOUS",null,false,null),null));
    }

    private static AlarmRuleStore.Draft draft(String severity,String type,boolean auto,String ms) {
        var rule=type==null?null:new AlarmRuleStore.PopupDraft(type,auto,ms==null?null:new BigDecimal(ms));
        return new AlarmRuleStore.Draft("15","SYSTEM","alert",severity,"","",List.of(),true,rule);
    }
}
