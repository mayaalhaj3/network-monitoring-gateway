package edu.networkmonitoring.core;

import com.google.gson.*;
import edu.networkmonitoring.common.*;
import java.io.*;
import java.lang.management.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.ReentrantLock;

public final class Engine implements AutoCloseable {
    public static final class Context {
        public final long id;
        public final Peer peer;
        public final long acceptedNanos=System.nanoTime();
        public volatile boolean closing,closed,registered,ready;
        final ReentrantLock lock=new ReentrantLock();
        String deviceId,name,state="NEW",reason="";
        long heartbeatNanos=System.nanoTime(),lastSeen=System.currentTimeMillis();
        Protocol.Metrics metrics;
        Protocol.Alert alert;
        Context(long id,Peer peer){this.id=id;this.peer=peer;}
        public boolean readable(){return !closing && !closed;}
    }public record View(
        long connectionId,
        String deviceId,
        String deviceName,
        String state,
        String reason,
        long lastSeen,
        Protocol.Metrics metrics,
        Protocol.Alert alert
) {
}
    private record Pending(String id,Context context,String command,long started){}
    private final Config config;
    private final String model;
    private final Stats stats=new Stats();
    private final AtomicLong ids=new AtomicLong();
    private final ConcurrentHashMap<Long,Context> connections=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,Context> active=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,View> known=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,Pending> pending=new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final long started=System.nanoTime();
    private volatile boolean metricLogs;
    private final boolean guiEnabled = Boolean.getBoolean("gateway.gui");

private final ArrayDeque<UiEvent> uiEvents = new ArrayDeque<>();

private long uiEventNumber;
private volatile boolean managementStopped;

public record UiEvent(
        long number,
        long timestamp,
        String type,
        String payload
) {
}

public boolean managementStopped() {
    return managementStopped;
}

public List<View> deviceViews() {
    return known.values()
            .stream()
            .sorted(Comparator.comparing(View::deviceId))
            .toList();
}

public List<UiEvent> uiEventsAfter(long number) {
    synchronized (uiEvents) {
        return uiEvents.stream()
                .filter(event -> event.number() > number)
                .toList();
    }
}
    public Engine(Config config,String model){this.config=config;this.model=model;}
    public Config config(){return config;}
    public Collection<Context> connections(){return List.copyOf(connections.values());}
    public Context open(Peer peer){
        Context c=new Context(ids.incrementAndGet(),peer);peer.attach(c);
        stats.accept();connections.put(c.id,c);return c;
    }
    public void sent(){stats.send();}
    public void startManagement(Runnable stop){
        timer.scheduleWithFixedDelay(()->{
            try{tick();}catch(RuntimeException e){System.err.println("MONITOR_ERROR "+e);}
        },100,100,TimeUnit.MILLISECONDS);
        Thread console=new Thread(()->{
            BufferedReader in=new BufferedReader(new InputStreamReader(System.in));
            try {
                for(String line;(line=in.readLine())!=null;){
                    String[] p=line.trim().split("\\s+");
                    if(p[0].isBlank())continue;
                    try{
                        switch(p[0].toLowerCase(Locale.ROOT)){
                            case "stats" -> event("STATS",snapshot());
                            case "devices" -> known.values().stream().sorted(Comparator.comparing(View::deviceId))
                                    .forEach(v->event("DEVICE",Protocol.JSON.toJsonTree(v)));
                            case "status","restart" -> {
                                if(p.length!=2)throw new IllegalArgumentException("Use status/restart DEVICE_ID");
                                command(p[1],p[0].equalsIgnoreCase("status")?"GET_STATUS":"RESTART_SIMULATION");
                            }
                            case "metrics" -> {
                                if(p.length!=2 || !Set.of("on","off").contains(p[1]))throw new IllegalArgumentException("Use metrics on|off");
                                metricLogs=p[1].equals("on");
                            }
                            case "pending" -> System.out.println("PENDING "+pending.size());
                            case "exit" -> {stop.run();return;}
                            case "help" -> help();
                            default -> throw new IllegalArgumentException("Unknown console command; use help");
                        }
                    }catch(Exception e){System.out.println("CONSOLE_ERROR "+e.getMessage());}
                }
            }catch(IOException e){System.err.println("CONSOLE_ERROR "+e.getMessage());}
        },"gateway-console");console.setDaemon(true);console.start();
        event("READY",Protocol.JSON.toJsonTree(Map.of("model",model,"port",config.port(),"workers",config.workers())));
        if(!config.quiet())
        {help();}
        if (guiEnabled) {
    GatewayDashboard.open(this, stop);
}
    }
    private static void help(){System.out.println("COMMANDS: stats | devices | status ID | restart ID | metrics on/off | pending | exit");}
    public void onFrame(Context c,byte[] payload){
        if(!c.readable())return;
        stats.receive();
        final JsonObject j;
        try{j=Protocol.parse(Frames.decode(payload));}
        catch(Frames.BadFrame e){badFrame(c,e.getMessage());return;}
        catch(IllegalArgumentException e){reject(c,"INVALID_MESSAGE",e.getMessage(),!c.registered);return;}
        JsonObject reply=null;boolean registeredNow=false,disconnect=false;
        try {
            c.lock.lock();
            try {
                if(!c.readable())return;
                String type=Protocol.bounded(j,"type",32);
                if(!c.registered){
                    if(!type.equals("REGISTER"))throw new IllegalArgumentException("First message must be REGISTER");
                    String id=Protocol.deviceId(j),name=Protocol.bounded(j,"deviceName",100);
                    if(active.putIfAbsent(id,c)!=null)throw new IllegalArgumentException("Device ID already registered");
                    c.deviceId=id;c.name=name;c.registered=true;c.state="REGISTERING";
                    known.put(id,view(c));
                    reply=Protocol.message("REGISTER_ACK",id);registeredNow=true;
                }else{
                    if(!c.deviceId.equals(Protocol.deviceId(j)))throw new IllegalArgumentException("Device ID does not match connection");
                    switch(type){
                        case "HEARTBEAT" -> {
                            Protocol.nonNegative(j,"timestamp");
                            boolean recovered=c.state.equals("OFFLINE");
                            c.heartbeatNanos=System.nanoTime();c.lastSeen=System.currentTimeMillis();c.state="ONLINE";c.reason="";
                            publish(c);if(recovered)notice("ONLINE",c,"HEARTBEAT_RESUMED");
                        }
                        case "METRIC" -> {
                            c.metrics=Protocol.metrics(j);c.lastSeen=System.currentTimeMillis();publish(c);
                            if(metricLogs)event("METRIC",j);
                        }
                        case "ALERT" -> {
                            c.alert=Protocol.alert(j);c.lastSeen=System.currentTimeMillis();publish(c);
                            if(!config.quiet())event("ALERT",Protocol.JSON.toJsonTree(Map.of("deviceId",c.deviceId,"alert",c.alert)));
                        }
                        case "ACK" -> complete(c,j);
                        case "DISCONNECT" -> {c.closing=true;disconnect=true;}
                        default -> throw new IllegalArgumentException("Unsupported message type");
                    }
                }
            }finally{c.lock.unlock();}
            if(reply!=null && send(c,reply) && registeredNow){
                c.lock.lock();
                try {
                    if(c.readable()){c.ready=true;c.state="ONLINE";c.heartbeatNanos=System.nanoTime();publish(c);notice("REGISTERED",c,"");}
                }finally{c.lock.unlock();}
            }
            if(disconnect)c.peer.close("EXPLICIT_DISCONNECT");
        }catch(IllegalArgumentException e){reject(c,"INVALID_MESSAGE",e.getMessage(),!c.registered);}
    }
    private boolean send(Context c,JsonObject j){
        try{c.peer.send(j.toString());return true;}
        catch(IOException e){c.peer.close("WRITE_ERROR");return false;}
    }
    private void reject(Context c,String code,String description,boolean close){
        stats.error();
        if(!config.quiet())notice("REJECTED",c,description);
        if(send(c,Protocol.error(code,description)) && close){c.closing=true;c.peer.closeAfterFlush("INVALID_REGISTER");}
    }
    public void badFrame(Context c,String description){
        if(c.closed)return;
        stats.error();if(!config.quiet())notice("INVALID_FRAME",c,description);
        c.closing=true;c.peer.close("INVALID_FRAME");
    }
    public void disconnected(Context c,String reason){
        c.lock.lock();
        try {
            if(c.closed)return;
            c.closed=true;c.closing=true;c.ready=false;connections.remove(c.id,c);
            if(c.registered){
                active.remove(c.deviceId,c);c.state="DISCONNECTED";c.reason=reason;c.lastSeen=System.currentTimeMillis();publish(c);
            }
            stats.close(c.registered);
            for(Pending p:pending.values())if(p.context==c && pending.remove(p.id,p))event("COMMAND_CANCELLED",pendingJson(p,"DEVICE_DISCONNECTED"));
            notice("CLOSED",c,reason);
        }finally{c.lock.unlock();}
    }
    private View view(Context c){return new View(c.id,c.deviceId,c.name,c.state,c.reason,c.lastSeen,c.metrics,c.alert);}
    private void publish(Context c){
        View next=view(c);
        known.computeIfPresent(c.deviceId,(id,old)->old.connectionId==c.id?next:old);
    }
    public void command(String id,String command){
        if(!Set.of("GET_STATUS","RESTART_SIMULATION").contains(command))throw new IllegalArgumentException("Unknown command");
        Context c=active.get(id);
        if(c==null)throw new IllegalArgumentException("No registered device: "+id);
        Pending p;
        c.lock.lock();
        try {
            if(!c.readable() || !c.ready || !c.state.equals("ONLINE"))throw new IllegalArgumentException("Device is not ready and ONLINE");
            if(pending.size()>=10000)throw new IllegalArgumentException("Too many pending commands");
            p=new Pending(UUID.randomUUID().toString(),c,command,System.nanoTime());pending.put(p.id,p);
        }finally{c.lock.unlock();}
        JsonObject j=Protocol.message("COMMAND",id);j.addProperty("commandId",p.id);j.addProperty("command",command);
        event("COMMAND",pendingJson(p,"PENDING"));
        if(!send(c,j))pending.remove(p.id,p);
    }
    private void complete(Context c,JsonObject j){
        String id=Protocol.bounded(j,"commandId",64);
        Pending p=pending.get(id);
        if(p==null)throw new IllegalArgumentException("Unknown or expired commandId");
        if(p.context!=c)throw new IllegalArgumentException("ACK belongs to a different connection");
        long elapsed=System.nanoTime()-p.started;
        if(elapsed>=TimeUnit.MILLISECONDS.toNanos(config.commandMs())){
            if(pending.remove(id,p))event("COMMAND_TIMEOUT",pendingJson(p,"TIMEOUT"));
            throw new IllegalArgumentException("ACK arrived after deadline");
        }
        String status=Protocol.bounded(j,"status",16);
        JsonObject result=null;
        if(status.equals("SUCCESS")){
            if(j.has("result")){
                JsonObject raw=Protocol.object(j,"result");
                result=Protocol.metric(c.deviceId,Protocol.metrics(raw));result.remove("type");result.remove("deviceId");
                if(raw.has("profile"))result.addProperty("profile",Protocol.bounded(raw,"profile",16));
                if(raw.has("uptimeMs"))result.addProperty("uptimeMs",Protocol.nonNegative(raw,"uptimeMs"));
                if(raw.has("heartbeatsEnabled")){
                    JsonElement h=raw.get("heartbeatsEnabled");
                    if(!h.isJsonPrimitive() || !h.getAsJsonPrimitive().isBoolean())throw new IllegalArgumentException("heartbeatsEnabled must be boolean");
                    result.add("heartbeatsEnabled",h);
                }
            }
        }else if(status.equals("ERROR")){
            if(j.has("message"))Protocol.bounded(j,"message",300);
        }else throw new IllegalArgumentException("ACK status must be SUCCESS or ERROR");
        if(j.has("message"))Protocol.bounded(j,"message",300);
        if(!pending.remove(id,p))throw new IllegalArgumentException("Command is no longer pending");
        c.lastSeen=System.currentTimeMillis();publish(c);
        JsonObject event=pendingJson(p,status);event.addProperty("elapsedMs",elapsed/1_000_000.0);
        if(result!=null)event.add("result",result);
        if(j.has("message"))event.addProperty("message",Protocol.bounded(j,"message",300));
        event("ACK",event);
    }
    private JsonObject pendingJson(Pending p,String status){
        JsonObject j=Protocol.message("COMMAND_RESULT",p.context.deviceId);
        j.addProperty("commandId",p.id);j.addProperty("command",p.command);j.addProperty("status",status);return j;
    }
    private void tick(){
        long now=System.nanoTime();
        for(Context c:connections.values()){
            boolean expire=false;
            c.lock.lock();
            try {
                if(c.closed)continue;
                if(!c.registered && !c.closing && now-c.acceptedNanos>=TimeUnit.MILLISECONDS.toNanos(config.registrationMs())){
                    c.closing=true;expire=true;
                }else if(c.ready && !c.closing && c.state.equals("ONLINE")
                        && now-c.heartbeatNanos>=TimeUnit.MILLISECONDS.toNanos(config.heartbeatMs())){
                    c.state="OFFLINE";c.reason="HEARTBEAT_TIMEOUT";publish(c);notice("OFFLINE",c,c.reason);
                }
            }finally{c.lock.unlock();}
            if(expire)c.peer.close("REGISTRATION_TIMEOUT");
            c.peer.checkTimeout(now);
        }
        for(Pending p:pending.values())if(now-p.started>=TimeUnit.MILLISECONDS.toNanos(config.commandMs()) && pending.remove(p.id,p))
            event("COMMAND_TIMEOUT",pendingJson(p,"TIMEOUT"));
    }
    public JsonObject snapshot(){
        JsonObject j=stats.snapshot();int registered=0,online=0,offline=0;
        for(Context c:connections.values()){
            c.lock.lock();try{
                if(!c.closed && c.registered){registered++;if(c.state.equals("ONLINE"))online++;if(c.state.equals("OFFLINE"))offline++;}
            }finally{c.lock.unlock();}
        }
        j.addProperty("model",model);j.addProperty("registeredDevices",registered);j.addProperty("onlineDevices",online);
        j.addProperty("offlineDevices",offline);j.addProperty("knownDevices",known.size());j.addProperty("pendingCommands",pending.size());
        j.addProperty("uptimeMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        Runtime r=Runtime.getRuntime();j.addProperty("heapUsedBytes",r.totalMemory()-r.freeMemory());
        j.addProperty("platformThreads",ManagementFactory.getThreadMXBean().getThreadCount());
        java.lang.management.OperatingSystemMXBean os=ManagementFactory.getOperatingSystemMXBean();
        j.addProperty("processCpuNanos",os instanceof com.sun.management.OperatingSystemMXBean sun?sun.getProcessCpuTime():-1);
        return j;
    }
    private void notice(String event,Context c,String reason){
        if(config.quiet())return;
        JsonObject j=new JsonObject();j.addProperty("connectionId",c.id);j.addProperty("deviceId",c.deviceId);
        j.addProperty("remote",c.peer.remote());j.addProperty("reason",reason);event(event,j);
    }
   public void event(String name, JsonElement json) {
    String payload = json.toString();

    System.out.println(name + " " + payload);

    if (!guiEnabled) {
        return;
    }

    // These are available elsewhere in the dashboard.
    // Avoid flooding the activity stream with repeated snapshots.
    if (name.equals("STATS")
            || name.equals("DEVICE")
            || name.equals("METRIC")) {
        return;
    }

    String preview = payload.length() > 1600
            ? payload.substring(0, 1600) + " ..."
            : payload;

    synchronized (uiEvents) {
        uiEvents.addLast(new UiEvent(
                ++uiEventNumber,
                System.currentTimeMillis(),
                name,
                preview
        ));

        while (uiEvents.size() > 250) {
            uiEvents.removeFirst();
        }
    }
}

@Override
public void close() {
    timer.shutdownNow();

    try {
        event("FINAL_STATS", snapshot());
    } finally {
        managementStopped = true;
    }
}
}

