package edu.networkmonitoring.core;

import edu.networkmonitoring.common.Frames;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.ReentrantLock;

public final class BlockingGateway {
    public static void run(Config config,boolean virtual)throws Exception{
        Engine core=new Engine(config,virtual?"virtual":"platform");
        AtomicBoolean running=new AtomicBoolean(true);
        ExecutorService workers=virtual?Executors.newVirtualThreadPerTaskExecutor():Executors.newFixedThreadPool(config.workers());
        try(ServerSocket listener=new ServerSocket()){
            listener.setReuseAddress(true);listener.bind(new InetSocketAddress(config.host(),config.port()),128);
            Runnable stop=()->{
                running.set(false);
                try{listener.close();}catch(IOException ignored){}
                for(Engine.Context c:core.connections())c.peer.close("SERVER_STOPPING");
                workers.shutdownNow();
            };
            Thread hook=new Thread(stop,"gateway-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try{
                core.startManagement(stop);
                while(running.get()){
                    Socket socket;
                    try{socket=listener.accept();}
                    catch(SocketException e){if(!running.get())break;throw e;}
                    BlockingPeer peer;
                    try{
                        socket.setTcpNoDelay(true);
                        peer=new BlockingPeer(socket,core);
                    }catch(IOException e){socket.close();continue;}
                    Engine.Context context=core.open(peer);
                    if(!running.get()){peer.close("SERVER_STOPPING");break;}
                    try{
                        workers.execute(()->{
                            try{
                                while(context.readable())core.onFrame(context,Frames.read(peer.in));
                            }catch(Frames.BadFrame e){core.badFrame(context,e.getMessage());}
                            catch(EOFException e){peer.close("TRANSPORT_CLOSED");}
                            catch(IOException e){peer.close("IO_ERROR");}
                            catch(RuntimeException e){System.err.println("HANDLER_ERROR "+e);peer.close("INTERNAL_ERROR");}
                            finally{peer.close("TRANSPORT_CLOSED");}
                        });
                    }catch(RejectedExecutionException e){peer.close("SERVER_STOPPING");}
                }
            }finally{
                stop.run();
                try{Runtime.getRuntime().removeShutdownHook(hook);}catch(IllegalStateException ignored){}
            }
        }finally{
            workers.shutdownNow();workers.awaitTermination(5,TimeUnit.SECONDS);core.close();
        }
    }
    private static final class BlockingPeer implements Peer {
        private final Socket socket;private final Engine core;
        private final DataInputStream in;private final DataOutputStream out;
        private final ReentrantLock writer=new ReentrantLock();
        private final AtomicBoolean closed=new AtomicBoolean();
        private final String remote;
        private volatile long writingSince;
        private Engine.Context context;
        BlockingPeer(Socket socket,Engine core)throws IOException{
            this.socket=socket;this.core=core;remote=socket.getRemoteSocketAddress().toString();
            in=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            out=new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        }
        public void attach(Engine.Context context){this.context=context;}
        public String remote(){return remote;}
        public void send(String json)throws IOException{
            byte[] frame=Frames.encode(json);
            writer.lock();
            try{
                if(closed.get())throw new SocketException("Connection closed");
                writingSince=System.nanoTime();
                out.write(frame);out.flush();core.sent();
            }finally{writingSince=0;writer.unlock();}
        }
        public void checkTimeout(long now){
            long start=writingSince;
            if(start!=0 && now-start>=TimeUnit.MILLISECONDS.toNanos(core.config().writeMs()))close("WRITE_TIMEOUT");
        }
        public void closeAfterFlush(String reason){close(reason);}
        public void close(String reason){
            if(!closed.compareAndSet(false,true))return;
            if(context!=null)context.closing=true;
            try{socket.close();}catch(IOException ignored){}
            if(context!=null)core.disconnected(context,reason);
        }
    }
}

