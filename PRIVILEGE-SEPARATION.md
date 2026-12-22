# DaemoxCP Web and root: inventory and plan

26 November 2026. **Status: approved on 26/11; stage 0 (#92), stage 1 (#93, #94, #95; 3.6), stage 2 (#96; 3.7), stage 3 (#97; 3.8), stage 4 (#98; 3.9), stage 5 (#99; 3.10) and stage 6 (#100; 3.11) done: the plan is complete** (D, the user `daemoxcp_web`, root's crontab read-only, the PHP
editors with a check; see 5). Stage 0 comes first.

This file has two parts. The first is the inventory of what the panel does as root today. The second is the plan
to make it use root only where root is needed. DaemoxCP Mail went through the same work from 31/10 to 8/11, and
its `PRIVILEGE-SEPARATION.md` holds the measurements behind several choices here. Where this plan says "as Mail",
it means a choice measured there and not repeated here.

Measured on the test VM (FreeBSD 15.1, panel `main` d945452, build 243), reading only, except where a section says
it used scratch folders. No production server was touched.

## In short

- **Today one Java process does everything as root.** That includes the TLS port 2096 and the sign-in pages that
  anyone on the internet can reach, so a defect anywhere in that code gives the whole machine.
- **The proposal has the same shape as DaemoxCP Mail since 7/11:**
  - a root part with no network port;
  - a web part running as its own user, `daemoxcp_web`, on 2096;
  - a unix socket between the two;
  - a closed list of operations the root part accepts.
- **First comes a defect found while counting.** The file manager deletes through symbolic links. The fix is to run
  the sites' file operations as the site's own user. That is stage 0, and it is useful on its own.
- **Production is not touched along the way.** Nothing goes to a production server until every stage is done and
  tested on the VM as described in 4, and the owner says go.

## 1. How it runs today

### 1.1 The process

- **The rc.d script.** `daemoxcp_web` starts `daemon -f -o /var/db/daemoxcp-web/panel.log -p /var/run/daemoxcp_web.pid`,
  which runs `java -jar /home/panel/daemoxcp-web.jar --web` from `/home/panel`. The supervisor and the JVM are both
  root.
- **The ports.** Only the JVM listens: `*:2096`, tcp46.
- **The memory.** The JVM's resident memory is 157 MB.

### 1.2 The files

**Under `/home/panel`** (root:wheel 0755):
- the jar;
- `config/` 0700, with `panel-secrets.properties` 0600: the MySQL root password, Kafka's passwords and the panel's
  keys;
- `database/` 0700, with SQLite in WAL mode (`daemoxcp-web.db`, `-wal`, `-shm`, all 0600);
- `admin_pages/`: the pages the panel writes at startup and serves;
- `install_scripts/`, `configurations_files/`, `sql_imports/`, `sql_exports/`, `websites_backups/`;
- the sites themselves, `/home/panel/<domain>`: root:www 0751, with `public_html` owned by the site's user.

**Under `/var/db/daemoxcp-web`:**
- `panel.log` 0640;
- Cloudflare's ranges;
- the banned addresses;
- the copies of `pf.conf` 0700;
- the server-addresses work folder.

### 1.3 The data

- **SQLite tables:**
  - sign-in: `panel_admin`, `passkeys`, `login_code_email`, `login_code_console`, `email_change_code`,
    `step_up_code_email`;
  - the rest: `audit_log`, `config`, `settings`, `cf_accounts`, `kafka_connectors`, `kafka_presets`, `mysql_users`,
    `mysql_client_certs`.
- **Sessions** live in the process's memory (`WebSessions`) and last one start.
- **MySQL.** The panel enters MySQL as MySQL's root.

## 2. Inventory

### 2.1 Routes

There are 95 routes.

**14 are public:** `/health`, the static files, the sign-in page, the passkey sign-in, the email code, the console
code, the logout, the language and the dictionaries.

**81 need a session and a named permission.** Those that change something with `system.manage`, `services.manage`,
`settings.manage` or `admins.manage` also need a recent confirmation (`Access.CONFIRMED`).

### 2.2 Commands and file writes

Counted in the sources, direct calls only. Wrappers such as `executeCommand`, `sh` and `runInLog` make the real
number larger.

- **`SSLWebServer`:** 247 calls that start a command and 95 that write a file, in 22 inner classes.
  - `Kafka_API` alone has 100 and 21.
  - Next come `Kafka_SSE`, `PHP_Config_API`, `SSLDiagnosticsAPI`, `SqlImportStart`, `NginxHealthAPI`,
    `VhostCheckerAPI` and `MySQL_Config_API`.
- **28 other classes.** Among them: `PfPolicy` (16 commands), `RcService` (12), `KafkaAuth` (12), `PackagePlan` (10),
  `Fail2ban` (8), `MysqlListen` (6), `LoginCodes` (6), `ProductRename` (23 writes), `Fail2ban` (23 writes),
  `ServerAddresses` (15 writes).

### 2.3 Which areas need root

| Area | Root needed? | Why |
|---|---|---|
| Sign-in, passkeys, codes, sessions, permissions, pages, static files, language | no | memory and SQLite |
| Cloudflare: records, accounts, sync | no | HTTPS to Cloudflare, SQLite |
| Account, theme, administrators | no | SQLite |
| Report: settings and sending | sending no; part of what it collects, yes | service status, packages, logs |
| Sites: nginx virtual hosts, certificates, PHP pools, site users | yes | `/usr/local/etc`, `pw`, reloads |
| File manager, site backups | the site's user is enough | see 2.5 |
| Databases: users, import, export, truncate | MySQL's root, not the system's; files in `sql_*` | |
| PHP and MySQL settings | yes | `php.ini`, pool files, `my.cnf`, restarts |
| Kafka | yes | `pkg`, `rc.conf`, Kafka's files, services |
| Services, packages, FreeBSD updates, boot environments, restart | yes | by nature |
| Cron | yes, to install another user's crontab | `crontab -u` |
| Firewall, fail2ban, addresses, port 80, the panel's port | yes | `pf`, `rc.conf` |
| Startup repairs | yes | paths, comments, pf, fail2ban, MySQL listen, TLS folder, grants, Kafka's authentication |

### 2.4 Where text from the page becomes root's

The rule, as in Mail: the root part must never take a text that it then puts in a command, or in a configuration a
root process reads. A closed list of files does not help when the file itself is code for a root process.

Today these pass a text straight through:

- **`php.ini` (`save_ini`) and the PHP-FPM pool file (`save_www_conf`).** The php-fpm master runs as root and loads
  the extensions itself. Measured: the master process has `session.so`, `bcmath.so` and the others mapped. So a line
  `extension=/some/path/x.so` is code that runs as root. The pool file's log paths and `include` are also opened by
  the master.
- **Root's crontab (the Cron page).** It is offered for editing and for "run now". Every line is a command run as
  root, by design.
- **`my.cnf` (`save_mycnf`).** Measured: on FreeBSD `mysqld_safe` and `mysqld` both run as `mysql`. So `my.cnf`
  gives the database, not the machine.
- **The per-site PHP settings (`set_custom`).** They go into the site's pool, which runs as the site's user. Key and
  value must keep a strict form: no new line, which would add a directive of the master's.

Since stage 4 (3.9): root's crontab is read-only in the panel, and `php.ini` and the pool file are checked line by line
before they are written.

### 2.5 Found along the way

1. **The file manager deletes through symbolic links.**
   - **What happens.** `FileManagerUtil.deleteRecursive` follows a link to a folder. Deleting a site's folder that
     contains `link -> /some/folder` also empties `/some/folder`, as root.
   - **Measured on the VM** with the installed jar of `main` (build 243), on scratch folders: the target folder's
     files and subfolders were gone; only the folder itself was left.
   - **Why it matters.** A site's PHP can create such a link, so a hacked site turns the administrator's next delete
     into deleting anything on the machine. An honest link, a folder shared on purpose, does the same.
2. **The file manager's other actions run as root on folders the site's user owns.** Checking the path
   (`resolveInside`) and writing are two separate moments. In between, the site can replace a folder of the path
   with a link, and root writes wherever the link points.
3. **Site backups run as root and follow links.** `zip -r` follows links. A site with `link -> /` puts the whole
   disk into the archive. That fills the disk, and puts the secrets in a file the administrator downloads.
4. **What the panel keeps of the sites was readable by every site.** `/home/panel/websites_backups`, `sql_exports`
   and `sql_imports` were 0755 with 0644 files, under `/home/panel`, which every site's user can cross. Measured with
   the jar of `main` (build 243): a site backup made through a link held a file of root's (0600), and the site's user
   read it from the archive. One site's PHP could also read the others' backups (their `wp-config.php`, their TLS
   keys) and every database's dump.
5. **The panel's port can be set below 1024** (`ModifyData` accepts 1-65535). A web part without root cannot bind
   such a port. Stage 1 keeps today's mode there and says why.

The fix for 1-4 is stage 0: these operations run as the site's user, not as root, as "run now" on the Cron page
already does with `chroot -u`. A link then gives only what the site's user could already reach. The folders of 4
become root's only.

## 3. Plan

### 3.1 The shape (D, as Mail)

```
rc.d ──> java -jar daemoxcp-web.jar --web      root, no network port
           │  startup repairs, background jobs, closed list of operations
           │  /var/run/daemoxcp-web/root.sock   (folder 0750 root:daemoxcp_web)
           └──> web part                        user daemoxcp_web ──> HTTPS 2096
```

**The rc.d script does not change.**

**The root part:**
- does the startup repairs and the background jobs: the report, the release check, Cloudflare's ranges, the
  package and Kafka jobs;
- opens the socket;
- starts the web part.
  - The supervisor runs as the user too. Mail measured that `daemon -u` leaves its supervisor as root, so it uses
    `chroot -u -g -G` and then `env -C`.
  - The root part stops the web part when it stops itself.

**The web part:**
- port 2096, TLS and the Host check;
- the language;
- sign-in, passkeys, codes, sessions and CSRF;
- permissions and the recent confirmation;
- pages and static files.

**The socket:**
- one request per connection, in JSON, with a size limit;
- it carries who signed in (the administrator's id and the session's id), never cookies or tokens.

**What the root part checks itself:**
- it accepts only a peer running as `daemoxcp_web` (`SO_PEERCRED`, which Java 25 gives on FreeBSD);
- it reads role and confirmation again from the database;
- it serves only the routes in its list.

**If anything is missing, the panel runs as today**, and the log and the page say why. That covers: the user
cannot be created or belongs to someone else, the jar cannot be read, the port is below 1024, the web part does not
answer.

### 3.2 The database, split in two

Today SQLite is one file. Two needs pull it apart:
- the web part must write the sign-in tables;
- it must not write what the root part puts into commands: domains, settings, Kafka's connectors, MySQL users,
  Cloudflare's accounts. Mail found the same danger over MySQL (its 0.7).

So there will be two files:
- **`auth.db`, the web part's:** administrators, passkeys, the code tables and the step-up;
- **`daemoxcp-web.db`, still root's.** The web part never opens it. It gets the few settings it needs (cookie
  prefix, name, port, certificate, SMTP server) from the root part over the socket. Reading the file through the group
  would also have handed it the Cloudflare tokens, which the same data key encrypts (3.6).

**The audit log stays root's.** The web part sends its sign-in lines over the socket, as an operation of the list.

### 3.3 What someone who breaks the web part gets

- **After stage 1:** nothing reaches a root process before sign-in. After sign-in the forwarding still serves
  anything an administrator can do. That includes root's crontab and `php.ini`, so it still means root.
- **After stage 4:** only what an administrator can do from the panel. Root's crontab and the extension paths of
  `php.ini` are closed according to the owner's decisions (5). The root part never runs a text it receives (3.9).
- **After stage 5:** the same, and it can start no system command of the panel's code (3.10).
- **After stage 6:** it can no longer make itself an administrator. It can only act while a real one is signed in,
  within that one's role (3.11).

### 3.4 Stages

Each stage is one or more pull requests. Each is tested on the VM as described in 4 and merged on its own.

**0. The site's files as the site's user.**
- The file manager and the site backups run their operations through `chroot -u <site user>`: list, read, write,
  new, rename, delete, zip.
- Deleting removes a link, never what it points to.
- The backup archive does not follow links.
- A site without its own user (isolation not finished) is handled by root, with the same no-follow rules: there
  nobody else writes.
- The site backups, the SQL dumps and the SQL files to import: folders 0700 and files 0600 of root, made so at every
  start.

**1. Separation, with the forwarding as a temporary step.**
- the `daemoxcp_web` user;
- the root part and the web part;
- the socket;
- the two databases (3.2);
- the secrets file in two: the root part keeps the MySQL root password and Kafka's passwords, the web part gets
  only its own keys;
- the migration at start (3.5);
- the way back to today's mode.

**2. The routes that need no root move to the web part.** Each one is moved only after checking, in its code, that it
never starts a command or writes outside the web part's files. Done on 27/11: the pages (3.7). The account, the theme
and the administrators moved already in 1b-ii. Cloudflare and the report's settings fail the check and stay root's (3.7).

**3. The root part trusts no data.** Every name it reads from its own database and puts into a command or a path is
checked again where it is used, as Mail's `SafeNames` does. After 3.2 the web part cannot write that database, so this
covers the data written before the split and the data written by hand. Done on 27/11 (3.8).

**4. The closed list on the root part (`RootGate`, as Mail).**
- the routes and the methods each one uses;
- the shape of every value;
- the strict shape of every parameter that ends up in a command, a path or a configuration;
- the texts of 2.4 checked by a reader that refuses what makes a root process load or open something. The detail
  depends on decisions 3 and 4.

Done on 27/11 (3.9).

**5. Closing.**
- Nothing outside the list is forwarded.
- In the web part, `Shell` refuses every command except a few that only read.
- A test in the repository fails if the web part's code starts a command outside that list.

Done on 27/11 (3.10). Measured, the web part needs no command at all, so the list is empty.

**6. The sign-in decided by the root part (as Mail's A).**
- The root part checks the passkey's signature and the codes with challenges of its own.
- It is the only one that writes administrators, passkeys and sessions.
- It also checks the recent confirmation itself.

Done on 27/11 (3.11).

### 3.5 The migration at start

In the root part, before starting the web part. Every step looks before it acts, so a second start changes and
writes nothing.

1. **The user and group.** `daemoxcp_web`, created with `pw`: shell `nologin`, home `/nonexistent`. An existing
   `daemoxcp_web` the panel did not create is left alone, and the panel keeps today's mode.
2. **The secrets in two files.** First the root file is written and read back, then the web part's file in one
   write. Whoever rewrites a file later (the menu, a console command) keeps its group and mode.
3. **The sign-in tables move** to `auth.db`, copied and counted. Only then are they dropped from the root database,
   in one transaction. Done in stage 1a, in every mode: see 3.6.
4. **The permissions:**
   - `config/` and `database/` 0750 root:daemoxcp_web;
   - the web part's files 0640 root:daemoxcp_web, or owned by `daemoxcp_web` where it writes them;
   - `admin_pages/` readable by the group. Mail found its pages written 0600, so whoever writes them sets the
     mode itself.
5. **The socket's folder.** `/var/run/daemoxcp-web`, 0750 root:daemoxcp_web, made again at every start, because
   `/var/run` is emptied at boot.
6. **The start of the web part.** It must answer on 2096 within a fixed time. Otherwise it is stopped and the panel
   serves everything as today, with a warning.

**What is never undone.** Root can read the web part's files, so going back to today's mode needs no undoing.
Rolling back to an older jar needs the matching secrets file. The upgrade tool keeps the copy it already takes.

### 3.6 Stage 1 in detail (26/11)

**Measured while preparing it**
- **The handlers check the session themselves.** Many page and API handlers read the session cookie and the CSRF
  token on their own. `SSLWebServer` has 127 `checkExistingSession` calls, 96 `getCsrfToken`, 39 `validateCsrfToken`
  and 26 `regenerateCsrfToken`, and the sessions live in the process's memory (`WebSessions`). So the root part
  cannot serve a forwarded request by re-reading a session from a database, as Mail does.
  - For each forwarded request it makes a session of its own, for that request only. Its token is never the
    browser's.
  - It holds the administrator the web part names (re-read from `auth.db`, with the role), the request's user
    agent and address, the session's CSRF token, and the time of the last confirmation.
  - When a handler rotates the CSRF token, the new one goes back to the web part in the head of the socket's answer,
    never as a header for the browser. The web part puts it in the real session.
- **One data key encrypts two kinds of data.** The same key covers the administrators' e-mails (sign-in) and the
  root part's data in the database (the MySQL users' passwords, the Kafka presets, the Cloudflare tokens). The web
  part needs only the first. Stage 1b gives the sign-in a key of its own and re-encrypts the e-mails with it.
- **SQLite and file owners.** When root writes a database owned by another user, the `-wal` and `-shm` files it
  creates belong to that user. The two are made next to the database, so whoever writes `auth.db` must be able to
  write in its folder. That is why `auth.db` has a folder of its own: in `database/` the web part could also replace
  the panel's database.

**1a: the sign-in's database (in one process, done)**
- **The sign-in's tables in `database/auth/auth.db`** (`AuthDatabase`): `panel_admin`, `passkeys`,
  `login_code_email`, `login_code_console`, `step_up_code_email`, `email_change_code`. Folder 0700, files 0600.
- **The tables of before move at the first start:**
  - copied with their schema and indexes, counted, and only then dropped from `daemoxcp-web.db`, in one transaction;
  - after a start interrupted between the copy and the drop, the next start finishes;
  - with different rows in the two files, both are kept and `auth.db` is used.
- **What stays in `daemoxcp-web.db`:** the audit log, the old `config` table and everything else.
- **Rolling back to an older jar** needs the database folder of before, which `tools/upgrade` saves and puts back.

**1b-i: what the web part will read, in one process (done)**
- **The sign-in's own key.** The administrators' e-mails, and the address of an e-mail change waiting for its code, are
  encrypted with `sign_in_key`, a new key in the secrets file, with their own prefix (`s1:`).
  - At every start, the root part re-encrypts the values of before (`v1:`, the data key). The condition on the old
    value sits inside the UPDATE. A value that does not decrypt stays as it is and is named in the log. The second
    start finds nothing.
  - The blind index and the codes' key do not change: only the sign-in uses them.
  - **Measured:** without the data key, the e-mails still read, and a value of the root part no longer opens.
- **`WebConfig`: the configuration the web part needs, from one place.**
  - The values: the cookie's name, the panel's name and port, the Cloudflare origin certificate, the administrator of
    the old config table, and the SMTP server for the codes. They have the same defaults the periodic report uses.
  - Never a secret: the SMTP password comes from the secrets file.
  - The sign-in's handlers, the session, the login page, the logout, the theme, the Host check and the mailer of the
    codes read only from here. Today the values come from the panel's database; in 1b-ii, from the root part over the
    socket (`WebConfig.useSource`).
- **The audit log** already has one entry point, `AuthStore.audit`. The web part writes only the administrators'
  lines (created, changed, removed).

**1b-ii: the separation (done)**
- **Two processes.** The service (`--web`) becomes the root part: it prepares the user and the files, opens the socket,
  starts the web part and keeps the background jobs, with no network port. The web part (`--web-part`) runs as
  `daemoxcp_web`, started by `daemon(8)`, which itself runs as `daemoxcp_web` (chroot -u -g -G, then env -C, as Mail)
  and restarts it if it dies.
- **The web part's own routes:** the 14 public ones, the account's APIs, the administrators' API, the logout. Every other
  route, pages included, is forwarded once the session is valid. The root part answers 404 to a route that is not its
  own, or that is not the one HttpServer would choose for the path.
- **What crosses the socket:** the administrator's name, a public handle of the session (never its token), the
  session's CSRF token and the time of the last confirmation; the headers on a closed list; the client's address. Never
  the cookies.
- **The root part's copy of the session** (`WebSessions.mirror`), found again by the handle, with the same token from one
  request to the next. Without it a passkey ceremony started in one forwarded request (the database deletion) was
  refused in the next. The copy carries the web part's CSRF token and confirmation; a token a handler rotates goes back
  in the answer's head. The root part re-reads the administrator and the role from `auth.db`, and runs the same
  checks as on the port: permission, recent confirmation, CSRF, the handlers' lock.
- **A forwarded request is an HTTPS exchange** on the root part's side: the passkeys' origin depends on it, and as a plain
  exchange the database deletion's passkey was refused (origin `http://`).
- **The operations of the web part** (`/op/...`), each on a short connection of its own, never the handlers' shared one:
  the configuration (`WebConfig`, no secret, cached two seconds), the audit lines (only the administrators' actions, by
  an administrator who exists), the sign-in log's lines (only its four events, written by the root part in fail2ban's
  format, one line each), the banned addresses.
- **The files:** `database/` 0710 root:daemoxcp_web, `database/auth/` the web part's, `config/` 0750 root:daemoxcp_web with
  `web-secrets.properties` 0640 root:daemoxcp_web, the root part's secrets 0600 root.
- **Found by the service test:** the panel's own code tightened `database/` and `config/` back to 0700 at every opening
  of the database and every write of a secret, also from the console's commands. The running web part would have lost
  its sign-in database and its secrets after an `--access-code`. Now `PanelSeparation.keepPrivate` keeps the
  separation's mode when the folder belongs to the web part's group. The web part's secrets file is rewritten by any
  process of root's that writes a secret.
- **Found by the panel's own log:** on FreeBSD a new file takes its folder's group. A secret written from the Settings
  page or the console's menu left the root part's secrets and their lock root:daemoxcp_web. The mode stayed 0600, so the
  web part could not read them, but every later start set them back with a `DONE` line, and the second start of
  `upgrade-panel.sh` must have none. `PanelSeparation.rootsGroup` now gives root's group back to a file of root's created
  in `config/`. SQLite, as root, already gives its `-wal` and `-shm` files the database's owner and group.
- **Found while preparing the upgrade test:** `tools/upgrade/upgrade-panel.sh`, which the upgrade to this version
  uses, did two things that no longer work separated.
  - It looked for the panel's port on the process in the pidfile, which is now the root part, with no port.
  - It waited for "server started on port", which the root part never prints.

  It would have waited ten minutes and then stopped. It now finds the port on the web part too (`daemoxcp_web`,
  `--web-part`), and accepts either line as the end of the start. `tests/upgrade-check-log-test.sh` checks both starts.
- **One process again, said in the log:** switched off by hand (`-Ddaemoxcp.web.separation=off`, INFO), a
  `daemoxcp_web` user that is not the panel's, a jar or java it cannot read, a port below 1024, a web part that does not
  answer within 90 seconds (WARNING). Nothing is undone: root reads the web part's files anyway.
- **What remains (the limit of stage 1, as Mail's):** someone who takes over the web part can name any existing
  administrator, and gets what that administrator's role can do, root's crontab and the PHP editors included until
  stage 4. Nothing from someone not signed in reaches a process of root's. Stage 6 closes the rest.
- **Tested:**
  - `RootChannelTest` (35) and `SeparationTest` (55), new.
  - The service test on the real service, `tests/separation-service-test.sh` (37 checks), as root on the VM. It puts
    back everything it changes.
  - The real panel from Chrome on the Mac, separated: every menu page, a database deleted with the passkey, a
    confirmed change, a backup downloaded, the logout.
- **Falsified:**
  - **Eight code mutations, all caught** by the two new classes:
    - any header accepted;
    - no route check;
    - any audit action;
    - a new session copy every time;
    - the sign-in line not cleaned;
    - all the secrets in the web part's file;
    - skipping the root part's re-read of the administrator;
    - a public route left to the root part.
  - **The re-read of the administrator** in `serveForwarded` first survived. The handler's own guard (`Access.guard`)
    re-reads the administrator too and gives the same 401, so on a guarded route the two checks cover each other.
    - The re-read is the only check on a route with no check of its own, so `SeparationTest` now probes one: it refuses
      an unknown administrator and serves an existing one.
    - It also checks that every public route (14) is the web part's.
  - **Three broken jars on the real service:** `database/` tightened to 0700, no peer check on the socket, no stop of
    the web part left over. The service test catches all three. Two of its checks were strengthened after the first
    run, where only a log line caught them:
    - the socket is now probed with a complete request, both as `daemoxcp_web` and as root;
    - after the root part is killed, the web part must be a new process.

### 3.7 Stage 2 in detail (27/11)

**What moved: the pages.** 23 of the 24 page routes are drawn by the web part (`SSLWebServer.WEB_PART_PAGES`).
- **Every one of them was a copy of the same handler** (cookie, session, the page from `admin_pages/` or from the jar,
  the drawing), about 70 to 100 lines each.
  - None starts a command or writes a file. Their data comes from their APIs, which stay the root part's.
  - Now they are all `SimplePage`, with their text from `PanelContent`. The 18 copies are gone.
  - The old copies also lacked the security headers, `Cache-Control: no-store` and the charset (r15). `SimplePage`
    sets them.
- **What the web part needed to draw them, without the panel's database:**
  - the cookie's name: `PageRenderer.validSession`, from `WebConfig`;
  - the installed services for the menu: `WebConfig.installedServices()`. They come from the configuration row, in the
    web part from the root part over `/op/web-config`. One read instead of four.
- **The effect:** a page view no longer reaches root. Only the actions (the APIs) are forwarded, and the root part
  checks them as before.

**What stayed the root part's, and why:**
- **`/mod_vhost`.** It reads the site's nginx file and its certificate files, which are root's.
- **Cloudflare.** Its accounts and tokens are in the root part's database, encrypted with the data key. The sites'
  code, which runs as root, uses them for the DNS records of a site. In the web part, someone who took it over would
  get the tokens of every domain's DNS.
- **The report's settings.** The root part reads them to send the report. Moving them would mean the web part writing
  the root part's database.

**Found while testing it: a stuck root part held the whole web part.**
- **Measured on the VM:** with the root part stopped by `SIGSTOP`, its socket still accepts. Every request of the web
  part then waited for it, the sign-in page and `/health` included: no answer in 15 seconds.
  - The web part reads its configuration from the root part, through a cache of two seconds. The request that
    refreshed it waited with no deadline, and held the cache's lock.
  - So the promise "the web part keeps serving its sign-in" held only for a root part that is gone, not one that is
    stuck.
- **Now:**
  - an operation of the web part gives up after 10 seconds (`RootChannel.operationSeconds`);
  - the configuration and the banned addresses are refreshed beside the requests, which keep the last values
    meanwhile. Only the first values are waited for, once, at the web part's start (the banned list too,
    `BannedAddresses.preload`). The service test found the first version waiting again at every refresh after a
    first list with no answer;
  - the log says when the root part stops answering and when it answers again, not once per request.

**Tested:**
- **`RootChannelTest` (42):** an operation gives up at its deadline; the configuration keeps the last values, at once,
  while the root part is stuck, and takes the new ones when it answers again; with no values yet it waits up to the
  deadline, once: the next requests do not wait again.
- **`SeparationTest` (64):**
  - every page route in one of the two lists, and every name in the web part's list a page route;
  - every web-part page drawn with no panel database, with the session's token, never cached;
  - the menu from the services the root part says are installed;
  - no session sends back to the sign-in;
  - `/op/web-config` carries the installed services from the panel's configuration;
  - the banned addresses answered at once, as they were, while the root part is stuck, also when it was stuck before
    the first list.
- **Falsified:** nine mutations, all caught, and the two checks of "once" fail on the code before them:
  - a page left out of the list;
  - `/mod_vhost` given to the web part;
  - the session read through the panel's database;
  - an empty menu;
  - no installed services in the configuration;
  - no `no-store`;
  - an operation with no deadline;
  - the configuration refreshed inside the request;
  - the banned addresses refreshed inside the request.
- **The service test, section 8b:** the root part stopped with `SIGSTOP` right after a restart. `/health` and (with
  `HOST=`) the sign-in page must answer at once, also past an operation's deadline. The log must say once that the root
  part stopped answering, and that it answered again. It fails on builds 261 and 262.
- **In Chrome:** signed in, with the root part frozen, all 18 pages of the menu come from the web part at once, with
  their menu, while an action waits for the root part. The same check fails on build 258, where every page waits.

### 3.8 Stage 3 in detail (27/11)

**`SafeNames`** (`security/SafeNames.java`), as Mail's:
- **the shapes the panel gives its names:** sites, site users, MySQL users and databases, packages, services, host
  names, file names, absolute paths;
- **never a leading `-`:** a name after a command never becomes one of its options;
- **`under()`**, a path that stays in its folder, and **`fileIn()`**, a file of a folder, not a link;
- `VirtualHost.acceptableName` and `SiteUser.validUserName` now use it: one rule.

**Where root used a stored name with no check** (an inventory of every read into a command, path, configuration or SQL,
each point verified):
- **The SQL import.** The saved MySQL user and database went into `sh -c` as root.
  - Measured with a planted row: a user saved as `x;touch ...` ran the command.
  - The file to import could be any file root reads; its lines would show in the errors of the log.
  - Now both names have to have the panel's shape, and the file must be one of `sql_imports`, not a link.
- **The virtual hosts' checker, SSL diagnostics and SSL permissions' fix.** They took the domain from the folder's file
  names and put it into `sh -c` (single quotes only), into nginx's configuration and into paths. Now they use
  `VirtualHost.inventory()`, which also no longer follows a link.
- **The regeneration of a site.** The names of `server_name` went back into the configuration as text; now one by one,
  host names only. The old code removed the domain as a piece of text, also from inside the other names: `a.com.au`
  became `.au` and `www.a.com` became `www.`. The PHP socket goes back only as a path: falling back to the shared one
  would undo the isolation, so in that case nothing changes.
- **A site's user from `/etc/passwd`** (pool path, `chown`, `chroot`): only a name the panel gives, in `siteUserOf`.
- **`my.cnf`'s `datadir` and `log-error`.** `my.cnf` is written by the MySQL page, and `datadir` went into `du`,
  `find`, `cp`, `mkdir` and `chown` through `sh -c`. It must now be an absolute path; otherwise the 8.4 upgrade's checks
  block and the rollback stops.
- **Smaller ones:**
  - the panel's name into openssl's subject (a `/` added fields);
  - the report's certificate read as a path;
  - Kafka's topic names before a deletion;
  - MySQL users from `mysql.user` into `ALTER USER` (only `'` was doubled);
  - package names that could start with `-`;
  - the upgrade's service names and update server;
  - the IPv6 state file into `ifconfig` and `rc.conf`;
  - `pf_enable` written back.

**Found along the way, from the page, fixed here because they are of the same kind:**
- the `my.cnf` backup to restore (`../` copied any file over `my.cnf`);
- the cache API's domain (`../` reached any `.conf`);
- the SQL export's database (into a path and `mysqldump`'s arguments);
- **MySQL's slow log**, in `/var/db/mysql` (`mysql`'s folder), read and emptied as root through a link or a hard link:
  now as `mysql` (`chroot -u`), as stage 0 does with the sites;
- **three changes of state without the CSRF token:** the SQL import's start and cancel, and the SSL permissions' fix
  (r14: SameSite alone is never enough).

**Seen and left, with the reason:**
- **Kafka:**
  - the connector configuration restored from root's own backup goes to Connect, which runs as `kafka`;
  - the JAAS options round-trip through `rc.conf`;
  - Kafka's passwords are generated.
- **The MySQL root password in the install script's temporary file:** it comes from the secrets file, checked when it is
  set.
- **"Run now" of root's crontab:** it runs root's own lines by design. Stage 4 makes that crontab read-only.

**Tested:**
- **`SafeNamesTest` (27):** each shape accepts the panel's names and refuses 26 texts a shell, a path or a configuration
  reads in a special way; `under()` and `fileIn()` on real files and links.
- **`StoredNamesTest` (21):** names planted where the root part reads them:
  - the vhosts' folder with hostile names and a link;
  - a `passwd` with `../evil` and the comment of a site;
  - the panel's name with `/` and `,`;
  - a `server_name` with `$(id)`;
  - a MySQL user `x;touch ...`, with a marker file;
  - a file outside the imports;
  - the three missing tokens;
  - the slow log made a link to a file of root's.
- **Falsified:** 13 mutations, all caught. Without the check on the import's names, the planted command ran.
- **In Chrome on the real panel:**
  - the checker, the diagnostics and the SSL fix, with and without the token;
  - the cache with `../`;
  - a site regenerated, which keeps its names and answers;
  - a real SQL import from the folder, and a file of root's refused;
  - the slow log read and emptied.

### 3.9 Stage 4 in detail (27/11)

**`RootGate`** (`webserver/RootGate.java`), as Mail's. The root part checks every forwarded request before any handler,
after the route's own check and before it reads the administrator again:
- **The routes:** the 49 that stay the root part's, each with the methods its handler uses. A route that is not on
  the list is refused, and so is a method its handler does not use. A test compares the list with the routes the root
  part serves, in both directions.
- **The general shape** of every value of the query and of the JSON body:
  - field names of letters, digits, `_` and `.` (the PHP page sends php.ini's directives as keys);
  - no control character except the line ends and the tab;
  - at most 1 MB per value, 4 levels, 2000 items;
  - a query that is not well encoded is refused.
- **The strict shape** of the parameters that go into a command, a path or a configuration of root's:
  - sites, host names, packages, databases, MySQL users, host and port;
  - the signatures of the plans, FreeBSD's target version, Kafka's topics and connectors;
  - jobs, versions and sessions;
  - file names;
  - PEM certificates and keys.

  Each name was measured on every handler and has one meaning in every root route, with one exception found by the
  test: the passkey that a database's deletion carries has a `signature` of its own (base64url, not a plan's 16 hex).
  The gate would have refused every deletion. The passkey now has its own shape: base64url texts only, no strict names
  inside.
- **The file manager's contents and names** are the site's: any character but NUL, up to what the socket carries.
  Those operations already run as the site's user (stage 0).
- **The refusal** is a 400 with the text in the administrator's language. The log line names the field, never the
  value.

**Root's crontab, read-only** (decision 3 (a)). `CronManagement.READ_ONLY` is checked first in every change:
- adding, changing, turning off and on, deleting a job;
- the variables, the whole text, restoring an old version;
- "run now".

The same holds for every other account with uid 0, whatever its name: FreeBSD ships `toor`, cron runs its lines as root,
and the cron page offered it for new jobs (seen in Chrome on the VM). The web part's own user, `daemoxcp_web`, is
read-only too: its lines would run as the user that holds the sign-in's database, so a role that may change cron jobs
but not administrators could make itself one. The page shows these crontabs with a "read-only" mark and no buttons that change them, and never offers them for a new job. Their versions and their history can still
be read. The crontabs of the sites, of `www` and of people stay editable.

**`php.ini` and the shared pool, checked** (decision 4 (a)). `PhpConfigGuard` reads the text as PHP does: comments,
quotes, a comment after a value, upper case, Windows line ends. It refuses, with the line's number and the reason:
- **in `php.ini`:**
  - `extension` and `zend_extension` with a path, or not among the installed ones (read from PHP's folders, never by
    running `php`, which would load what the file names);
  - `extension_dir`;
  - `opcache.preload` and its user;
  - `error_log`, `opcache.error_log` and `mail.log` outside `/var/log` (`syslog` allowed).
- **in the pool:**
  - `include`, `prefix` and a `[global]` section;
  - a `user` or `group` other than `www`;
  - a socket outside `/var/run`;
  - the logs outside `/var/log`;
  - an extension or a preload as `php_value` or `php_admin_value`.

The same check runs when an old copy is restored, before anything is written. The text editor stays, and every other
line is PHP's own settings.

**28/11/2026: the check made strict.** Reading the text "as PHP does" was not enough: three texts it accepted were read
otherwise by PHP, and on the VM each made the root master load a site's library or write a file (PHP 8.4 sources,
`Zend/zend_ini_scanner.l` and `sapi/fpm/fpm/fpm_conf.c`): a lone `\r` ends a line for PHP, a directive may follow a
section's `]` on the same line, and the pool's `[global] ; comment` was skipped. Now a line holds printable ASCII and
tabs only (`\r` only in `\r\n`), a line starting with `[` is a section and nothing else, and every value the guard
looks at must be plain (one word or one quoted text, no `$`, no joined texts). Also refused: `ffi.preload`, `browscap`
and `opcache.blacklist_filename` (read by root at the start), a socket other than `/var/run/php-fpm*.sock` (the master
removes what is at the path), `listen.owner`/`listen.group`/`listen.acl_*` other than `www`, a `listen.mode` with
rights for others, `pm.status_listen` like `listen`, and a `php_value[...]` whose name is not plain. The page's own
`php -v`, `php -m`, `php -i` and OPcache script run as `nobody` (`PhpCli`), never as root; "reset OPcache" reloads
PHP-FPM, which is what empties its cache.

**Found along the way, fixed here because they are of the same kind:**
- **FreeBSD's version jump.** The preparation put the target into the boot environment's name, through `sh -c`, after
  only a `find()` of `^N.N`: `15.1;id` passed. Now the page's value must be N.N, in the route, in the preparation and
  in the state it saves.
- **Cancelling MySQL's Let's Encrypt** took any session id into a path. Now only 32 hex.
- **MySQL's imported certificates** were checked by their first line only. Now every block must be a PEM block.
- **The root part's refusals in the console's language.** The handlers take the request's language from a cookie that
  the root part sets once the session is mirrored. The gate's 400, the 404 and the 401 come before it, so they came out
  in the console's language. Measured in Chrome: an English request got the refusal in Italian.
- **The panel's question window (shared by every page) answered "no" by itself.** Bootstrap fires a window's "hidden"
  only when its backdrop has faded, after the window. A question asked in between took that event as its own "Cancel":
  the window stayed open, and "Yes, go ahead" did nothing. Measured in Chrome: two saves of the PHP page one after the
  other. Now the panel asks one question at a time; a new one waits for the previous one to be fully closed.

**Tested:**
- **`RootGateTest` (31):**
  - the list compared with the routes;
  - the requests the pages really send pass: a php.ini of 100 KB with tabs and Windows line ends, the quick parameters
    with dots, a site's file of 2 MB with control characters, a database deleted with its passkey, a connector with a
    password of any character, a cron job, a site with a certificate chain, the signatures, the files that come back
    from their lists, MySQL's certificates;
  - the general shape refused in all its forms;
  - 27 values without their shape, each with its route's method;
  - PEM blocks;
  - FreeBSD's target version.
- **`PhpConfigGuardTest` (24):** the VM's own files pass; each rule refuses with its line's number; the installed
  extensions read from a folder with a link and a stray file.
- **`CronManagementTest` (117):** every change of root's crontab refused (403), and of `toor`'s too; nothing installed
  or run; `daemoxcp_web` refused; the list marks those three and only them, each with its reason; another user's crontab
  still changes.
- **`SeparationTest` (68):** on the real socket, a forwarded `site=../x` and a wrong method get 400 and the handler never
  runs. The refusal is in the request's language: English, and Italian with the console in English. Both checks fail
  on the build before the fix.
- **The layout browser test:** a question asked while the previous one closes, two questions at once, a name to write.
  The first two fail on the pages before the fix.
- **Falsified: 48 mutations, all caught, on the final build.** Each mutation removes one check:
  - the gate itself, and the language of its refusal;
  - each part of the gate's shape;
  - the passkey's shape;
  - the target version;
  - root's crontab, action by action;
  - the uid-0 rule and the web part's user;
  - the marks and the reasons in the list;
  - each rule of `PhpConfigGuard`, and its reading of comments, quotes and upper case.
- **In Chrome on the real panel, separated on the VM:**
  - the gate: its refusals in the request's language, no boot environment made for `15.1;id`, the log without the
    values;
  - the PHP page: `extension=/tmp/evil.so`, `extension_dir`, `user = root` and `include` refused with their line
    number, the files untouched; a normal save, then the original back byte for byte; a planted backup not restored;
  - the cron page: root's and `toor`'s crontabs read-only and never offered, and neither is `daemoxcp_web`; refused
    through the API;
  - stage 3's flows again, now through the gate: a database deleted with its passkey, a real SQL import, a site
    regenerated;
  - the 18 menu pages; the pages with the root part frozen.
- **The cron page's browser test** (`CronTestServer`): root's job cannot be run, in Italian and in English.

### 3.10 Stage 5 in detail (27/11)

**What the web part starts, measured.** DTrace on the VM recorded every program started as `daemoxcp_web` through a
restart and every Chrome flow (82 checks):
- of its own code, only `route -n get -inet default` and `-inet6 default`, at its start (`Outbound`: IPv6 first on a
  server without IPv4);
- `uname -o` once, at the first sign-in. The flight recorder's `jdk.ProcessStart` event gave its stack: the SQLite
  driver, which runs it when it loads its native library, to tell Android apart. It is library code, and it only
  reads;
- the `test -r` and `test -x` lines are the root part checking, as `daemoxcp_web`, that the web part can read its
  files: they are started by the root part.

**So the web part runs no system command.**
- The root part hands it its IPv4 or IPv6 choice on its command line (`-Ddaemoxcp.web.outbound`, with Java's own
  property when it is set), and the web part asks `route` nothing.
- In the web part `Shell` refuses every command before it starts. The log names the program only, never the
  arguments, which can be secret.
- The web part's start line says so ("no system commands").

**Every process of the panel starts in `Shell`.** The panel started 122 processes directly (`ProcessBuilder.start`,
`Runtime.exec`), 102 of them in `SSLWebServer`, so a check inside `Shell` alone would not have seen them.
- The compiler found them (attributed, so a thread's `start()` is not counted), and they were rewritten as
  `Shell.start(...)`, by a tool and not by text.
- `ProcessStartsTest` reads the sources with the compiler and fails on any process start outside `Shell.start` and
  `Shell.startPipeline`, method references included.

**Nothing outside the list is forwarded.** The web part runs `RootGate` before the socket: a request without its shape
gets the same 400 and never reaches the root part. The root part checks it again, as it trusts no web part. The
forwarding's own answers (400, 413, 503) now carry the panel's security headers, as the 401 did.

**Tested:**
- **`ProcessStartsTest` (11):**
  - the reading of the sources finds every kind of start in planted sources, and not a thread's;
  - the panel's sources have only Shell's two;
  - in the web part every way to start a command is refused, nothing runs, the arguments are not in the message;
  - the root part's choice taken with no command, and handed on.
- **`SeparationTest` (74):**
  - the web part's command line carries the choice before the jar;
  - with no root part behind the socket, a request of the list goes on (503), while `site=../x` and a wrong method
    get 400 from the web part.
- **Falsified: 12 mutations, all caught**, among them a direct `pb.start()` and a `Runtime.exec` put back into the
  sources.
- **The service test** (`tests/separation-service-test.sh`, 45 checks):
  - the web part's start line;
  - the choice on its command line;
  - no child process.
- **On the VM after the upgrade, with DTrace again:** through a restart and every Chrome flow (82 checks), the web
  part started only the SQLite driver's `uname -o`; the gate's refusals are in the web part's log, none at the root
  part.

### 3.11 Stage 6 in detail (27/11)

**What changed, and why.** Until stage 5 the sessions lived in the web part's memory and the sign-in's database was the
web part's: it checked the passkeys and the codes and wrote the administrators. The root part copied what the web part
told it with every request (the administrator, the CSRF token, the time of the last confirmation). Whoever took the
web part over could have written themselves an administrator and claimed any session or confirmation. The owner chose
the way of Mail's A on 27/11 (the alternative, a pre-check of the passkey in the web part, was offered and not taken).

**The sign-in is the root part's**
- Moved to the root part:
  - the sign-in with a passkey, by email code and by the console's code;
  - the logout and the language;
  - the account, the email change and the passkeys;
  - the confirmation (step-up);
  - the theme;
  - the administrators.
- The pre-sign-in tokens, the passkey challenges and the codes are the root part's own. The sign-in page asks it for
  its token (`/op/pre-login-token`, one second at most).
- The web part forwards the sign-in's routes with no session; they are the only public routes the root part serves
  (a test checks the list). It lets back only the session's and the language's cookies, and only on the sign-in, the
  logout and the language.
- The sign-in, its failures and the audit lines are written by the root part. The web part's operations for them
  (`/op/audit`, `/op/auth-log`) are gone.

**The sessions are the root part's**
- The socket carries the browser's session token, and nothing about who signed in. The root part checks the token
  itself before any handler: none, a token of no session, another browser, an administrator who is gone, all 401.
- The confirmation is the root part's own session's.
- The web part asks about a session (`/op/session`, `SessionView`): who, the role's permissions, the CSRF token, the
  saved language, never more. It remembers the answer for 5 seconds and asks again beside the request. With the root
  part stuck, a session it confirmed in the last two minutes still gets the pages, which carry no data. A logout
  forgets it at once.

**The web part has no sign-in data**
- `database/` and `database/auth/` are root's again at every start (0700, the files 0600); an installation of stage 5
  is given back by that start, measured with `upgrade-panel.sh` on the VM.
- The web part's secrets file has the TLS key only: no sign-in key, no SMTP password.
- In the web part `AuthDatabase` refuses to open.

**The closed list (RootGate)**
- The moved routes, with their methods.
- `credential` with a passkey's shape, as `passkeyCredential`.
- In `/api/admins`, `username` with an administrator's shape (a leading `-` is a valid one) instead of a MySQL user's.

**Found along the way, fixed here**
- **The exchange's attributes are the route's.** In the JDK's HTTP server `HttpExchange.setAttribute` writes into its
  HttpContext, shared by every request to that route. The session read once per request was kept there, and every
  later request to `/home` got the first session's CSRF token and administrator until a restart. Chrome showed the
  same token for two sign-ins.
  - The pages carry no data and the root part checks every API's own session, so nothing else leaked.
  - `ExchangeScope` keeps per-request values beside the exchange, and `Access`'s action uses it too.
- **One CSRF token per session (r14).** Thirteen handlers made a new token at every call, reads included. With a
  page's parallel calls the page kept the last answer's token and the root part the last one it made. Before, the
  root part's copy of the session took the web part's token back at every request, which hid it. The rotation is
  gone, method included.
- **fail2ban's log lost the panel's own lines since stage 1b.** The filter meant for what the web part sent also
  dropped `SETUP`, which makes the file exist before fail2ban's jail starts, and `PANEL_START`. On a clean install the
  jail would have stayed dead. The VM's last `PANEL_START` was the morning's.
- Expired sessions were never removed; now at every new one, since they live as long as the root part.

**What remains, by design:** whoever takes the web part over while an administrator is signed in sees that one's
cookie and can act as them, within their role. It is the limit of 3.3, the same as Mail's: it stays as long as the
browser talks to the web part.

**Tested:**
- **`SessionViewTest` (17):**
  - the root part's answer;
  - the 5 seconds and the two minutes with the root part stuck;
  - the logout, and another browser;
  - the cookies allowed back;
  - the sign-in database refused in the web part;
  - two sessions on the JDK's real server, which with the attributes answered "Anna" four times.
- **`SeparationTest` (80):**
  - the root part's sessions and its answer to the web part;
  - the root part refusing the token itself, before any handler;
  - the only public routes being the sign-in's;
  - the permission and the confirmation in the root part's own session;
  - the operations;
  - the files of stage 6, and an installation of stage 5 given back;
  - the web part's secrets;
  - the pages and the forwarding asking the root part.
- **`RootChannelTest` (43), `RootGateTest` (37), `Fail2banTest`** (the panel's own lines).
- **The sign-in tests in one process** (`AuthRoutesTest` 56, `LoginSecurityTest` 79, `RolesTest` 87, `SignInKeyTest`
  38, `AuthDatabaseTest` 27): unchanged, as there the sessions are local.
- **Falsified: 19 mutations, all caught again on the final code**, the attributes' cache put back included (with it,
  the real server answered "Anna" four times). Two survived at first and showed two weak checks:
  - the root part's token check is doubled by the handler's (now a page without a session must get the root part's
    401, not the handler's 302);
  - a role without the permission got 403 from the confirmation too (now the answer must say "forbidden").
- **The service test** (45): the files and the secrets of stage 6; the sign-in page with the root part stuck.
- **The upgrade with `upgrade-panel.sh`, build by build from 281 (stage 5) to 287:** the first start gives
  `database/` and `auth.db` back to root and rewrites the web part's secrets; then a silent second start.
- **In Chrome, on the real panel separated on the VM (build 287):**
  - stage 6 (18): a passkey sign-in decided by the root part, with its line in fail2ban's log; the session's cookie,
    HttpOnly, Secure and Strict; the account, the language and the theme served by the root part, with no other
    cookie; the logout, after which the old token works nowhere; a wrong console code in fail2ban's log; the right
    code signs in;
  - the separation flows (11): a database deleted with the passkey, a confirmed change, a downloaded backup;
  - stage 5 (29) and stage 3 (19), now through the new sign-in;
  - the 18 menu pages, and the pages with the root part frozen (5).
- **The whole suite on the VM, on the final code:** 64 classes; the 52 generated pages (syntax and structure); the
  nine browser tests of the pages; the cron page (41) and the sign-in end to end (32). All green, and the real files
  and pf's rules the same before and after.

### 3.12 After a reboot (01/12/2026): the panel did not come back

Found by the reboots of PHP-JAILS.md stage 3's proof on the VM: at one start of the 843 in the VM's log (a boot), the root part prepared the
separation (java found), then, moments later, found no java to start the web part with, and a NullPointerException
ended the whole panel; it was not running after the reboot. `javaPath()` asked the kernel for the process's path
(`ProcessHandle...command()`, FreeBSD's `kern.proc.pathname`), which came back empty on the second call. Now:
- java is the JVM's own `java.home/bin/java` first, which the JVM always knows; the kernel's path only after;
- the start uses the java and the jar the preparation found, not a second lookup;
- an error of the start's own is a reason like the others: the web part is stopped and the panel goes on in one
  process, said in its log, instead of ending.

`SeparationTest` checks the three (java found with no path from the kernel, the fallback, none at all) and reads the
start's handling in the sources; the two faults (java from the kernel only, the error left to end the panel) are each
caught. Then two reboots of the VM in a row with the fix: the panel back each time, separated.

## 4. How it is tested, before any production server

The owner asked for this on 26/11: as close to perfect as possible, with complete, careful tests on the VM, before
touching production or upgrading the old panel.

**For every stage, on the VM:**
- **The full web pipeline:**
  - the 53 suite classes;
  - the real files and the pf rules the same before and after;
  - the 52 generated pages;
  - the 9 browser tests.
- **New tests for the stage:**
  - the socket's format;
  - what reaches the root part (never a cookie or a token);
  - forged requests on the socket: another user, a revoked session, a role without the permission, a route outside
    the list;
  - the permissions of every file.
- **A script on the real service:**
  - who runs and who listens (`ps`, `sockstat`);
  - what `daemoxcp_web` can and cannot read;
  - the sign-in with a passkey and with a code;
  - every page;
  - a second start that does nothing.
- **Planted faults:**
  - the user taken by someone else;
  - the jar unreadable;
  - the web part dying at every start;
  - the root part killed with `-9`;
  - the port below 1024;
  - a link in a site's folder at every file manager action (stage 0).
  - Each check must fail on a fault before it is trusted.
- **The upgrade from today's `main`** with `tools/upgrade`, then the way back.
- **In Chrome on the Mac:** every page of the menu as every role, with no 5xx answers and no script errors.
- **The VM put back** to the same inventory after every test on the real service.

**Production comes last.** Only when all the stages are done, and only with the owner's go.

## 5. Decisions for the owner (taken on 26/11: 1 D, 2 `daemoxcp_web`, 3 (a), 4 (a))

1. **Architecture.**
   - **D:** a resident root part in the same jar, as Mail. Recommended.
   - **C:** a helper run with `doas` for every operation. `doas` is a package and a setuid binary more, and it costs
     a JVM per operation.
2. **The system user's name.** `daemoxcp_web`, the same as the service. The panel has no MySQL user of that name.
3. **Root's crontab.**
   - **(a)** Read-only in the panel; the crontabs of sites, `www` and people stay editable. Recommended: every line
     of root's crontab is a root command for whoever holds the web part.
   - **(b)** Editable, with a passkey confirmation checked by the root part (needs stage 6).
   - **(c)** As today.
4. **The `php.ini` and pool file editors.**
   - **(a)** Keep the text editor; the root part refuses the lines that make the master load or open something.
     These are: `extension` and `zend_extension` with a path, or not among the installed ones; `extension_dir`;
     `include`; log paths outside their usual places; `user` and `group` of the pool. Recommended.
   - **(b)** A form of settings only.
   - **(c)** As today.

Stage 0 needs no decision: it fixes a measured defect and changes nothing the administrator sees, except that
deleting a link no longer deletes what it points to.

Created by Pietro Giuseppe D'Amico.
