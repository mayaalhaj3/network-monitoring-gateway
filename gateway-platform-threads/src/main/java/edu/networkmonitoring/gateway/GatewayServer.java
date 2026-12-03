package edu.networkmonitoring.gateway;
import edu.networkmonitoring.core.*;
public final class GatewayServer {
    public static void main(String[] args)throws Exception{
        Config config=Config.from(args);
        BlockingGateway.run(config,false);
    }
}

