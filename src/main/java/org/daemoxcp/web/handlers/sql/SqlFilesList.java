package org.daemoxcp.web.handlers.sql;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.security.SafeNames;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The .sql files in the import folder (GET), newest first: the regular files whose name the import accepts
 * (SafeNames.fileName), never a link. The folder is said, for who puts files in it; a file by its name only.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md: until 06/12/2026 each file's whole path was in the answer, the folder was
 * made (open to everyone) when it was not there, a link was listed and followed, another method was refused in English
 * without the methods allowed, and an exception's text went on the page.
 */
public class SqlFilesList implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(SqlFilesList.class.getName());

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            Path dir = Path.of(SqlJobs.getSqlImportsDir());
            ExchangeHelpers.json(exchange, 200, new JSONObject().put("success", true)
                    .put("directory", dir.toAbsolutePath().toString()).put("files", list(dir, ".sql")));
        }, "GET");
    }

    /**
     * The regular files of {@code dir} ending with {@code suffix} (in any case) whose name is a file name, newest first;
     * empty when the folder is not there or not a folder. Never a link, never followed.
     */
    static JSONArray list(Path dir, String... suffixes) throws IOException {
        JSONArray files = new JSONArray();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return files;
        List<Object[]> found = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String name = p.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (!SafeNames.fileName(name) || Stream.of(suffixes).noneMatch(lower::endsWith)) continue;
                BasicFileAttributes a;
                try {
                    a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException gone) {
                    continue;
                }
                if (a.isRegularFile()) found.add(new Object[] { name, a.size(), a.lastModifiedTime().toMillis() });
            }
        }
        found.sort(Comparator.comparingLong((Object[] f) -> (Long) f[2]).reversed());
        for (Object[] f : found) {
            long size = (Long) f[1], modified = (Long) f[2];
            files.put(new JSONObject().put("name", f[0]).put("size", size).put("sizeHuman", humanReadableSize(size))
                    .put("lastModified", modified));   // the page writes it in the panel's language (panelDateTime)
        }
        return files;
    }

    static String humanReadableSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.2f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
