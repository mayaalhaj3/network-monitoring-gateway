package edu.networkmonitoring.core;
import java.io.IOException;

public interface Peer {
    void attach(Engine.Context context);
    String remote();
    void send(String json)throws IOException;
    void close(String reason);
    void closeAfterFlush(String reason);
    default void checkTimeout(long now){}
}

