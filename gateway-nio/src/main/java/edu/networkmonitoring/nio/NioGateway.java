package edu.networkmonitoring.nio;

import edu.networkmonitoring.core.*;
import edu.networkmonitoring.common.Frames;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class NioGateway {
    private static final long MAX_PENDING_BYTES=4L*1024*1024;
    private final Config config;
    private final Engine core;
    private final AtomicBoolean running=new AtomicBoolean(true);
    private final ConcurrentLinkedQueue<Runnable> tasks=new ConcurrentLinkedQueue<>();
    private Selector selector;
    private ServerSocketChannel listener;

    public NioGateway(Config config){this.config=config;core=new Engine(config,"nio");}
    private void post(Runnable action){tasks.add(action);selector.wakeup();}
    private void drain(){
        for(int i=0;i<4096;i++){Runnable r=tasks.poll();if(r==null)return;r.run();}
        if(!tasks.isEmpty())selector.wakeup();
    }
    public void run()throws Exception{
        try(Selector selected=Selector.open();ServerSocketChannel server=ServerSocketChannel.open()){
            selector=selected;listener=server;
            listener.configureBlocking(false);listener.setOption(StandardSocketOptions.SO_REUSEADDR,true);
            listener.bind(new InetSocketAddress(config.host(),config.port()),128);
            listener.register(selector,SelectionKey.OP_ACCEPT);
            Runnable stop=()->{running.set(false);selector.wakeup();};
            Thread hook=new Thread(stop,"nio-shutdown");Runtime.getRuntime().addShutdownHook(hook);
            try{
                core.startManagement(stop);
                while(running.get()){
                    drain();selector.select(200);drain();
                    Iterator<SelectionKey> it=selector.selectedKeys().iterator();
                    while(it.hasNext()){
                        SelectionKey key=it.next();it.remove();
                        if(!key.isValid())continue;
                        if(key.isAcceptable()){accept();continue;}
                        NioPeer peer=(NioPeer)key.attachment();
                        try{
                            if(key.isReadable() && peer.context.readable())peer.read();
                            if(key.isValid() && key.isWritable())peer.write();
                        }catch(Frames.BadFrame e){core.badFrame(peer.context,e.getMessage());}
                        catch(IOException | CancelledKeyException e){peer.closeNow("IO_ERROR");}
                        catch(RuntimeException e){System.err.println("NIO_HANDLER_ERROR "+e);peer.closeNow("INTERNAL_ERROR");}
                    }
                }
            }finally{
                running.set(false);
                for(Engine.Context c:core.connections())((NioPeer)c.peer).closeNow("SERVER_STOPPING");
                drain();tasks.clear();
                try{Runtime.getRuntime().removeShutdownHook(hook);}catch(IllegalStateException ignored){}
            }
        }finally{core.close();}
    }
    private void accept()throws IOException{
        for(int i=0;i<128;i++){
            SocketChannel channel=listener.accept();if(channel==null)return;
            NioPeer peer=null;
            try{
                channel.configureBlocking(false);channel.setOption(StandardSocketOptions.TCP_NODELAY,true);
                peer=new NioPeer(channel);core.open(peer);
                peer.key=channel.register(selector,SelectionKey.OP_READ,peer);
            }catch(IOException | RuntimeException e){
                if(peer!=null && peer.context!=null)peer.closeNow("ACCEPT_ERROR");else channel.close();
            }
        }
    }
    private final class NioPeer implements Peer {
        private final SocketChannel channel;
        private final String remote;
        private final ByteBuffer input=ByteBuffer.allocate(8192);
        private final Frames.Decoder decoder=new Frames.Decoder();
        private final ArrayDeque<ByteBuffer> output=new ArrayDeque<>();
        private final AtomicLong reserved=new AtomicLong();
        private final Object gate=new Object();
        private volatile boolean accepting=true,closed;
        private volatile long lastProgress=System.nanoTime();
        private boolean draining;
        private String drainReason;
        private SelectionKey key;
        private Engine.Context context;
        NioPeer(SocketChannel channel)throws IOException{this.channel=channel;remote=channel.getRemoteAddress().toString();}
        public void attach(Engine.Context context){this.context=context;}
        public String remote(){return remote;}
        public void send(String json)throws IOException{
            byte[] frame=Frames.encode(json);
            boolean overflow=false;
            synchronized(gate){
                if(!accepting || closed)throw new IOException("Connection closing");
                if(reserved.get()+frame.length>MAX_PENDING_BYTES)overflow=true;
                else{
                    reserved.addAndGet(frame.length);
                    tasks.add(()->{
                        if(closed){reserved.addAndGet(-frame.length);return;}
                        if(output.isEmpty())lastProgress=System.nanoTime();
                        output.add(ByteBuffer.wrap(frame));interest();
                    });
                }
            }
            selector.wakeup();
            if(overflow){close("BACKPRESSURE");throw new IOException("Pending output limit reached");}
        }
        private void read()throws IOException{
            for(int i=0;i<32 && context.readable();i++){
                int n=channel.read(input);
                if(n<0){
                    if(decoder.partial())core.badFrame(context,"Incomplete frame at EOF");
                    else closeAfterFlush("TRANSPORT_CLOSED");
                    return;
                }
                if(n==0)return;
                input.flip();
                decoder.feed(input,payload->core.onFrame(context,payload),context::readable);
                input.compact();
            }
        }
        private void write()throws IOException{
            int budget=256*1024,calls=0;
            while(!output.isEmpty() && budget>0 && calls++<1024){
                ByteBuffer buffer=output.peek();int oldLimit=buffer.limit();
                buffer.limit(buffer.position()+Math.min(buffer.remaining(),Math.min(budget,config.writeChunk())));
                int n;
                try{n=channel.write(buffer);}finally{buffer.limit(oldLimit);}
                if(n==0)break;
                budget-=n;reserved.addAndGet(-n);lastProgress=System.nanoTime();
                if(!buffer.hasRemaining()){output.remove();core.sent();}
            }
            if(output.isEmpty() && draining){closeNow(drainReason);return;}
            interest();
        }
        private void interest(){
            if(closed || key==null || !key.isValid())return;
            int ops=context.readable()?SelectionKey.OP_READ:0;
            if(!output.isEmpty())ops|=SelectionKey.OP_WRITE;
            key.interestOps(ops);
        }
        public void closeAfterFlush(String reason){
            synchronized(gate){
                if(closed || !accepting)return;
                accepting=false;context.closing=true;
                tasks.add(()->{if(closed)return;draining=true;drainReason=reason;
                    if(output.isEmpty())closeNow(reason);else interest();});
            }
            selector.wakeup();
        }
        public void close(String reason){
            synchronized(gate){
                if(closed)return;
                accepting=false;context.closing=true;
                tasks.add(()->closeNow(reason));
            }
            selector.wakeup();
        }
        private void closeNow(String reason){
            synchronized(gate){if(closed)return;closed=true;accepting=false;context.closing=true;}
            if(key!=null)key.cancel();
            try{channel.close();}catch(IOException ignored){}
            for(ByteBuffer b:output)reserved.addAndGet(-b.remaining());
            output.clear();core.disconnected(context,reason);
        }
        public void checkTimeout(long now){
            if(!closed && reserved.get()>0 && now-lastProgress>=TimeUnit.MILLISECONDS.toNanos(config.writeMs()))close("WRITE_TIMEOUT");
        }
    }
}

