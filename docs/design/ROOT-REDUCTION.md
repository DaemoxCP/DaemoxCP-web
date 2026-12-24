# DaemoxCP Web: root only where it is needed (plan)

29 November 2026. **Status: approved on 29/11 with decisions 1 A, 2 (a), 3 (a), 4 (a) (section 8). Stage 0 was
already done by groups B and C; stages 1 (#128), 2 (#129), 5 (#130), 4a (#131), 4b (#132), 3 (#134), 7 (#135, #136)
and 8 (#137) done: the plan is complete but for stage 6 (the sites), which comes with the vhost overhaul, and for
certbot with a user of its own, for the owner to decide (stage 3).** Stage 6 done on 06/12/2026, in four stages
(`SITES-OUT-OF-ROOT.md`, #197 to #199 and stage 6d): the sites' pages and the file manager are served by the work part,
Cloudflare and the name servers asked by it; what reads or changes a site runs in root, once per request.

**Where it ended (30/11/2026).** Of the panel's 97 routes the work part serves 20 whole and parts of 3: the Kafka
page's 24 actions that need no root, the MySQL page's 11 reads, the connectors' creations of the Kafka stream; 43 are
root's alone, by nature (packages, FreeBSD, pf, the restart, the services, the sites until stage 6, the TLS of MySQL,
the reading pages), the rest the web part's. The work part may start five programs (mysql, mysqldump, pv, Kafka's
topics tool and console consumer) and asks root for 14 operations, each tied to a request of a signed-in
administrator and to that request's route. What root read from the Internet (GitHub, Cloudflare) the work part
downloads; root checks the answers.

This plan continues `PRIVILEGE-SEPARATION.md` (stages 0-6, done on 27/11) and the security groups A, B and C of
28-29/11 (PRs #117-#126). Those took root away from the network: the port, TLS and the pages run as `daemoxcp_web`,
and root accepts only a closed list of routes over a socket. They did not take root away from the work itself: every
action the panel does after sign-in still runs inside a root process. That is what this plan is about.

Measured on the test VM (FreeBSD 15.1-p7, panel `main` 49d7020, build 413). No production server was touched.

## In short

- **Today the root part does three jobs:** it decides who is signed in, it runs every handler of the 66 routes and
  about 150 actions behind them, and it does the few things that truly need root. Only the third one needs root.
- **The proposal (A):** a third process, the **work part**, running as its own user `daemoxcp_work`. It runs the
  handlers and holds the secrets they need (MySQL, Kafka, Cloudflare, SMTP). Root keeps the sign-in, the routes that
  are root by nature (packages, FreeBSD, pf, restart, services) and a closed list of **root operations** with fixed
  commands.
- **A root operation is tied to a real request.** The work part can ask for one only while root has handed it a
  request of a signed-in administrator, and only an operation that request's route uses. Without a signed-in
  administrator the work part can ask root for nothing.
- **What is gained:** a defect in the code that parses JSON, builds SQL, talks to Cloudflare, Kafka, GitHub or SMTP,
  builds ZIP files or reads uploaded SQL no longer gives the machine. It gives the work part's user: MySQL and Kafka
  administration and the Cloudflare tokens, which are serious, but not root (3.3 measures why MySQL's root is not the
  machine's).
- **The cost:** a third Java process (about 150-200 MB; the two today use 220 and 180 MB on the VM's 4 GB), and
  about nine pull requests, each tested on the VM as the earlier stages were.
- **Production is not touched along the way,** as for the separation: the real server moves only when everything is
  tested (owner's rule of 28/11).

## 1. Where it stands today

```
rc.d ──> java --web           root, no port: sign-in decided here, RootGate, ALL the handlers, startup repairs, jobs
           │  /var/run/daemoxcp-web/root.sock
           └──> java --web-part   daemoxcp_web: 2096, TLS, pages, static files; runs no command
```

- **The root part's list** (`RootGate.METHODS`): 66 routes. Behind `/system_api` and `/kafka_api` alone there are
  about 57 and 82 actions.
- **What the root part holds:** `panel-secrets.properties` (the MySQL root password, the data key that encrypts the
  Cloudflare tokens and the site users' MySQL passwords, Kafka's passwords, the SMTP password), `daemoxcp-web.db`,
  `auth.db`, the audit log.
- **What was already moved off root inside the root part** (groups A-C): the site's files as the site's user
  (`chroot -u`), MySQL's slow log as `mysql`, Kafka's logs as `kafka`, the cron jobs run now with a clean
  environment, every path opened without following links.

The inventory of 28/11 (route by route, with file and line) is in the notes of that day. Its summary, by what each
area really needs:

| What the area needs | Areas |
|---|---|
| **Only the MySQL root password** | create, change, delete and empty databases; primary keys; MySQL's variables, status, processes and `KILL`; `SET GLOBAL`; `ALTER USER`; FLUSH; Kafka's MySQL lists; Debezium's users; the site users' grants; `RELOAD TLS` |
| **Only Kafka's passwords** | every Kafka Connect call; topics; snapshots; orphan topics; the Kafka health in the report |
| **Only a Cloudflare token** | the Cloudflare page; the DNS half of creating and deleting a site |
| **Only the SMTP password** | sign-in codes; the e-mail report |
| **Only reading** | packages' state and previews, FreeBSD's versions, the network, rc.conf's state, nginx's and PHP's files, ReleaseCheck, the download of Cloudflare's ranges |
| **Only the panel's database** | descriptions, presets, jobs' state, MySQL users' list, Cloudflare accounts |
| **A folder of its own** | SQL exports and imports, the site backups, the dump before a deletion |
| **Another user** (`mysql`, `kafka`, the site's user, a certbot user) | MySQL's certificates, Kafka's disk, the site's files, Let's Encrypt |
| **Root** | services start, stop, restart; `nginx -t` and reload; the vhost, pool, `php.ini` and `my.cnf` files; `pw useradd` and `chown` of a site; root-owned crontabs; pkg; freebsd-update, bectl, restart; pf, sysrc, rc.d; fail2ban; Kafka's configuration and keystore; starting the web part |

## 2. Measured: what works without root

On the VM, as `daemoxcp_web` (any unprivileged user is the same), on 29/11:

| Works | Does not work, and why |
|---|---|
| `pkg query`, `pkg version -R`, `pkg audit` (cached catalogue) | `service nginx status`, `service php_fpm status`: say "not running" while they run. FreeBSD hides other users' processes (`security.bsd.see_other_uids=0`, which the panel itself keeps since group C) |
| `sysctl`, `df`, `netstat -rn`, `ifconfig`, `freebsd-version` | `ps -ax` shows 6 processes instead of about 60; `sockstat -46l` 2 lines instead of 28: same reason |
| `bectl list`, `sysrc -n`, `pw usershow` | `service mysql-server status`: its pid file is inside `/var/db/mysql` |
| reading the vhost files, `php.ini`, `my.cnf`, `/boot/loader.conf.d` | `nginx -t`: it opens `/var/log/nginx/error.log` (root's since group C) |
| `openssl x509` on MySQL's public certificates | `php-fpm -t`: the site pools are not readable; `tail` of nginx's error log |
| `mysqladmin ping` (answers "alive" even when refused) | `pfctl -s`, `crontab -u`, `/var/cron/tabs`, `rctl` |

**So even a page that only reads needs root for one thing: the state of processes and ports.** That becomes a few
root operations that only read (3.2), not a reason to keep the page in root.

## 3. The proposal (A)

### 3.1 The shape

```
rc.d ──> java --web              root, no port
           │  the sign-in and the sessions (as since stage 6), RootGate, the root routes, the root operations,
           │  the startup repairs that need root, the audit log
           ├── root.sock ──> java --web-part    daemoxcp_web: 2096, TLS, pages (unchanged)
           └── work.sock <── java --work-part   daemoxcp_work: the handlers, the secrets they need, the jobs
```

**A request, from the browser to the end:**
1. The web part forwards it to root over `root.sock`, as today.
2. Root checks it as today: `RootGate`, the session, the role, CSRF, the recent confirmation.
3. **A root route** (the last row of the table in 1: packages, FreeBSD, pf, restart, the Services page, fail2ban,
   rc) runs in root, as today.
4. **A work route** is handed to the work part over `work.sock`, with the administrator, the role and a **request
   token** of its own. The work part runs the handler.
5. While that request is open, the work part may ask root for **root operations**, with the token. Root accepts
   only the operations of that route's list, each with the strict shape of its values (as `RootGate` does for the
   routes). When the request ends, the token is dead.

**Why the sign-in stays in root.** It needs no root power, but it is the authority every root operation hangs on.
If the work part decided the sessions, a defect there could call root operations with no administrator at all.

**The jobs.** The report, the release check, Kafka's checks at start, the site users' grants and the download of
Cloudflare's ranges move to the work part. Each gets a fixed list of root operations of its own, the same way (for
example the report reads the services' state; the ranges job replaces pf's table, nothing else).

**The audit log stays root's.** The work part sends its lines as a root operation; root writes them with the
administrator of the request, so the work part cannot write a line in someone else's name.

### 3.2 The root operations (draft)

Every operation is a fixed command or a fixed file write. Values are checked in root with the shapes of `SafeNames`
and `RootGate`. No text received is ever run.

| Operation | What it does | Used by |
|---|---|---|
| `service.state(name)` | `service <name> status`, for a fixed list of services | home, MySQL, Kafka, report |
| `listening()` | `sockstat -46l`, read only | SSL diagnostics, nginx health, MySQL |
| `service.verb(name, verb)` | start, stop, restart, reload; fixed lists | the work routes that restart a service as part of their job (MySQL's settings, Kafka's) |
| `nginx.testAndReload()` | `nginx -t`, then reload; the way back if the test fails | every vhost action |
| `vhost.write(domain, text)` | writes the site's vhost, after a reader that refuses what makes the root master open or load something (`include`, `load_module`, paths outside the site and its `ssl/`), as `PhpConfigGuard` does for `php.ini` | create, change, caching, PHP of a site |
| `site.keys(domain, cert, key, ca)` | writes `ssl/`, root-only (group C) | create, change a site |
| `site.user(domain)`, `site.pool(domain, settings)` | `pw useradd` with the panel's fixed shape; the pool from a template and values, not from text | create, isolate a site |
| `site.runAs(domain, operation)` | the file manager's and the backup's worker as the site's user (stage 0 of 26/11) | files, site backups |
| `php.write(file, text)` | `php.ini` and pools, with today's `PhpConfigGuard` moved into root | PHP page |
| `mysql.config(text)`, `mysql.restart()` | `my.cnf` with a reader, then restart and the way back | MySQL page |
| `crontab.write(user, text)`, `crontab.runNow(user, job)` | site users and people only, as today | cron page |
| `audit(line)` | the audit log | every action that writes one |

The root routes (packages, FreeBSD, pf, restart, rc, fail2ban, the Services page) are not split into operations: they are root's by nature, and splitting them would only move the same power to another name.

### 3.3 What someone who breaks a part gets

| Part broken | Today | With A |
|---|---|---|
| web part (`daemoxcp_web`) | only what a signed-in administrator does, while one is signed in (stage 6) | the same |
| a handler's code (JSON, SQL, ZIP, HTTP clients, SMTP, uploads) | **root** | `daemoxcp_work`: MySQL and Kafka administration, the Cloudflare tokens, the SMTP password, the data key; root operations only inside a real administrator's request, only that route's |
| root's own code (sign-in, RootGate, root routes, operations) | root | root, but much less code |

**MySQL's root is not the machine's root**, measured on the VM:
- `mysqld` runs as `mysql`;
- `plugin_dir` (`/usr/local/lib/mysql/plugin`) is `root:wheel`, so no library can be loaded from SQL;
- `secure-file-priv = NULL` (group C part 3), so SQL reads and writes no file.

**What the work part's user cannot do:** read `/etc/master.passwd`, SSH keys, `auth.db` or the audit log; write
any crontab, `pf.conf`, rc.conf or a package; ask root for anything without an administrator's request in flight.

### 3.4 Who owns what after A

| Item | Today | With A |
|---|---|---|
| `auth.db`, audit log | root | root |
| `daemoxcp-web.db`: `config`, `settings`, `audit_log` | root | root (pf, the port, the certificate and the switches root applies stay root's) |
| `daemoxcp-web.db`: `cf_accounts`, `mysql_users`, `mysql_client_certs`, `kafka_connectors`, `kafka_presets` | root | moved, each with its area's stage, to the work part's own database `work/work.db` (folder 0700 `daemoxcp_work`). **Root never opens it** (3.5): what root still needs from it, it asks the work part over the socket and checks as a value from outside |
| secrets: MySQL root, data key, Kafka, Cloudflare, SMTP | root's file | `work-config/work-secrets.properties`, written by root as it writes the web part's: folder 0750 and file 0640 `root:daemoxcp_work` |
| secrets: the panel's TLS key, the cookie keys | root's and the web part's files | unchanged |
| `sql_exports`, `sql_imports`, `websites_backups` | root 0700 | `daemoxcp_work` 0700 |
| MySQL's CA key and certificates | root | `daemoxcp_work` (it already holds MySQL's root password, so the CA key adds nothing) |
| `/etc/letsencrypt` for MySQL's certificate | root | a `certbot` work folder of the work part's |

### 3.5 Measured: root never opens a database another user writes

On the VM, 29/11, with the panel's own SQLite driver (sqlite-jdbc 3.47.1), a database in WAL mode owned by an
unprivileged user, in its folder:
- root writing it creates `-wal` and `-shm` and gives them to the database's owner. Good: root and the work part can
  share a database root does not own;
- **but** opened by root even with `SQLITE_OPEN_NOFOLLOW` (and read only), a `-shm` or `-wal` the owner planted as
  a symbolic link is followed: root wrote 32 KB into a root file of 0600 and **gave the file to the database's
  owner**. Only the database's own name is refused when it is a link.

So whoever owns the folder of a database root opens can take any file of the machine. Hence: the work part's tables
live in its own database, root never opens it, and root never opens anything else in the work part's folder.

### 3.6 Failure

If the work part cannot start (user taken by someone else, jar unreadable, no answer in a fixed time), the work
routes answer "not available" with the reason, and the log and the terminal menu say why. The root routes keep
working, so the administrator can still update, restart and read the logs. **The work routes never fall back to
root**, as decision M8 of 28/11 did for the web part (decision 3 in 8).

## 4. The alternatives

- **B: two processes, each command as a lesser user.** Root keeps every handler and every secret, but runs each
  command as the user it concerns: `openssl` for MySQL as `mysql`, certbot as its own user, Kafka's disk as `kafka`,
  the SQL folders as a data user. About two pull requests. It closes what is left of the "root follows a link in
  someone else's folder" class (most of it is closed already, by groups A-C). A defect in a handler's Java code
  still gives root.
- **C: as today.** The fixes of groups A-C stay; a new defect in any handler gives root.

**Recommended: A**, with the useful part of B done first as its stage 0, because A needs it too.

## 5. Stages

Each stage is one pull request (two where noted), tested on the VM as in 6 and merged on its own. Each leaves the
panel working; a stage never needs the next one.

0. **Other users' folders as their users: already done.** Checked on 29/11: groups B and C made Kafka's storage
   wipe and format run as `kafka` (`KafkaStorage`), Kafka's log cleanup run as `kafka`, MySQL's TLS folder written
   only by root and read by `mysqld` through its group, MySQL's slow log handled as `mysql`, the site's files as the
   site's user. What is left of B goes to the work part with its area: certbot for MySQL's certificate with stage 3.
1. **The work part, with the Cloudflare page.** In detail:
   - **the user** `daemoxcp_work` (`pw`, `nologin`, `/nonexistent`), made like `daemoxcp_web`;
   - **its folders:** `work/` (0700 `daemoxcp_work`: its database); `work-config/` (0750 `root:daemoxcp_work`: its
     secrets file, 0640, written by root after every write of root's own file, the data key only in this stage);
     `/var/run/daemoxcp-web-work/` (0700 `daemoxcp_work`: `work.sock` and the pid files); its log
     `/var/db/daemoxcp-web/panel-work.log`;
   - **the process:** `java -jar daemoxcp-web.jar --work-part`, started by root with `chroot -u -g -G`, `env -C` and
     `daemon -r` as the web part; `Shell` refuses every command in it (the Cloudflare page runs none);
   - **the forwarding:** root checks the request as today (RootGate, session, role, CSRF), then sends it on
     `work.sock` with the administrator's name, role, permissions, CSRF token and confirmation, never the session's
     token; the work part accepts only root (`SO_PEERCRED`) and answers through the same framing as `root.sock`;
     inside it the handlers' session checks read what root sent;
   - **the Cloudflare accounts move:** once the work part answers, root sends it the rows of `cf_accounts` as they
     are stored (tokens still encrypted), the work part writes them into `work.db` in one transaction and says how
     many it has; only when ids and count match does root drop its table. Root's own readers (the sites' DNS, until
     stage 6) then ask the work part for the accounts;
   - **failure (3.6):** the Cloudflare page says "not available" and why; nothing falls back to root;
   - **the request token and the root operations** come with stage 2, the first stage that needs them: the
     Cloudflare page asks root for nothing.
2. **The database pages, with the request token, the root operations and `audit`.** Moved first after stage 1
   because here the code handles values from outside with the MySQL root password: list, create, open or local,
   change the password, description, delete, primary keys, empty, the SQL page's list of databases. In detail:
   - **the MySQL root password** also goes into the work part's secrets file (root keeps it for what is still its own:
     the boot repairs, MySQL's page, the SQL import and export, Kafka);
   - **`mysql_users` moves** to `work.db` as `cf_accounts` did; root's readers that stay (the report's counts, Kafka,
     the SQL import, the site users' grants at start) ask the work part;
   - **the request token:** root gives one with every forwarded request: the route, and whether that request was
     allowed to change something (a POST that passed the "manage" permission and, where asked, the recent
     confirmation). An operation is accepted only with a live token, only if the route uses it, and, if it changes
     something, only with a changing token. A job a request starts (deleting a database) keeps its token for at most
     30 minutes after the request ends, for the operations marked so;
   - **the root operations of this stage:** `audit` (the line written by root, with the request's administrator) and
     `dump_before_deletion` (`mysqldump` of one database into root's `sql_exports`, as today, until stage 5). Over a
     socket of root's for the work part only (`/var/run/daemoxcp-web-ops/ops.sock`, `SO_PEERCRED`);
   - **the work part runs one command:** none still; JDBC only.
3. **MySQL's own page (done, 30/11) and its TLS (stays root's).**
   - **The page:** `/mysql_config_api` is split by its action, as the Kafka page; its GETs name the action in their
     query. The work part serves what needs only MySQL's root password and files every user reads: MySQL's information
     (whether it answers on its port, not `service status`), variables, status, processes, the security check, the
     Kafka parameters' check, the quick parameters, my.cnf's text, its check and its copies' list, a process ended.
     Root keeps what writes my.cnf (the quick parameters, the text, the Kafka parameters, a copy put back, the remote
     connections), restarts MySQL, opens pf (the remote clients) and reads or empties the slow log as `mysql`. None of
     these needed a root operation: the work part asks root for nothing on this page. Its error answer no longer
     carries the exception's text (r19).
   - **The TLS actions stay root's, evaluated on 30/11:** they write MySQL's configuration and certificates, sign with
     the CA's key, read the client certificates' folder (root's, 0700) and the private keys in `mysql_client_certs`,
     and restart MySQL; what only reads (the dates of the certificates, a certificate's information, the checks)
     reads root's files or root's settings too. Each would need a root operation around nearly all it does, for little
     taken out of root; `mysql_client_certs` stays with them. The "fix the permissions" button and the client bundle's
     o+x are root's by nature.
   - **Certbot with a user of its own: not done, for the owner to decide.** The panel does not install certbot (on
     the VM it is missing), so MySQL's Let's Encrypt certificate cannot be made at all today; and its whole flow can be
     tested only with a real domain whose DNS takes the challenge. With a user of its own, root would copy the
     certificate from that user's folder, whose `live/` is made of links: root must read it without following them.
4. **Kafka**, in two steps, because the Kafka page is one route of 67 actions and many of them are root's by nature.
   - **4a (done):** the page is split by its action. The work part serves the actions that need only Kafka Connect's
     API, the Kafka command line, MySQL and the panel's database, each within its request: the connectors' list,
     status, pause, resume, restart and description; the topics; the presets; the MySQL lists for a new connector.
     Kafka's turn (one Kafka operation at a time) stays root's, taken for the request by the operation `kafka_turn`
     and released by root when the request ends. `kafka_connectors` and `kafka_presets` move to `work.db`; root's
     connector creation and deletion read and write their rows through the work part. The command line runs without
     a shell; its login is a copy root keeps in `work-config/`; Kafka Connect's API password goes into the work part's
     secrets file.
   - **4b (done):** the connectors' creation and deletion, a connector's snapshot phase and the orphan topics. The
     deletion (alone, with its topics, the failed ones), the phase and the orphan topics are actions of the page like
     the others. The creation runs on the stream `/kafka_sse`, which stays root's: root checks
     the session, the one-time operation, the restart and takes Kafka's turn, then hands the creation to the work part
     with a request of its own and passes the stream back; the full reset stays root's. What only root may do became
     root operations: the file of a connector's MySQL password (`kafka_connector_secret`, written only for a connector
     Connect does not have; `kafka_connector_secret_remove`, only once Connect no longer has it), Debezium's keystore
     (`debezium_keystore`, signed with MySQL's CA key). A job outlives its request: root keeps the turn for it
     (`kafka_turn_keep`) until it gives it back (`kafka_turn_release`) or for 30 minutes at most; the jobs' ids start
     with `work-`, and their state is asked where they run. The snapshot is followed without a shell (Kafka's console
     consumer, the work part's only other program); root lets the other pages go on as soon as Connect has the
     connector, as before. The full reset, the services, the settings, the migrations and the uninstall stay root's:
     they stop Kafka, wipe and format its data, edit its configuration, install packages. So does the snapshots' card
     (`snapshot_progress`: Kafka's disk and the system logs), with stage 7's reading pages; its topics list no longer
     goes through a shell. Found on the way: since stage 2 every start added a default configuration row (root's
     database no longer had both tables the start counted); a startup migration removes them. Debezium's keystore
     password no longer goes on `openssl`'s and `keytool`'s command line, and making the keystore no longer takes
     away the o+x of MySQL's certificate folder (the owner's choice for the client bundle: the SQL import needs it).
   - **Kafka's ACLs (L6 of group C): evaluated, not done.** An authorizer with ACLs would limit what a Kafka login may
     do. It protects nothing here: the work part holds Kafka Connect's API password (it lists, pauses and creates
     connectors), and a connector's configuration may name any file of Kafka's authentication folder through the file
     provider (`${file:...}`), the broker's passwords included; it also holds MySQL's root password, the source of
     every row Kafka carries. ACLs would add a way to lock the panel out of Kafka (they live in the metadata log, which
     the full reset formats) for no real limit. What would make them worth it is Kafka Connect under a user of its own,
     with the file provider limited to the connectors' files: a later step, to be decided with the owner.
5. **The data folders: the SQL import and export** (done before 3 and 4, on 29/11: the import reads files the
   administrator copies in and ran `sh -c "mysql ..."` as root; the most code with values from outside after stage 2).
   `sql_imports` and `sql_exports` become the work part's (0700, what root left there given to it at start, without
   following a link); the import runs `mysql` and `pv` without a shell (`MysqlClient`: absolute programs, one argument
   per option, the names checked), and the work part may start only `mysql`, `mysqldump` and `pv` (`Shell`); the
   copy before a deletion is the work part's own (the operation `dump_before_deletion` goes); a file to import that
   root left unreadable is given to it by `take_import_file` (that one plain file, never through a link). The site
   backups stay with the sites (stage 6): they are zipped as the site's user, which needs root.
6. **The sites** (two PRs): create, change, delete, isolate, caching, PHP of a site, SSL checks and fixes, with
   `vhost.write`, `site.keys`, `site.user`, `site.pool`, `site.runAs`, `nginx.testAndReload`.
7. **The jobs, the reading pages and the PHP page:** report, release check, Kafka's checks at start, the site users'
   grants, Cloudflare's ranges; packages' and FreeBSD's previews, network, rc's state; the PHP page. Moved after the
   others on 29/11: these need root for most of what they show or do (other users' processes are hidden, the files
   they write are root's, PHP's commands already run as `nobody`), so a move buys less here than in stages 2-5. Each
   moves only where a read or a parse is worth taking out of root; `service.state` and `listening` come with them.
   - **7a (done, 30/11): what root read from the Internet.** The release check (GitHub's list of releases) and
     Cloudflare's lists of addresses are downloaded and parsed by the work part, through internal calls root makes
     (`release_check`, `cloudflare_lists`): the work part uses its own addresses, never ones root names. Root takes the
     answer field by field: the release's tag must be a version newer than the running one and its link the one built
     from that tag, an error must be one of the known codes; the lists go through the same filters as a download, and
     one line of another shape throws the whole answer away. When the work part does not answer, root says the check
     failed and never downloads itself (decision 3 (a)).
   - **Evaluated on 30/11, staying root's:**
     - the periodic report: most of what it says needs root (the services' state, fail2ban, the packages), and its mail
       goes through the same SMTP client the sign-in codes use, which must stay root's (the sign-in may not depend on
       the work part): moving the report's sending alone would not take that client out of root;
     - the site users' grants and Kafka's checks at start: they need no root, but they act on what Kafka Connect and
       MySQL say, which the work part would read the same way; they run once per start;
     - the home page (`/stats`), the services' state and the PHP page: they read other users' processes (hidden from
       any user but root since 28/11), their pid files and root's configuration; PHP's own commands already run as
       `nobody`;
     - packages, FreeBSD, the network and rc: they read root's databases and run root's tools.
   - **Done with it (30/11): PHP-FPM's reload a moment after a restart** (seen once in a round). Measured on the VM: a
     reload makes PHP-FPM's master run itself again with a new pid, and its pid file names the new one within 50 ms;
     a reload or a status asked in that moment finds no running master. The reload now returns once the pid file names
     the new master; a restart once PHP-FPM runs again; a reload that fails says why in the log (its output was thrown
     away) and is tried once more when PHP-FPM runs.
8. **Closing (done, 30/11):** `RootReductionTest` fails when the lists that say what the work part does stop being
   true to the code: a work route, split route or stream route that is no route of the panel, in two lists or the web
   part's own; a split action its route's handler does not have; a program beyond the five reviewed ones (the work
   part refuses any other at run time, `Shell`); a root operation used by a route of root's, or one WorkOpsTest does
   not check. Its first run found two operations (the passkey's possibility and challenge) without checks of their
   own in WorkOpsTest; they have them now. Each operation's checker is tested with planted values in WorkOpsTest;
   the full round closes the plan.

## 6. How it is tested

As every stage so far, on the VM only:
- **first shown:** before each stage, a test that plants a defect in a handler of that area and shows it acting as
  root on the jar before (for example a handler made to write `/etc/` or to read `/root/`);
- **after:** the same defect acts as `daemoxcp_work` and is refused;
- **every operation's checker** with planted values (a path outside the site, `include` in a vhost, a service not
  in the list, a token of a closed request, a token used for another route's operation);
- **faults planted in the separation itself** (the token check removed, the route list ignored, the peer not
  checked): the tests must catch each;
- **the migration** from an old panel's state, then `upgrade-panel.sh` (the second start silent);
- **the full round:** the suite (79 classes), the 52 pages, the browser tests in Chrome on the real panel, Kafka
  included, a real restart from the Server page.

## 7. The migration at start

In root, before starting the parts. Every step looks before it acts, so the second start changes nothing.

1. The user and group `daemoxcp_work` (`pw`, shell `nologin`, home `/nonexistent`). One the panel did not create is
   left alone, and the work routes say "not available" (3.6).
2. The work part's secrets file: written and read back before root's file loses those lines.
3. `daemoxcp-web.db`, the data folders and MySQL's certificate folder change owner, without following links
   (`SafeTree`, group B).
4. The socket's folder in `/var/run`, made again at every start.
5. **The way back:** an older jar finds root's secrets file without the moved lines. So the upgrade tool keeps the
   copy it already takes, and the menu's "go back" restores it (as for the separation).

## 8. Decisions for the owner (taken on 29/11: 1 A, 2 (a), 3 (a), 4 (a))

1. **The shape.**
   - **A:** a work part with its own user; root keeps the sign-in, the root routes and a closed list of operations
     tied to a real request. Recommended.
   - **B:** two processes as today, each command as the user it concerns (A's stage 0 only).
   - **C:** as today.
2. **MySQL in the work part.**
   - **(a)** The MySQL root password, as root holds it today. MySQL's root cannot become the machine's root (3.3).
     Recommended now.
   - **(b)** As DaemoxCP Mail: a MySQL user that can only call procedures the panel installs. Stronger, but every
     MySQL action becomes a procedure: a plan of its own, after A.
3. **If the work part does not start.**
   - **(a)** The work routes say "not available" and why; the root routes keep working. Recommended.
   - **(b)** The whole panel refuses to start.
   - **(c)** The work routes run in root, as today.
4. **When.**
   - **(a)** Stages 0-5 and 7-8 now; stage 6 (the sites) together with the planned vhost overhaul, so the site
     handlers are rewritten once. Recommended.
   - **(b)** All of it now, before anything else.
   - **(c)** After CLASS-SPLIT's stage 4.

The user's name, `daemoxcp_work`, follows `daemoxcp_web` (the part that does the work); it has no MySQL user of the
same name.

Created by Pietro Giuseppe D'Amico.
