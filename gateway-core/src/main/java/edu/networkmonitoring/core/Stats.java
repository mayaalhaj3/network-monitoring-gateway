package edu.networkmonitoring.core;

import com.google.gson.JsonObject;

public final class Stats {
    private long accepted,active,closed,disconnected,received,sent,errors;
    public synchronized void accept(){accepted++;active++;}
    public synchronized void close(boolean registered){active--;closed++;if(registered)disconnected++;}
    public synchronized void receive(){received++;}
    public synchronized void send(){sent++;}
    public synchronized void error(){errors++;}
    public synchronized JsonObject snapshot(){
        JsonObject j=new JsonObject();j.addProperty("totalAccepted",accepted);j.addProperty("activeConnections",active);
        j.addProperty("closedConnections",closed);j.addProperty("disconnectedDevices",disconnected);
        j.addProperty("messagesReceived",received);j.addProperty("messagesSent",sent);j.addProperty("protocolErrors",errors);
        return j;
    }
}

