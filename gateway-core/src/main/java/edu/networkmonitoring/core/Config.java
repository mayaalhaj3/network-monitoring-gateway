package edu.networkmonitoring.core;

import edu.networkmonitoring.common.Args;

public record Config(String host,int port,int workers,long heartbeatMs,long registrationMs,long commandMs,long writeMs,int writeChunk,boolean quiet) {
    public static Config from(String[] argv){
        Args a=new Args(argv);a.allow("host","port","workers","heartbeat-ms","registration-ms","command-ms","write-ms","write-chunk","quiet");
        Config c=new Config(a.text("host","0.0.0.0"),a.integer("port",6000),a.integer("workers",64),
                a.number("heartbeat-ms",7000),a.number("registration-ms",5000),a.number("command-ms",5000),
                a.number("write-ms",5000),a.integer("write-chunk",Integer.MAX_VALUE),a.flag("quiet"));
        if(c.host.isBlank() || c.port<1 || c.port>65535 || c.workers<1 || c.heartbeatMs<100 || c.registrationMs<100
                || c.commandMs<100 || c.writeMs<100 || c.writeChunk<1)throw new IllegalArgumentException("Invalid gateway configuration");
        return c;
    }
}

