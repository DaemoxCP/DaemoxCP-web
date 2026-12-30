# Upgrading the panel

**English** · [Italiano](README.it.md)

Written: 26 November 2026 · Last changed: 29 December 2026

How to replace the panel running on a server with a newer release, and how to go back. One program does it all,
`daemoxcp-web-update.sh` (in the repository: `src/main/resources/upgrade/`; on the release page, next to the jar):

- `upgrade` puts the new jar in place, stops at the first sign that something is wrong, and then goes back by itself
  to the panel from before;
- `rollback` puts the panel from before back (its data and its jar), with the sites up;
- `rollback --full` puts the whole system back as it was before the update, without losing what the sites wrote in
  their files and in MySQL in the meantime (Kafka's topics go back to that moment);
- `status` says where the last update is, or how it ended;
- `check` says whether a release is newer than the running panel, and whether its signature is valid.

The two scripts of this folder, `upgrade-panel.sh` and `rollback-panel.sh`, stay for whoever calls them by their old
names: they call the program (next to them, in the repository, or in `/usr/local/sbin`).

The sites keep working for the whole update: only the panel stops while it restarts. An update restarts the panel,
so everyone signs in to it again. Some versions also reload nginx, PHP or MySQL while they start, and a site may not
answer for an instant.

## From the panel

When a newer version is out, the panel's **Updates** page shows the button **Install version X** (only to whoever
manages the system, after confirming who they are). Pressed and confirmed, the panel downloads the four files of the
release (its work part does, into `/var/db/daemoxcp-web/update-files`: root never downloads), then starts this same
program as root, `daemoxcp-web-update upgrade --source /var/db/daemoxcp-web/update-files --version X`, which checks
their signature and does everything described below. The page shows the steps while they run, says when the panel
is restarting, offers to sign in again when it is back, and then shows how the update ended, with the command for the
way back when there is one. The record of what happened is the same as from the terminal. At its next start the work
part takes the downloaded files out of that folder again: the program had already copied them.

The button is not there, and the page says why, while something would be cut half way: a job of the panel running
(an SQL import, a site being made, a certificate, a package job...), a restart of the server scheduled, a FreeBSD
version jump half done, the panel's work part not running, another update running. The panel installs the program
at every start as `/usr/local/sbin/daemoxcp-web-update`; a panel older than the button has neither, and its first
update runs from the terminal, as below.

## What you need

The program checks all of this before it changes anything, and stops if something is missing:

- a server installed as the main [README](../../README.md) describes, with the panel running as the service
  `daemoxcp_web` (or `webpanel`, the panel under its earlier name: [From FreeBSD Web Panel](#from-freebsd-web-panel));
- FreeBSD on ZFS boot environments (`bectl check` must succeed), with at least 1 GiB free in the pool;
- the panel's folder (`/home/panel`, with the sites) on a dataset of its own, outside the boot environments, as on a
  standard FreeBSD installation (`zroot/home`);
- no `pkg` or `freebsd-update` running at the same time, and no FreeBSD version jump half done;
- a root shell on the server.

## 1. The files

- **From a release**: download the four files of the
  [release](https://github.com/DaemoxCP/DaemoxCP-web/releases): `daemoxcp-web.jar`, `daemoxcp-web-release.txt` (the
  product, the version, the build, the commit and the jar's SHA-256), `daemoxcp-web-release.txt.sig` (its signature)
  and `daemoxcp-web-update.sh`. The program installs the jar only if the signature is the project's (its public key is
  written in the program), the version is newer than the running one and the jar's SHA-256 is the signed one.
- **Built by you**: on any computer with Java 25 and Maven, from the repository at the commit you want:

  ```bash
  tools/build-jar.sh
  ```

  It writes `target/daemoxcp-web.jar`, with the build number and the commit inside, and prints the jar's SHA-256.
  Take the SHA-256 on the computer where you built it, not on the server. The program is
  `src/main/resources/upgrade/daemoxcp-web-update.sh` of the same commit.

On the server:

```bash
install -d -m 700 /root/panel-upgrade
```

From your computer, in the folder where the files are:

```bash
scp daemoxcp-web.jar daemoxcp-web-release.txt daemoxcp-web-release.txt.sig daemoxcp-web-update.sh root@203.0.113.10:/root/panel-upgrade/
```

(With a jar of your own: the jar and `src/main/resources/upgrade/daemoxcp-web-update.sh`.)

## 2. The update

As root, with the files of a release:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh upgrade --source /root/panel-upgrade
```

With a jar of your own, and the SHA-256 from step 1:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh upgrade --jar /root/panel-upgrade/daemoxcp-web.jar --sha256 <SHA-256>
```

It takes a few minutes. What it does, in order:

| Step | What it does | It stops if |
|---|---|---|
| 1 | the checks | it is not run as root, or not on FreeBSD; the signature is not the project's, the release is not newer, or the jar's SHA-256 is not the signed (or the expected) one; the jar is not an intact archive; the panel is not running as a service; this jar is already running; there is no ZFS boot environment, or less than 1 GiB free; the panel's folder is inside the boot environment; a `pkg` or `freebsd-update` is running, or a version jump is half done; another update is running |
| 2 | the snapshot of the server's state: the services turned on in `rc.conf`, MySQL, the listening ports, `nginx -t`, `php-fpm -t`, every PHP jail and the PHP-FPM inside it, fail2ban, the panel on its port, every site at each of its names (a site that does not answer is asked three times), the locked packages, and the list of the PHP jails | something is already down, failing or not answering: fix that first |
| 3 | stops the panel and its two parts, creates the boot environment `before-daemoxcp-web-update-<date>`, copies the panel's own data and the running jar | the panel does not stop, or `bectl` or the copy fails: it starts the previous panel again |
| 4 | puts the new jar in place and starts it, waits for the work the start does in threads of its own after it (the PHP jails', the sites' MySQL users, Kafka's: the log says `the work at start is over`), then reads the start in the three logs: the root part's (`panel.log`), the web part's (`panel-web.log`) and the work part's (`panel-work.log`) | the panel stops while starting, the start and its work do not finish within 15 minutes, or any of the three logs has a warning, an error or an exception |
| 5 | compares the state with the snapshot | a line changed (a site is asked three times before its answer counts as changed), or a package that was locked is not any more (newly locked packages are only listed) |
| 6 | restarts the panel, and waits for its work in threads as in step 4 | a log of the second start has a migration or a warning: a second start must have nothing left to do |
| 7 | compares the state with the snapshot again, then removes its own copies older than the newest three | as in step 5 |

A warning that the panel of before wrote too at its last start, in the same words, is a state of your server and stops
nothing: the program did not make it, and going back would not take it away.

The panel's own data is what the panel keeps in its folder: `database`, `config` (its secrets), `configurations_files`
(the virtual hosts and MySQL's certificates), `admin_pages`, `install_scripts`, and the work part's `work` (its
database) and `work-config` (its secrets file). The sites, `sql_imports`, `sql_exports` and `websites_backups` are the
customers': the program never copies them, and no way back touches them.

The first start of a new version may run its migrations: the changes that bring an existing server in line with the
new version. The program lists them. They must all succeed, and the second start must find nothing left to do.

At the end it prints `DONE`, and what it leaves for the way back.

### The record of the update

Everything the program sees goes into a folder next to the panel's, `/home/daemoxcp-web-update-<date>/` (the date is
in UTC, and the program prints the folder's name when it begins). `/home` is outside the boot environments, so the
folder stays even after going back. It holds:

- `summary.txt`: the jars before and after, the boot environment, where MySQL keeps its data, the outcome and the
  migrations;
- the snapshot and the state after each start, with their differences, and the list of the PHP jails;
- the three logs of each start, and the migrations it ran;
- the copy of the panel's data (`panel-data.tar`) and the previous jar.

The folder holds the panel's secrets too (inside `panel-data.tar`): it is readable only by root. The program keeps
the newest three of these folders and of its boot environments, and removes older ones after an update that ended
well.

The last state is in `/var/log/daemoxcp-web/panel-update.status`, also outside the boot environments:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh status
```

To read a log again with the same rules as the program:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh --check-log /home/daemoxcp-web-update-<date>/first-start-web.log first
```

(`second` for the second start). It ends with `outcome: go` or `outcome: STOPPED`.

### If it stops

It prints `STOPPED`, the step and the reason:

- **in steps 1 to 3** the jar was not changed and there is nothing to put back: if the panel was stopped, the
  program starts it again;
- **from step 4 on** it goes back by itself to the panel from before (its data and its jar, then its start), and
  prints `BACK` and why. The boot environment stays, for the full way back.

## From FreeBSD Web Panel

DaemoxCP Web was called FreeBSD Web Panel until November 2026. A server that still runs it (the service `webpanel`,
the jar `/home/panel/freebsd_web_panel-1.jar`, the log `/var/db/webpanel/pannello.log`) moves to DaemoxCP Web with
the same `upgrade` as above, from the same four files. Never with `install`: on such a server it refuses, because a
second panel beside the running one would rename the first one's files under it.

- **It must run as a service.** If it runs from its terminal menu, install the service first, from its *Server*
  page (*Panel autostart*), then `service webpanel start`.
- **Its version.** FreeBSD Web Panel has no version of DaemoxCP Web's: every release is newer, and the program calls
  it `FreeBSD Web Panel 1`.
- **Its new names.** The new jar takes the place of the old one, so that the old start script starts it. At that
  first start the new panel gives itself its names: `/var/db/webpanel` becomes `/var/db/daemoxcp-web` (the log
  `panel.log`), the start script `webpanel` becomes `daemoxcp_web` with its `rc.conf` variables, the jar
  `/home/panel/daemoxcp-web.jar`. The program follows them while the panel starts, and says so; from then on it
  speaks of the service `daemoxcp_web`. That first start runs with the panel's files private (`umask 077`), as the
  new start script runs every start after it.
- **Its migrations.** The first start brings a server of FreeBSD Web Panel in line with DaemoxCP Web: the list is
  long, and the program prints it. They must all succeed, and the second start must find nothing left to do, as for
  every update.
- **MySQL from outside closes.** FreeBSD Web Panel's installer wrote `bind-address = 0.0.0.0` under a `# Network`
  line: MySQL answered on every IPv4 address. The first start turns exactly those two lines into `127.0.0.1`, as
  DaemoxCP Web installs it, and restarts MySQL once (it also turns off the X protocol and lets SQL read and write no
  file, settings MySQL reads only when it starts): for those seconds (11 on a test copy of a real server, 20/12/2026)
  the sites cannot reach their databases; `check` and `upgrade` say so before anything changes. If programs on other
  machines use this MySQL, choose on the MySQL page who reaches it from outside, right after the update. A
  `bind-address` written in any other way is a choice, and it stays.
- **PHP-FPM lets requests end at a reload.** PHP-FPM's package ends every request in flight when it reloads
  (`process_control_timeout = 0`), and each site's isolation reloads it. The first start writes
  `process_control_timeout = 10s` in php-fpm.conf's [global] section and reloads PHP-FPM once: that reload is still
  the old setting's, so a request in flight at that moment may get a 502, once. Every reload after it, the
  isolations included, lets the requests in flight end, up to 10 s, and the requests asked meanwhile wait instead
  of failing. A value of yours stays.
- **pf turns on.** A server with no `/etc/pf.conf` and pf off gets the panel's pf rules at the first start, and pf is
  turned on (`pf_enable=YES`): SSH as sshd has it, the sites (443), the panel (2096), MySQL only as the MySQL page
  says. If `/etc/pf.conf` exists, it stays as it is, and the panel says so in its log. A firewall of your provider in
  front of the server stays in front of both.
- **Kafka gets its password.** FreeBSD Web Panel's Kafka and Kafka Connect answer anyone on the machine. The first
  start turns their authentication on, so that only the panel and Kafka Connect get in: Kafka and Kafka Connect
  restart once, and the connectors move to it (their schema history with the password, their MySQL password in a file
  of Kafka's). The connectors keep their offsets. If Kafka Connect hangs in its own stop, the panel ends its process
  and says so in its log. If any of it fails, Kafka stays as it was, without a password, and the update stops and
  goes back.
- **The connectors get MySQL users of their own.** FreeBSD Web Panel made a connector log in with the user of a site's
  database, and gave that user replication rights on every database. Such a connector gets a user of its own, as a new
  one does ([Kafka](../../README.md#kafka-and-debezium)), and the sites' users lose those rights.
- **Each site reaches MySQL with a certificate of its own.** FreeBSD Web Panel left one client certificate with its
  key in `/home/panel/configurations_files/mysql/ssl/client/`, which every user of the machine can read, and its sites
  connect with it. DaemoxCP Web revokes it at its first start and binds each account a site uses to a certificate of
  its own: the site finds it in its folder, `mysql_tls/<user>.pem` (certificate and key in one file) beside
  `mysql_tls/ca.pem`. FreeBSD Web Panel recorded no site for its accounts, so the panel learns from the sites
  themselves which site uses which account. Before it changes anything, `upgrade` (and `check` too) reads every site's
  files, never writing, and lists each site that names the old certificate: it goes on only when each of them names
  its own as well, with the account's name in the path, so that the site works on both sides of the update. With
  mysqli (with PDO the same three files go to `SSL_KEY`, `SSL_CERT` and `SSL_CA`):

  ```php
  $cert = '/home/panel/example.com/mysql_tls/example_user.pem'; // its certificate and key, one file
  $ca = '/home/panel/example.com/mysql_tls/ca.pem';
  $key = $cert;
  if (!is_readable($cert)) { // before the update
      $old = '/home/panel/configurations_files/mysql/ssl/client/';
      [$key, $cert, $ca] = [$old . 'client-key.pem', $old . 'client-cert.pem', $old . 'ca-cert.pem'];
  }
  $mysqli = mysqli_init();
  $mysqli->ssl_set($key, $cert, $ca, null, null);
  $mysqli->real_connect('127.0.0.1', 'example_user', $password, 'example_db', 3306, null, MYSQLI_CLIENT_SSL);
  ```

  The list says, for each site, which of its files name only the old certificate, and which accounts are not the panel's
  or are named by two sites; never a line of a file. At the first start each account gets its site, as the databases page
  shows it, and its certificate is placed in that site's folder; from then on the old lines are never reached, and can go.

  A site that connects without a certificate, or without encryption at all, must be prepared too: after the update every
  account asks for an encrypted connection, and one of this machine for its own certificate as well. So each of the
  panel's MySQL accounts must be named by the site that uses it, and the list says which are named by none: they stop the
  update. Such a site goes on as it does now until its certificate is there:

  ```php
  $cert = '/home/panel/example.com/mysql_tls/example_user.pem';
  $mysqli = mysqli_init();
  if (is_readable($cert)) { // after the update
      $mysqli->ssl_set($cert, $cert, '/home/panel/example.com/mysql_tls/ca.pem', null, null);
      $mysqli->real_connect('127.0.0.1', 'example_user', $password, 'example_db', 3306, null, MYSQLI_CLIENT_SSL);
  } else { // before the update
      $mysqli->real_connect('localhost', 'example_user', $password, 'example_db');
  }
  ```

  For an account that no site uses (one of a program's, or of nobody's any more), say so by its name, once per account:
  `daemoxcp-web-update upgrade --source DIR --account-after USER` (and `check` takes it too). It no longer stops the
  update; what connects with it afterwards needs its certificate, from the SSL page.

  A site that keeps a copy of that certificate in a folder of its own (or of another client certificate of MySQL's CA)
  uses it as well: the first start revokes every client certificate of before. The program cannot see which file of the
  site reads a copy, so such a site is ready once its code names `mysql_tls/<user>.pem` as above, with its copy as the
  certificate of before. Outside the sites, a folder of `/home/panel` whose files name the shared certificate (a program
  of yours, the folder of a site that is no longer served) stops the update as well: after it no account opens with that
  certificate. Take the line out if nothing uses it. A folder that only holds copies (a backup) is listed, and does not
  stop it. Nothing outside `/home/panel` is read: look yourself for any other program that connects to MySQL with that
  certificate.

  If a program of yours in such a folder uses it, name the folder when you update, once per folder, by its name in
  `/home/panel`: `daemoxcp-web-update upgrade --source DIR --own-cert-after NAME` (and `check` takes it too). That
  folder no longer stops the update, and the list says what follows; a name that is no such folder stops it, and a site
  is never named so. The program stops reaching MySQL at the first start, until you give it a certificate of its own for
  its MySQL account from the SSL page: *Configure* in *MySQL SSL management*, then in *Client certificates* choose the
  account and *Make and download*, or, for an account made by hand, *Bind to its own certificate* in *MySQL accounts
  made outside the panel*. The ZIP holds the certificate, its key and the CA, the key only there: put the files where
  only the program's user reads them, point the program's configuration at them, and keep the ZIP safe. If the update
  goes back, by itself or with `rollback`, the certificate of before stays revoked: until you update again, the panel's
  own copy for that account, `configurations_files/mysql/ssl/accounts/<user>/client.pem` (certificate and key) and
  `ca.pem` beside it, both root's, can be copied for the program.
- **The ways back** give FreeBSD Web Panel back under its own names. `rollback` puts back the start script `webpanel`
  and its `rc.conf` variables (from the copies the program took before the new jar started), takes DaemoxCP Web's
  away, gives the data folder and its files their old names, and starts the old jar. It gives back the panel, not
  the system: pf, `my.cnf` and Kafka's password stay as the new panel left them, so the old panel's Kafka page no
  longer reaches Kafka Connect. `rollback --full` does it with the boot environment, where the start scripts,
  `rc.conf`, `/etc/pf.conf`, `my.cnf`, Kafka's configuration and `/var/db` are, so after the reboot pf, MySQL's
  configuration and Kafka are as they were too. MySQL's data stays with both, its users and their rights included:
  after `rollback --full` a connector that logged in with a site's user does not run (that user no longer has the
  replication rights), and must be made again on the Kafka page. MySQL's certificates stay with its users, on both:
  each account keeps opening with the certificate of its own, which its site keeps in `mysql_tls/`. FreeBSD Web Panel
  runs every site's PHP as www, so both give each site's `mysql_tls/` the group www (owner root, modes kept): under
  that panel www reads every site's files anyway, its database password included. Measured on the rehearsal: the sites
  keep MySQL through both. The next update gives each folder back to its site's user.

## Going back

Once the new jar has started, put the previous jar back only with the program. Copying the old jar over the new one
is not a way back: the new version's migrations may have changed the panel's data in ways the previous panel does not
know.

### The panel only

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh rollback
```

It stops the panel, sets aside its data of now (in the update's folder), puts back the copy and the previous jar, and
starts it. The sites stay up. After putting back the virtual hosts' files it reloads nginx, but only if `nginx -t`
accepts them; otherwise nginx keeps serving what it had, and the program says so. A virtual host added after the
update is no longer served (its files are still in its folder): the program lists it, and it can be added again from
the panel. Without a folder it uses the last update's; an older one can be named:
`rollback /home/daemoxcp-web-update-<date>`. MySQL's certificates (`configurations_files/mysql/ssl`) stay as they are
now: MySQL's users, which stay with its data, open with them, and its configuration names them.

### Everything

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh rollback --full
```

```bash
shutdown -r now
```

It does not reboot by itself, so that you choose the moment. What it does:

- **It looks at the PHP jails first.** Their configuration is in the boot environment, their datasets are not: if a
  jail was made, removed or updated after the update, the two would no longer match, so it stops and names the jail.
  Nothing is changed in that case.
- **It keeps the sites' databases.** On FreeBSD MySQL keeps its data in `/var/db/mysql`, inside the boot environment,
  so a plain `bectl activate` would lose everything the sites wrote after the update. The program stops MySQL and
  copies its current data into the previous boot environment, as the user `mysql` (never as root, who would read what
  `mysql` can put in its own folder); the data of the moment of the update stays next to it, in
  `/var/db/mysql.before-rollback-<date>`. MySQL stays stopped until the restart, so nothing is written that the copy
  would miss: the sites cannot reach their databases until then.
- **It stops first** if MySQL itself was upgraded after the panel (data written by a newer MySQL does not start with
  the older one), if the pool has no room for the copy, or if something in MySQL's folder is not `mysql`'s. Nothing is
  changed in that case.
- **It activates the boot environment** created by the update, for the next start: packages, configurations, users,
  crontabs and the panel's log go back to that moment.
- **Kafka goes back too.** Its data (`/var/db/kafka`) is in the boot environment and is not copied: the topics, the
  offsets and the connectors go back to the moment of the update, and what was written into the topics since is lost. A
  connector then reads again from MySQL what came after, as long as MySQL still keeps those binary logs.
- **It puts the panel's data and its jar back** from their copies. The data from after the update stays in the update
  folder.
- **The sites' files are not touched.** They are outside the boot environment. Back to FreeBSD Web Panel, only the
  group of each site's `mysql_tls/` changes (www), so that its PHP reads its certificate.
- **MySQL's certificates stay as they are now**, with its users, like on the way back of the panel only, and
  MySQL's TLS file of before (`/usr/local/etc/mysql/conf.d/panel-ssl.cnf`, in the boot environment) gets the line of
  their revocation list (`ssl-crl`, valid for 20 years: nobody has to renew it), so a certificate the new panel revoked
  stays refused. Only when that file names the panel's CA; otherwise the program says that MySQL will not check the
  revocations there. If the panel of before writes the file again (its SSL page), the line goes, until the next
  update.

So what goes back is what the *panel* recorded after the update. The program lists it at the end:

- a virtual host added after the update is no longer served after the restart; its files are still in its folder,
  and it can be added again from the panel;
- a database created after the update is still in MySQL, but the panel no longer lists it.

After going back, the same update can be run again.

## Afterwards

- *Updates* → *DaemoxCP Web version* shows the new version.
- The sites answer, and the *Home* page shows the services running.

The program keeps its newest three boot environments and folders. To remove one sooner, once the new panel has
worked for a few days:

```bash
bectl destroy -o before-daemoxcp-web-update-<date>
```

```bash
rm -r /home/daemoxcp-web-update-<date>
```

After going back with `--full`, the MySQL data of the moment of the update can be removed too, once the sites work:

```bash
rm -r /var/db/mysql.before-rollback-<date>
```

The upgrades made before this program (`upgrade-panel.sh` up to 0.9) left `before-panel-upgrade-<date>` and
`/home/panel-upgrade-<date>`: the program never removes them, and `rollback --full /home/panel-upgrade-<date>` still
goes back to them.
