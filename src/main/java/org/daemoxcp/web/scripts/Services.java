package org.daemoxcp.web.scripts;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

public class Services {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(Services.class.getName());
    private String data;
    public boolean written = false;

    /**
     * The Home's services and nothing else (ServiceAction.OFFERED, ServiceStatus): NGINX (1) and PHP-FPM (2) start 1,
     * restart 2, reload 3, stop 4, status 5; MySQL (3) start 1, restart 2, stop 3, status 4. "completed" when the
     * service did it, "failed" otherwise. Until 06/12/2026 it also flushed MySQL's tables, status, privileges, logs and
     * hosts with MySQL's root password, given in its environment for every action, and started, stopped and listed
     * Kafka's: no page asked for any of them. A number that is no service's has no pair in the second case, which refuses
     * it ("failed", nothing run): the first case only names (until 06/12/2026 it refused too, a line no test could tell).
     */
    public Services() {
        this.data = "#!/bin/sh\n\n" +
                "if [ $# -ne 2 ]; then\n" +
                "    echo \"failed\"\n" +
                "    exit 1\n" +
                "fi\n\n" +
                "case \"$1\" in\n" +
                "    1) name=nginx ;;\n" +
                "    2) name=php_fpm ;;\n" +
                "    3) name=mysql-server ;;\n" +
                "esac\n\n" +
                "case \"$1:$2\" in\n" +
                "    1:1|2:1|3:1) verb=start ;;\n" +
                "    1:2|2:2|3:2) verb=restart ;;\n" +
                "    1:3|2:3) verb=reload ;;\n" +
                "    1:4|2:4|3:3) verb=stop ;;\n" +
                "    1:5|2:5|3:4) verb=status ;;\n" +
                "    *) echo \"failed\"; exit 1 ;;\n" +
                "esac\n\n" +
                "if service \"$name\" \"$verb\" > /dev/null 2>&1; then\n" +
                "    echo \"completed\"\n" +
                "else\n" +
                "    echo \"failed\"\n" +
                "    exit 1\n" +
                "fi\n";

    }

    public String getScriptContent() {
        return this.data;
    }

    public void write_file() {
        try {
            // Get the JAR file directory
            String jarDir = getJarDirectory();
            String directoryName = jarDir + "/install_scripts";
            String fileName = directoryName + "/service_manager.sh";
            Path directoryPath = Paths.get(directoryName);
            Path filePath = Paths.get(fileName);

            // Create the directory if it doesn't exist
            Files.createDirectories(directoryPath);

            // Write the content to the file (overwriting if it exists)
            Files.writeString(filePath, this.data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            // Set execute permissions for the owner
            filePath.toFile().setExecutable(true, true);
            this.written = true;
        } catch (IOException | URISyntaxException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "An error occurred while writing the file: " + e.getMessage(), e);
        }
    }

    private String getJarDirectory() throws URISyntaxException {
        String jarPath = Services.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
        return new File(jarPath).getParent();
    }
}