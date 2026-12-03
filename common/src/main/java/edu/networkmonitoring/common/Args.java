package edu.networkmonitoring.common;

import java.util.*;

public final class Args {
    private final Map<String,String> values = new LinkedHashMap<>();
    public Args(String[] args) {
        for (int i=0;i<args.length;i++) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("Expected --option, got: "+args[i]);
            String key=args[i].substring(2);
            String value=i+1<args.length && !args[i+1].startsWith("--") ? args[++i] : "true";
            if(values.putIfAbsent(key,value)!=null) throw new IllegalArgumentException("Repeated option: "+key);
        }
    }
    public String text(String key,String fallback){return values.getOrDefault(key,fallback);}
    public int integer(String key,int fallback){return Integer.parseInt(text(key,""+fallback));}
    public long number(String key,long fallback){return Long.parseLong(text(key,""+fallback));}
    public boolean flag(String key){return Boolean.parseBoolean(text(key,"false"));}
    public void allow(String... keys){
        Set<String> allowed=Set.of(keys);
        for(String k:values.keySet()) if(!allowed.contains(k)) throw new IllegalArgumentException("Unknown option: --"+k);
    }
}

