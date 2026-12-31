# Panel tests

They are not part of the build: Maven does not look at this folder, and the jar does not contain them.
They are classes with a `main`, compiled against the jar already built and run by hand.

    mvn -o -q package -DskipTests
    javac -Xdoclint:reference/private -cp target/daemoxcp-web.jar -d tests $(find tests/org -name '*.java')
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageCatalogTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackagePlanTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageQueueTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.UpdateJobTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageWayBackTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WayBackTextsTest
    java -De2e.vm=yes -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WayBackDeletionE2ETest   # as root on the VM: a boot environment of its own, made and deleted
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlAccountRenewalTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.InterruptedJobRecoveryTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SignedPlansTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.OsPatchStepsTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.UpdateEverythingTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.JavaStepTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JavaUpdateTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JavaUpdateScriptTest   # as root on FreeBSD, about half a minute; words after it name the cases to run
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.VhostDeletionTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteUserTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.CronTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SoftwareVersionsTest
    (umask 077 && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PkgBranchTest)   # the service's umask
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.VersionJumpStateTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.MockKeysTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.LegacyNamesTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.I18nTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.TranslatedTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.EnglishCommentsTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.SqlImportConsoleTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlSslDirTest     # as root
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PhpJailsTest   # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PhpFpmGracefulTest   # as root on FreeBSD, from the project's folder: its own folders, no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitePhpTest    # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.StartWorkTest  # from the project's folder: it reads src/; on FreeBSD also the boot time
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelUpdateScriptTest  # from the project's folder; as root on the VM with the panel running, also the program itself (the panel is not stopped)
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelUpdateTest   # from the project's folder, as root on the VM: its own folders, a stand-in for daemon(8); nothing installed for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ReleaseDownloadTest   # from the project's folder: a local HTTP server on 127.0.0.1, a temporary folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlSocketTest   # as root on the VM: a real unix socket, its own folders
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitesToJailsTest  # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JailFilesTest     # as root on the VM: links, another user's file
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PhpTargetTest     # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.php.PhpPageTargetTest   # from the project's folder; a fake jail
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JailCronTest      # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteJailBoundaryTest [-De2e.vm=yes]   # as root on the VM, from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteJailMountsTest [-De2e.vm=yes]     # as root on the VM, from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.JailUpdatesTest   # from the project's folder: it reads src/; no command run for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.HostPhpTest       # anywhere: a fake pkg and rc, its own folders
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.WelcomeTest          # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.TerminalMenuTest [show]  # from the project's folder: the whole menu, key by key; show: every page printed
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.ServerSetupTest          # anywhere: scripts of its own in place of the real ones
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MenuPartsTest     # anywhere: files and commands of its own
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageLandmarksTest # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.TouchAndMotionTest # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageAccessibilityTest # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageHeadingsTest # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageShapeTest    # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.UnusedImportsTest       # from the project's folder: src/, tests/, tools/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.DocCommentsAttachedTest # from the project's folder: src/, tests/, tools/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.EnglishCodeCommentsTest # from the project's folder: the code's comments
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.TerminalPrintsTest      # from the project's folder: src/main/java
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.i18n.EnglishLogsTest    # from the project's folder: src/main/java
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.LogTagsTest             # from the project's folder: src/main/java
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.VhostStage1Test        # as root on the VM: newsyslog, owners
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.vhost.SiteCertificateTest # as root on the VM: openssl; reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteConfigTest         # as root on the VM: the key's rights; reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteHttpsTest          # as root on the VM: a real nginx and openssl on 127.0.0.1:18443/18899; reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteAcmeTest           # as root on the VM: acme.sh installed, the kit's /root/acme-bench (Pebble on 127.0.0.1:14000/15000, its DNS server on 8053/8055); reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlCrlTest        # as root on the VM: the real openssl, its own folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlSharedCertsTest # as root on the VM: the real openssl, its own folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitesBeforeUpdateTest # as root on the VM: from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlOldClientCertsTest # as root on the VM: the real openssl, its own folder and database
    PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlAccountsTest  # as root on the VM: its own folder; with PANEL_SECRETS the real MySQL, accounts acct_t_* of its own
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlAccountStateTest  # on the VM: openssl from the base system, its own folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.mysql.ClientCertStateTest   # OpenSSL 3.4 or later
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ReleaseCheckTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.CloudflareRangesTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ForwardedAddressTest   # from the project's folder; on the VM fail2ban-regex too
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaSafetyTest       # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.KafkaLocalTest   # as root on the VM with Kafka installed, from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.Ipv6SecurityTest
    (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaAuthTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.Fail2banCloudflareTest)
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.HttpRedirectTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.Ipv6OutboundTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ServerAddressesTest [-De2e.vm=yes]   # from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.AddressGuideTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.PfFamilyTest [-De2e.vm=yes]
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.KafkaFollowupsTest   # from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.KafkaRemoteTlsTest   # from the project's folder; as root on the VM also against its MySQL over TLS
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.KafkaOperationTest   # from the project's folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.KafkaInputsTest   # from the project's folder
    (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaUninstallTest)
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaReportHeapTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelMailTest   # -Dpanelmail.dump=<folder> writes the emails
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.IpFamilyTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.Ipv6WebTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.VhostRoutesTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteApisTest)   # as root on the VM: chflags, its own folders
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NginxRepairTest   # its own folder; nginx's test replaced
    (D=$(mktemp -d) && mkdir $D/database && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.CloudflareDnsTest)   # localhost.my.domain must be ::1 and 127.0.0.1 (FreeBSD's /etc/hosts)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.DeleteDatabaseTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.CronManagementTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.EmptyDatabaseTest)
    (D=$(mktemp -d) && mkdir $D/database && ln -s "$PWD/src" $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.DatabaseDescriptionTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.LoginSecurityTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.AuthRoutesTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.security.RolesTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaStreamTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.InputWhitelistTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.db.SettingsMigrationTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.HandlerStateTest)
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.RestartLockTest)   # on FreeBSD too: it reads pgrep
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RootTempFilesTest   # from the project's folder; as root on FreeBSD it also tries what nobody could do
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RootEscapesTest     # from the project's folder; as root on FreeBSD it runs the commands for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PhpConfigGuardTest   # as root on the VM it also runs php-fpm -tt in a PHP jail (a folder of its own in the jail's /var/tmp)
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.SlowReadsTest   # on the VM, from the project's folder: it runs sleep, about two minutes
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.SystemApiShapeTest   # with a database/ folder of its own: SQLite, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.php.PhpConfigApiShapeTest   # with a database/ folder of its own: a fake jail, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.account.LogoutTest   # with a database/ folder of its own: SQLite, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.AuthShapeTest   # with a database/ folder of its own: SQLite, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.InputProfilesTest   # from the project's folder: pure, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.ConsoleFormsTest   # from the project's folder: pure, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.ExceptionTextTest   # from the project's folder: reads the sources only
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitesIsolationTest  # from the project's folder; as root on FreeBSD it changes owners for real
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SystemAroundSitesTest   # from the project's folder; touches no real file
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlPasswordsTest   # from the project's folder; on the VM it asks my_print_defaults too
    PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.db.MysqlLocalTest   # as root on the VM, from the project's folder: the real MySQL too
    (D=$(mktemp -d) && mkdir $D/database && ln -s "$PWD/src" $D/src && cd $D && PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlOwnershipTest)   # as root on the VM: the real MySQL too
    (D=$(mktemp -d) && mkdir $D/database && ln -s "$PWD/src" $D/src && cd $D && PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.MysqlDataDirTest)   # as root on the VM: the real MySQL too
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.scripts.MysqlDataFolderTest   # as root on the VM: a MySQL of its own on a data folder of its own
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.UpgradeCopiesTest   # as root on the VM, from the project's folder: folders of its own in /var/tmp
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.UpgradeMirrorTest   # as root on the VM, from the project's folder: DNS answered by the test
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlClientsTest   # its own files; pf never touched
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SiteLimitsTest   # its own files; no real command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.cloudflare.CloudflareListTest   # pure
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.php.PhpOpcacheTest   # from the project's folder: it reads src/
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaConnectAtBootTest   # from the project root; no command, no socket
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ConnectorRecoveryTest   # its own HTTP server on the loopback
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ConnectorHeartbeatTest   # from the project's folder: it reads src/; no command, no socket
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.DebeziumPluginRightsTest   # as root on the VM, from the project's folder; its own folders, no command
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaConnectStopTest   # from the project's folder: it reads src/; nothing real stopped
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.DebeziumCaTest   # from the project's folder: it reads src/; openssl, no Kafka
    PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ConnectorOwnUsersTest   # from the project's folder: it reads src/; with PANEL_SECRETS, as root on the VM, a cdc_ user of its own made and dropped on MySQL (a copy of the secrets in config/)
    # The Kafka page's tests (PAGES-SHAPE.md section 7), as root on the VM, each in a folder of its own with database/ and the project's src:
    for t in KafkaApiTest KafkaSettingsTest KafkaServicesTest KafkaMigrationChecksTest KafkaMigrationTest KafkaUpgradeTest KafkaSnapshotsTest ConnectorCreationTest KafkaFullCleanupTest; do (D=$(mktemp -d) && mkdir $D/database && ln -s "$PWD/src" $D/src && cd $D && PANEL_SECRETS=/home/panel/config/panel-secrets.properties java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.kafka.$t); done
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.sql.SqlPagesTest)   # as root: mysqldump and MySQL's root password replaced
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.mysql.MysqlTlsApiTest)   # as root: MySQL's TLS folder, certbot, the restart and the CRL replaced
    (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.handlers.services.ServiceActionTest)   # no service touched: the script and the jails replaced, then sh with a "service" of its own
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ChildUmaskTest   # as root on the VM, from the project's folder; its checks in a JVM of its own with umask 077
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlTlsConfTest   # as root on the VM, from the project's folder; with -Dpanel.secrets= the real MySQL too (restarted four times: not in the suite then)
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.WorkChannelTest   # as root on the VM: a socket, SO_PEERCRED
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.WorkAnswerTest   # as root on the VM, from the project's folder: a socket, SO_PEERCRED
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WorkPartTest   # SQLite files in a temporary folder
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PidFilesTest   # as root on the VM, from the project's folder: its own files, user nobody's processes
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NativeIdsTest   # as root on the VM: two users of its own (uids from 61000), made and removed
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.WorkOpsTest   # as root on the VM: a socket, SO_PEERCRED
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.SessionCookieTest   # from the project's folder
    sh tests/pkg-simulation-test.sh
    sh tests/upgrade-check-log-test.sh
    sh tests/check-pages.sh

## What they test

**PackageCatalogTest** — how old the package catalog is. The report said the package catalog was
of "unknown age" because it looked for a `*.sqlite` file, the name used by old versions of pkg; on
FreeBSD 15 the catalog of each repository is `$PKG_DBDIR/repos/<name>/db`, and pkg gives it the
date it was published on the server (its source says so: `libpkg/repo/binary/common.c` and
`update.c`). The test builds a pkg folder with that layout and dates of its own choosing, and a
`pkg -vv` output in the form of `print_repository()`. It checks that only the enabled repositories
count (not a disabled FreeBSD-base, not the old FreeBSD, never `local.sqlite`), that the oldest
catalog is the one that counts, that an enabled repository without a catalog is reported, that
without catalogs it says where it looked, that the name `repo-<name>.sqlite` is still recognized,
that a name with `../` does not end up in a path, and that a clock running behind does not give a
negative age. Then what the report's email makes of it (the catalog's row, one line per repository,
the repository without a catalog said) and the list of packages ("curl-8.21.0 -> 8.22.0" instead of
the JSON object). At the end it puts the old search in front of the same folder: it finds nothing,
and that is where the "unknown age" came from.

**PackagePlanTest** — the exact plan of an upgrade and the answer to "is the patch there?".
It reads outputs of `pkg upgrade -n` and of `pkg audit -Rjson` in the form the pkg source prints
(sections, totals at the bottom, `(vulnerable!)`, VuXML ranges), and refuses to call a plan
complete when it has a line it does not understand or totals that do not add up. The case that
prompted it is in there: nginx 1.30.4,3, catalog stuck at the same version, VuXML "< 1.30.5,3". The
page said at the same time "protected: the patch will not be applied" and "no update in your
branch"; the exact answer is "the fix exists from 1.30.5,3, your branch does not have it yet, and
the lock has nothing to do with it".
At the end, the readings behind the Packages table: the "<" lines of `pkg version -U -vRL=` (with
real FreeBSD 15.1 lines: "?" and ">" are not upgrades, a version with odd characters stays out),
`pkg query '%n\t%v\t%k'` with version and lock, and the kind of change in the reader's language
(before, the log showed the Italian word for "upgrade" in English too).

**PackageQueueTest** — one job at a time on the packages, and the list for locking them again
really written before unlocking them. It comes from a code review: two upgrades approved from
two tabs started together and overwrote each other's list on disk, and if the list could not be
written the job unlocked anyway. The test puts 64 threads asking for the turn at the same instant
(only one gets it), checks that the turn is freed even when the job fails, that the list of an
interrupted job is not overwritten and that a list that was not written is reported. And that with
that list on disk no job that installs or upgrades starts (those packages could still be
unlocked), while putting the locks back stays possible.

**UpdateJobTest** — the job of the software's updates, its log on disk and the package turn across processes
(UPDATES-LIKE-MAIL.md, stage 1, DaemoxCP Mail's rules). The log: the folder 0700 and each file 0600, the name with the
UTC time, the type and the id, every line with its UTC time, the end with status and duration, the list with the
status read from the end, a log read only by a name of the right form, the oldest beyond the number kept removed, an
error followed by a job of the same family that went well marked as settled. The job: "completed" or "error" seen
only once the end is written (the job that says completed and then still locks again and checks the services),
what waits for the end written before it, the end once only, a job without an outcome an error, the duration in
seconds. The turn: a second real process (PackageTurnHolder) holds it, this one does not take it and names that
process; killed with kill -9, the turn is free again; the running job's trace and who wrote the list, on disk and
gone at the end. Everything in a test folder.

**InterruptedJobRecoveryTest** — a package job that died halfway, completed by the running panel (UPDATES-LIKE-MAIL.md,
stage 1b, DaemoxCP Mail's InterruptedJobRecovery), with a fake system: the turn's trace written and removed, the relock
leaving none; what changed and what to do with each service (restart if it still runs on the old files, start if it
fell, only check if it started after the change, nothing if it was off); the completion with the configuration tested
first and a new pid, files that do not match reinstalled, every fault said in the notice; when it waits (a job of a
live process, the list still on disk, pkg still working); the interruption's notice recorded once per job, 0600,
marked when the packages are locked again, not closed while packages are still unlocked.

**SignedPlansTest** — the signed plans of the package steps (UPDATES-LIKE-MAIL.md, stage 2; DaemoxCP Mail's
PlanDivergenceTest, DestructivePlanTest, PlanAfterFetchTest): what changed without being in the plan, through the real
parser of `pkg query`; plans that remove or downgrade a package refused, a removal the job declares let through; the
changes "Update everything" showed (a step within them starts with another fingerprint, one with a change not shown is
refused and names it); the fingerprint of the changes only; the refusal written in the job's log; the plan computed
again after the download (the same, grown by a removal, changed otherwise, a failed download, a plan not read again);
two real inventories in a row without divergences.

**OsPatchStepsTest** — FreeBSD's patches as a step of a job (UPDATES-LIKE-MAIL.md, stage 3; DaemoxCP Mail's
OsPatchTest for the decisions): the target from freebsd-update's tag, its outputs, the restart state (needed, advised,
none), the configuration with CreateBootEnv no exactly once, the kernel files in its lists, the free space from df. Then
the steps for real through UpdateJob and the shell, with scripts in place of freebsd-update, bectl, freebsd-version,
uname, df, pgrep and pkg: not a release, packaged base, not enough space, another freebsd-update, bectl check failing
and a failed download each refused with its reason, no boot environment made and nothing installed; the page's own look at
what is ready ("updatesready") does not count as another freebsd-update, for the search either; nothing to install
completes with none made; the boot environment made and listed before the install, the install with the panel's
configuration (root only), at most three rounds, one when freebsd-update asks for a restart first; a new kernel says
the restart is needed; a failed install names the way back; the restart state written for root only.

**UpdateEverythingTest** — "Update everything" (UPDATES-LIKE-MAIL.md, stage 4; DaemoxCP Mail's EverythingUpdate): the
steps that run (the fixed order FreeBSD, the packages nobody protects, the families, the jails; FreeBSD and the other
packages once, a family once, a jail once and only one that is here; valid names, fingerprints and approved changes)
and the family of a package; the chain for real with scripts in place of FreeBSD's programs (the first step that does
not go well stops the job, which names it and the steps not started and runs nothing after; one that goes well is
said with FreeBSD's outcome; the changes shown no longer counted after the job); the actions (no confirmation, too
many steps or approved changes refused before anything; the reading actions declared as reading, the others changing;
the body bound large enough).

**JavaUpdateScriptTest** — the program that updates the Java the panel runs on (`daemoxcp-web-java`, 24/12/2026;
UPDATES-LIKE-MAIL.md, section 6). The real program, with a small server of scripts round it in a folder of its own for
each case (pkg, the four services with their processes and ports, Java itself): nothing of the machine is touched. Its
text (no network, no signal to a pattern, no fixed name in the temporary folders; every state, step and reason known to
the panel, with its words in both languages); the round that goes well; stopped before Java is touched, with what had
been stopped running again; the Java from before put back by itself; cut at every step, by force and by a signal, and at
the server's start after a power cut; what it refuses. After every case: Java protected, the list of Javas as before,
the services that ran running, no lock left to them, nothing left behind. The panel counts as started when its page
answers and its root part has said that the whole start is over, the work part answering too (StartedMark, 25/12/2026): on
a Java where only the page comes up, the one from before comes back. Nineteen faults planted in the program, all caught, each by the check that is
there for it.

**JavaUpdateTest** — the panel's side of it: the plan handed over, the state read back (what it does not know is
refused, not guessed), why a round could not start, the door closed to other work meanwhile, a round cut in the middle
settled once.

**JavaStepTest** — the last step of "Update everything": where it goes, what refuses it, the wait for the panel's other
jobs, the hand-over, what the page reads while it runs.

**PackageWayBackTest** — the boot environment made before a package job, with a pretend bectl, zfs and pkg: the name
(prefix, UTC time, the kind made safe; only names of that form removable), a system without boot environments (the
job goes on and says so), a creation that fails or is not listed (refused, and what bectl said stays out of the job's
log), created (its name, how to go back, which data would go back with it), removed with its snapshot when nothing
changed, kept when packages changed with the oldest of its own pruned to three, never the one in use or for the next
boot.

**WayBackTextsTest** — every text that sends to a boot environment (`bectl activate`, or the panel's button) says, in both
languages, that the databases go back with it. On FreeBSD's standard ZFS layout they are inside it: until 27/12/2026
eight texts did not say so, and some said the opposite.

**PkgBranchE2ETest** (as root, `-De2e.vm=yes`) — a change of package branch with the real pkg and the package servers out of
reach: the branch, its configuration and its catalog are the ones from before. pkg throws a repository's catalog away
when its address changes, before it has the new one; until 27/12/2026 the server was left without one, while the page said
it was still there.

**WayBackDeletionE2ETest** (as root on the VM, `-De2e.vm=yes`) — a boot environment deleted from the page gives its space
back, with its snapshot, and the answer says how much it really was. Until 27/12/2026 the snapshot stayed.

**MysqlAccountRenewalTest** — the daily look at the certificates the sites open MySQL with: what is due is made again
without waiting for a start of the panel, never while a job holds the packages or MySQL is stopped, and a failure is
said in the log and asked again the day after. Until 27/12/2026 only a start of the panel looked.

**CatalogRefreshTest** — "pkg update" for the pages, the server's catalog and each PHP jail's (CatalogRefresh). Since
pkg 2.9 an update also loads the list of every package's files: minutes. Until 17/12/2026 the Updates page ran it
through `sh -c` under five minutes (the limit stopped the shell, pkg went on holding its lock) and simulated without
`-U`; the jails' reads gave it two minutes. With an update the test controls in place of pkg: a quick one, a failed
one, a slow one (the wait ends, the update goes on holding the package turn, a second request waits for the same, a
package job and a jail's catalog asked meanwhile are refused), one that throws; in the sources every "pkg update" goes
through here or uses its half-hour limit, the pages wait at most 45 s, every simulation has `-U`. With `-De2e.vm=yes`
(the VM, as root) the real update of the server's catalog. Runs anywhere otherwise.
**PartsStopDuringStartE2ETest** — a stop of the panel while it starts never leaves its work part or its web part
running alone. Both parts' stops were registered only once each answered, so a TERM while the root part waited for one
(a service stop during a start, an update going back) left it running, with its daemon(8) ready to restart it
(DaemoxCP Mail found it on 16/12/2026). Stopped as soon as the root part runs, while it waits for the work part, while
it waits for the web part: nothing of either part stays, the port free. Then the stop at shutdown with a web part
launched a moment before, whose daemon(8) (the web part's user, by chroot -u, as the panel does) writes its pidfile two
seconds later: waited for, and nothing of that user left. Then the panel starts again, separated. Only on the VM with
`-De2e.vm=yes`, as root, with the panel running as a service: it stops and starts it. Planted faults: the web part's
stop registered after it answers, the work part's the same, no wait for the pidfile; all three caught.

**PeriodicTasksTest** — every periodic task of the panel (`scheduleAtFixedRate`, `scheduleWithFixedDelay`) catches
`Throwable` around its work: what leaves such a task stops all its later runs, without a word. Until 17/12/2026 three
caught only `Exception` or `RuntimeException` (the sites' certificate renewals, Cloudflare's address lists, the release
check), so an `Error` stopped them until the next restart (DaemoxCP Mail found its own on 15/12/2026). The tasks are
found in the sources (a lambda's body, or the method a method reference names, whatever it returns; comments and
strings left out), so a new one is checked too. Runs anywhere.

**UnfinishedCopiesTest** — a write or a job stopped halfway (a kill, a power cut) leaves nothing behind for good. A new
file of a random name next to the file it replaces (AtomicReplace, JailFiles, the Kafka files) holds the text the file
was meant to have, so a secret's old value stayed beside the new one; the work folders of the MySQL option files (a
password), of a site's new ACME key, of a Kafka backup, the copy of a database an SQL import reads, the panel's own
certificate key and pf's syntax test stayed too. The next write removes its own old copies (older than ten minutes,
real files with its exact name: a write in progress, links, folders, other names stay); a failed write removes its
own; copies in use stay; work folders go whole, never through a link, only the process's own; in the sources every
temporary file or folder is made right after its leftovers are removed, and a shell line makes one only where the
script removes it however it ends. On the VM, as root.
**PanelLogRotationTest** — the panel's three logs (`panel.log`, `panel-web.log`, `panel-work.log`) are set aside past
10 MB while it runs, not only at its next start (PanelLogRotation, every ten minutes): copied to `NAME.1` and emptied
under daemon(8), which writes them with O_APPEND. The check can fail (a writer at its own position leaves zero bytes);
below the limit, a missing log, a link and a FIFO change nothing; past it the copy is whole, root's own, and the log
empty; a real daemon(8) writing numbered lines while the log is set aside again and again loses no line inside a copy
and a few at most at a truncation; tick() goes through every log; the copy of a rotation stopped halfway is removed by
the next one; in the sources the service's panel starts it, the tests' servers do not. On the VM (daemon(8)).

**SiteUserTest**: a system user for each site (SiteUser). Before, the PHP of all the sites ran in
the same pool as www and the files belonged to root: the PHP of one site could read the files of
the others. In a temporary folder, with a fake system that records the commands:
- the name from the domain: lower case, "_", at most 24 characters, a letter at the start, a
  number at the end if the name already exists; a user with the same name but a different comment
  is left alone;
- /etc/passwd read without tripping over broken lines;
- the socket read and changed in every fastcgi_pass of the nginx configuration, the rest identical;
- the pool: it runs as the user, its own socket www:www 660, the site's tmp, sessions and logs;
- isolating: the order of the steps (user, php-fpm -t, php-fpm reload, nginx -t, owners, nginx
  reload), the exact chown and chmod commands (never -L or -H, ssl is not touched), the previous
  configuration saved next to it;
- when php-fpm refuses the pool, when the socket does not appear and when nginx refuses the
  configuration, the site stays as it was: pool removed, configuration put back, no chown;
- done again, it does not create the user again and does not reload nginx; "Fix permissions" on an
  isolated site puts back its own permissions and not go=rX; the file manager gives the user only
  the files of the isolated site;
- when the site is deleted the pool goes to the archive, the user stays (it owns the folder that
  is kept).
Also tried on the FreeBSD 15.1 VM with the real panel: the PHP of a site runs as its user, does not
read the files of the other site nor its own SSL key, and a cron job of the site runs as that user.

**VhostDeletionTest**: deleting a virtual host removes only the virtual host, and on Cloudflare
what it must. Before, the deletion also took away the site's folder (files, certificates, logs)
and removed nothing on Cloudflare. The test works in a temporary folder, with a fake nginx and a
fake Cloudflare, and checks these cases:
- the site's folder stays intact;
- the configuration goes to the archive together with its backup copies, and nginx -t already runs
  without it;
- if nginx -t does not pass, everything is put back as it was, and Cloudflare is not touched;
- with "Cloudflare sync" on (on by default, it can be turned off virtual host by virtual host) all
  the A, AAAA and CNAME records of the site are removed, including those at the root of the zone.
  What stays: records pointing to another server, names served by another virtual host, and the
  ones something depends on: the target of an MX (mail), of a CNAME or of an SRV, a name
  authorized by an SPF with "a", even through a chain;
- if Cloudflare does not answer, with the sync on nothing is deleted and the page says so; with
  the sync off Cloudflare is not even called;
- names like ".." or with slashes never reach the disk.

**VhostRoutesTest**: the virtual host routes with the real handlers (`handlers.vhost`), a temporary
SQLite database and a real session. `/delete_vhost`, `/modify_virtualhost` and `/get_vhosts`
answered anyone. `/mod_vhost` put the name taken from the link into the page as it was.
The test checks:
- without a session, from another browser or from another address: 401;
- a wrong or already used CSRF token: 403;
- made-up names or names with "..": 404;
- certificates that are not PEM: 400;
- the edit link with a script inside sends back to the list;
- a new site named like one of the panel's entries in its folder (`config`, `work`, `work-config`, `database`,
  `daemoxcp-web.jar`, `install_scripts`) or that is not a full domain name (`localhost`, a top level of digits): 400,
  nothing made (found reading the code on 01/12/2026: the site's folder would have been the panel's own).

It must be run from an empty folder, because the database path is relative.

**DeleteDatabaseTest**: deleting a database and its MySQL user asks for a confirmation that cannot
be given by mistake, and the server checks it. Before, a POST with two names was enough, not even
names from the panel's list ("mysql" and "root" passed). The test uses a fake MySQL and a stopped
clock, then goes through the real /delete_mysql_user handler. It checks that:
- the preview says what is lost (tables, size, the user's accounts, other databases the user has
  privileges on) and gives a one-time token, tied to session, database and user, that expires
  after five minutes;
- it needs the database name typed exactly the same (upper case and spaces count) and, for whoever
  has passkeys, the signature of one of them for this session; after three wrong attempts the
  confirmation is no longer valid;
- MySQL's own databases and users (mysql, information_schema, sys, root...) are not deleted, nor
  are pairs that are not in the panel's list;
- the copy comes first (in the SQL Export format) and, if it fails, nothing is deleted;
- a second deletion of the same database while the first one is running is refused, and only the
  session that started the job sees its state;
- the old request, without an "action", no longer deletes anything;
- for whoever has passkeys, a panel opened by its IP address (where no passkey can sign) gets no
  token but the advice to open it by its name: before, the Host header decided whether the passkey
  was asked at all (security review F23); without passkeys, by IP still works;
- the page in the pages' shape (PAGES-SHAPE.md section 4): the token only in the X-CSRF-Token header
  (in the body, as before 06/12/2026: 403), every refusal `{"success": false, "error": ...}`, a
  failure of MySQL said by its error number and SQLSTATE and never by its words (the fakes fail as
  MySQL does), and the line MYSQL_DB_DELETION_STARTED with database, user and copy when the job starts.

**RootChannelTest** and **SeparationTest** (security review F57): what anyone may send without a
session to the public routes (sign-in, logout, language) is bounded. The root part reads the head
first and refuses a body over the route's limit (32 KB for public routes, never more than the
general 16 MB) before reading a byte of it; an Error in its accept loop (out of memory) closes that
connection and the loop goes on. The web part reads at most 32 KB from a public request, the logout
at most 4 KB, and lets at most a few public requests in flight at once per client (an IPv4 address,
the /64 of an IPv6 one) and in all: over a limit the answer is 503 with Retry-After, before the
body is read, and every request that ends gives its place back.

**LoginSecurityTest**, **AuthRoutesTest** and **KafkaStreamTest** (each one explains in its header
what it checks): sign-in without passwords and the secrets kept out of the database.
LoginSecurityTest tests the services: the migration of an old database (hashes, TOTP secrets,
backup codes and plain-text passwords removed; old passkeys converted), AES-256-GCM with a random
nonce and an HMAC blind index, the passkeys with a real software authenticator (SoftAuthenticator:
P-256 key, ES256 signatures) that is made to get one thing wrong at a time (signature, origin,
rpId, counter, user verification, reused challenge, someone else's key), the one-time codes (only
the HMAC in the database, five attempts, expiry, limits per IP address, /24 network and
recipient). AuthRoutesTest goes through the HTTP handlers: one-time CSRF token before the login,
the same response and the same time for an address that belongs to nobody and for the real one,
the session cookie, the Account page, and on every answer nosniff, the frame denial and
X-XSS-Protection 0 (the browsers' auditor is gone, and its block mode could be used to read a page).
KafkaStreamTest: the MySQL password no longer travels in the
EventSource URL but with a POST; the URL carries a one-time identifier tied to the session; a creation opened with it
goes to the work part (stage 4b; not running in the test, so the stream says why, each security header once).
**InputWhitelistTest**: what reaches MySQL from a request. The connection parameters of a Kafka
connector (database name, host, user, port, prefix, SSL mode) go through a whitelist before
entering the JDBC URL; the quick parameters of the MySQL page are only the page's own, with values
made of digits, letters and dots, before reaching SET GLOBAL and my.cnf.

**UnusedImportsTest**, **DocCommentsAttachedTest**, **EnglishCodeCommentsTest** (MAIL-PARITY.md stage 8, from
DaemoxCP Mail's pull requests 332, 321 and 279) — the code's hygiene, read in src/, tests/ and tools/: no source
imports a name it never uses (a name in a Javadoc link counts as a use); every doc comment stands above the member
it describes, never above another doc comment, the class's closing brace or the end of the file; every comment is
English, in the Java, the pages, their scripts and styles, the sites' error pages and the shell and Python scripts
(a quotation of an old Italian name goes between backticks, double quotes or {@code}). Eight faults planted, each
caught. The walks follow links: a test machine may hold tests/ and tools/ as links to a copy.

**TerminalPrintsTest**, **EnglishLogsTest** (MAIL-PARITY.md stage 8, from DaemoxCP Mail's pull requests 302, 312
and 345) — the panel speaks through its logger: outside the classes that talk to the person at the terminal (Main,
ConsoleCommands, the start of the three parts, gui/) no System.out, System.err nor printStackTrace(), but two prints
kept on purpose and named in the test (SiteFilesWorker's answer to the process that started it, StartWork's line that
the start's work is over, which upgrade-panel.sh waits for); no terminal escape code outside those classes; the
terminal's colours only at a terminal. Every text written in a log call or an exception's message is English, and no
translated text (I18n.tr, a job's description) reaches a logger. **LogTagsTest** (from pull request 326): a log
line's tag that is the name of one of the panel's classes names the file that writes it, its class or one of its
methods; a tag that is no class's name is a topic and free. Seven named another class until 18/12/2026; the one that
upgrade-panel.sh reads, "[startWebServer] NOT STARTED", changed there and in upgrade-check-log-test.sh too.

**EnglishCommentsTest**: the comment lines the panel wrote in Italian in the server's files until
25/11/2026 (pf.conf, fail2ban, my.cnf, nginx, Kafka, rc.d; the virtual hosts until VHOST-OVERHAUL.md
stage 2, when the start began drawing them from the template) move to English at startup, and nothing
else moves. The texts the code writes today are put back into Italian with the
table of legacy/italian-comments.tsv and must come out of the migration identical, so the table and
the code cannot drift apart. A link, a file that is not UTF-8 and a missing file are left alone.

**SqlImportConsoleTest**: the console of an SQL import. Every line goes to the page with its level
(consoleLevels next to consoleLog, in the same order), so the page colours the panel's lines by the
level and not by their words, which are translated. A text with newlines becomes several lines with
the same level, only the last 500 lines stay, and a page that reads while the import writes never
sees a line without its level. Then the outcome: mysql runs with --force, goes on past a statement it
refuses and still exits 0, so its ERROR lines are counted, and such an import ends
"completed_with_errors", not "completed"; another exit code is an error, and a cancelled import stays
cancelled.

**ReleaseCheckTest**: the new-version notice, ported from DaemoxCP Mail. Which tags are versions and
in which order (semver.org's, pre-releases before the release), which GitHub release is told to a
beta (0.x) and to a 1.x panel (no drafts, no pre-releases for a 1.x), the link built from the tag and
never taken from the answer, what the pages read after an upgrade, when the daily check and "Check
now" ask again, and every answer GitHub can give, from a local server: the test never reaches
api.github.com.

**PanelMailTest**: the panel's emails, made like DaemoxCP Mail's (REPORT-LIKE-MAIL.md). The server's name is the
panel's (`panel_host`), never a loopback, the wildcard address or a value that does not fit in a header; the sender
"Web control panel (server)". The report: the subject names the server and the most important thing to do, each
thing to do has its urgency in words, its title, what happened and where in the panel, in the text and in the HTML,
in both languages; the state section by section from the data as `ReportData` gathers them, what could not be measured
said with why, the list of packages cut with the rest said; the HTML lets no markup through from the data, has one
h1, no link, no image. The codes: the code in the body, never in the subject nor in the preview line; the address it
was asked from only towards the administrator, never in the email change. No bare language key in about seventy
composed forms. With `-Dpanelmail.dump=<folder>` it writes them as .html and .eml.

**VulnerabilityListTest** — pkg's list of the known vulnerabilities (28/12/2026), with the answers pkg 2.9 really gave: a
list that came keeps the site's date, so "did the file change now" is not the question; one that did not come leaves `pkg
audit -F` without a single name, which was read as "nothing vulnerable"; the download asked again up to three times by the
automatic report; the packages judged on the list that is there; no list at all is "not known".

**ReportStateTest** — what the weekly report of a real server got wrong (28/12/2026): a service turned off on purpose is not
"stopped"; the PHP the sites run on, in the jails, is in the report; no key of the language files ends up in an email; the
panel's name, said when the administrators use another one.

**ReportMailTest**: the periodic report by email. When it goes out (every day, every Monday, the 1st of
the month, at the hour; once per period, once again after the panel was off; six hours after a failure,
the next period after a refusal for good, an interrupted send as a failure; the values of earlier
versions in local time; the night summer time starts; a clock that went back). The message:
multipart/alternative with the text, then the HTML; the sender's name as a quoted string or RFC 2047
words of at most 75 characters, the panel's name when the settings have none; header lines of at most
78, quoted-printable parts of at most 76 that decode back to what was written, seven-bit only, a
newline in the subject never a new header. The dialogue
with a local fake SMTP server: 251 accepted, a QUIT never answered after the 250 does not undo the
send, 5xx permanent and 4xx not, the connection closed every time, a leading dot doubled, STARTTLS
not offered stops before MAIL FROM. The settings: clear text with a user only towards this machine,
the sender's name and the addresses.

**CloudflareRangesTest**: Cloudflare's addresses kept up to date by the panel. The list a new server
starts from, which official lists are taken (a range added, one gone) and which are refused (more
than half gone at once, a range far wider than Cloudflare's, too few), what a check writes (the list
in use, its state, pf's table file) and that it survives a restart, what happens when Cloudflare does
not answer or answers with an error page (a code, put in words for the page), the lists kept aside
only when more than half of a family would go and taken by a person (`acceptPending`), never a broken
answer, and the decision that the panel's name goes through Cloudflare, with "not known" when the name
cannot be resolved. Cloudflare is a local HTTP server, the files are in a temporary folder, and pf's table in
the kernel is never touched.

**ForwardedAddressTest**: whose address a request is (security review of 01/12/2026, F53: loopback was a trusted
proxy, so whoever reached the panel's port from the machine itself wrote any address into CF-Connecting-IP, X-Real-IP or
X-Forwarded-For, had fail2ban block it on every port, and dodged its own blocks; a CF-RAY from loopback skipped the Host
check). From loopback (127.0.0.1, 127.8.9.10, ::1) with the three headers forged: the connection's own address; from
Cloudflare over IPv4 and IPv6: CF-Connecting-IP; from outside: the connection's own. The Host check: another name with
CF-RAY refused from loopback, taken from Cloudflare. The sign-in log writes a Cloudflare address as edge=, and the
panel's own filter run by the real fail2ban-regex counts the visitors' lines and not Cloudflare's. The System page no
longer lists loopback among the proxies. Four faults planted, all caught.

**KafkaSafetyTest**: Kafka and Debezium, without Kafka: Kafka Connect is a local HTTP server. A connector
name with shell characters is never used nor asked about (it ran as root through curl in sh -c), a
404 or a 409 is not "done", a Connect that does not answer is "not known" and not "no connectors",
no password in a log line, a free database.server.id, the time zone. The sites' MySQL users: which
SHOW GRANTS lines give the rights of change data capture, and who loses them (never a user an
existing connector logs in with). The connectors' own MySQL users: their names (at most 32
characters, one per connector), which users the panel may drop (only its own, never one a saved
connector names), what counts as this machine. A remote MySQL needs an encrypted connection. Kafka's
leftover processes by PID. install_kafka.sh: no pkill, the data emptied only when asked, Debezium
checked against its SHA-512, every error ends the script, no login shell, the lock put back on every
exit. The sources: no pkill or killall anywhere, Kafka Connect only through KafkaConnect.

**Ipv6WebTest** and **Ipv6SecurityTest**: IPv6, without network. A site's file listens on [::]:443 right
after 443 when the kernel has IPv6, and only then (SiteConfig's template; the files on the server follow the
kernel when the start draws them). Which families listen on a
port, from sockstat. A subdomain gets every A and AAAA of its parent (or its CNAME), an A does not block
an AAAA, a custom address must be public. MySQL's switch writes "*". A session goes on when the address
changes, not when the browser does. The limits per address count an IPv6 /64 as one. pf blocks the
metadata service over IPv6 too, lets the DHCPv6 replies in, and rewrites a pf.conf of before without the
old rule twice. The panel's certificate is valid for ::1.

**KafkaAuthTest**: Kafka's authentication, without Kafka. The pieces added to server.properties (PLAIN on
both listeners, the users in the configuration) and to connect-distributed.properties (the worker and its
clients as connect, files only from the authentication's folder, the REST API's password), and taking
them away. The heap setting keeps the REST password's JAAS once. The schema history and a connector's
MySQL password through files (0640, read back the same with odd characters, gone with the connector).
Every REST call carries the panel's password, the check "without" does not. The installer puts the
authentication back only on data that has its users; no password on any command line; every Kafka
command of the panel goes through KafkaAuth. A connector's MySQL password never goes into Connect's configuration in
clear (security review of 01/12/2026, F45): without the authentication, with a name the panel does not accept, or with
its file not written, the connector is refused.

**KafkaLocalTest** (as root on the VM, with Kafka installed) — what root does in kafka's folders, and who may answer on
Kafka's ports (security review of 01/12/2026, F18, F27, F28, F40, F45, F67, F86). The diagnostics' logs: Kafka
Connect's own log read by root without following a link and at most 32 KB, the last 40 lines; on the VM, links planted
in /var/log/kafka and /var/db/kafka to a file only root reads put nothing of it in the answer (they are read as kafka),
and a log without line ends gives at most 32 KB. The installation script's as_kafka run for real: the kafka user with
its group only, nothing of root's environment (LD_PRELOAD...), Kafka's random-uuid and format through it, a link
planted at meta.properties.tmp leaving the file of root's untouched; the chown of kafka's folders (the folders by their
path, then find -mindepth 1 -execdir chown -h: FreeBSD's find runs -execdir for a starting point in the current folder,
measured), a link becoming kafka's and not what it points to. pf live: the rule for 8083, 9092 and 9093 with kafka's
uid loaded; Kafka Connect stopped, nobody taking 8083 gets no connection and the panel's call to Connect gets no answer
(the listener received nothing), the same listener as kafka gets through; Connect started again. In the sources: the
diagnostics as kafka, the emptying, the format and the checks of meta.properties as kafka, pf's rule before Kafka's
restart. Twenty-two faults planted on the VM, all caught (with KafkaSafetyTest, KafkaAuthTest and PfPolicyTest).

**Fail2banCloudflareTest**: fail2ban behind Cloudflare, without fail2ban. The panel's action (a ban adds the
address once, an unban removes exactly its line, stopping empties the list) and the jail with both
actions; a jail written before gets the panel's action after its own, whatever it is, and the other jails
are untouched. The list: literal addresses only, IPv4 itself (also mapped into IPv6), IPv6 its /64, read
again when the file changes. A banned address gets a 403 that says how to free it (JSON for the API), the
page's handler never called; any other address goes on.

**HttpRedirectTest**: port 80, without nginx and without pf (nginx is a fake, pf is never touched). The
server on 80: a 301 to the same name over https, IPv6 too when the kernel has it, nothing else served. The
include in nginx.conf after the virtual hosts' one, once, never in a nginx.conf that is not the panel's
(nor in a comment). The switch: on writes the file and the include, off takes the file away, nginx -t
refusing puts everything back and leaves pf alone, pf follows after nginx.

**Ipv6OutboundTest**: IPv6 for what goes out of the panel, and IPv6 addresses in the host fields, without a
network (the sockets are on the loopback, nothing asks the DNS):
- HostLiteral: an IPv6 address bare or in brackets in its short form (RFC 5952), brackets in a URL, and a host
  field that refuses instead of cleaning;
- Outbound: IPv6 first only with no IPv4 default route and an IPv6 one;
- SmtpClient: the first address of each family, and the other family when the first refuses (a closed port on
  127.0.0.1, a listening one on ::1), with a host field that takes IPv6 and refuses the rest;
- the connectors: Debezium takes names only, so another machine's IPv6 address is refused with its own message,
  this machine is ::1 however it is written, brackets for JDBC;
- MySQL's certificate (an IPv6 public address as an IP, not a DNS name) and the console's address field.

**ServerAddressesTest** (ported from DaemoxCP Mail): the server's addresses. Reading ifconfig, netstat, sockstat and
Hetzner's network configuration; adding IPv6 on a simulated FreeBSD (every command answered as FreeBSD 15 does): live,
IPv4 untouched, rc.conf only after the probe, with a copy set aside and the step's log on disk (0600); when the probe
fails, the address is duplicated or the route refused, everything as before; removing IPv6 puts the previous rc.conf
lines back; the IPv4 clean-up refuses while IPv4 still works. In the sources: never `service netif` or `service
routing`, never pkill, never `sh -c`, SSH never touched. On the VM, as root (`-De2e.vm=yes`): the real ifconfig and
route with a documentation address, the interface exactly as before afterwards; the VM's router-advertisement route is
set aside for the test and comes back.

**AddressGuideTest**: the guide's steps towards each goal, one "now" at most, and why a step waits: pf refusing the
family this page comes in over, removing IPv4 without SSH on IPv6, the leftovers while IPv4 still goes out.

**IpFamilyTest**: what a family needs, the warnings, the family of a connection, pf in the kernel, and the choice with
pf faked: saved only when pf shows it, the previous one back when it does not.

**KafkaRemoteTlsTest** (from the project's folder; section 3 as root on the VM) — a connector to another
machine's MySQL, before it is made (security review of 01/12/2026, F11). The panel's own look at that MySQL went over
TLS with no check of the certificate, whatever mode the administrator chose, and with allowPublicKeyRetrieval: someone
in the middle got the replication user's password, verify_ca chosen or not. And a preset saved for this machine got a
site user's password from the server, kept it when saved again with another machine's host, and the connector sent it
there. It checks: the look's URL for each mode (required, verify_ca, verify_identity; none for a mode in clear; never
the public key fetched); a preset's password kept only for the host, port and user it was typed for; a preset for this
machine, new or saved again, keeps none, and those saved before lose theirs at the next start; the presets' list and a
preset say whether it is for this machine ("local"), so the page asks for no password there (05/12/2026: it did, and
its Create opened the editor instead); on the VM, against its
MySQL over TCP with a certificate of the panel's own CA and a wrong password, required sends the password while
verify_ca and verify_identity stop at the handshake, and with that CA trusted verify_ca goes through while
verify_identity stops at a name the certificate does not have (found at 127.0.0.1 through a hosts file of the child
JVM's own, where verify_ca goes through: the control) and goes to 127.0.0.1 as the certificate says (the panel's
self-signed ones name it; one made before did not); in the sources, no site user's password added to a request, the panel's CA
only for this machine's MySQL, the creation's look with the mode chosen, and the page offering no mode in clear to
another machine. Twelve faults planted on the VM, all caught.

**KafkaFollowupsTest**: Connect's validation read field by field (on the answer Kafka 4.3.1 with Debezium 3.6.1 gave
on the VM, Connect's own field without a value left out); waiting without the handlers' lock (another handler runs
meanwhile, the lock is held again afterwards); in the sources, the stream checks the MySQL before reading its tables,
reads a remote MySQL's tables from it over TLS, asks Connect to validate before creating, and waits for the snapshot
outside the lock.

**RootReductionTest** (stage 8 of ROOT-REDUCTION.md): the lists that say what the work part does stay true to the code.
The work part's routes, split routes and stream routes are routes of the panel, none in two lists, none the web part's;
every split action is an action of its route's handler (KafkaApi's table, MysqlConfigApi's cases) and the stream's
creations are operations the stream starts; the work part's programs are exactly the five reviewed ones; every root
operation is used only by routes of the work part and is checked by name in WorkOpsTest.

**PhpFpmReloadTest** (handlers.php, as root on the VM; not in the suite: each reload gives PHP-FPM's master a new pid,
and the suite compares the services' pids): a reload done only once the pid file names the new running master; the
moment after a restart reproduced (the pid file away for two seconds) and the reload done the second time; PHP-FPM not
answering at all (away for the whole reload, however long its commands take) and false, not a hang. It never puts a pid file back over a newer one.

**ReleaseCheckTest** and **CloudflareRangesTest** (stage 7a of ROOT-REDUCTION.md) also check the work part's answers as
root keeps them: a newer release rebuilt from its checked fields, an error from the known codes; another instant, a link
not built from the tag, an older or a pre-release version for a stable panel, a tag of another shape, an unknown error or
no answer: "invalid". Cloudflare's lists through root's own filters: a line of another shape, too few ranges, a v6 range
among the v4 ones, a failure naming another address or with a line break: thrown away.

**KafkaOperationTest**: one operation that changes Kafka at a time. The turn taken once, refused to a second one
with who holds it, released only by its owner; a job in its own thread releases it when it ends, also when it fails;
every action that changes Kafka takes it, none that only reads; of the handler's table (CLASS-SPLIT.md stage 3) the
actions that take it are exactly those that change Kafka, and the route's permissions name only actions of the table.
In the sources (the whole package): the jobs receive the turn, the creation
gives it back before the snapshot's event and its wait, the reset runs outside the handlers' lock, a deletion with its topics takes
the connector's offsets away first.

**KafkaInputsTest**: what the Kafka page sends, checked on the server, as found running every Kafka action on
the VM with Kafka installed (28/11/2026). The broker's message sizes: whole numbers from 1 MB to 100 MB, the replicas'
fetch at least the message (-5 had been written into server.properties and Kafka stayed stopped). One rule for every
description (the form, the presets, their import, the update): MySQL's, without spaces at the ends. A preset's name
and base name refused, never cleaned. A small database's size rounded up to megabytes (under half a megabyte it was
0). In the sources: the connector made from the page writes its row, the memory's file goes through no fixed name in
/tmp, "start all" waits for both services. Five faults planted in the classes, all caught.

**KafkaUninstallTest**: Kafka uninstalled on a simulated FreeBSD in a temporary folder. Only bash installed
automatically and needed by kafka alone goes with it; /etc/hosts loses exactly the lines the installation noted, once
each; the whole uninstall (services, settings, packages unlocked then removed, folders, hosts lines and their note, user
and group) leaves someone else's cron file and the saved backups; a package that does not go stops everything after
it; the installation notes its hosts lines where the uninstall reads them, and makes no folder the uninstall forgets.
The connectors (each deleted with its MySQL user, then the users left over, before the services stop), a Kafka Connect
that does not answer, and the kafka user's processes left after the stop are answered by a fake (KafkaUninstall.Live),
and the uninstall reaches them only through it: until 29/11/2026 this test reached the real ones, and on the VM, where
Kafka runs, the suite ended the real Kafka and Kafka Connect.

**KafkaReportHeapTest**: a connector failed when one of its tasks failed; the report's Kafka section (counts, failed
connectors by name, Connect not answering, nothing without Kafka, the connectors whose state was not read said); the
disk space not read said as such, never an empty line; the heap at the installation (an eighth of the memory, 512 MB to 2 GB, only the first
time, before the authentication joins Connect's options).

**What is not read is never "nothing"** (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 354), in the tests
of the classes that read it: **Fail2banTest** (a jail.local or pf.conf that is not UTF-8 never written again with the
panel's part alone; fail2ban's client that did not answer never "nobody banned"; the banned list not read kept by the
web part), **JailUpdatesTest** (pkg upgrade -n and pkg audit exit with 1 when they find something and when they fail:
an empty list only with 0; the update refused before its snapshot), **SiteLimitsTest** and **PfPolicyTest**
(/etc/passwd or hw.ncpu not read: rctl and pf left as they are), **CloudflareDnsTest** and **CloudflareListTest** (an
account not asked, a parent's records not read, the accounts' table not read, a page of a list taken for all of it),
**CloudflareApiTest** (the accounts' table that cannot be read: the page's list refused, never "no account"),
**SiteUserTest** (/etc/passwd not read: no list, never an empty one). **MockKeysTest** accepts, besides the tools'
options, the names the server passes through as another program gives them (MySQL's status, checked against the code
that passes them) and the placeholders of the pages' texts (checked against lang/en.json).

**PfFamilyTest**: pf with the family: the services' rule with it, the other family refused at once on the same ports,
SSH never with a family, the panel's Cloudflare-only rule too; from one family to another the file stays the panel's.
On the VM, the real `pfctl -nvf` accepts every file.

**MysqlSslDirTest** (as root): the folder of MySQL's certificates must let mysqld in, or MySQL starts without TLS and
every SQL import fails (until 25/11/2026 the installer made it root:wheel 750), and it must be root's (until 28/11/2026
the TLS settings ran chown -R mysql:mysql on it, and a link the mysql user put there made root's chmod open a file of
root's to everyone). The rule that decides who enters (the owner's rights for the owner, the group's for the group, the
others' otherwise); on real folders: root:mysql rwxr-x---, o+x kept, a link in place of the folder not followed, nothing
at the second start; a folder as chown -R left it, with a link, a hard link and a dangling link in it: the links
removed, never followed, the file of root's untouched, mysqld's files root:mysql (key 0640), the CA's key root:wheel
0600, client/ root's, read as before (0755, its file without write for the others: a site of FreeBSD Web Panel still
reads it, nobody else writes) until MysqlSharedCerts takes it once the accounts have their own certificates, then root's
alone (0700, files 0600, secure(true)) and nothing opens it again (20/12/2026; from 30/11/2026 the work part's, before
that readable by every user, its private key included), accounts/ and each account's folder the work part's
(root:daemoxcp_work 0750, the account's file 0640, a link in it removed) and the folder o+x so that the work part passes
through, root's alone (0700, 0600, no o+x) without a work part, clients/ 0700; and the installer, which makes the folder
root:mysql 750 before the first certificate and gives no file to mysql. The CRL mysqld reads (ca-crl.pem) root:mysql
0644, OpenSSL's database of what was revoked (crl/) root's alone. Five faults planted (client/ as before, wheel instead
of the work part's group, o+x not added, crl/ like any file, the CRL not mysqld's), each caught. MySQL's certificate made by
the installer's own lines, run by the test (27/12/2026): a client that checks 127.0.0.1, ::1 or localhost takes it, one that
checks another address does not; made as until then, without names, it is refused, and names() tells one from the other for
every kind of public address.

**PhpJailsTest** (PHP-JAILS.md stage 1, 30/11/2026) — one jail per PHP version, made and removed by the panel as
root. The pure parts: a package's name and its version (8.10 newer than 8.9), the versions offered (the two newest
final ones, a release candidate is not one, plus a version whose jail is there), the release and its folder on
download.freebsd.org, base.txz's hash in the MANIFEST, the jail's configuration (the host's addresses, devfs's jail
rules, no `allow.*`, its fstab, rc inside), its rc.conf, the host's extensions, `php -m`'s modules. Then make and remove
against a fake system that answers each command: base.txz extracted only after its hash; the catalogue fetched before
asking which extensions exist; PHP-FPM's example pool (127.0.0.1:9000) removed; a failure at any step (the MANIFEST,
freebsd-update, the jail's start, the packages) leaving nothing, base.txz not the MANIFEST's never extracted, the
jail's FreeBSD not the host's undone, a host not on a release or not on ZFS refused before anything; the dataset never
destroyed while a site's folder is mounted in the jail; a removal refused for the default version, a site's pool or a
mounted folder. In the sources: the version's shape at the root part, the package turn and the restart's wait, the
check at every start. Ten faults planted, each caught (one of them, the root part's shape, by RootGateTest). On the
VM (the test kit's phpjails.js): a version's jail removed and made again from the PHP page's buttons, the page and the
system agreeing, what refuses, a stopped jail started again by the panel's start, and after a reboot started by rc
with nothing left for the panel.

**SitePhpTest** (PHP-JAILS.md stage 2) — a site's PHP moved into a version's jail and back, against a fake system that
keeps the mounts, each jail's users and the sockets that answer. The site starts as CreateVhost makes it, without
tmp/: the move makes it, its user's, before the mounts; the site's folder gets root:www 751 before the mounts too, so
its copy in the jail is root:www 751 at once (with a new site's folder root's alone until its isolation ends, a copy
made before gave "File not found." from the site's PHP). The choices (host, default, a version) and what
default means; where the site's PHP runs, read from its nginx configuration. Into the jail: its user with the host's
UID and GID, its folder at the same path and in the jail's fstab, MySQL's socket folder read-only with PHP's default
socket there, its pool, PHP-FPM on; nginx pointed at the jail's socket; the order (the jail's socket, then nginx -t and
its reload, then the host's pool removed); the choice saved; the same again moves nothing. Back to the host: nothing of
it left in the jail, the jail's PHP-FPM stopped with its last site. A failure at each point (nginx -t, nginx's reload,
PHP-FPM refusing the pool, the folder not mounted, PHP-FPM not starting) leaves nginx at the host's socket, the host's
pool there and nothing in the jail; a user of the same name with another UID in the jail refused; a version without a
jail and a site without its user refused. The folders on the way to the site's folder in the jail as the host's
(rwxr-xr-x, though the test runs with the panel's umask 077 and the host's are set as a server's), a link on the way
refused with the site's user out of the jail again, and a jail made before the fix given the host's again by the start,
the mounted folder itself never touched. A site deleted after its nginx configuration leaves its jail. In the sources:
isolating a site in a jail keeps it there, a deleted site leaves its jail, the root part's shape of a choice, nginx's
workers of before waited for before the old place goes.

**MysqlSocketTest** (as root on the VM) — MySQL's socket moved to `/var/run/mysql`, with a fake MySQL that "restarts" by
opening a real unix socket where its configuration says: the move (configuration, one restart, the new socket waited
for, the folder mysql's 0755, then PHP's default socket written in the panel's PHP file, no link in /tmp: root writes no
fixed name there, RootTempFilesTest); the second time nothing restarted; the folder made again at a start; MySQL not
coming back with the new socket (the configuration removed, restarted again, its socket in /tmp, PHP's file not
changed); MySQL not running and the folder a link refused with nothing written; nothing at a start before any move.
Since the clean install of 01/12/2026 (stage 8): a new server's MySQL, whose my.cnf includes no conf.d, is there by its
my.cnf alone; the move makes conf.d next to it (rwxr-xr-x) with my.cnf's `!includedir` line, the rest of my.cnf as it
was, the line not added twice; with neither my.cnf nor conf.d MySQL is not installed and nothing is done.

Eleven faults planted for stage 2 (the old pool removed before nginx, nginx refused with nothing undone, a user of
another UID taken, the folder not in the fstab, MySQL's folder mounted read-write, a deleted site left in its jail,
isolating moving the site back, no wait for nginx's workers, MySQL left on the new path after a failure, a wider shape
of the choice, a site in a jail taken at every start for one not isolated), each caught by its own test (isolating
moving the site back first escaped a check that read only the source, now a test of the behaviour). On the VM (the test kit's sitephp.js):
the site moved from its page into PHP 8.5's jail and back with 120 requests during each move, all answered; MySQL as
"localhost" from the jail; after a reboot the site served from the jail.

**SitesToJailsTest** (PHP-JAILS.md stage 3) — the PHP page's step "every site to the jails" and its way back, against
fake jails, fake moves and a fake rc that answers as FreeBSD's does (measured: once rc.conf says NO, `stop` and `start`
say "Cannot ...", exit 0 and do nothing; `status` answers). Forward: the default version's jail made first; the setting
that sends new sites to the jail set before the first site moves; each site moved one at a time; a site made meanwhile
that still lands on the server's PHP moved too; then the server's PHP-FPM switched off and stopped with `onestop`, and
checked; the step again moves nobody and does not make the jail again. A site that does not move: named, the others
moved, the setting put back and the server's PHP-FPM left on. A stop that fails: said, the setting kept, the step
again finishes it. Nobody on the server's PHP: the step only finishes. The jail not made: nobody touched. Back: the
server's PHP-FPM switched on and started before anyone moves, the setting cleared from the start, a site landing in a
jail meanwhile moved too; a PHP-FPM that does not start switched off again with nobody moved; refused once the server
has no PHP. The Home's PHP-FPM once moved: its state and its restart are the PHP-FPM of each jail that holds sites, not
the empty jail's nor the server's; with no site yet, its state is the default version's jail. SitePhpTest's section 6b: a new site after the move goes straight to the default version's jail, its page
no longer offers the server's PHP, and a request for it all the same is refused where the move happens, the site left
in its jail.
The four texts asked and shown before a site goes into a jail name MySQL's restart and what the sites with a database do
meanwhile, in both languages.

**JailFilesTest** (PHP-JAILS.md stage 4, as root on the VM) — a jail's files as the server's root reads and writes them,
never through a link, against a fake jail and a fake server file (a master.passwd): plain files read, replaced with
their permissions kept (a new one rw-r--r-- whatever the umask), made only when absent, listed; the file itself a link
(not read, replaced by a file of the jail's, a new file not made in its place, its permissions left alone, the link
removed and not what it points to, listed as neither file nor folder); a folder on the way a link (read, replaced,
made, removed, chmod and listed: each refused, the server's folder untouched); a path with ".." or outside the jail;
someone else's file left alone, root's made readable once. Each time the server's file stays as it was.

**PhpTargetTest** (PHP-JAILS.md stage 4) — the PHP the PHP page acts on: which there are (the server's while installed,
each version's jail, with its sites) and the one the page opens on (the server's before the move, the default
version's jail after it or with no PHP on the server, never a version with no jail); a jail's commands inside it
(`jexec`, `pkg -j`, php as the jail's nobody with `jexec -l -U nobody`), the server's as before (php through RunAs);
its files below the jail's folder, a php.ini that is a link not read and replaced by the jail's own; its PHP-FPM
processes by the jail's id (not every php-fpm of the server, not every process's memory). In the sources: nothing of the
panel calls forTest.

**PhpPageTargetTest** (PHP-JAILS.md stage 4) — the PHP page on a version's jail, a fake jail and fake commands: php.ini
made from the jail's template, saved with a copy root's alone, checked against the jail's own extensions (one only the
jail has accepted, one it lacks refused); its quick settings; its copies listed and restored, a name not of a copy
refused; its error log read and emptied; no www pool in a jail; PHP-FPM restarted and reloaded inside the jail (the
jail's pid file), its processes and pools; an extension installed with `pkg -j` for its version, its ini made in the
jail's scan folder (one outside /usr/local/etc not taken), one not on the list refused with nothing asked; php.ini and
the error log links to a server file never shown, never written through. In the sources: every action that acts on a
PHP takes the chosen one, every change is in the audit log, the root part takes `phpTarget` only with its shape.

SitesToJailsTest's section 6 (stage 4): the default version 8.4 -> 8.5 with the sites on Default moved and one fixed on
8.4 left; the same again moves nobody; a site that does not move puts the default of before back and the site moved
before back with it; a version with no jail refused. SitePhpTest (stage 4): the jail's users and rc.conf changed inside
the jail (`jexec pw`, `sysrc -j`), never through its files (`pw -R`, `sysrc -f`); links the jail left in the pool's
place and at the fixed temporary name of before (the server's file untouched, the pool a file of its own); the jail's
pool folder a link to a server folder (refused, nothing written there, the rest of the move undone all the same).
PhpFpmReloadTest now reloads the first PHP whose PHP-FPM runs (on the VM, PHP 8.4's jail, its pid file below the jail).

**JailCronTest** (PHP-JAILS.md stage 5) — a site's cron in the jail its PHP runs in, with fake crontabs and fake
commands: a crontab following its site (to a jail, from jail to jail, back), installed where it goes before it is taken
from where it was; a jail refusing it (left on the server), the server not letting it go (the new copy taken away again:
no job twice), a different crontab already there (both left); a jail's crontab read without crontab's header, a link
in its place neither read nor listed. Each jail's cron: on in rc.conf, the panel's system crontab (newsyslog and
save-entropy, no periodic nor adjkerntz), its allow file with its own sites' users only (rw-------), started; the second
time nothing; its system crontab a link to a server file replaced, the server's file untouched. At a start every site's
crontab put where its PHP runs, the second start moving nothing. "Run now" in the jail (`jexec -U`, then `env -i -C` in
the site's folder, no chroot); the server's allow file without the users whose cron is in a jail. In the sources: the
Cron page reads, installs, removes, lists and logs a site's crontab in its jail; the move follows the crontab before
the old place goes and keeps a copy when it cannot; a new jail has cron on and every start checks the jails' cron.
SitePhpTest (stage 5): its crontab into the jail with the site, back on the server before its user leaves the jail,
and a copy among its versions when the server refuses it; the test writes its own allow file, never the server's.
RootEscapesTest: no `ps -o a=,b=` anywhere in the sources (FreeBSD makes ",b=" a header).

**JailUpdatesTest** (PHP-JAILS.md stage 6, part a) — a PHP jail's FreeBSD patches and packages with a snapshot first,
against a fake system that keeps the jail's patch level, its packages to upgrade, its snapshots with their sites, its
PHP-FPM and a site's crontab: a patch level and pkg upgrade -n's list read; the state for the page (behind, a package,
a vulnerable one); an update in its order (snapshot recording the sites, freebsd-update -j, pkg -j upgrade, php-fpm -t,
a graceful reload never a restart, php as the jail's nobody), nothing to do without a snapshot, the last three kept;
another release and a jail newer than the server refused before anything; pkg failing after the patch, and PHP-FPM not
reloaded, each putting the jail back to its snapshot (stopped, rolled back, started); the way back by hand keeping a
site's crontab written since, a name not of the panel's refused, and refused when a site moved into the jail since. In
the sources: jobs with the package turn, confirmed, audited; the snapshot's shape at the root part; only the state a
read.

Thirteen faults planted for stage 6a (the snapshot after the patches, a restart instead of a reload, no way back on a
failure, a snapshot when nothing is to do, every snapshot kept, back whatever the sites, the sites' crontabs lost on
the way back, another release updated, a jail newer than the server updated, rolled back with the jail running, the
snapshot without its sites, any snapshot name at the root part, the update a read), each caught; "rolled back with the
jail running" first escaped a check that compared positions in the commands asked (a missing one is -1), now required.
On the VM (the test kit's `jailupdates.js`): see PHP-JAILS.md section 11.

Stage 6b adds the release upgrade to **JailUpdatesTest** (the fake system keeps the jail's release too, and a snapshot
records it): the panel's freebsd-update configuration made from the server's (its key and server only if well formed,
the world only, nothing merged, root's alone); the state offering the upgrade only when the server is on a newer
release, and neither the upgrade nor the update for a jail on a newer one; an upgrade in its order (snapshot,
`freebsd-update -r` to the server's release with its questions answered on its input, installed until nothing is left,
the reload); across a major version the packages reinstalled after the first install, and not on a minor one; the jail
on the server's release or a newer one (15.2, 16.0) never touched; freebsd-update failing, and PHP-FPM not reloaded
once the jail is on the new release, each putting the jail back to its snapshot (stopped, rolled back, started: the
release of before back). **JailFilesTest**: a folder not there yet (a jail just extracted) is "not there", not an
error. **PhpJailsTest**: base.txz's download stalling twice taken up where it stopped (`fetch -r`), and three tries at
most before undoing.

Nineteen faults planted for stage 6b (the server's merges kept, a key line taken as it is, the configuration readable
by all, no snapshot before the upgrade, one install only, no reinstall across a major version, a reinstall on a minor
one too, no answers on its input, to the jail's own release, no way back after a failed upgrade, the same release
upgraded, a newer major taken back, newer offered both ways, the release upgrade unconfirmed, the release upgrade a
read, a missing folder an error, the download tried once, started again from zero, a resume on the first try), each
caught; "no way back after a failed upgrade" first escaped (the failure came before the release changed, and the check
read only the message): the fake snapshot now records the release, the rollback's commands are required, and a failure
after the install must bring 15.0 back. On the VM (the test kit's `jailrelease.js`): see PHP-JAILS.md section 12.

That round found a jail's removal failing right after its upgrade (a stopped jail stays dying a while, its dataset
busy) and leaving a dataset the panel no longer knew. **PhpJailsTest** now has a fake jail that stays dying: waited
out, then destroyed, and only then forgotten; still dying after two minutes, nothing destroyed nor forgotten; its
dataset not destroyed, the jail still the panel's, removed the second time. Three faults planted (a dying jail not
waited for, still dying and destroyed all the same, forgotten before its dataset goes), each caught.

**HostPhpTest** (PHP-JAILS.md stage 7) — the server's own PHP removed once every site runs in a jail, and its way back,
against a fake pkg (installed packages, their locks, who depends on whom; pkg delete refusing a locked package as pkg
does, or failing halfway), a fake rc and a fake /usr/local/etc with a link in it to a file of root's: refused before
anything while the sites have not moved, a site is still on it, its PHP-FPM runs, the default jail is not running or
another package depends on PHP (named); the state for the page; a removal in its order (Default written down, the
configuration kept in root's folder rwx------ without following the link, the list to lock again on disk before each
unlock, pkg delete, what it left removed, nothing else of /usr/local/etc touched); the way back (the same packages and
locks, the configuration put back where pkg installed none, PHP-FPM left off); pkg delete failing halfway (what went
installed again, the locks back), and failing halfway with no network (the way back offered for the missing ones, and
it installs only those). **PhpJailsTest** adds the reference for a new jail: the server's PHP without a php.ini gives
the panel's own; no PHP on the server, the default jail's extensions and php.ini; no jail running either, the panel's
own extensions and php.ini. **SitesToJailsTest**: a new server (`fresh`): one with its own PHP left to the PHP page,
one without gets 8.4's jail and every site to come, a jail not made leaves new sites where they were and the step can
run again. **SitePhpTest**: a site goes into a jail without MySQL, and MySQL installed afterwards reaches it.
**SoftwareVersionsTest**: PHP only in its jails, the newest shown and both named, odd folders never asked.
**SiteLimitsTest** and **SitesIsolationTest** now check that the installer puts no PHP on the server. PhpJailsTest
also checks that a jail just made has the panel's cron (system crontab, cron on and started, through the fake: never the
VM's real jails) and that a removed jail's console log goes with it while another jail's stays.

**Stage 8, the clean install from the README** (01/12/2026, a VM reset to a fresh FreeBSD 15.1): see PHP-JAILS.md
section 14. Found there and covered since: **MysqlSocketTest** (above: MySQL found by its my.cnf, conf.d made);
**WelcomeTest** (new): the console's message window wraps its text at 100 columns between words, its own line breaks
kept, nothing lost, on the emergency code's text in each language, and the window shows the wrapped text.
**PfPolicyTest**'s real pfctl reads Cloudflare's table from a file of its own (a clean install has none until the panel's
name goes through Cloudflare); **ChildUmaskTest** skips, saying so, the services' data folders when Kafka's or MySQL's
user is not on the machine.

**PfConfFileTest** (as root on the VM) — /etc/pf.conf replaced in one way only (PfConfFile, #320, 18/12/2026, as in
DaemoxCP Mail). Before, PfPolicy's way back wrote the old text over pf.conf in place, and Fail2ban wrote its anchor in
place and left a file pf refused to load, so pf refused it again at the next boot and every port stayed open. With a
stand-in for pfctl that checks with the real `pfctl -nf` and answers the loads as the test says, it checks: a text pfctl
refuses leaves pf.conf the same file with the same bytes and mode, with no copy and no new file left; an accepted one
replaces it in one step with the owner, group and mode it had, after a copy of the one before in a folder only root
reads (0700, the copy 0600), two copies in the same second not written over each other; a missing pf.conf is created
0644 with no copy; Fail2ban's old test copies left by a kill are removed, one of a test in progress stays; a load pf
refuses puts the text of before back, with its mode, and loads it; a disabled pf is not asked to load; a link in place
of pf.conf is not written through; in the sources, no statement writes pf.conf outside PfConfFile, PfPolicy and Fail2ban
go through it. Eleven faults planted on the VM, all caught.

**RcValueTest** (anywhere; on FreeBSD against the server's own `/etc/rc.subr`) — a switch of rc.conf read as FreeBSD reads it:
`true`, `on` and `1` are on, like `YES`. No source of the panel compares with `YES` alone.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.util.RcValueTest

**ProcessStopTest** (anywhere) — a program the panel started is stopped also after the clock was stepped. On FreeBSD a
process's start time moves with each step of the clock (ntpd's, or a virtual machine's that slept), and Java, which looks
at it before it signals, from then on stops nothing and says nothing: a command past its limit stayed there for good
(measured on 23/12/2026; two seconds are enough). The clock is not touched: Java's note of the start is moved in a second
Java that may write there, and first it is checked that Java alone then stops nothing. Also with what it started: the
process first, because a shell whose command is stopped goes on with the next one. In the sources nobody stops a program
in another way.

**CommandTimeLimitTest** (as root on the VM, MySQL running) — every command the panel runs has a time limit that
really fires, or a reason written in the test (MAIL-PARITY.md stage 4, 18/12/2026, as in DaemoxCP Mail). Before, the
System page's job commands had no limit, never read their output (a command that wrote more than a pipe holds stopped
for good) and had an input never closed; the Kafka upgrade, the move to KRaft and mysqldump read to the end and waited
forever; eight places read the output first and only then waited, so their limit never came. It checks: Shell.pour
gives each line as it comes, keeps the first 256 KB, and at its limit stops the command and what it started; a
command's input is /dev/null; runOutputOnly drops the errors; runWithBytes writes the bytes as they are, and two
megabytes nobody reads do not hold the limit back; with the limits shortened, the job commands, the package jobs,
pkg's branch and plan, the rc.d script's checks, the rename, crontab (its text as ISO-8859-1 bytes), the Kafka jobs,
the services page's script and a mysqldump that hangs all stop at theirs; in the sources, every wait without a limit,
every output read before a timed wait and every process built by hand outside Shell has its reason, and no reason is
left without its code. Nineteen faults planted on the VM, all caught.

**ShellValuesTest** (on the VM: part 2 runs sh) — values out of the shell's text (MAIL-PARITY.md stage 5, 18/12/2026,
as DaemoxCP Mail's SHELL-VALUES.md). A script given to `sh -c` is text written in the source, and every value goes in
as a positional parameter, read as "$1", "$2" or "$@" (`Shell.runShellWith`, and the panel's own ways to a script with
their values: `SystemApi.run` and `out`, `RcService.sh` and `ok`, `PackagePlan.run`, `SystemStatus.run`,
`ProductRename.sh`, `PackageUpdates.outcome`, `SystemPackages.runInLog`, `KafkaAuth.run`). Before, 110 scripts in 18
files pasted a value into their text (a package's name, a path, a copy's folder, a service's name); each was checked
before, but a value with a quote, a ";" or a "$(" that got past one check would have been shell code, run as root. It
checks: the reading of the sources can fail, case by case (a value pasted in, a method that passes its parameter on as
the script, a constant built from a value, a call in a comment); a value that would be code in a line (`a; touch`,
`$(touch)`, quotes, a `*`, a space, a new line) comes back as it was and runs nothing, through Shell.runShellWith and
each of the panel's ways to a script; empty package names are left out as the joined line of before had nothing there;
in the sources, the methods that take a script are found by reading them, and every script of the panel is fixed text.
Twenty-eight faults planted on the VM (twelve with MySQL 8.4's group, sixteen with the rest), all caught.

**PageLandmarksTest** (the template's accessibility, r9, after the clean install) — every page has one `<main>` that
it closes, and no `<div id="main">` is left; the skip link goes to `#main`; every Font Awesome icon written in the pages,
their scripts and the Java that draws HTML (more than 800) is hidden from screen readers; a button or a link made of an
icon alone has a name (aria-label or title). Three faults planted (a page back to a div, an icon shown to screen
readers, an icon-only button without a name), each caught.

**SiteFilesTest**, who runs the file manager and the site backups: since 01/12/2026 also a site whose PHP runs in a jail
(every site once moved, and every site of a new server), whose pool is in its version's jail and not on the server: its
own user, not root (measured on the VM before the fix: a file made from the Files page came out root's); no pool there
yet, a link where the jail's pool is, or its place not known: root, as before. Four faults planted with the name check
above (the jail's pool not looked for, read through a link, a new site's name not checked, any name accepted), each
caught; on the VM (the test kit's `filesowner.js`): a file from the Files page is the site user's, a backup holds its
files, a site named "config" is refused with the panel's folder untouched.

Twenty-six faults planted for stage 7 (removed with the sites not moved, with a site on it, with its PHP-FPM running,
with the default jail down, another package taken away too, Default not written down, unlocked without the list, the
configuration not kept, a link followed into the copy, a half removal left as it is, the locks not put back on a
failure, the way back starting PHP-FPM, without the locks, installing everything again, the reference always the
server, a jail not running, the panel's php.ini with the server's sessions folder, a new server with its own PHP made
over, new sites to a jail not made, no jail without MySQL, MySQL installed later not in the jails, the jails' versions
not read, any folder taken as a jail, PHP back in the installer, a new jail without the panel's cron, a removed jail's
console log left behind), each caught; "unlocked without the list" first
escaped (the test only saw the list gone at the end): the fake pkg now records whether the list was on disk at each
unlock. On the VM (the test kit's `hostphp.js`): see PHP-JAILS.md section 13.

Sixteen faults planted for stage 5 (the crontab removed before it is installed, the new copy kept when the old one
stays, a different crontab overwritten, periodic kept in the jails, every site in every jail's allow file, no crontab
moved at a start, a jail's crontab read through a link, "Run now" on the server for a jail's site, the server's allow
file with the jails' users, the crontab moved after the old place, no copy kept when it cannot follow, the user not
allowed on both sides during the move, the old place dropping the user before it leaves, the Cron page reading on the
server only, cron off in a new jail, `ps` with its columns in one `-o`), each caught. On the VM (the test kit's
`cronjails.js`): see PHP-JAILS.md section 10.

Twenty-one faults planted for stage 4 (folders followed through links, a link in a file's place written through, a link
read, a jail's file read by the server as it is, a jail's command run on the server, pkg of the server for a jail, php
as the jail's root, `jexec -l` for php in a jail, every php-fpm of the server counted, ps with its columns in one `-o`,
php.ini checked against the server's extensions, any name restored, a www pool written in a jail, an action not taking
the chosen PHP, a change of a PHP not in the audit log, the default not put back, fixed sites moved with the default,
the Home's actions not in the audit log, the jail's rc.conf changed from outside, the pool written with a fixed
temporary name, the rest of the undoing skipped after the pool), each caught. On the VM (the test kit's
`phpversions.js`, and `sitesjails.js` again): see PHP-JAILS.md section 9.

Nineteen faults planted for stage 3 (the server's PHP-FPM stopped with a site left on it, back without starting it,
the setting never set, set only at the end, kept when a site stays, the jail not made first, the sites not counted
again, the stop not checked, `stop` instead of `onestop`, rc.conf left on when the start fails, a new site sent to the
server's PHP after the move, the server's PHP offered or accepted after the move, the shared socket of a new site not
taken for the server's PHP, the Home's state of the server's PHP-FPM after the move, the Home acting on every jail, the
folders on the way left to the umask, the mounted folder itself changed, no repair of them at start), each caught. On
the VM (the test kit's sitesjails.js): the PHP page's step with two sites, making PHP 8.4's jail first (440 s, the
base downloaded), then without it (5 s), every request on both sites answered 200 during each move; a site created
after the move straight into the jail; the server's PHP refused by the server; the Home showing the jail's PHP-FPM and
restarting it; the way back; "Finish" after the server's PHP-FPM was started by hand; the audit log of each; then three
reboots, the server's PHP-FPM still off, the jails started by rc, the site answering from the jail once its jail is up.

**MysqlCrlTest** (as root on the VM; 30/11/2026, the owner's "yes, go ahead") — one MySQL client certificate revoked
without touching the others. Serials as OpenSSL's database writes them, and the new ones (128 random bits: until then
five digits from the clock, which could repeat, and a CRL revokes by serial); the CRL's end read from openssl; MySQL's
configuration with its ssl-crl line only in [mysqld], once, removed when there is no CRL. With the real openssl in a
folder of its own: nothing without the panel's own CA (no key, or a key that is not its certificate's); the CRL made
root:mysql 0644, OpenSSL's database root's alone, the second time the same file; one certificate revoked: refused by
openssl verify -crl_check (what MySQL does), the other taken, again not an error; a certificate of another CA or not a
certificate refused, nothing revoked; the certificates every user could read marked, unmarked when revoked; a CRL of
100 days, of another CA, or removed made again with the revocations kept; a new CA starting afresh; links (the database
folder, one of its files) never followed.

**MysqlAccountStateTest** (on the VM) — what the databases page says of each account's certificate
(MYSQL-ACCOUNT-CERTS.md 3.6, stage 5, 19/12/2026): its own only when MySQL requires the account's own subject and the
panel's CA, with the copy's end in UTC and the days left; under 60 days (the panel's own renewal) ending, 60 days and a
few hours still its own; ended, with 0 days; bound with no copy, missing; not read, unknown and nothing else; another
account's subject, the SSL page's subject of before, another CA, the subject alone, no CA of the panel's, a name the
clause cannot quote, a cipher: never said as its own; SSL, X509 and NONE each in its own word. A site's account's files
where its jail sees them, the same paths the copies are written to, host 127.0.0.1 and MySQL's port.

**MysqlAccountsTest** (as root on the VM) — every MySQL account opens only with its own certificate
(MYSQL-ACCOUNT-CERTS.md, 19/12/2026). The rule: a site's account and one of this machine always with their own
certificate (`REQUIRE SUBJECT ... AND ISSUER`), an open one with no site only while the switch is on (TLS alone
otherwise), the old X509 or SSL without the panel's own CA, the accounts made by hand by the switch from outside
(never over a requirement of someone's choice) and left on this machine; no quote or backslash
ever quoted into the statement. The store: nothing without the panel's own CA; one year whatever the account is for,
ECDSA P-256, client authentication only, its subject apart from the panel's and Debezium's, the work part's alone; quiet
the second time; made again when given to a site, moved to another, revoked, its key replaced, another account's
certificate in its file, less than 60 days left (for a site and for outside alike), unreadable, or of a CA made again,
the one replaced revoked and the CRL put in use; a certificate for outside (the SSL page's): the account's subject, two
years, its key its own and in no file afterwards, the panel's copy untouched, refused for an account the panel did not
make and without the CA's key; the certificates for outside of an account gone revoked, each once, kept while the panel
has it (another name's row, an ended one, another CA's never; another key in place of the CA's: said, none revoked; the
saved list not read: said); a link in place of a folder or of a file removed, never followed; forgotten: revoked and
removed. With PANEL_SECRETS, on the real MySQL: each kind of account written as the rule says, the account a connector
of before still uses left and counted, the second run quiet, the switch off, a certificate forgotten when the panel no
longer has the account, nothing done when the panel's list cannot be read, a host move with the clause it is given; the
SQL import's client in with the account's certificate, another account's or none refused (1045), a certificate for
outside let in as the account's beside the panel's copy, kept through the runs, the switch off included, and revoked
when the account leaves the panel's list; an account given to a site (its own certificate, made for the site) and taken
back (open, no site, the switch off: TLS alone, the site's certificate revoked and removed), a site the panel does not
have refused, one a connector uses not moved, a site the panel no longer has read as none. The writers in the sources
(the certificates for outside revoked with a deleted account and at every rule applied): the creation, the site's change
(root first, the list after), the site's deletion, the deletion, the import, every start.
Since stage 5 (MysqlBoundAccounts, 19/12/2026), the accounts made by hand bound to a certificate of their own. Without
MySQL: why one cannot be bound (a name or a host the panel cannot write, a connector logging in with it, a CA not the
panel's: its key missing, a key not its own, no CA at all); a bound one the panel's list now has loses its row, one
gone from MySQL too unless its certificates cannot be read to revoke (kept for the next start); the bound list not
read: nothing done; bind and unbind hold MysqlAccounts' lock. On the real MySQL: one made by hand listed with each
host in its own word, "not the same on every host"; one with a cipher of someone's choice listed but not bindable, and
left as it was by the start's run, the switch off and on; the panel's and MySQL's own never listed; its certificate's
record not kept, or a failure half way: both hosts as they were, the certificate made revoked, no row; refused for one
of the panel's, one MySQL does not have, a name the panel cannot write, a requirement of someone's choice; bound: both
hosts require its own subject and the panel's CA, what each required kept, the certificate kept without a key, MySQL
lets it in with it, refuses no certificate and another subject of the same CA, bound again refused; the start's run
keeps it bound and its certificate valid; a second certificate for it taken; the maker for the panel's accounts alone
still refuses it; its certificates not readable to revoke: giving it back stops before anything changes; given back:
this machine's host NONE again, the open one as the switch says, both certificates revoked, given back again refused;
one dropped from MySQL: its row gone and its certificate revoked at the next run; the bound list not read: the
accounts made by hand left as they are, none listed, none bound. An exception other than the one a check waits for is
said and the check stays red.

**RolesTest** (stage 5): binding an account made by hand to its own certificate and giving it back are
`services.manage` with a recent confirmation (a key is given once), their list `services.view`, not a change.

**MysqlSharedCertsTest** (as root on the VM; MYSQL-ACCOUNT-CERTS.md 3.5, 19/12/2026) — the client certificates others
could read, revoked and removed at every start. Until 30/11/2026 client/ held a user's certificate and key readable by
every user (FreeBSD Web Panel's sites read it from there), then the panel's own (CN=daemoxcp-panel), which nothing uses
since the SQL import connects with the account's own (until 19/12/2026 MysqlPanelCertTest checked it was made). Nothing
to do: nothing said. One file read: a certificate, the certificate alone of a file with its key, nothing of a link
(never followed, even before MysqlSslDir removes it), of a file larger than a PEM file, of a folder. Without the panel's
own CA (its key missing): nothing revoked, client/ kept, said as NOT. client/ as the panel of before left it: the shared
certificate, the panel's own with its key in the same file, one in a folder inside and one marked exposed on 30/11/2026
revoked, and refused by `openssl verify` with the CRL MySQL reads; the CA's copy, a certificate of another CA, a marked
one of another CA and a file behind a link never revoked; client/ removed, the file behind the link untouched; no mark
left; the CRL handed to MySQL once; what was revoked said by name and serial, never a key; the second time nothing. A
revocation that fails (OpenSSL's file taken by a folder): said as NOT, the certificate kept marked, revoked from its
mark at the next start; neither revoked nor marked: client/ kept with its certificate, done at the next start; one
revoked already: said, nothing revoked twice nor handed to MySQL. A link or a file in place of client/: removed alone,
never followed. A new CA of the same name (the panel always names its CA alike, so only the signature tells them apart):
the old CA's certificates removed, not revoked (MySQL refuses them already). At the start: silent when nothing, one INFO
line DONE:, a warning NOT; the root part's start (Debezium's stores) after the folder made root's and MySQL's own
certificate put back, before the CRL is applied, client/ and a certificate marked exposed left there as they are, not
revoked, client/ root's and read as before when the stores go; client/ and the marks only at the end of SiteUserGrants'
thread, after MySQL's accounts, in a finally (20/12/2026: a site that read one kept MySQL through the move), without the
panel's CA client/ kept root's alone, revoked at the next start; nothing else in the panel names client/. Debezium's
stores of before in the folder (FreeBSD Web Panel made them readable by every user, their password in its source): the
certificate beside Debezium's key revoked and refused with the CRL, the stores removed and a link among them removed as
a link (by MysqlSslDir; the file behind it untouched), said by name and serial and never a key, its certificate and key
left for DebeziumTls to make again, the CRL handed to MySQL, nothing the second time; its certificate revoked already,
or none beside its key: the stores removed all the same; without the panel's own CA: nothing revoked, the stores kept,
said as NOT; a revocation that fails: marked, the stores removed, revoked from its mark at the next start; neither
revoked nor marked: the stores kept, done at the next start.

**SitesBeforeUpdateTest** (as root on the VM; MYSQL-ACCOUNT-CERTS.md 3.6, 19/12/2026) — the move from FreeBSD Web Panel,
whose sites read its shared client certificate and whose accounts have no site. In a panel folder of its own: a site
that does not name it has nothing to prepare; one whose file names both the shared certificate and its own folder, with
one of the panel's accounts in `mysql_tls/<user>.pem`, is ready and its account given (the CA's copy `mysql_tls/ca.pem`
is no account), as is one where they are deep inside and in two files; not ready: a second file naming only the shared
one (that file said), an account that is not the panel's (alone, or beside one that is), no account, an account named by
two sites (both). Never read: a link to a file and one to a folder outside, a binary file, one larger than 1 MiB (even
when it grew after the walk saw it), the site's folders the panel writes, a link in place of a site's folder; a site
past its files or its time is not ready. The report names each site that uses it, ready or NOT READY with what it lacks
and where it is written, never a line of a file (no password, no assignment), and no site that does not use it. The
accounts read from a copy of the panel's database, a name the panel does not take left out, its file untouched and
nothing left beside it; none when it has no table; none read without a database. The command line: 3 not ready with
nothing written, 0 ready with the pairs written, 2 for a link given as its file, a folder that is not there, a wrong
count of arguments, no database. At the first start: nothing without the file; each account given its site, the file
removed, one INFO line DONE; one with a site already, one not the panel's and a site not the panel's not asked and said
in a warning, a line that is not a pair left out; one the list did not take said; the list not changed or not read: the
file kept for the next start; a link in its place or a file of someone else's removed unread. A pair whose names the
panel does not take is refused where the list is. With the real openssl, a CA and another: a site holding a copy of a
client certificate the CA signed and naming no account uses it and is not ready, the file said; with its code naming
`mysql_tls/<user>.pem`, ready; a certificate of another CA, a copy of the CA alone: nothing to prepare; a certificate
written inside a file of code: a copy. Outside the sites: a folder whose file names the shared certificate stops the
update, one holding a copy is only said, the panel's own entries, one of the new jar's, a link and a folder with neither
are left out; once the program's line and the sites not ready are gone: ready, with the folder of copies still said.
Every site ready and the program's line back: not ready, for it alone. Without MySQL's CA no copy is seen; text that
only looks like a certificate is none; never a certificate's text in what is said. In the sources: Main runs the check
before it makes a folder, opens the database or renames anything; the start gives the sites before it writes the
accounts; the work part answers root's call; the list gives a site only to an account that has none.

**MysqlOldClientCertsTest** (as root on the VM; MYSQL-ACCOUNT-CERTS.md 3.7, 19/12/2026) — the SSL page's client
certificates of before, whose keys it kept in clients/ and in clear in the panel's database, revoked at the first start
and their keys removed. With a database of the test's own in WAL mode, as the panel's. Nothing to do: nothing said,
Debezium's folder alone included. Without the panel's own CA: nothing revoked, the keys kept, said as NOT. As the page
of before left them: one in the database and its folder, one in the database alone, one in its folder alone, one whose
key path alone was kept and a stray file in clients/ revoked, each once; an ended one, one of another CA, Debezium's,
one behind a link and one the page makes now (no key kept) never revoked; the CRL handed to MySQL once; no key in the
rows, which stay; the keys' bytes (a line of their private part: the start is the modulus, public, in the certificates
kept) in neither the database's file nor its log, and there before so the check can fail; the certificates still in the
file; the users' folders and the stray file removed, Debezium's kept, the link removed as a link; what was revoked and
what was not said, each once, never a key; the second time nothing. A revocation that fails: neither revoked nor marked,
everything kept; marked, the keys removed all the same and the mark revoked by MysqlSharedCerts in the same start. The
database: a statement left open on the panel's shared connection: the file rebuilt all the same on a connection of its
own, the log not written back said and a mark left, the next start rebuilds it and no byte of the key is left; VACUUM
failing (as on a full disk): secure_delete and the log written back leave no part of a key, an RSA 4096 one larger than
a page as the page of before made them and an RSA 2048 one in its row's page, the rebuild done at the next start; not
answering, the folders done all the same, and said when there is nothing else; the keys not emptied said. At the start:
silent when nothing, one INFO line DONE:, a warning NOT; once MySQL's accounts have their own certificates
(MysqlSharedCerts.afterAccountsAtBoot), right before client/; never at the root part's start, where a site's copy would
stop at once (20/12/2026); the database open by then.

**ClientCertStateTest** — what the SSL page says of each saved certificate, and so whether it offers to revoke it:
valid, revoked, of a CA no longer in use (or no CA readable), expired, unreadable; the database's decimal serials read
as the CRL's hex.

Eleven faults planted for the revocation (no new CRL after a revocation, a new CA keeping the old database, a CRL near its end
taken, the CRL left root:wheel, an ssl-key of any section, a revoked panel certificate kept, the user's certificate not
marked, a certificate of an old CA called valid, a row number of ten digits, crl/ not root's alone, the CRL not readable
by mysqld), each caught by its own test (these three, RootGateTest, MysqlSslDirTest).

**login-browser-test.js** with **LoginE2EServer**: the sign-in from start to finish in Chromium,
with a virtual authenticator (Chrome DevTools WebAuthn) and the real handlers on
http://panel.localhost (Chromium allows WebAuthn on *.localhost, not on an invalid certificate).
First access with the console code (`--access-code`, really run while the server is up), the
passkey created from the Account page, the login email confirmed with a code, the login with the
passkey alone, the deletion of a database confirmed with the passkey, the login with a code by
email; then the roles: the superadmin creates a Viewer from the Administrators page, the Viewer
signs in with a code and finds a reduced menu, "Read only" and the refusals, promoted to Operator
sees the menu grow at the next page, deleted is signed out at once. The test server registers the
routes from Routes, each with its check in front, like the panel. It is run like this:

    D=$(mktemp -d) && mkdir $D/database && cp target/daemoxcp-web.jar $D/
    NODE_PATH=$(npm root -g) node tests/login-browser-test.js $D

**RolesTest**: roles and named permissions. The migration on a server already running (whoever was
there becomes superadmin, and if there is no superadmin the oldest one becomes it), the
permissions of each role, the route table (each route declares its access, the only public ones
are those of the sign-in, every menu item asks for the same permission as its route), the check in
front of every route for every role (pages, APIs, /system_api actions, body put back in its place,
401, 403, 413, session of a removed administrator) and the administrators API (create, change,
remove, nobody on themselves with one superadmin or two, said as such; the last superadmin kept by the statement that
would demote or remove them, whoever asks; a role and an address both saved or neither; sessions closed, log).

**CronTest**: the lines of a crontab read the way FreeBSD's cron reads them (the rules come from
its source: lib/entry.c, env.c, cron/do_command.c). Fields, names, steps (including "10/15" and
"mon/2"), @ words, the -n and -q options, the % in the command, the variables (including those
cron does NOT recognize, like MAILTO= without a value), "the first of the month or Monday" when
both are restricted, the schedule described in words, the next runs, also at the clock change
(FreeBSD turns on cron -s by default: a time that disappears runs at the change, one that repeats
runs once).

**CronManagementTest**: the Cron page on the server side, with a fake system in place of FreeBSD.
Every change respects the version the page read (409 otherwise); what arrives goes through a
whitelist (existing users, printable ASCII, lengths); the lines not touched stay identical byte for
byte; if crontab refuses the text everything stays as it was; the previous versions are 20,
readable only by root, and can be put back; "Run now" prepares the job like cron (chroot with user
and groups, variables written above the job, folder, % in the command), cuts the output beyond
256 KB, stops on request and does not let more than three runs start together. One at a time across the
classes of CLASS-SPLIT.md stage 4f: while another thread holds CronManagement's monitor, an operation of
each class (CronManagement, CronEdits, CronMoves, CronVersions, CronHistory, CronRuns) waits for it, and
none changes the crontab; with one class's own monitor planted instead, red. In the pages' shape
(PAGES-SHAPE.md section 11): a schedule, a command or a description with a space at its start or end refused with its
own sentence, never trimmed, and a variable's name too (its value keeps its spaces, between quotes as cron reads them);
every field of a job of the type the page sends (a number for the schedule, true for the command, null for the
description, "true" for a switch: each refused by name); a failure to read the list, a crontab, cron's log, the versions
or a version, to change a crontab or to run a job said by its kind (IOException), crontab(1)'s words and a path only in
the panel's log (and in **SiteCronTest**: a move refused by its destination or by its source said in the panel's words,
a crontab not read said by its kind, a move refused within Move all saying why on its line). At the end, the real /cron and
/cron_api handlers, with session and CSRF: the token only in the X-CSRF-Token header (missing, wrong, or in the body as
until then: 403, nothing deleted), a body past 200 000 bytes 413, 405 with `Allow`; an action, a user, a version, an
index (a string, 0.5, a save at -1), a job, an "off", the variables, the text, a file or a run of another type refused by
name (400), nothing changed and no line; each change done its line in the audit log (who, whose crontab, which job;
never a command, a value or a description), none for a change refused (409), one with nothing to change or a run of no
one's; a run that cannot start said by its kind, its line saying it did not start; no answer hands the token back.

**cron-browser-test.js** with **CronTestServer**: the Cron page in Chromium, against a panel reduced
to the Cron page (real handlers, fake system). It does what a person would do: creates a cron job
from the form, turns it off, finds it in the text, deletes it and restores it, changes the
variables, runs a job and reads its output; it checks that on the phone the page does not scroll
sideways and that there are no errors in the console. In the pages' shape: a schedule with a space at its end said by
the server while it is written, a command with a space at its start refused when saved (the window stays open, nothing
added); every change sent with the session's token in its header and never in its body, and no answer giving one back.
Faults planted in the Cron page's shape on 06/12/2026: 77 (71 in the handlers and the classes behind them, 6 in the
page), each caught by the check that says it.
The cron clock of the test server starts on Saturday 3 October 2026, so the expected dates do not expire. It is run like
this:

    D=$(mktemp -d) && mkdir $D/database && (cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" \
        org.daemoxcp.web.system.CronTestServer 8765 $D/cookie.txt $OLDPWD &) && sleep 3
    NODE_PATH=$(npm root -g) node tests/cron-browser-test.js 8765 $D/cookie.txt

**EmptyDatabaseTest**, **DatabaseDescriptionTest** and the browser tests **empty-database**,
**database-descriptions**, **mysql-config**, **theme**, **php-config** and **kafka**: each one says in its header what it checks
and how it is run.

**SoftwareVersionsTest** — the versions on the Home page (SoftwareVersions): the Version column of
the Services table and the "Other software" table. A fake system answers with the real outputs of
the programs on FreeBSD (nginx -v, php-fpm -v, mysqld --version, python3 --version, sqlite3
--version, openssl version, freebsd-version, `service kafka status`, pkg which, pkg query) and it
checks: every version recognized, pkg called twice in all, "restart needed" when the process
started before its package was installed (nginx from the pidfile, Kafka and Kafka Connect from the
pid that rc.subr prints) or answers with another version (MySQL, the panel's Java), and never when
it is not known; Debezium read from the name of its jar; SQLite the one the panel uses, with the
system command next to it if different; .NET and certbot from the package, without starting them.
Then the odd cases (MySQL not answering, Kafka stopped, an answer with some HTML in it) and the
thirty-second memory, which an action on a service clears. Since 18/12/2026 each program to restart says how the page
restarts it: the Home's service number (nginx 1, PHP-FPM 2, MySQL 3: each one that service in ServiceAction's names,
and action 2 the restart for all three, read in its source and in home.js), the Server page for a new kernel, nothing
for the panel's Java.

**PkgBranchTest** — the package branch (PkgBranch), the same as in the mail panel. The fake system
does what pkg does (libpkg/pkg_config.c, read on 03/10/2026): it starts from the
/etc/pkg/FreeBSD.conf of FreeBSD 15.0 RELEASE and reads the files of /usr/local/etc/pkg/repos in
alphabetical order, with each block overwriting the fields of its repository. It tests: reading the
repositories (official or not, packages, kernel modules, base system; FreeBSD 14 and -STABLE), when
it cannot be changed (packages from a repository of one's own) and why; the preview, which touches
nothing and writes the addresses with pkg's variables; the change quarterly -> latest and back (the
panel's file is removed if the default branch is enough); the user's file never touched; and all
the ways back: a file read after the panel's one, a catalog that does not download, a folder that
cannot be written, a configuration changed after the preview. The real file system's write and delete in a temporary folder: the folders made 0755 whatever the umask (run it with the
service's, 077: with 022 a mode given to mkdir looks right anyway), and removed with the panel's file when nothing
else is in them.

**I18nTest** — the interface languages (I18n) and the page frame (Layout). The languages are the files in
lang/ named with their ISO 639-1 code, Italian and English first: those two complete, with the same keys;
every language, however partial, with no key Italian does not have, no empty text, the same {values}, only the
plural forms it has, valid date patterns and the text tags only (each rule is also tried on a wrong file made
in the test). A missing text comes in English, then in Italian; the plural form follows the CLDR rules; the
menu behind the globe is the same with two languages and with three. The pages: every {{t:key}} and every
t('key') and panelTr('key') of the scripts, those written in the pages and those in src/main/resources/assets,
exists in both languages, no {{t:...}} inside a script, and once completed they leave no placeholders. The
language of a request (Accept-Language with the weights, the __Host-lang cookie) and the frame: entries of
services not installed and empty sections that do not appear, the page you are on marked, the active language
pressed.

**TranslatedTest** — a text in every language of the panel (Translated), as a site's last request to
Let's Encrypt keeps its reason, so that each reader gets it in their own language whoever asked, and
the logs in English: a text of the panel's in each language with its values said in the same one (a
value itself translated), words from elsewhere the same in each, a code that translates run once in
each language with the current language of before put back; read in a language, in the fallback one
for a language it lacks, in the current one; kept and read back the same, a plain string as kept
before read as words, nothing, junk or only unknown languages read as nothing.

**NginxDefaultRootTest** — the startup step that removes admin_pages/nginx_default/, the web root
with a phpinfo() file that the console's NGINX + PHP installer made until 28/11/2026 and that no
server of nginx.conf served: removed only when it is exactly the installer's (index.php byte for byte,
an empty errors/, nothing else), never through a link, with admin_pages/ when that is left empty;
kept in every other case, with a line upgrade-panel.sh does not take for a migration; silent at the
second start. The installer no longer makes it, needs no argument, and its shell passes sh -n;
Main's bootRepairs() runs the step after OldPageFiles and the console runs the installer with no
argument (both read from src/ next to the test).

**OldPageFilesTest** — the startup step that removes the page files the panel wrote in admin_pages/
until CLASS-SPLIT.md stage 2e: only those 17 names, only as plain files, never through a link;
nginx_default/ and any other file stay, the folder goes only when empty; a second start removes
nothing and logs nothing; Main's bootRepairs() runs it and nothing writes the pages any more. Runs
anywhere, in a temporary folder; the last two checks read Main.java from src/ next to it.

**NotInstalledTest** — a server without Kafka is a server where the panel never speaks of it (26/12/2026: MySQL's page had
its card, the check of MySQL's certificates said that Debezium's was missing). Every page in every language for a server
with nginx, PHP and MySQL only; with Kafka the same parts are there; the page of a service that is not installed answers
"page not found"; the scripts ask `panelHas('kafka')` before they write about it.

**PageAssetsTest** — the pages that live as files of their own (src/main/resources/pages, Pages)
and the files they take their code from (src/main/resources/assets, Assets; CLASS-SPLIT.md, stage 2).
Completed as the server sends them, in both languages, those pages have no script written in them,
no event attribute (onclick...), no style element or attribute, no javascript: link; every /assets/
address exists with the fingerprint of its content, and a page with a script or styles of its own
(assets/pages/name.js, .css) loads them, and every action it names (data-action, data-on-..., in its HTML or
in the HTML its scripts build) is registered with panelActions by a file it loads. The frame of every page (menu, top bar,
windows, footer) has none of them either, and every page loads theme.js, frame.css, panel.js and
touch-and-motion.css once. The script files build no event or style attribute and use no eval or code in a string;
panel.js declares no global that a page declares with let, const or class. /assets/ serves only
those names, to the web part too; the strict policy (SSLWebServer.STRICT_CSP) has no
'unsafe-inline', it is the only one (every answer carries it, the code names no other) and no page
route's page has anything written in it. Run it from a folder with the
project's src/. Fifteen faults planted in the pages, the files, Layout, Login, Routes and the
policy, all caught; five more on the Kafka page (its route without the policy, a style= in the page,
an onclick and a style= in its script, the page without its script), all caught; with the system pages
(stage 2e-i) Home not strict, an onclick back in system.js, a style= back in Updates, an action not
registered, Updates without system.js, all caught.

**HandlerStateTest** — no route's handler keeps a request's state in itself. Routes builds each
handler once and every request reaches that one object, from several threads, so an instance field
written while answering is read by the other requests: every instance field of a handler (and of the
panel's classes it extends) must be final. It builds every route's handler, as the server does. Until
28/11/2026 SystemApi kept in such a field why the protected packages could not be read, and
UpdateVhost the path of the site's file it was changing, so two sites changed at the same time could
each be written into the other's file. Its own check finds a planted handler that remembers its last
error; a field planted in SystemApi's built jar: caught. Since stage 3d it also wants no static field a request
writes (final or volatile only): about twenty handlers kept the session cookie's name in one (COOKIE_NAME).

**OneHtmlEscaperTest** — the pages escape text for HTML with one function, escHtml, the one I18n gives every page with
t() (MAIL-PARITY.md stage 6, as DaemoxCP Mail): no page escapes with a helper of its own (a text node read back as
innerHTML, or the ampersand replaced by hand), none of the old names (esc, escapeHtml, escF, certEscape, admEsc) is
used, and no action's text takes arguments (its values in data- attributes). escHtml read in I18n: the five characters,
the ampersand first, null and undefined as no text. On the Java side no escaping by hand outside I18n, and
I18n.escapeHtml run, null included. It reads at least 50 page files and 250 Java files, or fails.

**SessionIdleTest** — a session ends after half an hour without the administrator and twelve hours after the sign-in in
any case (MAIL-PARITY.md stage 6, as DaemoxCP Mail #289 and #378): 29 minutes still there, 31 not, and a request does
not give it back; the twelve hours whatever the activity. A request marked X-Panel-Background (a page's own refresh) is
not activity: the root part moves the last activity only for the administrator's requests, the web part says which a
request is (a page it serves: yes, asked beside a fresh answer; its check before forwarding: no), and the mark crosses
the socket to the root part. The session's cookie has no Max-Age (the server alone ends the session); a request without
a session gets a 401 marked "ended", which the pages turn into the sign-in page saying why. "Stay signed in" is a GET of
/api/session. The warning's template on every page with the frame, not on the sign-in page; in the pages, every
repeating timer goes through panelRepeat (but a countdown that asks nothing) and every job followed every 1.5 s asks
through panelQuietly. Fifteen faults planted (the half hour ignored, the mark taken as activity, an ended session given
back, the flag lost on either side of the socket, the cookie with its hour back, the 401 unmarked, a timer or a job's
follow-up unmarked, the queue of slow reads dropping the mark, panel.js without the header or the redirect): all caught.

**SessionCookieTest** — the session cookie read once for the whole panel (SessionCookie, CLASS-SPLIT.md stage 3d), as
the access check reads it: among other cookies, with spaces, a name that begins like another, two Cookie headers, a
value with "="; the name from the configuration and its default; in the sources no copy of the reading left (there
were 39, in ten versions) and the name read from the database only by WebConfig. Six faults planted, all caught.

**RestartLockTest** — the scheduled restart, as in DaemoxCP Mail: until it happens the panel changes
nothing (RestartLock), and it is not scheduled over a job still running (RunningWork). Which requests
count as a change on the real routes: the POSTs that only read stay possible (the actions declared with
reading(), the ".view" ones); the patches' preview, which starts a root job that downloads, and the
proxy check, which may reload pf, are changes since 28/11/2026. What stays possible (cancelling,
restarting now, confirming who you are), the time read from ps, the earliest of two restarts, the
file the panel writes. The route check end to end: 409 with X-Panel-Restart and the handler never
runs, before the confirmation, in the audit log; "unknown" refuses too. The update of the panel's Java refuses the
same way, with its own reason (24/12/2026). The jobs running: the two turns, a registry's job, one stuck for six hours, a registry that cannot be read. On FreeBSD the real
reading, with a copy of sleep named shutdown. Twelve faults planted in the classes, all caught. In the
sources (CLASS-SPLIT.md stage 4e): every watcher a static initializer registers is there before what it
watches gets anything (its own class's field, or one only its own file fills); and running, with only SiteAcme
initialized, a site's certificate being got makes the restart wait (MySQL's certbot until 19/12/2026, gone with MySQL's
Let's Encrypt choice). Only the host's root's
shutdown is a restart (security review of 01/12/2026, F6): on FreeBSD a copy of sleep named shutdown run by nobody,
and one run by a jail's root, are no restart; in the sources every reading of shutdown processes goes through
RestartLock's pgrep -U 0 -j none. Five more faults planted, all caught. pgrep's answers (06/12/2026, found by the
browser's flows: one new site in many refused, and no log said why), with answers given in pgrep's place: one it cannot
read (another exit code, a line next to "none", words next to the numbers, a timeout) is asked again after a pause, and
each is said in the log as a warning with its exit code and its first line, printable and bounded; two in a row give
"unknown"; an interrupt during the pause gives "unknown" and keeps the interrupt. Fifteen more faults planted, all caught
(one after a stronger test: two short lines, only the first said).

**RootTempFilesTest** — root writes nothing with a fixed name in /tmp (28/11/2026). On the VM, user nobody had root
overwrite a file of /etc through the MySQL certificate's challenge (a link put where root's hook wrote the TXT value),
and became the owner of my.cnf through its rewrite for MySQL 8.4 (a file made first under the name root then moved
over my.cnf). The challenge's folder (CertbotChallenge): root's only, new each time, the hook writing inside it, removed
without following links, every folder removed at startup, certbot stopped with its hook. A file replaced in one step
next to it (AtomicReplace). The startup step (OldTempFiles): only root's plain files with the old names; Kafka's pid
files and JVM folder only when they belong to a user that no longer exists and there is no kafka user. In the sources:
no fixed name in /tmp (only mktemp's templates). As root on FreeBSD, what nobody cannot do, and fail2ban's pf copy with
the real pfctl -nf. Seventeen faults planted,
all caught.

**RootEscapesTest** — root's ways out that the 28/11/2026 review found, each shown true on the VM first (group B).
RunAs: a command as another user gets chroot with a fixed environment (the dynamic linker reads LD_PRELOAD while
chroot is still root: a site's crontab ran its library as uid 0 through the Cron page's "Run now"), -G with only its
group (without it, root's wheel and operator stayed), the command's own variables after the drop with env -i. SafeTree:
an owner or a mode given to a folder another user writes through find, folders and files with one name only, -h
(chown -R acts on every hard link: "Fix permissions" gave a file of root's to the site's user). SitePages: a new site's
pages created with CREATE_NEW only where nothing has the name (a link left in errors/ made root create a file of the
site user's choice). HardLinks: security.bsd.hardlink_check_uid=1, now and in sysctl.conf. KafkaLogsCron: the
installer's nightly root line moved to kafka. In the sources: no chown -R or chmod -R, the php command only as nobody
(PhpCli), Kafka's logs and data as kafka, MySQL's TLS folder kept root's. As root on FreeBSD it runs id, env, find,
chown and chmod for real. With CronManagementTest, PhpConfigGuardTest and MysqlSslDirTest: eighteen faults planted,
all caught.

**SystemApiShapeTest** — `/system_api` in the pages' shape (PAGES-SHAPE.md section 12), through the real handler and a
real session: without a session 401; another Host closed with no answer; GET 405 with `Allow: POST` in the panel's
language; no token, a wrong one, the token in the body as until 06/12/2026: 403; a body over 20 000 bytes 413, and the
same body without the token 403 (the token looked at first); a body just under the bound answered; not JSON 400; an
action of no one's, a number, a list, none: 400 "Unknown action"; `update_job_status` (it only reads a job kept in
memory) with the token in its header: 200, JSON with its charset, no-store, no token in the answer; a job not there:
the action's own answer.

**PhpConfigApiShapeTest** — `/php_config_api` in the pages' shape (PAGES-SHAPE.md section 13), through the real handler
and a real session, on a fake jail of PHP 8.5 (PhpPageTargetTest's: a temporary folder, every command answered by the
test). The frame: 401 in the panel's language, another Host closed, PUT 405 with `Allow: GET, POST`, the token only in
its header (none, a wrong one, in the body: 403), a body over a million bytes 413 and the same without the token 403, a
php.ini of 950 kB answered, not JSON 400. The readings: an action of no one's 400 and not written back, a change asked
with GET 400 with nothing written, a PHP not there 404, the target's id read decoded, no token in an answer, the error
log's lines refused unless digits from 1 (a word, a sign, a space, eight digits). The changes: an action that is a
number, of no one's, or a reading 400; each value of another type refused by its name; php.ini never saved empty or
blank; an extension the jail does not have 400 with its line in the audit log saying not done; a good php.ini 200 with
its line; saved but PHP-FPM not started again 500, said so, the file saved, its line not done; the quick settings, the
pool in a jail (409), a copy not of a copy (404), one restored (200, its line naming it), a restart that fails (500),
the log emptied, the confirmation of the server's PHP removal (only REMOVE), a version that is no version (400, the
status not in the body). An extension: no name, a number, " gd" (never trimmed), one not on the list (not written
back); the job really started through the package turn, with a pkg that throws: the job ended in error said by its
kind, pkg's words nowhere on the page and in the panel's log, its line not done. Jobs not there 404. The server's PHP
removal is asked with the package turn held by the test: a confirmation no longer checked would find it taken and start
nothing. And PhpConfigApi.failed, through which every job of the page says a failure: its kind, its words in the log.
**PhpPageTargetTest** reads in the sources that no class of the PHP page puts an exception's words in an answer or a
job's log.

**LogoutTest** — the logout (rule r14) in the pages' shape (PAGES-SHAPE.md section 14), through the real handler and
real sessions: without a session 401 in the panel's language; GET 405 with `Allow: POST`; no token, a wrong one, the
token in the body: 403, the session still there; a body of 1 MB with the token 413 read no further than its bound, and
without the token 403 with the body not read; not JSON 400; nothing asked of the browser on a refusal. Then 200: the
session gone, the other session of the same administrator still there, its cookie expired empty (never the token sent
back), `Clear-Site-Data: "cache", "storage"` (never the domain's cookies), JSON never cached; the same session again 401.

**InputProfilesTest** — the profiles of rule r4 in one place (InputProfiles, PAGES-SHAPE.md section 16), pure: the
profile username takes a letter first and 3 to 32 of letters, digits, `_ -` and refuses two characters, a digit or a
`_ -` first, a space at either edge or inside, an accent, 33 characters, a new line, a dot or an `@`, and nothing; the
profile email takes 6 to 254 (one of 254 exactly, one of 255 refused), letters, digits and `. _ % + -` before the `@`,
an `xn--` top-level domain, capitals, and refuses a dot at an edge of the local part or two in a row, `! ' /`, a space at
either edge or inside, no top-level domain, a label starting or ending with a hyphen, an underscore in the domain, a
digit in the top-level domain, a local part of 65, an accent, a new line, two `@`; passkey_name likewise. The server's
checks (SecurityUtils.isValidUsername, SmtpClient.isValidEmail) give the same answer as the profiles on every case. The
attributes of a field, `{{input:NAME}}` and `{{input:NAME:off}}` expanded, a name that is no profile left as written;
the template for the fields a script makes, once in a page with the frame. Every page's `{{input:}}` names a profile;
no email field in a page or a script (the browser trims its value); no class but InputProfiles with a rule of its own
for a name or an address.

**ConsoleFormsTest** — rule r4 in the server's console (PAGES-SHAPE.md section 18), pure: the configuration's form
(ModifyData.problems) refuses the port, the host, the prefix, the username, the email and the MySQL root password with a
space at the start or at the end, each with its field's name, never trimmed; an empty password (kept) and an empty
email take nothing to say; a password outside its characters is said as such; a pasted PEM keeps the line ends around
it, a path in a PEM's field with a space at its edge is refused; the console's MySQL root password follows the form's
rule (no longer any text); a time zone with a space at its edge is refused. In the sources: nothing of the form
trimmed, the console's password checked before MySQL is asked, the time zone checked as typed.

**ExceptionTextTest** — rule r19 in the sources of the whole panel (PAGES-SHAPE.md section 18, phase B): no translated
sentence carries an exception's `getMessage()`, but for the places left as they are, each printed with its reason; a
sentence that says the panel's log has the details comes with a log of the same exception in the same catch. Its scan
is tried first on small sources of its own (found over several lines, after a comment; not found in a comment, with the
kind only, with the text in the log; another variable's log does not count).

**AuthShapeTest** — the sign-in, the Account page, the confirmation of who you are, the administrators and the language
(AuthHandlers, PageRenderer) in the pages' shape (PAGES-SHAPE.md section 15), through the real handlers and real
sessions. Before login, for each of the five routes: another Host closed with no answer, its token not used up; GET
405 with `Allow: POST` in the panel's language; no token 403
with the body not read and a new token; a good token in the body 403; a body of 1 MB 413, read no further than 32 KB,
the token used up by the refusal; a body at the bound read; not JSON 400 with a new token; an address with a space at
its edge or a new line, or a number, 400 (never trimmed); one of 255 characters 400, of 254 taken. With a session, for each of the seven routes: without one 401
in the panel's language; the other method 405 with `Allow`; no token 403 with the body not read; the token in the body
403; a token before login 403; a body of 1 MB 413 read no further; not JSON 400; a session whose administrator was
deleted 401; a new address with a space at its edge or of 255 characters 400; an unknown confirmation 400; a passkey's id as text, with
decimals or a boolean 404 with the passkey kept, as a whole number removed; a passkey's name with a space at an edge,
two spaces, `( )`, 33 characters, a tab, an accent or a number 400 with what is allowed, 32 characters and single spaces
past the name. The administrators: 401, PUT 405 with `Allow: GET, POST`, the list never cached, a viewer 403, no token
403 with the body not read, the token in the body 403 with nobody made, 413, not an object 400, names and addresses
with a space at an edge 400 with nobody made, an id as text or with decimals 404 for a deletion and a change, a whole
number deleted. The language: another Host closed with no answer, no cookie and the account's language kept, with
a session or before login; GET 405, no token 403 with the body not read, the token in the body 403, a token before
login with a session 403, 413 for 1 MB and for 5 KB, not JSON 400, `xx`, ` it`, `IT` or a number 400 in the panel's
language, the session's token 200 with the cookie and the account's language, the sign-in page's token 200 with the
cookie only and used up. The dictionary: GET 200, POST 405 with `Allow: GET`, a language not there 404. In the sources:
sign-in.js, account.js, admins.js and panel.js send no token in a body and trim nothing typed; account.js's passkey
keep no rule of their own for a name or an address (panelFits, the field's own), and account.html's and sign-in.html's
fields take the profiles' (section 16); AuthHandlers reads no value leniently, says no
exception's text, answers nothing on its own; PageRenderer has no refusal in English. **AuthRoutesTest**,
**StepUpTest** and **RolesTest** send their tokens in the header, and refuse one in the body.

**SlowReadsTest** (on the VM) — the System page's slow reads out of the handlers' line (SlowReads; security review of
01/12/2026, F58). Until then updates_status, the previews, the PHP jails' status, the release check and the other reads
that go to the network ran holding the root part's one lock for handlers, sign-in included, and their commands had no
time limit: a viewer sending a few dozen of them kept every other administrator and every sign-in waiting. It checks:
another handler runs while a slow read waits; six requests for the same read run it once and each gets a copy of its
own (another value or another language is another read); one read at a time per session, another one refused at once,
while the same read asked again by the same session (a double click) waits for the same answer; at most two
at once for the panel, the others waiting without the lock and refused if their turn does not come; a read that fails
gives its turn back; a command of a slow read stops at its limit while outside a read it is not cut; PackageUpdates.outcome
and SystemStatus.run stop a command at their own limit (they first read the whole output, and only then looked at the
time); every slow action is a read of system.view.

**PhpConfigGuardTest** — php.ini and the shared PHP-FPM pool as the PHP page saves them (PhpConfigGuard): PHP-FPM's
master runs as root and reads both, so the lines that would make it load, run or open something are refused with their
number, and everything else passes. Extensions only by the name of an installed one, no extension_dir, no preload, logs
in /var/log; in the pool no include, prefix or [global], the user www, sockets only the pools' own in /var/run; the texts
PHP reads otherwise than line by line (a lone \r, a directive after a section, joined texts, ${...}). Security review of
01/12/2026, F49: php-fpm.conf includes the pool from its [global] section, so a directive before the pool file's first
section is the master's own; now every directive outside a pool's section is refused, whatever it is (also after
[global] or a section line refused). On the VM it asks PHP-FPM itself, with php-fpm -tt in a PHP jail (it only tests the
configuration): error_log and pid before [www] became the master's and the master created the log file, while the text
the guard accepts leaves the master's own.

**SitesIsolationTest** — the sites kept apart (28/11/2026, group C), each shown true on the VM first. The template
(SiteConfig, since VHOST-OVERHAUL.md stage 2; VhostHardening until then): nginx serves no link whose owner differs from
its target's (`disable_symlinks if_not_owner from=$document_root`: a link in a site's public_html served the site's own
TLS key) and no hidden file (`.env` was served); HSTS repeated where the caching switch adds Cache-Control (it was lost
there); the files already on the server get them when the start draws them (SiteConfigTest). SiteKeys: ssl/ root:wheel 0700, the key
0600, the certificates 0644, at creation (after the key is written), update, the SSL fixes and every start (nginx's
master reads them as root: measured, nginx -t, reload, restart and the handshake pass). ServiceLogs: /var/log/nginx
root:wheel 0755 (www put a link there and root created a file at the reload), the logs without rights for others.
PhpIsolation: a file of the panel's read after php.ini closes the shared OPcache's API to every site (a site listed
another's scripts). In the sources: no key given to the group www. Fourteen faults planted, all caught (one only after
the check was made to require the rights after the key is written).
Part 2 (with SiteUserTest): every site isolated at the start (a site in the old panel's shape, on the shared pool as
www, read another site's private file), a new site that cannot be isolated is removed instead of falling back to the
shared pool, the pools with open_basedir on the site's folder (site1 read /etc/passwd and the other sites'
configurations), .php only, a Secure session cookie and request_terminate_timeout, added at the start to the pools the
panel wrote before (php-fpm -t, put back if it fails), and each site user's MySQL connections limited to 30. Seven
faults planted, all caught.

**SystemAroundSitesTest** — the system around the sites (28/11/2026, group C part 3). ProcessVisibility:
see_other_uids and see_other_gids at 0, now and in sysctl.conf, through the same code as HardLinks (SysctlConf).
DefaultTlsServer: a default server for 443 with ssl_reject_handshake (a name that is no site's gets no certificate),
written in the panel's include folder, nginx -t, removed again if it fails. CronAllow: /var/cron/allow with root and
every other uid 0 account (toor), the sites' users and the people (uid from 1000 with a real shell), never www, mysql,
kafka or the web part, a link in its place replaced. Fail closed: the service tries the separation six times, ten seconds apart, then stops without serving
the panel's port as root; only the administrator's own switch keeps one process; the upgrade script reads such a start
as over and stopped. With PfPolicyTest (the sites' users kept from the panel's, Kafka's and Connect's ports on this
machine, whatever addresses it has now or later ("(self)"), and from any port 25, the loopback otherwise passing, the
real pfctl -nf; Kafka's ports 8083, 9092 and 9093 answering only Kafka's own user, with no "set skip on lo" while Kafka
is there, security review of 01/12/2026, F27, F40, F86) and separation-service-test.sh
(the two planted faults of section 9 now stop the service instead of serving as root).

**MysqlLocalTest** (as root on the VM, with `PANEL_SECRETS` naming the panel's secrets file) — the
panel's connections to this server's MySQL (security review of 01/12/2026, F17, F24, F26, F37, F38,
F39, F50, F63). Before, every one went as root over TCP to "localhost" or 127.0.0.1:3306 with any
server certificate accepted, so whatever held the port (a site's PHP while MySQL restarts) got root's
password. Now they go over MySQL's Unix socket once the kernel says the listener is MySQL's user. It
checks: the URL (the socket factory, no TLS, the timeouts, a database name that could add an option
refused); a fake MySQL of another user is refused before a byte is read or sent, by JDBC and for the
mysql program, while the same fake taken for MySQL does receive root's login (so the check is what
stops it); a socket that is not there, and a listener that never answers, left after the timeout;
the real MySQL: root@localhost over the socket, no TLS, require_secure_transport ON as well, a wrong
password refused by MySQL itself, the mysql program on the checked socket, the TLS status; full
authentication (MySQL's cache of password hashes empty, as after MySQL starts or FLUSH PRIVILEGES): a
new account and root get in through MysqlSocketPassword, which sends the password as MySQL's own
programs do on a socket, where Connector/J's own caching_sha2_password (the URL before 05/12/2026,
found by the browser flows) asks for the RSA key and MySQL, on a socket, takes that for the password;
a wrong password still refused, cold and warm; over TCP the class refuses to answer at all; the
installation script checks who listens with sockstat before root's new password goes, and the check
is run for real against the real socket, a listener that is not MySQL's and none; in the sources, no
root URL over TCP, no certificate on trust, every mysql and mysqldump as root on the checked socket. `ready()`, which waits for a MySQL that
is starting: nobody there and nobody starting (no, at once), starting and never there (no, after the wait), there after a
while and refusing root (yes: it answered).

**MysqlOwnershipTest** (as root on the VM, with `PANEL_SECRETS` naming the panel's secrets file,
which it copies into its own folder) — what of MySQL's the panel takes as its own, and how far a
site's grant reaches (security review of 01/12/2026, F5/F72/F84, F9/F77, F42, F43, F51). Before, a
database called `mysql` (or `MySQL`) could be created and its user got ALL on every account of
MySQL; `_` and `%` in a database's name were wildcards in the grant, so the user of `mot_a_1` got
`motxax1` too; CREATE DATABASE IF NOT EXISTS and CREATE USER at 'localhost' took over a database or
sat beside an account made by hand, which the password change and the deletion then acted on; the
SQL export dumped any database as root, `mysql` included; and the viewer read every site's queries
in the MySQL page's process list and slow log. It checks: MySQL's own databases in any case of
letters, and a database's name as a grant reads it; the process list and the slow log need
databases.manage, with the action repeated, before or after another, its letters, `&` or `=`
encoded; on the real MySQL, the creation refuses a system database, a user that exists at any host,
a database the panel did not make (in other letters too), and grants a name with `_` on that
database only (the account gets into it and not into one its pattern matches); the account of a
pair is the one granted on its database, two granted ones or two with none refused; the export
refuses MySQL's own databases and those not in the panel's list; the startup migration turns an old
grant with a wildcard into the grant on that database only, with the same rights, once, and leaves
two accounts both granted as they are; in the sources, the deletion and Debezium's user use the same
hosts and names. Through the pages (PAGES-SHAPE.md section 4): the password change with two accounts
changes neither (409), with one changes that one and the panel's row; the list says each user's
host; the switch "from outside" moves the account to '%' and back, refuses a switch given as text
and a pair not in the list; and each change writes its line (MYSQL_DB_CREATED,
MYSQL_PASSWORD_CHANGED, MYSQL_USER_OPEN, MYSQL_USER_LOCAL) with the administrator, the pair and the
address, while no refusal writes one. Everything it makes starts with `mot` and is dropped at the end.

**MysqlConfigApiTest** (as root on the VM, with `PANEL_SECRETS` naming the panel's secrets file, which it copies into
its own folder) — the MySQL settings page (`/mysql_config_api`) in the pages' shape (PAGES-SHAPE.md section 5), with the
real handler. my.cnf and its backups are a temporary folder's, and MySQL's restart and pf are replaced, so
MySQL, which other tests use at the same time, is never restarted; the readings ask the VM's MySQL as root, and the
process killed is a connection of the test's own. It checks: no session 401, another method 405 with `GET, POST`, the
token only in the X-CSRF-Token header (in the body: 403, nothing done), a body over 256 KiB 413, an action that is not
one 400; every reading; a number of lines that is not one 400; the quick parameters saved in my.cnf with a backup of the
text before, a value with a space at its ends, a size that is not one, a parameter that is not the page's refused and
nothing written, a good value and a bad one refused together; my.cnf's text with a character outside plain ASCII refused
with its line, with tabs and CR LF written as it is; the switch for other machines true or false only; who reaches
MySQL from outside (set_remote_access, 19/12/2026) one of "local", "list", "everyone" only, everyone set only after
MySQL listens beyond this machine and unset before it stops, my.cnf and MySQL's restart only when where it listens
changes, the same choice twice changing nothing, a restart that did not work and an everyone not saved said with 500
and in their line, the old switch closed taking everyone with it, the answer saying the TLS page's choices; Kafka's
parameters only; process ids numbers only; a backup by its name only (a folder, a link: 404); a my.cnf MySQL refuses
(the real mysqld --validate-config: an unknown option, a value, a group not closed) 400 with MySQL's words, nothing
written and MySQL not touched; one MySQL does not start with taken back and MySQL started again with the one of before
(MysqlConfigChange, 25/12/2026), for every action that writes it; a restart that did not work said as such; `reload` no action at all (MySQL reads my.cnf only at its start); every change's line in the audit log with the
administrator, what changed, the backup and the restart, and no line for a refusal; my.cnf unreadable said
"IOException", MySQL refusing root said by its error number and SQLSTATE, never their words or a path (and
MysqlLocal.said, which every MySQL page uses, never says a SQLSTATE that is not five letters or digits); and in the work
part, root's actions refused (404).

**ThemeApiTest** (in a folder of its own, no root needed) — the theme's API (`/api/theme`) in the pages' shape
(PAGES-SHAPE.md section 6), on its real sign-in database (auth.db) and its real sessions: another Host closed with no
answer, no session 401, another method 405 with `GET, POST`, the token only in the X-CSRF-Token header (in the body,
another or empty: 403, nothing saved), a body over 256 bytes 413, a body that is not a JSON object 400; only "auto",
"light" or "dark" saved, as they are: no theme (until 06/12/2026 saved as "auto"), another word, another case, a space
at an end, a number or null refused with 400 and the theme unchanged; AuthStore refuses another value instead of saving
"auto"; a value in the row that is not a theme read as "auto"; a session whose administrator is not in auth.db, or of
before the names with no old administrator configured, 500 "not saved"; no line in the audit log (a personal view);
and in the sources the frame, the helpers and panel.js sending the theme with `panelPost`.

**SqlPagesTest** (as root, from a folder of its own holding `database/`) — the SQL import and export pages in the pages'
shape (PAGES-SHAPE.md section 3), with the real handlers: another method refused with the methods allowed, in the
panel's language; the token in the X-CSRF-Token header; every body bounded; files by their names alone, never a link,
never a dump still being written; no path and no exception's text on a page (rule r19); each action's line in the audit
log with the administrator and the address. mysqldump and MySQL's root password are replaced; the database is a
temporary SQLite one, the session real; in the panel's folders it writes only files with its own prefix, and removes
them.

The Kafka page (PAGES-SHAPE.md section 7), each as root on the VM in a folder of its own: none of them changes the VM's
Kafka, its rc.conf, its logs, its package locks or its health history (the seams of each class stand in for them).

**KafkaApiTest** — `/kafka_api` with the real handler and the VM's real Kafka and Connect: the frame (another Host, no
session, another method, the token only in the header, the body bounded, an action that is not one), a change while
another holds Kafka's turn, an action that fails; the topics listed, created and deleted with their audit lines, every
refusal with its status and nothing done; the connectors' refusals; the presets' values refused as written, their
bounds; a job's failure said by its kind; the actions no page asked for, gone. Its topics start with `kat-` and are
deleted at the end.

**KafkaSettingsTest** — the broker's and the memory's settings, with the real sysrc on a file of the run (`sysrc -f`) and
server.properties, the heaps' record, the restarts and the machine's memory of the run: each value refused as it came
(400) with nothing written or restarted; the same values again change nothing; new values written in place, the other
lines, the owner and the mode kept, a line in the audit log; the services not starting with them: the values of before
back, and said.

**KafkaServicesTest** — status, start, stop, diagnostics, health check, repair and the emptying of the logs, with the
commands (recorded, the services coming up and going down as the real ones do), the ports, the system's files and the
logs of the run: a service that is not one refused (400); Kafka started first and Connect once Kafka answers, stopped in
the other order; a start, stop or repair not ending as asked answers 500 with its reason and its steps; the three take
Kafka's turn and write an audit line, the emptying too; the health check reads the files in Java and never follows
kafka's links.

**KafkaMigrationChecksTest** — the move's checks (sizing, preflight, verify) with the commands, ports, files, MySQL's
measure, the free space, a Kafka Connect and the machine's memory of the run: the size measured as the captured
database's, its estimate and verdict as calibrated; a size that cannot be measured refused with its status and never
the database's own words; each check from the files and commands it names, none through a shell; kafka's
meta.properties never followed through a link.

**KafkaMigrationTest** — the move (backup, package locks, compression, restore of the connectors, start, the job's
status) with the commands, files, a Kafka Connect, the backup's time, the installation script and Kafka's password of the
run: a backup made whole or not at all, in a folder only root opens, links never followed; the lock, the compression and
the restore refuse a value that is not one (400) and say what they could not do; the move refused when the backup lacks
a connector Connect has now; every change's audit line.

**KafkaUpgradeTest** — the upgrade to Kafka 4 and the uninstall, with the commands, files, a Kafka Connect, the
package's upgrade and the installation script as scripts of the test's and KafkaUninstall made harmless: the upgrade
behind the move's gates, its job without a shell, the packages locked again at its end, its end said in a sentence of
the panel's; the uninstall's word refused when it is not the one; both write an audit line when they start.

**KafkaSnapshotsTest** — the snapshot's progress, a connector's phase and the orphan topics, with a Kafka Connect, a
topics tool, the logs, du and the offsets' reader of the run: Connect or Kafka not answering said with its status; the
free space as df says it, Kafka's data as du says it as kafka, links never followed; a phase only for a connector
Connect has; a topic judged an orphan only when the panel can tell (never a sink's, a transaction topic, a table matched
by a pattern, a connector's that renames its topics or whose configuration did not come); each deleted topic in the
audit log; a connector deleted with its topics takes only those that are its alone.

**ConnectorCreationTest** — a connector's creation over the stream (`createConnector`, `createFromPreset`), with a Kafka
Connect, a topics tool, MySQL's answers and the offsets' reader of the run (no MySQL reached, nothing made in Kafka, no
MySQL user or password file): the fields refused, never cleaned; a remote MySQL without a password, another database, a
taken prefix, unread tables refused before anything is made; the audit line, the row and the turn given back; the
snapshot followed (a deleted connector, a status not written yet for a connector Connect has, Connect busy about it,
a failed one said by its cause and never its Java trace, Connect silent for a while, the longest wait, a stop); Connect's validation, a rebalance, its error with the passwords hidden; MySQL's
refusals by code and SQLSTATE; and the work part's side of `/kafka_sse` (only a POST with a session, read up to the
Kafka page's bound and never further, only the two creations).

**KafkaFullCleanupTest** — the full reset over the stream, with the services' commands and ports, a Kafka Connect, a
topics tool, the leftovers, the format, the authentication and the connectors' users of the run (the VM's Kafka is never
stopped, emptied or started): the data emptied only once nothing of Kafka answers; Kafka not starting stops the reset;
"complete" only when Connect's three topics were made compacted with their partitions, Connect answers, the
authentication is on and the users were looked at, otherwise what is missing said; no exception's text on the page; the
page going away stops it; the reset in the audit log at its start and its end, the turn given back, a reset refused while
another operation holds the turn.

At the start (05/12/2026): SiteUserGrants, which runs that migration, revokes the replication
rights and sets the connection limit, read the panel's MySQL users in a thread that starts before
the work part, whose database has them. It found no user and did nothing, without a word: on the
VM a grant with a wildcard stayed one across restarts. It now waits for the work part's first start
(WorkPart.awaitFirstStart), as the service only. The test checks that awaitStarted returns at once
before markStarting while awaitFirstStart waits its time; that with the users moved and no work part
they are not readable, rather than read as none; and in the sources that the thread waits before the
migration, that the service waits and the menu does not, that the work part is marked as starting
before its readers are told to ask it, and that start() counts its first start as over in its
finally. Five faults planted, all caught. On the VM, a site user given a wildcard grant, REPLICATION
and RELOAD, and no connection limit: with the panel before, a restart left the wildcard grant; with
the fix, the upgrade's first start fixed all three and its second start had nothing to do.

**MysqlDataDirTest** (as root on the VM, with `PANEL_SECRETS`) — where MySQL's data and its error
log are, for what root does with them in the move to 8.4 and back (security review of 01/12/2026,
F44, F71). Before, both came from any line of my.cnf, in any group of it, which an administrator
writes from the MySQL page: `[panel-notes] datadir=/etc` made the way back to 8.0 move /etc aside as
root and give it to mysql, and `log_error=/etc/master.passwd` put its last lines in the job's log.
It checks: my.cnf read as mysqld reads it (only [mysqld], [server], [mysqld-8.0], [mysqld-8.4], the
last line winning, `loose-`, `-` and `_`, quotes, comments); the data folder only MySQL's under
/var/db (`/var/db/mysql` or another folder of /var/db whose name starts with mysql), the same as
MySQL's own `@@datadir` and as the one the copy recorded when it was taken (a copy made before
05/12/2026 recorded none); the error log only in /var/log/mysql or in the data folder; on the VM,
the log's tail read as mysql (a file only root reads, or a link to it, gives nothing), the data
folder a real folder of mysql's (not a link, not root's), MySQL's own folder the same as my.cnf's,
the way back refused before anything is stopped when the copy was taken elsewhere; in the sources,
the way back and the upgrade use the checks, the copy records its folder, and the 8.4 data set aside
has an English name (`.84-discarded-<copy>`). With MysqlOwnershipTest: thirty-eight faults planted on the VM,
all caught.

**MysqlDataCopyTest** (as root on the VM) — MySQL's data folder copied and moved by mysql, never by
root (#283, 18/12/2026). mysql owns every entry of its data folder and can put a link there: a
symbolic one, or a hard one to any file of the same file system when `security.bsd.hardlink_check_uid`
is off. Root's `cp -Rp` copied the file behind it into the cold copy, and the way back gave it to
mysql. It checks: the refusals as text; on real files under /var/tmp, the survey (files and bytes, a
root `lost+found` at the top left out without reading inside it); mysql's links at the top (a hard
link to a file only root reads, planted by root when the setting is on, and a symbolic one): the
copy goes through without the file's text, all of it mysql's, the symbolic link kept as a link; an
entry of root's deeper: the move refused, and a copy made anyway fails; the way back: only mysql's
entries moved, the root file still root's and 600, mysql reads its text nowhere; a copy made the old
way, by root: refused; in the sources, cp and mv only as mysql and the refusals before MySQL is
stopped, and the move's last step: a service down at the end is a problem only if it ran before the
move (found by the live move: with PHP only in its jails and no Kafka, the move, all right, ended in
an error). Fourteen faults planted on the VM, all caught; the move to 8.4 and back also run live
through the panel's actions on a clone of the VM.

**MysqlDataFolderTest** (as root on the VM) — MySQL's data folder whole or not there at all, and root never without its
password (security review of 01/12/2026, F59; 28/12/2026: with the server restarted while MySQL prepared its folder,
the installation could never be finished). The installation's own function is run on folders of the test: from nothing,
killed after half a second, one and two and tried again, cut while its files were moved, on a folder that holds something
else (refused, left as it was). A MySQL of the test on each, without network, refuses root without a password from its
first moment and lets it in with it (caching_sha2_password, no anonymous user). The same test in both panels.

**UpgradeCopiesTest** (as root on the VM) — the copies of /etc the FreeBSD upgrade's preparation keeps are root's only
(security review of 01/12/2026, F10: etc.tar, with master.passwd and the SSH host's keys, was 0644 in 0755 folders).
The preparation's own two commands run by sh under the panel's umask 022: the folders 0700, etc.tar 0600, a folder of
the copies already there and open closed. The repair at every start (UpgradeCopies) on copies made before: closed, a
link as etc.tar or among the copies never followed, a copy that is not root's left alone, a second run changes
nothing. In the sources: the repair called at start, the jump's state folder made 0700. Eight faults planted, all
caught.

**UpgradeMirrorTest** (as root on the VM) — the mirror DNS names for a FreeBSD upgrade runs nothing (security review of
01/12/2026, F29: the SRV record's target went into a root sh -c between single quotes). DNS answered by the test with
eight forged names (a quote, $( ), backticks, a newline, a leading dash, an empty label), each with a command that would
leave a file: refused as "not a host name", nothing run. A good name reaches fetch, run with arguments of its own;
no SRV record is "could not check". Three faults planted, all caught.

**MysqlPasswordsTest** — MySQL's passwords never on a command line nor in MYSQL_PWD (29/11/2026, group C part 4, L1
and L2). MysqlOptionFile: the [client] group with the password between double quotes ('#' would start a comment),
every character the panel's passwords may have kept, a double quote, a backslash or a control character refused; the
file 0600 in a new folder 0700 with a name nobody guesses, removed by close(); MySQL's own my_print_defaults reads the
password back exactly (on the VM). No MYSQL_PWD left in the panel, and every mysql and mysqldump of the files that use
the option file takes it as its first option. The installation of MySQL takes the root password from its environment,
unset before anything else runs, never $1. With MysqlListenTest (secure-file-priv = NULL added when [mysqld] says
nothing of it, a value written by hand kept: L4) and FirstSecretsTest (executeScriptWithSecrets: the secret in the
script's environment, no argument, nothing printed).

**FirstSecretsTest** — the panel's secrets file (PanelSecrets): the first MySQL root password made once and kept,
read back from the file, one written by hand not replaced, the file root's only; the passwords' characters safe where
they end up; the panel's certificate. Since 18/12/2026 also: a value that changes nothing (the same value again, the
removal of one that is not there) leaves the file as it is, the same file on the disk (device and inode), where
before it was written again with a new date line and the two files made from it with it; a new value and its removal
write it.

**MysqlClientsTest** — MySQL from outside only from the MySQL page's list, and each site's MySQL user from this
machine or open (29/11/2026, group C part 4, M6). MysqlClients.parse: IPv4 and IPv6 addresses and networks in their
canonical form; refused, never changed: spaces, other characters, a bad address, a prefix wider than /8 (IPv4) or /16
(IPv6), a network with bits after its prefix (its own address as the hint), an IPv4-mapped or zoned IPv6. Labels.
Adding and removing: the list 0600 and pf's file 0644, twice or absent refused, at most MAX, a hand-edited list never
widening pf's table, the file written at the start even empty. SiteMysqlHost: a new user on 'localhost' unless asked
open, and the statements that move one (RENAME USER; REQUIRE X509 when opened with the client certificate required;
REQUIRE SSL when an X509 one comes back). With PfPolicyTest section 5c (MySQL's port never among those open to every
address, only from <mysql_clients>; the other family refused; the file written until then rewritten; the real
pfctl -nf with an IPv4 and an IPv6 network in the table). Names (19/12/2026): lowercase labels only (an uppercase one
refused, never lowercased), resolved when added (none: refused), their addresses once in pf's table; resolved again:
nothing written while they stay the same within the hour, pf's table following a change, a name that stops resolving
keeping its addresses for KEPT and then losing them, getting them back when it resolves again; a hand-edited name's
addresses single addresses only, at most MAX_PER_NAME. Everyone: pf's table every IPv4 and IPv6 address, the list
kept, back to the list; "everyone" written as a word is not everyone. A resolver that hangs: the page's choice, add
and remove answer at once while it waits (the DNS question is asked outside the lock), and its late answer undoes
none of them.

**SiteLimitsTest** — no site takes the whole machine (29/11/2026, group C part 5, M7): each site's user at most 100
processes and half of the processors (rctl). The share (1 processor -> 50%, 4 -> 200%), a user's rules by uid;
rctl.conf: the panel's block written, the administrator's lines kept, rewritten in its place, gone with no site, its
uids read back, every rule one word then its comment as rc.d/rctl reads it. ensure(): the loader file
(kern.racct.enable=1 in /boot/loader.conf.d, 0644), rctl.conf, no command while the kernel does not account, and a
start that only waits for the restart silent; once it accounts, only the rules that differ touched (a former site's
taken away, a different one replaced), nothing when they agree. status(): waiting for a restart, then on with the
rules in force. mysqli.allow_persistent Off in the panel's PHP file and in the installer's php.ini.

**KafkaConnectAtBootTest** — Kafka Connect back after a restart of the server (29/11/2026): at a restart (Kafka
waited for) Connect down is started once Kafka listens, and one alive at the first looks that gives up after them is
started all the same (the race measured on the VM); a panel restarted on a running server looks once; not enabled or
Kafka not installed: left alone; Kafka that never listens, or a start that fails: said; the Kafka turn taken only to
start it, and never behind another operation's back. A work of the start that holds the turn while it waits for Connect
starts it itself when it gives up, once and only when Kafka listens (24/12/2026: after a power cut the two waited for each
other, and the connectors stood still); a Kafka whose service runs, reading its data again, is waited for longer.

**ConnectorRecoveryTest** — a connector stopped by a lost connection starts again by itself (22/12/2026), with the
traces measured on the VM: restarted at the first look once its MySQL answers, no try spent while it does not; the
waits between the tries, then every hour, the count that starts again after ten steady minutes; left alone when paused,
stopped, or failed for another reason (each said once, by the exception's name and never its message); nothing while
the packages or another operation on Kafka hold their turn. The reason the Kafka page says, and how many the Home says:
only after three minutes, none once it runs.

**ConnectorHeartbeatTest** — a connector whose tables nobody writes keeps its place up to date (22/12/2026): one made
before gets Debezium's heartbeat, nothing else of its configuration changed, only while it runs, its first copy over
and its place in a binary log MySQL still has; otherwise left running, said once, and given it once its place is good
again. Refused by Kafka Connect, or a task that does not run with it: said, and put back as it was.

**DebeziumPluginRightsTest** — Debezium's plugin readable by Kafka Connect again (30/11/2026): the plugin as Kafka's
installer left it under umask 077 (folders 0700) gets u=rwX,go=rX on what is root's, a program stays one, nobody but
root writes; the second start changes and says nothing; a link, the file it points to, a file with another name and
another user's file are left alone; no plugin, nothing looked at. Kafka Connect restarted only when it is running,
with the Kafka turn, waited for until it answers again, and a failure or a Connect that does not answer said. In
the sources: the installer gives the rights itself, and every start repairs before KafkaAuth takes the Kafka turn,
not in a thread of its own (upgrade-panel.sh read Connect's port closed after the first start).

**ConnectorOwnUsersTest** — the connectors of before log in with a MySQL user of their own (19/12/2026): on the
rehearsal of a real server's move, the update stopped on SiteUserGrants' warning, because FreeBSD Web Panel's
connector logged in with a database's user, which kept the rights to read every site's binlog. Only Debezium's MySQL connector on this machine's MySQL, with one database, logged in with
one of the panel's site users moves: never another machine's MySQL, a connector's own user, MySQL's root, a user the
panel does not know, several databases or a pattern. A move that works makes the user, tries it over TCP on
127.0.0.1 before anything else, puts its password in the connector's file and the new user, the file's reference and
127.0.0.1 in the configuration, everything else as it was ("disabled" TLS becomes "preferred"), and says so with the
task's state, never a password. A task that ran and does not run with the new user puts everything back (the file's
content of before, the configuration of before, the user dropped); a task that had failed before keeps the move, said
so. Each failing step undoes what came before it; a configuration of before that Connect does not take back keeps the
new user (severe), never a connector left with a dropped user. In the sources: the move in KafkaAuth's start work after
Kafka's password and the keystore's move (no thread of its own any more), with the Kafka turn; SiteUserGrants reads the
connectors' users after it. Five faults planted on the VM, all caught: no way back for a task that stops running (4
failed), no login tried (4), the user dropped with the new configuration still in Connect (1), the password in the log
(1), SiteUserGrants not waiting (1).
Since stage 4 of MYSQL-ACCOUNT-CERTS.md the own user requires Debezium's certificate: the move gets Debezium's keystore
first (its answer names the CA the new user requires, nothing done without it) and gives the connector the keystore
with verify_ca whatever TLS it had; a connector already on a user of its own is bound (section 7): which ones, the user
made to require the certificate before the configuration gets the keystore (or a restart when it has it, a keystore's
password of before counting as none), nothing done nor said when both already are, the task proved by running again
or both put back (severe when one is not, saying which), each failing step undoing the ones before it, nothing done
when the CA's subject, what the user requires or the keystore are not known. On the VM's MySQL: the user made bound to
the certificate, none made without the CA's subject, its requirement read, changed and put back, a clause that is not
one it writes and a user that is not its own (a real one, made and dropped by the test) refused.

**KafkaConnectStopTest** — Kafka Connect stopped for sure (19/12/2026): on the rehearsal of a real server's
move, Connect's JVM hung in its own stop (its REST server waited for ever), the rc.d stop ran out of its two minutes
twice, and Connect stayed with its port closed. Only the kafka user's JVM with Connect's main class is Connect, and
daemon(8) titled kafka_connect its supervisor: never the broker, another user's process, a shell with the class name
as text, a longer class name. A stop that ends well ends nothing by force and says nothing; one that hangs ends the
JVM by its exact PID, then a daemon(8) that stayed after it, and says so as done; a JVM still there after SIGKILL is a
warning with its PID; Connect not running, nothing. In the sources: KafkaAuth (turning on and its way back, stopping
when Connect cannot be stopped), KafkaSettings and DebeziumPluginRights use it, no other rc.d stop or restart of
Connect but the page's buttons and the full reset. Four faults planted on the VM, all caught; on the VM, a Connect
JVM that SIGTERM could not end (SIGSTOP) was ended by its PID, the broker kept its PID, Connect started again.

**DebeziumCaTest** — Debezium's client certificate of the CA in use (30/11/2026): until then it was made again only
when a connector was created, and after a new CA from the SSL page MySQL refused Debezium. Stale, with the real
openssl, only when Debezium has a keystore and its certificate is of another CA or missing; nothing with an imported
CA (its key is not here to sign one), nothing more when the files cannot be made; only the connectors that use the
keystore restarted, with the Kafka turn, a refused restart named, Connect not answering said, another operation's turn
waited for and left alone. In the sources: the files made by one at a time, after MySQL's restart in the TLS settings,
and at every start. Six faults planted, each caught. Since stage 4 of MYSQL-ACCOUNT-CERTS.md also stale with a
certificate of another subject than the one the connectors' users require (the panel of before's), and in the
sources the certificate made again for the same reasons and with that subject, the keystore's answer naming the CA's
subject and none given without it; the configuration given the keystore (verify_ca, both stores, their password) and
when it already gives it. On the VM (the owner's test kit, crldeb.js): a connector with
Debezium's keystore, a new CA from the SSL page, the connector restarted and running; with main's jar it is not.

**ChildUmaskTest** — the panel's umask (the owner's choice "A", 30/11/2026): its own files private (077, its rc.d
script), the programs it starts with 022, as rc gives every service at boot (Shell.CHILD_UMASK). Its checks run in a
JVM of its own started with umask 077, like the panel, and the test is green only if that JVM ran them all. The command
a child gets (behind "umask 022 && exec", the program by its absolute path; a missing program, a file that cannot run,
a command started again left as they were); every way a child starts gets 022 (run, runShell, a builder made
elsewhere, a pipeline, an empty environment, as another user), it is the program itself (same pid), its arguments,
exit code and environment as given (sh always sets PWD: the wrapper unsets it, or puts a given one back; RootEscapesTest
saw the PWD it had added to a RunAs command), a missing program Java's IOException as before; what Java writes 0600,
what a child writes 0644.
The parts of the panel (runPanelPart) keep 077, the work part wraps nothing. The rc.d script: the line in the template,
a script of before migrated to the same text once (mode and copy kept), left alone when set by hand, foreign, a link or
not root's; sh -n accepts it. In the sources: only PanelSeparation and WorkPart start a part, every start migrates.
What the 022 of a service showed (ServiceDataFolders): Kafka's topics and logs 0700 and MySQL's data with the copies
rollback-panel.sh keeps 0750, only the service's own folders, never through a link (made by a child: a link made at
077 is lrwx------ and hid a repair that followed it), once; the installers and KafkaStorage (from a JVM with umask 022)
make them so. Fourteen faults planted (no wrapper, the parts wrapped, a missing program wrapped, "$@" unquoted, PWD not
unset, PWD not put back, a migration doing nothing, no migration at start, the web part started with Shell.run, a
repair taking nothing away, any owner, links followed, KafkaStorage and Kafka's installer without their chmod), each
caught by its own check.

**MysqlTlsApiTest** (as root, from a folder of its own holding `database/`) — MySQL's TLS page in the pages' shape
(PAGES-SHAPE.md section 8), with the real handler and the real openssl: the settings, the self-signed set, the client
certificates (since 19/12/2026, MYSQL-ACCOUNT-CERTS.md 3.7: only for one of the panel's accounts, any other name refused
as typed; the account's subject, ECDSA P-256, two years, a client's alone; its ZIP the only copy of its key: nothing in
clients/, nothing left in OpenSSL's folder, the database's row without a key nor a path, the key not in the audit log;
made again, a new key and serial with the first still valid; an account named debezium made with the account's subject,
never Debezium's; a step failing said without a path; the download of before, the rights' button, the panel's own
certificate and the ones marked exposed gone: the actions refused as unknown, no row in the diagnostics, a serial alone
no longer a way to revoke, a serial shared with Debezium's certificate refused; since stage 5, a valid one listed with
its days left, whole days, 0 once ended, none for what cannot be read, none for a revoked one; a bound account made
by hand among those a certificate can be made for, refused once no longer bound; the accounts made by hand: MySQL not
answering 503 in words of its own, never an empty list; bound: 200, the certificate given once in the ZIP with its key
under its name, said, in the audit log with its serial, made while the CA's writers wait; refused in words, 409 for a
connector, 400 for a name, 409 for a CA not the panel's; given back: said, in the audit log, the switch passed as it
is; not bound 409; MySQL not answering 500 in the audit log; every refusal in words of its own), the diagnostics,
the panel's CA given for the clients from outside (the certificate alone, never a key, a link or a file that is not one), and the move of
MySQL's own certificate back on the panel's CA at the start (MysqlServerCertMove, MYSQL-ACCOUNT-CERTS.md 3.3b): Let's
Encrypt's of before gets a new server certificate of the same CA, which keeps what it signed, its chain removed and the
settings put back; an import of before (its CA in place of the panel's, no client certificate could be made) gets a new
set, and client certificates can be made again; openssl failing leaves everything as it was, said as NOT; settings not
saved said, put back at the next start; the panel's own certificate without the names clients check it by, or without a
public address set after it was made: a new one of the same CA, taken once (27/12/2026); the next start does nothing. Each value refused as it came with its status; the
certificates made aside and put in place only when every step worked (a step made to fail keeps the set whole); the
steps said in the panel's words, without a folder's path, and given with a refusal as its output; every action in the
audit log. MySQL's TLS folder (three levels deep), the settings put in use, the CRL and the files the running MySQL
takes are the test's own: the VM's folder and MySQL's configuration are compared before and after, so not even a fault
planted in the handlers can change them.

**ServiceActionTest** (from a folder of its own holding `database/`) — the Home's services in the pages' shape
(PAGES-SHAPE.md section 9): `/services_action` and `/services_status`, the real handlers with the script and the jails
replaced. Each of the Home's eleven buttons asks the script its own pair once and writes its line in the audit log; any
other pair (a status, MySQL's old FLUSH numbers, Kafka's, out of range) and anything that is not two JSON integers ("1",
1.0, 1.9, true, a number past an int) refused (400) without the script being asked; the token only in the header; 405
with `Allow`, 401, another Host closed with no answer, a body past 256 bytes 413; a failure said with the service's name,
never the script's words; PHP-FPM's to the jails once every site runs in one; a state only when the script answered.
Then the real service_manager.sh, run with sh and a `service` of its own that writes down its arguments: every pair of 0
to 5 and 0 to 11, and odd arguments, run exactly the Home's verb once or nothing at all, with no MySQL password in its
environment.

**CloudflareApiTest** (from a folder of its own holding `database/`) — the Cloudflare accounts' page in the pages'
shape (PAGES-SHAPE.md section 10): `/cloudflare_api`, the real handler against a Cloudflare of the test's own on
127.0.0.1 that answers `/user/tokens/verify` by the token it is given, on this run's own database (the work part's,
which holds the accounts). The token only in the header (in the body, as until then, 403); 405 with `Allow`, 401,
another Host closed with no answer, a body past 4096 bytes 413, an action that is not one 400, Cloudflare never asked
by any of these. A token that is not one (spaces, 19 or 201 characters, a character of another kind, not a string)
refused before Cloudflare is asked; Cloudflare's answer said as it is (valid, disabled, refused, not answering), its
words made printable and 200 characters at most. A label, an address and a token refused at their bounds, each with
its reason, and a token Cloudflare refuses or has disabled, nothing written and no line; the storage refusing (a
trigger) said as such, never the database's words. Added: stored as given, the token encrypted, its line with the
number and the label, listed with the token masked and never whole; changed without a token or with an empty one
keeps the account's own, with a new one verified first, each line saying what changed; the account named only by a
JSON integer (a string, 0, 1.5, a long refused, 400), one not there 404; deleted once, then 404. The page's fields
have the server's patterns and lengths, the route asks a recent confirmation only for changes, and the work part may
write the page's three lines and only for its route. Faults planted in the handler, CloudflareManager, Routes, WorkOps,
the page and its script (61, the test kit's cfp-plant.py), one at a time: 59 failed the check they break at once. Two
escaped the browser test: the page's own column names for the narrow screen, which panel.js already writes for every
card table from its header (the line did nothing, and went), and a header written in the script as "Email", the same
word in both languages (the test now reads the page with every text marked by its key). The 60 left all fail.

**MysqlTlsConfTest** (as root on the VM; closing round of the security review, 05/12/2026) — MySQL's TLS configuration
(conf.d/panel-ssl.cnf) readable by mysqld. The TLS page wrote it with Files.writeString: a new one took the panel's
umask (077), mysqld (which reads its option files as mysql) skipped the whole !includedir and served a certificate of
its own, which no client checking the panel's CA accepts. Its checks run in a JVM with umask 077: a new file and one
that was root's alone both rw-r--r--, root's, read by the mysql user, in one step; the folders made for it rwxr-xr-x;
Files.writeString there gives 0600 (the control); my.cnf from the settings page new rw-r--r--, one that was there keeps
its rights. A backup restored from the settings page: a backup made there is 0600, and Files.copy of it over my.cnf
(the restore until 05/12/2026) gives 0600, which mysql cannot read (the control); the restore puts the backup's text
there in one move, rw-r--r--, and makes one root's alone readable again, saying so. The repair at every start: root's file
without read for mysqld made rw-r--r--; readable ones, a link, a file of another owner left as they are. What of TLS the file names ([mysqld] only). In the sources: the file and my.cnf
written only through their helpers, the repair after MysqlSslDir and before MysqlCrl. With `-Dpanel.secrets=` (or
`PANEL_SECRETS=`) the real MySQL: the state found on the VM made again (the file 0600, MySQL restarted with its own
certificate), then the start's repair serves the panel's certificate at once, the same mysqld; files MySQL refuses not
applied, the TLS it had kept; after a restart the file is read. Then my.cnf root's alone and MySQL restarted on it, as
a restore did until 05/12/2026: it does not start at all ("Failed to open required defaults file": FreeBSD's rc script
gives it with --defaults-extra-file; the control); the start's repair makes it readable and starts MySQL again; a real
restore and a restart leave it running. **The installation's TLS lines moved from my.cnf to the panel's own file**
(27/12/2026): that file was made only by the SSL page's *Save*, and where nobody had pressed it MySQL never had the list of
the revoked certificates. The same settings in the file, my.cnf otherwise as it was, `conf.d` included once; what a power
cut leaves at each step ended at the next start; certificates that are not the panel's and a link in place of the file left
alone. On the real MySQL, put back as the installation leaves it: a certificate revoked still opens a connection (the
control), and after the start's steps it is refused, the same mysqld. Then MySQL as the terminal menu leaves it when it is
installed again (its own socket, while the panel's file names the one of before): the steps after the installation move the
socket and only then give the list, which reached nobody the other way round; and a MySQL just restarted is waited for. The
parts on the real MySQL restart it, so the suite runs the class without them.

**WorkChannelTest** — the channel between the root part and the work part (ROOT-REDUCTION.md stage 1, 29/11/2026), on
a real unix socket: a work route forwarded with who signed in (administrator, role, permissions, language, the
confirmation), the handlers' own session and CSRF checks answering from it (ForwardedSessions), the browser's session
token never reaching the work part, the answer coming back (status, its type, a stream; a header of its own dropped,
WorkAnswerTest); refused: no
administrator, a route the work part does not serve, a request in root.sock's format, another CSRF token, a session
made or changed; the internal calls (an answer, an unknown name, a failure that sends no message, a name outside the
shape); the socket 0600, a connection from a user other than the one allowed served nothing, and the root part refusing
a socket that answers as another user (SO_PEERCRED on the connecting side, measured on FreeBSD); the page's reason
without paths.

**WorkAnswerTest** (as root on the VM) — what of the work part's answer reaches the browser (security review of
01/12/2026, F35: the work part is the less trusted principal, and its answer went to the administrator's browser as it
was, so a text/html page of its own, framed into a panel page, ran its script in the panel's origin). The rule case by
case: JSON, a stream of events, a dump as an attachment (a database's name starting with _ too), a 405 with Allow, a
redirect to /index pass; a page, a script, SVG, XML, two types (a page among them, or two allowed ones), an inline
download, two downloads, a file name with a quote or a space, a redirect elsewhere or to another path, a Location on a
200, a 301, a 101, a 304, a header split over two lines or with a byte beyond ASCII: refused; its own Set-Cookie,
policy, framing, Refresh, Link, CORS and HSTS dropped; no type becomes application/octet-stream. Over a real Unix socket
a work part of the test answers as a hostile one would: its page refused with 502 and a JSON error under the panel's
headers; its JSON passed without its Set-Cookie, framing or policy, with DENY, nosniff, no-store and a policy under
which nothing runs. In the sources: the 23 work routes' handlers, and every one of the 33 headers they set let through
as it is. Seventeen faults planted, all caught. On the VM's real panel, the Chrome flows of the pages the work part
serves (MySQL users, SQL import and export, Kafka) and of the separation.

**WorkPartTest** — the work part (ROOT-REDUCTION.md stage 1): its daemon(8) line (chroot to daemoxcp_work with only its
group, a clean environment, its own temporary folder, --work-part, its supervisor recognised by user and title); its
secrets file (only the data key, 0640 with its group, rewritten after every write of root's file without the MySQL or
SMTP password); the Cloudflare accounts' rows as root accepts them from the work part; the move on real SQLite files
(ids and dates kept, root's table dropped only when every row is there the same, sent again after an interruption, a
row that differs not moved, root never creating the table and, once moved, writing nothing even with a table there
again and reading the work part's); no system command in the work part. As root with daemoxcp_work there (section 1e),
the panel update's hand-off folder, `/var/db/daemoxcp-web/update-files`: made daemoxcp_work's 0700, another owner or
mode given back without touching what is inside, a link or a file in its place refused and said (the work part starts
all the same, and the button says why it waits), made again when missing.

**NativeIdsTest** (as root on the VM) — a user's and a group's id by name, asked to the system every time
(getpwnam_r, getgrnam_r) and never remembered by the process. Until 06/12/2026 they came from uid_from_user and
gid_from_group (pwcache(3)), which keep every answer for the life of the process: measured in the flows of
VHOST-OVERHAUL.md stage 5, a site deleted and made again with the same name got its user back with a new uid, and the panel
gave the kept files to the site that had been given the old uid. With two users of its own: a name asked before it
exists, found once made; a name found, removed (-1 again), made again with another uid (the new one, its group too), and
SafeTree.tree giving a kept file the new uid, never the old one; root, wheel, nobody as they are. With the code of before
4 checks fail (each name made after the first lookup is not found at all: the cache, or the password database kept open
in that thread).

**PidFilesTest** (as root on the VM) — the pid files of the web and the work part, read by root from a folder their user
writes in (security review of 01/12/2026, F56, F66: a FIFO made root wait for ever, a link to /dev/zero or a huge
sparse file ran it out of memory, and the work part's check came before a separate read). Every read within three
seconds: a pid file read by both parts; a FIFO (with a writer that wrote a pid too), a link to the file, to /dev/zero or
to a FIFO, a 4 GB sparse file, more than 16 bytes, letters, too many digits, an empty file, a folder, nothing, a folder
reached through a link: none, at once. The pid files left before a start removed (a link never followed, a folder with
something in it left and said). The race: the pid file swapped with a FIFO by rename(2) during five seconds of reads,
never a wait. A part's user's processes ended once it is stopped: a host process of nobody ended, a jail's with the
same uid left. In the sources: both parts read through PidFiles, and end their user's processes at stop and before a
start. Twelve faults planted, all caught. On the VM's real panel: a stray process of each part's user and a FIFO in
place of each supervisor's pid file, then `service daemoxcp_web restart`: done in a second, both parts back, the strays
gone, the pid files plain files again.

**WorkOpsTest** — the root operations of the work part and their request token (ROOT-REDUCTION.md stage 2): no token,
a token of no request or of another shape, an operation no route uses or of another route, a changing operation with a
request that may only read: refused; after its request a token serves only the operations a job may use, for 30
minutes; the operations' own checks (an audit line of another shape; the import's file: only a plain file of sql_imports, never
through a link, another name, `..` or a request that may only read); over a real
socket, an answer, a refusal as an IOException with its reason, a job keeping its request's token on its own thread,
and a socket that serves only another user's peer serving nothing; Kafka's turn: taken for a changing request and held in
root's KafkaOperation, busy for another request, refused to a reading one or a label with a line break, released by root
when the request ends, and busy for the work part while root holds it; stage 4b: a turn kept for a job after its request
(busy for others, given back by the job, lapsing when never given back), a stream's turn given back early and root
letting go of the handlers' lock then, a connector's password file written only for /kafka_sse, a changing request, a
name the panel accepts, a printable password and a connector a test Kafka Connect does not have (its file 0640, the
configuration naming it), removed only once that Connect no longer has the connector, even after the request; a
connector deleted by any path takes its file and the panel's row with it, one Connect does not delete keeps its row.
WorkPartTest also covers mysql_users's move, root's
readers of the work part's rows and its writes refused once moved, and the console's clear asked with a mark; the mysql
client's command lines (MysqlClient: the absolute program, the option file first, no shell, names of another shape refused,
DELIMITER only at a line's start); and in the work part a shell refused by path and by name, mysql allowed, Kafka's console
consumer one of its programs; the Kafka page split by action (the 24 actions there, the connectors' deletion, the
snapshot's phase and the orphan topics among them; the services, settings, migrations, the full reset, the snapshots'
disk and MySQL's TLS here), a job's state sent where the job runs by its
id, the stream's creations served in the work part and the full reset never, the work part's Kafka login read from its
client file, a connector's last offset found by its quoted name, no shell left where a connector is created,
followed or deleted, nor around Kafka's tools in the snapshot's phase, the orphan topics and the progress, and
Debezium's keystore password never on openssl's or keytool's command line; root's configuration once mysql_users is the
work part's (a new installation decided on the configuration table, the default row only into an empty table, the rows
every start added removed with the panel's own first row kept, nothing at the second start);
the MySQL page split by action (its reads and a process ended there; my.cnf's writes, the restarts, pf and the slow log here),
a GET's action read from its query (one action of the page's shape, or none), the job questions only on the Kafka page,
and the page's reads running no command and needing no panel configuration, its error answer without the exception; Kafka's two
tables moved, root's connector creation reading a preset (a name with spaces and an accent) from the work part, root
writing no preset or description, a preset whose password has a line break and a connector's name with a slash refused. The
work folder's count of entries of another owner (security review 01/12/2026, F47), as root: tmp/ swapped for a link to a
folder of root's at the exact moment between the look and the listing (WorkPart.afterLook), where the count by path as
until 05/12/2026, the control, lists root's folder and WorkPart.foreignOwned, by descriptor, the folder it looked at; then
against a thread swapping over and over, where the control is led there or fails on an entry gone within its rounds and
foreignOwned, for as many rounds and at least as long, neither. Six faults planted on the VM, all caught. Since stage 5 of MYSQL-ACCOUNT-CERTS.md (19/12/2026): the accounts'
certificates for the databases list read by root only for that route, by a request that only reads, each name once,
root's answer passed back; a name not of the panel's form, a number, no list, more names than a list holds, another
route: refused, nothing read.

The browser tests use the pages as the panel sends them, generated by PageGenerator: name.html in
Italian and name.en.html in English, with all the services installed, plus the scripts'
dictionaries in i18n/ (to be served as /i18n/it.js and /i18n/en.js). The pages are served with the
panel's strict policy, as the panel serves every page (strict-policy.js: the policy and the recorder
of the browser's refusals), and every refusal is a failure. Twenty-three of them also watch what a screen reader cannot
name (screen-reader-watch.js): every table, at load or drawn later by a script, with a name and its headers with a
scope, every field and button shown with a name; one without is a failure:

    D=$(mktemp -d) && javac -cp target/daemoxcp-web.jar -d tests tests/org/daemoxcp/web/content/PageGenerator.java \
      && java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageGenerator $D >/dev/null
    NODE_PATH=$(npm root -g) node tests/versions-branch-browser-test.js $D [screenshot-folder]
    NODE_PATH=$(npm root -g) node tests/layout-browser-test.js $D [screenshots-folder]
    NODE_PATH=$(npm root -g) node tests/empty-database-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/database-descriptions-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/database-certs-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/new-password-browser-test.js $D [screenshots-folder]
    NODE_PATH=$(npm root -g) node tests/database-reveal-browser-test.js $D [screenshots-folder]
    NODE_PATH=$(npm root -g) node tests/php-config-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/kafka-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/system-scripts-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/sql-import-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/server-text-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/mysql-config-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/theme-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/mysql-socket-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/mysql-ssl-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/home-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/cloudflare-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/input-profiles-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/sites-browser-test.js $D
    NODE_PATH=$(npm root -g) node tests/ftp-browser-test.js $D

**versions-branch-browser-test.js** — the pages that start from Home, with the simulated server.
Home: the versions in the Services table (with the button names for screen readers), "Other
software", the branch next to the versions with the link to Updates. MySQL SSL: the TLS colours
from the state (on green, broken red, off yellow, unknown grey), never from the text. Updates: the
"Package branch" card from the preview to the outcome. Dark theme and phone.

**packages-browser-test.js** — the Packages tab of the Updates page, with the simulated server: it
reads on its own; the summary; the warning about the panel's packages that are not locked, with the
button to lock them; for each row the installed version and the catalog one, the verdict on the
vulnerability (text, never HTML), the lock; "Update" also on a locked package, "held back" where
the advisory says to wait, "Remove" on a leftover; Lock/Unlock with name and CSRF token. The upgrade
window: exact plan, the steps spelled out, the button off until the package name is typed right,
the request with confirmation and fingerprint, the job followed to its outcome. And in the System
status, the heading of a vulnerability that gives the same verdict as the detail (it said "an
update might fix it" above a "not enough").

**FontAwesomeCopyTest** — the panel's copy of Font Awesome Free 7.3.1 (src/main/resources/fa), the same as the mail
panel's, guarded: the fonts are the stock ones byte for byte (SIL OFL 1.1: a changed font could not keep the Reserved
Font Name "Font Awesome"), with Font Awesome's LICENSE.txt beside them; all.min.css keeps Font Awesome's own header
(the attribution its licence asks for) and has no rule for U+E861, the brand icon of an AI product, so no class draws
it; each of the six files is the one checked by its SHA-256; every Font Awesome class the panel names has its rule in
the copy, so a misspelled icon is found; nothing asks for U+E861 by its code. The only brand icon in the panel is
GitHub's, on the link to its own repository: since 18/12/2026 no other company's logo (PHP, Cloudflare, FreeBSD)
without its owner's permission. Planted: the stock CSS, a changed font, the licence gone, each caught.

**font-awesome-copy-browser-test.js** — the same copy in Chromium: the style sheet's rules read one by one, no class
gives U+E861, GitHub's class gives U+F09B and the brands font draws it (unlike a code without an icon). With the stock
style sheet it fails.

**BrandIconsTest** — DaemoxCP Web's logo in the panel (MAIL-PARITY.md stage 10, as DaemoxCP Mail's): the jar carries
vendor/favicon.svg, vendor/mark.svg and vendor/apple-touch-icon.png (a PNG of 180 x 180); the SVGs are drawings only
(no script, handler, link, image, style or entity), with the horns wholly behind the card (until 28/12/2026 their feet
showed through its first dot), and the mark is the web's browser window, not the mail's envelope;
StaticFiles serves them as image/svg+xml and image/png, only from vendor/ itself; every page with a head links both
icons (Pages.head, and the sign-in page's own head); the menu, in both places, and the sign-in page show the mark as a
decorative image before the name, and the server icon of before is gone; the README's title is the logo, light and
dark, with the product's name as alt.

**brand-icons-browser-test.js** (Playwright, on the panel of a test machine, without signing in) — the sign-in page in
the light and the dark theme: both icons linked, the mark drawn (an image that loaded, at least 48 pixels wide),
decorative, the name after it as the heading, no icon font left in the logo; the three files as the panel serves them,
with their types and nosniff, each byte for byte the file in the running jar; names outside vendor/, with a folder or
with dots of their own: 404.

      BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" REMOTE=root@<test machine> \
      REMOTE_KEY=<ssh key> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/brand-icons-browser-test.js

**IconsKeptTest** — the panel's icons as the sources keep them (18/12/2026), for what a page does after it opens: no
script sets textContent or innerText of a button, a button-looking link or a heading that has an icon in its page, or
is empty there for a script to fill (found by its id, written out or kept in a variable): it calls panelIconText
(panel.js), which puts a decorative icon before the words as text; every icon written in the pages, the layout and
the scripts has aria-hidden="true"; frame.css draws an icon for every notice's kind and for every green, red and
yellow badge, with an empty alternative text, and one with its own icon keeps only that; it gives every role's
badge its icon; the language's button has its globe. It found the package dialog's title losing its icon at once.
Planted: a button rewritten by id and through a variable, an empty title filled, an icon read aloud, a notice kind,
a badge colour or a role without its icon, the language icon gone: each caught.

**icons-browser-test.js** (Playwright, on the panel of a test machine, signed in with a test passkey) — a Font Awesome
icon on everything that has one (18/12/2026, the owner's wish), on the sign-in page, the 23 pages of the menu and the
first site's page, as the browser has them after their scripts ran on the panel's real answers, hidden dialogs, tabs
and sign-in steps included: every button, button-looking link, tab, menu entry and dropdown item with words has an
icon beside them (the languages: the globe's button, and a tick for each in its list); every heading (h1 to h4) has
one, or is marked data-icon-above with the icon drawn right above it (the sign-in page's name under the mark, the
passkey's heading under its fingerprint); every notice (.alert) shows one, its own or the one frame.css draws for its
kind (so its colour is never the only thing that says it); every badge coloured green, red or yellow shows an icon,
its own or the one frame.css draws for its colour, and every role's badge the role's icon (frame.css); every icon is
decorative (aria-hidden), the words say what it is. Floors (900 controls, 150 headings, 80 state and role badges) say
that the pages were read. A script that rewrites a button's or a dialog title's words keeps the icon with
panelIconText (panel.js). On the panel of before: 63 checks failed.

      BASE=https://<panel name>:2096 MAP="<panel name> <test machine's address>" PASSKEY=<credential .json> \
      CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) node tests/icons-browser-test.js

**footer-links-browser-test.js** — the footer of every page (18/12/2026), on the sign-in page and the Home, in English
and in Italian, at 320, 375 and 1280 pixels, in the light and the dark theme: the project's nine links in order (its website, the
repository DaemoxCP/DaemoxCP-web, the DaemoxCP organisation, the Telegram channel and group, the author's website, "Buy me a coffee", PayPal, Patreon, the
FreeBSD site, the trademark notices), each in a new tab with noopener noreferrer (the panel's address never sent to them) and the new
tab said to a screen reader, underlined, at least 44 by 44 and 4.5:1 against the footer; GitHub's icon in white only, as
GitHub's logo terms ask (since 20/12/2026 the footer is the mail panel's, dark in both themes); the owners' notices after
the links, word for word, marked as English and readable; the copyright line starting with its holder ("© <year> Pietro
Giuseppe D'Amico"), readable and in small type (14 px) as in the mail panel; no sideways scrolling; nothing refused by
the panel's strict policy.

**ProjectLinksTest** — the same footer from its source (Pages.footer, one place for every page): the mail panel's
markup (dark ground, white text, a centred container, the copyright line in small type), exactly the nine links, the three to donate the same as in the READMEs, https, new tab, noopener noreferrer, the new tab said, the icon decorative, in a named navigation landmark, then
the trademark owners' notices (FreeBSD, Cloudflare, Apache Kafka, and that DaemoxCP is not affiliated with any of
them) word for word and marked as English, then the copyright line; every page with the footer once, the sign-in page
among them; the texts in every language file, English and Italian each in their own words, the line after the
copyright sign naming its holder first (until 18/12/2026 it read "© 2026 FreeBSD 15 ...", as if the copyright were
FreeBSD's) and saying "for the FreeBSD® 15 operating system", the form the FreeBSD Foundation's trademark terms ask
for; no other file writes one of the links; their style underlined and 44 px.

**ThirdPartyNoticesTest** — THIRD-PARTY-NOTICES.md against what the jar really holds (18/12/2026): every library
inside, with the version the jar has, and no row for one it lacks; no alpha, beta, release candidate or snapshot (the
WebAuthn library's version ranges had brought in cbor 5.0.0-alpha2 and httpclient5 5.7-beta1; pom.xml pins the stable
ones); every class outside the panel belongs to a listed library, so a new dependency cannot come in without its
notice; every licence text linked is in licenses/, the jar carries licenses/ byte for byte under META-INF/licenses,
META-INF/LICENSE is the panel's AGPL-3.0, and no library's LICENSE, NOTICE or COPYING lies elsewhere in the jar; the
pages' files listed with their headers intact, CodeMirror's the official 5.65.16 files (the copies a CDN had minified,
without the copyright line, gave way to them), each script with its copyright line, every addon, mode and theme named.
Reads the sources and the jar; anywhere.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.ThirdPartyNoticesTest

**component-colours.js** (for layout-browser-test.js, the same file in the two panels) — every component of Bootstrap,
in every state that has a colour, in the page and in the sign-in page, light and dark: no blue of Bootstrap's own, text at
4.5 to 1, a field's edge, a select's arrow and a switch's knob at 3 to 1, the chosen one of a list not like the others.

**layout-browser-test.js** — the frame: the four sections of the sidebar and the entry of the page
you are on, "Section › Page" in the top bar, "Skip to content" with the first Tab, the globe with
the language in use and its list (opened and closed with the keyboard, each language in its own
language, the one in use ticked, the code alone on a phone and the list inside the page), the change
(the request with the CSRF token, the page that comes back in English, the English scripts'
dictionary, and back), the sidebar on the phone (it opens, takes the focus, closes with Esc and with
the X), no sideways scrolling, the dark theme. The panel's questions: one at a time, each with its
own answer, and "Go ahead" clicked while the window still fades in (Bootstrap does not close a
window then) answers yes and closes it once open. The texts it expects are read by key from
lang/it.json and lang/en.json.

**system-scripts-browser-test.js** — the Updates and Server pages in English, with the simulated
server: every function of the System area (system status, release jump, boot environments, base
system patches, trusted proxy, reboot, automatic start, packages table and locks, updates, my.cnf,
update window, maintenance, report by email). For each one: no error in the page, no Italian word in
what it writes and in the confirmation windows, the server's text that stays text, and the
confirmation phrases: to be typed in the page's language (DELETE, PREPARE, REBOOT THE SERVER...),
the server receives their code unchanged. Every call carries the session's token in its X-CSRF-Token header and none in
its body (PAGES-SHAPE.md section 12; with the script of before this check fails, and so do the token checks of
packages-browser-test.js and versions-branch-browser-test.js). On the Italian pages the same test fails: that is the
proof that it tells them apart. For Cloudflare's addresses (Settings): the list and the panel's port,
*Check now* that updated, refused a range far too wide (nothing to take) or more than half of a
family (what it removes and *Take the new lists*, asked once in the panel's window), the error in
words, the switch both ways, and a name that cannot be resolved now.

**sql-import-browser-test.js** — the console of the Import SQL page, in English and in Italian, with
the simulated server: the panel's lines take the colour of the level the server gives them, whatever
their words (a file called error-notes.sql stays plain); only the lines of mysql and pv are read for
"error" and "warning", in any case and as whole words ("[Warning]", "1 warning", never "onerror"); a
level the page does not know gives no class; a job without levels shows its lines plain; HTML in a
line stays text. Against the pages from before 25/11/2026 it fails 8 checks. Then: an import whose
statements mysql refused ends yellow, "completed with errors"; the names from the folder (files,
databases, the history, the export page) stay text, and choosing a file sends exactly its path; a file
is a button, chosen with the keyboard too; the history says the states in the page's language.

**kafka-browser-test.js** — the Kafka page in English and in Italian, with /kafka_api simulated and
the page served with the panel's strict policy (SSLWebServer.STRICT_CSP): any refusal from the
browser is a failure. The texts from the language files, topic and connector names with quotes that
stay names (data- attributes, no script), the compression request with its algorithm, the presets'
export without passwords, the identity confirmation on top of the connector's form, the full reset's
word in each language, and the snapshot's progress bar as wide as its percentage (data-width, set by
panel.js). With panel.js not setting the widths, or a style= back in the page or its script, it fails.
A preset for this machine (05/12/2026) carries no "no pw" badge, its editor says no password is needed,
and its Create asks to create; another machine's preset without a password still asks for it first. The
badge, the editor's line or Create's check back as before: each fails it. Orphan topics with no connector (after
the full reset) are said as information, with nothing offered for deletion; the page without that branch,
or the server's old answer (an error, shown in red), fails it.

**server-text-browser-test.js** — what the server says stays text on the pages (security review of
01/12/2026, F30, F54, F60, F70), with the simulated server: answers where every text and every number
the pages show as it comes carries markup (an element with an id and an image with an onerror). MySQL
configuration (bind address, Kafka setting, variables, status, process list, security checks with
their data-fix, backups, my.cnf check), primary keys (names, and the suggested ALTER TABLE that quotes
a name whole with its backticks doubled), the OPcache of a jail (statistics that are not numbers show
as 0), and on Virtual hosts: Fix permissions, the configuration check and its fix, SSL diagnostics,
nginx health and its automatic fix. Each value must show as its own text and nothing may become an
element or run. A count the page compares with "> 0" before showing it cannot carry text, so there it
is a number. Against the scripts from before 05/12/2026 it fails 40 checks, each naming its values.

**mysql-socket-browser-test.js** — the MySQL TLS page on how the panel itself reaches MySQL (security
review of 01/12/2026): on MySQL's own socket, checked to be MySQL's, the panel's connection is green
with its sentence and the cipher says TLS is not needed there; in clear over the network it stays
yellow, encrypted green.

**database-reveal-browser-test.js** — "Reveal the password" in the databases list (29/12/2026): the button of each row, from
the keyboard too, the confirmation of who is asking first, the password as text, copied or left selected, gone from the page
when its window closes, and what a refusal shows. On the server's side: MysqlOwnershipTest (MySQL's own hash, a password
changed by hand), RolesTest, WorkPartTest and WorkOpsTest.

**new-password-browser-test.js** — a new password for a MySQL user (28/12/2026), on the page that changes it and on the
page of a new database, in English and in Italian, at 1280, 390 and 320 pixels. The page that changes it generated one
into a field of dots, with no way to see it or copy it, and left at once after the saving: nobody knew it any more. Now
"Generate" shows it, the eye hides and shows it and says so to a screen reader, "Copy" puts exactly it in the
clipboard; what is sent is what the field held; after the saving a card in the form's place, with the focus, says what
was done, the database, the user and the password, and copies the three; a refusal leaves the form as it was; a browser
that does not let the panel copy: the password selected, and that said; characters HTML reads stay text; back from the
list the password is no more in the page. Three faults planted in databases.js (generated and still hidden, "Copy
everything" without the password, the password written as HTML), all caught. **PageAssetsTest** keeps it so: no other
script generates a password, and each page with that field has the card and does not leave by itself.

**database-certs-browser-test.js** — each account's certificate on the databases page (MYSQL-ACCOUNT-CERTS.md 3.6,
stage 5, 19/12/2026), in English and in Italian, the texts read from the language files by key, the list simulated and
the panel's strict policy: one row per state, each in its words, its colour and its own icon (aria-hidden: the words
say it); a "How it connects" button per row, named with its user; the dialog opened from the keyboard with focus
inside, named by its title, the state in a sentence with its date, the host, MySQL's port, the user, the database and
the two files; the lines for mysqli, PDO 8.4 and PDO 8.2/8.3 exactly as a site's jail ran them, a quote in a path
escaped; each block copied as shown, said in a live region; the clipboard refused: the lines selected and that said;
Esc closes it and focus goes back to its button; an account with no site: no lines, the way to the SSL page, TLS alone
said as such; at 320 px nothing scrolls sideways; every name a screen reader needs, every heading at its level. The
accounts made outside the panel that do not open only with a certificate of their own: how many, above the list, with
the way to the SSL page (asked with the page's token); a bound one, or one with its own certificate, not counted; the
singular for one; none, a refusal (403) or a list not read (503): no notice, one shown before gone.

**mysql-ssl-browser-test.js** — the MySQL TLS page in the pages' shape (PAGES-SHAPE.md section 8), in English and in
Italian, with /kafka_api simulated and the panel's strict policy: the port and the address sent as typed, nothing
trimmed; the status decides (a 502 that says success is not one), an answer that is not the panel's JSON said by its
status, never its body; every refusal said as an alert with the server's reason and the steps that ran; the panel's CA
downloaded as mysql-ca.pem only once the server gave it, no other choice of certificate on the page; a certificate for
outside made only for one of the panel's accounts, chosen from a list (since 19/12/2026), the key given once said beside
it and named for a screen reader, its ZIP downloaded at once under the server's name and as the server gave it, no
«Download latest certificate» any more; with no account, said in words and nothing to choose nor to make; a certificate
made but not kept said as a warning; the saved certificates without a folder's column; saved certificates not read said,
not taken for "none saved"; a revocation by the saved certificate's number as text, nothing else (no warning about
exposed certificates nor rights' button since 19/12/2026); every field with its label, the tables with caption and
headers, the diagnostics without fixed English words, an expiry not known as a dash. Since stage 5 of
MYSQL-ACCOUNT-CERTS.md (19/12/2026): a valid certificate for outside with under 60 days left said in words with an icon
(the singular for one day, 0 days still valid today), still revocable, 60 days valid as before; expired and revoked in
their own words whatever days the answer carries; one notice above the list with how many, whose (each account once)
and what to do, since the panel cannot renew it; none ending, no notice. The accounts made outside the panel
(MysqlBoundAccounts): the section with its heading and icon; one notice with how many do not open only with their own
certificate; a table with caption and headers; each state in words with its icon, never by colour alone, each host's
own word when they differ; a bound one said as bound and offered to be given back, one that cannot be bound said why in
place of a button; the buttons named with their account; binding asked first in the panel's window, the name alone sent
with the page's token, the ZIP downloaded at once under the server's name, said, both lists read again; cancelled:
nothing sent; refused: the server's reason; given back: asked first, said; the list not read said as an alert, never
"none", an answer that is not the panel's said by its status; none: said in words; at 320 px nothing scrolls sideways.

**home-panel-browser-test.js** — the Home's card about the panel itself, the same card and the same test as DaemoxCP
Mail's (23/12/2026): how long it has been running, counted with the server's clock and not the browser's; the details
(version, build, commit, the jar's fingerprint, Java, system, process), asked for only when the eye is opened, with the
mouse and with the keyboard; no eye for whoever cannot see them, a 403 said in words; a new release with its page, only
if it is on GitHub; Italian, a phone, dark. No refusal of the strict policy.

    NODE_PATH=$(npm root -g) node tests/home-panel-browser-test.js $D [screenshot-folder]

**PanelInfoTest** — what that card reads (PanelInfo): the entries Maven writes into the jar and those it did not fill;
the machine's start from kern.boottime; how long the panel has been up, which a clock set right after the boot does not
change; the details, on FreeBSD the system's real ones, the fingerprint computed again here from the jar.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelInfoTest

**home-browser-test.js** — the Home in the pages' shape (PAGES-SHAPE.md section 9), in English and in Italian, with
its routes simulated and the panel's strict policy: the buttons are the server's pairs; a button sends exactly its two
numbers, the token in the header, and its row waits for the answer; the status decides (a 502 that says success is not
one), a refusal said with the server's reason, an answer that is not JSON by its status, no answer by the network's
error; a state refused, not JSON or not a boolean is "Not known", never "Stopped"; the counts the same, never a number.
A restart is an emergency (18/12/2026): a red notice first on the page, its title and why, one line per program with
its note, a red button for each one the Home restarts ("Restart MySQL now" sends exactly {service: 3, action: 2}, the
token in the header), a red link to the Server page for the reboot, nothing for the panel's Java; "urgent restart" in a
red badge with its words, the note red; every red control 44 by 44 at least; every text of it 4.5:1 or more in the light
and the dark theme; no sideways scrolling at 320 pixels; with nothing to restart, no notice and no red button.

**input-profiles-browser-test.js** — the fields of rule r4's profiles (PAGES-SHAPE.md section 16) in Chromium, with
the simulated server: on the sign-in, the Account page, the administrators and the Cloudflare page, each address, name
and passkey name field is a text field with the profile's attributes; its pattern, compiled by the browser as a field's
(the `v` flag), refuses what the profile refuses (by the pattern, or by the lengths) and takes what it takes; panelFits
says the same; every value stays as typed, a space at an edge too. A field made by a script with panelInputAttrs takes
the same rule and the autocomplete asked. The sign-in page refuses an address with a space at its edge with what is
allowed, without asking the server, and asks it for the same address without the space.

**cloudflare-browser-test.js** — the Cloudflare accounts' page in the pages' shape (PAGES-SHAPE.md section 10), in
English and in Italian, with `/cloudflare_api` simulated and the panel's strict policy: the list a table with its
caption, column headers and each cell's column for the narrow screen, a label saved as HTML shown as text, each button
naming its account; every field with its label and help, the required ones said in words; a token tested, an account
added, changed (from the keyboard, the form filled, the token no longer required; the hint for editing and Cancel
in sight only then, as the eye sees them, not only by their attribute) and deleted (asked first, nothing
sent when declined), the values as typed and the token in the header; the status decides (a 502 that says valid or
success is not), a refusal said with the server's reason, an answer that is not JSON by its status; a refused list
said as one, never "no account"; nothing wider than a phone's screen. Then the page loaded with every text of the
language file reading "[its key]": the caption, the headers, each cell's column and the buttons each a key, so a text the
script writes itself shows, even one that is the same word in both languages.

**sites-browser-test.js** — the sites' pages in the pages' shape (PAGES-SHAPE.md section 17), the list, the new site
and a site's page, with their APIs simulated and the panel's strict policy: every change a POST of exactly the fields
the server reads, the values as typed, the token in its X-CSRF-Token header and never in its body; every reading a GET
without a body; the status decides (a 502 that says success is not one), a refusal said with the server's own words, an
answer that is not the panel's JSON by its status, no answer by the network's error; a list that could not be read
(sites, files, backups) never "no sites", a state that could not be read (caching, PHP, the HTTPS headers, the
certificate) never a state; a deletion's preview refused said as a refusal, never drawn as a preview; nginx's repair not
complete said with what was done and what was not; the PHP profiles a button each, the one in use pressed; a job
followed by its id, a moment without the network not its end; the list without an answer in Italian too; a new
subdomain whose Cloudflare account could not be asked said with Cloudflare's reason, never as a domain at no account,
and the parent's records not read said apart from a parent with no record; no browser window (alert, confirm, prompt),
no error in the page.

**contrast-browser-test.js** (Playwright, on the panel of the test VM through a tunnel to its port 2096) — every text of
the panel readable in both themes: the contrast of each text with what is behind it (its background composed up to the
first opaque one; each colour of a gradient) at least 4.5:1, 3:1 for large text (WCAG 1.4.3). The sign-in page with each
of its steps, every page of the menu, and the pages reached from them (Account, the new site, the new database, the
first site's edit page, a database's password page), in the light and in the dark theme (the admin's choice left as it
is). On each page every tab is opened as a click opens it, so the page loads what the tab shows (MySQL's variables, its
status, its processes, PHP's logs), then the collapsed sections and every dialog are shown; in the file manager the
first site's first file is opened in the editor, and an editor of the same theme beside it shows the tokens of every
mode it loads (comments, both kinds of string, regular expressions, quotes, a closing tag that does not match);
everything that lights up under the pointer (buttons, links, list and menu items, the first rows of a table) is measured
again there; and the states a page's script draws that this panel may not be in (the primary keys' table, PHP's
severities, a MySQL setting Debezium refuses) are drawn beside the page with the script's own markup and measured. On
the panel before readable.css, 63 checks failed out of 4,654 texts the test then measured: in the dark theme the texts
Bootstrap paints with its secondary colour (form-text) were near black on the dark cards (1.1:1); Bootstrap's info and
warning as text and as backgrounds under white, its pink for code, the panel's red under white and the outlined buttons
did not reach 4.5:1 in either theme. Opening the tabs and the editor found the rest: the editors' comments and line
numbers, green text on the dark log box, MySQL's variable names on their green rows. It changes nothing on the panel: it
reads, and the sign-in uses a console code.

    ssh -i <ssh key> -N -L 127.0.0.1:2096:127.0.0.1:2096 root@<test machine> &
    HOST=<the panel's name> ADMIN=<an administrator's name> REMOTE=root@<test machine> REMOTE_KEY=<ssh key> \
      NODE_PATH=$(npm root -g) node tests/contrast-browser-test.js

**release-notice-browser-test.js** (Playwright, on the panel of the test VM through a tunnel to its port 2096, ported from
DaemoxCP Mail; ONE-CLICK-UPDATE.md stage 2) — the *DaemoxCP Web version* card on *Updates*: the running version, the
daily check (off asks for the confirmation, Esc puts the switch back; both changes audited), *Check now* for real and
not again within a minute, a newer release with its link (a link that is not a GitHub release page not shown). The
Install button on the real routes (the state read; a start without the word, with a bad version (refused by the web
part's gate, RootGate), with one that is not the newest release: refused, that one audited), then with the server's answers given by the test, so nothing is
installed: the button and what it does, its confirmation (Esc sends nothing), a refusal naming the job; the steps of
an update running, each said in words; the panel down while it restarts, back without the session (the page stays,
offers to sign in again and comes back to *Updates*); every outcome with its command, the program's message as text,
never markup, in both themes at 4.5:1; every reason the button waits; 375 px; the sign-in's `then`, only to the pages
sign-in.js names. It switches the daily check off and on again, and signs in with console codes: only on the test
machine. The audit log is read with sqlite3 on the VM.

    HOST=<the panel's name> ADMIN=<an administrator's name> REMOTE=root@<test machine> REMOTE_KEY=<ssh key> \
      NODE_PATH=$(npm root -g) node tests/release-notice-browser-test.js

**session-idle-browser-test.js** (Playwright, on the panel of a test machine, signed in with a test passkey) — the
session's half hour without activity and its warning (MAIL-PARITY.md stage 6, as DaemoxCP Mail #289 and #378), with the
browser's clock in the test's hands. Every page of the menu left alone ten minutes: every request it makes by itself
carries X-Panel-Background, so the server does not count it as the administrator's (the Kafka page re-reads its status,
its connectors and its topics). The warning: none at 26 minutes, at 28 a dialog named by its title, the half hour and
the time left written, the focus on "Stay signed in"; Enter stays with one request to /api/session and the focus goes
back, the half hour starts again; Esc stays too. Two tabs: the one left alone neither warns nor signs out while the
other is used. Nobody answers: the page signs out by itself, the sign-in page says why with its address back to /index,
and the session is really gone. A session the server ended (signed out in another tab): the next request takes the
page to the sign-in page, which says the session ended. It signs in and out only.

    BASE=https://<the panel's name>:2096 MAP="<the panel's name> <the test machine's address>" \
      PASSKEY=<credential .json> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) \
      node tests/session-idle-browser-test.js

**page-names-browser-test.js** (Playwright, on the panel of a test machine, signed in with a test passkey) — every page
of the menu: the names its own scripts call exist on the page (MAIL-PARITY.md stage 6, as in DaemoxCP Mail). The
page's own scripts are read (the panel's files and the dictionary, not the vendor's libraries); every name called and
declared nowhere in them is looked up in the loaded page. The Kafka page called pollKafkaJob, which no script declared
(found 18/12/2026). A page with fewer than 50 names called fails: its scripts were not read. It signs in only.

    BASE=https://<the panel's name>:2096 MAP="<the panel's name> <the test machine's address>" \
      PASSKEY=<credential .json> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) \
      node tests/page-names-browser-test.js

**TouchAndMotionTest** (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 288) — the rules for a finger and for
less motion, written once in assets/touch-and-motion.css: under a finger (pointer: coarse) buttons, fields, menu entries,
tabs and check boxes' labels at least 44 px, a field's text 16 px (a file editor's own field, CodeMirror's, too: iOS
reads it when the editor takes the focus); for who asked the system for less motion, no
transition and no smooth scrolling; nothing changes with a mouse. Pages.head and the sign-in page link them after the
frame's styles; every scroll with a behavior asks panelScrollBehavior() (panel.js).

**PageAccessibilityTest** (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 287) — what a screen reader
needs, read in the pages, the scripts and the HTML the Java builds: every button that is only an icon with an
aria-label (a title alone may not be read), every field with a label that has words (a switch drawn inside an empty
label has none), every label for a field that is there, every table header with a scope, every table named by its
caption, the name that opens a row of names and values as its header (th scope="row", never a bold plain cell; sysRow
too), no link to "#" and no link with an action (a button), every help text tied by aria-describedby. Tables, headers
and fields a script makes (cEl, createElement) get their name or scope within three lines. Twelve faults planted,
each caught.

**screen-reader-watch.js** (for the browser tests) — the same, in the pages as the tests drive them: a table without a
name, a header without a scope, a field or a button shown without a name, recorded as the scripts draw them. With
it, on the pages from before this rule, eighteen of the twenty tests that use it fail. It also reads the outline as
PageHeadingsTest does, after every change the scripts make: the headings a script writes in a page or in a dialog it
fills count too.

**OutlineButtonsTest** — every outlined button the pages use has its colours for the dark theme in readable.css (one was dark
on dark, on a notice seen only after a power cut, where the browser's contrast test had never passed). Only reads the
sources, anywhere.

**PageHeadingsTest** (MAIL-PARITY.md stage 7, from DaemoxCP Mail's pull request 286) — the outline of every page as the
panel sends it (each page with its layout put in, in English, as a superadmin sees it): one h1, the page's title,
first; then no level skipped on the way down; in each dialog the title an h2 (modal-title) and its other headings h3
and below, without skipping either. Hidden sections count: a screen reader reads them once they are shown. In every
page, script and Java file every modal-title is an h2, and no card says its title in plain text in its header (a card's
title is a heading, class card-heading, with the header's look: panel.css).

**PageShapeTest** — one look and one way of speaking for this panel and DaemoxCP Mail (23/12/2026): who knows one finds everything
in the same place in the other. The same test is in both repositories. It wants the six stylesheets every page has (panel.css, page-shape.css, readable.css, frame.css, look.css and
touch-and-motion.css) to be, byte for byte, the files the two share (their SHA-256 are written in both tests: a change
made in one panel only turns the other red), and every page to have them in that order; every
page of the menu to have the menu's own name and icon as its title, once, and one sentence under it saying what the
page is for; and one meaning for each colour, in every page and script: a restart is yellow, "Refresh" is grey, no light
blue button, no card header or card edge of a colour of its own, every table's head with the same look. Each rule is
then tried on a line that breaks it.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.PageShapeTest

**headings-browser-test.js** (Playwright, on the panel of a test machine, signed in with a test passkey) — the same on
every page of the menu and the sign-in page as the browser has them after their scripts ran on the panel's real
answers; and, page by page, a tab title of its own, <html lang> the language shown, and the link that skips to the
content first under the Tab key. It changes nothing; MockKeysTest counts it in LIVE_PANEL.

    BASE=https://<the panel's name>:2096 MAP="<the panel's name> <the test machine's address>" \
      PASSKEY=<credential .json> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) \
      node tests/headings-browser-test.js

**touch-motion-browser-test.js** (Playwright, on the panel of a test machine, signed in with a test passkey) — every
page of the menu on a phone (touch, 390 px): every button, field, menu entry, summary and check box's label shown at
least 44 by 44 px, in the page and in each of its dialogs (a file editor measured as the editor, not its field kept out
of sight), and every field's text at least 16 px; the sign-in page too;
the menu opened as a finger would; a table shown as cards keeps each cell's column name; at 320 px no page scrolls
sideways, measured against the 320 px set (on a phone Chrome zooms a page that is too wide out to fit it, and
window.innerWidth grows with it: until 18/12/2026 that hid 7 px too many on every page). With less motion asked, no transition and panelScrollBehavior() 'auto'; without, 'smooth'. It answers nothing in
the server's place: MockKeysTest counts it among the tests that drive the real panel (LIVE_PANEL).

    BASE=https://<the panel's name>:2096 MAP="<the panel's name> <the test machine's address>" \
      PASSKEY=<credential .json> CHROMIUM=<chrome binary> NODE_PATH=$(npm root -g) \
      node tests/touch-motion-browser-test.js

**refused-answers-browser-test.js** (Playwright, the server simulated) — every page with every request refused (403,
the server's words in no language file): a refused reading is said in red, as an alert, with those words; never drawn
as data ("no connectors", "the log is empty", "no certificate", a site's Cloudflare switch on), never as a success,
never a script error (MAIL-PARITY.md stage 6, as DaemoxCP Mail). The tabs are opened in turn, so their own readings are
refused too. The editors a refusal left unread are never saved: php.ini, www.conf, my.cnf, the MySQL settings and a
site's HTTPS switches say they were not read and send nothing. Until 18/12/2026 the PHP page saved its placeholder as
the whole php.ini, a site's HTTPS Save turned every switch off, and the database pages stopped on a script error.

    NODE_PATH=$(npm root -g) node tests/refused-answers-browser-test.js <pages>

**refused-jobs-browser-test.js** (Playwright, the server simulated) — every job a page follows (16: the package
updates, MySQL 8.4's move, the ports' branch, a PHP jail's update, FreeBSD's patches and jump, a PHP extension, the
sites moved to jails, MySQL's certificate, a site's PHP version and certificate, acme.sh, a database's export and
import), started, its first state not answered at all and the next ones refused: it is asked again after no answer,
the refusal is said in red, as an alert, with the server's words, and the following stops (no reading in the 4.5
seconds after). An import's cancel refused is said too. Until 18/12/2026 most of them asked for ever without a word,
or said "lost track of the job" or "still running" for a job the server no longer knew (MAIL-PARITY.md stage 6).

    NODE_PATH=$(npm root -g) node tests/refused-jobs-browser-test.js <pages>

**counts-browser-test.js** (Playwright, the server simulated) — the panel's counts on the pages that show them: a count
the server could not read comes as null, or not at all, and the page shows "-" (shownCount, next to t() in the script
every page loads), never 0 in its place; a 0 read stays 0 (MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request
354). For now the administrators' passkeys; the home page's counts are in home-browser-test.js, the packages' in
packages-browser-test.js, the PHP page's sites and OPcache's settings in php-config-browser-test.js and
server-text-browser-test.js, the MySQL 8.4 copies' sizes in MysqlDataCopyTest. Until 18/12/2026 an unreadable count
was 0, "no sites", "up to date" or "Total: null".

    NODE_PATH=$(npm root -g) node tests/counts-browser-test.js <pages>

**dialog-notices-browser-test.js** (Playwright, the server simulated) — the panel's notices with a window open
(MAIL-PARITY.md stage 6, from DaemoxCP Mail's pull request 334), on the administrators' page: the page's notices lie
under the window; one said while the window is open goes inside it, above its buttons, as an alert, and Tab reaches
its close button; a question opened over the window takes its notices; Escape closes the question and its notice goes
down to the window below, then to the page; a notice said just before its window closes is not lost with it, it is on
the page; on a narrow screen (375 by 812) the page's notices do not cover the window's buttons. Until 18/12/2026 every
notice went to the top of the page, over the window and outside it, where a screen reader does not read it.

    NODE_PATH=$(npm root -g) node tests/dialog-notices-browser-test.js <pages>

**pkg-simulation-test.sh** — the simulation on a COPY of the pkg database, against a fake pkg that
keeps the "locks" as files. It shows what reading the code does not: the unlocking happens in the
copy and not in the real database, the protected dependencies named by pkg are added (only if they
can be unlocked), and the copy disappears at the end.

**separation-service-test.sh** — the panel in two processes on the real service, on a test machine as root (never on
a production server): who listens and as which user, the socket that refuses whoever is not daemoxcp_web, a second
start that changes nothing, a secret written by the console's menu, the web part killed and back, faults planted in
the options and put back. It needs the compiled tests, given in CLASSES (the socket's probe and the console's secrets
writer run from there; until 28/11/2026 it read them from /root/sp/classes without saying so), and without them stops
at once, changing nothing:

    CLASSES=/path/to/compiled/tests HOST=panel.example.com sh tests/separation-service-test.sh

**upgrade-check-log-test.sh** — the rules with which the panel's update reads the log of a start, on
starts written the way the panel writes them: a quiet start goes, the real migrations of 25/11/2026 are
listed at the first start and stop the second, and a warning, an exception or two names for the same
thing stop even the first. With the migration rule broken it fails. Since the one-click update the rules
are `daemoxcp-web-update`'s, read through `tools/upgrade/upgrade-panel.sh`, now its wrapper.

**PanelUpdateScriptTest** (ONE-CLICK-UPDATE.md stage 1, 18/12/2026) — the update program,
`src/main/resources/upgrade/daemoxcp-web-update.sh`, carried by the jar. Each rule is shown on the program and on a
sample that breaks it. Anywhere, in its text: no network (no fetch, no download address, curl only to 127.0.0.1), the
light way back never moves nor removes the panel's folder (only the folders of its data, one by one), MySQL's data
never copied by root, no fixed name in /tmp, no signal to a pattern, timeout -f on what can hang, every mv and cp
checked, the functions written into a file in subshells, the jails compared before anything of the full way back;
the names it shares with the panel (the parts' users, pidfiles, titles and logs, the version jump's phases, DaemoxCP
Mail's release key). Its functions alone in sh: a start read from its mark and from the log set aside, a warning in
the work part's or the web part's log stops (reading only the root part's, as before, it would not), a release's
files taken only as plain files within their size (a link, a fifo, one byte too many refused), the jails compared
(removed, made, updated), a site asked three times before its code counts, wildcards listed and not asked, the order
of versions as ReleaseCheck's, --check-log and the old scripts as wrappers. As root on the VM with the panel running:
a release signed with a key of its own, one defect at a time, each refused with its reason, "failed" for the page and
the panel as it was; a signal during the snapshot; the lock; the words it accepts; a full way back refused when the
PHP jails changed, before anything is touched; MySQL's data copied by mysql (a file mysql cannot read stops the copy,
which root would have read).

**PanelUpdateTest** (ONE-CLICK-UPDATE.md stage 2, as root on the VM) — the button's root side, PanelUpdate. The program
carried in the jar (pure ASCII, `sh -n` accepts it, one public key, the hand-off folder the work part writes):
installed at a start as root's 0755 by an atomic rename (a new inode), silent the second time, its rights and owner put
back, a link in its place replaced and never followed, nothing when its folder is missing; called in bootRepairs before
the sites. The state file read only as a plain file within 16 KB, its known keys and printable values; running only with
the program's pid alive, or without a pid within a minute of the start (or while the download runs); a download that
failed read into its reason and its file. Why the button waits, each with its own words, in this order: an update
running, nothing newer, the program not installed, daemon(8) missing, a restart scheduled, a version jump half done, the
work part not answering, the hand-off folder not usable, a job running (named); a start refused for a bad version or one
that is not the newest release, writing nothing and asking nothing. A start (the work part faked): running at once, no
pid, the version asked, a second press refused, RunningWork naming it; a failed download written as "failed" with its
reason and logged, an answer of another shape taken for a network failure. With a stand-in for daemon(8): the arguments
(`upgrade --source <hand-off folder> --version V`, `--trust-key` only with both test properties), its own session, no
terminal, `/` as its folder, PWD not inherited, umask 022, its log 0600, the state folder 0700, ten logs kept.

**ReleaseDownloadTest** (ONE-CLICK-UPDATE.md stage 2) — the work part's download of a release into the hand-off folder,
against a local HTTP server on 127.0.0.1: the four files saved 0600 under their names (a stale jar replaced, a part left
by an interrupted download removed, any other file kept), each asked under `v<version>/` with the panel's User-Agent and
the jar last, the same size limits as the program's. Refused, nothing kept: 404, 500, a signature of 63 or 65 bytes, a
manifest one byte too long, a chunked answer past its limit, an empty program, a redirect to http, to a relative address
on http, to file:, without a Location. A second download while one runs: busy; one that stalls past its limit: timeout,
within seconds; a link, a file or nothing in place of the folder: no_folder; a refused connection: network. The
addresses: only https, or http to 127.0.0.1 or [::1] for the tests; no user, query or fragment; bad versions refused;
root's PanelUpdate never opens a connection.

**check-pages.sh** — generates every page and checks its JavaScript with `node --check`.
Inside Java text blocks the backslash-n sequence is a Java escape: written single, it breaks the
JavaScript string, the browser stops and the whole page is left without scripts. The Java compiler
does not see it. It also checks the HTML structure of every page and prints "ALL N PAGES HAVE VALID
JAVASCRIPT" and "STRUCTURE IN ORDER IN ALL N PAGES" when everything passes.

**named-buttons.js** (node, no browser, no panel; called by check-pages.sh; the same file in DaemoxCP Mail): every
button and card that a text sends to, between quotes, is on the pages today with that name, in both languages. A renamed
button leaves behind the sentences that send to it. The names of other programs are in `named-buttons.txt`, one per
line.

**notice-kinds.js** (node, no browser, no panel; called by check-pages.sh; the same file in DaemoxCP Mail): in the
scripts of every page, no notice of a fixed kind (green, red, yellow, blue) says words that depend on how it went.

**silent-copies.js** (node, no browser, no panel; called by check-pages.sh; the same file in DaemoxCP Mail): a copy the
browser does not let the panel make is said, on every page (`panelCopy`). On the pages before 29/12/2026 it names three.

**VHOST-OVERHAUL.md stage 1** (01/12/2026). **VhostStage1Test**: the copies of a site's nginx file taken before each
change beside nginx's folder and never in it (`configurations_files/vhost-history/<site>/`, root's 0700), the last
three; no file, no copy; a link where a site's history is refused, nothing written through it; at the start the copies
of before (`<site>.conf.backup.<ms>`) moved by site, three kept, the second start nothing; a deleted site's history
archived with it; a creation that failed undone (its nginx file archived, the folder it made removed without following a
link inside, a folder of before kept); newsyslog's file for the sites (nginx's logs `www:<site's user>` 640 with a USR1
to nginx's master, PHP's and cron's the site user's without a signal, fourteen, every night, bzip2), written for the
sites with their own user only, the second time nothing, a link in its place replaced and never followed, and read by
FreeBSD's newsyslog (`-v -n`: each log to be trimmed tonight). **SiteCertificateTest**: certificates made with openssl:
the site's name and an alias it covers fit (self-signed allowed), another name, an alias it does not cover, another key,
expired, a chain that is no certificate refused, said in a site's words; a wildcard for a subdomain; (a refused
certificate change put back and caching tested moved to SiteConfigTest at stage 2); in the sources, the making and the
change check the certificate before writing and undo themselves, every start moves the old copies and writes the logs'
rotation. Fifteen faults planted, each caught (three first escaped: a check computed and then ignored twice, and a line
doing what another protection already did, removed). On the VM (the test kit's `vhost1.js`): the copies moved at the
upgrade's start, newsyslog's file read by newsyslog, a forced rotation archived with nginx writing the new log as
`www:site1` 640, a certificate for another name and an uncovered alias refused before anything is written, a site made
and deleted with its logs' rotation following, caching on and off.


**VHOST-OVERHAUL.md stage 2** (01/12/2026). **SiteConfigTest**: the template draws, byte for byte, the file the creation
script wrote (IPv6, an alias, PHP on the shared socket); 192 combinations of settings (IPv6, a chain, caching, the four
PHP error settings, aliases, the three kinds of socket) each pass the guard, read back as their settings and have their
own lines only; the settings keep only host names with a dot as aliases (lowercase, each once), caching from 0 to 365
days, a PHP setting the panel knows; files of before read (the old caching block, a PHP_VALUE the panel never wrote is
production, none is off), the lines a drawing would not keep (each once, no comment, no blank line, no brace), a chain
named only when it is a file holding a certificate (not missing, not garbage, not a link); the guard refuses an
include, a key or a root outside the site, `..` or `$` in a path, proxy_pass, alias, another user's socket (on the
server or in a jail), a socket in a folder of its own, two server blocks, the site's own jail socket without a user;
writing: a new file (rw-r--r--, nginx tested and reloaded), the same settings writing nothing, nginx refusing (its words
said, the file and the settings of before, a copy kept), the reload failing said, three copies kept, a new file refused
removed, names that are not a site's (`../etc`, `a;b.example.net`); the pages' changes: caching on and off (reloaded,
the rest kept), refused, regenerate keeping caching and PHP, a refused certificate change putting the certificate files,
the file and the settings back; the start: the creation script's file left alone, a file of before and a hand-edited
one drawn (nginx refusing first: nothing stored, the next start tries again), the hand-edited lines recorded and the
file of before in the history, the second start touching nothing (nginx, the panel's settings), a later hand edit
(a line added, caching changed) drawn back and both lines said, the machine changing (no IPv6, a chain) drawn without a
word, the note seen, a deleted site forgotten; in the sources, nothing but SiteConfig writes a site's file. SiteUserTest
and SitePhpTest run nginx through their fakes. Fifty-five faults planted, each caught (two after a stronger test: a
name the guard alone would not refuse, and a fault that really removes the check). On the VM (the test kit's
`vhost2.js`): the three sites' files untouched at the upgrade's start and their settings stored with the fingerprint;
caching and PHP's debug settings on site2, regenerate keeping them, both undone to the very bytes of before; a site made
in the PHP 8.4 jail and deleted, its settings forgotten; a truncated alias found and fixed by the site check (nginx
reloaded once); a file edited by hand drawn again at a restart, its line said by the site check and noted as seen.

**VHOST-OVERHAUL.md stage 3** (05/12/2026). **SiteHttpsTest**: today's file byte for byte (h2, the chain, Mozilla's
intermediate profile 6.0, stapling with its name servers, the headers, caching by version, fastcgi's timeout and
HTTP_PROXY); the profile as published (its six suites in its order, all ECDHE with an AEAD), the classic groups for an
OpenSSL before 3.5; no chain, no responder, a responder at an address, IPv6 name servers; 32 combinations of headers and
caching (HSTS always, preload only when asked, each header only when on, all again in the caching block); the regular
expressions of `immutable` tried on versioned and plain names and queries; the PHP location (HTTP_PROXY after
fastcgi_params, the pool's timeout, production without E_STRICT, the old text still production); the default server's
profile. The guard refusing a `set` or `if` of its own, an `add_header` of its own, a shorter HSTS, a resolver by name,
with a zone, without brackets, of options only or with another option, the stapling file outside the site,
`ssl_stapling_responder` and `ssl_stapling_file`; name servers. The 16 combinations of headers read back, a file of
before read as the defaults. TlsProfile: the groups by `nginx -V` (running before built), asked again until nginx
answers. SiteChain with certificates made by openssl: the responder's address (with caIssuers beside it, none, a root's,
`ftp://`), PEM blocks in CRLF and 76 columns, the chain sent and the stapling file (chain and roots) made, not written
again, deduplicated, removed when the chain is only the certificate or gone, name servers, none usable, a certificate
without a responder, a link where the chain goes replaced and never followed, ssl/ swapped for a link, a chain over a
megabyte. NginxRealIp: the file (only real ranges), no nginx.conf, the include added once, nothing the second time, the
list's change followed, nginx refusing put back, an nginx.conf that is not the panel's, the folder a link. The API's
four booleans; in the sources the route and the root part, the start's order, both places Cloudflare's list changes, one
nginx.conf, the page and its texts. With a real nginx: `nginx -t`, the chain verified knowing only the root, ALPN h2,
OCSP stapled by a delegated responder, a GCM suite taken, two CBC suites refused, the client's order, X25519MLKEM768
taken, ffdhe2048 and secp521r1 refused, the groups shown to be the default server's (taken without its profile, refused
with it), a name of no site refused, the headers on a page, on hashed, plain and `?ver=` static files and on 404 and
403, the visitor's address from CF-Connecting-IP only from a trusted range, preload on with the three headers off.
SiteConfigTest, SitesIsolationTest, Ipv6WebTest and SystemAroundSitesTest follow the new template. PhpJailsTest: the
jails' own php.ini without anything PHP 8.4 deprecates (E_STRICT, session.sid_length). 54 faults planted on the VM (h2,
each part of the profile, tickets, the chain, stapling and its trusted file, the resolver, each header and preload, the
guard's lines, `immutable`, HTTP_PROXY, the timeout, E_STRICT, the real address, the API, the route, the root part, the
page, the texts, the old lines said as lost, the jails' php.ini): all caught.

**VHOST-OVERHAUL.md stage 4** (05/12/2026). **SiteAcmeTest** (as root on the VM, with acme.sh installed and the kit's
ACME bench in `/root/acme-bench`: Pebble, Let's Encrypt's test server, and pebble-challtestsrv, its DNS server, both
started and stopped by their PIDs; Cloudflare's API is an HTTP server of the test's own, which puts each TXT record in
that DNS server and refuses a second identical record as Cloudflare does). What acme.sh asks for: two names, two
records in order, a pair twice kept once, a name outside the order, without the prefix, a value of 42 characters, with a
character outside base64url, a quote or a space, a name without its value and a value without its name refused, a final
dot or capitals read as the order's name, a name followed by another name refused; a failure said with the ACME
error's own `detail`, else the server's reason on acme.sh's "Verification error" line, else acme.sh's last line other
than its pointer to its log and its advice about manual mode. acme.sh's command: chroot to acme, `env -i` with PATH and HOME only, Let's Encrypt's
production server, no shell, token, email or CA bundle of the tests; no folder for a name that is not a site's. Refused
before anything is asked: acme's home not acme's, no program, no Cloudflare account, a name in no zone, a site whose only
name is over 64 characters (with the alias to add); the state not switched on. Cloudflare refusing the only account's
token: said with the account and Cloudflare's reason (printable, 200 characters at most), not as "no zone", nothing
written; another account holding the zone: used; Cloudflare not answering at all: said, the reason never "null" (an
exception without a message gives its kind). Each name in the most specific zone of two accounts; a TXT already there with the same value reused; the zone's name servers as host names, at most eight.
Real orders on Pebble: the certificate Pebble's for the name and its alias, its key the site's, the chain apart and in
the fullchain, the key root's 0600, nginx reloaded once, two records written with the panel's token and both removed,
nothing remembered, the key and request removed, root's folders (keys 0700, requests root:acme 0750, logs 0700), acme's
folder without a key, the chain trusted with and without the root in it, the log's steps; Pebble started again (the
account forgotten) and the account registered again; a long name with its alias (no subject); a single short name.
Every name still validated at the server (acme.sh ends with 0): issued at once, no record at Cloudflare, a new key.
Pebble validating against another value than Cloudflare's: "Let's Encrypt did not issue the certificate" with the
server's reason, the records removed, the certificate as it was. No server where the account is asked: said, nothing
at Cloudflare. After every order that ends without a certificate the order's key and request are gone from root's
folders (only nginx refusing the install keeps them, for the next try). Every reason ends with one full stop before
what follows: the panel's own sentence as it is, acme.sh's or Cloudflare's words with one added, the job's "Not done"
in each language; the report cuts a long one as it cuts everything, saying how much is left. A reason is kept in each
language: an order asked in Italian (the test's language) keeps the Italian sentence and the English one, read back the
same from the setting, with Cloudflare's words as they came ("Error: ConnectException", English for every reader: the
order runs in English); the card's last request, the package's reason and the audit log are read in the sources (the
browser flow reads the card in Italian too). Pebble reuses an authorization one time in a hundred
even with `PEBBLE_AUTHZREUSE=0`: acme.sh gets a new account before every order that must write every record.
Renewals: due at 29 days, not at 31; renewDue renews the due sites Let's Encrypt renews with a new key and leaves the
others; nothing with a restart scheduled or its state unknown; an automatic failure held for 20 hours, a try by hand
never. Failures, each with the certificate as it was and nothing left at Cloudflare: Cloudflare refusing the second
record, name servers that never answer or answer an old value (acme.sh not told to finish), a removal refused (the
records remembered, removed by the next daily round with nothing due, then by the next order), nginx refusing the
install (key 0600 and request 0640 kept; the next try installs without a new order), a chain to no trusted root,
another site's certificate and key where acme.sh keeps this site's (a new order made), a chain acme.sh hands over that
is not this site's (refused by the install), a link in acme's folder to a file of root's (not read: read as acme), a
link in place of root's folder of the keys (refused, nothing made where it leads), remembered entries that are not an
order's (another value, another name, another type, an invalid value: none removed), an expired certificate. acme.sh's
output over a megabyte and its time bounded, with everything it started stopped. A pasted certificate stops the
renewals, the site's own certificate saved again does not (compared by its bytes, not its text); a deleted site's state, key and acme.sh's folder gone; the report lists each site's certificate. In the
sources: no token, `dns_cf` or file copy of acme's, the chain read as acme with `head -c`, the records removed in a
`finally` after acme.sh's end, remembered as soon as made, the wiring (UpdateVhost, VirtualHost.delete, the start, the
route with system.manage for the package, the root part), the page following a job by the name the handler reads, with
ids the root part's gate lets through (`jobId`: `job` is a 64-hex token there; RootGateTest passes every request of the
certificate card and refuses a job's id under `job`). acme's `account.conf` cleaned of the tests' CA bundle, as
acme, before and after. acme.sh's log rotated (AcmeLog, in a folder of the test's): the panel's newsyslog file written
while acme.sh is installed (root's 0644, read by `newsyslog -nv`: fourteen kept, compressed), the second time nothing,
removed when the package's own line is in use or acme.sh is not installed, comments and other logs not taken for the
line, a link in its place replaced; the daily round writes it again, not while a restart is scheduled. SiteConfigTest, SitesIsolationTest and SiteCertificateTest follow the one writer
(SiteCertificateInstall). The certificate card in the browser, on the VM's panel, against a bench of the test's own
(Pebble, its DNS server and a Cloudflare answering at Cloudflare's name, the sites' real names pinned to the bench for
IPv4 and IPv6 and checked before anything runs, so nothing reaches the real Let's Encrypt or Cloudflare; the VM put back
after, file by file): a Cloudflare account added, acme.sh installed from the card (its log's rotation, the audit log),
the order with the keyboard, "Renew now", the Sites list, the form saved as it is, Cloudflare not answering (one full
stop, the reason read in Italian too), the renewals stopped, the certificate of before pasted back to the byte, a site
made, its certificate got, the site deleted: 37 checks, all passed.
Faults planted in the code (145, the test kit's vhost4-plant.py), one at a time, each against the test that covers it:
every one fails the check it breaks. Seven did so only after their test was made stronger; five that stopped the test
with an exception now fail its check first; the root of a chain kept in the path is caught by SiteHttpsTest (a root
whose dates are past), not by SiteAcmeTest (Pebble's root is in its dates). Two showed a line that did nothing, and the
line went: a test for "#" in AcmeLog.rotates (a line commented out never starts with the log's path) and a test for null
in SiteAcme.sentence (its only caller never gives null).

**VHOST-OVERHAUL.md stage 5** (06/12/2026). **VhostRoutesTest**, the new site's request, each refused before anything
is made and said: a source that is neither `certificate` nor `letsencrypt`; an alias that is not a host name (until now
dropped in silence), one with a letter outside ASCII (shown with `?`, never echoed as it came), one with a path;
Let's Encrypt without acme.sh, or for a single name over 64 characters; Cloudflare's custom address with a space at its
edge or not public (checked before the site is made, the parent's address asked: the custom one not read); a PHP the
form does not offer; a name being made already (409, no second job; with no PHP asked, Default, the same 409); the
parent site's name with a space at its edge (refused as no parent's, never cleaned). A making's job run to its end with
the making replaced: made (completed, the name free again, the audit with the source, the PHP, the administrator and
the address), not made (in error with the making's words), an exception (said with its words, or its kind, never
"null"), the name free again every time. What the
form offers: Default first, then the versions with their jail; before the move the server's PHP first and Default
shown not ready without its jail; acme.sh not installed said. A making the panel does not know (404), a GET asking
nothing (400), without a session (401), PUT (405). A site being made cannot be deleted (409, the same words, nothing
moved), and a deletion of a site the panel does not know (404) leaves the name free. A deleted site's folder closed to
root, no user to remove, nothing said. A Let's Encrypt site sent back with its certificate and a new alias: the order asked for the names (without
acme.sh, or another order running: 409, said), the site as it was either way; another certificate that does not cover
the alias, or a site the panel does not renew: 400 as before. The Sites list's HSTS preload, off unless asked, 401
without a session. **SiteUserTest**, a site's user removed (fake pw, pkill and crontab): its crontab copied into the
archive without crontab's header, root's 0600 (none, no user or too large: nothing copied, nothing failed), from the
PHP jail the site ran in when it was in one (the place read from its nginx file before that file moves to the archive,
checked in the sources too), from the server's crontab or a jail's when the place is not known; what it
runs stopped first by its real and its effective uid; cron.allow written again without it; the kept folder root's 0700
by SafeTree, never through a link; a site without a user, a folder removed by hand, pw refusing (said with pw's words,
the folder closed all the same), a uid below 1000 (no pkill, no pw). **SiteAcmeTest** section 6b (real orders on
Pebble): a new site's certificate got before the site exists, for both names, nothing of the site written, the
records written and removed, the order's key kept for the making (root's 0600), no state yet, the log saying it was
got; made: the key and request gone, renewed from now on; a making undone: no state, key, request or acme.sh folder;
a name in no zone, names not starting with the site's, a name Let's Encrypt cannot be asked for: refused, nothing
asked. New aliases on a Let's Encrypt site: one order for the three names, installed, the site's file drawn with them;
an alias in no zone: refused, the certificate and the file as they were. In the sources: CreateVhost gets the
certificate first and undoes the making, records the renewals once the site is made (a failure to record said on the
page), the page follows it by the name the handler reads, with ids the root part's gate lets through; `made` records
the renewals before it deletes the order's key. **VhostStage1Test**: a making undone while nginx still has the site (its
file could not be taken away): the file and the folder kept, said. **SitePhpTest**: a site deleted from a PHP jail is
taken out of the jail's cron allow file. **RootGateTest**: a new site with either source and a PHP, the form, a making followed by its id
pass; a source that is neither and an id with a path are refused at root's door (the gate tests a shape without the
spaces at a value's edges: `letsencrypt ` is refused by CreateVhost).
**SiteHttpsTest**: the query's values never trimmed. **Ipv6WebTest**: Cloudflare's custom address with a space or a
new line at its edge refused, no record. **SitesIsolationTest** and **SiteConfigTest** follow the making's new order.
The browser flow, on the VM's panel against the bench of stage 4 (pinned and checked first, the VM put back after):
the form offers Default's PHP first with its version, and the first PHP that is ready when Default's jail is missing; a site with Let's Encrypt chosen by itself (the zone at the panel's account): an address with a space for Cloudflare refused before anything is made, then made in one job (about 100 s), the site's page focused, Pebble's certificate for both names served and trusted, renewed by the panel, the order's key and request gone, two TXT records written and removed and its A record, in the audit log; a name in no zone of the account not made, said with the reason and the log's place, nothing left on the server and nothing asked at Cloudflare; a site with a certificate pasted and PHP 8.5, a subdomain with its parent's certificate (the parent's key copied by the server, root's 0600); the Sites list's PHP, certificate and HTTPS columns with their headers' scope; a new alias on the Let's Encrypt site from its page, one order for the three names; a site deleted from the list with its crontab and a running process (the crontab copied, the process stopped, its user gone from the server and its jail, no limits, pf rule, cron entry or pool left, its folder root's 0700, the subdomain still there with its own user); the deleted site's uid given to the next site, which cannot reach the kept folders; the same name made again gets its folder back with its new user; everything of the test removed afterwards, no page errors and nothing about sites in the panel's logs as an error. 57 checks, all OK in 556 s (06/12/2026), with the jar of this stage.

**SITES-OUT-OF-ROOT.md stage 6a** (5 December 2026). **SiteApisTest**, the sites' APIs with the real handlers, a
temporary SQLite database, a real session, the sites, the backups and nginx.conf in a folder of the test's and nginx a
fake (nothing of the server's touched; as root on the VM, for chflags). The shape every API shares (SiteApi): no
session 401 and the session moved on by a request; another method 405 with `Allow`, said in the panel's language; no
token, a wrong one, the token in the body or the query instead of the header: 403; a body over 64 KB 413 (never read
whole), one that is not JSON or a JSON array 400, a body where none is expected 400; the answers with their charset and
`no-store`; a name with a space at its edge, in capitals, decoded twice, with a path, or of no site's: 404 and no line.
Each action with its audit line (the administrator, the value of before and after, success or not, the address; never a
key): the caching, HTTPS's switches, PHP's errors, Cloudflare's sync, a regeneration, the permissions fixed (a file root
cannot change, made immutable with chflags: 500 and `success=false`), the keys secured, the checker's repair (a file
without its server name drawn again and nginx reloaded; one without certificates left, `success=false`), a deleted
site's line (its user, the records Cloudflare removed, the folder kept), a backup made (named as the panel names
backups, root's 0600), its folder immutable (500, `success=false`), deleted and downloaded only by the names the panel
gives. The key: never on the edit page (the certificate and the aliases are, the docroot escaped), `/api/vhost_key` gives
it with its line, a link in its place or a missing key 404 with `success=false`. The SSL diagnostics: the certificate's
fields read in Java, an EC key matched to its certificate and another site's key not, nginx "not running" (an exit of 1
with those words) read as not running, the asked site only, every site without one. The checker, the health page and
the diagnostics read the folder the sites are in (moved by the test: its path said when missing). The Sites list: a
link, a name that is no site's and a backup file not listed. Stats: 405 with `Allow` in the panel's language, its
charset and `no-store`. A subdomain's parent certificate found for a name in capitals or with `%2E`, not for `%252E`.
In the sources: an exception's text only in the log (rule r19), every command by its full path. **NginxRepairTest**:
the repaired text (no file: the installer's; another vhosts path made the panel's; the include outside the http block
removed, never taken for one inside; braces in comments and strings not counted; no http block left alone, said), the
file written in one step with the file of before beside it, a refused one put back byte for byte, a link left alone.
**RolesTest**: the key's route, a backup's download and deletion, a site's deletion and change ask for a recent
confirmation (a sign-in alone not counting; the key and the download on a GET too). **VhostRoutesTest**: a making's
failure said with the kind of its exception, never its text. 146 faults planted on the VM, all caught (four after a stronger test).
In Chrome, the e2e bench of stage 4 on the VM's panel (the kit's vhost6a-e2e.zsh: vhost5.js, then vhost6a.js): the
stage 5 flow again (57 checks, all OK in 550 s), then the key off the edit page and "Show the key" behind a
confirmation counted (a sign-in alone not counting, none asked again within its minutes), the site saved with the key's
field empty keeping its own key and certificate, a backup made, downloaded and deleted, the site deleted, every line in
the audit log and none with a key or a certificate's text (23 checks, all OK in 106 s, 06/12/2026).

**SITES-OUT-OF-ROOT.md stage 6b** (5 December 2026). **CloudflareDnsTest**, Cloudflare in the work part and root
checking every answer; a Cloudflare of the test's own (zones and records per token, a token it refuses, a failing
add, list or delete), the work part answered in the test's process or over a real internal call. The work part's side:
an order's zones (the longer zone's account when two hold the name; another account's shorter zone used when the
longer one's account refuses; a refusal said with the account's label and Cloudflare's reason only when no account
holds the name; an account without a token not one), the TXT record written (an id that is not Cloudflare's refused),
its removal only when Cloudflare shows under the id the order's own record (another record, another value, a list that
fails: left alone and said), and every value refused before Cloudflare is asked (a name with a space, a path, over 253
characters, more than 200 names, an unknown operation). Root's side: every lie of the work part about an order (a zone
that does not hold the name, an account that is not a number, an id that is not one, fewer zones than names, a key not
expected, a value name that is not one, a refusal with something more, "removed" as text) is a wrong answer said as
such, the values it may show made printable; no answer is said as such; an add whose answer is lost is removed by its
value at once or at the next start; root waits for the name servers' seconds and a step more. The "New site" form's
look-up and a new subdomain's records through the real handlers (an account no longer the panel's, a name outside its
zones, a parent's record that is not an address: said or refused; an exception said by its kind only). The TXT
questions in Java against a DNS server of the test's own (a challenge's value as it is, JNDI's quotes taken off, two
strings of one record one value, two records both, NXDOMAIN and no TXT an empty list, nothing cached, a silent server
given up after about 6 seconds, nothing listening, a name not resolved), and the whole "visible" step through
`localhost.my.domain`, whose first address does not answer: the next one is asked. In the sources: root's classes hold
no token, read no account, make no Cloudflare client, run no drill; the call registered in the work part only. An
answer over the internal call's bound refused, never read whole. A reason the work part sends is Cloudflare's words or
a key of the panel's with its values (`CloudflareDns.why`), never its own sentence in its own language: a refusal, a
zone's failure and a deletion that never got Cloudflare's answer are read by root in English while the work part
speaks Italian; a key that is not a reason's, a value not text or with a name that is not one, a reason inside a
reason: wrong answers. **VhostDeletionTest**: the work part's lies about a
deletion's plan (a record of a name not asked or of another zone, an address that is not one, a record that stays
without saying why, a note or a reason with a key not expected...) refuse the plan and remove nothing; its lies about a
removal (two results for one record, "ok" as text, no result) are said as wrong answers; Cloudflare's own words made
printable; Cloudflare never answering a removal: each record said in root's language from the reason's key.
**SiteAcmeTest**: a call that never got Cloudflare's answer said by the exception's kind only, never its text (r19), and
its text in the work part's log with what was asked. **SitePhpTest**: after the panel's reload only its own nginx's
workers are waited for, never another nginx's (a bench's, a jail's). **WorkPartTest**: once the accounts are moved root reads and writes none, even with a table of them back;
at start, root's table gone is what says the move is done. Stage 6b: 137 faults planted on the VM, all caught (22 after
a stronger test, three for what was fixed on the way, listed in SITES-OUT-OF-ROOT.md; one line removed as redundant).

**SITES-OUT-OF-ROOT.md stage 6c** (5 December 2026). **SiteApisTest**, the site routes served by the work part:
each page with the real handler and root's operations asked in the same process with a real request token
(`FakeExchange` opens it as the root part would). Root's side of each operation: a name that is no site's answered
`exists: false` and nothing written; a request that may only read refused a change; another page's token refused; each
line with the administrator and the address, never the Host or the session. The parent's certificate only from a site
the panel has (a deleted site's leftover files, a certificate that is a link: none). The certificate card: an order, a
stop and acme.sh's package each only for its own action, and the page's token compared in constant time. The token
root opens for a forwarded request (`SSLWebServer.workToken`): its action (a stop's request stops and orders nothing; one
whose action root did not read, nothing), its administrator and address, a GET's only reading. In the sources: no page
of the work part calls root's code directly, and no exception's text or path in an answer of the sites' code (rule r19).
**WorkOpsTest**: each new operation's routes, change and actions; `Context.once` (the same operation a second time in a
request refused, another request's not); every changing operation of the sites gives its own name to `once` first
thing (read in `SiteOps`, fifteen). **VhostRoutesTest**: the making's fields, the making, the change and the deletion
asked of root, each once per request, a deletion while the name is busy 409. **VhostStage1Test** section 6: the order
keys and requests of no site removed at start (a folder, a link never followed), a site's kept, before the renewals are
scheduled. **SiteUserTest**: a site's folder missing said with its name, never its path. **WorkPartTest**: the routes of
the work part. Stage 6c: 112 faults planted on the VM, all caught (17 after a stronger test, listed in
SITES-OUT-OF-ROOT.md section 6c).

**SiteJailBoundaryTest** (SITE-JAIL-BOUNDARY.md stage 1, security review of 01/12/2026, F8, F25, F34, F61, F62, F68,
F69; as root on the VM) — what the host trusts of what a jail's root or a site's user writes. A site's account is found
by its home under /home/panel, never by the full name chpass(1) lets it change: an account with the comment of a site
and another home is nobody's site, a site's account with a real shell is not a person for crontab(1), nor are the
panel's own users. A job is moved into a site's crontab only out of root's or a person's: never out of another site's
crontab. Crontabs (the server's and the jails') read with a ceiling, the sites' list read once per page and per move;
a crontab too large is shown as such, the page and Move all go on. Certificates and keys read only as regular files,
without following a link, at most 1 MB, a FIFO never opened; the SSL diagnostics, the vhost checker, the edit page and
a new subdomain's parent certificate and key all read through it. With -De2e.vm=yes, on the VM: a setuid copy of id
left in a jail's /tmp gives root to nobody from the host's path while the jails' datasets have setuid on, and nothing
once the panel's start has turned it off (new jails are born without it); PHP-FPM still starts in the jail.
**SiteUserTest** checks the account by its home (the panel's users never a site's); **SiteCronTest** the jobs' sources;
**JailCronTest** a crontab found at the start in a jail where the site's PHP does not run, left there and said in the
log, never installed elsewhere (F34). Twenty-eight faults planted on the VM, all caught.

**SiteJailMountsTest** (SITE-JAIL-BOUNDARY.md stage 2, security review of 01/12/2026, F13, F16, F20, F21, F31, F46, F55,
F64; as root on the VM) — what a jail sees of a site, and who writes where only root writes. The guard: in the site's
folder the links, FIFOs and sockets with the name of one of its folders removed (the administrator's own links kept),
in logs/ all but the two log links with exactly their text, in ssl/ all of them; nothing followed, a site's folder that
is a link refused. A link made in place of a file keeps the file beside it, never over a folder. The mount points in a
jail: every folder on the way pinned (sunlnk) and checked after the flag, the folders on the way with the host's owner
and mode; a link on the way refused and never pinned, another file system on the way refused, the host's folder never
flagged once mounted, another folder mounted at the point refused, the same folder mounted there by unionfs (mount -p
shows it as nullfs does) not taken for the panel's mount. With -De2e.vm=yes, in PHP's real jail: the jail's
root cannot rename, remove or unflag a mount point nor a folder above it; a setuid copy of id in a site's folder gives
root to nobody when mounted without nosuid, and nothing with nosuid, as the panel mounts it; newsyslog run as a site's
user rotates and compresses its own php_errors.log, and a link to a file of root's planted as cron.log is refused
(newsyslog cannot read it: it stops before compressing, the site's own log rotated all the same), nothing of root's
read nor copied. In the sources: the file manager and the backups as the site's user, the three mounts nosuid, each
verified, the migration after the jails start, the guard before the pools at every start.
**SitePhpTest** section 3: public_html, tmp and site_logs mounted nosuid, never the site's whole folder; the guard and
site_logs/ before the mounts; in the jail its own logs/ (root and the site's group, rwxr-x---) with the two links; the
pool's errors in site_logs/. Section 3b: a site mounted whole (a server of before) unmounted at the start and given its
three mounts, its pool moved, PHP-FPM up again; a whole folder that will not unmount (PHP-FPM stopped, then forced) left
as it is and said, the jail's PHP-FPM started again for its other sites, moved at the next start; a mount that lands elsewhere taken down and undone; a site still mounted
whole moved back to the server loses the mount and its line of before. **SiteUserTest**: the pools' errors in
site_logs/ (written before: moved), the guard before the owners, site_logs/ guarded before its logs are made, the links
in logs/, the guard and the site's own logs for every isolated site at every start. **VhostStage1Test** section 5: root's newsyslog lists only
nginx's logs; each site's own file, read by its user, run by cron as that user; a deleted site's file removed, the rest
of the folder kept; the folder readable even when the umask left it closed. **SafeTreeRaceTest**: the guard in "Fix
permissions" against a jail's root's links, in site_logs/ too (a link where cron.log goes removed, the site's own kept);
the site's own entries of before at its root (20/12/2026: FreeBSD Web Panel's PHP ran as www) given to its user as
public_html, a folder of www's with what is in it and a file of www's, a file with another name, root's folder, another
user's and a link to a folder of www's elsewhere left as they are. **SiteFilesTest**: the file manager and the backups as the site's user,
whether its PHP runs on the server or in a jail. Forty-one faults planted on the VM, all caught (three after a stronger test).

**PAGES-SHAPE.md section 17** (06/12/2026), the sites' pages in the pages' shape. **SiteApisTest**: every API of
`handlers/vhost` and `handlers/ssl` framed by `ExchangeHelpers.serve`, none with a frame, a method check, a body reader
or a token of its own (read in the sources); another method 405 with `Allow` in the panel's language; the token only in
the X-CSRF-Token header (in the body, as until 06/12/2026, 403) and never in an answer; root's answers through
`SiteApi.relay` (a success as root made it, anything else `{"success": false, "error"}` with root's status, a refusal
said with a 2xx a 409, 400 or 500, root's other fields kept); no name or one that is not a text 400, a name that is no
site's 404, nothing read for either; nginx's health with "success" and "healthy" apart, a repair not finished a failure
with what was done and what is left (also when only the diagnosis after still finds something), nginx's words without
the configuration's paths; a PHP version that is not a text (84, 8.5) refused; acme.sh's install while the packages'
turn is another's a 409 that says who holds it; an isolated site's errors with the file's name only; every site isolated
with each site's steps; a new site's parent looked for only for a name a new site may take ("a..b", an empty label or
one of the panel's entries: 400); every reading of a CSRF token compared in constant time. **VhostRoutesTest**: the
making and the change ask the token before the body (without it, a body over the bound or not JSON: 403, never read) and
give root the body as it came; the list, the jobs and the deletion's preview in the shape; the Cloudflare switch root
could not save a 500. **VhostDeletionTest**: a deletion refused in the shape, nginx's and the reload's words without
paths. Faults planted on the VM: 63; 50 caught at once, 10 once the tests were stronger, and 3 in lines of
`SiteApi.relay` with no effect, which went.

**VHOST-OVERHAUL.md stage 7** (12/12/2026), what the bench of before found. **StartWorkTest**: the line "DaemoxCP Web:
the work at start is over" said once, only after the start's own line and once every thread of the start's work
(`StartWork.start`) has ended, also when one throws or ends before the start's line; the wait of the jails' first work
is what is left of the 90 seconds since the server booted (`kern.boottime` read on FreeBSD), none on a panel restarted
later; read in the sources: the five threads of the start's work counted, a PHP-FPM left held let go before the thread,
the line said after both start lines, and the update (`daemoxcp-web-update`, until 18/12/2026 `upgrade-panel.sh`)
waiting for it (or for a start that failed) before it compares the state. **SitePhpTest** (section 3b): a site mounted whole in a jail moves to its three mounts with the
jail's PHP-FPM held still (SIGSTOP) from the unmount to the three mounts, its masters first and then their workers, only
php-fpm processes with numbers for pid and parent, let go (SIGCONT) before PHP-FPM is told anything; a site not mounted
whole never holds it; a whole folder still busy tried five times, PHP-FPM let go a moment between two tries and before
it is stopped at last; a move undone once PHP-FPM is let go (the undo's unmounts after); a PHP-FPM a panel left held
when it stopped let go at the next start (state T, php-fpm only). **SiteJailMountsTest** reads the same in the sources.
**layout-browser-test.js**: a notice says its kind once (a text that already begins with "Error:" gets no hidden
"Error:" before it). Faults planted: 39; 37 in the Java on the VM, 35 caught at once and 2 once SitePhpTest
was stronger (every move holding the jail's PHP-FPM, a move undone while it was held), and 2 in `panelSay`, caught by
layout-browser-test.js.

**VHOST-OVERHAUL.md stage 7**, what the clean install from the README found (12/12/2026): the nginx job is named for
what its script does (**ServerSetupTest** since 28/12/2026). **WelcomeTest**: no message window of the console built
outside Welcome (the one that wraps), the emergency code's among them. **WorkPartTest** (sections 1c, 1d): the work
part's start makes its user and group, then opens the root operations' socket, then starts its process, and nothing else
opens that socket; the panel's data folder, missing, made root's and 0755 under a folder of another group, one already
there left as it is, a link or a file in its place refused. **WorkOpsTest** (section 3d): why the socket could not be
opened, a missing user or group by its name, an exception without a message by its kind, never "null". **PidFilesTest**:
the processes of a user that does not exist said ended at once. **SeparationTest** (section 8d): a request never left without an answer: a handler that throws, before anything went out, gets a 500 with the generic text (never the exception's) and the panel's headers, and the route, the exception's kind and message go to the log; an answer already started is left as it is; the exchange closed in every case, every answer given before it; the web part's forwarding the same, with a failure on the way; every context of the server through it. **SoftwareVersionsTest** (the closing round, MySQL against the mysqld on the disk): the package 8.4.13.1 with a mysqld that says 8.4.13 needs no restart, a binary replaced under a running server does, the package only when the binary does not answer, one release never taken for another, a version not known claims nothing; the MySQL 8.4 check compares the same way. **SiteAcmeTest** stops its bench when ended by a signal, refuses to start on the bench's ports in use and forgets its names at the start too. **KafkaApiTest** (the closing round run again): a topics tool that lists in 12 s and creates or deletes in 17 s does all three, one that never answers is refused within 40 s, and a missing topic's 404 comes in about one list's time, measured beside it. **KafkaSnapshotsTest**: a console consumer that answers in 33 s, more than the tool's start alone, is read, and it is told `--timeout-ms 10000`. **KafkaServicesTest** and **KafkaMigrationChecksTest**: the quorum asked with 30 s. **PhpFpmReloadTest**: the pid file away for the whole reload in its third case. **MysqlOwnershipTest**: the MySQL page's list read by the database and the user (mot_a_1 has two rows, newest first: looked for by the database alone, it was mot_dup's whenever the two were made in two different seconds), the row in the check's line. Faults planted: 68; 2 in the MySQL list's handler (no host, "open" said the other way), both caught; 12 in Kafka's tools' time and PHP-FPM's reload, 11 caught at once and 1 (the consumer given only its tool's start) once the slow consumer took longer than that; 11 in MySQL's version, 10 caught at once and 1 (a version not known said different) once its check was added; 31 in the clean install's fixes, 30 caught at once and 1 escaped because its line was redundant (the data folder's link check: a link in its place is not a folder and is refused anyway), the line removed; 12 in the answer of a failure, all caught (one planted again in a form that compiles).

**MAIL-PARITY.md stage 3, the MySQL CA's key 0600 from the start** (18/12/2026). **MysqlSslDirTest** (the installer):
the installer wrote the CA's key with `openssl genrsa 2048 > $SSL_DIR/ca-key.pem`, so under the umask 022 of the panel's
children it was 0644 until the script's last chmod, readable meanwhile by the group mysql, which enters the folder: with
it mysqld could sign a client certificate for any MySQL user. Now an old key is removed and the new one made by
`genrsa -out` in a umask 077. No key of the script is written by the shell; the script's two lines, run under the umask
022 over an old key 0644, give a new key 0600 at once; the old line under the same umask gives 0644 (measured).

**MAIL-PARITY.md stage 3, every route only at its own path** (18/12/2026). **ExactRoutesTest** (new, no network, no
root): every route of `Routes.all()` through `SSLWebServer.onlyItsPath`, as the server wraps it, is served at its own
path and with a query, and gets 404 at its path plus `x`, `/`, `/x`, `/x/y`, `%2Fx` and with a letter written as `%XX`,
its handler never run; the five folders of files still get the longer paths. The 404 is JSON with the text under `/api/`
and for an API's route outside it (`/files_api`), the not-found page elsewhere (`/robots.txt`, `/.git/config`,
`/index/x`), with the strict policy, never kept, its language from the cookie, then the browser's, its title, one h1 and
the link back to the panel. The web part's forwarding answers 404 before forwarding. In the sources: every context of
the server wraps its handler in `onlyItsPath`, the root part takes only the exact path, and every address the pages and
their scripts use is a route (the two literals that are text, not addresses, named, and still there). **SeparationTest**
(section 7): the root part refuses `/stats` sent as `/stats/x`, `/statsx`, `/stats/`, `/st%61ts`, the handler never run.
**contrast-browser-test.js**: the not-found page in both themes.

**MAIL-PARITY.md stage 3, a boot environment only by its whole name** (18/12/2026). **BootEnvironmentsTest** (new):
after `bectl create` the way back of a FreeBSD update and of the patches was checked with a line of `bectl list` that
began with its name, so another boot environment whose name starts with it would have passed for it; a deletion was
checked with `grep -qx`, where a dot matched any letter. `BootEnvironments.listed` compares the first column of
`bectl list -H`, whole: a prefix, a longer name, a dot for another letter, the name as a mountpoint, a short line, an
empty name or one with a tab or a new line are not there. In the sources: both checks use `exists`, the deletion
`listed`, no `startsWith(beName)`, no grep. On the VM, read only: the boot environment in use is there, its name with a
letter more or less is not.

**MAIL-PARITY.md stage 3, state whole or nothing** (18/12/2026). **StateFilesTest** (new, as root on the VM, in its
own folder): a state file cut half way, empty, not UTF-8, an array, with text after the object, a link or a folder in
its place is put aside as `<name>.unreadable-<UTC time>` with the same bytes and read as none, instead of being written
over by the next save; a state written is 0600, a new file every time. `AtomicReplace` keeps a system file's owner,
group and permissions, refuses a link in its place, sets a group before the move, and syncs the new file before it.
The version jump (its card names the file put aside), the MySQL clients, the addresses added to rc.conf and
Cloudflare's ranges, each in the test's folder. In the sources: the rc.d script, nginx.conf, fail2ban's files and
Kafka's written whole, jail.local no longer appended to, no fixed name for a new file, no Italian in the jump's log.
KafkaAuthTest: a connector's password file of Kafka's group (another one on a system without Kafka), and a failed
write leaves no new file.

**No permission claimed** (20/12/2026). The FreeBSD notice in the READMEs, TRADEMARKS.md and the panel's footer
said that The FreeBSD Foundation had given its permission for the mark: the sentence the Foundation gives only to
those it has given permission, and DaemoxCP has none, from any owner. It now reads "FreeBSD is a
registered trademark of The FreeBSD Foundation", with DaemoxCP not affiliated with, sponsored or endorsed by it.
**ProjectLinksTest** now fails when any text the project ships (the READMEs, TRADEMARKS.md, THIRD-PARTY-NOTICES.md,
the panel's resources) claims a permission or a licence from a trademark owner.

**A reload of PHP-FPM lets the requests in flight end** (20/12/2026). **PhpFpmGracefulTest** (new, as root on
FreeBSD, in its own folders, no command run for real): php-fpm.conf's [global] section gets
`process_control_timeout = 10s`, the package's commented line replaced in its place or the lines right after
"[global]", every other line as it was; the owner's own value, a link in the file's place or no [global] leave it
alone, and the second start asks and says nothing. On the server the new file is shown to php-fpm -t before it
replaces the old one, which keeps its owner and permissions; refused while the old one passes, the old one stays and a
WARNING says why; refused with the old one refused too (no pool), it is written. PHP-FPM is reloaded only when it
runs. In a jail the same through PhpJails' runner, the test run in the jail, put back when refused, no test while the
jail is stopped. In the sources: before every reload of the start, in the jails' thread right after the stopped ones
start, at a jail's making before its example pool goes, and 30 s of wait for a new pool's socket (the isolation and a
move between PHP versions), since a reload now waits up to 10 s for the requests before the new master makes it.

**The file manager made anew** (23/12/2026): permissions, moving, copying, looking for a name, `.zip` archives, files in
and out in pieces, previous versions, the editor as tall as its page. **SiteFilesTest**, sections 2a to 2d, in its own
folders with links planted: which permissions may be given (never a web server that writes, never another site that
reads, never setuid), to one entry and to everything in a folder with links and other users' files left as they are; a
move or a copy never through a link nor into itself; an archive whose names leave the folder, repeat or are not names is
refused before anything is written, one made by Windows keeps its accented letters; a file in pieces is not in the site
until it is whole, one given up or abandoned leaves nothing, one replaced keeps its permissions and its previous version;
a text changed by someone else meanwhile, a read-only one, one in ISO-8859-1; and through the real worker, as the user
nobody, what belongs to root. **SiteApisTest**, "filesOf23December": what the page hands to root and root to the worker
for each action, the lines of the audit log, a download in pieces with one line, its headers. In Chromium, on the pages of
PageGenerator, with the site simulated: **files-browser-test.js** (every action by mouse and by keyboard, in both widths)
and **editor-height-browser-test.js** (the file manager's, php.ini's, www.conf's and my.cnf's editors: their stylesheet
was linked after the page's and made them 300 px tall; on the pages of before it fails).

### An installation that forgives mistakes (23/12/2026)

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.GuidedSetupTest       # openssl, a database/ folder of its own
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.TerminalMenuTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.gui.ZoneListTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.InstallCheckTest   # as root on FreeBSD the real reading too
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.OutsideCheckTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PortsTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NginxReloadTest     # with nginx, on one of its own too
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.NotInstalledTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ZoneDnsTest
    NODE_PATH=$(npm root -g) node tests/panel-door-browser-test.js <folder of the pages> [<folder for screenshots>]
    NODE_PATH=$(npm root -g) node tests/server-time-browser-test.js <folder of the pages> [<folder for screenshots>]
    NODE_PATH=$(npm root -g) node tests/panel-name-browser-test.js <folder of the pages> [<folder for screenshots>]
    zsh tests/menu-mistakes.zsh web <ssh key> <host> <panel folder> <jar's name> <server's address>

**GuidedSetupTest** — menu option 2 one question at a time, on a terminal of 80 x 24 that is not there, key by
key, in both languages: every window whole on the screen, every mistake of a first installation refused with its own
words, then what is saved read back from the database. **TerminalMenuTest** — the menu in that same terminal, in both
languages: the language asked the first time and changed at any time, the first page in every state a server can be in,
every page with its text whole, an installation followed, failed and cut, the way out, the emergency code with its
administrator, its line in the audit log and its email. **ServerSetupTest** — what "Install the server" runs, in which
order, what it leaves out, what a failure leaves and what going on does. **MenuPartsTest** — the choices kept, the time
zone without the clock and the DNS, the panel started as a service and why when it does not start, FreeBSD's newest
patches believed only with the key this server knows. **ZoneListTest** — the time zone from the list of them all: none lost, the server's own
kept by two Enters, a letter that goes to a city, Esc back to the areas, a name written wrong and asked again.
**InstallCheckTest** — "Check the installation" and `--check`: a good installation says
everything is in order, and each mistake is found by itself with what to do; what stops an installation before it starts.
**PortsTest** — the panel on another port: one that a program of the server has is refused with its name, the advice names
only ports the panel can have, and the port is written in nowhere else.
**NginxReloadTest** — nginx's reload is over when the new configuration answers: on a real nginx of the test's own, asked
right after it twenty times; a port another program has is a reload that failed, with nginx's reason; and no other code of
the panel reloads nginx by itself.
**OutsideCheckTest** — what a stranger gets from the panel's name, each answer told apart. **ZoneDnsTest** — the name asked
of its own zone's name servers, with a DNS made by the test: who has just added a record and presses "Try again" hears the
new answer, not the one the server's resolver remembers.

**panel-door-browser-test.js** — in Chromium, with the server simulated: "Who can open this panel" on the Settings page
step by step (this computer's address, the rule to copy, the look from outside with each answer) and "Check the
installation", on a wide screen and on a phone 320 px wide.

**menu-mistakes.zsh** — the real menu in a real terminal on a server just installed (tmux, 80 x 24), with every mistake
made on purpose: an address with https://, a name not in the DNS, a name without the proxy that is put right while the
window waits, the key in the certificate's place and the other way round, a file that is not there, a certificate for
another name, one that has ended, another certificate's key. Nothing is saved before the last answer; then "Check the
installation" changes nothing on the server. It writes the panel's configuration: a test server only.

**MenuLogTest** — while the menu is open the log's lines go to `menu.log`, only the warnings also to the terminal; with
the panel started in the terminal they are on it again; a link in the file's place is never followed and no line is lost.
**PanelFolderTest** — the program opened from another folder, or by a user who is not root, says so with the line to
write and leaves nothing there. **PhpJailsTest**, section 7b — option 3 interrupted halfway (the terminal's connection
cut, a power cut): while the base was downloaded, and after the jail's configuration was written but before PHP was in it.
The jail is not offered to the sites, what is left is taken down at the panel's start or at the next try, and then it is
made; the two states an earlier panel left without a mark are recognised. Never touched: one with a site's PHP in it, one
whose dataset is not mounted, one another program is making right now (a second Java holds its mark, then is killed).

**MysqlReinstallTest** — MySQL installed again from the terminal menu (Maintenance) deletes no database: the data folder,
my.cnf, the TLS settings and the certificates are renamed aside with the time, all or none, with MySQL stopped; an
installation cut halfway has no database and nothing to keep; a link in the data folder's place, a name already taken, a
data folder that is a file system of its own are refused before MySQL is stopped; a MySQL that does not stop, or is still
recovering (no pid file for rc: seen by its process), is left as it is; a rename that fails puts the others back and
starts MySQL again. The way back, `--mysql-back`: every file as it was, the MySQL of the meantime set aside in its turn;
one put back that does not start or answer, everything as it was; root's password of then given the panel's at one start,
with a file that only MySQL's group reads; one that does not stop either is not moved, and it is said where the other is. The
panel's list of MySQL users follows (also WorkPartTest: kept under the same name, once, with ids, passwords and dates).
From before its data goes until the new one has root's password MySQL does not start with the server, or a power cut in
between would leave the empty MySQL, without a root password, that FreeBSD's rc makes by itself; and the one-start setting
with root's password, if a power cut left it, goes at the panel's start. Tried on the VM too, with a real MySQL, rows, a
site's user and the PHP jail.

### Files saved, copied and unpacked whole or not at all (23/12/2026)

**SiteFilesTest**, section 2e and, as root on FreeBSD, 4b: a text saved takes the place of the one before in one move, with its
owner, group and permissions; with a disk of 4 MB really full the file stays as it was and the page says why; a copy that
fails halfway leaves nothing of itself.

**SiteFilesTest**, sections 5 and 6: a site's backup and a database's copy are made in a hidden folder beside their place and take
their name in one move, once whole and on the disk (HalfMade): one stopped halfway is never in the list, and what a power cut
left is removed at the next start.

### The nightly check of the files' permissions (23/12/2026)

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SitePermissionCheckTest     # as root on FreeBSD the real walk too

**SitePermissionCheckTest** — once a night by the server's clock, the nights it moves included; no mode, of all 4096, gets a
bit it did not have; what the page and the report say; then, as root, a site's real folders with files open to everybody,
closed further, with another name, behind a link, set-user-id: what must be closed is, the rest is as it was, owners
included, and a second night finds nothing. A file of the site's in another group, which the web server reads as one of the
others, goes to the web server's group with what others could read; one of another user (root, a person) loses only what
others could write, so that the site still reads it. **files-browser-test.js**: what the file manager says of the last night.

### Long work on a site's files, and the names of old sites (23/12/2026)

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.FileJobsTest
    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlBackupTest

**FileJobsTest** — a copy, an archive, a deletion, a backup longer than twenty seconds goes on by itself: a number to ask with,
for who started it alone; one at a time for a site, two on the server and two backups apart; short changes of a site one after
the other, a single file's deletion among them; a site being deleted or given its user refuses them, and waits for one being
worked on to end (also **SiteApisTest**, with their lines in the log). Meanwhile neither the panel nor the server restarts from
the pages; stopped all the same, the panel stops the programs that may last, before it closes the database their lines go to, and says
which (a second Java, killed with a backup going).
**files-browser-test.js**: the page follows them, also when it is opened again or the panel starts again meanwhile.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.FilesBeingMadeTest

**FilesBeingMadeTest** — a copy or an archive cut by the panel's stop, or by the power: written down for root alone while it
is made, hidden and removed at the next start, one site after the other and as a work on its files; a site busy with
something else is waited for; what cannot be removed is in sight, to delete. The site's worker is a stand-in.

**SiteFilesTest**, section 2f: what is being copied or opened is made beside and takes its place whole, locked
folders in it included; the page does not show it, by the name root gave it and not by its shape, or a site could hide files
by it, and a search does not go into it; what a power cut leaves is on the page, and at once gone when the worker is stopped by its limit; an archive damaged at one of its files is
refused, not opened as if it ended there. Section 2g, on FreeBSD: names that are not UTF-8 (three thousand of random bytes)
are listed and found again byte by byte, a name with a backslash too. **WorkAnswerTest**: every name a download can carry
passes from the work part to the browser.

**MysqlBackupTest** — with programs in place of mysqldump: a copy is whole or not there, and however it ends (refused, stopped,
failed, too long) no mysqldump stays behind. **MysqlReinstallTest**, sections 6 and 6b: MySQL that takes long to stop is waited
for; when whether it runs cannot be told nothing is moved; a database made meanwhile is set aside, not deleted; one whose
package is gone while it runs is stopped by its process first, and said to be off if then its data cannot be moved.
**PhpJailsTest**, section 7b: another program that finishes a jail meanwhile, for four seconds, never has it taken for an
interrupted one; the mark of the one being made is held for as long as it is made (the other program takes it as the panel
does: a lock is lost by whoever opens its file again and closes it).

### The sites' FTP users (24/12/2026)

**FtpSignInTest** — the program that says who enters (FtpSignIn): the question as pure-ftpd writes it, one with a line
twice or without its end refused; a name, a password, an address and a missing encryption refused with the same answer;
the addresses of both families, prefixes, an IPv6 zone; a list cut or edited by hand never opens to everybody; the
addresses that try passwords counted and forgotten; the program itself over its socket, slow and silent clients
included. Runs anywhere.
**SiteFtpTest** — the users' list and its refusals, the jail's configuration, mounts, files and service as they are
written, pf's table and its rule, fail2ban's jail, the certificate (its names, its days, the one of another name), when
one is renewed: thirty days before, on a day when nobody is connected until seven are left. A list that cannot be read
stays where it is, said, until a person starts again. Runs anywhere.
**FtpLiveE2ETest** (`[site another-site]`, by default the first two with a user of their own) — the real server on the
test machine, with curl: turned on, only encrypted, the wrong name, password and address refused, files with the site's
owner and rights, links and `..` that never lead out of the user's folder, a download cut when its user is stopped,
nothing to look around with in the jail, fail2ban, the site deleted, turned off with nothing left. A public_html
replaced by hand and a program that is not the server's of now are put right by the daily round. The daily round and
the page change the list at the same moment, forty times: with two locks instead of one, 4 of 14 changes were undone.
Every place taken from the machine itself: it still answers, and is not started again; a site's program does not reach
it. A link planted where the jail writes is not followed at the next start; a certificate written but not in the jail
yet gets there. A user stopped: a sign-in under way is closed a moment later, whoever enters after the change is not.
Nothing can be written (as with a full disk): who must go goes all the same, a turning on that fails leaves nothing
running, a server written as off but running is said and stopped.
As root on the VM, with the FTP server off and no users, from a jar every user can read (the program that says who
enters is started from it, as its own user): otherwise it does nothing.
**ftp-browser-test.js** — the FTP users page and the card in the site's page, with the simulated server: off, on, the
two certificates, each refusal beside its field, the password shown once and copied, the addresses with "add mine", a
user whose folder is gone, a list not read, both languages, 320 px and the keyboard.

**GuideDatesTest** — every guide (the READMEs and the two of tools/upgrade, in both languages) says when it was written
and when it last changed: the dates are the kept ones, in the guide's own language, and a guide changed without its date
fails. After changing a guide: `sh tools/guide-dates.sh`. Runs anywhere.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.GuideDatesTest

**NightRotationTest** — what is written after the night's rotation, with an nginx of the test's own and the real
newsyslog: the visit after it is in the site's new log, and is lost when the site's logs/ is closed to nginx's workers, as
it was until 28/12/2026; a server in that state put right without a reload; nginx's own logs and PHP-FPM's, left to the
owner's newsyslog file when it has them; Kafka's old logs removed also where no installer wrote the line. As root on the
VM, with nginx installed.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NightRotationTest

**The Fail2ban page and the bans by hand** (28/12/2026). **BanListTest**: an address, an IPv6 /64 or a network read in its
one form, what is refused and why (names, host bits, too wide, nobody's, one's own, the server's, Cloudflare's, the ones
never banned), the times, the file's text there and back, a hand's mistake kept as a comment. **JailSectionTest**: one value
of jail.local changed, everything else byte for byte. **LoginGuardTest**: fail2ban's numbers, SSH in or out, the addresses
never banned, a ban by hand in place of the jail's own, with a fail2ban of the test's; when fail2ban does not take a change
the file goes back. **AddressBansTest**: what is banned is in the file, in pf and refused by the panel, for as long as it was
asked; pf that lost its rules, or their table only, gets them back; the web part's list after a change. **AddressBansLiveTest**
(root, pf on; otherwise skipped): the same with FreeBSD's own pf, in an anchor of the test's own.
**security-browser-test.js**: the page with the simulated answers, in English and Italian, 320 to 1366 px.
On a real panel, with a visitor of its own behind pf: `bans-live.js` of the test kit.

**SetETest** (31/12/2026) — in the scripts with `set -e`, no `X=$(a command that can say no)` that would end the script in silence:
the installation of Kafka ended so at its eighth step, with nothing said, when rc.conf had no options of Kafka Connect.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.scripts.SetETest

**ServerActionsTest** (31/12/2026) — what is changed from the terminal menu is in the activity log: the line says what changed, with no
address, certificate or password in it, and every window of the menu that saves writes one (looked for in the sources).
GuidedSetupTest reads one back after the menu's own form.

    java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.security.ServerActionsTest
