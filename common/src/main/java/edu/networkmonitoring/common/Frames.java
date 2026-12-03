package edu.networkmonitoring.common;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

public final class Frames {
    public static final int MAX_PAYLOAD=1024*1024;
    public static final class BadFrame extends IOException {
        public BadFrame(String message){super(message);}
        public BadFrame(String message,Throwable cause){super(message,cause);}
    }
    private Frames(){}
    public static byte[] encode(String text)throws IOException{
        byte[] body=text.getBytes(StandardCharsets.UTF_8);
        checkLength(body.length);
        return ByteBuffer.allocate(4+body.length).putInt(body.length).put(body).array();
    }
    public static void checkLength(int n)throws BadFrame{
        if(n<1 || n>MAX_PAYLOAD) throw new BadFrame("Invalid payload length: "+n);
    }
    public static String decode(byte[] payload)throws BadFrame{
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(payload)).toString();
        }catch(CharacterCodingException e){throw new BadFrame("Invalid UTF-8 payload",e);}
    }
    public static byte[] read(DataInputStream in)throws IOException{
        int first=in.read();
        if(first<0) throw new EOFException("Peer closed between frames");
        int length;
        try{length=(first<<24)|(in.readUnsignedByte()<<16)|(in.readUnsignedByte()<<8)|in.readUnsignedByte();}
        catch(EOFException e){throw new BadFrame("Incomplete header",e);}
        checkLength(length); byte[] payload=new byte[length];
        try{in.readFully(payload);}catch(EOFException e){throw new BadFrame("Incomplete payload",e);}
        return payload;
    }
    public static final class Writer {
        private final DataOutputStream out;
        private final ReentrantLock lock=new ReentrantLock();
        public Writer(DataOutputStream out){this.out=out;}
        public void send(String text)throws IOException{
            byte[] frame=encode(text);
            lock.lock();
            try{out.write(frame);out.flush();}finally{lock.unlock();}
        }
    }
    @FunctionalInterface public interface Receiver {void receive(byte[] payload)throws IOException;}
    public static final class Decoder {
        private final ByteBuffer header=ByteBuffer.allocate(4);
        private ByteBuffer body;
        public boolean partial(){return header.position()!=0 || body!=null;}
        public void feed(ByteBuffer source,Receiver receiver,BooleanSupplier keepReading)throws IOException{
            while(source.hasRemaining() && keepReading.getAsBoolean()){
                if(body==null){
                    transfer(source,header);
                    if(header.hasRemaining()) return;
                    header.flip(); int n=header.getInt(); header.clear(); checkLength(n);
                    body=ByteBuffer.allocate(n);
                }
                transfer(source,body);
                if(!body.hasRemaining()){
                    byte[] complete=body.array();body=null;
                    receiver.receive(complete);
                }
            }
        }
        private static void transfer(ByteBuffer source,ByteBuffer target){
            int old=source.limit();
            source.limit(source.position()+Math.min(source.remaining(),target.remaining()));
            target.put(source);source.limit(old);
        }
    }
}

