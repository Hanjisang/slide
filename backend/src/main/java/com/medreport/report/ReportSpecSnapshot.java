package com.medreport.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.common.BizException;

import java.util.List;
import java.util.Map;

record ReportSpecSnapshot(Map<String,Object> spec, List<Map<String,Object>> fields, List<Map<String,Object>> rules) {
    private static final ObjectMapper JSON = new ObjectMapper();

    String encode() {
        try { return JSON.writeValueAsString(this); }
        catch (JsonProcessingException ex) { throw new BizException("无法保存上报规范快照"); }
    }

    static ReportSpecSnapshot decode(Object raw) {
        if (!(raw instanceof String text) || text.isBlank()) throw new BizException("历史任务缺少规范快照，请创建新任务");
        try { return JSON.readValue(text, ReportSpecSnapshot.class); }
        catch (JsonProcessingException ex) { throw new BizException("无法读取上报规范快照"); }
    }
}
