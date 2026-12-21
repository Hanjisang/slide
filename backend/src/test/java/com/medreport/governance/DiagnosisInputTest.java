package com.medreport.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosisInputTest {
    @Test
    void roundTripKeepsTypesAndWallClock() {
        var cleaner=new DiagnosisCleaning(null,null,null,null,new ObjectMapper());
        var data=new LinkedHashMap<String,Object>();
        data.put("stamp",java.sql.Timestamp.valueOf("2024-02-29 23:59:59.123456"));
        data.put("day",java.sql.Date.valueOf("2024-02-29"));
        data.put("local",LocalDateTime.parse("2024-02-29T23:59:59.001"));
        data.put("key",9007199254740993L);
        data.put("decimal",new java.math.BigDecimal("1.234500"));
        data.put("name","Ω 测试\n\"");
        data.put("empty",null);
        var s=DiagnosisInput.capture(data);
        var restored=DiagnosisInput.restore(cleaner.decode(s.data()),cleaner.decode(s.types()));
        assertEquals(data,restored);
        assertEquals("2024-02-29 23:59:59.123456",DiagnosisInput.time(restored.get("stamp"),null));
        assertEquals("2024-02-29 00:00:00",DiagnosisInput.time(restored.get("day"),null));
        assertEquals("2024-02-29 23:59:59.001",DiagnosisInput.time(restored.get("local"),null));
        assertEquals("2024-02-29 23:59:59.001",DiagnosisInput.time("2024-02-29T23:59:59.001+08:00",null));
        assertEquals("2024-02-29 23:59:59.001",DiagnosisInput.time("29/02/2024 23:59:59.001","dd/MM/yyyy HH:mm:ss.SSS"));
        assertThrows(RuntimeException.class,()->DiagnosisInput.time("2024-02-29T23:59:59.0000001",null));
        assertThrows(RuntimeException.class,()->DiagnosisInput.time(null,null));
    }
}
