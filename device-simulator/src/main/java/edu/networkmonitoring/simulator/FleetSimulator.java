package edu.networkmonitoring.simulator;

import com.google.gson.JsonObject;
import edu.networkmonitoring.common.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.ReentrantLock;

public final class FleetSimulator {
    private final String host,prefix;
    private final int port;
    private final long heartbeatMs,metricMs,reconnectMs,durationSeconds;
    private final boolean quiet;
    private final AtomicBoolean running=new AtomicBoolean(true);
    private final ExecutorService io=Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String,Device> devices=new LinkedHashMap<>();
    private record Link(Socket socket,Frames.Writer writer){}
    public static void main(String[] args)throws Exception{new FleetSimulator(new Args(args)).run();}
    private FleetSimulator(Args a){
        a.allow("devices","host","port","heartbeat-ms","metric-ms","reconnect-ms","prefix","duration","quiet");
        int count=a.integer("devices",20);
        host=a.text("host","localhost");port=a.integer("port",6000);prefix=a.text("prefix","NODE-");
        heartbeatMs=a.number("heartbeat-ms",2000);metricMs=a.number("metric-ms",5000);reconnectMs=a.number("reconnect-ms",2000);
        durationSeconds=a.number("duration",0);quiet=a.flag("quiet");
        if(count<1 || port<1 || port>65535 || host.isBlank() || heartbeatMs<1 || metricMs<1 || reconnectMs<1 || durationSeconds<0)
            throw new IllegalArgumentException("Invalid simulator configuration");
        for(int i=1;i<=count;i++){
            String id=prefix+String.format(Locale.ROOT,"%03d",i);
            if(!id.matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("Invalid generated device ID");
            devices.put(id,new Device(id,"Device "+i));
        }
    }
    private void run()throws Exception{
        Thread hook=new Thread(this::stop,"fleet-shutdown");Runtime.getRuntime().addShutdownHook(hook);
        try{
            for(Device d:devices.values())io.execute(d::connectLoop);
            System.out.println("FLEET_READY devices="+devices.size()+" host="+host+" port="+port);
            if(durationSeconds>0){TimeUnit.SECONDS.sleep(durationSeconds);return;}
            help();
            BufferedReader keyboard=new BufferedReader(new InputStreamReader(System.in));
            for(String line;running.get() && (line=keyboard.readLine())!=null;){
                String[] p=line.trim().split("\\s+");if(p[0].isBlank())continue;
                if(p[0].equalsIgnoreCase("quit"))return;
                if(p[0].equalsIgnoreCase("list")){
                    long connected=0;
                    for(Device d:devices.values()){
                        Link link=d.link;boolean online=link!=null && !link.socket.isClosed();if(online)connected++;
                        System.out.println("DEVICE "+d.id+" connected="+online+" heartbeat="+d.heartbeat.get()+" metrics="+d.last);
                    }
                    System.out.println("FLEET_CONNECTED "+connected+"/"+devices.size());continue;
                }
                if(p[0].equalsIgnoreCase("help")){help();continue;}
                if(p.length!=2 || !devices.containsKey(p[1])){System.out.println("FLEET_ERROR Use COMMAND DEVICE_ID");continue;}
                Device d=devices.get(p[1]);
                switch(p[0].toLowerCase(Locale.ROOT)){
                    case "pause" -> d.heartbeat.set(false);
                    case "resume" -> d.heartbeat.set(true);
                    case "high" -> io.execute(()->d.profile(true));
                    case "normal" -> io.execute(()->d.profile(false));
                    case "drop" -> d.abort();
                    case "ignore" -> d.ignoreNext.set(true);
                    case "bad" -> io.execute(d::badMetric);
                    default -> help();
                }
            }
        }finally{
            stop();try{Runtime.getRuntime().removeShutdownHook(hook);}catch(IllegalStateException ignored){}
        }
    }
    private static void help(){System.out.println("FLEET_COMMANDS: list | high ID | normal ID | pause ID | resume ID | drop ID | ignore ID | bad ID | quit");}
    private void stop(){
        if(!running.compareAndSet(true,false))return;
        try{
            List<Future<?>> tasks=new ArrayList<>();
            for(Device d:devices.values())tasks.add(io.submit(d::gracefulClose));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            for(Future<?> f:tasks){
                long left=deadline-System.nanoTime();if(left<=0)break;
                try{f.get(left,TimeUnit.NANOSECONDS);}
                catch(InterruptedException e){Thread.currentThread().interrupt();break;}
                catch(ExecutionException|TimeoutException ignored){}
            }
        }finally{
            devices.values().forEach(Device::abort);io.shutdownNow();
            try{io.awaitTermination(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        }
    }
    private void log(String s){if(!quiet)System.out.println("FLEET "+s);}
    private static void close(Socket s){try{s.close();}catch(IOException ignored){}}
    private final class Device {
        final String id,name;
        final AtomicBoolean heartbeat=new AtomicBoolean(true),ignoreNext=new AtomicBoolean(),metricNow=new AtomicBoolean();
        final AtomicReference<Socket> socket=new AtomicReference<>();
        final ReentrantLock operation=new ReentrantLock();
        volatile Link link;
        volatile Protocol.Metrics last=new Protocol.Metrics(32,48,0,0);
        boolean high,cpuAlarm,memoryAlarm,everConnected;
        long received,sent,started=System.nanoTime();
        Device(String id,String name){this.id=id;this.name=name;}
        void connectLoop(){
            while(running.get() && !Thread.currentThread().isInterrupted()){
                Socket s=new Socket();socket.set(s);Link connected=null;Future<?> sender=null;
                try(s){
                    if(!running.get())return;
                    s.connect(new InetSocketAddress(host,port),3000);s.setTcpNoDelay(true);s.setSoTimeout(5000);
                    try(DataInputStream in=new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        DataOutputStream out=new DataOutputStream(new BufferedOutputStream(s.getOutputStream()))){
                        Frames.Writer writer=new Frames.Writer(out);
                        writer.send(Protocol.registration(id,name).toString());
                        JsonObject ack=Protocol.parse(Frames.decode(Frames.read(in)));
                        if(!"REGISTER_ACK".equals(Protocol.text(ack,"type")) || !id.equals(Protocol.text(ack,"deviceId")))
                            throw new IOException("Registration rejected: "+ack);
                        s.setSoTimeout(0);connected=new Link(s,writer);Link current=connected;boolean restored;
                        operation.lock();
                        try{
                            if(!running.get())return;
                            restored=everConnected;everConnected=true;cpuAlarm=false;memoryAlarm=false;link=current;
                        }finally{operation.unlock();}
                        log("CONNECTED "+id);
                        sender=io.submit(()->sendLoop(current,restored));
                        while(running.get() && !s.isClosed())handle(current,Protocol.parse(Frames.decode(Frames.read(in))));
                    }
                }catch(IOException|IllegalArgumentException e){if(running.get())log("LOST "+id+" retryMs="+reconnectMs+" reason="+e.getMessage());}
                catch(RejectedExecutionException ignored){}
                finally{
                    close(s);if(sender!=null)sender.cancel(true);if(link==connected)link=null;socket.compareAndSet(s,null);
                }
                if(running.get())try{Thread.sleep(reconnectMs);}catch(InterruptedException e){Thread.currentThread().interrupt();return;}
            }
        }
        void sendLoop(Link current,boolean restored){
            long nextHeartbeat=System.nanoTime(),nextMetric=nextHeartbeat;
            try{
                while(running.get() && link==current && !current.socket.isClosed()){
                    operation.lockInterruptibly();
                    try{
                        if(!running.get() || link!=current || current.socket.isClosed())return;
                        if(restored){alert(current,"CONNECTIVITY_ISSUE","Connection restored after reconnect");restored=false;}
                        long now=System.nanoTime();
                        if(heartbeat.get() && now-nextHeartbeat>=0){
                            JsonObject h=Protocol.message("HEARTBEAT",id);h.addProperty("timestamp",System.currentTimeMillis());
                            current.writer.send(h.toString());nextHeartbeat=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(heartbeatMs);
                        }
                        boolean requested=metricNow.getAndSet(false);
                        if(now-nextMetric>=0 || requested){
                            received+=128;sent+=256;Protocol.Metrics m=metrics();
                            current.writer.send(Protocol.metric(id,m).toString());last=m;
                            boolean cpu=m.cpuUsage()>=Protocol.CPU_LIMIT,mem=m.memoryUsage()>=Protocol.MEMORY_LIMIT;
                            if(cpu && !cpuAlarm)alert(current,"HIGH_CPU","CPU usage reached "+m.cpuUsage()+"%");
                            if(mem && !memoryAlarm)alert(current,"HIGH_MEMORY","Memory usage reached "+m.memoryUsage()+"%");
                            cpuAlarm=cpu;memoryAlarm=mem;nextMetric=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(metricMs);
                        }
                    }finally{operation.unlock();}
                    Thread.sleep(Math.min(100,Math.min(heartbeatMs,metricMs)));
                }
            }catch(InterruptedException e){Thread.currentThread().interrupt();close(current.socket);}
            catch(IOException|RuntimeException e){if(running.get())log("SEND_FAILED "+id+" "+e.getMessage());close(current.socket);}
        }
        Protocol.Metrics metrics(){return new Protocol.Metrics(high?94:32,high?93:48,received,sent);}
        void alert(Link l,String code,String text)throws IOException{l.writer.send(Protocol.alert(id,code,text).toString());}
        JsonObject snapshot(){
            JsonObject j=Protocol.metric(id,metrics());j.remove("type");j.remove("deviceId");
            j.addProperty("profile",high?"HIGH":"NORMAL");j.addProperty("uptimeMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
            j.addProperty("heartbeatsEnabled",heartbeat.get());return j;
        }
        void handle(Link current,JsonObject j)throws IOException{
            String type=Protocol.text(j,"type");
            if(type.equals("ERROR")){log("ERROR "+id+" "+j);return;}
            if(!type.equals("COMMAND"))throw new IllegalArgumentException("Unexpected server message");
            String commandId=Protocol.bounded(j,"commandId",64),command=Protocol.bounded(j,"command",64);
            String target=Protocol.deviceId(j);
            operation.lock();
            try{
                if(!running.get() || link!=current)return;
                if(target.equals(id) && ignoreNext.getAndSet(false)){log("IGNORED "+id+" "+commandId);return;}
                JsonObject ack=Protocol.message("ACK",id);ack.addProperty("commandId",commandId);boolean reset=false;
                if(!target.equals(id)){ack.addProperty("status","ERROR");ack.addProperty("message","Wrong deviceId");}
                else if(command.equals("GET_STATUS")){ack.addProperty("status","SUCCESS");ack.add("result",snapshot());}
                else if(command.equals("RESTART_SIMULATION")){
                    high=false;cpuAlarm=false;memoryAlarm=false;received=0;sent=0;started=System.nanoTime();heartbeat.set(true);metricNow.set(false);
                    ack.addProperty("status","SUCCESS");ack.add("result",snapshot());reset=true;
                }else{ack.addProperty("status","ERROR");ack.addProperty("message","Unknown command");}
                current.writer.send(ack.toString());log("ACK "+id+" "+commandId);
                if(reset){last=metrics();current.writer.send(Protocol.metric(id,last).toString());}
            }finally{operation.unlock();}
        }
        void profile(boolean high){
            operation.lock();try{this.high=high;metricNow.set(true);}finally{operation.unlock();}
        }
        void badMetric(){
            operation.lock();
            try{
                Link current=link;if(current==null || !running.get())return;
                JsonObject j=Protocol.metric(id,metrics());j.addProperty("cpuUsage",130);current.writer.send(j.toString());
            }catch(IOException e){abort();}finally{operation.unlock();}
        }
        void abort(){Socket s=socket.get();if(s!=null)close(s);}
        void gracefulClose(){
            Link current=link;if(current==null){abort();return;}
            try{
                if(operation.tryLock(1,TimeUnit.SECONDS)){
                    try{if(link==current && !current.socket.isClosed())current.writer.send(Protocol.message("DISCONNECT",id).toString());}
                    finally{operation.unlock();}
                }
            }catch(IOException ignored){}catch(InterruptedException e){Thread.currentThread().interrupt();}
            finally{close(current.socket);}
        }
    }
}

