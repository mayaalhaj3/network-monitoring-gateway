package edu.networkmonitoring.gateway;
import edu.networkmonitoring.core.*;
import edu.networkmonitoring.nio.NioGateway;
public final class GatewayServer {
    public static void main(String[] args)throws Exception{
        Config config=Config.from(args);
        new NioGateway(config).run();
    }
}

