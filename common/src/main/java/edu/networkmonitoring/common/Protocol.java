package edu.networkmonitoring.common;

import com.google.gson.*;
import java.math.BigDecimal;
import java.util.Set;

public final class Protocol {
    public static final Gson JSON=new GsonBuilder().setStrictness(Strictness.STRICT).create();
    public static final double CPU_LIMIT=85, MEMORY_LIMIT=90;
    public record Metrics(double cpuUsage,double memoryUsage,long bytesReceived,long bytesSent){}
    public record Alert(String code,String severity,String message,long timestamp){}
    private Protocol(){}

    public static JsonObject parse(String text){
        try {
            JsonElement e=JSON.fromJson(text,JsonElement.class);
            if(e==null || !e.isJsonObject()) throw new IllegalArgumentException("Message must be a JSON object");
            return e.getAsJsonObject();
        } catch(JsonParseException e){throw new IllegalArgumentException("Invalid JSON",e);}
    }
    public static JsonObject message(String type,String id){
        JsonObject j=new JsonObject(); j.addProperty("type",type);
        if(id!=null) j.addProperty("deviceId",id);
        return j;
    }
    public static String text(JsonObject j,String key){
        JsonElement e=j.get(key);
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || e.getAsString().isBlank())
            throw new IllegalArgumentException(key+" must be a non-blank string");
        return e.getAsString();
    }
    public static String bounded(JsonObject j,String key,int max){
        String s=text(j,key);
        if(s.length()>max || s.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(key+" is too long or contains control characters");
        return s;
    }
    public static String deviceId(JsonObject j){
        String id=text(j,"deviceId");
        if(!id.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("deviceId must contain 1-64 letters, digits, '_' or '-'");
        return id;
    }
    private static BigDecimal number(JsonObject j,String key){
        JsonElement e=j.get(key);
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException(key+" must be a JSON number");
        try{return new BigDecimal(e.getAsString());}
        catch(NumberFormatException ex){throw new IllegalArgumentException(key+" must be finite",ex);}
    }
    public static long nonNegative(JsonObject j,String key){
        try {
            long n=number(j,key).longValueExact();
            if(n<0) throw new IllegalArgumentException(key+" must be non-negative");
            return n;
        }catch(ArithmeticException e){throw new IllegalArgumentException(key+" must be an integer within the long range",e);}
    }
    private static double percentage(JsonObject j,String key){
        BigDecimal n=number(j,key);
        if(n.signum()<0 || n.compareTo(BigDecimal.valueOf(100))>0)
            throw new IllegalArgumentException(key+" must be between 0 and 100");
        return n.doubleValue();
    }
    public static Metrics metrics(JsonObject j){
        return new Metrics(percentage(j,"cpuUsage"),percentage(j,"memoryUsage"),nonNegative(j,"bytesReceived"),nonNegative(j,"bytesSent"));
    }
    public static JsonObject metric(String id,Metrics m){
        JsonObject j=message("METRIC",id);
        j.addProperty("cpuUsage",m.cpuUsage()); j.addProperty("memoryUsage",m.memoryUsage());
        j.addProperty("bytesReceived",m.bytesReceived()); j.addProperty("bytesSent",m.bytesSent());
        return j;
    }
    public static Alert alert(JsonObject j){
        String code=bounded(j,"alertCode",64), severity=bounded(j,"severity",16);
        if(!Set.of("HIGH_CPU","HIGH_MEMORY","CONNECTIVITY_ISSUE").contains(code)) throw new IllegalArgumentException("Unknown alertCode");
        if(!Set.of("INFO","WARNING","CRITICAL").contains(severity)) throw new IllegalArgumentException("Unknown severity");
        return new Alert(code,severity,bounded(j,"message",300),nonNegative(j,"timestamp"));
    }
    public static JsonObject alert(String id,String code,String description){
        JsonObject j=message("ALERT",id); j.addProperty("alertCode",code);
        j.addProperty("severity","WARNING"); j.addProperty("message",description); j.addProperty("timestamp",System.currentTimeMillis());
        return j;
    }
    public static JsonObject error(String code,String description){
        JsonObject j=message("ERROR",null); j.addProperty("code",code); j.addProperty("message",description); return j;
    }
    public static JsonObject registration(String id,String name){
        JsonObject j=message("REGISTER",id); j.addProperty("deviceName",name); return j;
    }
    public static JsonObject object(JsonObject j,String key){
        JsonElement e=j.get(key);
        if(e==null || !e.isJsonObject()) throw new IllegalArgumentException(key+" must be an object");
        return e.getAsJsonObject();
    }
}

