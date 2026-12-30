package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What was chosen in the terminal menu and the panel cannot know by looking at the server (28/12/2026): the menu's
 * language, that MySQL is not wanted here, that the server's clock is kept by something else. A file of "name=value"
 * lines, root's only. The same class in both panels.
 */
public final class MenuChoices {

    private static final Logger LOGGER = Logger.getLogger(MenuChoices.class.getName());

    /** The menu's language, one of the panel's. */
    public static final String LANGUAGE = "language";
    /** "no" when MySQL was left out of the installation. */
    public static final String MYSQL = "mysql";
    /** "done" once the menu's first step was gone through, whatever was chosen in it. */
    public static final String TIME = "time";

    static Path file = Path.of(RcService.DATA_DIR, "menu-choices");

    private MenuChoices() {}

    /** The choice, or "" when there is none (or the file cannot be read: the menu asks again). */
    public static synchronized String get(String name) { return read().getProperty(name, "").strip(); }

    public static synchronized void set(String name, String value) {
        Properties all = read();
        if (value.equals(all.getProperty(name))) return;
        all.setProperty(name, value);
        StringBuilder text = new StringBuilder("# " + Product.WRITTEN + ": the choices made in the terminal menu.\n");
        new TreeMap<>(all).forEach((k, v) -> text.append(k).append('=').append(v).append('\n'));
        try {
            Files.createDirectories(file.getParent());
            AtomicReplace.text(file, text.toString(), "rw-------");
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The menu's choice was not written: " + name, e);
        }
    }

    private static Properties read() {
        Properties p = new Properties();
        try {
            if (Files.isRegularFile(file)) p.load(new StringReader(Files.readString(file)));
        } catch (IOException | IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, "The menu's choices cannot be read: " + file, e);
        }
        return p;
    }
}
