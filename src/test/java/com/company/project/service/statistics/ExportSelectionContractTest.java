package com.company.project.service.statistics;

import com.company.project.dto.page.PageRequests.ExportCreateRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ExportSelectionContractTest {
    private ExportCreateRequest request(String type, String extra) throws Exception {
        return new ObjectMapper().readValue("""
                {"systemCode":"ZQJ-01","requestId":"export-1","unit":"t","exportType":"%s",
                 "filters":{"recordCode":"key"%s}}
                """.formatted(type,extra), ExportCreateRequest.class);
    }

    @Test void mergedRequiresDateRangeAndAllFourDevicesInTonnes() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        String json = """
                {"systemCode":"ZQJ-01","requestId":"merge-1","unit":"t","exportType":"RUN_MERGED",
                "filters":{"startTime":"2026-11-30T00:00:00+08:00","endTime":"2026-12-02T00:00:00+08:00"%s}}
                """;
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(mapper.readValue(json.formatted(""), ExportCreateRequest.class)).isEmpty());
            assertFalse(validator.validate(request("RUN_MERGED","")).isEmpty());
            for (String extra : List.of(",\"winchSlots\":[1]",",\"winchCode\":\"W1\"",
                    ",\"recordCode\":\"key\"",",\"metric\":\"TENSION\"",",\"direction\":\"STOP\"")) {
                assertFalse(validator.validate(mapper.readValue(json.formatted(extra),ExportCreateRequest.class)).isEmpty());
            }
            assertFalse(validator.validate(mapper.readValue(json.formatted("").replace("\"t\"","\"kg\""),
                    ExportCreateRequest.class)).isEmpty());
        }
    }

    @Test void acceptsOldRequestsAndNonEmptyDistinctSlotSelectionsOnlyForSingleRunBooks() throws Exception {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validation = factory.getValidator();
            for (String type : List.of("RUN_SIMPLE","RUN_FULL")) {
                assertTrue(validation.validate(request(type,"")).isEmpty());
                assertTrue(validation.validate(request(type,",\"winchSlots\":[1,3]")).isEmpty());
                for (String invalid : List.of("[]","[0]","[5]","[1,1]","[null]"))
                    assertFalse(validation.validate(request(type,",\"winchSlots\":"+invalid)).isEmpty(),invalid);
            }
            assertFalse(validation.validate(request("RUN_DETAIL",",\"winchSlots\":[1]")).isEmpty());
        }
    }
}
