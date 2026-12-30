# DaemoxCP Web: each site chooses its PHP version (plan)

30 November 2026. **Status: approved on 30/11 with choices 1 (a), 2 (a), 4 (a), and for choice 3 the owner's "only the
newest versions": the two newest final versions, today 8.4 and 8.5, and 8.6 once a final one is in FreeBSD's
repository (then 8.5 and 8.6); no 8.2 nor 8.3; a version a site still uses stays until its sites move. The design
was approved on 24/11/2026 ("yes, perfect, go ahead"); this plan turns it into stages, with what was measured on the VM
on 30/11 (section 3) and the choices (section 4). Stage 1 done (the jails, section 6, #153); stage 2 done (a site in a
jail, section 7, #154); stage 3 done (the sites of before, section 8, #155); stage 4 done (the PHP page by version, section 9, #156); stage 5 done (cron in the jails, section 10, #157); stage 6 part a done (the jails' patches and packages, section 11).**

The owner's words of 24/11, which this plan follows: every virtual host decides its own PHP version; the choice
includes "Default", shown with the version it is today ("Default (PHP 8.4)"); a site on Default follows the default
when it changes, a site on a fixed version stays on it; what does not need root does not use it.

Measured on the test VM (FreeBSD 15.1-RELEASE-p7, arm64, ZFS, panel `main` 2a89197). No production server was touched.

## 1. In short

- **On FreeBSD the PHP versions cannot sit side by side:** each `lang/phpXY` package conflicts with the others
  (`CONFLICTS_INSTALL php[0-9][0-9]`). One host, one PHP.
- **So each version gets a jail of its own:** a thick jail (a whole FreeBSD userland, its own ZFS dataset), with the
  official packages of that version inside. PHP never runs on the host any more.
- **A site runs in the jail of its version,** in a PHP-FPM pool of its own, as its own user (the same UID and GID on
  the host and in the jail). Only its own folder is mounted into that jail; the other sites' folders are not there at
  all, where today the host's PHP can walk through them.
- **nginx stays on the host** and reaches the pool through its socket, at the jail's path: no mount is needed for that.
- **The jails are updated with the host:** FreeBSD's patches with `freebsd-update -j`, packages with `pkg -j`, each
  jail's dataset snapshotted first (boot environments do not cover them).

## 2. What there is today

- One PHP (8.4.28 on the VM, 18 packages: `php84` and its extensions, `php84-pecl-rdkafka` among them) and one PHP-FPM
  master on the host. Each site has its own pool and user (`SiteUser`, 28/11/2026): `/usr/local/etc/php-fpm.d/<user>.conf`,
  socket `/var/run/php-fpm-<user>.sock`, `open_basedir` on its folder, its tmp, its logs.
- All the pools share one OPcache (hence `PhpIsolation`'s `opcache.restrict_api`).
- The PHP page edits the host's `php.ini` and `www.conf`, lists and installs extensions, shows OPcache, restarts
  PHP-FPM (`handlers/php`).
- Cron runs the sites' jobs on the host, as their users (`CronManagement` and the classes split out of it).
- The installer (`NginxScript`) installs PHP on the host; the Updates page updates its packages with the others.
- What else names PHP on the host: `PhpConfigGuard` (the sockets' paths), `Stats`, `SoftwareVersions`,
  `PackageServices`, `Services`, `Layout`, `WebConfig`, `Mysql84Preflight`.

## 3. Measured on the VM (30/11)

A jail made by hand, in a ZFS dataset of its own (`zroot/jails-probe`), then removed (the site's folder unmounted
first and checked; the site answered 200 afterwards with its files).

| What | Measured |
|---|---|
| FreeBSD's base for the jail | `base.txz` of 15.1-RELEASE arm64, 155 MB, downloaded in 23 s; its SHA-256 matches the release's `MANIFEST` |
| Extracted | 15 s, 348 MB |
| Patched to the host's level | `freebsd-update -b <jail> --currently-running 15.1-RELEASE fetch install`: 80 s, 15.1-RELEASE-p7 like the host |
| PHP in it | `pkg -j <jail> install php84 ...`: 15 s, PHP 8.4.28; the jail 448 MB in all |
| The site's user | `pw -R <jail> useradd` with the host's UID and GID (1002) |
| The site's folder | `mount -t nullfs /home/panel/<site> <jail>/home/panel/<site>`: the same path inside, so nginx's `SCRIPT_FILENAME`, `open_basedir` and the logs are unchanged (since 05/12/2026 only its `public_html`, `tmp` and `site_logs`, each nosuid: SITE-JAIL-BOUNDARY.md) |
| The pool's socket | made by PHP-FPM in the jail's `/var/run`; nginx on the host reaches it at `<jail>/var/run/php-fpm-<user>.sock`, owner `www` (UID 80 in both) |
| A page through nginx | runs in the jail (`php_uname` gives the jail's name), as UID 1002, PHP 8.4.28, `open_basedir` and `opcache.restrict_api` as on the host |
| MySQL as `localhost` | fails in the jail (2002: `/tmp/mysql.sock` is not there); as `127.0.0.1` it reaches MySQL, which takes it as `'user'@'localhost'` |
| MySQL's socket through nullfs | works, the folder mounted **read-only** too: `mysqli_connect(..., socket)` reaches MySQL |
| pf's rules per user | they hold in the jail: the site's user is refused at once towards the panel's port and towards port 25; the jail's root is not (PHP never runs as root) |
| The default pool `www.conf` | PHP-FPM's package installs it listening on `127.0.0.1:9000`: with the host's addresses (`ip4=inherit`) it would listen on the host's loopback. Removed before PHP-FPM starts |

The documentation read (FreeBSD Handbook ch. 17, `jail(8)`, `freebsd-update(8)`, `mount_nullfs(8)`, php.net FPM,
php.net supported versions):
- a jail's FreeBSD "can not be newer than the version running in the host"; jails run on the host's kernel;
- a jail built from `base.txz` is updated with `freebsd-update -j <jail>` (or `-b <dir>` with `--currently-running`),
  one built from base packages with `pkg`; the host here uses `freebsd-update` (its `FreeBSD-base` repository is off);
- `mount_nullfs(8)` says nothing of sockets: measured above;
- php.net: "Pools are not a security mechanism, because they do not provide full separation": jails are;
- PHP's branches on 30/11/2026: 8.2 security fixes until 31/12/2026, 8.3 until 31/12/2027, 8.4 active until
  31/12/2026 then security until 31/12/2028, 8.5 active until 31/12/2027, 8.6 released on 19/11/2026.

## 4. Choices to confirm

**1. MySQL as `localhost` in the jails.** Most applications (WordPress's `DB_HOST`) say `localhost`, which PHP takes as
the socket. Proposed **(a)**: MySQL's socket moves from `/tmp/mysql.sock` to a folder of its own,
`/var/run/mysql/mysql.sock`, and that folder alone is mounted read-only in each jail, where PHP's default socket names
it; the host's clients read the new path from `my.cnf`. (b) Tell every site to write `127.0.0.1`: the existing
applications would stop at the move. (c) Mount the host's `/tmp` in the jails: it holds other users' files, no.

**2. The sites' cron.** PHP is no longer on the host, so a job that runs `php ...` must run in the site's jail.
Proposed **(a)**: each jail runs its own cron, and a site's crontab lives in the jail of its version (the Cron page
edits it there; it moves with the site when the version changes). (b) The host's cron enters the jail with `jexec`:
that needs root for each job, so a program of root's would run every site's command; no.

**3. Which versions.** Proposed **(a)**: the versions FreeBSD's packages offer as final releases and PHP still supports
(measured on the VM's repository: `php82` 8.2.36, `php83` 8.3.37, `php84` 8.4.28, `php85` 8.5.13, and `php86`
8.6.0.r3, a release candidate, left out until a final one is there; 8.2 shown with its end, 31/12/2026), each jail made only
when a site first chooses its version; the default stays 8.4, as the VM has now, and the owner changes it from the PHP
page. (b) Only the default and one more.

**4. PHP on the host.** Proposed **(a)**: once every site runs in a jail (the migration at the panel's start, stage 3),
the host's PHP-FPM is stopped and switched off, and the host's PHP packages are removed by a guided step on the
Updates page, with its way back. (b) Keep them installed, stopped.

## 5. Stages

Each stage: its start-time migration from the state before (and silent the second time), the tests with faults
planted, the suite, the VM, the browser; the old panel's state rehearsed before the production server.

0. **Measured** (section 3). Done.
1. **The jails.** A version's jail made and removed from the panel, as root: its dataset (`zroot/daemoxcp-php/<ver>`),
   `base.txz` checked against the release's `MANIFEST` (since 28/12/2026 the one in FreeBSD's signed package
   `freebsd-release-manifests`; the unsigned one beside it only for a release the package does not have yet, and the log says so), patched to the host's level, its packages (the version's PHP
   and the extensions the host has), its `/etc/jail.conf.d/<name>.conf` (`ip4=inherit`, `devfs_ruleset=4`,
   `enforce_statfs=2`, no `allow.*`), started at boot, MySQL's socket folder mounted read-only (choice 1). PHP-FPM's
   example pool removed before it starts.
2. **A site in a jail.** Its user with the same UID and GID, its `public_html`, `tmp` and `site_logs` by nullfs, nosuid
   (in the jail's fstab, so they are there after a restart; never the rest of its folder: SITE-JAIL-BOUNDARY.md), its pool in the jail, nginx's `fastcgi_pass` to the jail's socket. The site's page gets the
   version: "Default (PHP 8.4)" and the versions there are. A change of version: the new pool first, `nginx -t`, the
   reload, then the old pool and mount removed; any failure leaves the site as it was.
3. **The sites of before.** A guided step on the PHP page (the owner's choice of 30/11/2026, instead of the panel's
   start: on the production server an upgrade of the panel would otherwise also download a jail and restart MySQL),
   "move every site to the jails": the default version's jail made if it is not there, each site on the host's PHP
   moved to "Default" one at a time with stage 2's steps, its log on disk; the host's PHP-FPM stopped and switched off
   once none is left on it (choice 4). Its way back, while the host's PHP packages are there (stage 7): every site back
   to the server's PHP. A site created after the move goes straight to the default version's jail.
4. **The PHP page by version.** `php.ini`, the extensions (`pkg -j`), OPcache, PHP-FPM's restart: of a chosen
   version. The default version chosen there.
5. **Cron in the jails** (choice 2).
6. **Updates.** The Updates page lists each jail's packages (`pkg -j`); FreeBSD's patches go to the jails after the
   host (`freebsd-update -j`); each jail's dataset is snapshotted first, and the way back is that snapshot. A release
   upgrade: the host first, then each jail (`freebsd-update -j -r`).
7. **The host without PHP** (choice 4).
8. **Documentation and the full round:** install from scratch from the README, the suite, the flows on the VM, the
   browser; then the rehearsal from the old panel's state before the production server.

The sites' own work in the root part (ROOT-REDUCTION.md stage 6) and the virtual hosts' overhaul are done alongside
stages 2 and 3, which touch the same code.

## 6. Stage 1 in detail (30/11): the jails

`system/PhpJails` (root's work) and `handlers/php/PhpVersions` (the PHP page's actions `versions`, `jail_install`,
`jail_remove`, `jail_job_status`):
- **The versions offered** come from `pkg rquery` on the `phpXY` packages: the two newest final ones (today 8.5 and 8.4),
  plus any version whose jail is there. The default is, until stage 4 lets the owner choose it, the host's PHP (8.4).
- **Making a jail** is a job the page follows, with the package turn and the restart waiting for it; its whole log is
  also kept in `/var/db/daemoxcp-web/php-jails/` (root's alone, the last 20). On the VM: 146 s from the button to a
  ready jail, 554 MB. The steps: the dataset `<pool>/daemoxcp_php/phpXY` at `/usr/local/daemoxcp_php/phpXY`; the
  release's `MANIFEST`, then `base.txz`, extracted only if its SHA-256 is the MANIFEST's, then deleted; `freebsd-update -b
  <jail> --currently-running <release>` to the host's patch, checked; `/etc/jail.conf.d/daemoxcp_phpXY.conf` and its
  fstab, their own service (`daemoxcp_php_jails`: `jail_enable` and `jail_list` stay the administrator's), started; the host's package repositories copied in and the catalogue fetched;
  PHP with the host's extensions the version has (on 8.5: all of them; OPcache is in PHP 8.5's core, its package does
  not exist), its modules compared with the host's; PHP-FPM's example pool removed, PHP-FPM off; `php.ini` the host's
  (see section 7) and the panel's isolation file.
- **A failure** at any step undoes what was done: the jail stopped, its configuration and rc entry removed, its dataset
  destroyed, but only when nothing but its devfs is mounted below it (a site's folder would go with it).
- **A removal** is refused for the default version, while a site's pool is in the jail, or while a folder is mounted in
  it; otherwise the same undoing.
- **At every start** the panel looks, 90 s later (rc starts the jails at boot, maybe while the panel starts), and starts
  any of its jails that is not running. After a reboot of the VM rc had started it, and the panel had nothing to do.
- **The page**: a "PHP versions" card above the tabs: each version, its state (not installed, ready, stopped), its
  FreeBSD, its PHP, its sites, Install and Remove (with a confirmation that says what is downloaded, and one in red for
  the removal). A long output (freebsd-update lists every file it installs, 7,000 lines) is shortened on the page to
  its first and last lines, the file on disk named for the rest.

What the VM showed besides: the extensions were first all reported missing, because the jail's catalogue had not been
fetched yet (fixed: `pkg -j ... update` first). And a trap of the test kit: a fault planted and then removed left the
file older than the class compiled with the fault, so Maven kept that class and the jar went to the VM with it; the
kit now builds from nothing before an installation.

## 7. Stage 2 in detail (30/11): a site in a jail

`system/SitePhp` (the move), `system/MysqlSocket` (choice 1), `handlers/vhost/VhostPhpVersion` and the site page's "PHP
version" card (on `/api/vhost_users`: `GET ?action=php&site=`, `php_version`, `php_version_status`):
- **A site's choice** is kept in the panel's settings (`site_php_<site>`): "default", a version, or "host" (the
  server's own PHP, until stage 3 moves every site and while the host has PHP). Where its PHP runs is read from its
  nginx configuration, the socket it sends PHP to.
- **The page** shows where the site's PHP runs and the options: the server's PHP, "Default (PHP 8.4)" (off, with the
  reason, while 8.4 has no jail), each version with a jail. A move is a job the page follows.
- **The move**, in this order: MySQL's socket moved if it has not been (below); in the jail the site's user with the
  host's UID and GID (refused if a user of that name has another), its `public_html`, `tmp` and `site_logs` each
  mounted by nullfs at the same path, nosuid, on folders pinned in the jail (SITE-JAIL-BOUNDARY.md), and written in the
  jail's fstab, MySQL's socket folder read-only with PHP's default socket there, its pool (the host's
  text), PHP-FPM tested, on in the jail's rc.conf, started or reloaded, its socket waited for; then nginx pointed at the
  jail's socket (a copy of the configuration kept), tested and reloaded; then, once nginx's workers of before have ended,
  the old place's pool, and in a jail its mount, fstab line and user. A failure before nginx's reload undoes the new
  place: the site's PHP stays where it was.
- **nginx's reload** returns at once while its old workers finish their connections with the configuration of before:
  measured, a request right after the first moves reached the old pool's socket, already gone (a 502). The move now
  waits for those workers (about 260 ms on the VM): 120 requests during each move, from the page, into the jail and
  back, all answered 200.
- **MySQL's socket** (choice 1): `/var/run/mysql/mysql.sock`, a configuration of the panel's in MySQL's conf.d
  (`panel-socket.cnf`, for mysqld and the clients), MySQL restarted once, the new socket waited for, or everything put
  back and MySQL restarted again; then PHP's default socket names it in the panel's PHP file (`zz-daemoxcp-isolation.ini`,
  on the host and in the jails, the host's PHP-FPM reloaded), so the host's sites saying "localhost" go on working. A
  first version left `/tmp/mysql.sock` as a link to it: RootTempFilesTest refused it, root writes no fixed name in /tmp,
  which anyone can prepare in advance. `/var/run`'s folders survive a boot (cleanvar removes only files and sockets). On
  the VM: about 4 s with the restart.
- **Isolating a site again** ("fix" on its page, and every start) looks where its PHP runs: a site in a jail keeps its
  pool there. Found by upgrade-panel.sh: until then every start took a site in a jail for one not isolated and isolated
  it again, and the second start was not silent.
- **A deleted site** leaves the jail that holds its pool (after its nginx configuration has gone).
- **After a reboot** of the VM: the jail started by rc with its fstab (the site's folder, MySQL's socket folder), its
  PHP-FPM, the site served from it and MySQL reached as "localhost".
- **Reviewed before the merge, for the rights and the settings** (the owner's "a regola d'arte, con i giusti permessi"):
  - *The jail's files the sites read were root's alone.* The panel's umask is 077, so `resolv.conf`, `rc.conf`, `php.ini`
    and the panel's PHP files came out rw-------: measured, a site's PHP in the jail could not resolve a name (no call to
    another server would work), and PHP from the command line ran without `php.ini` and the panel's settings. They are
    now rw-r--r-- when written, and every start makes them so in a jail made before (`PhpJails.readable`). The tests run
    in a JVM with umask 077, the panel's, or a file left to the umask would pass there.
    *The folders too, since 28/12/2026.* On a server with repositories of its own (`/usr/local/etc/pkg/repos`) the panel
    copies them into the jail before any package, and made `usr/local/etc` with its umask: rwx------, so no site's user
    could reach `php.ini`, nor the files that load PHP's extensions: a site's command line PHP had none of them, and the
    page said they were off. Each folder the panel makes in a jail is now opened (`PhpJails.PASSABLE`), in the jails made
    before too, at the start; a test reads the source for a folder made and not in that list.
  - *The jail's `php.ini` was PHP's production template*, so a site moved into it lost the panel's and the owner's
    settings (memory 128M instead of 256M, uploads 2 MB instead of 64 MB, no time zone, OPcache and sessions as PHP's
    defaults). It is now a copy of the host's when the jail is made; measured, a site in the jail has 256M, 64M,
    Europe/Rome, and resolves names. Each version's own `php.ini` is stage 4's.
  - What stays root's, and why: the jails themselves (ZFS, `jail`, mounts, `pw -R`, `jexec`) are root's work by nature,
    in the root part; each jail's PHP-FPM master runs as the jail's root, as it does on the host, to start each pool as
    its site's user; the pools run as the sites' users. Inside a jail a site's user sees only its own processes
    (`see_other_uids` 0), cannot write MySQL's socket folder (read-only), cannot read another site's pool or connect to
    its socket (www's, 0660), and the jail has no raw sockets, no mounts, devfs's jail rules and `enforce_statfs` 2.


## 8. Stage 3 in detail (30/11): the sites of before

`system/SitesToJails` (the step), `handlers/php/PhpVersions` (its job, the actions `sites_to_jails` and `sites_to_host`
on `/php_config_api`) and the PHP page's versions card:
- **The card** says where the sites' PHP runs: the sites still on the server's PHP, by name, with the step "Move every
  site to the jails (Default, PHP 8.4)"; once moved, "Every site runs in a jail" and the way back; with no site left on
  the server's PHP but the step not finished (sites moved one by one, a server with no site yet, or the server's
  PHP-FPM started again by hand), "Finish", which does only what is left. Each is a job the page follows, its log also
  on disk in root's folder, and in the audit log (`PHP_SITES_TO_JAILS`, `PHP_SITES_TO_HOST`, with the outcome; the
  card's other actions now too: `PHP_JAIL_MADE`, `PHP_JAIL_REMOVED`, which stage 1 did not write).
- **Forward**, with the package turn (it may make a jail): the default version's jail made if it is not there; then
  the panel's setting `php_sites_in_jails`, so that from here a new site goes straight to the default version's jail
  (`SiteUser.isolate`) and the server's PHP is no longer a choice; each site on the server's PHP moved to "Default"
  with stage 2's move, one at a time; the sites counted again until none is left (a site whose making began before the
  setting still lands on the server's PHP: it is moved too); then the server's PHP-FPM switched off in rc.conf,
  stopped, and checked. A site that does not move stays on the server's PHP, named in the outcome; the setting goes
  back and the server's PHP-FPM stays on for it; the others stay in the jail.
- **Stopping a switched-off service**: once rc.conf says NO, rc's `stop` prints "Cannot 'stop'", exits 0 and stops
  nothing, while `status` still answers (measured on the VM with auditd). The step stops with `onestop` and checks
  with `status`; the tests' fake rc behaves the same, so `stop` in its place is caught.
- **The server's PHP refused where the move happens**: once every site has moved the site page no longer offers it,
  and a request that asks for it all the same (the API, an old page) is refused by `SitePhp.place`: the site would land
  on a PHP-FPM that is off and answer 502. The way back is the PHP page's.
- **Back**, while the server's PHP packages are there (stage 7 removes them): the server's PHP-FPM switched on and
  started (if it does not start, switched off again and nobody moved), the setting cleared, then every site in a jail
  moved to the server's PHP, counted again the same way. Each site's own choice of version becomes "host", which the
  confirmation says.
- **The Home's PHP-FPM**: its state and its buttons (start, restart, reload, stop) are, once every site has moved, the
  PHP-FPM of each jail that holds sites (`SitesToJails.homeFpm`): the server's, off on purpose, would show "stopped" in
  red and be started for nothing. With no site yet, its state is the default version's jail, where the next site goes.
- **Found by the VM, a fault of stage 2**: the folders a jail needs on the way to a site's folder (`/home`,
  `/home/panel`) were made by the panel, whose umask is 077, so root's alone; the site's PHP in the jail, running as
  its user, could not pass through them and answered "File not found." for every script (stage 2's proof had passed
  because its jail's folders were made from a shell, umask 022). Each folder on the way is now made with the server's
  owner, group and rights (`PhpJails.mountPoint`; a link on the way refused; the mounted folder itself never touched,
  it is the server's), and every start gives them the server's again in a jail made before, from its fstab. Measured:
  the start after the upgrade fixed PHP 8.4's jail and the site answered from it at once; the second start silent.
- **What still points at the server's PHP after the move**, until stage 4: the PHP page's `php.ini`, extensions,
  OPcache and its "Restart PHP-FPM" act on the server's PHP, which no site uses any more; each jail has the copy of the
  server's `php.ini` made with it (section 7). Stage 4 turns them per version. The Updates page's check of the services
  after a package upgrade still names the server's PHP-FPM, and an upgrade of the server's PHP packages restarts it
  (harmless once it is off): stages 6 and 7. No release comes between these stages.
- **What stays root's, and why**: the step is the root part's (it moves pools, mounts folders, edits rc.conf and stops
  a service of the system), as stage 2's move is, and so are the Home's PHP-FPM actions on the jails (`jexec`);
  nothing new runs as root.
- **After a reboot** (three on the VM): the server's PHP-FPM still off, both jails started by rc with their fstab, the
  site answering from PHP 8.4's jail. For the first seconds of a boot (measured: an error page at 22 s, the site
  answering at 31 s) nginx is up before the jail that holds the site: rc orders nginx and the jails as it likes. A
  follow-up for stage 8: nginx started after the jails, or a short wait. The reboots also found a fault of the
  panel's own start, which at one boot ended the panel (PRIVILEGE-SEPARATION.md section 3.12), fixed with it.

## 9. Stage 4 in detail (01/12): the PHP page by version

`system/PhpTarget` (which PHP), `system/JailFiles` (a jail's files from outside it), the PHP page's classes
(`handlers/php`) and its chooser:
- **The chooser**, at the top of the PHP page: the server's PHP (while installed) and each version's jail, with
  "Default" and how many sites each serves. The page opens on the PHP the sites use: the default version's jail once
  every site has moved, the server's PHP before. The choice is kept in this browser only (a convenience, not shared).
  Every call of the page carries `phpTarget` ("host" or a version, its shape checked by the root part); the server
  answers on that PHP, or refuses one that is not there.
- **Each control on the PHP chosen**: php.ini (made from that PHP's template when missing), its quick settings, its
  error log, its copies of before and their restore, OPcache's state and reset, PHP-FPM's state (its processes counted
  by the jail's id: until now every php-fpm of the server was counted, and `ps -C` summed every process's memory, not
  PHP-FPM's: on FreeBSD `-C` is not "by name"), restart and reload (the pid file the jail's), the extensions (`pkg -j`,
  each version its own packages, `php85-*` for 8.5). php.ini is checked against that PHP's own extensions. The server's
  shared pool (www.conf) is the server's PHP's only: a jail has only its sites' pools, written by the panel.
- **php inside a jail** runs as the jail's nobody in an environment of its own (`jexec -U nobody <jail> /usr/bin/env -i
  PATH=... HOME=/ php`), as the server's runs as nobody (RunAs): php loads what php.ini names before it answers, never
  as root. Measured on the VM: `jexec -l` first goes to the user's home, nobody's is `/nonexistent`, and php never ran
  (the page said "Unknown"); with `env -i` php runs as uid 65534 in `/` with no environment.
- **ps on FreeBSD takes one column per `-o`**: `-o jid=,rss=,comm=` made ",rss=,comm=" a header and no line matched
  (the jail's PHP-FPM showed 0 processes); `-o jid= -o rss= -o comm=` does.
- **The default version** is chosen in the versions card ("Make default"): the sites on "Default" follow it, moved one at
  a time without losing a request; if one does not move, the default of before comes back and the sites already moved
  go back with it, so "Default" is one version for every site. A job with the package turn, in the audit log.
- **The audit log**: every change made on the PHP page, with the PHP it was made on and its outcome
  (`PHP_SAVE_INI`, `PHP_SAVE_PARAMS`, `PHP_RESTORE_BACKUP`, `PHP_RESTART_FPM`, `PHP_EXTENSION_INSTALLED`,
  `PHP_DEFAULT_CHANGED`...), and the Home's service buttons (`SERVICE_ACTION`, with `where=jails` for PHP-FPM after the
  move), which wrote nothing until now.
- **A jail's files, never through a link** (reviewed for this stage, "sicuro, con i giusti permessi"): the panel works on
  a jail from outside, as the server's root. A jail's root, if it were ever someone's, could leave a link where the
  panel reads or writes, and the panel would follow it onto the server (the jail's php.ini pointing at the server's
  `/etc/master.passwd`: shown on the page, or overwritten). `JailFiles` opens each folder from the jail's root down
  without following a link and the file relative to the folder already open (SecureDirectoryStream: openat, renameat;
  measured on the VM with FreeBSD's JDK 25, a link refused), so no folder can be swapped between a check and the use;
  a file is replaced through a new one of a random name moved over it, a link in its place replaced, never followed.
  Everything the panel reads or writes in a jail goes through it: the PHP page, the sites' pools, the MySQL ini, the
  jail's passwd, the permissions the start repairs. Found on the way and changed: the sites' pools were written through
  a temporary file of a fixed name (`.<pool>.tmp`), and the jail's users and rc.conf were changed from outside
  (`pw -R <jail>`, `sysrc -f <jail>/etc/rc.conf`), each of which a link would have sent onto the server's files; they
  now run inside the jail (`jexec pw`, `sysrc -j`). And a failure while a site leaves a jail no longer skips the rest of
  the undoing (the mount, the fstab line, the user).
- **On the VM** (the test kit's `phpversions.js`): the chooser with the server's PHP, PHP 8.4's jail (Default, one site)
  and PHP 8.5's jail, the page opening on 8.4's; its status (8.4.28, running, its own processes and memory); a quick
  setting saved in 8.4's jail and seen by the site there, the server's php.ini untouched, its copy listed and restored;
  8.5's own status and php.ini; pcntl installed in 8.5's jail with `pkg -j` and loaded there, the server's packages
  untouched; the server's PHP with its www pool; the default to 8.5 and back with the site following and every request
  answered; the Home's reload done in the jails and in the audit log; each change in the audit log with its PHP; no page
  error, no 5xx. Stage 3's flow again on the new code: all green, the jail's user made inside it, its rc.conf through
  `sysrc -j`, the pool root's 0600.
- **What a link cannot reach, and what stays**: the mount points are made by `mountPoint`, which refuses a link on the
  way, but `mount` itself follows the path it is given; a jail's root would have to win a race at the moment the owner
  moves a site. The jails' own root is confined (no mounts, devfs's jail rules, `enforce_statfs` 2).

## 10. Stage 5 in detail (01/12): cron in the jails

`system/JailCron`, the Cron page's access to the crontabs (`CronManagement.RealOs`), "Run now" (`CronRuns`), the
server's allow file (`CronAllow`), and the move of a site (`SitePhp.place`):
- **Where a crontab lives**: a site's user's in the jail its site's PHP runs in, run by the jail's cron as that user,
  with the jail's PHP and only what the jail sees (its folder, MySQL's socket); anyone else's on the server. Before,
  a site moved to a jail kept its jobs on the server: as its user, but with the server's PHP (which stage 7 removes)
  and the whole server in view.
- **The Cron page** reads a site's crontab in its jail (through JailFiles, never a link), installs and removes it with
  the jail's own crontab(1) (`jexec <jail> crontab -u`), lists the jails' crontabs with the server's, reads each
  jail's cron log for the history, and says next to a crontab "runs in PHP 8.4's jail". **"Run now"** runs the job
  there as the jail's cron would: `jexec -U <user> <jail>`, then the same `env -i -C <folder>` as on the server.
- **A moved site's crontab follows it**: installed where its PHP now runs, then removed from where it was, so that no
  job is lost; if the removal fails the new copy is taken away again, so that none runs twice; a different crontab
  already there is left alone and said. It follows before the old place goes: a user leaving a jail takes its crontab
  with it (`pw userdel`: "crontab(5) files are always removed"). If it cannot follow, a copy is kept among the
  crontab's versions on the Cron page, and the next start tries again.
- **Each jail's cron**: on in its rc.conf (a new jail is made so), running; a system crontab of the panel's,
  `save-entropy` and `newsyslog` (which rotates the jail's logs, the cron log among them): not `periodic`, whose nightly
  scans would also walk the sites' folders mounted in the jail and mail a root with no mail server, nor `adjkerntz`,
  which a jail cannot use; and a `/var/cron/allow` of its own with root and the users of its sites. The server's allow
  file no longer lists the users whose cron is in a jail (least privilege: they have nothing to run there).
  Since 28/12/2026 the jail's PHP-FPM log is rotated too, by the jail's own newsyslog, in a file of the panel's
  (`etc/newsyslog.conf.d/daemoxcp-php-fpm.conf`: every night, fourteen kept).
- **At every start**, once the jails are up (PhpJails' start thread): each running jail's cron brought to that, and
  every site's crontab put where its PHP runs (the sites moved before this stage, a move whose crontab did not
  follow). Silent when nothing is to do.
- **Found on the way**: a test of the move rewrote the VM's real `/var/cron/allow` (the move now calls CronAllow, and
  SitePhpTest had not pointed it elsewhere); the test now writes its own, and the suite's check of the real files
  before and after now covers `/var/cron`, `/etc/rc.conf`, `/etc/jail.conf.d` and the jails' system files. And FreeBSD's
  `ps -o a=,b=` trap, met twice, is now refused in the sources by RootEscapesTest.
- **Found by the VM, and fixed**: crontab(1) refuses a user its place's allow file does not list. The way back to the
  server's PHP was refused ("you are not allowed to use this program": the server's list was rewritten only after the
  move), and `pw userdel` in the jail could not take the crontab away (the jail's list no longer had the user), which
  left a crontab for a deleted user. Now the user is allowed on both sides during the move and dropped from the old
  place's list once the site has left; the tests' fake crontab refuses as crontab(1) does. The copy kept on failure
  worked as designed (a version on the Cron page).
- **On the VM** (the test kit's `cronjails.js`): the jails' cron set up by the upgrade's start (and nothing done at the
  second start); site1's crontab from the Cron page in 8.4's jail and said so; "Run now" there as the site's user in
  its folder; the jail's cron running it by itself, its history from the jail's log; the default to 8.5 and back, the
  way back to the server's PHP and the move again, the crontab following each time and run by the right cron.

## 11. Stage 6, part a, in detail (01/12): the jails' patches and packages

`system/JailUpdates`, `handlers/system/SystemJails` and the Updates page's card "The PHP versions' jails"
(`jails_updates_status`, a read; `jail_update` and `jail_rollback`, jobs with the package turn, confirmed, in the audit
log as `PHP_JAIL_UPDATED` and `PHP_JAIL_ROLLED_BACK`). Since 21/12/2026 a jail's update is a step of "Update everything"
(UPDATES-LIKE-MAIL.md, stages 3 to 5c) and `jail_update` is gone; the rollback stays in the jail's row:
- **The card**: each jail's FreeBSD next to the server's (as the server, behind it, or on an older release), its packages
  to upgrade (`pkg -j upgrade -n`, after `pkg -j update`), the vulnerable ones (`pkg -j audit -F`), its snapshots as the
  way back, and "Update" when there is something to do. One request per jail: each asks its catalogue, well within the
  proxy's wait.
- **An update**: what there is to do read first, and nothing to do means no snapshot. Then the jail's dataset
  snapshotted (`before-update-<UTC>`, the sites' pools it serves recorded on the snapshot as `daemoxcp:pools`); its
  FreeBSD brought to the server's patch level with `freebsd-update -j` (the server first: a jail newer than the server is
  refused, and so is another release, which is part b's); its packages with `pkg -j upgrade`; then its PHP-FPM tested and
  reloaded, not restarted (the master runs its new binary, the requests running finish), each site's socket checked, and
  php asked as the jail's nobody. A step that fails puts the jail back to the snapshot. The last three snapshots are kept.
- **The way back by hand** ("Go back" next to a snapshot): the jail stopped (rc unmounts the sites' folders), the dataset
  rolled back, the jail started again (rc mounts them again): a few seconds without PHP for its sites, said in the
  confirmation. Refused when the sites it serves changed since the snapshot (a site moved in or out would lose its pool,
  its user and its crontab); the sites' crontabs are read before and put back after, since they are the sites' and not
  the jail's.
- **The server's packages**: an upgrade of the server's PHP no longer reads as a stopped service once every site has
  moved: the log says the server's PHP-FPM is off on purpose and the jails are updated from their own card. (A service
  that was off is never started by an upgrade: PackageServices already left it so.)
- **Measured on the VM** (the test kit's `jailupdates.js`): PHP 8.4's jail made to look behind on purpose (its
  freebsd-version saying p6, php84-mbstring 8.4.27 in its pkg database); the card showing it; "Update" in 40 to 85 s
  with the real `freebsd-update -j` (one file, the jail at p7 again) and `pkg -j upgrade`, 699 requests to its site
  during it all answered 200; "Go back" in 4 s, the site without PHP for about a second (a few 502s, as the confirmation
  says), the made-up p6 and 8.4.27 back, the site's crontab written since kept; "Update" again; the audit log of each.
  `pkg upgrade` decides by a package's digest as well as its version (with the version alone it saw nothing to do,
  though `pkg version` did): the card shows what pkg would really do. The jobs' log (all of it on disk, a long output
  shortened on the page) is now one shared piece (`JailJobLog`) with the PHP page's jobs: freebsd-update's file list had
  pushed the snapshot's line out of the page. A real advisory was found in both jails (zstd), shown as "vulnerable: 1".

## 12. Stage 6, part b, in detail (01/12): the jails' release upgrade

`JailUpdates.releaseUpgrade` and the card's "Release upgrade" (`jail_release_upgrade`, a job with the package turn,
confirmed `RELEASE`, in the audit log as `PHP_JAIL_RELEASE_UPGRADED`), offered once the server runs a newer release than
the jail (the server first: a jail on the server's release or a newer one is never touched, and "Update" is offered
only on the same release):
- **The panel's freebsd-update configuration** (`/var/db/daemoxcp-web/php-jails/freebsd-update-jails.conf`, root's
  alone), made from the server's: its `KeyPrint` and `ServerName` only when well formed, `Components world` (a jail has
  no kernel nor sources), `UpdateIfUnmodified /etc/ /var/ /root/`, and no `MergeChanges`. freebsd-update asks about a
  merge on `/dev/tty` (its editor, "Does this look reasonable"), which a job does not have: without merges it never
  stops, and the files the panel changed in the jail (rc.conf, the system crontab, passwd with the sites' users) stay
  as they are, while the unmodified ones are updated.
- **The steps**: the dataset snapshotted (`before-update-<UTC>`, as part a); `freebsd-update -f <conf> -j <jail> -r
  <server's release> --not-running-from-cron upgrade` with its questions about the components answered on its input;
  `install` until it says "No updates are available to install"; across a major version (14.x to 15.x) the packages
  reinstalled for the new ABI (`pkg -j upgrade -f`) after the first install, before the last one takes the old
  libraries away; the new release's patches to the server's level; the packages; PHP-FPM tested and reloaded, the
  sites' sockets and php as nobody checked. A failing step puts the jail back to the snapshot (stopped, rolled back,
  started).
- **Measured on the VM** (the test kit's `jailrelease.js`): a PHP 8.3 jail made by the panel's own code at
  15.0-RELEASE (the kit's `JailPilot make-old`: 15.0 is past its end of life, and `freebsd-update fetch` refuses its
  patches, "HAS PASSED ITS END-OF-LIFE DATE"; `upgrade -r` does not check it), site1 moved into it from its page, then
  "Release upgrade" from the Updates page with requests running: the jail at 15.1-RELEASE-p7 like the server in 2011 s
  the first time (2737 requests to site1, all answered 200) and in 194 s the second (freebsd-update's files already
  downloaded; 882 requests, all 200); rc.conf (cron on), the system crontab and the site's user kept; php -v as the
  jail's nobody and the site answering from the jail; site1 back on Default and the 8.3 jail removed from the PHP page;
  the audit log of each.
- **Found by that round, fixed**: removing the jail right after its upgrade failed, "pool or dataset is busy". A
  stopped jail stays dying for a while (its TCP connections closing; measured from 1 s to more than 5 s after network
  work) and holds its root. The configuration and the rc entry had already been removed, leaving a dataset the panel no
  longer knew (and a new jail of that version refused). The removal now waits for the jail to leave `jls -d` (two
  minutes at most, otherwise nothing is removed), destroys the dataset, and only then removes the configuration: the
  second round logged the wait and removed the jail.
- **Also from the VM**: base.txz's download stalled at 96 of its 156 MB (fetch gives up after 120 s without data) and
  the jail's making was undone; it is now taken up where it stopped (`fetch -r` on that make's own file, three tries),
  the MANIFEST's hash still deciding.

## 13. Stage 7 in detail (01/12): the server without PHP

Choice 4 (a), with one change of place: the removal is a step of the PHP page's guide, right after stage 3's (every
site to the jails), instead of the Updates page, so that the guide is one card; the Updates page simply no longer lists
the server's PHP packages once they are gone.
- **The server's PHP removed** (`system/HostPhp`, the PHP page's "Remove this server's PHP", `host_php_remove`, a job
  with the package turn, confirmed `REMOVE` in the request as well as on the page, in the audit log as
  `PHP_HOST_REMOVED`). Refused before anything while the sites have not moved, a site still runs on it, its PHP-FPM
  runs, the default version's jail is not running, or another package of the server depends on its packages (pkg delete
  would take that one away too: it is named). Then: "Default" written in the panel's settings (until then it could mean
  the server's PHP), the server's PHP configuration (php.ini, PHP-FPM's, its pools, the scan folder; regular files only,
  never through a link) copied into root's folder (`/var/db/daemoxcp-web/php-jails/host-php`, rwx------), the packages'
  names and which were locked recorded; the locked ones unlocked with the list to lock them again written first
  (PackageQueue: an interruption leaves them locked again at the next start); `pkg delete`; what it left of the
  configuration removed (it is in root's copy). If pkg delete fails halfway, what it removed is installed again and the
  locks put back: the server's PHP as it was, and nothing recorded.
- **The way back** ("Install this server's PHP again", `host_php_reinstall`, `PHP_HOST_REINSTALLED`): the recorded
  packages that are missing installed again (all of them, or those a failed removal could not put back), the
  configuration put back where pkg installed none, the locks put back, its PHP-FPM left off: the sites stay in their
  jails, and stage 3's way back moves them if wanted.
- **A new version's jail without the server's PHP** (`PhpJails.reference`): its extensions and php.ini from the
  default version's jail (the owner's settings from the PHP page), or another jail running; with none, the panel's own:
  the extensions and php.ini the installer gave the server's PHP (256M, 64 MB uploads, five minutes, the server's time
  zone, no sessions folder of the server's: each site's pool has its own).
- **A new server**: the terminal menu's step 3 installs nginx only, then makes the default version's jail (PHP 8.4,
  choice 3) and sends every site to come there (`SitesToJails.fresh`); if the jail cannot be made, PHP is not marked as
  installed and the step can be run again. MySQL comes after nginx in the menu: a site goes into a jail without MySQL's
  socket folder when MySQL is not installed, and the menu's MySQL step then moves its socket and mounts the folder in
  every jail that holds sites (`SitePhp.mysqlToJails`).
- **The versions list** shows the jails' PHP (the newest, and every version with its own) when the server has none.
- **Found on the way, fixed**: a jail made from the PHP page got the panel's cron (its system crontab, its allow file)
  only at the panel's next start, running FreeBSD's periodic jobs until then: the making now sets it up. A removed
  jail's console log (`/var/log/jail_console_<jail>.log`) is removed with it.
- **Measured on the VM** (the test kit's `hostphp.js` and `hostphp-newjail.js`): the server's 19 PHP packages (all
  locked, the owner's choice) removed from the PHP page in 4 s with requests running on site1 (33, all answered 200);
  the 11 other locks untouched; the configuration in root's folder; Default written down as 8.4; the Home, Updates,
  Server and PHP pages answering, the PHP page's chooser listing only the jails; nothing of PHP left in
  /usr/local/etc. The empty PHP 8.5 jail removed and made again from the PHP page: its extensions from 8.4's jail (17
  of its 18: OPcache is in 8.5's core) and the same php.ini. The way back in 6 s: the same 19 packages and locks,
  php.ini as it was, PHP-FPM off, site1 answering from its jail (47 requests, all 200). Removed again, the state a
  server ends in; the audit log of each. Two panel restarts without PHP on the server: the first set up the remade
  jail's cron (the fix above), the second did nothing.
- **Still to see**: a new server installed from the README, with the terminal menu's step 3 making the jail: in stage
  8's round, on a VM reset to a fresh FreeBSD.

## 14. Stage 8 (01/12): the documentation and the full round

- **The documentation** (README.md, README.it.md): PHP is installed in the jails, never on the server; each site's
  pool runs in its version's jail, the PHP-FPM master as the jail's root; the stack lists PHP 8.4 and 8.5 in their
  jails; ZFS is now **required** (each jail is a dataset, snapshotted before its updates; without ZFS the panel refuses
  to make one), about 550 MB of disk for each jail; where things are: the jails' datasets, their configuration and
  fstab, the jobs' logs and the server's PHP configuration kept for the way back, MySQL's socket folder.
- **At the server's start**: rc starts nginx and the jails in the same round, and nginx can answer before a jail's
  PHP-FPM, the sites answering 502 meanwhile: some 30 seconds on the stage 3 bench, about one second on the clean
  install (measured: nginx's first answer 17 s after the boot, a 502; site1 200 at 18 s; the panel at 20 s). Left as it
  is: making nginx wait for the jails would only turn those 502s into refused connections for the same time.
- **The full round, done on 01/12** (the VM reset by the owner to a fresh FreeBSD 15.1, then the README step by step,
  in a real terminal for the menu): freebsd-update to 15.1-RELEASE-p7 and a reboot, packages, Java, /proc; the jar
  built with `tools/build-jar.sh`; the menu's options 1, 2 (the panel's name and certificate files), 3 (nginx, then PHP
  8.4's jail with the panel's own extensions and php.ini: no PHP package on the server, nothing in /usr/local/etc), 4
  (MySQL 8.4), 5 (Kafka 4.3.1 with Debezium, authentication on), 7 and 8; the first sign-in with the console's code,
  a passkey; "Install and enable" from the Server page and the service started (the root, web and work parts each as
  its user); three sites created from the "Add virtual host" page, each straight into PHP 8.4's jail as its own user,
  MySQL reached as "localhost" from the jail. Then the suite (100 classes, the real files, pf and the services
  unchanged, 52 pages, the browser tests), the flows of stages 1 (PHP 8.5's jail from its button, 153 s), 4 (the PHP
  page by version, the default to 8.5 and back with every request answered), 5 (cron in the jails) and 6a (an update,
  the way back, an update), and two reboots. Stages 3 and 7 move a server that had PHP of its own: their flows ran on
  the bench of before.
- **Found by the round, fixed**: the console's MySQL has a my.cnf that includes no conf.d (it appears only once MySQL's
  TLS is set up), so a site went into its jail without MySQL's socket (before stage 7, the move was refused): MySQL is
  now told by its my.cnf, the panel makes conf.d with its `!includedir` line, and the menu's MySQL step moves the
  socket at once. The console's message window cut long sentences at the terminal's edge: it wraps them. The nginx
  installer printed colour codes as text. The add-site page's example domain was an Italian word. Two tests assumed the
  bench of before (a kafka user, the panel's Cloudflare list).
- **Seen, for the template work that follows** (not PHP): the pages have `<div id="main">` instead of a `<main>`
  landmark (r9), some decorative icons without `aria-hidden` (the Server page's autostart buttons), the Kafka page's
  placeholders "username" and "password" not in the language files.
- **Still to come**: the rehearsal from the old panel's state, with the release, before the production server: it needs
  the final version.
