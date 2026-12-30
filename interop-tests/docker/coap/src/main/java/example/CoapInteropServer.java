package example;
import org.eclipse.californium.core.CoapServer;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.coap.CoAP.ResponseCode;
import org.eclipse.californium.core.server.resources.CoapExchange;
import org.eclipse.californium.elements.config.Configuration;
public class CoapInteropServer {
    public static void main(String[] args) {
        Configuration config = new Configuration();
        CoapServer server = new CoapServer(config);
        CoapResource test = new CoapResource("test") {
            @Override
            public void handleGET(CoapExchange exchange) {
                exchange.respond(ResponseCode.CONTENT, "Lego Flow CoAP Interop");
            }
        };
        server.add(test);
        server.start();
        System.out.println("CoAP server started on 5683/udp");
        try {
            while (true) { Thread.sleep(60000); }
        } catch (InterruptedException ignored) {}
    }
}
