package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * The jail the FTP server is closed in, and what is in it.
 *
 * <p>An FTP server reads commands from anybody, as root, before any password: it must not be the server's root. Its jail has
 * the program, the libraries it needs and syslogd: no shell, no other program, no package. The jail's root is a read-only
 * mount (nosuid) of a folder only the server's root writes; the sites are in it one by one, only those that have an FTP user,
 * only their public_html, noexec, nosuid and nosymfollow.
 *
 * <p>The programs are copies of the server's own, made again when those change (an update of pkg or of FreeBSD): the
 * jail is never updated by itself, and never behind the server.
 */
public final class FtpJail {

    private FtpJail() {}

    static final String NAME = "daemoxcp_ftp";
    /** Where the sites' public_html are in the jail. */
    static final String SITES = "/sites";
    /**
     * The ports: commands, and the data of passive transfers. Below 10000, where FreeBSD's temporary ports begin, so no
     * connection takes one by chance. A site's program could on purpose (any user may listen there): pf lets the data's
     * ports in only for the users of the sites that have FTP.
     */
    public static final int PORT = 21, DATA_FROM = 2100, DATA_TO = 2199;

    static Path base = Path.of("/usr/local/daemoxcp_ftp");
    /** The jail's files as they are written ({@code tree}), and where they are mounted for it ({@code root}). */
    static Path tree() { return base.resolve("tree"); }
    static Path root() { return base.resolve("root"); }
    /** Its configuration, its certificate, the list {@link FtpSignIn} reads: root's, the list readable by that program's group. */
    static Path conf = Path.of("/usr/local/etc/daemoxcp-ftp");
    static Path run = Path.of("/var/run/daemoxcp-ftp");
    static Path logs = Path.of("/var/log/daemoxcp-ftp");

    static final String SERVER = "/usr/local/sbin/pure-ftpd", SYSLOGD = "/usr/sbin/syslogd", LOADER = "/libexec/ld-elf.so.1";
    static final List<String> PROGRAMS = List.of(SERVER, SYSLOGD);

    // ---------- its configuration ----------

    /** The jail's configuration, apart from /etc/jail.conf.d: its own service starts it, not the server's "jail" one. Pure. */
    static String jailConf() {
        return "# Written by " + Product.NAME + ": the FTP server of the sites.\n"
                + NAME + " {\n"
                + "    path = \"" + root() + "\";\n"
                + "    host.hostname = \"ftp\";\n"
                + "    ip4 = inherit;\n"
                + "    ip6 = inherit;\n"
                + "    mount.fstab = \"" + conf.resolve("fstab") + "\";\n"
                + "    mount.devfs;\n"
                + "    devfs_ruleset = 4;\n"
                + "    enforce_statfs = 2;\n"
                + "    children.max = 0;\n"
                + "    securelevel = 3;\n"
                + "    exec.clean;\n"
                + "    exec.start = \"" + SYSLOGD + " -ss\";\n"
                + "    exec.start += \"" + SERVER + " /etc/pure-ftpd.conf\";\n"
                + "    persist;\n"
                + "}\n";
    }

    /** Where a site is in the jail's root, on the server. Pure. */
    static Path siteMount(String site) { return root().resolve(SITES.substring(1)).resolve(site); }

    /** A site's folder on the server that is mounted there. */
    static Path siteFolder(String site) { return SiteUser.sites.resolve(site).resolve("public_html"); }

    /**
     * Nothing run from a site, and no symbolic link of a site's followed: FreeBSD's package of pure-ftpd is built with
     * "virtual chroot", which goes through a link that leads out of the user's folder (measured, 24/12/2026: the jail's
     * own passwd was read that way). Here the kernel refuses every link, as the panel's file manager does.
     */
    static final String SITE_OPTIONS = "nosuid,noexec,nosymfollow";

    /** The jail's mounts, in the order they are made. Pure. */
    static String fstab(Collection<String> sites) {
        StringBuilder b = new StringBuilder("# Written by " + Product.NAME + ": the mounts of the FTP server's jail.\n");
        b.append(tree()).append(' ').append(root()).append(" nullfs ro,nosuid 0 0\n");
        // Its own running files, then the socket of the program that says who enters: read-only, it can only ask.
        b.append(run.resolve("jail")).append(' ').append(root()).append("/var/run nullfs rw,nosuid,noexec 0 0\n");
        b.append(run.resolve("sign-in")).append(' ').append(root()).append("/var/sign-in nullfs ro,nosuid,noexec 0 0\n");
        b.append(logs.resolve("jail")).append(' ').append(root()).append("/var/log nullfs rw,nosuid,noexec 0 0\n");
        for (String s : new TreeSet<>(sites))
            b.append(siteFolder(s)).append(' ').append(siteMount(s)).append(" nullfs rw,").append(SITE_OPTIONS).append(" 0 0\n");
        return b.toString();
    }

    /**
     * pure-ftpd's configuration. {@code passiveAddress}: the server's IPv4 address as others see it when no interface has it
     * (a provider that translates addresses), or null. Pure.
     */
    static String serverConf(String passiveAddress) {
        List<String> l = new ArrayList<>(List.of(
                "# Written by " + Product.NAME + ". What you change here stays; service " + NAME + " restart reads it.",
                "# Only encrypted, the commands and the files: a client that does not ask for TLS is refused before its password.",
                "TLS 3",
                "CertFile /etc/ftp.pem",
                "# Who enters is said by " + Product.NAME + "'s own program (FtpSignIn): name, password and address.",
                "ExtAuth /var/sign-in/socket",
                "NoAnonymous yes",
                "MinUID 1000",
                "# Everybody closed in the folder of their site.",
                "ChrootEveryone yes",
                "# What is uploaded: files 640, folders 750, whatever the client asks; the group is the folder's, so nginx reads it.",
                "Umask 137:027",
                "NoChmod yes",
                "# A file sent again takes the place of the old one when it is whole, never half of it.",
                "NoTruncate yes",
                "Daemonize yes",
                "MaxClientsNumber 50",
                "MaxClientsPerIP 8",
                "MaxIdleTime 15",
                "# Nothing more is taken with the disk almost full: the sites, MySQL and the panel need what is left.",
                "MaxDiskUsage 95",
                "LimitRecursion 10000 20",
                "PassivePortRange " + DATA_FROM + " " + DATA_TO,
                "AllowUserFXP no",
                "DontResolve yes",
                "SyslogFacility ftp"));
        if (passiveAddress != null) l.add("ForcePassiveIP " + passiveAddress);
        return String.join("\n", l) + "\n";
    }

    /** The users the jail knows: root, and the one pure-ftpd takes for its half that has no rights. Pure. */
    static String masterPasswd(int ftpUid) {
        return "root:*:0:0::0:0:root:/:/usr/sbin/nologin\n_pure-ftpd:*:" + ftpUid + ":" + ftpUid + "::0:0:pure-ftpd:/var/empty:/usr/sbin/nologin\n";
    }

    static String group(int ftpUid) {
        return "wheel:*:0:\n_pure-ftpd:*:" + ftpUid + ":\n";
    }

    // ---------- its files ----------

    /** Commands, through one door the tests replace. */
    interface Runner { Shell.Result run(Duration timeout, String... cmd); }
    static Runner runner = Shell::run;

    /** The files a program needs, the program first: what ldd(1) names, and the loader. */
    static List<String> filesOf(String program) throws IOException {
        Shell.Result r = runner.run(Duration.ofSeconds(20), "/usr/bin/ldd", "-f", "%p\\n", program);
        List<String> out = new ArrayList<>(List.of(program));
        for (String l : r.output().split("\n")) {
            String f = l.trim();
            if (f.isEmpty() || f.startsWith("[")) continue;
            if (!f.matches("/[A-Za-z0-9/._+-]+") || f.contains("..")) throw new IOException("a library of " + program + " was not found: " + f);
            out.add(f);
        }
        if (!r.success() || out.size() < 2) throw new IOException("the libraries of " + program + " could not be read");
        return out;
    }

    /** Every file of the server's that is in the jail. */
    static Collection<String> copied() throws IOException {
        TreeSet<String> all = new TreeSet<>(List.of(LOADER));
        for (String p : PROGRAMS) all.addAll(filesOf(p));
        return all;
    }

    /**
     * Where a file of the server's is in the jail: the same place, but the packages' libraries, which go beside the
     * system's. The loader looks there by itself; for /usr/local/lib it would need ldconfig(8) run at every start. Pure.
     */
    static String inside(String file) {
        return file.startsWith("/usr/local/lib/") ? "usr/lib/" + file.substring(file.lastIndexOf('/') + 1) : file.substring(1);
    }

    /** The jail's own small files, by their place in it: written at the making, compared once a day. Pure. */
    static java.util.Map<String, String> texts(String passiveAddress, int ftpUid) {
        return java.util.Map.of(
                // Who enters, what is sent and what goes wrong; not each connection (info): whoever only knocks would fill the disk.
                "etc/syslog.conf", "ftp.notice\t/var/log/ftp.log\n",
                // syslogd does not start without the number of its own port, even when it opens none (-ss).
                "etc/services", "syslog\t514/udp\n",
                "etc/pure-ftpd.conf", serverConf(passiveAddress),
                "etc/group", group(ftpUid));
    }

    /**
     * Whether what is in the jail is what it would be made of now: the programs (false after an update of pkg or of
     * FreeBSD), its small files, the certificate in use.
     */
    static boolean current(Path tree, Path pem, String passiveAddress, int ftpUid) {
        try {
            for (Redrawn.File f : files(tree, passiveAddress, ftpUid)) if (!java.util.Objects.equals(f.now().get(), Redrawn.next(f))) return false;
            if (Files.mismatch(pem, tree.resolve("etc/ftp.pem")) != -1) return false;
            for (String f : copied()) {
                Path mine = tree.resolve(inside(f));
                if (!Files.isRegularFile(mine, LinkOption.NOFOLLOW_LINKS) || Files.mismatch(Path.of(f), mine) != -1) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** The jail's own texts, as files that are drawn again: what is changed in them by hand goes into the next folder too. */
    static List<Redrawn.File> files(Path tree, String passiveAddress, int ftpUid) {
        List<Redrawn.File> out = new ArrayList<>();
        for (var t : new java.util.TreeMap<>(texts(passiveAddress, ftpUid)).entrySet()) {
            Path f = tree.resolve(t.getKey());
            out.add(new Redrawn.File("ftp-files:" + f.getFileName(), f.toString(), null, () -> JailFiles.isFile(tree, f) ? JailFiles.read(tree, f) : null, t::getValue, text -> {
                JailFiles.replace(tree, f, text, "rw-r--r--");
                return true;
            }));
        }
        return out;
    }

    private static void folder(Path p, String mode) throws IOException {
        Files.createDirectories(p);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    private static void file(Path p, String text, String mode) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
    }

    /** The jail's files, whole, in a new folder. The sites' folders are only where they will be mounted. */
    static void build(Path tree, Collection<String> sites, String pem, String passiveAddress, int ftpUid) throws IOException {
        folder(tree, "rwxr-xr-x");
        for (String d : List.of("dev", "etc", "var", "var/run", "var/log", "var/sign-in", "var/empty", "sites", "tmp")) folder(tree.resolve(d), "rwxr-xr-x");
        for (String f : copied()) {
            Path to = tree.resolve(inside(f));
            Files.createDirectories(to.getParent());
            Files.copy(Path.of(f), to);
            Files.setPosixFilePermissions(to, PosixFilePermissions.fromString("r-xr-xr-x"));
        }
        if (Files.isReadable(Path.of("/etc/localtime"))) Files.copy(Path.of("/etc/localtime"), tree.resolve("etc/localtime"));
        for (Redrawn.File f : files(tree(), passiveAddress, ftpUid))
            try {
                file(tree.resolve(tree().relativize(Path.of(f.where()))), Redrawn.next(f), "rw-r--r--");
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
        file(tree.resolve("etc/master.passwd"), masterPasswd(ftpUid), "rw-------");
        if (!runner.run(Duration.ofSeconds(20), "/usr/sbin/pwd_mkdb", "-p", "-d", tree.resolve("etc").toString(), tree.resolve("etc/master.passwd").toString()).success())
            throw new IOException("the jail's users could not be written");
        // The key: root's alone, written with its rights from the first byte.
        Path key = tree.resolve("etc/ftp.pem");
        Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(key, pem);
        for (String s : sites) folder(tree.resolve(SITES.substring(1)).resolve(s), "rwxr-xr-x");
    }

    // ---------- its service ----------

    /** Memory for {@link FtpSignIn}: it answers one short question at a time. */
    static final String JAVA_OPTIONS = "-Xms8m -Xmx32m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m";

    /**
     * The rc.d script: the program that says who enters, as its own user, then the jail; at the stop the contrary, and no
     * mount left behind (a jail just stopped may hold its root for a while: the mounts are then taken down by force).
     * It works with the panel stopped. Pure.
     */
    static String rcScript(String java, String jar) {
        return """
                #!/bin/sh
                #
                # PROVIDE: @NAME@
                # REQUIRE: LOGIN
                # KEYWORD: shutdown
                #
                # @WRITTEN@: FTP for the sites. The panel turns it on and off (its FTP users page).

                . /etc/rc.subr

                name=@NAME@
                rcvar=@NAME@_enable
                load_rc_config $name
                : ${@NAME@_enable:="NO"}

                conf='@CONF@'
                run='@RUN@'
                logs='@LOGS@'
                root='@ROOT@'
                tree='@TREE@'

                start_cmd=ftp_start
                stop_cmd=ftp_stop
                status_cmd=ftp_status

                ftp_jail()
                {
                	/usr/sbin/jls -j $name jid >/dev/null 2>&1
                }

                # The program that says who enters: running, with the pid its supervisor wrote.
                ftp_signin()
                {
                	[ -f "$run/sign-in.pid" ] && [ "$(/bin/ps -o user= -p "$(cat "$run/sign-in.pid")" 2>/dev/null | tr -d ' ')" = @USER@ ]
                }

                ftp_unmount()
                {
                	/sbin/mount -p | /usr/bin/awk -v r="$root" '$2 == r || index($2, r "/") == 1 { print $2 }' | /usr/bin/tail -r |
                	while read -r at; do
                		/sbin/umount "$at" 2>/dev/null || /sbin/umount -f "$at"
                	done
                }

                ftp_start()
                {
                	if ftp_jail; then
                		echo "$name: already running"
                		return 0
                	fi
                	ftp_unmount
                	# The server's time zone as it is now: the hours of the files in the lists, and of the jail's log.
                	if [ -f /etc/localtime ]; then
                		/usr/bin/install -m 644 -o root -g wheel /etc/localtime "$tree/etc/localtime"
                	else
                		/bin/rm -f "$tree/etc/localtime"
                	fi
                	# The jail writes there: made again each time, or a link left by it would be followed here, as root.
                	/bin/rm -rf "$run/jail"
                	[ ! -L "$logs/jail/ftp.log" ] || /bin/rm -f "$logs/jail/ftp.log"
                	/usr/bin/install -d -m 755 -o root -g wheel "$run" "$run/jail" "$run/jail/pure-ftpd" || return 1
                	/usr/bin/install -d -m 700 -o @USER@ -g @USER@ "$run/sign-in" || return 1
                	/usr/bin/install -d -m 750 -o root -g @USER@ "$logs" || return 1
                	/usr/bin/install -d -m 700 -o root -g wheel "$logs/jail" || return 1
                	[ -f "$logs/sign-in.log" ] || /usr/bin/install -m 640 -o @USER@ -g @USER@ /dev/null "$logs/sign-in.log" || return 1
                	[ -f "$logs/jail/ftp.log" ] || /usr/bin/install -m 600 -o root -g wheel /dev/null "$logs/jail/ftp.log" || return 1
                	if ! ftp_signin; then
                		/usr/sbin/daemon -f -R 5 -u @USER@ -P "$run/sign-in.supervisor.pid" -p "$run/sign-in.pid" -t "$name sign-in" \\
                			'@JAVA@' @OPTIONS@ -cp '@JAR@' @MAIN@ "$conf/sign-in.json" "$run/sign-in/socket" "$logs/sign-in.log" || return 1
                		# What it was started from: after an update of the panel or of Java the panel starts it again.
                		/usr/bin/stat -L -f '%i %z %m' '@JAR@' '@JAVA@' > "$run/sign-in.from"
                	fi
                	# The jail only once somebody answers: until then every sign-in would wait, then be refused.
                	n=0
                	while [ ! -S "$run/sign-in/socket" ] && [ $n -lt 100 ]; do
                		/bin/sleep 0.2
                		n=$((n + 1))
                	done
                	if /usr/sbin/jail -q -f "$conf/jail.conf" -c $name; then
                		echo "$name: started"
                		return 0
                	fi
                	echo "$name: NOT started"
                	ftp_stop
                	return 1
                }

                ftp_stop()
                {
                	if ftp_jail; then
                		/usr/sbin/jail -q -f "$conf/jail.conf" -r $name || /usr/sbin/jail -r $name
                	fi
                	ftp_unmount
                	if [ -f "$run/sign-in.supervisor.pid" ]; then
                		p=$(cat "$run/sign-in.supervisor.pid")
                		# Its supervisor, and nobody who took its number since.
                		if [ "$(/bin/ps -o comm= -p "$p" 2>/dev/null)" = daemon ]; then
                			kill "$p"
                			n=0
                			while kill -0 "$p" 2>/dev/null && [ $n -lt 50 ]; do
                				/bin/sleep 0.2
                				n=$((n + 1))
                			done
                		fi
                		rm -f "$run/sign-in.supervisor.pid" "$run/sign-in.pid" "$run/sign-in.from"
                	fi
                	rm -f "$run/sign-in/socket"
                	ftp_jail && return 1
                	echo "$name: stopped"
                	return 0
                }

                ftp_status()
                {
                	if ftp_jail && ftp_signin; then
                		echo "$name is running."
                		return 0
                	fi
                	echo "$name is not running."
                	return 1
                }

                run_rc_command "$1"
                """
                .replace("@NAME@", NAME).replace("@WRITTEN@", Product.WRITTEN).replace("@CONF@", conf.toString())
                .replace("@RUN@", run.toString()).replace("@LOGS@", logs.toString()).replace("@ROOT@", root().toString()).replace("@TREE@", tree().toString())
                .replace("@USER@", FtpSignIn.USER).replace("@JAVA@", java).replace("@OPTIONS@", JAVA_OPTIONS).replace("@JAR@", jar)
                .replace("@MAIN@", FtpSignIn.class.getName());
    }
}
