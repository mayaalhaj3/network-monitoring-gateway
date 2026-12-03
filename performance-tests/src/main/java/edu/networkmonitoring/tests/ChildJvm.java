package edu.networkmonitoring.tests;

import com.google.gson.JsonObject;
import edu.networkmonitoring.common.Protocol;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

final class ChildJvm implements AutoCloseable {
    record Event(String tag,JsonObject json){}
    final Process process;
    final Path logFile;
    final List<Double> ackMillis=new CopyOnWriteArrayList<>();
    private final BlockingQueue<Event> events=new LinkedBlockingQueue<>();
    private final BufferedWriter input;
    private final Thread reader;

    ChildJvm(Path root,String module,Path logFile,String... args)throws IOException{
        this.logFile=logFile;Files.createDirectories(logFile.toAbsolutePath().getParent());
        Path jar=root.resolve(module+"/target/"+module+".jar");
        if(!Files.isRegularFile(jar))throw new FileNotFoundException("Build first: "+jar);
        String exe=System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")?"java.exe":"java";
        List<String> command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin",exe).toString(),
                "-Dfile.encoding=UTF-8","-jar",jar.toString()));
        command.addAll(List.of(args));
        process=new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        input=process.outputWriter(StandardCharsets.UTF_8);
        reader=new Thread(()->{
            try(BufferedReader r=process.inputReader(StandardCharsets.UTF_8);
                BufferedWriter log=Files.newBufferedWriter(logFile,StandardCharsets.UTF_8)){
                for(String line;(line=r.readLine())!=null;){
                    log.write(line);log.newLine();log.flush();
                    int space=line.indexOf(' ');
                    if(space>0 && space+1<line.length() && line.charAt(space+1)=='{'){
                        try{
                            Event e=new Event(line.substring(0,space),Protocol.parse(line.substring(space+1)));
                            if(e.tag.equals("ACK") && e.json.has("elapsedMs"))ackMillis.add(e.json.get("elapsedMs").getAsDouble());
                            if(events.size()>10000)events.poll();
                            events.offer(e);
                        }catch(IllegalArgumentException ignored){}
                    }
                }
            }catch(IOException ignored){}
        },"capture-"+module);reader.setDaemon(true);reader.start();
    }
    synchronized void command(String command)throws IOException{input.write(command);input.newLine();input.flush();}
    JsonObject await(String tag,Predicate<JsonObject> predicate,long millis)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(millis);
        while(System.nanoTime()<deadline){
            long remaining=deadline-System.nanoTime();
            Event e=events.poll(Math.max(1,remaining),TimeUnit.NANOSECONDS);
            if(e!=null && e.tag.equals(tag) && predicate.test(e.json))return e.json;
            if(!process.isAlive() && events.isEmpty())throw new IOException("Child exited ("+process.exitValue()+"), see "+logFile);
        }
        throw new TimeoutException("Waiting for "+tag+"; see "+logFile);
    }
    synchronized JsonObject stats()throws Exception{
        events.removeIf(e->e.tag.equals("STATS"));command("stats");
        return await("STATS",j->true,5000);
    }
    synchronized JsonObject device(String id)throws Exception{
        events.removeIf(e->e.tag.equals("DEVICE"));command("devices");
        return await("DEVICE",j->j.has("deviceId") && j.get("deviceId").getAsString().equals(id),5000);
    }
    @Override public void close(){
        try{
            if(process.isAlive()){
                try{command("exit");command("quit");}catch(IOException ignored){}
                if(!process.waitFor(2,TimeUnit.SECONDS))process.destroy();
                if(!process.waitFor(2,TimeUnit.SECONDS))process.destroyForcibly();
                process.waitFor(2,TimeUnit.SECONDS);
            }
            reader.join(1000);
        }catch(InterruptedException e){Thread.currentThread().interrupt();process.destroyForcibly();}
        try{input.close();}catch(IOException ignored){}
    }
}

