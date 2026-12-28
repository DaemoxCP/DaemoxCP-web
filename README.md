<div align="center">

<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/daemoxcp-web-logo-dark.svg">
    <img src="docs/images/daemoxcp-web-logo-light.svg" alt="DaemoxCP Web" width="360">
  </picture>
</h1>

**A native web hosting control panel — for the [FreeBSD](https://www.freebsd.org)® operating system.**

nginx · PHP-FPM · MySQL · Apache Kafka® + Debezium · fail2ban · Cloudflare

<sub>FreeBSD is a registered trademark of The FreeBSD Foundation. DaemoxCP is not affiliated with, sponsored or endorsed by The FreeBSD Foundation. Other names belong to their owners: [TRADEMARKS.md](TRADEMARKS.md).</sub>

`FreeBSD 15.1+ only` · `amd64 / arm64` · `Java 25` · `AGPL-3.0` · `no Docker, no Linux layer` · `passwordless sign-in`

<a href="https://buymeacoffee.com/pietrogdamico"><img alt="Buy me a coffee" src="https://img.shields.io/badge/Buy%20me%20a%20coffee-FFDD00" /></a>
<a href="https://www.paypal.com/paypalme/pietrogdamico28"><img alt="Donate with PayPal" src="https://img.shields.io/badge/PayPal-donate-00457C" /></a>
<a href="https://www.patreon.com/cw/pietrogdamico"><img alt="Donate with Patreon" src="https://img.shields.io/badge/Patreon-donate-000000" /></a>

[News on Telegram](https://t.me/DaemoxCP) · [Chat on Telegram](https://t.me/DaemoxCPchat)

**English** · [Italiano](README.it.md)

Written: 17 November 2026 · Last changed: 28 December 2026

<img src="docs/screenshots/en/home.png" alt="The DaemoxCP Web dashboard: the services, the sites and what there is to do on the server" width="900">

</div>

> [!IMPORTANT]
> **DaemoxCP Web runs on FreeBSD, and only on FreeBSD 15.1 or later.** It is built around the FreeBSD base
> system: `pkg`, `rc.d`, `pf`, `bectl`, `freebsd-update`, `newsyslog`. It does not run on Linux, macOS, other
> BSDs or FreeBSD 14 and earlier, and there is no plan to make it.

> [!NOTE]
> DaemoxCP Web is the sibling of [DaemoxCP Mail](https://github.com/DaemoxCP/DaemoxCP-mail), made the same way:
> 1.0.0 is its first public release.

---

## Contents

- [What it is](#what-it-is)
- [What it does](#what-it-does)
- [Screenshots](#screenshots)
- [Requirements](#requirements)
- [The stack](#the-stack)
- [Security model](#security-model)
- [What it changes on your server, and how to remove it](#what-it-changes-on-your-server-and-how-to-remove-it)
- [Installation](#installation)
- [Keeping it up to date](#keeping-it-up-to-date)
- [Kafka and Debezium](#kafka-and-debezium)
- [Coming from FreeBSD Web Panel](#coming-from-freebsd-web-panel)
- [Reference](#reference)
- [Support the project](#support-the-project)
- [Credits and license](#credits-and-license)

---

## What it is

DaemoxCP Web turns a FreeBSD server into a web host and runs it from a web panel. It installs nginx and MySQL from
FreeBSD packages, and PHP in FreeBSD jails, one per version, each with the official packages of that version; it
creates the sites, gives each site its own system user and the PHP version it chooses, and manages databases,
certificates and backups. For the sites that need it, it adds a change-data-capture pipeline from MySQL to Kafka with Debezium.

It is **native**: every service is the FreeBSD package, under FreeBSD's `rc.d`, configured where FreeBSD expects
it. It is **careful**:

- the configurations of nginx, PHP-FPM, MySQL and the firewall are checked, before they are used, by the program that
  reads them (`nginx -t`, `php-fpm -t`, `mysqld --validate-config`, `pfctl -nf`);
- a site that would not start is put back as it was;
- deleting a site never deletes its files.

---

## What it does

**Sites**
- **Sites on nginx, drawn from one template**: each site's settings (its names, its certificate's source, HSTS, the
  headers, the caching, PHP's error settings) are kept in the panel's database, and its nginx file is drawn from them,
  checked, tested with `nginx -t` and put back as it was when nginx refuses it. The last three copies of each file are
  kept outside nginx's folder. A file edited by hand is drawn again from its settings, and the lines the drawing does not
  keep are recorded and shown by the site check, never merged. Create, edit, draw again, check, static file caching
  and per-site PHP error settings.
- **HTTPS of today on every site**: HTTP/2; Mozilla's intermediate TLS profile (TLS 1.2 and 1.3, forward secrecy only,
  and the post-quantum key exchange X25519MLKEM768 where nginx's OpenSSL has it); the certificate's chain actually
  sent; OCSP stapling when the certificate names a responder; HSTS for two years with the subdomains (the preload list
  chosen per site) and the usual security headers (the site's page can turn off `X-Content-Type-Options`,
  `Referrer-Policy` and `X-Frame-Options`, for a site that sets its own); the visitor's real address behind Cloudflare.
- **Certificates from Let's Encrypt through Cloudflare's DNS**, with no port 80: acme.sh runs as a user of its own,
  `acme`, which never holds Cloudflare's token nor a site's private key (the panel writes and removes the TXT records
  itself, and makes the key and the request as root). Renewed by the panel. The end of each certificate is on the Sites
  list, on the site's page and in the periodic report, which names the ones ending within 21 days. A certificate of
  your own, pasted and checked against its key and its names, or the parent site's (whose key the server copies, never
  the page), still works.
- **A new site in one job**: the form asks for the name, the aliases, the PHP version and the certificate's source;
  everything is checked before anything is made, with Let's Encrypt the certificate comes first, and any failure undoes
  all of it. **Deleting a site** archives its nginx file and its crontab, removes its system user, its pool and the
  Cloudflare records nothing else depends on; its folder stays, closed to everyone but root.
- **The sites' pages run without root**: in the panel's work part, as `daemoxcp_work`. Root does only a closed list of
  operations for them, each checked, at most once per request, and writes their audit lines. Cloudflare and the name
  servers are asked by the work part, never by root (measured with pf's counters: root sends them no packet).
- **One system user per site**: each site's PHP runs in its own PHP-FPM pool, in the jail of its PHP version, as that
  user, with its own socket, temporary files, sessions and logs. A site cannot read another site's files, nor its own TLS key. Its cron jobs
  run as the same user.
- **File manager**, limited to the site's own files: find them by name, edit, upload (up to 4 GB each, also by dropping
  them on the page), download, move, copy, rename and delete them, one or several at once; open a `.zip` archive; go back
  to one of the last 10 versions of a file saved or replaced from the panel. It works as the site's user, not as root, so
  it can do only what the site itself could do. It shows symbolic links but never opens or goes through them: deleting a
  folder deletes the links in it, never what they point to.
- **Permissions of the files**, in words (normal, private, read-only, locked) or one by one, for one item or for
  everything in a folder. The panel refuses those that would let the web server write or another site read, says which
  items are more open than that, and closes them with a button. A file that is replaced keeps the permissions it had.
  Every night the panel looks at them all by itself and closes what is too open; what you closed further stays closed.
- **FTP users**, for whoever works on a site with an FTP program; off until you turn it on. Each one has a name of its own,
  a password the panel makes and shows once, and sees only its site's public files, or one folder of them. Always
  encrypted (FTP with explicit TLS), with a Let's Encrypt certificate for a name of its own or with the server's. You say
  from which IPv4 and IPv6 addresses each user may enter; for every other address the ports do not answer.
- **Site backups**. The site's user archives its folders and root adds only `ssl/`; links are stored as links. The
  archives are readable by root only; the SQL dumps and the SQL files to import, by the panel's work part.
- **Cron**: the site's jobs, with a log of each run. Root's crontab, and that of any other account with uid 0 (such
  as FreeBSD's `toor`), is shown but read-only: every line of it would be a command as root. So is the web part's own
  user's, `daemoxcp_web`: its lines would run as the panel's web part.
- **PHP**: the PHP-FPM configuration, as text. PHP-FPM's master runs as root, so the lines that would make it load or
  open something are refused, with their line number: an extension with a path or not installed, `extension_dir`, a
  preload, `include`, logs outside `/var/log`, a pool user other than `www`.
- **PHP versions, each in a jail of its own** ([PHP-JAILS.md](docs/design/PHP-JAILS.md)): on FreeBSD two PHP versions cannot be
  installed side by side, so each version the sites may choose gets a thick jail, a whole FreeBSD with that PHP inside,
  in a ZFS dataset of its own. The PHP page installs and removes them: FreeBSD's base from the release, checked
  against its `MANIFEST`, patched to the host's level, the version's packages with the extensions the host's PHP has,
  started at every boot. The versions offered are the two newest final ones in FreeBSD's repository.
- **Each site chooses its PHP version** on its page: "Default (PHP 8.4)", which follows the default version, or a fixed
  version, or, until the sites have moved, the server's own PHP. In a jail the site has its user with the same UID and
  GID, its own `public_html`, `tmp` and `site_logs` mounted at the same path, nosuid (never its logs, its keys, nor the
  other sites' folders), its pool, and MySQL's socket folder read-only. The move: the new pool first, nginx tested and
  reloaded, the old pool removed only once nginx's workers of before have ended: no request is lost (measured: 120 requests during each move, all answered). The first
  site moved into a jail moves MySQL's socket to `/var/run/mysql/mysql.sock` (MySQL restarted once; PHP's default socket
  names it, on the server and in the jails, and MySQL's other clients read it from its configuration).
- **Every site to the jails, as a guided step** on the PHP page: the default version's jail made if it is not there,
  each site on the server's PHP moved to "Default" one at a time with the same move, then the server's PHP-FPM switched
  off and stopped; from then on a new site goes straight to the default version's jail, and the server's PHP is no
  longer a choice (the server refuses it too). A site that does not move stays where it was, named, with the server's
  PHP-FPM left on for it. The way back, while the server's PHP is installed, moves every site back. The Home's PHP-FPM
  state and buttons follow: once moved they are the jails'. Each step is in the audit log.
- **The server without PHP**: once every site runs in a jail, the PHP page offers to remove the server's own PHP
  packages (refused while a site is still on it, its PHP-FPM runs, the default version's jail is not running, or another
  package needs them, named). Its configuration is kept in root's folder first and the packages' locks are put back on
  any failure; the way back installs the same packages again with their configuration and locks, its PHP-FPM left off.
  From then on a new version's jail takes its extensions and php.ini from the default version's jail (the owner's
  settings from the PHP page), or the panel's own when there is none. A new server never gets PHP on it: the terminal
  menu's step 3 installs nginx and makes the default version's jail (PHP 8.4), and a server without MySQL still puts
  its sites in the jails (installing MySQL afterwards gives them its socket).
- **The PHP page by version**: a chooser at the top (the server's PHP, each version's jail, with Default and how many
  sites each serves) and every control on the PHP chosen: php.ini and its quick settings (checked against that
  version's own extensions), the extensions (`pkg -j`), OPcache, the error log, the copies of before, PHP-FPM's state,
  restart and reload. The default version is chosen there: the sites on Default follow it one at a time, and if one
  cannot, the default of before comes back. The panel reads and writes a jail's files from outside without ever
  following a link the jail could have put there, and changes the jail's users and rc.conf from inside it. Every change
  is in the audit log, the Home's service buttons too.
- **Each site's cron where its PHP runs**: a site in a jail has its crontab in that jail, run by the jail's cron as the
  site's user with the jail's PHP. The Cron page reads and writes it there and says so, "Run now" runs it there, and
  when a site moves its crontab follows it (installed in the new place before it is taken from the old one). Each jail
  runs cron with a system crontab of the panel's (log rotation only) and its own list of who may use crontab.
- **The PHP jails' updates** on the Updates page: each jail's FreeBSD next to the server's, its packages to upgrade and
  the vulnerable ones; "Update" takes a ZFS snapshot of the jail first, brings its FreeBSD to the server's patch level
  (`freebsd-update -j`) and its packages up to date (`pkg -j`), and reloads its PHP-FPM without losing a request. If a
  step fails, the jail goes back to the snapshot; "Go back" puts it back by hand, keeping the sites' crontabs. Once the
  server is on a newer FreeBSD release, "Release upgrade" takes the jail there too (`freebsd-update -j -r`, with the
  panel's own configuration that never stops on a merge, so the files the panel changed in the jail stay as they are;
  across a major version its packages reinstalled for the new one), after a snapshot and with the same way back.
- **Cloudflare**: DNS records follow the virtual hosts. A new subdomain gets every address record of its parent,
  the A and the AAAA, each with its proxy setting. Deleting a site removes only the records nothing else depends on:
  nothing that serves mail, another site or an SPF rule.

**Databases**
- MySQL **databases and users**, with generated passwords and the privileges each user needs.
- **SQL import and export**, **empty a database**, a **primary key check** (tables without one break replication
  and CDC).
- **MySQL configuration**: who reaches it from outside (only this machine, a list of addresses and names, everyone), TLS for MySQL, and the settings Kafka/Debezium need.
- **MySQL 8.0 → 8.4 migration**, with a copy to go back to.

**Kafka**
- Kafka 4 (KRaft, no ZooKeeper) and Kafka Connect with **Debezium**, for change data capture from MySQL.
- Connectors from presets, broker and memory settings, snapshot progress and space, diagnosis and repair,
  maintenance and upgrades, full reset. Each connector logs in to MySQL with a user of its own, and the sites' users
  have no replication rights ([Kafka and Debezium](#kafka-and-debezium)).

**Server**
- **Updates** of FreeBSD and the packages, with the hosting packages protected against a plain `pkg upgrade`, the
  package branch (`quarterly` or `latest`), and upgrades to a new FreeBSD release.
- **fail2ban** guarding the panel's sign-in, the **real client address** behind Cloudflare, the **panel
  autostart**, scheduled **reboots**, **periodic reports** by email.
- **The periodic report** (*Settings* › *Periodic email report*): what there is to do first, sorted by urgency, then
  the state of the server. It goes out every day, every Monday or on the 1st of the month, at the hour you choose in
  the server's time, through an SMTP server you choose: TLS or STARTTLS with its certificate verified, clear text
  only towards this machine. If the panel was off at that moment, it goes out once when it is back. A failure is
  retried six hours later, and a refusal for good (a 5xx) at the next date. *Send now* sends one at once without
  moving the schedule. Every change of its settings and every send is in the audit log.
- Sign-in without passwords: **passkeys** (WebAuthn), one-time codes by email, or a code from the server console.
  Administrators with roles.
- Interface in **English and Italian** (another language is one more file: see [Languages](#languages)).

---

## Screenshots

<table>
<tr>
<td width="50%"><img src="docs/screenshots/en/login.png" alt="Sign-in page: passkey, a code by email, or a code from the server console"><br><sub>Sign-in: a passkey, a code by email, or a code from the server console. No passwords.</sub></td>
<td width="50%"><img src="docs/screenshots/en/sites.png" alt="Sites page: each site with its PHP version and its certificate"><br><sub>Sites: each one with its PHP version and its certificate.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/en/site.png" alt="A site's page: its PHP version, how PHP shows its errors, and the caching of static files"><br><sub>A site's page: its PHP version, how PHP shows errors, the caching of static files.</sub></td>
<td><img src="docs/screenshots/en/files.png" alt="File manager: the folders of a site as a tree, its files in a table with who can open each one, and what can be done with those chosen"><br><sub>Files: the folders as a tree, who can open each file, and what to do with those chosen.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/en/ftp.png" alt="FTP users page: the FTP server with how to connect to it, and each user with its site, its folder and the addresses it may enter from"><br><sub>FTP users: who may work on a site with an FTP program, from which addresses, always encrypted.</sub></td>
<td><img src="docs/screenshots/en/php.png" alt="PHP page: each version in a jail of its own, with the sites it serves"><br><sub>PHP: each version in a jail of its own, and the sites it serves.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/en/databases.png" alt="Databases page: MySQL databases and users"><br><sub>Databases: MySQL databases and users.</sub></td>
<td><img src="docs/screenshots/en/updates.png" alt="Updates page: Update the server, FreeBSD, the packages and the PHP jails"><br><sub>Updates: the whole server in one job, with protection and a way back.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/en/server.png" alt="Server page: the check of the installation, the scheduled reboot, the limits of each site, the login guard (fail2ban) and the panel autostart"><br><sub>Server: the check of the installation, the scheduled reboot, each site's limits, fail2ban and the panel autostart.</sub></td>
<td><img src="docs/screenshots/en/home-dark.png" alt="The dashboard in the dark theme"><br><sub>Dark theme.</sub></td>
</tr>
<tr>
<td colspan="2" align="center"><img src="docs/screenshots/en/mobile-home.png" alt="The dashboard on a phone" width="260"><br><sub>On a phone.</sub></td>
</tr>
</table>

<sub>Screenshots from a test server with test domains (`*.test`). The addresses are the ones reserved for
documentation (`203.0.113.0/24`, `2001:db8::/32`).</sub>

---

## Requirements

| What | Needed |
|---|---|
| Operating system | **FreeBSD 15.1-RELEASE or later**, amd64 or arm64. Nothing else. FreeBSD 15.0 reached its end of life on 30 September 2026 and no longer gets security fixes. In FreeBSD's installer choose **Distribution Sets**: on a base system installed as *Packages* (pkgbase) the panel works, but FreeBSD's own updates are yours to install. |
| File system | **ZFS**: each PHP version's jail is a ZFS dataset, snapshotted before its updates; the panel's upgrades use boot environments. Without ZFS the jails are refused. |
| Disk | besides the sites and MySQL, about 550 MB for each PHP version's jail (a whole FreeBSD userland and that PHP). |
| Memory | at least 2 GB, and what your sites and MySQL need. With Kafka 8 GB: Kafka and Kafka Connect get an eighth of the memory each when they are installed, and Connect works better with 1–2 GB (the *Kafka* page changes both). |
| Network | a public address. IPv4, or IPv4 and IPv6, is the simplest; with IPv6 only the sites work too, but GitHub has no IPv6 address: the panel's files are downloaded on another computer and copied over. |
| Cloudflare | **recommended, not required** (the free plan is enough). With a site's domain on Cloudflare the panel writes its DNS records and gets and renews its Let's Encrypt certificate. [Without Cloudflare](#without-cloudflare) says what changes. |
| Access | root, from a user of yours with an SSH key. |
| Java | OpenJDK 25 (`pkg install openjdk25`). |
| A name for the panel | passkeys need the panel to be reached by a domain name, not a bare IP address. |

DaemoxCP is tested on virtual machines in [UTM](https://mac.getutm.app) (open source); its author runs it on servers at
Hetzner, behind Cloudflare. You need none of the three: any server or virtual machine with what the table says is fine.

---

## The stack

| Component | Role | Listens on |
|---|---|---|
| **nginx** | the sites | 443; 80 only to send `http://` to `https://`, when turned on |
| **PHP-FPM 8.4, 8.5** | one FreeBSD jail per version; one pool per site, in its version's jail, as the site's user | Unix sockets in the jails |
| **MySQL 8.4** | the sites' databases | 3306 (local; from outside only as you choose on the MySQL page) |
| **Kafka 4 (KRaft)** | broker and controller in one process | 9092, 9093 |
| **Kafka Connect + Debezium** | change data capture from MySQL | 8083 |
| **fail2ban** | bans from the panel's sign-in log | — |
| **pure-ftpd** | the sites' FTP users, closed in a jail; only when turned on | 21, 2100-2199 |
| **DaemoxCP Web** | the panel | 2096 |

---

## Security model

| What | Runs as | Notes |
|---|---|---|
| **DaemoxCP Web**, root part | `root` | It manages the machine: packages, services, sites, users. It also decides the sign-in: it checks the passkeys and the codes, keeps the sessions and writes the administrators. It opens no network port: it serves only the web part, over a unix socket (`/var/run/daemoxcp-web/root.sock`, which only the web part's user can open) |
| **DaemoxCP Web**, work part | `daemoxcp_work` | The pages that need no root moved here, one area at a time (ROOT-REDUCTION.md; so far the Cloudflare accounts, the database pages, the SQL import and export, the Kafka page's connectors, with their creation and deletion, topics and presets, the MySQL page's reads, the sites' pages and the file manager): their code runs as this user, with only the secrets they need, so a defect in it gives this user, not root. What they still need root for (an audit line, the passkey confirmation, a file to import that root left unreadable) they ask over a socket of root's for it alone (`/var/run/daemoxcp-web-ops/ops.sock`), and only while the administrator's request that needs it is in flight, or, for the job that request started, within 30 minutes of its end. It opens no network port: the root part forwards it the requests it has checked, over a unix socket of its own (`/var/run/daemoxcp-web-work/work.sock`, which only root can open), with who signed in, never the session. If it does not start, its pages say so and why, and nothing falls back to root |
| **DaemoxCP Web**, web part | `daemoxcp_web` | The panel's port (2096), the sign-in page and the pages of the menu, asking the root part whether each session is valid. From someone not signed in, only the sign-in's own requests reach the root part (the passkey's answer, the code typed), checked by the closed list; every other request goes there only with a valid session |
| nginx master | `root` | opens the web ports, reads the TLS keys |
| nginx workers | `www` | serve the requests |
| acme.sh | `acme` | orders and renews the sites' Let's Encrypt certificates; it never holds Cloudflare's token nor a site's private key |
| PHP-FPM master | `root` of its version's jail | runs no pages: creates each site's pool and socket. The jail sees only its own sites' `public_html`, `tmp` and `site_logs`, mounted at the same path without setuid, and MySQL's socket folder read-only |
| each site's PHP pool | the site's own user, in the jail | named after the domain; it owns the site's files |
| MySQL | `mysql` | |
| Kafka, Kafka Connect | `kafka` | |
| fail2ban | `root` | it controls pf and reads the logs |
| pure-ftpd, when turned on | `root` of a jail without a shell, then the site's own user | the jail holds only its program and the `public_html` of the sites with an FTP user, nothing can be run from them; each connection becomes the site's user once it has signed in |
| the program that says who enters by FTP | `daemoxcp_ftp` | outside the jail; it reads only the list of the FTP users, with their passwords as HMAC-SHA256 under a key of this server, never the passwords |

**Sign-in and data**
- **No passwords and no default credentials.** An administrator signs in with:
  - a **passkey**;
  - a **one-time code** sent by email;
  - a **12-digit code** from the server console, the way back in when passkeys and email are lost.
- **Secrets are kept outside the database**, in `config/panel-secrets.properties` next to the jar, readable by
  root only. They are:
  - the MySQL root password and the SMTP password;
  - Kafka's passwords and that of Debezium's keystore, where Kafka is installed;
  - the panel's TLS private key;
  - the keys that encrypt (AES-256-GCM) the stored MySQL user passwords and the Cloudflare tokens, and the
    sign-in's own key for the administrators' email.
- **The web part has a secrets file of its own**, `config/web-secrets.properties`, which the root part writes: the TLS
  key only. Not the sign-in's keys nor the SMTP password: the root part signs in and sends the codes.
- **The work part has a secrets file of its own**, `work-config/work-secrets.properties`, which the root part writes:
  the key that encrypts the Cloudflare tokens and the sites' MySQL passwords, the MySQL root password for the database
  pages, and the password of Kafka Connect's API for the connectors. Its data (`work/`, with its database `work.db`:
  the Cloudflare accounts, the sites' MySQL users) is its own, 0700; the root part never opens it, and asks the work
  part for what it needs.
- **Whoever took the web part over could not make themselves an administrator**: no sign-in database, no session of
  its own, no say in who signed in or confirmed. They could act only while a real administrator is signed in, within
  that one's role: that limit stays as long as the browser talks to the web part.
- **The web part runs no system command**: every process of the panel starts in one place, which refuses them all
  in the web part, and a test of the repository fails on any other. It forwards only the closed list below.
- **The panel's own files are private; what it starts behaves as at boot.**
  - The panel starts with umask 077 however it is started (at boot, by its update program, from its own page): its
    rc.d script sets it, and `daemoxcp_web_umask` in `/etc/rc.conf` changes it. What it writes itself is readable by
    root only, unless it gives other rights on purpose. Its web part and work part keep 077 too.
  - Every program it starts gets 022, the umask rc gives every service at boot: a service restarted from the panel,
    an installer, a cron job run now behave exactly as after a restart of the server.
  - Kafka's topics and logs (`/var/db/kafka`, `/var/log/kafka`, 0700) and MySQL's data (`/var/db/mysql`, 0750) are
    closed to the other users of the machine at every start: the topics hold rows of the sites' databases.
- **The root part accepts a closed list from the web part**: each route with its methods, each value with its shape.
  What goes into a command, a path or a configuration of root's (a site, a package, a database, a file name, a
  certificate) must have its strict shape, or the request is refused before any handler.
- **The panel's database** (`database/daemoxcp-web.db`) is readable by root only, and so is `database/auth/`, with the
  administrators, their passkeys and the one-time codes.
- **MySQL client certificates, revoked one by one.** Each MySQL account of the sites has a certificate of its own
  (`configurations_files/mysql/ssl/accounts/<account>/`, 0750 and 0640, group `daemoxcp_work`): the site has its copy,
  and the panel's SQL import connects with it. An app that needs a client certificate gets its own, downloaded from
  the MySQL SSL page, where each one can be revoked on its own: the panel keeps a list of revoked certificates signed
  by its CA (`ca-crl.pem`, MySQL's `ssl_crl`), MySQL refuses a revoked certificate from then on, and the others keep
  working. Until 30/11/2026 the panel kept a copy of the last certificate made, with its key, where every user of the
  machine could read it: at its start the panel revokes it and removes it by itself. With an imported CA there is no
  list: its certificates are revoked by whoever owns it. When the panel's CA changes, Debezium's own client
  certificate is made again with it, and the connectors that use it are restarted.
- **The panel answers only to its own name.** Its sign-in failures go to `/var/log/daemoxcp-web-auth.log`, which
  the `daemoxcp-web-auth` fail2ban jail reads. After five failures in ten minutes, the address is blocked for an
  hour:
  - in pf, on every port;
  - by the panel itself, which answers 403. When the panel's name goes through Cloudflare's proxy, pf only sees
    Cloudflare's addresses, never the visitor's, so the panel's own block is the one that counts. An IPv6
    address is blocked with its whole /64.
- **Dangerous operations ask who you are first**: packages, updates and the system, the services (PHP, MySQL, Kafka),
  the panel's settings and the administrators; a site's edit form (its names, its certificate and key), its deletion
  and its key; deleting and downloading a site backup; the FTP users and their server; the Cloudflare accounts; your
  own passkeys and email. Confirm with your passkey, with a code by email, or with a code from the server console
  (`java -jar daemoxcp-web.jar --access-code <name>`); it lasts 5 minutes, for that session only. Every question has
  Cancel first, so Enter and Esc say no.

**Network**
- **pf lets in only what is needed**, written by the panel at every start: SSH on the ports sshd uses (left exactly
  as it was), the sites (443), the panel (2096, only from Cloudflare's addresses when its name goes through
  Cloudflare), and MySQL only as the MySQL page says (below). Outgoing, everything passes, except
  what the sites' programs must not reach: port 25 of any server (mail goes out through a provider, on 465 or 587), and
  the panel, Kafka and the FTP server on this machine; and the provider's metadata service answers only root. If `/etc/pf.conf` has
  rules of your own, the panel leaves it as it is and says so in its log.
- **Port 80 is closed by default.** Behind Cloudflare's proxy, Cloudflare itself sends `http://` to `https://`
  (*Always Use HTTPS*) and reaches the server on 443. For names whose DNS points straight at the server, turn on
  *Settings* › *Port 80 (http://)*. Then one nginx server on 80, IPv4 and IPv6, answers every name with a 301 to
  the same address over `https://`, and pf lets 80 in. It serves nothing else.

  With Cloudflare's SSL mode *Flexible* the redirect would loop: use *Full (strict)*. The certificates use the DNS
  challenge, so they never need port 80.
- **FTP is closed by default.** Turned on, pf lets its ports (21, and 2100-2199 for the files) in only from the addresses
  of its users; from everywhere only if you make a user that may enter from anywhere, and then fail2ban keeps out for an
  hour who fails ten times. On 2100-2199 only the processes of a site with an FTP user are reached, and the sites'
  programs do not reach port 21 from the server itself. A client that does not encrypt is refused before it sends its
  password. Cloudflare's proxy does not carry FTP: a name for it shows the server's address, so the page also offers the
  server's own certificate, without a name.
- **MySQL listens only on 127.0.0.1**, without the X protocol (33060), until you choose otherwise on the MySQL
  page, in *Who reaches MySQL from outside this machine*:
  - *Only this machine*, the default: the sites and the panel.
  - *Only the addresses, networks and names of the list below*: MySQL listens on every IPv4 and IPv6 address
    (`bind-address = *`), and pf lets in only the addresses, networks and names of the list below it. A name
    (`home.example.net`) is resolved when you add it and again every 5 minutes, and its addresses get in. If it stops
    resolving, the addresses it had stay for up to a day. Use a name only you control: whoever controls its DNS decides
    who gets in. No entry: nobody from outside.
  - *Everyone*: pf lets every address in. The list stays saved for when you choose it again.

  Encryption and the client certificate are yours to choose, on the *MySQL SSL* page: TLS required or optional,
  and a client certificate signed by the panel required or not for the users open to outside. The MySQL page says
  which apply, and warns when only the password protects MySQL from everyone, or when a password may travel in
  clear text. Each site's MySQL user is opened to outside one by one, on the databases page. A server whose
  `bind-address` is `0.0.0.0` (written before 26 November 2026) listens on IPv4 only, and the page says so: choose
  *Only this machine*, then your choice again.
- **The sites answer on IPv4 and IPv6**: every virtual host has `listen 443 ssl;` and `listen [::]:443 ssl;`. A name
  with only an AAAA record, or proxied by Cloudflare over IPv6, would otherwise get "connection refused" (Cloudflare's
  error 521). A site made before 26 November 2026 is drawn again from its settings at the panel's first start, the IPv6
  line with it, after an `nginx -t`.
- **A server with IPv6 only works too.** The panel's own connections go out over IPv6 when the server has no IPv4
  default route: Cloudflare's API, Cloudflare's address lists and the report's mail server. Java tries only the
  first address of a name, IPv4 by default, so before this they failed at once with "Network is unreachable". A server
  with IPv4 keeps going out over IPv4 first, as before. The panel looks at the routes when it starts: after adding or
  removing IPv4, restart it. The report's mail server is also tried on its other family when the first one does not
  answer. GitHub has no IPv6 address, so a server without IPv4 cannot check for new releases, and the page says so.
- **The host fields take an IPv6 address**: MySQL's public address, the report's mail server and the panel's address
  in the console. Write it bare (`2001:db8::10`) or in brackets; the panel keeps it in its short form and puts it in
  brackets wherever it goes into a URL (`jdbc:mysql://[2001:db8::10]:3306`). The MySQL server of a Kafka connector is
  the exception: Debezium takes only names and IPv4 addresses there, so for a MySQL reached over IPv6 write a name with
  an AAAA record, and the connector connects over IPv6.
- **The server's addresses, IPv4 and IPv6, and the way between them** (*Settings* › *Server addresses*). The card
  shows what the server has in each family (address, default route, whether it reaches the internet) and guides it,
  one step and one button at a time, to IPv4 and IPv6, IPv4 only or IPv6 only, and back:
  - adding IPv6: the address and the route while the server runs, IPv4 untouched; a check that IPv6 reaches the
    internet; only then `/etc/rc.conf`, with a copy set aside. If the check fails, everything goes back as it was. On
    Hetzner the address and the gateway are filled in from Hetzner's own service;
  - removing IPv6, taking IPv4 back by DHCP, and cleaning what is left of IPv4 once your provider has removed it (the
    panel never removes an IPv4 that works);
  - which family the sites, the panel and an open MySQL accept. The services always listen on both; only pf
    decides, and the other family gets a refusal at once, so browsers move to the family that works without
    waiting. Nothing restarts. SSH is never part of it, and `java -jar daemoxcp-web.jar --ip-family both` puts
    both back from the terminal;
  - the steps the server cannot see (your provider's firewall, the DNS records) are confirmed by you. A step that
    would cut the connection the page comes in over waits until you come in over the other family.

  Never `service netif restart` or `service routing restart`: they would remove every address, or every route,
  including the one SSH comes in over. Each step leaves its log in `/var/db/daemoxcp-web/server-addresses/jobs/`.
- Kafka (9092, 9093, 8083) listens only on 127.0.0.1, and only the panel and Kafka Connect get in, each with its
  password: see [Kafka and Debezium](#kafka-and-debezium).
- **The panel behind Cloudflare, from your addresses only (recommended)**: its name proxied by Cloudflare, 2096 open
  at your provider only to Cloudflare's addresses, and a custom rule at Cloudflare that blocks every address but
  yours, so nobody else even sees its sign-in page (*Installation*, *Before you start*).
- **Cloudflare's addresses, kept up to date.** The panel uses Cloudflare's addresses three times: to believe the
  visitor's real address (`CF-Connecting-IP`) only when the connection comes from Cloudflare, in nginx for the same
  reason on the sites, and in pf. Once a day, ten minutes
  after it starts and then every day, it downloads <https://www.cloudflare.com/ips-v4> and
  <https://www.cloudflare.com/ips-v6>, compares them with the list in use, adds the new ranges and removes the ones
  that are gone. *Settings* › *Real address of whoever knocks* shows the list, the last check and what it changed, and
  *Check now* does it at once. A list of whom to trust must not change on any answer, so a new list is taken only if
  both downloads answered properly, every line is a valid range, none wider than a /10 (IPv4) or a /16 (IPv6), and no
  family loses more than half of its ranges at once. Otherwise the list stays as it is, and the page and the periodic
  report say why. When the only reason is that more than half of a family would go (Cloudflare may really do it one
  day), the page shows what the new lists add and remove, and *Take the new lists* takes them after you confirm who
  you are.
- **The panel's port only from Cloudflare.** When the panel's name goes through Cloudflare's proxy (it resolves only to
  Cloudflare's addresses), pf lets 2096 in only from Cloudflare's addresses, a table the update above refreshes at once
  without reloading the rest of pf. Then whoever knows the server's address cannot reach the panel straight, even if the
  rule at your provider were missing. Where the name does not go through Cloudflare nothing changes, so no panel is shut
  out of reach; if the name cannot be resolved for a moment (right after a reboot), pf keeps what it has, and every hour
  the panel looks again. To let every address in again (a name that changed, Cloudflare's proxy turned off), from the
  server's terminal, as root:

  ```bash
  cd /home/panel && java -jar daemoxcp-web.jar --panel-port everyone
  ```

  It writes pf again at once, with the panel running or not. Get into the panel, set things right, then turn it on
  again, from the terminal or from the switch on the *Settings* page:

  ```bash
  cd /home/panel && java -jar daemoxcp-web.jar --panel-port cloudflare
  ```

---

## What it changes on your server, and how to remove it

### What it changes

The panel uses FreeBSD's own packages and writes their configuration. This is everything it touches, and when. On a
server that already does something else, read it before installing.

| When | What changes |
|---|---|
| **The terminal menu or the panel starts**, from the first time | the firewall `pf`, only when the server has no `/etc/pf.conf`: SSH stays open as it was, then 443, the panel's port and what the network itself needs. A `pf.conf` of yours is never touched. A few lines in `/etc/sysctl.conf`: no user sees another's processes or makes a hard link to another's file. `/var/cron/allow`, who may use crontab: root, the people and the sites' users. `/boot/loader.conf.d/daemoxcp-web.conf`: the accounting of resources, for the limits of each site, from the next restart. Two users without a password or a shell, `daemoxcp_web` and `daemoxcp_work`. The update programs `/usr/local/sbin/daemoxcp-web-update` (the panel's) and `/usr/local/sbin/daemoxcp-web-java` (Java's), and the folder `/var/db/daemoxcp-web/` |
| **Menu, 1)** | the time zone, the clock's synchronisation, the DNS resolvers (`/etc/resolv.conf`, `/etc/dhclient.conf`) |
| **Menu, 3)** | the packages nginx, sqlite3, python3, zip, fail2ban and dotnet-host (the small launcher for a site's .NET program). `nginx.conf` is written again: of one changed by hand a copy stays beside it. PHP goes into a jail of its own, in a ZFS dataset, with its `/etc/jail.conf.d/daemoxcp_php84.conf`. The logs of the two are rotated every night, unless a newsyslog file of yours does it already |
| **Menu, 4)** | the packages mysql84-server, mysql84-client and pv, `my.cnf` and MySQL's own certificates in `/home/panel/configurations_files/mysql/`. The databases of a MySQL already there are set aside, never deleted |
| **Menu, 5)** | the package kafka with its configuration, the Debezium connector, and the server's name in `/etc/hosts` if it is not there |
| ***Panel autostart*** | the service `/usr/local/etc/rc.d/daemoxcp_web` |
| **Each site** | a user without a password or a shell, its folder in `/home/panel/`, its nginx file, its PHP pool in the jail, its logs' rotation, its limits of processes and processor in `/etc/rctl.conf`; its crontab, if you give it one |
| **A Let's Encrypt certificate** | the package acme.sh, run by its own user `acme` |
| **The FTP server**, turned on from *FTP users* | the package pure-ftpd, the service `/usr/local/etc/rc.d/daemoxcp_ftp`, the folders `/usr/local/daemoxcp_ftp/`, `/usr/local/etc/daemoxcp-ftp/` and `/var/log/daemoxcp-ftp/`, the user `daemoxcp_ftp`, a fail2ban rule. Turned off, the service and its jail go; the users stay for the next time |

In `/etc/rc.conf` it adds only the lines that start these services with the server and their settings (Kafka's memory,
the clock set at the start), and the server's addresses, if you change them in *Settings* › *Server addresses*.

**It never changes** SSH's configuration (its port, its keys, who gets in), the other users and their folders, a
`pf.conf` that is not its own, and the packages and services that are not in this table, unless you update them from
the *Updates* page. One thing to know about SSH: an address that fails the panel's sign-in five times is banned on
every port, SSH's too, for an hour.

### Removing the panel, keeping the sites

The sites do not run inside the panel: nginx, PHP's jails and MySQL go on without it, also after a restart. What stops
is what the panel did: it no longer renews the Let's Encrypt certificates, nor the certificate each site opens MySQL
with (it lasts a year at most: once it ends, MySQL refuses the site), and it no longer sends the reports. A
certificate of Cloudflare's (*Origin*) lasts years and does not need it.

As root:

```bash
cp -p /home/panel/config/panel-secrets.properties /root/   # it holds MySQL's root password (mysql_root_password)
service daemoxcp_web stop
service fail2ban stop
sysrc -x daemoxcp_web_enable fail2ban_enable
rm -f /usr/local/etc/rc.d/daemoxcp_web /usr/local/sbin/daemoxcp-web-update /usr/local/sbin/daemoxcp-web-java
pw userdel daemoxcp_web
pw userdel daemoxcp_work
mkdir -p /etc/pf-tables
grep -o '"/var/db/daemoxcp-web/[^"]*"' /etc/pf.conf | tr -d '"' | xargs -I % cp -p % /etc/pf-tables/
sed -i '' 's#/var/db/daemoxcp-web/#/etc/pf-tables/#' /etc/pf.conf
pfctl -nf /etc/pf.conf && rm -r /var/db/daemoxcp-web
cd /home/panel && rm -r daemoxcp-web.jar config database work work-config install_scripts
```

- fail2ban is stopped because its only rule is about the panel's sign-in. If you gave it others, take only the section
  `[daemoxcp-web-auth]` out of `/usr/local/etc/fail2ban/jail.local` and leave it running.
- `/etc/pf.conf` stays, and goes on protecting the server: it is yours from now on. The lines with `pf-tables` move the
  lists of addresses it reads: without them `pf` would start with no rules after a restart. If `pfctl -nf` writes an
  error the folder is not deleted: put it right first. The panel's port (`2096`) can come out of the last lines of
  `/etc/pf.conf`; then `service pf reload`.
- `/home/panel/<site>/` and `/home/panel/configurations_files/` stay: they are the sites and their configuration.
- If the FTP server is on, turn it off first, from the panel: it asks a program of the panel who may enter.

To take everything away, sites and databases included, save what you need and start again from a new server: it is quicker
and surer than undoing one thing at a time.

---

## Installation

From a FreeBSD server just created to a panel that comes back by itself after a restart. Take the steps in this order:
each one rests on those before it. The examples use `web1.example.net` and `203.0.113.10`: put your own name and address
in their place. On the server it takes about half an hour, most of it downloads.

What you need before you start:

- **A server** with FreeBSD 15.1 or later on **ZFS**, with a public address: see [Requirements](#requirements).
- **Root access**: from a user of yours who enters over SSH with a key, then `su -`.
- **A domain name** for the panel. This guide keeps it on Cloudflare (the free plan is enough), with a certificate made
  there: it is the way we recommend, and the next part explains it. If you do not use Cloudflare, read
  [Without Cloudflare](#without-cloudflare) instead.

### Before you start: the panel's name, Cloudflare and your provider's firewall

The safest way to reach the panel is only through Cloudflare, and only from your own addresses. Keep a domain only for
your panels, apart from the ones of your sites and of your mail:

| Domain (example) | What it is for | At Cloudflare | Who can open it |
|---|---|---|---|
| `example.net` | **only the panels**: `web1.example.net` for this server, and `mail1.example.net` if you also run [DaemoxCP Mail](https://github.com/DaemoxCP/DaemoxCP-mail) on another one | **Proxied** (orange cloud) | **only your addresses** |
| `example.org`, and all the others | the sites | **Proxied** (orange cloud) | everyone |

**Why a domain only for the panels.** One rule at Cloudflare then closes the whole domain to everyone but you, with no
exception to get right: a site or a webmail added later can never be closed by mistake, and a panel can never be left
open by mistake. The domain needs nothing else: no site, no mail. One is enough for all your servers.

```
you, from an address in your list ──► Cloudflare ──► your provider's firewall ──► the panel (2096)
anyone else, by the panel's name  ──► Cloudflare: blocked, not even the sign-in page
anyone, by the server's address   ──► your provider's firewall: no answer
```

1. **The panel's name.** In the panels' domain, on Cloudflare, an **A** record for `web1` with the server's IPv4 (an
   **AAAA** record with its IPv6, on a server with IPv6 only), **Proxied** (orange cloud): Cloudflare proxies HTTPS on
   2096, the panel's port. Each server has its own name. If you have no domain to keep for the panels, use at least a
   name that only the panel uses, never a site's: step 4 says how the rule changes. The menu lets you write another port
   (*Everything on one page*): behind Cloudflare it must be 2053, 2083, 2087 or 8443, and the same one goes in your
   provider's firewall and in the rule of step 4.
2. **SSL/TLS encryption mode: Full (strict)**, and an **origin certificate** for the panel's name (*SSL/TLS* ›
   *Origin Server* › *Create Certificate*). Cloudflare shows the private key only here, never again: save both, you
   paste them into the menu in step 3.
3. **Your provider's firewall**, if it has one. Hetzner Cloud does (*Firewalls*), other providers do not. It stops the
   requests before they reach the server. Inbound rules (leave outbound as it is):

   | Rule | Protocol | Ports | Sources |
   |---|---|---|---|
   | SSH | TCP | 22 (or the port your sshd uses) | **only your own address** |
   | Sites | TCP | 443 (and 80, if you turn on *Port 80* in *Settings*) | any IPv4, any IPv6 |
   | Panel | TCP | 2096 | **only Cloudflare's addresses**, published at <https://www.cloudflare.com/ips-v4> and <https://www.cloudflare.com/ips-v6> |

   This rule keeps out whoever connects straight to the server's address, skipping Cloudflare. The panel does the
   same on the server too, as a second wall: once its name goes through Cloudflare's proxy, its own pf lets 2096 in
   only from Cloudflare's addresses (see *Cloudflare's addresses, kept up to date* above). Cloudflare's list changes
   from time to time: the panel follows it by itself, while the rule at your provider is yours to update.

   **No firewall at your provider?** Go on: pf, FreeBSD's own firewall, does the work on the server, where the requests
   arrive and are dropped, and the panel keeps its rules in order. With the panel's name behind Cloudflare, 2096 still
   opens only to Cloudflare's addresses. Without Cloudflare it stays open to everyone: anyone can see the sign-in page,
   and nobody gets in without your passkey or a code. Everyone also sees port 22: let SSH take only keys, no passwords.
4. **Only your addresses reach the panel (recommended).** Nobody signs in without a passkey or a code, but nobody
   else needs to see even its sign-in page. A custom rule at Cloudflare blocks every request to the panel that does
   not come from your addresses, before it reaches the server. The Free plan allows it: 5 custom rules and one list.

   Once the panel runs, *Settings* › *Who can open this panel* writes this rule for you: it knows the address you are
   at, you add the others, you copy the rule and paste it at Cloudflare. "Check from outside" in the same box says what
   everyone else gets. By hand, or before the panel is installed:

   1. **The list of your addresses.** In the account, *Configurations* › *Lists* › *Create new list* (the *Manage
      lists* link next to a rule's value leads there too): content type **IP**, a name such as `panel_admins` (only
      lowercase letters, digits and `_`), and your addresses: your IPv4 and, if you have one, your IPv6 network as a
      `/64`, because a home IPv6 address usually changes inside its `/64`.

      The Free plan gives one list for the whole account. If Cloudflare says that you reached the limit of your lists
      and the one you have is not a list of your own addresses, you need no list: write the addresses in the rule
      itself, separated by a space (the rule of point 2, with *Edit expression*):

      ```
      (not ip.src in {198.51.100.7 2001:db8:1:2::/64})
      ```

   2. **The rule.** In the panel's zone, *Security rules* › *Create rule* › *Custom rules*: field **IP Source
      Address**, operator **is not in list**, value `panel_admins`, action **Block**. The expression it makes:

      ```
      (not ip.src in $panel_admins)
      ```

      That blocks the whole zone, which is right for a domain kept for the panels. In a domain that also serves
      sites, limit it to the panel's name (*Edit expression*), so that the sites stay open to everyone:

      ```
      (http.host in {"panel.example.com" "panel.example.com:2096"} and not ip.src in $panel_admins)
      ```

   3. **Check it, once the panel runs.** From your address the panel opens; from another one, a phone on mobile data
      for example, Cloudflare shows its block page. By the server's address nobody gets an answer, you included:

      ```bash
      curl -sk -m 8 -o /dev/null https://203.0.113.10:2096/ && echo "OPEN: look at your provider's firewall" || echo "closed, as it should be"
      ```

   If something is not as it should be:

   | What you see | Why, and what to do |
   |---|---|
   | Cloudflare's block page, from your own address | The page shows the address you come from: it is not in the list. Often it is the IPv6 one, because a browser uses IPv6 when it can: add its `/64` |
   | It worked, and now you are blocked | Your address changed: add the new one to the list from Cloudflare's dashboard, which you reach from anywhere |
   | You do not know which of these it is | *Settings* › *Who can open this panel* › *Check from outside* says it, and what to do |
   | The panel opens from the phone too | The rule is in another domain, or not deployed, or the panel's record is **DNS only**: make it **Proxied** |
   | Error 521 or 522 | Cloudflare does not reach the server: the panel is not running, or your provider's firewall does not let Cloudflare's addresses in on 2096 |
   | "Misdirected request: this server does not answer to this name" | The panel answers only to its own name. Give it the name you opened in step 2 of the menu, or correct the DNS record: it leads to another server |
   | Error 525 or 526 | The certificate you gave the panel (step 2 of the menu) is not for the panel's name, or has ended: make an origin certificate for `web1.example.net` |
   | The panel answers by the server's address | Port 2096 is open to everyone. Your provider's firewall must let in only Cloudflare's addresses; on the server, turn on *Only from Cloudflare* on the *Settings* page |

   The rule holds only together with the firewall rule above, where 2096 accepts only Cloudflare's addresses.

### Without Cloudflare

The panel and the sites work without it. What changes:

| With Cloudflare | Without |
|---|---|
| The panel's name goes through Cloudflare's proxy, and a rule there lets in only your addresses | The name's **A** record, wherever you keep the DNS, leads straight to the server. In your provider's firewall let **only your addresses** reach port 2096: it does the same work. If the provider has no firewall, everyone can see the sign-in page |
| The panel's certificate is Cloudflare's *origin certificate*, valid for up to 15 years | A certificate for the panel's name from any authority your browser trusts, with its chain: you paste it into step 2 of the menu, and paste the new one there before it expires. Until you have one, the panel makes its own and the browser warns |
| The panel writes the sites' DNS records | You write them, where you keep the DNS |
| Let's Encrypt certificates for the sites, made and renewed by the panel: it proves the domain is yours through Cloudflare's DNS | You give each site a certificate of your own, on its page, and the new one before it expires. The panel does not ask Let's Encrypt for a site whose DNS is not on Cloudflare |
| Cloudflare sends `http://` to `https://` | Turn on *Settings* › *Port 80 (http://)*, and let 80 in at your provider's firewall |

In the menu, step 2 says that the name leads straight to the server, without Cloudflare: that is right, choose *Go on
anyway*.

### 1. The base system and Java

```bash
freebsd-update fetch install
```

`freebsd-update fetch` shows the list of the files it is going to change in a pager: press `q` to go on. It keeps the
system as it was in a boot environment (`bectl list` shows it) and may restart `sshd`: the SSH session you are in stays
open. If it installed a new kernel, reboot (`shutdown -r now`) and log in again before going on.

If it answers that it does not work with a packaged base, FreeBSD was installed as *Packages*. On a new server, install
it again and choose **Distribution Sets**: the panel brings FreeBSD's updates with this same command.

```bash
pkg update && pkg upgrade
```

The first time `pkg` runs it offers to install itself: answer yes. Then Java:

```bash
pkg install openjdk25
```

OpenJDK on FreeBSD wants `procfs` on `/proc`:

```bash
grep -q '^proc' /etc/fstab || echo 'proc /proc procfs rw 0 0' >> /etc/fstab
```

Mount it now, unless it is mounted already (`mount /proc` on a mounted `/proc` fails), then check Java:

```bash
mount | grep -q ' on /proc ' || mount /proc
```

```bash
java -version
```

It must say `25`.

### 2. The panel

**From a release.** On the server, as root, in a folder of root's:

```bash
install -d -m 700 /root/panel-release
```

```bash
cd /root/panel-release
```

Download the four files of the newest [release](https://github.com/DaemoxCP/DaemoxCP-web/releases): the jar, its
description, the description's signature and the update program.

```bash
fetch https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web.jar https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-release.txt https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-release.txt.sig https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-update.sh
```

Check that the program's SHA-256 is the one written in the release notes:

```bash
sha256 daemoxcp-web-update.sh
```

Then let it install the panel. It puts the jar in `/home/panel` only if the description's Ed25519 signature is the
project's (the public key is written inside the program) and the jar's SHA-256 is the signed one, and it installs
itself as `/usr/local/sbin/daemoxcp-web-update`, for the updates:

```bash
sh daemoxcp-web-update.sh install --source /root/panel-release
```

The panel lives in `/home/panel`, not in `/root`: its web part and its work part run as users of their own, which
must be able to read the jar, and `/root` is closed to other users. `/home` must be a dataset of its own (`zroot/home`
on a standard installation), outside the boot environments, so that the full way back of an update never takes the
sites back with the system: the program warns if it is not.

**Or build the jar yourself**, on any computer with Java 25 and Maven, from this repository:

```bash
tools/build-jar.sh
```

It writes `target/daemoxcp-web.jar` with the version, the build number and the commit inside, and prints the jar's
SHA-256. Put it in `/home/panel` on the server:

```bash
install -d -m 755 /home/panel
```

```bash
scp target/daemoxcp-web.jar root@203.0.113.10:/home/panel/
```

**The panel's certificate** (a Cloudflare origin certificate for `web1.example.net`, or yours). In step 3 you paste it into
the menu, straight from Cloudflare's page: there is nothing to copy. If you prefer files, put them in a folder only root can
open; the panel makes its own copy of them. From your computer:

```bash
ssh root@203.0.113.10 'install -d -m 700 /root/certs'
```

```bash
scp panel-cert.pem panel-key.pem root@203.0.113.10:/root/certs/
```

Without a certificate the panel makes a self-signed one at start: the browser warns, and Cloudflare in *Full (strict)*
mode refuses it.

### 3. The terminal menu

Open it from your computer (`ssh -t root@203.0.113.10`). An ordinary window of 80 × 24 characters is enough.

```bash
cd /home/panel && java -jar daemoxcp-web.jar
```

```
  1) Time zone and Cloudflare DNS
  2) Edit the panel data
  3) Install Nginx (+ PHP 8.4 in its jail)
  4) Install MySQL 8.4
  5) Install Kafka (KRaft) + Debezium
  6) Change the MySQL root password
  7) Emergency access code
  8) Start the panel web server
  9) Check the installation
```

<img src="docs/screenshots/en/terminal-menu.png" width="640" alt="The terminal menu: options 1 to 9, from the time zone to the check of the installation, and Exit">

The menu speaks the terminal's language (`LANG=it_IT.UTF-8` is Italian), or the one you give with `--lang en` or
`--lang it`; otherwise the language the administrators chose in the panel, otherwise English. Before something
changes it asks, with Cancel or No first: Enter says no.

**Follow the line at the top**: it always says the next step still to do, in the order below, from the second on (the
time zone is yours to look at). And before an installation
starts, the menu looks at what would stop it halfway (no network, a full disk, no ZFS, the wrong FreeBSD): then it says
so, with what to do, and touches nothing.

How to move around: arrows to move, Enter to choose, Tab to go to the next field or button, Esc to go out without
changing anything. In a window with one field, Enter confirms what you typed; with *One question at a time* it goes to
*Next*, and a second Enter confirms. When something is about to change, *Cancel* or *No* is the selected button: Tab
to *OK* or *Yes*, then Enter.

1. **1)** — the time zone, from the list of them all: the area, then the city (the current one is already selected: two
   Enters keep it; with the last entry its name can be written), the clock (NTP) and the system's DNS resolver
   (Cloudflare).
2. **2)** — *One question at a time*: the panel's name (`web1.example.net`), its certificate, the key, and you. Each
   answer is checked before the next question. The name is looked up in the DNS: if it is not there, or is not
   *Proxied*, it says which record to make, with this server's address, and tries again when you are ready. For the
   certificate and the key, paste what Cloudflare shows, or write the paths `/root/certs/panel-cert.pem` and
   `/root/certs/panel-key.pem`: a certificate for another name, or a key that is not its own, is refused there and then.
   *Everything on one page* has the port (`2096`) too.
3. **3)** — nginx, and PHP 8.4 in a jail of its own: FreeBSD's base and PHP's packages are downloaded, a few minutes;
   no PHP is installed on the server itself. Then **4)** — MySQL 8.4 (8.0 servers move to 8.4 from the *Updates* page).
4. **5)** — only if you need Kafka and Debezium.
5. **7)** — a **12-digit code** for the administrator named in step 2, valid for 15 minutes.
6. **8)** — start the panel in this terminal (ENTER stops it).

**If something does not work, now or later: 9), Check the installation.** It goes through everything from the beginning,
changes nothing, and for each thing that is not as it should be says why and what to do. It asks for the panel by its
name, through Cloudflare, as a stranger would: so it also tells you whether other people see your sign-in page. The same
without the menu, with the panel running or not:

```bash
cd /home/panel && java -jar daemoxcp-web.jar --check
```

```
 [OK  ] System: FreeBSD 15.1-RELEASE-p2 (aarch64).
 [OK  ] The panel's name: web1.example.net
 [LOOK] The panel's certificate: It is the one the panel made by itself: the
        browser warns, and Cloudflare in Full (strict) mode refuses it (error
        526).
        -> With Cloudflare's proxy: on Cloudflare, SSL/TLS, Origin Server,
           Create Certificate for web1.example.net. Without it: a
           certificate for web1.example.net from an authority the browsers
           know. Then terminal menu, option 2.
 [OK  ] The panel on this server: It answers on port 2096.
 [FIX ] What a stranger sees: Cloudflare refuses the panel's certificate (error
        526): it is not for web1.example.net, it has expired, or it is the one
        the panel made by itself.
```

An installation that stopped halfway (the connection dropped, the server restarted) is started again from the same
option: nginx's and PHP's, **3)**, keeps the sites; MySQL's, **4)**, starts from an empty MySQL. On a server that already has
databases it says so before starting, and deletes nothing: they are set aside whole, with their users, settings and
certificates, and `java -jar daemoxcp-web.jar --mysql-back` lists them and puts them back.

### 4. The first sign-in

1. Open `https://web1.example.net:2096`, choose **Code from the server console** and type the code.
2. In **Account** register a passkey (fingerprint, face, the device's PIN or a hardware key), better two, on two
   devices, and the sign-in email. The codes by email leave from the SMTP server you set in *Settings* › *Periodic email
   report*; until then, sign in with a passkey or with a code from the console.
3. On the **Server** page, card **Panel autostart**: **Install** shows what it writes, **Install and enable** writes
   `/usr/local/etc/rc.d/daemoxcp_web` (it asks you to confirm who you are first). Then stop the panel in the terminal
   (ENTER) and start the service:

   ```bash
   service daemoxcp_web start
   ```

   Sign in again: the restart closed your session. From now on the panel starts by itself at every boot. Try it:
   `shutdown -r now`, and after a minute or two the panel answers again.
4. **Cloudflare**, if the panel is to manage the sites' DNS: on the *Cloudflare* page add your account with an API token.
   The page says how to make it: *Edit zone DNS* template, permissions **Zone › DNS › Edit** and **Zone › Zone › Read**,
   only for the domains you manage here. Never the Global API Key.
5. **The first site**: *Virtual hosts*.
6. **Check everything**: option **9)** of the menu, or `java -jar daemoxcp-web.jar --check` from `/home/panel`.

---

## Keeping it up to date

- **FreeBSD and the packages**: the *Updates* page, with the hosting packages protected and updated one at a time.
  *Update everything* does FreeBSD, the packages and the PHP jails in one job. It is never left halfway: if the power
  goes or the panel stops in the middle, at the next start the panel puts the packages and the services in order, then
  goes on by itself with the changes you confirmed and nothing else, once, and says how it ended. An update of FreeBSD
  that somebody left halfway is finished first: until it is, `freebsd-update` refuses every new patch. Two moves are
  not resumed, because each has its own copy and its own way back: MySQL 8.0 to 8.4 and Kafka 3 to 4.
- **The Java the panel runs on**: the last step of *Update everything*, by itself. Java cannot be replaced under a
  running program, so the panel checks, downloads, and hands the step to a small program of its own
  (`/usr/local/sbin/daemoxcp-web-java`), which stops the panel, and with it Kafka, Kafka Connect and the sites' FTP when
  they are on, changes Java, tries it and starts everything again: about a minute. The sites, PHP and MySQL do not stop.
  The *Updates* page waits, goes to the sign-in page when the panel is back, and says how it went. If the new Java does
  not start, or one of those services does not answer on it, the Java from before is put back by itself. If the power
  goes in the middle, the server's next start puts the Java from before back, before Kafka and the panel start.
- **A new FreeBSD release** (15.2 after 15.1): the panel reads which releases there are, and until when each is
  supported, on [FreeBSD's own page](https://www.freebsd.org/security/), once a day and with *Check for updates*. The
  *Updates* page then offers the move, within the same major version, and guides you through it: the download of the new
  release is one command at the terminal, the rest is on the page. Once it has started, neither a restart nor a power
  cut leaves it halfway: the server goes on by itself. The request says nothing about your server (FreeBSD sees its address, as with every update).
- **The panel**: with its update program, `daemoxcp-web-update.sh`, which checks the release's signature and the
  jar's SHA-256, makes a boot environment, starts the new jar twice and compares the server's state before and
  after; at the first wrong sign it puts the panel from before back by itself. `rollback` goes back to the panel from
  before, `rollback --full` to the whole system, keeping everything the sites wrote in their files and in MySQL in the
  meantime (Kafka's topics go back to the moment of the update). [tools/upgrade/README.md](tools/upgrade/README.md) explains it. Every change on disk that a new version needs is made by the new version itself, at its first start.

  When a new version is out, the panel tells you. Once a day it reads the list of releases of
  [DaemoxCP/DaemoxCP-web](https://github.com/DaemoxCP/DaemoxCP-web/releases) on GitHub. If one is newer than the panel, it
  says so, with the link to the release page, on the *Updates* page (which also has *Check now*) and in the periodic
  report. The check alone downloads and installs nothing. It sends GitHub nothing but the request itself (GitHub
  sees the server's address), and it can be turned off on the *Updates* page. A beta panel (0.x) is also told about
  pre-releases; a 1.x panel only about releases. GitHub has no IPv6 address: on a server without IPv4 the check
  cannot reach it, and the *Updates* page says so.

  With a newer release, the *Updates* page also shows **Install version X**: confirmed, the panel downloads the
  release's files (its work part does: root never downloads) and hands them to the same update program, which checks
  their signature before anything else. The page follows the steps while the panel restarts, then says how it ended
  and, when there is one, the command for the way back. The button waits, and says why, while a job of the panel,
  a scheduled restart or a FreeBSD version jump would be cut half way
  ([From the panel](tools/upgrade/README.md#from-the-panel)).

  A panel older than the button (0.9.0) has neither the button nor the program: its first update runs from the
  server's terminal, with the four files of the release, as in [The update](tools/upgrade/README.md#2-the-update):
  `sh daemoxcp-web-update.sh upgrade --source <folder>`. From then on the panel installs the program at every start,
  and the next updates can come from the button.

  A server that still runs FreeBSD Web Panel, the panel's name until November 2026 (the service `webpanel`), moves
  to DaemoxCP Web the same way, with `upgrade` and never with `install`: the program gives the old panel its new
  names, and its ways back give them back ([From FreeBSD Web Panel](tools/upgrade/README.md#from-freebsd-web-panel)).

---

## Kafka and Debezium

### What they are for

**Change data capture.** Debezium reads MySQL's binary log and writes each change to a Kafka topic: every row added,
changed or deleted in the tables you choose. Another program, such as a search index, a cache or a reporting database,
follows the data as it changes without querying MySQL. A server that does not need this does not install Kafka, and
nothing of it runs.

### Installing them

From the terminal menu, option **5)**. It:

- installs `kafka` and `librdkafka` from the FreeBSD packages. It needs Kafka 3.9 or later and refuses an older one;
- picks the Debezium release that matches Kafka:

  | Kafka | Debezium |
  |---|---|
  | 4.3 and later | 3.6.1 |
  | 4.0–4.2 | 3.5.2 |
  | 3.9 | 2.5.0 |

- downloads the Debezium MySQL connector from Maven Central and checks it against the SHA-512 written in the panel
  before unpacking it. The plugin in use is replaced only when the new one is ready;
- runs Kafka in KRaft mode, with the broker and the controller in one process and no ZooKeeper;
- runs the `kafka` and `kafka_connect` services as the `kafka` user, which has no login shell;
- adds the server's name to `/etc/hosts` (127.0.0.1 and ::1) if it is not there, because Kafka Connect needs it, and
  notes the lines it added, so that the uninstall removes exactly those;
- gives Kafka and Kafka Connect an eighth of the server's memory each, between 512 MB and 2 GB, the first time.
  Left alone, Kafka took 1 GB and Connect up to 2 GB whatever the server had. The *Kafka* page changes it, and a
  choice made there stays at the next installation;
- deletes Kafka's logs once they are older than 14 days (`/usr/local/etc/cron.d/kafka-logs`).

Right after the installation, the panel turns on the authentication: see [Who gets into Kafka](#who-gets-into-kafka).

If a step fails, the installer stops with an error and the panel does not record Kafka as installed. Running it
again keeps the topics, the connectors and their positions in the binlog. Plan the memory as in
[Requirements](#requirements).

### Connectors

On the *Kafka* page you create a connector for a database.

**When MySQL runs on this server**, each connector gets a MySQL user of its own, named `cdc_<database>_<12
characters>`. The user:

- logs in only from 127.0.0.1;
- has only what Debezium needs: `SELECT` on that database, and `RELOAD`, `SHOW DATABASES`, `REPLICATION SLAVE` and
  `REPLICATION CLIENT`;
- has a random password that only Kafka Connect holds.

The user is dropped with its connector, and when a creation fails. At startup the panel also drops the `cdc_` users
that no connector uses any more. It keeps any user named in a connector saved before the move to Kafka 4.

**The sites' MySQL users never have replication rights.** Before 26 November 2026 the panel gave every site's user
`REPLICATION SLAVE`, `REPLICATION CLIENT` and `RELOAD` on every database, for Debezium. With those rights, a site
whose PHP is taken over could read the rows of every other database from the binlog. At its first start this version
takes those rights away. A connector made before that logs in with a site's user first gets a user of its own, as a
new connector does: its name, its offsets and its topics stay, and Debezium goes on from where it was. If its task ran
before and does not run with the new user within two minutes, the connector goes back as it was, the site's user keeps
its rights, and the panel says so in its log.

**When MySQL runs on another server**, the connector uses the user you give, which needs the rights above. The
connection must be encrypted (`required`, `verify_ca` or `verify_identity`). `preferred` and `disabled` are refused,
because with them the password could travel in clear text. Presets exported to a file never carry passwords: a remote
MySQL's password is typed again after the import. With this server's MySQL, instead, Debezium shows a client
certificate of its own, which each connector's user requires. Its keystore is in `/usr/local/etc/kafka/debezium-ssl/`
(owned by root, group `kafka`, mode 0640); its password is random and kept in the panel's secrets file.

**Before a connector is made, the panel checks the MySQL it will read.** For another server it uses the user you gave,
over TLS; for this server, root. It checks:

- the connection;
- the binlog on and in `ROW` format, and a `server_id`;
- `REPLICATION` for a remote user;
- that the database exists.

The tables to capture are read from that MySQL too: those with a primary key that the user can read. Then Kafka
Connect checks the configuration (`config/validate`), and anything it refuses is shown field by field, with nothing
created. Without that step Connect answers such a configuration with a Java error and no reason. While the first copy
of the data (the snapshot) runs, the rest of the panel keeps answering, and the page looks again after 5, 10 and 20
seconds, then every 30.

**A connector that stops.** Kafka Connect never starts again a connector whose task has failed. The panel looks at
them every 30 seconds:

- **One that lost its connection** (every restart of MySQL does it, and a start of the server where MySQL comes up after
  Kafka Connect) is started again as soon as its MySQL answers, from where it had got to: nothing is lost. If it keeps
  stopping, the panel tries again after 1, 2, 5 and 15 minutes, then every hour.
- **Any other** is left as it is, and the *Kafka* page says why in plain words: MySQL refuses its user, or an error to
  read in Kafka Connect's log. One paused by hand stays paused.
- **One MySQL has left behind** (the binary log it had to read next is already deleted, `binlog_expire_logs_seconds`, 7
  days as the panel sets it) starts again only with **New copy**: every row of its tables goes to Kafka again, as when
  it was created. The page asks first.

The *Home* says it when a connector has been stopped for more than three minutes, and the report names it.

**Every connector has a heartbeat.** Debezium saves how far it has read only when it sends a change. A connector whose
tables nobody writes for a week kept its place in a binary log MySQL then deleted, and the next restart of MySQL
stopped it for good. With `heartbeat.interval.ms` it saves its place every minute, in the topic
`__debezium-heartbeat.<prefix>`, deleted with the connector's other topics. The connectors made before get it by
themselves while they run, with one restart of their task.

### Upgrades, the way back and the reset

- **Kafka 3 to Kafka 4** (the *Kafka* page, *Kafka maintenance and upgrade*): a new major version needs a new cluster.
  Before emptying `/var/db/kafka`, the panel saves to `/root/kafka-migration-backup/<date>/`, readable by root only:
  - each connector's configuration;
  - Kafka's configuration;
  - `meta.properties`;
  - the service settings and the package version.

  The page's last step creates the connectors again from that copy. A reinstall that is not a move to a new version
  never empties the data.
- **The full reset** deletes every connector (each with its MySQL user), every topic and all of `/var/db/kafka`, then
  starts Kafka empty. It asks you to confirm who you are first. Kafka's leftover processes are ended by their PID,
  only those of the `kafka` user.
- **Uninstall** (the *Kafka* page, next to the full reset): Kafka and Debezium go away as the installation put them
  there. It asks for a word typed by hand and writes each step:
  - every connector with its MySQL user;
  - the services stopped and their `rc.conf` settings;
  - the `kafka` package, and `bash` only when it came with Kafka and nothing else needs it;
  - the folders the installation made;
  - the `/etc/hosts` lines it noted, and no other;
  - the `kafka` user and group;
  - Kafka's passwords in the panel's secrets file.

  What stays: the presets, the saved backups in `/root/kafka-migration-backup`, the `librdkafka` library (PHP's
  `rdkafka` extension may use it), and MySQL as it is.
- **One operation on Kafka at a time.** A reset, a deletion, a creation, a change of settings with its restart, an
  upgrade or an uninstall: each takes a turn. Whoever asks while another runs is told which one and since when. While
  a reset or a snapshot runs, the rest of the panel keeps answering.
- **Deleting a connector with its topics** also removes its position in Kafka Connect (`connect-offsets`): the
  connector is stopped first, then its offsets are deleted.
- **The periodic report** says how many connectors run, are paused or failed, names the failed ones, and lists them
  among the things to do.

### Who gets into Kafka

Only the panel and Kafka Connect, each with its own password. Kafka (9092, 9093) and Kafka Connect (8083) listen only
on 127.0.0.1, and on the server itself:

- **Kafka** asks for a user and a password (SASL PLAIN). There are two users: `panel`, for the panel's commands,
  and `connect`, for Kafka Connect and Debezium's schema history. The KRaft controller's port asks for its own
  password. Without one, a program of the server, a site's PHP included, cannot read a topic or create one.
- **Kafka Connect's REST API** asks for a password that only the panel has. Without it, the answer is 401.
- **A connector's configuration** holds neither its MySQL password nor its Kafka password: they are in files that
  only root and the `kafka` user read, and the configuration names them (`${file:...}`). The only password written in it
  is the one of Debezium's keystore, a file that only root and `kafka` can open.

The passwords are made by the panel (32 letters and digits) and kept in its secrets file. The files Kafka reads are
in `/usr/local/etc/kafka/auth/`. The panel's commands carry the passwords in a file, never on the command line,
which every user of the server can read.

The users are in Kafka's configuration, not in its data, so a restart, the full reset and the move to Kafka 4 keep
them. With Kafka 4.3.1, SCRAM users created with `kafka-configs` were gone after a restart of the broker, which is
why the panel uses PLAIN. PLAIN sends the password as it is, here only over the loopback, which a user without root
cannot read.

A server installed before 26 November 2026 gets the authentication at the panel's first start. The panel then:

1. writes the configuration;
2. restarts Kafka and Kafka Connect;
3. checks that it gets in with its password and that nobody gets in without one;
4. moves the passwords out of the existing connectors' configurations.

If a step fails, everything goes back as it was and the log says why. The diagnosis on the *Kafka* page has an
*Authentication* line.

---

## Coming from FreeBSD Web Panel

DaemoxCP Web was called *FreeBSD Web Panel* until 17 November 2026. A server installed with that name moves to the
new one **by itself, at the first start of this version**:

| What | Before | Now |
|---|---|---|
| service | `service webpanel …` | `service daemoxcp_web …` |
| jar | `freebsd_web_panel-1.jar` | `daemoxcp-web.jar` |
| data | `/var/db/webpanel/` | `/var/db/daemoxcp-web/` |
| panel database | `database/web_panel.db` | `database/daemoxcp-web.db` |
| fail2ban jail | `webpanel-auth` | `daemoxcp-web-auth` |
| sign-in log | `/var/log/webpanel-auth.log` | `/var/log/daemoxcp-web-auth.log` |
| Java options | `-Dwebpanel.*` | `-Ddaemoxcp.web.*` |

Each step is checked and puts things back as they were if it fails. The bans of the old jail are not carried over:
they expire within the hour.

**The sites** come over at the same start. Each site's nginx file is compared with the one its settings draw: a file
made by the old panel, or edited by hand, is drawn again from its settings after an `nginx -t`, and the lines the
drawing does not keep are recorded and shown by the site check; the file of before stays in the site's history. The
old panel's `.conf.backup.<ms>` copies leave nginx's folder for that history, the last three kept. A site nginx
refuses to take drawn again stays as it was, and the next start tries again. A site whose PHP runs in a jail with
its whole folder mounted there, as the panel of before did, keeps only `public_html`, `tmp` and `site_logs` in the
jail: while it moves, the jail's PHP-FPM is held still for about half a second, and its requests wait instead of
failing. The second start writes nothing.

---

## Reference

### Commands

| Command (from `/home/panel`) | What it does |
|---|---|
| `java -jar daemoxcp-web.jar` | the terminal menu |
| `java -jar daemoxcp-web.jar --web` | only the web server, no menu (what the service runs) |
| `java -jar daemoxcp-web.jar --access-code` | a one-time 12-digit sign-in code |
| `java -jar daemoxcp-web.jar --check` | the whole installation looked at, with what to do about what is wrong (as root; it changes nothing) |
| `java -jar daemoxcp-web.jar --panel-port everyone\|cloudflare` | the panel's port open to every address, or only to Cloudflare's when its name goes through Cloudflare (as root; pf is written again at once) |
| `java -jar daemoxcp-web.jar --mysql-back [name]` | the MySQL set aside by the menu's option 4, with their databases; with a name, that one put back in its place (as root) |
| `java -jar daemoxcp-web.jar --ip-family both\|ipv4\|ipv6` | the family the sites and the panel accept (as root; pf is written again at once, SSH is never part of it) |
| `service daemoxcp_web start\|stop\|restart\|status` | the panel as a service |

### In an emergency, from the server's terminal

What to do when the panel cannot be reached or you cannot sign in. Everything here is done as root over SSH. If SSH does
not answer either, your address may be banned, and a ban closes every port: come in from another address (a phone's
connection) or from your provider's console, and lift it with `fail2ban-client unban <your address>`. The commands that start with
`java` are run from the panel's folder, `/home/panel`, with the panel running or not.

<img src="docs/screenshots/en/terminal-emergency.png" width="880" alt="A root shell in /home/panel: --panel-port everyone opens port 2096 to every address, --panel-port cloudflare lets only Cloudflare in again, each with the log line of the pf change and where the previous pf.conf was kept; --access-code prints a one-time code (here 1234 5678 9012)">

The example values (`panel.example.com`, the code `1234 5678 9012`) stand in for your own. A change of pf also
prints its log line, in English, with the copy of the previous `pf.conf`.

| What happened | What to do |
|---|---|
| **You do not know what is wrong** | `cd /home/panel && java -jar daemoxcp-web.jar --check` looks at everything, from the server to what a stranger sees through Cloudflare, and says what to do |
| **The panel does not open, and its name goes through Cloudflare**: the name changed, Cloudflare's proxy was turned off, or Cloudflare is down, so pf, which lets the panel's port in only from Cloudflare, keeps you out | `cd /home/panel && java -jar daemoxcp-web.jar --panel-port everyone` lets every address in at once. Set things right from the panel, then turn it on again: `java -jar daemoxcp-web.jar --panel-port cloudflare` (or the switch on the *Settings* page) |
| **The panel stopped answering after a change of family** (*Settings* › *Server addresses*): it now accepts only the family you are not on, or Cloudflare reaches it over the closed one | `cd /home/panel && java -jar daemoxcp-web.jar --ip-family both` lets both families in again at once |
| **Cloudflare shows its block page**: your address changed and is no longer in your list at Cloudflare | not on the server: add the new address to the list in Cloudflare's dashboard (*Configurations* › *Lists*), which you reach from anywhere |
| **The panel answers "Too many failed sign-ins from your address"**: fail2ban blocked it after failed sign-ins | it ends by itself after an hour. To end it now: `fail2ban-client set daemoxcp-web-auth unbanip <address>` (the address the page shows). It frees the address in pf and in the panel |
| **You cannot sign in**: the passkey is lost, the email code does not arrive | `cd /home/panel && java -jar daemoxcp-web.jar --access-code` (or `--access-code <name>` for a given administrator): a one-time code for the sign-in page, *Code from the server console*. The same command gives the code when a dangerous action asks to confirm who you are |
| **The panel does not answer at all** | `service daemoxcp_web status`, then `service daemoxcp_web restart`. What it did is in its log: `tail -n 50 /var/db/daemoxcp-web/panel.log`; the web part's is `/var/db/daemoxcp-web/panel-web.log` |
| **The panel should run as one process again**, as before the separation (to rule it out while looking for a fault) | `sysrc daemoxcp_web_opts="-Ddaemoxcp.web.separation=off"`, then `service daemoxcp_web restart`. Back to two processes: `sysrc -x daemoxcp_web_opts` and restart. When the separation cannot start (a `daemoxcp_web` user that is not the panel's, a port below 1024), the panel does not start rather than serve its port as root: its log says why, and the terminal menu works as always |
| **You installed MySQL again and the databases are gone** | they are not: the menu's option 4 set them aside. `cd /home/panel && java -jar daemoxcp-web.jar --mysql-back` says which ones there are and what to write to put them back, with their users, settings and certificates |
| **An upgrade of the panel went wrong** | `daemoxcp-web-update rollback --full`, then `shutdown -r now` (the panel only, with no restart: `daemoxcp-web-update rollback`): see [tools/upgrade/README.md](tools/upgrade/README.md) |
| **The panel did not come back after the update of its Java** | `daemoxcp-web-java status` says where the update is, or how it ended; `daemoxcp-web-java finish` puts in order one that was cut in the middle, and starts again what it had stopped |
| **pf seems to block something it should not** | `pfctl -sr` shows the rules in use; the panel keeps a copy of every `/etc/pf.conf` it replaced in `/var/db/daemoxcp-web/config-backups/`. `pfctl -d` turns pf off for the moment and `pfctl -e` on again: turn it on yourself, because the panel keeps a pf that someone turned off as it is |
| **You need the terminal menu** (change the panel's name, port or certificate) | `service daemoxcp_web stop`, then `cd /home/panel && java -jar daemoxcp-web.jar`; when you are done, `service daemoxcp_web start` |

### Where things are

| Path | What |
|---|---|
| `/home/panel/` | the jar, `database/` (the panel's data; `database/auth/`, the administrators, their passkeys and one-time codes), `config/` (secrets), `install_scripts/` |
| `/home/panel/<site>/` | a site's folder: its user's files (`public_html/`, `tmp/`, `site_logs/`, the file manager's copies), nginx's logs of the site (`logs/`, readable by its user) and `ssl/` (root's alone: its certificate and key) |
| `/home/panel/configurations_files/vhosts/` | the sites' nginx files, drawn by the panel |
| `/home/panel/configurations_files/vhost-history/<site>/` | the last three copies of each site's nginx file; root only |
| `/home/panel/configurations_files/vhosts_deleted/` | the nginx files and crontabs of the deleted sites; root only |
| `/var/db/acme/` | acme.sh's home, its user's (`acme`): its Let's Encrypt account and the certificates it received |
| `/var/db/daemoxcp-web/acme-keys/`, `acme-requests/`, `acme-logs/` | the sites' keys made for an order and the logs of each order, root only; the requests, readable by `acme` |
| `/home/panel/websites_backups/` | the site backups; root only (0700, files 0600) |
| `/home/panel/sql_exports/`, `sql_imports/` | the SQL dumps and the SQL files to import; the work part's only (0700, files 0600). A file copied in as root is given to it at the next start, or when it is imported |
| `/home/panel/work/`, `work-config/` | the work part's data (its database `work.db`), only its own (0700); its secrets file, written by root |
| `/var/db/daemoxcp-web/` | the panel's state and its log, `panel.log`; the web part's log, `panel-web.log`; the work part's, `panel-work.log` (each, past 10 MB, copied to `.1` and emptied); the terminal menu's, `menu.log` |
| `/var/run/daemoxcp-web/` | the socket between the root and the web part, and the web part's pids |
| `/var/run/daemoxcp-web-work/` | the work part's socket and pids |
| `/var/run/daemoxcp-web-ops/` | the socket of the root operations the work part may ask for |
| `/var/log/daemoxcp-web-auth.log` | sign-ins, for fail2ban |
| `/usr/local/daemoxcp_ftp/`, `/usr/local/etc/daemoxcp-ftp/` | the FTP server's jail and its configuration, root only; `/usr/local/etc/rc.d/daemoxcp_ftp` its service |
| `/var/log/daemoxcp-ftp/` | who signed in by FTP and who was refused, also for fail2ban; `jail/`, what the FTP server says |
| `/usr/local/etc/rc.d/daemoxcp_web` | the service |
| `/usr/local/daemoxcp_php/php84/`, `php85/` | each PHP version's jail, a ZFS dataset of its own (`<pool>/daemoxcp_php/phpXY`), with its snapshots before each update (`@before-update-<UTC>`) |
| `/etc/jail.conf.d/daemoxcp_phpXY.conf`, `.fstab` | each jail's configuration, and the sites' folders it mounts |
| `/var/db/daemoxcp-web/php-jails/` | the PHP jails' jobs' logs, and (root only) the server's PHP configuration kept for the way back once it is removed |
| `/var/run/mysql/` | MySQL's socket, mounted read-only in the jails |
| `/var/db/mysql/` | MySQL |
| `/var/db/kafka/` | Kafka's log and KRaft metadata |
| `/usr/local/etc/kafka/` | Kafka's and Kafka Connect's configuration; `debezium-ssl/`, Debezium's keystore; `auth/`, the authentication's files |
| `/usr/local/share/kafka/plugins/debezium/` | the Debezium MySQL connector |
| `/var/log/kafka/` | Kafka's logs, kept 14 days |
| `/var/log/nginx/` | nginx's own logs, kept 14 nights; each site's are in its folder, `logs/`, kept 14 nights too |
| `/root/kafka-migration-backup/` | what the move to Kafka 4 saved, root only |

### Ports

| Port | Service | Open to |
|---|---|---|
| 443 | the sites | everyone |
| 80 | `http://` sent to `https://`, only when turned on in *Settings* | everyone |
| 2096 | the panel | you (or Cloudflare) |
| 21, 2100-2199 | FTP, only when turned on in *FTP users* | the addresses of its users |
| 3306 | MySQL | the server itself, unless you choose otherwise on the MySQL page |
| 9092, 9093 | Kafka broker and controller | the server itself |
| 8083 | Kafka Connect REST | the server itself |

### Languages

The panel speaks English and Italian. It uses, in this order:

1. the language chosen with the globe in the top bar, saved with the account (it follows you on every browser);
2. the one chosen before signing in;
3. the browser's preferred language, among the panel's;
4. English.

Every text of the interface is in `src/main/resources/lang/`, one file per language named with its ISO 639-1 code
(`it.json`, `en.json`): flat keys, no text in the pages or in the code. A new language is a new file:

1. Copy `en.json` to the new code, for example `es.json`, and translate the values. Leave the keys and the
   `{values}` in braces as they are. The `.html` texts may use only `<strong>`, `<em>`, `<code>`, `<kbd>` and
   `<br>`.
2. Plural forms. A counted text has `key.one` and `key.other`. A language with more forms adds the ones CLDR
   gives it (`key.few`, `key.many`…). The panel picks the form with the CLDR rules: `I18n.pluralCategory` on
   the server, `Intl.PluralRules` in the browser. A language missing from `I18n.PLURAL_RULES` needs its rule
   written there first.
3. Rebuild the jar (`tools/build-jar.sh`) and run `I18nTest` and `layout-browser-test.js`
   ([tests/README.md](tests/README.md)). They refuse a key Italian does not have, a missing `{value}` and a plural
   form the language does not have.

At the next start the language is in the list behind the globe, at the top right of every page and of the
sign-in page, written in its own language (*Español*, *Français*). The file may be partial: a missing text is
shown in English, then in Italian. The dates in the pages follow the language. The buttons of the terminal
menu's windows come from Lanterna, which has its own translations; the Italian ones are in
`src/main/resources/multilang/lanterna-ui_it.properties`, and a new language may need its file there too. Logs
stay in English, the same for everyone.

---

## Support the project

I accept donations, through these links:

- [Buy me a coffee](https://buymeacoffee.com/pietrogdamico)
- [PayPal](https://www.paypal.com/paypalme/pietrogdamico28)
- [Patreon](https://www.patreon.com/cw/pietrogdamico)

**Bugs and requests** go in this repository's [Issues](../../issues).

**Questions, ideas and help**: the [Telegram group](https://t.me/DaemoxCPchat). The project's news: the
[Telegram channel](https://t.me/DaemoxCP). Never post passwords, access codes, private keys or your server's
address there.

---

## Credits and license

**Created by Pietro Giuseppe D'Amico.**

Copyright © 2024–2026 Pietro Giuseppe D'Amico.

DaemoxCP Web is free software, licensed under the **GNU Affero General Public License, version 3 only**
([LICENSE](LICENSE)). You may use, study, modify and share it. If you distribute a modified version, or let others
use it over a network, you must give them its source under the same license, with this copyright notice.

FreeBSD is a registered trademark of The FreeBSD Foundation. Cloudflare, the Cloudflare logo, and Cloudflare Workers are
trademarks and/or registered trademarks of Cloudflare, Inc. in the United States and other jurisdictions. Apache, Apache
Kafka and Kafka are either registered trademarks or trademarks of The Apache Software Foundation in the United States
and/or other countries; no endorsement by The Apache Software Foundation is implied by the use of these marks. Linux® is
the registered trademark of Linus Torvalds in the U.S. and other countries. Every other owner's notice is in
[TRADEMARKS.md](TRADEMARKS.md): DaemoxCP is not affiliated with, sponsored or endorsed by any of them, and shows none of
their logos. The libraries the panel ships keep their own licences, listed with their texts in
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). The 😈 is a plain emoji, used as a nod to the BSD Daemon: the official
BSD Daemon artwork is © Marshall Kirk McKusick and is not included here. Debezium and all the other software DaemoxCP
Web installs belong to their authors, under their own licenses.