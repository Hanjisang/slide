package com.medreport.governance;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.common.BizException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.*;
import java.time.temporal.ChronoField;
import java.util.*;

final class DiagnosisInput {
    private static final ObjectMapper RAW = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.ALWAYS);
    private static final DateTimeFormatter SQL_TIME = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND,0,6,true).toFormatter(Locale.ROOT);

    // Keep the JSON shape usable by the trace UI. Type tags are stored separately from source fields.
    record Snapshot(String data,String types) {}

    static Snapshot capture(Map<String,Object> raw) {
        var data=new LinkedHashMap<String,Object>();
        var types=new LinkedHashMap<String,String>();
        raw.forEach((key,value)->{
            String type=switch(value) {
                case Timestamp ignored -> "timestamp";
                case java.sql.Date ignored -> "date";
                case LocalDateTime ignored -> "localDateTime";
                case LocalDate ignored -> "localDate";
                case BigDecimal ignored -> "decimal";
                case Long ignored -> "long";
                case java.math.BigInteger ignored -> "bigInteger";
                case null, default -> "";
            };
            if(!type.isEmpty()) types.put(key,type);
            data.put(key,type.isEmpty()?value:value.toString());
        });
        try { return new Snapshot(RAW.writeValueAsString(data),RAW.writeValueAsString(types)); }
        catch(Exception ex) { throw new BizException("无法保存诊断原始输入"); }
    }

    static Map<String,Object> restore(Map<String,Object> data,Map<String,Object> types) {
        types.forEach((key,type)->{
            String value=Objects.toString(data.get(key),"");
            data.put(key,switch(type.toString()) {
                case "timestamp" -> Timestamp.valueOf(value);
                case "date" -> java.sql.Date.valueOf(value);
                case "localDateTime" -> LocalDateTime.parse(value);
                case "localDate" -> LocalDate.parse(value);
                case "decimal" -> new BigDecimal(value);
                case "long" -> Long.valueOf(value);
                case "bigInteger" -> new java.math.BigInteger(value);
                default -> throw new BizException("未知的诊断输入类型");
            });
        });
        return data;
    }

    static String time(Object value,String pattern) {
        if(value==null) throw new BizException("诊断时间不能为空");
        LocalDateTime time=switch(value) {
            case Timestamp stamp -> stamp.toLocalDateTime();
            case java.sql.Date date -> date.toLocalDate().atStartOfDay();
            case LocalDateTime dateTime -> dateTime;
            case LocalDate date -> date.atStartOfDay();
            default -> parse(Objects.toString(value,""),pattern);
        };
        if(time.getNano()%1000!=0) throw new BizException("诊断时间超出微秒精度，请核对来源");
        return SQL_TIME.format(time);
    }

    private static LocalDateTime parse(String value,String pattern) {
        if(pattern!=null) {
            var fmt=DateTimeFormatter.ofPattern(pattern.replace("yyyy","uuuu")).withResolverStyle(ResolverStyle.STRICT);
            var parsed=fmt.parseBest(value,LocalDateTime::from,LocalDate::from);
            return parsed instanceof LocalDate date ? date.atStartOfDay() : (LocalDateTime)parsed;
        }
        if(value.length()==10) return LocalDate.parse(value).atStartOfDay();
        var parsed=DateTimeFormatter.ISO_DATE_TIME.parse(value.replace(' ','T'));
        if(parsed.isSupported(ChronoField.OFFSET_SECONDS)) {
            // Earlier snapshots used Jackson's Asia/Shanghai offset for SQL timestamps.
            return OffsetDateTime.from(parsed).atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
        }
        return LocalDateTime.from(parsed);
    }
}
