package org.daemoxcp.web.webserver;

import java.nio.file.Path;

/**
 * A complete, well-formed operation sent to the root part's socket by whoever runs it, for
 * tests/separation-service-test.sh: as root it must get no answer (only the web part's user may talk to the root part),
 * as daemoxcp_web it must get the configuration.
 *
 *   java -cp "tests:daemoxcp-web.jar" org.daemoxcp.web.webserver.SocketProbe /var/run/daemoxcp-web/root.sock
 */
public class SocketProbe {
    public static void main(String[] args) {
        try {
            org.json.JSONObject o = RootChannel.operation(Path.of(args[0]), "/op/web-config", null);
            System.out.println(o.has("cookie_name") ? "answered" : "answered without the configuration");
        } catch (Exception e) {
            System.out.println("no answer");
        }
    }
}
