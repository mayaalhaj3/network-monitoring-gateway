package edu.networkmonitoring.tests;

import com.google.gson.*;
import edu.networkmonitoring.common.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

public final class TestRunner {
    private static int checks;
    @FunctionalInterface interface Checked {boolean get()throws Exception;}
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;System.out.println("PASS "+label);}
    static void eventually(Checked action,long timeout,String label)throws Exception{
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
        do{if(action.get()){check(true,label);return;}Thread.sleep(100);}while(System.nanoTime()<end);
        throw new AssertionError("Timeout: "+label);
    }
    static int freePort()throws IOException{try(ServerSocket s=new ServerSocket(0)){return s.getLocalPort();}}
    static String module(String model){return switch(model){case "platform"->"gateway-platform-threads";case "virtual"->"gateway-virtual-threads";case "nio"->"gateway-nio";default->throw new IllegalArgumentException("Unknown model "+model);};}
    static long number(JsonObject j,String key){return j.get(key).getAsLong();}
    static boolean state(ChildJvm server,String id,String state)throws Exception{return server.device(id).get("state").getAsString().equals(state);}
    static final class Client implements AutoCloseable {
        final Socket socket;final DataInputStream in;final DataOutputStream out;
        Client(int port)throws IOException{
            socket=new Socket();socket.connect(new InetSocketAddress("localhost",port),3000);
            socket.setTcpNoDelay(true);socket.setSoTimeout(5000);
            in=new DataInputStream(socket.getInputStream());out=new DataOutputStream(socket.getOutputStream());
        }
        void bytes(byte[] bytes)throws IOException{out.write(bytes);out.flush();}
        void send(JsonObject j)throws IOException{bytes(Frames.encode(j.toString()));}
        JsonObject read()throws IOException{return Protocol.parse(Frames.decode(Frames.read(in)));}
        void register(String id)throws IOException{send(Protocol.registration(id,"Test device"));if(!Protocol.text(read(),"type").equals("REGISTER_ACK"))throw new IOException("Register failed");}
        void heartbeat(String id)throws IOException{JsonObject j=Protocol.message("HEARTBEAT",id);j.addProperty("timestamp",System.currentTimeMillis());send(j);}
        boolean closed()throws IOException{
            try{return in.read()==-1;}catch(SocketException e){return true;}
        }
        @Override public void close()throws IOException{socket.close();}
    }
    public static void main(String[] args)throws Exception{
        if(Runtime.version().feature()<21)throw new IllegalStateException("Java 21+ required");
        String mode=args.length==0?"self-test":args[0];
        Args a=new Args(args.length==0?new String[0]:Arrays.copyOfRange(args,1,args.length));
        a.allow("root","models","counts","seconds","warmup","repeats");
        Path root=Path.of(a.text("root",".")).toAbsolutePath().normalize();
        Path results=root.resolve("results/"+mode+"-"+Instant.now().toString().replace(':','-'));
        Files.createDirectories(results);
        List<String> models=List.of(a.text("models","platform,virtual,nio").split(","));
        if(mode.equals("self-test")){
            unitTests();
            List<String> failures=new ArrayList<>();
            for(String model:models){
                try{integration(root,results,model);}
                catch(Exception|AssertionError e){failures.add(model+": "+e);System.err.println("FAIL "+model+" "+e);}
            }
            Files.writeString(results.resolve("summary.txt"),"Checks passed: "+checks+"\nFailures: "+failures+"\n");
            System.out.println("RESULTS "+results);
            if(!failures.isEmpty())throw new AssertionError(failures.toString());
            System.out.println("ALL CHECKS PASSED: "+checks);
        }else if(mode.equals("benchmark")){
            benchmark(root,results,models,a);
        }else throw new IllegalArgumentException("Use self-test or benchmark");
    }
    private static void unitTests()throws Exception{
        JsonObject j=Protocol.registration("UNIT","جهاز");
        byte[] frame=Frames.encode(j.toString());
        Frames.Decoder decoder=new Frames.Decoder();List<byte[]> received=new ArrayList<>();
        for(byte b:frame)decoder.feed(ByteBuffer.wrap(new byte[]{b}),received::add,()->true);
        check(received.size()==1 && Frames.decode(received.getFirst()).equals(j.toString()),"codec: byte-by-byte UTF-8 frame");
        ByteArrayOutputStream both=new ByteArrayOutputStream();both.write(frame);both.write(frame);
        received.clear();decoder.feed(ByteBuffer.wrap(both.toByteArray()),received::add,()->true);
        check(received.size()==2 && !decoder.partial(),"codec: coalesced frames");
        decoder.feed(ByteBuffer.wrap(new byte[]{0,0}),received::add,()->true);
        check(decoder.partial(),"codec: partial header detected");
        boolean rejected=false;try{Frames.decode(new byte[]{(byte)255});}catch(Frames.BadFrame e){rejected=true;}
        check(rejected,"codec: invalid UTF-8 rejected");
        rejected=false;try{Frames.encode("");}catch(Frames.BadFrame e){rejected=true;}
        check(rejected,"codec: empty frame rejected");
    }
    private static void integration(Path root,Path results,String model)throws Exception{
        int port=freePort();
        try(ChildJvm server=new ChildJvm(root,module(model),results.resolve(model+"-server.log"),
                "--port",""+port,"--workers","32","--heartbeat-ms","1500","--registration-ms","1500",
                "--command-ms","2000","--write-ms","2000","--write-chunk",model.equals("nio")?"3":""+Integer.MAX_VALUE)){
            server.await("READY",j->true,15000);
            check(number(server.stats(),"totalAccepted")==0,model+": fresh counters");
            List<JsonObject> invalidRegistrations=new ArrayList<>();
            invalidRegistrations.add(Protocol.registration("bad id","Invalid ID"));
            JsonObject missing=Protocol.message("REGISTER","MISSING");
            invalidRegistrations.add(missing);
            invalidRegistrations.add(Protocol.message("HEARTBEAT","EARLY"));
            for(JsonObject invalid:invalidRegistrations){
                try(Client rejected=new Client(port)){
                    rejected.send(invalid);
                    check(Protocol.text(rejected.read(),"type").equals("ERROR"),model+": invalid first message rejected");
                    check(rejected.closed(),model+": invalid first message closed");
                }
            }
            try(Client malformed=new Client(port)){
                malformed.bytes(Frames.encode("{broken json}"));
                check(Protocol.text(malformed.read(),"type").equals("ERROR"),model+": malformed JSON rejected");
                check(malformed.closed(),model+": malformed registration closed");
            }
            try(Client a=new Client(port)){
                JsonObject reg=Protocol.registration("A","جهاز عربي");reg.addProperty("padding","x".repeat(30000));
                byte[] frame=Frames.encode(reg.toString());
                for(int at=0;at<frame.length;at+=113)a.bytes(Arrays.copyOfRange(frame,at,Math.min(frame.length,at+113)));
                check(Protocol.text(a.read(),"type").equals("REGISTER_ACK"),model+": fragmented frame larger than NIO input buffer");
                try(Client duplicate=new Client(port)){
                    duplicate.send(Protocol.registration("A","Duplicate"));
                    check(Protocol.text(duplicate.read(),"type").equals("ERROR"),model+": duplicate registration rejected");
                    check(duplicate.closed(),model+": rejected registration closes");
                }
                JsonObject metric=Protocol.metric("A",new Protocol.Metrics(42,51,100,200));
                ByteArrayOutputStream batch=new ByteArrayOutputStream();
                batch.write(Frames.encode(metric.toString()));
                batch.write(Frames.encode(Protocol.message("UNKNOWN","A").toString()));
                a.bytes(batch.toByteArray());
                check(Protocol.text(a.read(),"type").equals("ERROR"),model+": coalesced messages separated");
                eventually(()->server.device("A").getAsJsonObject("metrics").get("cpuUsage").getAsDouble()==42,3000,model+": metric stored");
                for(String bad:List.of("cpu","memory","bytes","text","missing")){
                    JsonObject m=metric.deepCopy();
                    switch(bad){
                        case "cpu"->m.addProperty("cpuUsage",130);
                        case "memory"->m.addProperty("memoryUsage",-1);
                        case "bytes"->m.addProperty("bytesReceived",-1);
                        case "text"->m.addProperty("cpuUsage","42");
                        case "missing"->m.remove("memoryUsage");
                    }
                    a.send(m);check(Protocol.text(a.read(),"type").equals("ERROR"),model+": reject metric "+bad);
                }
                check(server.device("A").getAsJsonObject("metrics").get("cpuUsage").getAsDouble()==42,model+": invalid metric preserves previous value");
                a.send(Protocol.alert("A","HIGH_CPU","Test alert"));
                eventually(()->server.device("A").has("alert"),3000,model+": alert retained");
                eventually(()->state(server,"A","OFFLINE"),4000,model+": heartbeat timeout");
                a.heartbeat("A");
                eventually(()->state(server,"A","ONLINE"),3000,model+": heartbeat recovery");

                try(Client b=new Client(port)){
                    b.register("B");a.heartbeat("A");
                    eventually(()->state(server,"A","ONLINE"),3000,model+": command target online");
                    server.command("status A");
                    JsonObject command=a.read();String id=Protocol.text(command,"commandId");
                    check(Protocol.text(command,"type").equals("COMMAND"),model+": targeted command");
                    JsonObject wrong=Protocol.message("ACK","B");wrong.addProperty("commandId",id);wrong.addProperty("status","SUCCESS");
                    b.send(wrong);check(Protocol.text(b.read(),"type").equals("ERROR"),model+": ACK cannot come from another connection");
                    JsonObject ack=Protocol.message("ACK","A");ack.addProperty("commandId",id);ack.addProperty("status","SUCCESS");
                    a.send(ack);
                    server.await("ACK",j->Protocol.text(j,"commandId").equals(id),4000);
                    check(true,model+": matching ACK accepted");
                    a.send(ack);check(Protocol.text(a.read(),"type").equals("ERROR"),model+": duplicate ACK rejected");
                }
                a.heartbeat("A");eventually(()->state(server,"A","ONLINE"),3000,model+": ready for timeout test");
                server.command("status A");
                String ignored=Protocol.text(a.read(),"commandId");
                server.await("COMMAND_TIMEOUT",j->Protocol.text(j,"commandId").equals(ignored),5000);
                check(number(server.stats(),"pendingCommands")==0,model+": timed-out command removed");

                a.heartbeat("A");eventually(()->state(server,"A","ONLINE"),3000,model+": ready for cancellation test");
                server.command("status A");String cancelled=Protocol.text(a.read(),"commandId");
                a.send(Protocol.message("DISCONNECT","A"));
                check(a.closed(),model+": explicit disconnect closes");
                server.await("COMMAND_CANCELLED",j->Protocol.text(j,"commandId").equals(cancelled),4000);
                check(server.device("A").get("reason").getAsString().equals("EXPLICIT_DISCONNECT"),model+": explicit disconnect distinguished");
            }
            eventually(()->number(server.stats(),"activeConnections")==0,5000,model+": connection cleanup");
            try(Client again=new Client(port)){again.register("A");check(true,model+": ID can reconnect");}
            eventually(()->number(server.stats(),"activeConnections")==0,4000,model+": reconnect cleanup");
            long errors=number(server.stats(),"protocolErrors");
            try(Client clean=new Client(port)){clean.socket.shutdownOutput();check(clean.closed(),model+": clean EOF");}
            eventually(()->number(server.stats(),"activeConnections")==0,3000,model+": clean EOF cleanup");
            check(number(server.stats(),"protocolErrors")==errors,model+": clean EOF is not protocol error");
            List<byte[]> badFrames=List.of(
                    new byte[]{0,0,0,0},new byte[]{-1,-1,-1,-1},
                    ByteBuffer.allocate(4).putInt(Frames.MAX_PAYLOAD+1).array(),
                    new byte[]{0,0},new byte[]{0,0,0,3,65},new byte[]{0,0,0,1,(byte)255});
            for(byte[] bad:badFrames){
                try(Client c=new Client(port)){c.bytes(bad);c.socket.shutdownOutput();check(c.closed(),model+": malformed frame closed");}
            }
            eventually(()->number(server.stats(),"protocolErrors")==errors+badFrames.size(),4000,model+": malformed-frame counters");
            try(Client pipeline=new Client(port)){
                pipeline.register("PIPE");
                ByteArrayOutputStream batch=new ByteArrayOutputStream();
                for(int i=0;i<200;i++)batch.write(Frames.encode(Protocol.message("UNKNOWN","PIPE").toString()));
                pipeline.bytes(batch.toByteArray());
                Thread.sleep(200);
                for(int i=0;i<200;i++)if(!Protocol.text(pipeline.read(),"type").equals("ERROR"))
                    throw new AssertionError("Lost or corrupted pipelined response");
                check(true,model+": queued responses survive delayed reader and partial writes");
            }
            long beforeResetErrors=number(server.stats(),"protocolErrors");
            try(Client reset=new Client(port)){reset.register("RST");reset.socket.setSoLinger(true,0);}
            eventually(()->number(server.stats(),"activeConnections")==0,4000,model+": abrupt TCP reset cleanup");
            check(number(server.stats(),"protocolErrors")==beforeResetErrors,model+": transport reset is not malformed protocol");
            try(Client idle=new Client(port)){check(idle.closed(),model+": registration timeout");}
            eventually(()->number(server.stats(),"activeConnections")==0,4000,model+": idle connection cleanup");
            fleetTest(root,results,model,port,server);
            eventually(()->number(server.stats(),"activeConnections")==0,5000,model+": fleet cleanup");
            JsonObject s=server.stats();
            check(number(s,"totalAccepted")==number(s,"closedConnections")+number(s,"activeConnections"),model+": connection accounting identity");
            check(number(s,"messagesReceived")>0 && number(s,"messagesSent")>0,model+": message counters");
        }
    }
    private static void fleetTest(Path root,Path results,String model,int port,ChildJvm server)throws Exception{
        try(ChildJvm fleet=new ChildJvm(root,"device-simulator",results.resolve(model+"-fleet.log"),
                "--devices","3","--port",""+port,"--heartbeat-ms","100","--metric-ms","200","--reconnect-ms","300")){
            eventually(()->number(server.stats(),"registeredDevices")==3,15000,model+": concurrent simulator");
            fleet.command("high NODE-002");
            eventually(()->{
                JsonObject d=server.device("NODE-002");
                return d.has("metrics") && d.getAsJsonObject("metrics").get("cpuUsage").getAsDouble()==94;
            },5000,model+": high-load profile");
            server.command("restart NODE-002");
            JsonObject reset=server.await("ACK",j->Protocol.text(j,"command").equals("RESTART_SIMULATION"),5000);
            JsonObject result=reset.getAsJsonObject("result");
            check(number(result,"bytesReceived")==0 && number(result,"bytesSent")==0 && result.get("cpuUsage").getAsDouble()==32,model+": simulated restart");
            fleet.command("pause NODE-003");
            eventually(()->state(server,"NODE-003","OFFLINE"),5000,model+": simulator pause");
            fleet.command("resume NODE-003");
            eventually(()->state(server,"NODE-003","ONLINE"),4000,model+": simulator resume");
            long accepted=number(server.stats(),"totalAccepted");
            fleet.command("drop NODE-001");
            eventually(()->number(server.stats(),"totalAccepted")>accepted && number(server.stats(),"registeredDevices")==3,10000,model+": automatic reconnect");
            fleet.command("quit");
            check(fleet.process.waitFor(8,TimeUnit.SECONDS),model+": simulator stops");
        }
    }
    private static void benchmark(Path root,Path results,List<String> models,Args a)throws Exception{
        int seconds=a.integer("seconds",10),warmup=a.integer("warmup",3),repeats=a.integer("repeats",1);
        if(seconds<2 || warmup<0 || repeats<1)throw new IllegalArgumentException("seconds>=2, warmup>=0, repeats>=1");
        String[] counts=a.text("counts","20,50").split(",");
        String header="model,devices,repeat,status,elapsedSeconds,receivedPerSecond,sentPerSecond,cpuOneCorePercent,meanHeapBytes,maxPlatformThreads,ackSamples,p50AckMs,p95AckMs,p99AckMs,protocolErrors\n";
        Path csv=results.resolve("comparison.csv");Files.writeString(csv,header);
        Files.writeString(results.resolve("environment.txt"),"java="+System.getProperty("java.version")+"\nos="+System.getProperty("os.name")+
                "\narch="+System.getProperty("os.arch")+"\nprocessors="+Runtime.getRuntime().availableProcessors()+
                "\nseconds="+seconds+"\nwarmup="+warmup+"\nrepeats="+repeats+"\ncounts="+Arrays.toString(counts)+
                "\nWorkload: heartbeat=2000ms, metric=5000ms, platform workers=max(64,N+4), command sample=one/second.\n");
        int failures=0;
        for(String count:counts)for(String model:models)for(int repeat=1;repeat<=repeats;repeat++){
            int n=Integer.parseInt(count);if(n<1)throw new IllegalArgumentException("Positive device counts required");
            String label=model+"-"+n+"-"+repeat;int port=freePort();
            try(ChildJvm server=new ChildJvm(root,module(model),results.resolve(label+"-server.log"),
                    "--port",""+port,"--workers",""+Math.max(64,n+4),"--quiet")){
                server.await("READY",j->true,20000);
                try(ChildJvm fleet=new ChildJvm(root,"device-simulator",results.resolve(label+"-fleet.log"),
                        "--devices",""+n,"--port",""+port,"--duration",""+(seconds+warmup+120),"--quiet")){
                    eventually(()->number(server.stats(),"registeredDevices")==n,60000,"benchmark ready "+label);
                    Thread.sleep(warmup*1000L);
                    server.ackMillis.clear();
                    JsonObject start=server.stats();long t0=System.nanoTime();double heap=0;long maxThreads=0;
                    for(int i=0;i<seconds;i++){
                        server.command("status NODE-"+String.format(Locale.ROOT,"%03d",i%n+1));
                        Thread.sleep(1000);JsonObject sample=server.stats();
                        if(number(sample,"registeredDevices")!=n)throw new IOException("Device count dropped during measurement");
                        heap+=number(sample,"heapUsedBytes");maxThreads=Math.max(maxThreads,number(sample,"platformThreads"));
                    }
                    JsonObject end=server.stats();double elapsed=(System.nanoTime()-t0)/1e9;
                    long errors=number(end,"protocolErrors")-number(start,"protocolErrors");
                    double cpuStart=number(start,"processCpuNanos"),cpuEnd=number(end,"processCpuNanos");
                    double cpu=cpuStart<0||cpuEnd<0?Double.NaN:100*(cpuEnd-cpuStart)/(elapsed*1e9);
                    List<Double> latencies=new ArrayList<>(server.ackMillis);Collections.sort(latencies);
                    String status=errors==0 && latencies.size()==seconds
                            && number(end,"totalAccepted")==number(start,"totalAccepted")?"OK":"CHECK";
                    if(!status.equals("OK"))failures++;
                    String row=String.format(Locale.ROOT,"%s,%d,%d,%s,%.3f,%.3f,%.3f,%.3f,%.0f,%d,%d,%.3f,%.3f,%.3f,%d%n",
                            model,n,repeat,status,elapsed,(number(end,"messagesReceived")-number(start,"messagesReceived"))/elapsed,
                            (number(end,"messagesSent")-number(start,"messagesSent"))/elapsed,cpu,heap/seconds,maxThreads,latencies.size(),
                            percentile(latencies,.50),percentile(latencies,.95),percentile(latencies,.99),errors);
                    Files.writeString(csv,row,StandardOpenOption.APPEND);System.out.println("BENCH "+row.trim());
                }
            }catch(Exception|AssertionError e){
                failures++;
                Files.writeString(csv,model+","+n+","+repeat+",FAILED,,,,,,,,,,,\n",StandardOpenOption.APPEND);
                Files.writeString(results.resolve(label+"-failure.txt"),e.toString());System.err.println("BENCH FAILED "+label+" "+e);
            }
        }
        System.out.println("CSV "+csv);
        if(failures>0)throw new IllegalStateException(failures+" benchmark runs need review; see "+csv);
    }
    private static double percentile(List<Double> values,double p){return values.isEmpty()?Double.NaN:values.get(Math.max(0,(int)Math.ceil(p*values.size())-1));}
}

