package org.daemoxcp.web.db;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/** For the tests of what starts MySQL's programs: a socket of the test's own in place of MySQL's (MysqlLocal), nobody answering behind it. */
public final class ListeningSocket implements AutoCloseable {
    private final ServerSocketChannel server;
    private final Path file, before = MysqlLocal.socketOverride;
    private final String user = MysqlLocal.expectedUser;

    public ListeningSocket(Path file) throws Exception {
        this.file = file;
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(file));
        MysqlLocal.socketOverride = file;
        MysqlLocal.expectedUser = System.getProperty("user.name");
    }

    @Override
    public void close() throws Exception {
        MysqlLocal.socketOverride = before;
        MysqlLocal.expectedUser = user;
        server.close();
        Files.deleteIfExists(file);
    }
}
