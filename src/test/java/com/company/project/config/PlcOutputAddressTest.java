package com.company.project.config;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlcOutputAddressTest {
    @Test void outputCoilsUseOctalOffsetsWithinTheLast1024Addresses() {
        var p=new PlcAccessProperties.Point();
        p.setDataType(PlcAccessProperties.DataType.BOOLEAN);
        p.setFunctionCode(1);
        for(int offset:new int[]{0,5,8,1023}) {
            p.setSymbol("Y"+Integer.toOctalString(offset));
            p.setAddress(64512+offset);
            PlcAccessProperties.validatePoint(p,false);
        }
        for(String symbol:new String[]{"Y1778","Y2000","Y10"}) {
            p.setSymbol(symbol);
            assertThrows(IllegalArgumentException.class,()->PlcAccessProperties.validatePoint(p,false));
        }
        p.setAddress(64520);
        p.setFunctionCode(2);
        assertThrows(IllegalArgumentException.class,()->PlcAccessProperties.validatePoint(p,false));
    }
}
