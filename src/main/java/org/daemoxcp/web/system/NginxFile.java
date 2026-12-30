package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A file of nginx's put in its place: nginx looks at the whole configuration with it, and one it refuses is put back as it was. */
final class NginxFile {

    private NginxFile() {}

    /** Null when nginx took it, otherwise why not. A null text takes the file away. nginx reloads it, or reads it at its next start. */
    static synchronized String put(Path file, String text) throws IOException {
        String before = Files.isRegularFile(file) ? FileText.read(file) : null;
        write(file, text);
        VirtualHost.Outcome test = VirtualHost.nginx.probe();
        if (!test.ok()) {
            write(file, before);
            String[] lines = test.output() == null ? new String[0] : test.output().strip().split("\n");
            return "nginx -t did not pass, put back as it was: " + (lines.length > 0 ? lines[lines.length - 1] : "");
        }
        VirtualHost.nginx.reload();
        return null;
    }

    private static void write(Path file, String text) throws IOException {
        if (text == null) Files.deleteIfExists(file);
        else AtomicReplace.textKeepingRights(file, text, "rw-r--r--");
    }
}
