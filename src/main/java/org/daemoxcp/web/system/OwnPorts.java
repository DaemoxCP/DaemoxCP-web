package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.Shell;

import java.time.Duration;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/**
 * The ports this server's own programs answer on: the panel cannot have one of them. Asked when the port is chosen, in
 * menu option 2: until 26/12/2026 any number from 1 to 65535 was taken, and a panel put on MySQL's port, or below 1024,
 * did not start. The same in DaemoxCP Mail.
 */
public final class OwnPorts {

    private OwnPorts() {}

    /** Kept for them whether they run now or not: they are installed after the port is chosen. */
    private static final Map<Integer, String> PROGRAMS = Map.of(3306, "MySQL", 33060, "MySQL", 9092, "Kafka", 9093, "Kafka",
            8083, "Kafka Connect");

    /** A port as it is written in the configuration or typed: -1 if it is not one. */
    public static int number(String s) {
        if (s == null || !s.strip().matches("[0-9]{1,5}")) return -1;
        int p = Integer.parseInt(s.strip());
        return p >= 1 && p <= 65535 ? p : -1;
    }

    /**
     * What is wrong with a port for the panel, or null. The one it has already is not asked again: it is there and works.
     *
     * @param port     the port typed, already a number from 1 to 65535
     * @param saved    the one it has now, or -1
     * @param listener the program that listens on a port now, or null ({@link #listening})
     */
    public static String problem(int port, int saved, IntFunction<String> listener) {
        if (port == saved) return null;
        // Below it only root may listen, and the panel's part that answers the browsers is not root.
        if (port < PanelSeparation.LOWEST_PORT) return I18n.tr("console.cfg.portRange");
        String program = program(port);
        if (program == null) program = listener.apply(port);
        // Itself, still running on the port it had before the last change.
        if (program == null || program.equals("java")) return null;
        return I18n.tr("console.port.taken", Map.of("port", String.valueOf(port), "program", program, "free", free()));
    }

    private static String program(int port) {
        return port >= FtpJail.DATA_FROM && port <= FtpJail.DATA_TO ? "FTP" : PROGRAMS.get(port);
    }

    /** The program that listens on a port now, whoever runs it, or null. */
    public static String listening(int port) {
        for (String l : Shell.run(Duration.ofSeconds(15), "sockstat", "-46l", "-P", "tcp", "-p", String.valueOf(port)).outputTrim().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 6 && !"USER".equals(f[0]) && f[5].endsWith(":" + port)) return f[1];
        }
        return null;
    }

    /** The ports to propose: Cloudflare's HTTPS ones the panel can have. Not 443, which is nginx's and only root's. */
    static String free() {
        return OutsideCheck.HTTPS_PORTS.stream().filter(p -> p >= PanelSeparation.LOWEST_PORT && program(p) == null)
                .map(String::valueOf).collect(Collectors.joining(", "));
    }
}
