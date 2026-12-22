package org.daemoxcp.web.db;

import com.mysql.cj.callback.MysqlCallbackHandler;
import com.mysql.cj.exceptions.CJException;
import com.mysql.cj.exceptions.ExceptionFactory;
import com.mysql.cj.exceptions.UnableToConnectException;
import com.mysql.cj.protocol.AuthenticationPlugin;
import com.mysql.cj.protocol.Protocol;
import com.mysql.cj.protocol.Security;
import com.mysql.cj.protocol.a.NativeConstants;
import com.mysql.cj.protocol.a.NativePacketPayload;
import com.mysql.cj.util.StringUtils;

import java.io.IOException;
import java.security.DigestException;
import java.util.Arrays;
import java.util.List;

/**
 * caching_sha2_password as MySQL's own programs speak it on MySQL's Unix socket: for the panel's connections through
 * MysqlLocal and no others (MysqlLocal.url names this class, and Connector/J then uses it in place of its own).
 *
 * <p>MySQL keeps a cache of the accounts' password hashes. With the hash in the cache (fast authentication) a scramble of
 * the password is enough, and Connector/J does that well. Without it (after MySQL starts, after FLUSH PRIVILEGES, after a
 * change to the account) MySQL needs the password itself (full authentication). On a connection it counts as secure, and
 * a Unix socket is one, MySQL waits for it in clear, as the mysql program sends it. Connector/J sends it in clear only over
 * TLS: on anything else it first asks for the server's RSA key, and MySQL, on a socket, takes that request (the single
 * byte 2) for the password. Root was refused ("Access denied ... using password: YES") until something else, such as the
 * mysql program, logged in as root and filled the cache again. Found by the browser flows on 05/12/2026, after F17 moved
 * the panel to the socket.
 *
 * <p>Here full authentication sends the password in clear, ended by a zero byte, as MySQL's client library does on a
 * socket. It does so only on the socket MysqlLocal opened, whose listener the kernel said is MySQL's user
 * (MysqlSocketFactory, MysqlLocal.open). On any other connection this class refuses before anything about the password
 * leaves, the scramble included.
 */
public final class MysqlSocketPassword implements AuthenticationPlugin<NativePacketPayload> {

    /** The name MySQL gives the method; Connector/J looks plugins up by it. */
    public static final String NAME = "caching_sha2_password";

    /** MySQL's answer to the scramble: the hash was in the cache and matched. */
    static final int FAST_AUTH_OK = 3;
    /** MySQL's answer to the scramble: no hash in the cache, send the password. */
    static final int FULL_AUTH = 4;

    /**
     * How many times the password went to MySQL itself, in this process: only when MySQL's cache lacked its hash (or the
     * scramble did not match it, which MySQL answers the same way). MysqlLocalTest checks it.
     */
    static final java.util.concurrent.atomic.AtomicInteger FULL_AUTHENTICATIONS = new java.util.concurrent.atomic.AtomicInteger();

    private enum Stage { SCRAMBLE, RESULT, DONE }

    private Protocol<NativePacketPayload> protocol;
    private String password;
    private Stage stage = Stage.SCRAMBLE;

    public MysqlSocketPassword() {}

    @Override public void init(Protocol<NativePacketPayload> protocol) { this.protocol = protocol; }

    @Override public void init(Protocol<NativePacketPayload> protocol, MysqlCallbackHandler callbackHandler) { this.protocol = protocol; }

    @Override public void reset() { stage = Stage.SCRAMBLE; }

    @Override public void destroy() {
        reset();
        password = null;
    }

    @Override public String getProtocolPluginName() { return NAME; }

    /** The socket is secure transport for MySQL; it is not TLS, which is what Connector/J would check this against. */
    @Override public boolean requiresConfidentiality() { return false; }

    @Override public boolean isReusable() { return true; }

    @Override public void setAuthenticationParameters(String user, String password) { this.password = password; }

    @Override
    public boolean nextAuthenticationStep(NativePacketPayload fromServer, List<NativePacketPayload> toServer) {
        toServer.clear();
        if (password == null || password.isEmpty() || fromServer == null) {
            // No password: an empty answer, as Connector/J's own plugin gives.
            toServer.add(new NativePacketPayload(new byte[]{0}));
            return true;
        }
        if (!onCheckedSocket())
            throw ExceptionFactory.createException(UnableToConnectException.class,
                    "caching_sha2_password: the password goes only to MySQL's own socket, checked by MysqlLocal", protocol.getExceptionInterceptor());
        switch (stage) {
            case SCRAMBLE -> {
                byte[] seed = fromServer.readBytes(NativeConstants.StringSelfDataType.STRING_TERM);
                try {
                    toServer.add(new NativePacketPayload(Security.scrambleCachingSha2(passwordBytes(), seed)));
                } catch (DigestException e) {
                    throw ExceptionFactory.createException(CJException.class, "caching_sha2_password: " + e.getMessage(), e, protocol.getExceptionInterceptor());
                }
                stage = Stage.RESULT;
            }
            case RESULT -> {
                int answer = fromServer.readBytes(NativeConstants.StringLengthDataType.STRING_FIXED, 1)[0];
                if (answer == FAST_AUTH_OK) {
                    // MySQL sends its OK next; nothing to answer.
                    stage = Stage.DONE;
                } else if (answer == FULL_AUTH) {
                    byte[] p = passwordBytes();
                    toServer.add(new NativePacketPayload(Arrays.copyOf(p, p.length + 1)));
                    Arrays.fill(p, (byte) 0);
                    FULL_AUTHENTICATIONS.incrementAndGet();
                    stage = Stage.DONE;
                } else {
                    throw ExceptionFactory.createException("caching_sha2_password: unknown answer after the scramble: " + answer, protocol.getExceptionInterceptor());
                }
            }
            case DONE -> throw ExceptionFactory.createException("caching_sha2_password: MySQL asked for more after the password", protocol.getExceptionInterceptor());
        }
        return true;
    }

    private byte[] passwordBytes() {
        return StringUtils.getBytes(password, protocol.getServerSession().getCharsetSettings().getPasswordCharacterEncoding());
    }

    /** The connection's socket is the one MysqlSocketFactory made, after MysqlLocal checked who listens. */
    private boolean onCheckedSocket() {
        try {
            return protocol.getSocketConnection().getMysqlSocket() instanceof MysqlSocketFactory.ChannelSocket;
        } catch (IOException e) {
            return false;
        }
    }
}
