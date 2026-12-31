package org.daemoxcp.web.scripts;

import org.daemoxcp.web.util.LinkKept;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.*;

public class KafkaScript {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(KafkaScript.class.getName());
    private String data;
    public boolean written = false;

    // Kafka's ports and node id: a single node, broker and controller in one process (KRaft).
    private static final String KAFKA_PORT = "9092";
    private static final String CONTROLLER_PORT = "9093";
    private static final String KAFKA_CONNECT_PORT = "8083";
    private static final String NODE_ID = "1";

    public KafkaScript() {
        this.data = "#!/bin/sh\n"
                + "# Kafka (KRaft) + Debezium Installation for FreeBSD 15\n"
                + "# Native installation without Docker/VMs\n"
                + "#\n"
                + "# Metadata managed by KRaft: no external service, the controller lives in the\n"
                + "# same process as the broker (process.roles=broker,controller).\n"
                + "#\n"
                + "# It keeps the data and the connectors that are there: only KAFKA_RESET_DATA=1, which the panel sets\n"
                + "# after a backup for the move to KRaft and for the upgrade from Kafka 3 to 4, empties /var/db/kafka.\n"
                + "# It ends with an error when something did not work: the panel then does not record Kafka as installed.\n"
                + "# sysrc: its new file beside rc.conf, not in /tmp: with the power gone right after, rc.conf would be empty.\n"
                + LinkKept.SYSRC
                + "\n"
                + "set -e\n"
                + "\n"
                + "NODE_ID=\"" + NODE_ID + "\"\n"
                + "KAFKA_PORT=\"" + KAFKA_PORT + "\"\n"
                + "CONTROLLER_PORT=\"" + CONTROLLER_PORT + "\"\n"
                + "KAFKA_CONNECT_PORT=\"" + KAFKA_CONNECT_PORT + "\"\n"
                + """

                KAFKA_ETC="/usr/local/etc/kafka"
                KAFKA_BIN="/usr/local/share/java/kafka/bin"
                KAFKA_DATA="/var/db/kafka"
                KAFKA_LOG="/var/log/kafka"
                DEBEZIUM_DIR="/usr/local/share/kafka/plugins/debezium"

                echo "=== Kafka (KRaft) + Debezium Installation ==="
                echo "Native FreeBSD installation (no Docker)"
                echo ""

                # Check if running as root
                if [ "$(id -u)" -ne 0 ]; then
                    echo "Error: This script must be run as root"
                    exit 1
                fi

                # What is done in kafka's folders (/var/db/kafka, /var/log/kafka) is done as kafka, never as root (security
                # review 01/12/2026, F28, F67): the kafka user decides what names are in them, and a link or a folder it
                # swaps would send root's work (a format, a chown, a removal) to a file of root's. chroot -u drops to kafka
                # with no setuid program; env -i, before and after, so that nothing of root's environment (LD_PRELOAD...)
                # reaches either (RunAs).
                as_kafka() {
                    /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin LANG=C.UTF-8 /usr/sbin/chroot -u kafka -g kafka -G kafka / \\
                        /usr/bin/env -i PATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin LANG=C.UTF-8 \\
                        HOME=/usr/local/kafka LOG_DIR=/var/log/kafka "$@"
                }

                # ============================================================
                # [0/9] Stop the services; empty the data only when asked to
                # ============================================================
                echo "[0/9] Stopping the services..."

                # The services stop through their rc.d scripts, which wait for their own processes. Never
                # "pkill -f kafka": it killed every process with "kafka" in its command line, a site's PHP worker
                # using librdkafka too.
                service kafka_connect stop 2>/dev/null || true
                service kafka stop 2>/dev/null || true
                sleep 2

                if [ "${KAFKA_RESET_DATA:-0}" = "1" ]; then
                    # Only for the move to KRaft and the upgrade from Kafka 3 to 4, after the panel's backup: a new
                    # cluster does not accept the meta.properties of an earlier one. Topics, offsets and connectors go.
                    echo "Emptying ${KAFKA_DATA} (KAFKA_RESET_DATA=1: the panel saved a backup first)..."
                    # As kafka (F28, F67): everything in the folder, dot files too, the folder itself kept.
                    as_kafka /usr/bin/find "${KAFKA_DATA:?}" -mindepth 1 -delete 2>/dev/null || true
                    echo "Old data removed."
                else
                    echo "The data in ${KAFKA_DATA} and the connectors are kept."
                fi

                # ============================================================
                # [1/9] Install required packages
                # ============================================================
                echo "[1/9] Installing Kafka and librdkafka..."
                # The packages may be locked on purpose (pkg lock), so that an upgrade cannot
                # take the broker away. In that case pkg install fails and, with set -e, it
                # would abort the migration. Only what is really missing gets installed, unlocking
                # for the shortest time needed and putting the lock back right after.
                KAFKA_WAS_LOCKED=0
                if pkg lock -l 2>/dev/null | grep -q '^kafka'; then
                    KAFKA_WAS_LOCKED=1
                    echo "  kafka is locked: unlocking it temporarily for the installation"
                    pkg unlock -y kafka >/dev/null 2>&1 || true
                fi
                # The lock goes back however the script ends: with set -e a failed pkg install used to stop the script
                # before the line that put it back, and kafka stayed unlocked.
                # The folder of the plugin's download goes too: a step that fails used to leave it in /tmp.
                WORK=""
                relock() {
                    if [ -n "${WORK}" ]; then rm -rf "${WORK}"; fi
                    if [ "${KAFKA_WAS_LOCKED}" = "1" ] && ! pkg lock -l 2>/dev/null | grep -q '^kafka'; then
                        pkg lock -y kafka >/dev/null 2>&1 || true
                    fi
                }
                trap relock EXIT

                MISSING=""
                pkg info -e kafka      || MISSING="${MISSING} kafka"
                pkg info -e librdkafka || MISSING="${MISSING} librdkafka"
                if [ -n "${MISSING}" ]; then
                    echo "  installing:${MISSING}"
                    pkg install -F -y ${MISSING}
                fi
                # Before the package puts its files there: until 30/12/2026 they went into somebody's own linked folder.
                """ + org.daemoxcp.web.util.LinkTarget.shell("/usr/local/etc/kafka", "/usr/local/etc/kafka/server.properties", "/usr/local/etc/kafka/connect-distributed.properties") + """
                if [ -n "${MISSING}" ]; then
                    pkg install -y ${MISSING}
                else
                    echo "  kafka and librdkafka already installed, nothing to install"
                fi

                KAFKA_VERSION="$(pkg query %v kafka 2>/dev/null || true)"
                if [ -z "${KAFKA_VERSION}" ]; then
                    echo "ERROR: the kafka package is not installed: pkg's lines above say why."
                    exit 1
                fi
                KAFKA_MAJOR="$(echo "${KAFKA_VERSION}" | cut -d. -f1)"
                echo "Kafka package version: ${KAFKA_VERSION}"
                # KRaft as written below (kafka-storage.sh format --standalone, controller.quorum.bootstrap.servers)
                # needs Kafka 3.9 or later.
                if [ "${KAFKA_MAJOR:-0}" -lt 3 ] 2>/dev/null || { [ "${KAFKA_MAJOR}" = "3" ] && [ "$(echo "${KAFKA_VERSION}" | cut -d. -f2)" -lt 9 ] 2>/dev/null; }; then
                    echo "ERROR: Kafka ${KAFKA_VERSION} is older than 3.9, which KRaft as installed here needs. Update the package first."
                    exit 1
                fi

                # Debezium must match the Kafka Connect runtime it is loaded into:
                #   Kafka 3.x   -> Debezium 2.5.x (built against Connect 3.6)
                #   Kafka 4.0-4.2 -> Debezium 3.5.x (built against Connect 4.1.2)
                #   Kafka 4.3+  -> Debezium 3.6.x (built and tested against Connect 4.3.0)
                # Crossing the 3.x/4.x boundary does not work, and staying one minor version
                # behind on Connect is still a mismatch that can be avoided.
                KAFKA_MINOR="$(echo "${KAFKA_VERSION}" | cut -d. -f2)"
                case "${KAFKA_MAJOR}" in
                    4)
                        if [ "${KAFKA_MINOR:-0}" -ge 3 ] 2>/dev/null; then
                            DEBEZIUM_VERSION="3.6.1.Final"
                        else
                            DEBEZIUM_VERSION="3.5.2.Final"
                        fi
                        ;;
                    5|6|7|8|9) DEBEZIUM_VERSION="3.6.1.Final" ;;
                    *)         DEBEZIUM_VERSION="2.5.0.Final" ;;
                esac
                echo "Debezium version selected: ${DEBEZIUM_VERSION}"
                # The SHA-512 of each plugin archive, written here, so that what is unpacked as root is exactly the
                # archive published by Debezium on Maven Central (checked on 26/11/2026 against the .sha512 Maven
                # Central publishes for 3.6.1 and 3.5.2, and against its .sha1 for 2.5.0, which has no .sha512).
                case "${DEBEZIUM_VERSION}" in
                    3.6.1.Final) DEBEZIUM_SHA512="81d43014a1ba0f1dd650525ed23bec36caecc33e3368a95554ca8bd2cca82df9575f7f4c46c8c5fd45ea2e3ee85c20620e9f71f07ecc6b0354eea3bccf0653bd" ;;
                    3.5.2.Final) DEBEZIUM_SHA512="8b125b8be1cf481a325ea02d3f73f81c238e5429e4d4c5d733cbf773e194f4a262c3c1794f18b04229dee1790f8cc306c1f5d7a2d29dd48d865ca70722e9ba26" ;;
                    2.5.0.Final) DEBEZIUM_SHA512="dfd4aaaea8c1a062257c1f9c69311ca2da68e4430ee4feb05ac9074bde5c6998ee131c46a2fdd7c32bbcd6b179cbc7f4f1d8b128457052b89786f54817a1b7eb" ;;
                esac

                # Earlier versions of this panel overwrote the port's rc.d script with a
                # hand-written one, which broke Kafka Connect after every package update.
                # The package ships its own /usr/local/etc/rc.d/kafka_connect: restore it.
                if ! grep -q 'kafka_connect_standalone' /usr/local/etc/rc.d/kafka_connect 2>/dev/null; then
                    echo "Restoring the port's kafka_connect rc.d script..."
                    pkg install -f -y kafka
                fi

                # Put the lock back if there was one: the protection must not depend on remembering it.
                if [ "${KAFKA_WAS_LOCKED}" = "1" ]; then
                    echo "  putting the lock on kafka back"
                    relock
                fi

                # ============================================================
                # [2/9] Fix hostname resolution (required for Kafka Connect)
                # ============================================================
                echo "[2/9] Fixing hostname resolution..."
                CURRENT_HOSTNAME=$(hostname)
                # The lines added here are noted (root only): the panel's uninstall takes away exactly these, never a
                # line that was there before.
                HOSTS_ADDED="/var/db/daemoxcp-web/kafka-hosts-added"
                if ! grep -q "127.0.0.1.*${CURRENT_HOSTNAME}" /etc/hosts; then
                    echo "Adding ${CURRENT_HOSTNAME} to /etc/hosts"
                    echo "127.0.0.1 ${CURRENT_HOSTNAME}" >> /etc/hosts
                    ( umask 077; echo "127.0.0.1 ${CURRENT_HOSTNAME}" >> "${HOSTS_ADDED}" )
                fi
                if ! grep -q "::1.*${CURRENT_HOSTNAME}" /etc/hosts; then
                    echo "::1 ${CURRENT_HOSTNAME}" >> /etc/hosts
                    ( umask 077; echo "::1 ${CURRENT_HOSTNAME}" >> "${HOSTS_ADDED}" )
                fi

                # ============================================================
                # [3/9] Create data directories
                # ============================================================
                echo "[3/9] Creating data directories..."
                mkdir -p "${KAFKA_DATA}"
                mkdir -p "${KAFKA_LOG}"
                mkdir -p "${DEBEZIUM_DIR}"
                mkdir -p /var/run/kafka
                # kafka writes there: never chown -R, which acts on every hard link (a file of root's linked there
                # would become kafka's); folders, links themselves, files with one name. -execdir, not -exec (F28): the
                # chown runs inside the folder find entered, on the name alone, so a folder on the way that kafka swaps
                # for a link after find listed it does not send the chown somewhere else (-h covers only the last name).
                # The three folders themselves by their path: their parents are root's, so nobody else can swap them, and
                # FreeBSD's find runs -execdir for a starting point in the current folder, not in its parent (measured):
                # -mindepth 1 keeps it to what is inside them.
                chown -h -- kafka:kafka "${KAFKA_DATA}" "${KAFKA_LOG}" /var/run/kafka
                find "${KAFKA_DATA}" "${KAFKA_LOG}" /var/run/kafka -mindepth 1 '(' -type d -o -type l -o '(' -type f -links 1 ')' ')' -execdir chown -h -- kafka:kafka {} + 2>/dev/null || true
                # The topics hold the rows Debezium copies from the sites' databases: kafka's alone, whatever umask Kafka
                # runs with (rc gives it 022 at boot, and its segments are then 0644). ServiceDataFolders, at every start.
                chmod 700 "${KAFKA_DATA}" "${KAFKA_LOG}"

                # ============================================================
                # [4/9] Configure Kafka (KRaft: combined broker + controller)
                # ============================================================
                echo "[4/9] Configuring Kafka in KRaft mode..."
                # Kafka's authentication (only the panel and Kafka Connect, KafkaAuth): a reinstall puts the panel's
                # pieces back, with the users and their passwords (PLAIN: the users are in the configuration, so a new
                # cluster has them too). A first installation has none yet: the panel turns it on right after.
                AUTH_DIR="${KAFKA_ETC}/auth"
                AUTH=0
                if [ -f "${AUTH_DIR}/server-auth.properties" ]; then
                    AUTH=1
                fi
                # The files of before, with their rights (one holds the users' passwords): what was changed by hand is not lost.
                BEFORE=$(date -u +%Y%m%dT%H%M%SZ)
                for f in server.properties connect-distributed.properties; do
                    [ ! -f "${KAFKA_ETC}/${f}" ] || cp -p "${KAFKA_ETC}/${f}" "${KAFKA_ETC}/${f}.before-${BEFORE}"
                done
                sync
                cat > "${KAFKA_ETC}/server.properties" <<KAFKACONF
                # ============================================================
                # KRaft - single node, combined broker + controller.
                # ============================================================
                process.roles=broker,controller
                node.id=${NODE_ID}
                controller.quorum.bootstrap.servers=127.0.0.1:${CONTROLLER_PORT}
                controller.listener.names=CONTROLLER

                # Socket Server Settings
                listeners=PLAINTEXT://127.0.0.1:${KAFKA_PORT},CONTROLLER://127.0.0.1:${CONTROLLER_PORT}
                advertised.listeners=PLAINTEXT://127.0.0.1:${KAFKA_PORT}
                inter.broker.listener.name=PLAINTEXT
                listener.security.protocol.map=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT
                num.network.threads=3
                num.io.threads=8
                socket.send.buffer.bytes=102400
                socket.receive.buffer.bytes=102400
                socket.request.max.bytes=104857600

                # Log Basics
                log.dirs=${KAFKA_DATA}
                num.partitions=1
                num.recovery.threads.per.data.dir=1

                # Log Retention
                log.retention.hours=168
                log.retention.check.interval.ms=300000
                log.segment.bytes=1073741824

                # Group Coordinator Settings
                group.initial.rebalance.delay.ms=0

                # Single Broker Settings (REQUIRED for single node setup)
                offsets.topic.replication.factor=1
                transaction.state.log.replication.factor=1
                transaction.state.log.min.isr=1

                # Message Size Limits (for Debezium CDC with large rows)
                message.max.bytes=20971520
                replica.fetch.max.bytes=20971520
                KAFKACONF
                if [ "${AUTH}" = "1" ]; then
                    echo "" >> "${KAFKA_ETC}/server.properties"
                    cat "${AUTH_DIR}/server-auth.properties" >> "${KAFKA_ETC}/server.properties"
                    echo "  with the authentication: only the panel and Kafka Connect"
                fi
                # Passwords of the authentication can be in it: root and the kafka user only.
                chown root:kafka "${KAFKA_ETC}/server.properties"
                chmod 640 "${KAFKA_ETC}/server.properties"

                # ============================================================
                # [5/9] Format the KRaft metadata log
                # ============================================================
                # KRaft keeps cluster metadata in the log dir and REQUIRES an explicit
                # format step. The FreeBSD rc.d script does not do it: without this the
                # broker exits at startup with "No meta.properties found".
                echo "[5/9] Formatting KRaft storage..."
                if [ -f "${KAFKA_DATA}/meta.properties" ]; then
                    echo "  ${KAFKA_DATA}/meta.properties already present, skipping format."
                else
                    # As kafka (F67): format writes meta.properties through meta.properties.tmp, and a link kafka put
                    # there would have made root overwrite any file. It reads server.properties through the group kafka.
                    CLUSTER_ID="$(as_kafka ${KAFKA_BIN}/kafka-storage.sh random-uuid)"
                    echo "  New cluster id: ${CLUSTER_ID}"
                    as_kafka ${KAFKA_BIN}/kafka-storage.sh format --standalone -t "${CLUSTER_ID}" -c "${KAFKA_ETC}/server.properties"
                    echo "${CLUSTER_ID}" > "${KAFKA_ETC}/cluster-id"
                fi

                # ============================================================
                # [6/9] Configure Kafka Connect for Debezium
                # ============================================================
                echo "[6/9] Configuring Kafka Connect..."
                cat > "${KAFKA_ETC}/connect-distributed.properties" <<CONNECTCONF
                # Kafka Connect Distributed Mode Configuration
                bootstrap.servers=127.0.0.1:${KAFKA_PORT}

                # Unique name for the cluster
                group.id=kafka-connect-cluster

                # Converters
                key.converter=org.apache.kafka.connect.json.JsonConverter
                value.converter=org.apache.kafka.connect.json.JsonConverter
                key.converter.schemas.enable=true
                value.converter.schemas.enable=true

                # Topic for storing connector and task configurations
                config.storage.topic=connect-configs
                config.storage.replication.factor=1

                # Topic for storing connector offsets
                offset.storage.topic=connect-offsets
                offset.storage.replication.factor=1
                offset.storage.partitions=25

                # Topic for storing connector and task status
                status.storage.topic=connect-status
                status.storage.replication.factor=1
                status.storage.partitions=5

                # Flush interval
                offset.flush.interval.ms=10000

                # REST API - MUST use 127.0.0.1 to avoid IPv6/hostname issues on FreeBSD
                listeners=http://127.0.0.1:${KAFKA_CONNECT_PORT}
                rest.advertised.host.name=127.0.0.1
                rest.advertised.port=${KAFKA_CONNECT_PORT}

                # Plugin path for Debezium
                plugin.path=/usr/local/share/kafka/plugins
                CONNECTCONF
                if [ "${AUTH}" = "1" ] && [ -f "${AUTH_DIR}/connect-auth.properties" ]; then
                    echo "" >> "${KAFKA_ETC}/connect-distributed.properties"
                    cat "${AUTH_DIR}/connect-auth.properties" >> "${KAFKA_ETC}/connect-distributed.properties"
                fi
                chown root:kafka "${KAFKA_ETC}/connect-distributed.properties"
                chmod 640 "${KAFKA_ETC}/connect-distributed.properties"

                # Producer compression chosen in the panel. It lives in a separate file on purpose:
                # that way it survives reinstallations, which rewrite connect-distributed.properties.
                # With schemas.enable=true the JSON schema is repeated in every message, so it compresses
                # very well. It is transparent to consumers, as long as their client supports the algorithm.
                if [ -s "${KAFKA_ETC}/panel-compression" ]; then
                    PANEL_COMPRESSION="$(cat "${KAFKA_ETC}/panel-compression")"
                    case "${PANEL_COMPRESSION}" in
                        lz4|snappy|gzip|zstd)
                            echo "producer.compression.type=${PANEL_COMPRESSION}" >> "${KAFKA_ETC}/connect-distributed.properties"
                            echo "Producer compression on: ${PANEL_COMPRESSION}"
                            ;;
                        *)
                            echo "Compression value ignored (not valid): ${PANEL_COMPRESSION}"
                            ;;
                    esac
                fi

                # ============================================================
                # [7/9] Download Debezium connectors
                # ============================================================
                echo "[7/9] Downloading Debezium MySQL Connector ${DEBEZIUM_VERSION}..."
                DEBEZIUM_MYSQL_URL="https://repo1.maven.org/maven2/io/debezium/debezium-connector-mysql/${DEBEZIUM_VERSION}/debezium-connector-mysql-${DEBEZIUM_VERSION}-plugin.tar.gz"

                # Downloaded into a folder of its own (not a fixed name in /tmp, where another user could have put a
                # file or a link first), checked against its SHA-512, unpacked beside the plugin in use, and only then
                # put in its place: the plugin that works is not removed before a new one is ready. The old plugin
                # does not stay beside the new one (two Debezium versions on the same classpath).
                WORK="$(mktemp -d /tmp/debezium.XXXXXX)"
                if ! fetch -q -o "${WORK}/plugin.tar.gz" "${DEBEZIUM_MYSQL_URL}"; then
                    rm -rf "${WORK}"
                    echo "ERROR: Debezium ${DEBEZIUM_VERSION} could not be downloaded from Maven Central. The plugin in use is kept."
                    exit 1
                fi
                GOT="$(sha512 -q "${WORK}/plugin.tar.gz")"
                if [ "${GOT}" != "${DEBEZIUM_SHA512}" ]; then
                    rm -rf "${WORK}"
                    echo "ERROR: the Debezium archive is not the published one (SHA-512 ${GOT}). Nothing was unpacked."
                    exit 1
                fi
                echo "  SHA-512 checked."
                mkdir -p "${WORK}/new"
                tar -xzf "${WORK}/plugin.tar.gz" -C "${WORK}/new" --strip-components=1
                mkdir -p "${DEBEZIUM_DIR}"
                rm -rf "${DEBEZIUM_DIR}/debezium-connector-mysql.old"
                if [ -d "${DEBEZIUM_DIR}/debezium-connector-mysql" ]; then
                    mv "${DEBEZIUM_DIR}/debezium-connector-mysql" "${DEBEZIUM_DIR}/debezium-connector-mysql.old"
                fi
                # From /tmp, another file system on ZFS: a copy, on the disk before the one that worked goes.
                mv "${WORK}/new" "${DEBEZIUM_DIR}/debezium-connector-mysql"
                sync
                rm -rf "${DEBEZIUM_DIR}/debezium-connector-mysql.old" "${WORK}"
                chown -R root:wheel "${DEBEZIUM_DIR}"
                # Readable by Kafka Connect (it runs as kafka) whatever umask this script runs with: under the panel
                # restarted with umask 077, mkdir made the plugin's folder 0700 and Connect found no connector class
                # (measured on the VM on 30/11/2026). Root's alone writes there.
                chmod -R u=rwX,go=rX "${DEBEZIUM_DIR}"
                chmod 755 /usr/local/share/kafka /usr/local/share/kafka/plugins
                echo "Debezium MySQL Connector ${DEBEZIUM_VERSION} installed"

                # ============================================================
                # [8/9] Enable services at boot
                # ============================================================
                echo "[8/9] Enabling services..."
                sysrc kafka_enable="YES"
                sysrc kafka_connect_enable="YES"
                # The port's rc.d script defaults to standalone mode; Debezium needs distributed.
                sysrc kafka_connect_config="${KAFKA_ETC}/connect-distributed.properties"
                sysrc kafka_connect_standalone="NO"
                # The heap, from this machine's memory, the first time (26/11/2026): an eighth of it for Kafka and an eighth
                # for Kafka Connect, from 512 MB to 2 GB each. Left alone, Kafka took 1 GB and Connect up to 2 GB whatever
                # the machine had, next to MySQL and PHP. Written where the Kafka page reads and changes it
                # (heap-config.properties): a choice made there stays at the next installation.
                if [ ! -f "${KAFKA_ETC}/heap-config.properties" ]; then
                    MEM_MB=$(( $(sysctl -n hw.physmem) / 1048576 ))
                    HEAP_MB=$(( MEM_MB / 8 ))
                    [ "${HEAP_MB}" -lt 512 ] && HEAP_MB=512
                    [ "${HEAP_MB}" -gt 2048 ] && HEAP_MB=2048
                    sysrc kafka_java_opts="-Xms${HEAP_MB}m -Xmx${HEAP_MB}m"
                    sysrc kafka_connect_java_opts="-Xms${HEAP_MB}m -Xmx${HEAP_MB}m"
                    # The file last: it says that this was done. An installation stopped before it does it again.
                    printf 'connect.heap.mb=%s\\nbroker.heap.mb=%s\\n' "${HEAP_MB}" "${HEAP_MB}" > "${KAFKA_ETC}/heap-config.properties"
                    chmod 644 "${KAFKA_ETC}/heap-config.properties"
                    echo "Heap: ${HEAP_MB} MB for Kafka and ${HEAP_MB} MB for Kafka Connect (${MEM_MB} MB of memory)"
                fi
                # The REST API's password (KafkaAuth): Kafka Connect reads it through JAAS. Added to the heap the
                # panel set, never in place of it.
                if [ "${AUTH}" = "1" ]; then
                    CONNECT_OPTS="$(sysrc -n kafka_connect_java_opts 2>/dev/null || true)" # none in rc.conf is an answer too
                    case "${CONNECT_OPTS}" in
                        *java.security.auth.login.config*) ;;
                        *) sysrc kafka_connect_java_opts="${CONNECT_OPTS:+${CONNECT_OPTS} }-Djava.security.auth.login.config=${AUTH_DIR}/connect-jaas.conf" ;;
                    esac
                fi

                # The kafka user's home (daemon(8) needs one to set up the user's environment), and no login shell:
                # rc.subr starts the services with su -m, which uses root's shell. A service user nobody logs in as.
                pw usermod kafka -d /usr/local/kafka -s /usr/sbin/nologin 2>/dev/null || true
                mkdir -p /usr/local/kafka
                chown kafka:kafka /usr/local/kafka
                chmod 750 /usr/local/kafka

                # Kafka's own logs: log4j rolls them every hour or day and never removes the old files. They are kept
                # 14 days (cron.d, every night), removed by the kafka user: the folder is kafka's, root has no business
                # there (the panel's KafkaLogsCron moves an older root line to kafka at its start).
                mkdir -p /usr/local/etc/cron.d
                cat > /usr/local/etc/cron.d/kafka-logs <<CRONEOF
                # Written by DaemoxCP Web: Kafka's rolled log files older than 14 days are removed.
                SHELL=/bin/sh
                PATH=/bin:/usr/bin
                15 4 * * * kafka find ${KAFKA_LOG} -type f -name '*.log.*' -mtime +14 -delete
                CRONEOF
                chmod 644 /usr/local/etc/cron.d/kafka-logs

                # ============================================================
                # [9/9] Start services
                # ============================================================
                echo "[9/9] Starting services..."
                echo ""

                echo "Starting Kafka..."
                service kafka start
                echo "Waiting for Kafka to be ready on port ${KAFKA_PORT}..."
                KAFKA_READY=0
                for i in $(seq 1 40); do
                    if nc -z 127.0.0.1 ${KAFKA_PORT} 2>/dev/null; then
                        echo "Kafka is ready!"
                        KAFKA_READY=1
                        break
                    fi
                    echo "  Waiting... ($i/40)"
                    sleep 3
                done
                if [ "$KAFKA_READY" -eq 0 ]; then
                    echo "ERROR: Kafka does not answer on port ${KAFKA_PORT} after two minutes."
                    echo "Look at: service kafka status   (logs in ${KAFKA_LOG})"
                    exit 1
                fi

                # Extra wait for Kafka to be fully initialized
                sleep 5

                # Create internal topics for Kafka Connect (required for distributed mode).
                # __consumer_offsets is NOT created here: it is an internal topic and the
                # broker provisions it itself on first use.
                echo "Creating Kafka Connect internal topics..."
                KAFKA_TOPICS="${KAFKA_BIN}/kafka-topics.sh"
                BOOTSTRAP="127.0.0.1:${KAFKA_PORT}"
                # With the authentication, the commands carry the panel's password in its file, never on the command line.
                CLIENT_CONF=""
                if [ "${AUTH}" = "1" ]; then
                    CLIENT_CONF="--command-config ${AUTH_DIR}/panel-client.properties"
                fi

                $KAFKA_TOPICS --bootstrap-server $BOOTSTRAP ${CLIENT_CONF} --create --if-not-exists --topic connect-configs --replication-factor 1 --partitions 1 --config cleanup.policy=compact 2>&1 | grep -v WARNING || true
                $KAFKA_TOPICS --bootstrap-server $BOOTSTRAP ${CLIENT_CONF} --create --if-not-exists --topic connect-offsets --replication-factor 1 --partitions 25 --config cleanup.policy=compact 2>&1 | grep -v WARNING || true
                $KAFKA_TOPICS --bootstrap-server $BOOTSTRAP ${CLIENT_CONF} --create --if-not-exists --topic connect-status --replication-factor 1 --partitions 5 --config cleanup.policy=compact 2>&1 | grep -v WARNING || true
                echo "Internal topics created."
                sleep 2

                # Start Kafka Connect (non-fatal if it fails)
                echo "Starting Kafka Connect..."
                if service kafka_connect start; then
                    echo "Kafka Connect started successfully!"
                else
                    echo "Warning: Kafka Connect failed to start immediately."
                    echo "You can start it manually later with: service kafka_connect start"
                fi

                # Verify all services are running
                echo ""
                echo "Verifying services..."
                echo "  Kafka:         $(service kafka status 2>/dev/null | grep -q 'running' && echo 'Running' || echo 'Not running')"
                echo "  Kafka Connect: $(service kafka_connect status 2>/dev/null | grep -q 'running' && echo 'Running' || echo 'Not running / Starting')"

                # ============================================================
                # CONFIGURATION VERIFICATION
                # ============================================================
                echo ""
                echo "=== Configuration Check ==="
                echo ""
                VERIFY_ERRORS=0

                # Check 1: broker really is in KRaft mode
                echo -n "[1/7] server.properties in KRaft mode: "
                if grep -q '^process.roles=' "${KAFKA_ETC}/server.properties"; then
                    echo "OK"
                else
                    echo "ERROR - process.roles missing"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 2: storage formatted (meta.properties must have version=1)
                echo -n "[2/7] KRaft storage formatted: "
                if as_kafka grep -q '^version=1' "${KAFKA_DATA}/meta.properties" 2>/dev/null; then
                    echo "OK (cluster.id $(as_kafka grep '^cluster.id=' "${KAFKA_DATA}/meta.properties" | cut -d= -f2))"
                else
                    echo "ERROR - ${KAFKA_DATA}/meta.properties missing or not in a valid format"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 3: bootstrap.servers uses 127.0.0.1
                echo -n "[3/7] connect-distributed.properties (bootstrap.servers): "
                if grep -q 'bootstrap.servers=127.0.0.1' "${KAFKA_ETC}/connect-distributed.properties" 2>/dev/null; then
                    echo "OK"
                else
                    echo "ERROR - bootstrap.servers must be 127.0.0.1"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 4: REST listener uses 127.0.0.1
                echo -n "[4/7] connect-distributed.properties (listeners): "
                if grep -q 'listeners=http://127.0.0.1' "${KAFKA_ETC}/connect-distributed.properties" 2>/dev/null; then
                    echo "OK"
                else
                    echo "ERROR - listeners must be http://127.0.0.1:${KAFKA_CONNECT_PORT}"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 5: replication factor 1 (single broker)
                echo -n "[5/7] Replication factor (=1 for a single broker): "
                if grep -q 'replication.factor=1' "${KAFKA_ETC}/connect-distributed.properties" 2>/dev/null; then
                    echo "OK"
                else
                    echo "ERROR - replication.factor is not 1"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 6: Connect internal topics exist
                echo -n "[6/7] Kafka Connect internal topics: "
                TOPICS=$(${KAFKA_BIN}/kafka-topics.sh --bootstrap-server 127.0.0.1:${KAFKA_PORT} ${CLIENT_CONF} --list 2>/dev/null || true)
                MISSING_TOPICS=""
                echo "$TOPICS" | grep -q 'connect-configs' || MISSING_TOPICS="$MISSING_TOPICS connect-configs"
                echo "$TOPICS" | grep -q 'connect-offsets' || MISSING_TOPICS="$MISSING_TOPICS connect-offsets"
                echo "$TOPICS" | grep -q 'connect-status' || MISSING_TOPICS="$MISSING_TOPICS connect-status"
                if [ -z "$MISSING_TOPICS" ]; then
                    echo "OK (all present)"
                else
                    echo "MISSING:$MISSING_TOPICS"
                    VERIFY_ERRORS=$((VERIFY_ERRORS + 1))
                fi

                # Check 7: Connect REST API responds
                echo -n "[7/7] Kafka Connect REST API: "
                # It takes a minute to open its port, and until it is ready it answers 404: asked again for two minutes. Until
                # 28/12/2026 once, after five seconds: curl's refused connection ended the whole script (set -e), and an
                # installation that had gone well was said to have failed.
                REST_CODE=000; REST_TRIES=0
                while [ ${REST_TRIES} -lt 60 ] && [ "${REST_CODE}" != "200" ] && [ "${REST_CODE}" != "401" ]; do
                    sleep 2
                    REST_CODE="$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 5 --max-time 10 http://127.0.0.1:${KAFKA_CONNECT_PORT}/ 2>/dev/null || true)"
                    REST_TRIES=$((REST_TRIES + 1))
                done
                if [ "${REST_CODE}" = "200" ]; then
                    echo "OK (responding)"
                elif [ "${REST_CODE}" = "401" ]; then
                    echo "OK (responding, with its password)"
                else
                    echo "NOT RESPONDING after two minutes: see /var/log/kafka and service kafka_connect status"
                fi

                # Summary
                echo ""
                if [ $VERIFY_ERRORS -eq 0 ]; then
                    echo "*** ALL CHECKS PASSED ***"
                else
                    echo "*** ERROR: $VERIFY_ERRORS CHECKS FAILED ***"
                    echo "Fix the problems before using Kafka Connect."
                    exit 1
                fi

                echo ""
                echo "=== Installation Complete ==="
                echo ""
                echo "Services:"
                echo "  Kafka broker:     127.0.0.1:${KAFKA_PORT}"
                echo "  KRaft controller: 127.0.0.1:${CONTROLLER_PORT}"
                echo "  Kafka Connect:    127.0.0.1:${KAFKA_CONNECT_PORT} (REST API)"
                echo ""
                echo "Data directories:"
                echo "  Kafka:    ${KAFKA_DATA}"
                echo "  Logs:     ${KAFKA_LOG}"
                echo "  Debezium: ${DEBEZIUM_DIR}"
                echo ""
                echo "Service commands:"
                echo "  service kafka start|stop|status"
                echo "  service kafka_connect start|stop|status"
                echo ""
                echo "Kafka commands:"
                echo "  ${KAFKA_BIN}/kafka-topics.sh --bootstrap-server 127.0.0.1:${KAFKA_PORT} --command-config ${AUTH_DIR}/panel-client.properties --list"
                echo "  ${KAFKA_BIN}/kafka-metadata-quorum.sh --bootstrap-server 127.0.0.1:${KAFKA_PORT} --command-config ${AUTH_DIR}/panel-client.properties describe --status"
                echo "  (the panel turns Kafka's authentication on right after this installation: only the panel and"
                echo "   Kafka Connect get in, with the passwords in ${AUTH_DIR}, readable by root only)"
                echo ""
                echo "Connectors are created from the panel's Kafka page: Kafka Connect's REST API has a password only the panel holds."
                echo ""
                """;
    }

    public String getScriptContent() {
        return this.data;
    }

    public void write_file() {
        try {
            String jarDir = getJarDirectory();
            String directoryName = jarDir + "/install_scripts";
            String fileName = directoryName + "/install_kafka.sh";
            Path directoryPath = Paths.get(directoryName);
            Path filePath = Paths.get(fileName);

            Files.createDirectories(directoryPath);
            // Another file under the name, never this one emptied: an installation at work is reading it (29/12/2026)
            org.daemoxcp.web.system.AtomicReplace.text(filePath, this.data, "rwx------");
            this.written = true;
        } catch (IOException | URISyntaxException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "An error occurred while writing the file: " + e.getMessage(), e);
        }
    }

    private String getJarDirectory() throws URISyntaxException {
        String jarPath = KafkaScript.class.getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
        return new File(jarPath).getParent();
    }
}
