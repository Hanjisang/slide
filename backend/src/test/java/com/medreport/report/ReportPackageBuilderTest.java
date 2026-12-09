package com.medreport.report;

import com.medreport.common.BizException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReportPackageBuilderTest {
    private final ReportPackageBuilder builder = new ReportPackageBuilder(null);

    @Test
    void mapsConfiguredFieldsInOrderWithoutExportingUnlistedData() {
        var record = Map.<String,Object>of("id", 12, "age", 34, "sex", "M", "private_value", "hidden");
        var fields = List.of(
                Map.<String,Object>of("dataset_code","PATIENT","field_code","gender","source_expression","sex","required",1),
                Map.<String,Object>of("dataset_code","PATIENT","field_code","age","data_type","INTEGER"));
        var projected = builder.project(List.of(record), fields, "PATIENT").getFirst();
        assertIterableEquals(List.of("gender","age"), projected.keySet());
        assertEquals("34", projected.get("age").toString());
        assertFalse(projected.containsKey("private_value"));
    }

    @Test
    void rejectsUnknownFieldExpressionAndInvalidPeriod() {
        var unsafe = Map.<String,Object>of("dataset_code","PATIENT","field_code","value","source_expression","age+1");
        assertThrows(BizException.class, () -> builder.project(List.of(Map.of("age", 34)), List.of(unsafe), "PATIENT"));
        assertThrows(BizException.class, () -> builder.buildPeriod("PATIENT", null, null));
    }
}
