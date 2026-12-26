# DaemoxCP Web: every MySQL account opens only with its own certificate (plan)

19 December 2026. Created by Pietro Giuseppe D'Amico.

**Status: chosen by the owner on 19/12/2026** ("noi dobbiamo costruire qualcosa di sicuro a prescindere da com'è
adesso"): one certificate per account, bound with `REQUIRE SUBJECT`, never a certificate shared by the sites. What
the panel makes simple is the use: it makes, places, renews and revokes the certificates, and shows each site the
exact lines to connect.

Measured on the test VM (FreeBSD 15.1, arm64, MySQL 8.4.13, PHP 8.4.28 in the panel's jail). No production server was
touched; a real web server was only read.

**Stage 1 done (19/12): the rule, the store, the one writer, the import.** 22 planted faults, each caught.

**Stage 2 done (19/12): the site link.** 18 planted faults, each caught; on the bench panel, from the browser: an account
made for a site, moved to another, given to a site then deleted with it, an SQL import into it, then deleted, with
MySQL's answer read after each step (the current certificate in, the one before and none refused). How it is built:

- `mysql_users.site` (empty: no site). A table made before gets the column wherever it is (the work part's, or the
  root part's own before the move: `WorkPart.moveTables` adds it first, so an old panel's table moves whole).
- The sites are the panel's nginx files (`VirtualHost.inventoryRead`): root alone says whether a site exists. The
  creation's clause and the change of site are refused for a site the panel does not have; a site the panel no longer
  has is read as none at every start (`MysqlAccounts.withKnownSites`).
- A change of site (`/mysql_user_site`): root makes the certificate for the new use and revokes the one before, then
  the work part writes the list. An account that no longer wants a certificate of its own (open, no site, the switch
  off) has the one before revoked and removed.
- A site deleted keeps its folder (`VirtualHost.delete`): its accounts lose the site, their certificates are made again
  and the ones the site had are revoked (`MysqlAccounts.siteGone`), and their copies leave the site's folder.
- Not yet: suggesting a site for the accounts of before (stage 5, with the banner).

**Stage 3 done (19/12): the site's copy.** 28 planted faults, each caught (two only after a check was added: the group
JailFiles gives where the folder's differs, and the copy placed at an account's creation). On the bench panel, from the
browser: at the first start the three sites already in a jail got `mysql_tls/` mounted read-only by themselves, the
second start did nothing; then an account made for a site, moved, given to a new site, the site deleted: after each
step the copy is where the list says, root:&lt;the site's group&gt; 0640 in a folder 0750, the jail's root cannot write
in it, and the site's own PHP in its jail gets in with mysqli and PDO (the server's certificate checked against the
copy's `ca.pem`), while the site it was taken from no longer does. Section 3.3 says how it is built. Measured on the
way: a MySQL certificate of another CA breaks the revocations and the sites' check (section 2, decided in 3.3b).

**Stage 7 done (20/12).**

- **The closing run, on the bench panel upgraded to this branch's jar.** The whole suite (190 classes), the 54
  generated pages with their checks, every browser test, the kit's live flows (sign-in, cron, services, sites, Kafka,
  the vhosts, the MySQL page, security rounds B to E, MySQL from outside) and the live browser tests of
  `web-live-100.zsh` (headings, page names, touch and motion, idle sessions, brand icons, icons, contrast, the release
  notice). Found and fixed: six suite findings (a state named like a plural, `other`, now `outside`, in the classes,
  the pages and both languages; a temporary copy without its leftovers' removal; two unused imports; a test counting
  the Kafka operations; comments in Italian; a message allowed in a test of the sites' APIs), the SSL page's refusal
  of the list of hand-made accounts drawn in yellow instead of red, a date test that failed when the second turned
  between two lines, a browser test still naming `other`, and, older than this work, the SQL export page's file
  headings without their icon. Five of the kit's flows still spoke of the shared client certificate (the password
  alone now refused, `client/` gone, no choice of MySQL's certificate kind): brought to the new rule. Rerun after the
  fixes: every one of them green, the bench's secrets the same by value before and after.
- **The closing runs had missed the live browser tests**: `web-live-100.zsh` is not in the kit's closing script; run
  by hand this time, to be added to it.
- **The ways back of the update, measured after try 7 (20/12).** On copies of try 7 after its update, the sites asked
  every two seconds, both ways back left every site without MySQL: FreeBSD Web Panel runs every site's PHP as www,
  which could not read the site's `mysql_tls/` (root:&lt;the site's group&gt; 0750), and plain `rollback` put back the
  copy's `ssl/`, while MySQL's users (bound to the certificates of now) and its configuration (naming their revocation
  list) stayed, so at its next start MySQL lost TLS. After `rollback --full` MySQL also ran without the revocation
  list (its configuration of before names none). Now the update program keeps MySQL's certificates of now on every
  way back, gives each site's `mysql_tls/` the group www on a way back to FreeBSD Web Panel (the next start of DaemoxCP
  Web gives it back to the site), and the full way back names the revocation list in MySQL's configuration of before.
  18 planted faults, each caught (one first escaped: the test's file had nothing after `ssl-key`; it now has, as the
  real one). On fresh copies: `rollback` with 0 rounds wrong, and after a MySQL restart only its own seconds, TLS on;
  `rollback --full` with 0 rounds wrong of 41 after the reboot; with the final program, on the copy that had gone
  back with `rollback` first, `rollback --full` named the list in the boot environment's file, and after the reboot
  MySQL ran with TLS and `ssl_crl`, 0 rounds wrong of 41.
- **A real server's update, and what its way back left (20/12).** The update of a real server running FreeBSD Web Panel
  stopped twice, and nothing was lost. The first try stopped before it changed anything, on a leftover script of pkg in
  rc.d (#258). The second went back by itself at the first start: the work part refused the old panel's Kafka preset,
  whose table list was over the 1000 characters the move allowed. The page keeps lists of 64 KiB, and the move now does
  too. The way back worked: every site answered again with its own certificate. Rehearsal try 10 took a fresh copy into
  the same state (build 842's update, gone back as on that server), then ran the program with the preset fixed. It went
  back after 900 s, and from the first start on every site was without MySQL for 15 minutes. Two defects caused it:
  - The way back puts the panel's secrets of before back, while Kafka keeps the passwords the first start gave it.
    The next start made new ones and wrote them only into the auth files, so the panel no longer reached Kafka or
    Kafka Connect. The start's Kafka work waited ten minutes for Connect, and the start's limit ran out. Now, at
    every start, Kafka running with passwords that are not the panel's gets the panel's again (KafkaAuth.samePasswords,
    then the switch's own steps, with their way back).
  - The way back gives the sites' copies to www; at the next first start every site ran as its own user and could not
    read its copy until the copies were written again, at the end of SiteUserGrants' thread. Now the isolation and
    "Fix permissions" give the copies to the site's group the moment its PHP becomes its own
    (SiteMysqlTls.readableBy).

  The third try (build 846) went through: "DONE: 1.0.0 runs. Second start with nothing to do, state
  same as the snapshot." The sites read their own certificates (root:<site user>, 0750 and 0640, each verified against
  MySQL's CA), client/ is gone, and PHP's log holds no MySQL error since. A watch asked every name of every site every
  two seconds: one round differed, one name answering 502 once while PHP-FPM reloaded (the old panel's own pools,
  before the first start).

  That 502, and the one of rehearsal try 14 at an isolation's reload, came from PHP-FPM's default: a reload ends its
  children at once (`process_control_timeout = 0`). Since 20/12 the panel writes `process_control_timeout = 10s` in
  php-fpm.conf's [global] section, on the server and in each PHP jail, at every start where it is missing
  (`PhpFpmGraceful`): measured on a test copy, a request working for 3 s and reloaded after 1 s got 502 before, and 200
  after 3 s now; a request asked during the reload waited for it and got 200. The owner's own value stays.

- **A first update from FreeBSD Web Panel: each site's own certificate at its isolation, done (20/12).** That
  server's way back had left its accounts on their own certificates, so its third try did not show what a first update
  still did: every site prepared as `tools/upgrade/README.md` says lost MySQL from its isolation to the end of
  SiteUserGrants' thread. In rehearsal try 9 every site, for 17 s (7 rounds); longer where the start's Kafka work
  waits, since that thread waits for it. The isolation made its PHP its own user, which could read neither the shared
  certificate (www's) nor its own (not made yet). Now, while a site of before is isolated (its folder root's, before
  nginx's reload), the own certificate of each account the update's file gives it is made and its copy placed
  (`SitesBeforeUpdate.copiesAtIsolation`): its own PHP reads it from the reload on, and the PHP of before keeps the
  shared one until then. Only accounts of the panel with no site yet, or with this one, as `giveSites` gives them at
  the end of the start. What each account requires is changed there, as before: a certificate of the same CA opens an
  account that requires any of the CA's (REQUIRE X509). What cannot be done is said as LEFT (never a warning, which
  would stop the update) and done at the end of the start. 6 planted faults, each caught.

**Stage 6 done (20/12).**

- **The sites of FreeBSD Web Panel, before the update (3.6), done in the panel; the update program's part follows.**
  FreeBSD Web Panel recorded no site for its accounts (its `mysql_users` holds a user, a password, a database and a
  description), so after the update its sites' accounts had none: at the first start each got a certificate of its own,
  MySQL was bound to it, no copy went to any site, and the sites that read the shared certificate (most of them on a
  real server) stopped reaching MySQL. The update, which compares every site's answer before and after, would then go
  back by itself with MySQL's accounts already changed. Now the update program runs the new jar with
  `--sites-before-update` before anything changes (`SitesBeforeUpdate`, read only, as root): the sites whose files name
  the shared certificate, each ready only when every such file names `mysql_tls/` as well and the site names
  `mysql_tls/<user>.pem` for accounts of the panel's only, none named by another site. The account in that path is the
  owner's own word for which site uses it: nothing is guessed. Not ready, the update stops and says by name what each
  site lacks, never a line of a file. Ready, the pairs go to the panel's data folder, and the first start gives each
  account of before with no site its site before the accounts are written (`MysqlAccounts.atBoot`, in the work part's
  list), so each site's copy is placed with its certificate. Regular files only, never through a link nor into another
  file system, at most 1 MiB each, text only, the site's folders the panel writes left out, limits on files, bytes and
  time (past them: not ready). The plan's check per site in the panel (which files still name it, green once gone) is
  this one, run once by the update program: since 30/11/2026 no site of a DaemoxCP Web panel could read that folder
  (closed to the panel), so only the move from FreeBSD Web Panel needs it, and root reading every site's files at each
  visit of a page would be root's work for nothing. 19 planted faults, each caught.

- **Copies of the certificate, and the folders outside the sites (3.6), done.** Found on a rehearsal copy of a real
  server: its sites name no path at all, each holds a copy of the shared certificate in a folder of its own (`dbcert/`),
  which the first start revokes with every client certificate of before. So a file that holds a client certificate
  MySQL's CA signed (not the CA itself: its copy stays good) counts as using it, and such a site is ready only on the
  same terms: the code that reads a copy names no path the check could find, so the site must name
  `mysql_tls/<user>.pem` somewhere. Then every other folder of the panel's folder, but the panel's own entries: one
  whose files name the shared certificate stops the update (nothing but its owner can make it ready: a certificate of
  its own from the SSL page after the update, or the line removed); one that only holds a copy is said (a folder of
  copies is a backup as often as not). Found on a real server, read only, 20/12/2026: sites that name the path (no
  copies), and outside the sites a program's configuration and a folder no site of the panel or of nginx serves, which
  name it too. The rest of the machine is not read. 9 planted faults, each caught; one of them stayed green first, the
  update let through by a folder outside the sites when every site was ready: the test lacked that case, now added.

- **No site without MySQL through the move (3.5, 3.7), done.** The rehearsal of a real server's move (try 6, its sites
  prepared as `tools/upgrade/README.md` says) went through, but every site lost MySQL for three minutes at the first
  start: the start revoked the client certificates of before and closed client/ at once, and each account got its own
  certificate only minutes later, at the end of SiteUserGrants' thread, which waits for the work part and for Kafka's
  start work. Now client/ stays root's and read as before (nobody else writes in it), and it, the certificates marked
  exposed and the SSL page's of before are revoked and removed once every account has its own and each site its copy, in
  a finally at the end of that thread: at the same start whatever happened there, so none stays valid. Debezium's stores
  of before still go at once: DebeziumTls makes the new certificate later in the same start, the old one's revocation
  being its sign. The isolation of each site, at the same start, also took from its PHP the entries of www's at the
  site's root (FreeBSD Web Panel ran every site's PHP as www): a copy kept there was unreadable from then on. Those
  entries, www's or already the site's, now go to the site's user as public_html does; the panel's folders, links, files
  with another name and others' entries are left. The sites of the server rehearsed have none. 14 planted
  faults, each caught; one was first planted on a read the code repeats right after, so it changed nothing: planted on
  the second, caught.

- **Rehearsal try 7, done (20/12).** A fresh copy of the rehearsal machine (FreeBSD Web Panel, several sites, most of
  them with a copy of the shared certificate in a folder of their own, and outside the sites a program's configuration
  that names the shared certificate). Before any preparation the check and the update both stopped with exit 1, naming
  those sites and the folder outside, and nothing changed. Prepared as `tools/upgrade/README.md` says (each site names
  `mysql_tls/<user>.pem`, the program's line taken out): the check exit 0, the update DONE with exit 0, a second start
  with nothing to do. A probe asked each site for a query through its own PHP every few seconds during the whole update:
  every site kept MySQL but for the 10 seconds of MySQL's one restart at the first start (MysqlListen: MySQL listens on
  this machine only, mysqlx off), which the README says. After it: each site's `mysql_tls/` root:&lt;the site's
  group&gt; 0750, client/ gone, every account bound to its own certificate, the panel running as daemoxcp_web.
- **Accounts no site names (24/12), after 1.0.4.** The check looked only at sites that used the shared certificate. A
  rehearsal from a copy whose accounts required nothing (`REQUIRE NONE`, sites on MySQL's socket without encryption) was
  told "ready", and after the update six of its seven sites had lost their database for good: every account of the panel's
  asks for encryption from the first start. The same since 1.0.0. Now each account must be named by one site, whatever that
  site used before, or by the owner with `--account-after USER` (at most 256): any other stops the check and the update
  before anything changes.
- **A program outside the sites, let through by its owner (20/12), done.** A server can hold a program in the panel's
  folder, outside the sites, that names the shared certificate, and its owner may choose to give it a certificate of its
  own after the update, by hand. The update takes `--own-cert-after NAME` (`check` and `upgrade`, only from FreeBSD Web
  Panel, at most 32 names, each a plain word): that folder no longer stops it, the check and the end of the update say
  what follows and where to read; a name that is not such a folder (a typo, a site, a folder of copies only) stops it.
  19 planted faults, 10 in `SitesBeforeUpdate` and 9 in the update program, each caught. Rehearsal try 8, on a fresh
  copy of the rehearsal machine, its sites prepared and a stand-in for such a program connecting every 2 seconds with a
  site's account: without the name, and with a wrong one, the check and the update stopped and nothing changed; with it,
  the update DONE with exit 0. The sites lost MySQL only for MySQL's one restart (10 seconds); the program lost it at
  the first start, as said. Then from Chrome, the SSL page made a certificate for that account, its three files went
  where only the program's user reads them, three lines of its settings changed: connected again at once, the site with
  the same account still reading its database, the shared certificate of before still refused. The README now names the
  *Configure* button the SSL page's client certificates fold under.

**Stage 5 done (19/12).**

- **Each account's certificate on the databases page, and how it connects (3.6), done.** A Certificate column says
  each account's state in words and with an icon (its own until a date, ending, ended, copy missing, TLS alone, any of
  the CA's, no TLS, set outside the panel, not read), and a "How it connects" dialog gives a site's account the host,
  MySQL's port, the two files in the site's folder and the lines for mysqli, PDO 8.4 and PDO 8.2/8.3, each copied with
  its button; an account with no site gets the way to the SSL page. The list is the work part's, which reads no
  certificate and runs no openssl: root answers it through the operation `mysql_account_certs` with the states, the
  end dates and the port only (`MysqlAccountState`). The SSL page warns 60 days before a certificate for outside ends,
  row by row and in one notice, since the panel cannot renew it (its key was given once). 15 planted faults in the
  classes and 12 in the pages' scripts, each caught. On the bench panel, from Chrome: the first try of the list
  answered 500 (the work part may not run openssl: the reason for the operation); then a database made for site1, each
  of the three blocks copied from the dialog and run in site1's jail, MySQL saying the account over TLS 1.3, a wrong
  password refused; for one with no site, X509, NONE and SSL set by hand as root and the copy moved aside, each said
  as MySQL and the disk had it. The live contrast check found two colours of Bootstrap under 4.5:1 on the light grey
  of a row's state (the link button and `.text-success`, 4.1:1): both darkened for the whole panel in `readable.css`.
- **The accounts made by hand bound to a certificate of their own (3.1), done, on the SSL page.** The plan put the
  button on the databases page; it went to the SSL page, whose "Accounts made outside the panel" section lists them:
  the databases page lists the panel's own accounts (a database, a site), one made by hand has neither, and binding it
  hands out a key, which is what the SSL page's certificates for outside do. The databases page says how many are not
  bound, with the way there. Each is listed with its hosts and what each requires, in words and with an icon; binding
  one (asked, the passkey again) keeps what each host required, makes a certificate for outside of its subject and
  gives it once in a ZIP, then makes every host require that subject and the panel's CA, whatever the switch
  (`MysqlBoundAccounts`, under `MysqlAccounts`' lock, so the start's run never reads the list half way); a failure half
  way puts the hosts back, revokes the certificate and drops the row. While bound, the SSL page's form makes more
  certificates for it. Given back, its certificates are revoked first (a revocation refused stops it before anything
  changes), then each host gets back what it had (an open one what the switch says), and the row goes; one dropped from
  MySQL loses its row and its certificates at the next start. Not bound, said why in place of the button: a name or
  host the panel cannot write, a connector logging in with it, a CA not the panel's, or a requirement of someone's
  choice (a subject, an issuer, a cipher), which the way back could not write again. Found on the way and closed: the
  start's run wrote such a requirement of an open account made by hand over with the switch's clause (`REQUIRE NONE`
  with the switch off); it is now left as it is. 25 planted faults in the classes and 14 in the pages' scripts, each
  caught. On the bench panel, from Chrome: an account made by hand as root (NONE here, X509 from outside) bound from
  the page, the ZIP's certificate letting it in with its password, the password alone and another subject of the same
  CA refused; the panel holding the certificate and no key; a second certificate from the form; the panel restarted,
  still bound; given back: NONE here again, both certificates refused by MySQL at TLS.

**Stage 4 done (19/12).**

- **MySQL's own certificate always the panel's (3.3b), done.** The SSL page makes only the panel's own set and gives
  the CA to download for the clients from outside; the Let's Encrypt and import choices are gone, with their 60 texts.
  `MysqlServerCertMove`, at every start after MySQL's TLS configuration and before the panel's client certificate and
  the CRL, puts an install of before back: on Let's Encrypt a new server certificate of the same CA (what it signed
  stays valid), on an imported certificate a new CA and server certificate; MySQL takes them by `RELOAD TLS`,
  restarted only if it refuses them. 18 planted faults, each caught (15 in the classes, 3 in the page). On the bench
  panel: Let's Encrypt's leaf of a test CA moved without a restart, the CA and its key unchanged, `RELOAD TLS` taken
  again with the CRL (it was refused with 3888 before); an imported CA replaced by a new one of the panel's, the
  panel's client certificate and the CRL made again by themselves; the next start did nothing.
- **MySQL's certificate with its names, and the CRL on a server where nobody saved the SSL page (27/12/2026).** Found by the
  release round of 1.0.6 on a server installed from zero. The installation's certificate had no subjectAltName, so PHP
  refused it with the lines of *How it connects* (they connect to 127.0.0.1 and check the certificate); and the
  installation wrote MySQL's TLS settings in my.cnf, while the CRL and this section's step look for the panel's own file
  (`conf.d/panel-ssl.cnf`), which only the SSL page's *Save* made: a revoked certificate still opened a connection. Now
  the installation's certificate has its names, its settings go to the panel's file right after it, and at every start
  `MysqlTlsConf` moves the lines of a server installed before and `MysqlServerCertMove` makes a certificate with the
  names where the one in use lacks them (or lacks a public address set after): same CA, `RELOAD TLS`, no restart.
- **The connectors' own users bound to Debezium's certificate (3.1), done.** A connector on this machine's MySQL
  always gives Debezium's keystore (verify_ca), and its user requires `SUBJECT '/CN=debezium/O=Panel/C=IT' AND ISSUER`
  the panel's CA from its creation: the keystore is made first and names the CA. At start, with the Kafka turn, a
  connector of before moved off a site's user gets the keystore with its new user, and one already on a user of its
  own is bound (`ConnectorOwnUsers.bind`): the user made to require the certificate, the keystore in the configuration
  or a restart, the task proved by running again, or both put back. On the bench panel with Kafka: a connector made
  by the jar of before bound at the new jar's first start, its task running; its user's password alone refused
  (1045), with Debezium's certificate in; the binlog client logged in under the rule and a row inserted after; the
  next start did nothing; a connector made by the new jar bound when made.
- **The shared certificates revoked and removed (3.5), done.** `MysqlSharedCerts` at every start, as 3.5 says; the
  panel's own client certificate, its rights' check and button, and the SSL page's list of marked certificates are
  gone, with 49 texts. 13 planted faults, each caught (one only after the file reading got checks of its own, without
  `MysqlSslDir` removing links first). On the bench panel, the jar of before (stage 4b) running: a user's certificate
  and key copied into `client/` readable by everyone and a second one marked exposed, all of them let in by MySQL; at
  the new jar's first start the line DONE named the copied one, the panel's own and the marked one revoked, `client/`
  was gone with the mark, the three serials were in the CRL and MySQL refused the three at once, while a fourth
  certificate of the CA, kept aside, still got in; the next start did nothing. Measured on the way: `openssl s_client`
  shows no alert for a revoked certificate (it looks taken), so the check uses the mysql client (1045: TLS took it;
  2013: refused).
- **Debezium's key of before (3.5), done.** Found on a server running FreeBSD Web Panel (read only, 19/12/2026): it made
  Debezium's keystore and truststore `rw-r--r--` in MySQL's certificate folder, which every user could cross
  (`rwxr-x--x`), with a password written in its source, so every user of the machine could take Debezium's key. This
  panel moved the connectors to stores of its own (since 26/11/2026) but kept the same certificate, which was still
  valid, of the right subject and not revoked. Now `MysqlSharedCerts`, at the first start that finds those stores,
  revokes the certificate beside Debezium's key (both panels make the stores from it) and removes the stores, a link
  among them as a link; DebeziumTls then makes a new certificate and new stores and moves the connectors of before, in
  the same start when Kafka Connect runs. One that cannot be revoked stays marked and is done at the next start; when
  not even its mark can be written, the stores stay. Without the panel's own CA nothing is done, said. 7 planted faults,
  each caught; an eighth, a link among the stores followed, stayed green: `MysqlSslDir` removes every link in the folder
  before, so it was dropped. On the same server the copies in `/home/panel/mysql-certificate` and `/home/panel/backups-mysql-certs`
  (keys `rw-r--r--`) are of another CA than the one in use, so MySQL refuses them already; they are the owner's
  folders, which the old panel never wrote, and stay untouched.
- **The SSL page's client certificates (3.7), done.** The page makes a certificate for outside only for one of the
  panel's accounts, its key given once in the ZIP; the certificates of before are revoked at the first start and their
  keys taken out of the database (`MysqlOldClientCerts`); an account's certificates for outside are revoked when it
  goes. 28 planted faults in the classes, each caught (secure_delete turned off only once the test looked for any part
  of a key, the first line of its PEM included: the row written again over the old one covers the key's private part,
  not the start of its PEM), and 4 in the page; a 29th stayed green because the check it removed repeated one of
  `MysqlCrl.revoke`, so that check went. On the bench panel, the jar of before (stage 4c) with five rows and two more
  made as the old page made them: at the new jar's first start the line DONE named the three still valid revoked and
  four of an older CA refused already, no line of a key was left in the database or its log, the users' folders were
  gone and MySQL refused all seven at TLS; the next start did nothing. Then from the SSL page in Chrome, for an account
  made on the databases page, after the passkey asked again: MySQL let the account in with the ZIP's certificate, the
  panel kept no key; revoked from the list, refused at TLS while the panel's copy still got in; a second one revoked
  when the database was deleted.

## 1. Why

- **`REQUIRE X509` checks only who signed the certificate.** MySQL takes any certificate of its CA, for any account:
  the subject is never compared. So today one certificate of the panel's CA, with an account's password, opens that
  account: the panel's own, Debezium's, or any other site's.
- **The sites of FreeBSD Web Panel share one certificate.** On a real server most of the sites read the
  panel's client certificate and key in `configurations_files/mysql/ssl/client/`, readable by every user of the
  machine. A site taken over has a certificate valid for every site's account.
- **After the update that folder is gone**: its certificates are revoked and it is removed at the first start (3.5).
  The sites can no longer read it, and stop reaching MySQL. Giving them a copy back, or a shared certificate of the
  sites, would keep the hole open: a site would still hold a certificate valid for the others.

## 2. Measured on the VM (19/12)

| What | Result |
| --- | --- |
| `REQUIRE SUBJECT '/CN=u/...'`, its own certificate, mysqli `ssl_set` and PDO `MYSQL_ATTR_SSL_*` | in, TLS_AES_256_GCM_SHA384 |
| The same account, another certificate of the same CA | refused, 1045 |
| `REQUIRE SUBJECT ... AND ISSUER '/CN=MySQL_CA/O=Panel/C=IT'` | stored as written (ssl_type SPECIFIED), in with its own certificate |
| The certificate's files outside PHP's `open_basedir` | refused: "open_basedir restriction in effect", 2002 |
| A folder of the site's home, root:&lt;site user&gt; 0750, files 0640, nullfs `ro,nosuid` at the same path in the jail | the site's PHP (its user, the pool's `open_basedir`) gets in |
| The jail's root writes in that folder | "Read-only file system" |
| The site's user on the host writes in it | "Permission denied" |
| One file with the key and the certificate, given as both | in, mysqli and PDO: a renewal is one rename |
| mysqlnd, the server's certificate against a wrong CA, default options | refused: PHP checks the server by default |
| `REQUIRE SSL` or `REQUIRE X509` over the Unix socket | refused, 1045: TLS needs TCP, the socket never carries it |
| `RENAME USER` (a host move) | keeps ssl_type, subject and issuer |
| A TCP login to 127.0.0.1 | matches `'localhost'` (skip_name_resolve off, SiteMysqlHost) |
| 200 connections from the site's PHP in its jail, client key ECDSA P-256 / RSA 2048 / RSA 4096 | 5.85 / 6.60 / 10.21 ms each; P-256 works with mysqli and PDO |
| MySQL's own certificate of another CA (a root, an intermediate, a leaf naming only `db.rehearsal.test`, as Let's Encrypt's), `ALTER INSTANCE RELOAD TLS` | refused, "Invalid certificates" (3888): MySQL checks its own certificate against `ssl_ca`, and with `ssl_crl` wants a list for its issuer too (MY-015011, MY-015010); the old one stays |
| The same at a restart, as the panel writes Let's Encrypt today (`ssl-ca` the client CA, the leaf, the client CA's list) | served, with the two warnings; only a client holding the intermediate gets in; with the intermediate and the root in `ssl-ca`, MySQL sends the chain |
| mysqli and PDO (`VERIFY_SERVER_CERT`) to 127.0.0.1, MySQL's certificate naming only a name | refused, 2002: mysqlnd checks the name given; by the name, mapped to 127.0.0.1 in the jail's `/etc/hosts`, in |
| `mysql --ssl-mode=VERIFY_CA` with the panel's CA (the SQL import), the same certificate | refused: so is Debezium's `verify_ca` |

## 3. The design

### 3.1 One rule for every account

An account requires its own certificate, by subject and issuer:

- **an account a site uses**: always, from this machine or from outside;
- **an account of this machine with no site** (a script of the administrator): always;
- **an account open from outside with no site**: when the owner's switch "require client certificate" is on (his
  choice, 19/12: "with or without certificate-only... queste cose andrebbero lasciate all'utente"); with it off, TLS
  without a certificate (`REQUIRE SSL`);
- **a connector's own account** (`cdc_...@'127.0.0.1'`): Debezium's certificate, by its subject. One process holds
  every connector, so one certificate for all of them is one trust boundary;
- **an account the panel did not make** (by hand): an open one `X509` or `NONE` by the switch, one of this machine
  left as it is, and a requirement of someone's choice (a subject, an issuer, a cipher) never written over; the SSL
  page lists it as "not bound to a certificate of its own", with the button that makes one and binds it (stage 5).
  Bound, every host requires its own subject and the panel's CA, whatever the switch (`MysqlBoundAccounts`).

One class computes the clause (`MysqlAccountRequire`), and every writer goes through it: the creation, the host move,
the switch, the server certificate's change (all of which call `applyMysqlRequireSettings` today and would overwrite
a `REQUIRE SUBJECT`), the connectors' users, the repair at the start.

The subject is `/CN=<user>/OU=account/O=Panel/C=IT`: the `OU` keeps it apart from the panel's own
(`/CN=daemoxcp-panel/O=Panel/C=IT`) and Debezium's (`/CN=debezium/O=Panel/C=IT`) by construction, even for an account
named `debezium` (the MySQL user rule allows it). The certificates the SSL page made before
(`/CN=<user>/O=Panel/C=IT`) are not kept: their keys sat in clear in the panel's database, so they are revoked at the
first start (3.7), and a client outside gets a new one from the page for its account.

### 3.2 Which site uses an account

The panel has no such link today: `mysql_users` has no site column, the creation form has no site field, and a site's
creation never touches MySQL. So:

- `mysql_users` gets a `site` column (the site's folder name, `/home/panel/<site>`, which is the panel's own record of a
  site: SITE-JAIL-BOUNDARY.md stage 1), added by a migration, checked by the work part's row validator;
- the creation form asks "used by" (one of the sites, or "no site: from outside or by hand");
- the databases page shows each account's site and lets it change; an account moved to another site gets a new
  certificate, and the old one is revoked (the old site had its key);
- a site deleted: its accounts' certificates are revoked and removed, the accounts stay without a site;
- the accounts of before have no site: the page says so in one sentence and offers a choice for each, suggesting the
  site whose name the account or its database carries (a suggestion only: the owner confirms).

### 3.3 Where the certificates live

- **The panel's copy:** `configurations_files/mysql/ssl/accounts/<user>/`, root:daemoxcp_work 0750, the key and the
  certificate in one file 0640. The work part reads it for the SQL import; it already holds MySQL's root password
  (PanelSecrets.FOR_WORK), so reading the accounts' keys gives it nothing it does not have. Signed by root alone (the
  CA's key never leaves root).
- **The site's copy:** `/home/panel/<site>/mysql_tls/`, root:&lt;the site's group&gt; 0750: `<user>.pem` for each
  account given to the site (key and certificate in one file, 0640; one file per account, since a site may use
  several) and `ca.pem` (what checks MySQL's server certificate, 0640). Inside the site's `open_basedir`, outside
  `public_html` (nginx never serves it), mounted read-only and nosuid into the site's jail at the same path (a fourth
  folder beside `public_html`, `tmp`, `site_logs`). Only the site's user reads it; nobody but root writes it, and root
  writes it only when the site's own folder is root's alone, never through a link (`SiteMysqlTls`, `JailFiles`).
- **What it holds is what the panel's list says** (`SiteMysqlTls.sync` after every rule applied, an account forgotten
  included): an account moved leaves the first site and lands in the second; a file of no account, or a link, is
  removed; a deleted site's folder (kept) is emptied; a new account's copy is placed at once. The sites already in a
  jail get the mount at the next start (`SitePhp.mysqlTlsAtBoot`), their PHP running on; the second start does nothing.
- **The site's backups leave `mysql_tls/` out:** the panel makes it again, and a key never travels in an archive.
- **Renewal:** one rename of `<user>.pem` (measured: one file serves as key and certificate), so a connection never
  sees a key and a certificate that do not match.

### 3.3b MySQL's own certificate: always the panel's

The SSL page offers three today: the panel's own (signed by its CA), Let's Encrypt, or an imported one. With every
account on a certificate of its own, only the first can be kept safely (measured in section 2):

- **Let's Encrypt:** MySQL checks its own certificate against `ssl_ca` and the CRL, so `RELOAD TLS` refuses it and a
  revocation (MysqlCrl reloads) never takes effect until a restart; the panel's clients (the SQL import, Debezium's
  `verify_ca`) are refused; the sites, which check the server's name, would need its name mapped to 127.0.0.1 in every
  jail; and to load it cleanly `ssl_ca` would have to hold Let's Encrypt's chain, which MySQL then trusts for clients too.
- **Imported:** written as `ca-cert.pem`, it replaces the CA that signs every account's certificate while its key stays
  the panel's: no account certificate can be made, no CRL signed (none is used with an imported CA today).

So MySQL's certificate is always the panel's own, signed by its CA, naming 127.0.0.1, ::1, localhost and the public
address. A client from outside checks it with the panel's CA, which the page gives to download (a certificate, public).
The sites connect to 127.0.0.1 with `ca.pem` the panel's CA (stage 3). An install of before on Let's Encrypt or on an
imported certificate gets the panel's own at the first start of the update (`MysqlServerCertMove`: taken by `RELOAD
TLS`, MySQL restarted only if it refuses them), said in the log.

### 3.4 Lifetimes

- **The panel's copy** (3.3, placed in the site's folder when the account has one): one year, renewed by the panel
  when less than 60 days remain, whether the account has a site or not (it never leaves the machine); the old one is
  revoked once the new one is in place.
- **A certificate for outside** (made on the SSL page, its key downloaded once in a ZIP, 3.7): two years; the page
  warns from 60 days before (stage 5); a new one leaves the old valid until its end or its revocation, so the client
  can be switched without a stop.
- **The CA changed:** every account's certificate is made again (as Debezium's, #149).
- **A revocation** goes through the CRL MySQL already reads (MysqlCrl), and applies at the next connection.

### 3.5 The SQL import

It connects as the account it imports into, with that account's own certificate (until stage 1 the panel's). The
panel's own client certificate is then used by nothing: at every start (`MysqlSharedCerts`, after MySQL's own
certificate is put back and before the CRL is applied) each certificate of the panel's CA found in `client/` is revoked
(the old panel's shared one and the panel's own included, a key beside it or in the same file, a folder inside), with
each one marked as readable by others on 30/11/2026; the folder is then removed, never through a link. The CA's copy and
a certificate of another CA are not revoked (MySQL refuses the latter already). One that cannot be revoked now stays
marked and is done at the next start; if not even its mark can be written, `client/` stays, root's alone. Without the
panel's own CA nothing can be revoked: `client/` stays root's alone and the log says so. The SSL page no longer shows a
certificate of the panel's own, its rights, or the marked ones.

### 3.7 The SSL page's client certificates

Until 19/12/2026 the page made a certificate for any name typed (RSA 4096, twenty years, `/CN=<user>/O=Panel/C=IT`),
kept its key in `ssl/clients/<user>/` and in clear in the panel's database (`mysql_client_certs.key_pem`), and gave it
again to anyone with the permission («Download latest certificate»). A copy of the database, a backup included, held
every key. Since stage 1 none of them opens an account the panel made, but every account that requires only `X509`
takes them. So:

- **The page makes a certificate only for one of the panel's accounts**, chosen from a list
  (`MysqlAccountCert.outside`): the account's subject, so MySQL takes it as that account's own, ECDSA P-256, two years,
  a 128-bit serial, `CA:FALSE` and `clientAuth`. Its key is made in OpenSSL's folder (root's alone) and read back, and
  its files are removed before the answer leaves: the ZIP (certificate, key, CA) is downloaded at once, the only copy of
  the key. The database keeps the certificate (public) to list and revoke it, never the key nor a path. «Download latest
  certificate» is gone; a lost ZIP means a new certificate and the old one revoked. Each one is revoked alone, and the
  account's other certificates (the site's, another client's) keep working. **When the account goes** (its database
  deleted, or no longer in the panel's list), its certificates for outside are revoked with the panel's copy
  (`MysqlAccountCert.revokeOutside`): they carry its subject, so an account made again with its name would take them.
  They stay while the panel has the account, even when it no longer wants a certificate of its own (open, the switch
  off): they are still its own. Only the saved ones can be found; one made but not saved is said so when made.
- **An account made by hand** gets one when the SSL page binds it to a certificate of its own, and more from the form
  while it stays bound (3.1, stage 5). Given back, all of them are revoked first.
- **The certificates of before are revoked at the first start** (`MysqlOldClientCerts`, at every start right before
  `MysqlSharedCerts`): each one still valid of the CA in use, from the database or from `clients/`, revoked once (an
  ended one, one of another CA, Debezium's and one the page makes now are left); the keys emptied from the database
  with SQLite's `secure_delete`, the file rebuilt (`VACUUM`) and its write-ahead log written back, so neither file holds
  a key; the users' folders in `clients/` removed, never through a link, Debezium's kept. One that cannot be revoked now
  stays marked, and `MysqlSharedCerts` revokes it in the same start or the next; one that cannot even be marked keeps
  everything for the next start. Without the panel's own CA nothing is done, and said. A snapshot or a backup taken
  before still holds the keys: that is why they are revoked, not only removed.

### 3.6 What the user sees

- On the databases page, for each account: its site, the state of its certificate in words and with an icon, and
  "How the site connects": host `127.0.0.1`, port, user, database, the two paths, and the lines for PDO and mysqli,
  ready to copy. Above the list, how many accounts made outside the panel do not open only with a certificate of their
  own, with the way to the SSL page, which lists them and binds them.
- For each site, whether its files still name the old shared certificate
  (`configurations_files/mysql/ssl/client`): which files, never their content. Done once, by the update program from
  FreeBSD Web Panel before it starts (`SitesBeforeUpdate`, stage 6), not on a page: no site of DaemoxCP Web could read
  that folder since 30/11/2026.
- The update program from FreeBSD Web Panel lists, before it starts, the sites that name the old certificate, and
  stops unless each names its own as well: they would not reach MySQL until they use their own.

## 4. Stages

1. **The rule and the store** — `MysqlAccountRequire` (the clause, pure and tested), `MysqlAccountCert` (make, check,
   renew, revoke, remove under `ssl/accounts/`, ECDSA P-256: measured in section 2), `MysqlAccounts` (the one writer:
   the creation and the host move ask it for their clause, the switch, the server certificate and every start apply it
   to all accounts), the SQL import with the account's own certificate, a deleted account's certificate revoked. A
   site's account a connector of before still logs in with is left as it is, said in the log.
2. **The site link** — the `site` column and its migration, the creation form, the page's choice, the deletion.
3. **The site's copy** — `mysql_tls/`, the read-only mount into the jail (SitePhp, the guard's folder list), the
   repair at every start (quiet the second time, after the work part's first start, as SiteUserGrants).
4. **The connectors and the old certificates** — MySQL's own certificate always the panel's (3.3b): the Let's Encrypt
   and import choices removed, the installs on them moved at the first start; the connectors' own users bound to Debezium's certificate, which
   they then always present on this machine's MySQL; the panel's own client certificate revoked and removed; the SSL
   page's certificates only for the panel's accounts, the key given once, those of before revoked and their keys out
   of the database (3.7).
5. **What the user sees** — section 3.6, both languages, the contrast and keyboard checks; the button that binds an
   account made by hand (3.1; on the SSL page, see stage 5 above); the SSL page's warning 60 days before a certificate
   for outside ends.
6. **The update from FreeBSD Web Panel** — the sites' check before the update and the accounts of before given their
   sites at the first start (`SitesBeforeUpdate`, in the jar), the update program's preflight that runs it, the
   READMEs, rehearsal try 6 on a copy whose sites read the old shared certificate.
7. **The closing run** — the whole suite on the VM, the browser rounds, planted faults for every check.

## 5. Open, to measure in its stage

- Measured 19/12, decided in 3.3b: with a Let's Encrypt server certificate a site connecting to 127.0.0.1 is refused
  (mysqlnd checks the name), and the revocations stop working; MySQL's certificate stays the panel's own.

## 6. Risks that remain

- **Root in a PHP jail** reads every site's `mysql_tls/` of that version, as it reads their `public_html`
  (PHP-JAILS.md): a site's certificate is as safe as its jail.
- **Back to FreeBSD Web Panel**, www reads every site's `mysql_tls/`, as it reads every site's files and their
  database passwords under that panel: an account still needs its own key and its password together, but any site's
  PHP can read both of every site there. The next update gives each folder back to its site, the moment each site's
  PHP runs as its own user. Kafka keeps the passwords of the update's first start, which only Kafka's own files hold
  then: FreeBSD Web Panel cannot reach Kafka until the next update (or `rollback --full`).
- **A site's account password** stays in the site's own files: the certificate makes a stolen password useless
  without the key, and a stolen key useless without the password; both together open only that site's account.
- **An account made by hand and not bound** opens as its maker set it (or by the switch, from outside): the panel
  says how many there are on the databases page and offers the bind, but never binds one by itself, since its client
  would stop until it has the new certificate.
