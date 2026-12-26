# DaemoxCP Web: the virtual hosts done well (plan)

The owner's words of 24/11/2026 (translated): «every virtual host must be done perfectly», a hosting panel taken seriously,
and root only where it must be. This plan rewrites how a site is made, changed and removed, and carries ROOT-REDUCTION.md
stage 6 (the sites' work out of root), which was left for this moment (decision 4 (a) of 29/11). Nothing is built before
the owner's choices of section 6, taken on 01/12/2026: 1 (a), 2 (a), 3 (a), and HSTS everywhere with
`includeSubDomains` («everything must always and only be https, always»).

## 1. In short

- **One writer of a site's nginx configuration.** Today seven pieces of code change the file by text and regex, two
  copies of the template exist, and three of them leave a broken file live when nginx refuses it. The site's settings go
  in the panel's database; the file is drawn from them by one template, checked, tested with `nginx -t`, and put back
  as it was if anything fails. The last copies are kept outside nginx's folder, three per site.
- **Modern HTTPS by default**: HTTP/2, Mozilla's intermediate TLS settings, the certificate chain actually sent, the
  usual security headers, HSTS without forcing every subdomain, the visitor's real address behind Cloudflare.
- **Certificates without pasting**: Let's Encrypt through Cloudflare's DNS (the panel already holds the accounts), with
  acme.sh under a user of its own as in DaemoxCP Mail, renewed by the panel, expiry said on the pages. Pasting stays.
- **A site complete from its creation**: its PHP version chosen in the form, its certificate checked against its name and
  key before anything is written, its logs rotated.
- **Out of root**: the site pages' work in the work part; root does only a closed list of operations, each checked.
- **Audited and guarded**: every site action in the audit log; deleting a site and touching its key ask who you are; the
  TLS key never reaches a role that should not read it.

## 2. What there is today

Measured on the clean install of 01/12/2026 (FreeBSD 15.1-p7, nginx 1.30.7) and read in the code (an inventory of every
handler, writer and test, 01/12):

**The configuration file** (`/home/panel/configurations_files/vhosts/<site>.conf`):
- Written by the creation script (a shell heredoc, `Nginx_VhostScript`), the certificate edit (`UpdateVhost`, regex), the
  regeneration (a second copy of the template, `VhostRegenerateApi`), caching (`VhostCachingApi`, text replace), the PHP
  error settings (`VhostPhpSettingsApi`), the checker's fixes (`VhostCheckerApi`), isolation and the PHP moves
  (`SiteUser`, `SitePhp`), and three start-time migrations (`VhostIpv6`, `VhostHardening`, `EnglishComments`). (Until
  stage 2: now SiteConfig alone writes it.)
- Nothing checks the text before `nginx -t`. When nginx refuses it: the creation leaves the file live (every later
  `nginx -t` fails, the same site cannot be made again, nginx does not start after a reboot); the certificate edit leaves
  the new files with no way back; caching runs no `nginx -t` at all and always says it worked; the checker only warns.
- A `.conf.backup.<ms>` copy per change, in nginx's own folder, never removed: 91 for one site on the bench of before.
- Regenerating throws away caching and the PHP error settings (the page says so).

**What a site's file says** (`listen 443 ssl` on IPv4 and IPv6, measured):
- no HTTP/2 (the module is built in: ALPN answers only `http/1.1`);
- `ssl_ciphers HIGH:!aNULL:!MD5` and `ssl_prefer_server_ciphers on`: nginx's old default, CBC suites and suites without
  forward secrecy allowed; no session cache, tickets on;
- the CA chain in `ssl_trusted_certificate` only: visitors get the chain only if it was pasted with the certificate;
- `Strict-Transport-Security: max-age=31536000; includeSubDomains` on every site, whether its subdomains are ready or not;
- no `X-Content-Type-Options`, `Referrer-Policy`, `X-Frame-Options`;
- no real address behind Cloudflare: PHP's `REMOTE_ADDR` and the site's logs show Cloudflare's addresses (r18 asks for
  `CF-Connecting-IP`, trusted only from Cloudflare's ranges, which the panel already keeps up to date);
- no `fastcgi_read_timeout`: nginx gives up at 60 s while the pool lets a script run 300 s;
- `E_STRICT` in the PHP error settings, deprecated since PHP 8.4;
- caching marks every static file `public, immutable`, also those whose name does not change between versions;
- the site's logs are never rotated.

**Certificates**: pasted PEM text (or the parent site's key for a subdomain), checked as text only; nothing checks that
the certificate is for the site's name, matches the key, or is still valid before it is written. No ACME for sites
(certbot only for MySQL's certificate), no renewal, no expiry warning.

**Who runs it**: every site route in the root part. Fixed on 01/12 (#163): the file manager and the backups ran as root
for every site in a PHP jail; a new site could be named like the panel's own folders.

**Permissions and audit**: the operator role (`files.manage`) can download a site's backup, which holds the site's TLS
key (root adds `ssl/` to it). Only isolation and the PHP version are in the audit log; creating, changing and deleting a
site, its key, its caching, the checker's fixes, the file manager and the backups are not. None asks who you are.

**Deletion**: keeps the site's files (by design) and archives its configuration; it leaves the site's user on the server,
its crontab there, its rctl, pf and cron allow entries.

**Tests**: none for caching, the PHP error settings, the checker's fixes, nginx's health page, SSL diagnostics, the
permission fixes; no test of a successful creation or a certificate change; no browser flow of the site pages.

## 3. The proposal

### 3.1 A site's settings, one template, one writer

- A site's settings in the panel's database (`sites` table): name, aliases, certificate source, HSTS, headers, caching,
  PHP error settings, PHP version (already a setting), redirects. The file is never edited: it is drawn again from the
  settings by one Java template (`SiteConfig.render`), the only one.
- `SiteConfig.write`: the text checked by a reader of its own (as `PhpConfigGuard` for php.ini: only the directives the
  template writes, paths inside the site and its `ssl/`, no `include`, `load_module`, `lua`, `perl`), written atomically,
  `nginx -t`; refused, the file of before put back and nginx left as it was; accepted, a graceful reload. The copy of
  before goes to `/var/db/daemoxcp-web/vhost-history/<site>/`, root's, the last three kept.
- **The start-time migration**: each site's settings read from its file as it is (the creation's and every writer's
  forms are known), the file drawn again, compared; a site whose file has lines the template does not know (edited by
  hand) is drawn too, its file of before kept in the history and said on the Sites page, never thrown away silently. The
  second start: nothing.
- The other writers become settings changes: caching, PHP errors, the PHP move (the socket), isolation, the checker's
  fixes (most of the checker goes: a drawn file has nothing to fix).

### 3.2 What a site's file says

- `listen 443 ssl` (and `[::]:443` where the kernel has IPv6), `http2 on`.
- Mozilla's intermediate profile: TLS 1.2 and 1.3, ECDHE with AES-GCM or ChaCha20, `ssl_prefer_server_ciphers off`,
  `ssl_session_cache shared:SSL:10m`, `ssl_session_timeout 1d`, `ssl_session_tickets off`; the chain in `ssl_certificate`
  (full chain), OCSP stapling when the certificate has a responder.
- Headers: `X-Content-Type-Options nosniff`, `Referrer-Policy strict-origin-when-cross-origin`, `X-Frame-Options
  SAMEORIGIN` (each can be turned off for the site); HSTS on every site, `max-age=63072000; includeSubDomains` (the
  owner's rule: always and only HTTPS, subdomains included); `preload` turned on per site, saying what it means (a list
  built into the browsers, months to leave). Plain HTTP never serves a page: port 80 is closed, or, switched on in
  Settings, answers only with the 301 to https.
- The visitor's real address: one file of the panel's (`daemoxcp-realip.conf`, included by nginx.conf) with
  `set_real_ip_from` for each of Cloudflare's ranges (the list the panel keeps, CloudflareRanges) and `real_ip_header
  CF-Connecting-IP`: trusted only from Cloudflare, as r18 says; a site not behind Cloudflare is unchanged.
- PHP: `fastcgi_read_timeout` as the pool's limit, `fastcgi_param HTTP_PROXY ""` (httpoxy), the error settings without
  `E_STRICT`.
- Caching: `immutable` only for names that carry a version (hash or `?v=`), `max-age` for the rest.
- The site's logs rotated by newsyslog (a file of the panel's in `/usr/local/etc/newsyslog.conf.d`), kept 14 days.

### 3.3 Certificates

- **Let's Encrypt** with acme.sh from FreeBSD's package (`security/acme.sh`), as user `acme` (DaemoxCP Mail's
  `AcmeUser`: requesting needs no root; a CVE in 2023 let an ACME server run commands through acme.sh), through
  Cloudflare's DNS, which works with port 80 closed and with the site behind Cloudflare's proxy. Root only puts the
  certificate in the site's `ssl/` and reloads (a root operation). The panel renews (once a day, 30 days before the end)
  and installs each renewal; the Sites page shows each site's expiry, and the report says the ones close to it.
  Stage 4 makes it safer than DaemoxCP Mail's way (measured on the VM with Pebble, Let's Encrypt's test server, before
  the code), and the mail panel follows afterwards:
  - **The token never reaches acme.sh.** acme.sh runs in its DNS manual mode: it prints the TXT records it needs, the
    panel writes them at Cloudflare itself (its accounts, as for the sites' DNS), waits until the zone's name servers
    answer with them, lets acme.sh finish, and removes them. With `dns_cf` the token sat in acme.sh's environment and
    acme.sh saved it in its `account.conf`.
  - **The key never reaches acme.** Root makes the key (EC P-256, a new one at every renewal) and the request
    (`openssl req`); acme.sh only signs the request (`--signcsr`). acme's folder holds certificates, never a key.
  - **Root never opens acme's files.** The chain is read as acme (`head -c`, a megabyte at most), then checked as a
    value from outside: readable, the key root made, every name of the site, valid now, and chained to a root the
    system trusts (`/etc/ssl/cert.pem`); only then written into `ssl/` by the same writer as a pasted certificate
    (nginx -t, put back if refused). DaemoxCP Mail copies the files as root with links followed, and takes the folder
    from acme.sh's output.
  - **acme.sh without a shell**: `chroot -u acme -g acme / env -i -C /var/db/acme PATH=... HOME=/var/db/acme`
    (RunAs), the account registered without an email address. The request is in a folder of root's that acme only
    reads (`root:acme 0750`).
  - A TXT record the panel wrote is remembered before the order goes on, and removed at the next start if the panel
    stopped halfway; only a record named `_acme-challenge.<a name of the order>` with a value of 43 base64url characters
    is ever written, and only that record is ever removed (its id, its name, its type and its value as Cloudflare shows
    them).
- **Pasted** as today, but checked before anything is written (PemTls): the key matches the certificate, the certificate
  covers the site's name and aliases, it is not expired; a chain pasted apart sent with it.
- **The parent site's** certificate for a subdomain, as today (a wildcard).
- (Choice 1 says whether Cloudflare's Origin CA is offered too.)

### 3.4 The site's making and its pages

- The form: the name (a full domain name, #163), aliases, the certificate's source, the PHP version ("Default (PHP 8.4)"
  first), Cloudflare's DNS (as today). Its result on the page, not in a window that disappears.
- Made in one transaction-like order: the user and the folders, the certificate checked, the pool, the file drawn and
  tested, the reload; any failure undoes all of it, nothing left live.
- Deleting: as today (files kept), and the site's user, crontab, rctl, pf and allow entries removed with it. (Planned: the
  user's files stay, owned by its number, as FreeBSD does. Stage 5 found that pw gives that number to the next user, so
  the kept folder is closed to root instead.)
- The Sites list: each site's PHP, certificate (source, expiry), HSTS, and the actions.

### 3.5 Out of root (ROOT-REDUCTION.md stage 6)

The site routes move to the work part. Root keeps a closed list of operations, each checking its values:
`site.make` (user, folders, owners), `site.keys` (a certificate and key into `ssl/`, 0600), `site.config` (the drawn file:
SiteConfig.write), `site.pool` (the pool on the server or in a jail), `site.php` (the PHP move: jexec, mounts, fstab),
`site.runAs` (the file manager and the backups as the site's user), `site.remove`, `nginx.testAndReload`, `acme.deploy`.
The Cloudflare DNS calls go to the work part, which holds the accounts already.

### 3.6 Audit, confirmation, keys

- Every site action in the audit log: who, what, the value of before (never a key).
- Deleting a site, changing its certificate or key, and downloading a backup that holds a key ask who you are (the
  recent confirmation of the other dangerous actions).
- The TLS key leaves the server only to the roles that can manage sites (choice 3).

## 4. Stages

Each with its start-time migration (silent the second time), its tests with faults planted, the suite, the VM, the
browser.

1. **Robustness now** (no choice needed): the creation and the certificate change undone when nginx refuses; caching
   tested before it is said done; the chain sent; a pasted certificate checked against its key and name; the
   `.backup` copies moved out of nginx's folder, three kept; the site logs rotated.
2. **One writer**: the `sites` table, SiteConfig (template, reader, write), every writer turned into a settings change,
   the migration of existing sites (with the bench of before and the clean install's sites).
3. **HTTPS of today**: HTTP/2, TLS profile, headers, HSTS, the real address behind Cloudflare.
4. **Certificates**: acme.sh as `acme`, Let's Encrypt through Cloudflare's DNS, renewals, expiry on the pages.
5. **The making and the pages**: PHP version in the form, one undoable order, deletion complete, the Sites list.
6. **Out of root** (ROOT-REDUCTION.md stage 6), audit, confirmation, keys.
7. **Documentation and the full round**: README, a clean install, the bench of before, the browser flows of the site
   pages (new).

### Stage 1, done (01/12/2026)

- A creation nginx refuses is undone: its nginx file archived as a deleted site's, the folder it made removed (never
  through a link), a folder of before kept. A certificate change nginx refuses puts the file, the certificate, the key
  and the chain back as they were. Caching runs `nginx -t` (the file put back if refused) and reads the reload's outcome.
- A certificate is checked before anything is written (SiteCertificateCheck): readable, valid now, its key its own, for
  the site's name and every alias; said in a site's words. Self-signed allowed.
- The copies before each change go to `configurations_files/vhost-history/<site>/` (root's), three kept, never in nginx's
  folder; at the start the copies of before are moved there; a deleted site's history goes to the archive with it. (The
  plan said `/var/db`; next to nginx's folder the tests' moved folders carry it with them, and it is root's all the same.)
- The sites' logs rotated by newsyslog (`/usr/local/etc/newsyslog.conf.d/daemoxcp-sites.conf`): every night, fourteen
  kept, bzip2. Measured: nginx's master, reopening its logs on USR1, gives them to its workers' user (`www`, the group and
  640 kept: its workers reopen them too), so the new file is made `www:<site's user>` at once; a line naming an unknown
  user is skipped by newsyslog, the others still rotated.
- **Corrected on 28/12/2026, found on a real server after its first midnight.** The measure above was taken in a folder
  everybody may enter. A site's `logs/` was root's 750, its group the site's: on USR1 the master opened the new logs, the
  workers (`www`) could not ("open() ... failed (13: Permission denied)" in nginx's own log), and went on writing in the
  file just taken away, until nginx's next reload. Now `logs/` is 751: `www` passes, and nobody else lists it; at the first
  start with this version the folders are opened and nginx asked to open its logs again, without a reload.
  NightRotationTest rotates for real, with workers that are `www`, and sees the visit lost when the folder is closed.
- **nginx's own logs and PHP-FPM's** (`ServiceLogs`, the same day): nothing on FreeBSD rotates them, and on a real server
  PHP-FPM's was 241 MB. `/usr/local/etc/newsyslog.conf.d/daemoxcp-services.conf`: every night, fourteen kept; PHP-FPM's only
  while the server's own PHP-FPM is on; a log another newsyslog file rotates is left to that one.
- The certificate chain sent with the certificate moves to stage 3, where the template is written once.

### Stage 2, done (01/12/2026)

- One template (`SiteConfig.render`) draws a site's file from its settings: aliases, caching days, PHP's error settings,
  PHP's socket. It draws, byte for byte, the file the creation script wrote (with the IPv6 and hardening lines the start
  added): measured on the clean install, the three sites' files came out identical at the upgrade's start.
- The settings are a row per site in the panel's settings (`site_config_<site>`, JSON), as the site's PHP choice already
  is (`site_php_<site>`), with the fingerprint (SHA-256) of the file last drawn. The plan said a `sites` table; the
  settings rows need no schema change and are where the panel already keeps a site's choices.
- `SiteConfig.write`: the drawn text checked by its own guard (only the template's directives, `include` only of
  `fastcgi_params`, every path inside the site's folder and without `..` or `$`, a socket the panel makes: the shared one,
  the site user's, or its own in a PHP jail; one server block), a copy kept (VhostHistory), written atomically, `nginx -t`
  through VirtualHost's nginx (the one place that runs it); refused, the file and the stored settings of before put back
  and nginx's own words said; accepted, a graceful reload when asked. The same text writes nothing.
- Every writer became a settings change: the creation (the shell script `create_virtualhost.sh` is gone, and removed from
  `install_scripts` at the start), the certificate change (its refusal puts the certificate files back and draws the file
  from the settings of before, nginx's reload read), regenerate (caching and PHP's settings now kept), caching, PHP's
  error settings (the unused "custom" action removed), the site check's fixes (one drawing per site, one reload), isolation
  and the PHP moves. The aliases are checked once, in the settings: host names with a dot (or `*.host`), lowercase, each
  once; anything else is left out and said in the log. A chain file is named only when it holds a certificate.
- The start (`SiteConfig.ensureAtBoot`, after the copies of before are moved): each site's file compared with the one its
  settings draw. The same, nothing written. Different, drawn again: a file the panel drew itself (its fingerprint) only
  follows the template or the machine (IPv6, a chain) with nothing to say; any other file (made before, or edited by hand)
  has the lines the drawing does not keep recorded (`site_config_notkept_<site>`, comments and blank lines aside) and said
  by the site check, whose fix notes them as seen; the file of before stays in its history. nginx refusing a drawing
  puts it back and the next start tries again. One reload when something was drawn; the second start writes nothing, not
  even in the panel's settings. The three migrations that edited the files by text (VhostIpv6, VhostHardening and the
  sites' part of EnglishComments) are gone: the drawing does their work.
- A deleted site's settings and note are forgotten with it.

### Stage 3, done (05/12/2026)

- **h2 and TLS** (TlsProfile): `http2 on`; Mozilla's intermediate profile, guidelines 6.0 (now kept by the TLSRef project):
  TLS 1.2 and 1.3, the six ECDHE suites with AES-GCM or ChaCha20 in its order, the client choosing
  (`ssl_prefer_server_ciphers off`), the groups `X25519MLKEM768:X25519:prime256v1:secp384r1` (without the post-quantum
  one when nginx's OpenSSL is older than 3.5, read from `nginx -V`), `ssl_session_timeout 1d`,
  `ssl_session_cache shared:MozSSL:10m` (the profile's name), `ssl_session_tickets off`. Until then: nginx's default
  `HIGH:!aNULL:!MD5` with the server's order, CBC and suites without forward secrecy allowed.
- **The default server for 443 carries the same profile, and must.** Measured on the VM (nginx 1.30.7, OpenSSL 3.5.9):
  with a site's name, nginx takes the site's protocols, suites and session tickets, but the key exchange groups of the
  default server; without the profile there, a site's TLS 1.3 took secp521r1 and the finite field groups whatever its
  own `ssl_ecdh_curve` said.
- **The chain sent** (SiteChain): `<site>.fullchain.crt` holds the certificate's blocks then the pasted chain's, each
  once, in 64 columns; `ssl_certificate` names it (the certificate file as it is when there is no chain). Until then the
  chain was only in `ssl_trusted_certificate`, which nginx never sends: a browser without the intermediate refused the
  site.
- **OCSP stapling** when the certificate names an http(s) responder and its issuer is in the chain:
  `<site>.ocsp.crt` holds the chain and the system's roots (`/etc/ssl/cert.pem`). Measured with an openssl responder:
  an answer signed by the issuer staples with the chain alone, one signed by a delegated responder (as many CAs do) only
  with the root as well. A responder by name gets `resolver` with the name servers of resolv.conf (addresses only, never
  one with a zone such as `fe80::1%vtnet0`, which nginx refuses; IPv6 only with IPv6, `ipv6=off` otherwise). Let's
  Encrypt has no responder since 2025: its sites simply have no stapling. Both files root's 0644 in `ssl/`, written only
  when they change, removed when not needed, never through a link (JailFiles), a file over a megabyte not read.
- **Headers**: HSTS `max-age=63072000; includeSubDomains` always, on errors too (`always`); `X-Content-Type-Options
  nosniff`, `Referrer-Policy strict-origin-when-cross-origin`, `X-Frame-Options SAMEORIGIN`, each on by default and
  switchable per site; `preload` per site, off by default, asked again on the page. All of them written again in the
  static files' block when caching adds its own `add_header` (nginx then drops the server's). The site's page has an
  HTTPS card with the four switches (`/api/vhost_https`, sites.view to read, sites.manage to change, CSRF).
- **The visitor's address** (NginxRealIp): `daemoxcp-http.d/realip.conf` with `real_ip_header CF-Connecting-IP` and a
  `set_real_ip_from` for each of Cloudflare's ranges (the list the panel keeps; each range checked again), rewritten when
  the list changes (after pf). The plan named the file `daemoxcp-realip.conf` beside nginx.conf; it lives in the panel's
  own include folder instead, whose include line is now added at every start: until then it was added only when the
  port 80 switch was turned on, so on a server with the switch off the default server for 443 was never read.
- **PHP**: `fastcgi_read_timeout 300s`, the pool's `request_terminate_timeout` (one constant for both); `fastcgi_param
  HTTP_PROXY ""` after `fastcgi_params` (httpoxy); production's error settings without `E_STRICT` (deprecated since
  PHP 8.4; the old text still read as production). The jails' own php.ini (when the server has none to copy) without
  `E_STRICT` and `session.sid_length`, both deprecated in PHP 8.4 and said in the error log at every start of a pool.
- **Caching**: `expires` gives `max-age`; `Cache-Control: public, immutable` only for an address with a version (a
  hexadecimal hash of eight or more characters with letters and digits after `.` or `-`, or `?v=`/`?ver=`), through a
  server-level `set` and two `if ... { set }` (the use nginx documents as safe). Until then every static file was
  immutable, and a changed `style.css` kept its old copy.
- The guard knows the new lines and takes `set`, `if` and `add_header` only as the template writes them, `resolver`
  only with name servers and its two options. The start draws every site again: a file the old panel made loses only the
  panel's own lines of before (the old ciphers, the old HSTS, the old caching header, `E_STRICT`), never said as lost.
- nginx.conf has one text (`NginxScript.NGINX_CONF`): the NGINX page's repair of an empty nginx.conf wrote a second copy
  without the user `www` and the panel's include folder.

### Stage 4, done (05/12/2026)

- **The site's page** has a Certificate card: the certificate in use (its end, its issuer, its names) and where it comes
  from; "Get it from Let's Encrypt" (or "Renew now"), "Stop renewing", and the install of acme.sh when it is missing
  (FreeBSD's package, system.manage with the recent confirmation, in the packages' turn). An order is a job the page
  follows; its log is also on disk, `/var/db/daemoxcp-web/acme-logs/` (root's 0700, the last 30). `/api/vhost_certificate`:
  sites.view to read, sites.manage to order or stop, CSRF; answered by the root part. The Sites list has a certificate
  column (its end, in words and an icon, and whether Let's Encrypt renews it); the report has a section for the sites'
  certificates, and its to-do list says the ones expired, failing, or ending within 21 days.
- **An order** (SiteAcme, one at a time): the site's names (its own and its aliases) checked as host names; each name's
  zone, the most specific of every Cloudflare account of the panel; the records an earlier order left removed; then
  root's new key and request, acme.sh's account made known to Let's Encrypt (below), the order, the TXT records written,
  every name server of the zone asked directly (`drill`, no recursion, up to 3 minutes) until each answers with each
  value, acme.sh told to finish, the records removed whatever happened (a `finally`), the chain read as acme and checked,
  installed by SiteCertificateInstall (the one writer, shared with a pasted certificate: the files with SiteKeys's rights,
  the site's file drawn, the reload; refused, everything put back). The key and the request are removed once installed,
  and when the order ends without a certificate the panel can read (the account refused, a record refused, Let's Encrypt
  refusing): no certificate exists for that key. An install refused keeps them: the next try installs the certificate acme.sh already has without a new order (Let's
  Encrypt's limits), after checking it is this site's and fits its key.
- **The renewals**: 10 minutes after each start, then every 24 hours; a site is due 30 days before the end (or without a
  readable certificate); an automatic try that failed is not repeated for 20 hours (a try by hand is never held back).
  With a restart scheduled, or when whether one is cannot be known, the round touches nothing, not even the records left
  at Cloudflare (as every other change: restart-scheduled-read-only).
- **The state follows the certificate**: Let's Encrypt renews a site once an order asked by hand installed its
  certificate. A failed first try leaves the site's own certificate, not renewed; a pasted certificate stops the
  renewals; "Stop renewing" leaves the certificate until it ends. A deleted site's state, key, request and acme.sh's
  folder go with it (`acme.sh --remove`, then the folder removed as acme).
- **Cloudflare**: `addTxtRecord` answers with the record already there with the same value (Cloudflare refuses a second
  identical one), `zoneNameServers` reads the zone's name servers (host names only, at most eight). A record is removed
  only when Cloudflare shows, under the remembered id, a TXT of that name with that value; anything else is left alone
  and forgotten. The remembered list (`acme_txt_pending`, in the panel's settings) is read back checked: Cloudflare ids,
  the `_acme-challenge.` prefix, a host name, a challenge's value.
- **Measured on Pebble and acme.sh 3.1.6**, each turned into code or a refusal:
  - acme.sh registers its account only when it has none saved (`issue`, line 5437): a server that no longer knows the
    saved account refuses every order (`accountDoesNotExist`). The panel registers before every new order
    (`--register-account`, no email; the same key: the server answers with the account it has, or makes it again).
  - A request without a subject (a name over 64 characters, the limit of a common name) with a single name: `signcsr`
    takes the first name as its subject and the rest with `cut -d , -f 2-`, which gives back the only name. The name is
    ordered twice, the same challenge answered twice, the order refused. A site whose only name is over 64 characters is
    refused before anything is asked, with the advice to add an alias (two names work: no subject, both in
    subjectAltName).
  - acme.sh reads `account.conf` after its command line, so a `CA_BUNDLE` saved there wins over `--ca-bundle` (only the
    tests give one; the tests remove it, as acme, before and after).
  - On a failure the page says the ACME error's own `detail`, or the server's reason on acme.sh's "Verification error"
    line (Pebble: "Correct value not found for DNS challenge"), never acme.sh's last lines (a pointer to its log, the
    advice that manual mode cannot renew by itself).
  - acme.sh ends with 0 and no records to write when every name is still validated at the server (an authorization
    reused): the certificate is installed at once, nothing written at Cloudflare. Pebble reuses one in a hundred even with
    `PEBBLE_AUTHZREUSE=0` (`wfe.go`, line 1565, `rand.Intn(100) > authzReusePercent`): the tests make acme.sh a new account
    before every order that must write every record.
  - acme.sh writes every command, at its debug level, to `/var/log/acme.sh.log` (about half a megabyte an order), and the
    package's newsyslog line (`newsyslog.conf.d/acme.sh.conf`) is commented out: nothing rotated it. AcmeLog writes
    `daemoxcp-acme.conf` next to it while acme.sh is installed and that line is not in use: every night, fourteen kept,
    compressed, acme's 640. Removed when acme.sh is not installed: newsyslog stops at an unknown owner ("error in config
    file; unknown user") and with it every rotation of the server. At every start, after the install from the card, and in
    the daily round (acme.sh removed or put back by hand); the second time, nothing.
  - `drill -Q` prints each TXT string quoted, one per line, and nothing (exit 0) when the name has none.
- **Cloudflare refusing or not answering** (a revoked token, the network down) is said as such, with the account and
  Cloudflare's reason (printable, 200 characters at most; a reason is never "null"), not as "no zone": the zone may well
  be there. A zone found in another account is still used: a site's renewal does not wait for an account it does not
  need.
- **The site's own certificate saved again** (the form saved as it is) keeps the renewals: only another certificate stops
  them, compared by its bytes, not its text.
- **The words**: a certificate the panel does not renew is "Not renewed by the panel" on the page, the Sites list and the
  report (before stage 4 every site's certificate was its owner's, never pasted on that page). The question dialog of
  every page (`panelAsk`) gives the focus back to what opened it, after Esc or Cancel; "Go ahead" clicked while it still
  fades in (Bootstrap does not close a window then) closes it once open, instead of leaving the question on the screen.
- **The reasons** are kept in each language (`Translated`): a renewal of the panel's own has no reader, and several
  administrators may read different languages, so a reason saved as one language's text was wrong for the others. Each
  is the panel's sentence in every language, with acme.sh's and Cloudflare's own words in it as they came (the order runs
  with English as its language, so the panel's words about a call to Cloudflare that failed are English too, as an
  exception's are); the page and the report say it in their reader's language, the panel's log, the job's log and the
  audit log in English. Every reason ends with one full stop before what follows ("Not done: ... The site keeps its
  certificate of before.").
- **Tested**: `SiteAcmeTest` on the VM, 128 checks, with Pebble and its DNS server started and stopped by their PIDs and
  a Cloudflare of the test's own that puts each record in that DNS server: real orders (two names, a long name with its
  alias, a single short name, a server that forgot the account), renewals with a new key, and each failure leaving the
  certificate as it was and nothing at Cloudflare (a record refused, name servers that never answer or answer an old
  value, a removal refused then done by the next round and the next order, nginx refusing the install, a chain to no
  trusted root, another site's certificate in acme's folder, a link to a file of root's there, a link in place of root's
  folder of the keys), the key and the request removed after every order that ends without a certificate, entries of
  the remembered list that are not an order's, acme.sh's output and time bounded with everything it started; the reasons
  read back from the saved state in each language, Cloudflare's words as they came, one full stop. `TranslatedTest`, 14
  checks. `RootGateTest`: the page's requests pass the root part's gate (a job is followed with `jobId`; the same id
  under `job`, a 64-hex token's name, is refused).
  The page in the browser, on the VM's panel, against a bench of the test's own (Pebble, its DNS server and a Cloudflare
  that answers at Cloudflare's name, the sites' real names pinned to the bench for IPv4 and IPv6, so nothing reaches the
  real Let's Encrypt or Cloudflare; everything put back after, checked file by file): a Cloudflare account added, acme.sh
  installed from the card, the order with the keyboard (Enter asks, the focus on Cancel; Esc sends nothing and gives the
  focus back), "Renew now", the Sites list, the form saved as it is, Cloudflare not answering (the reason with one full
  stop, then read in Italian with the language cookie put back), the renewals stopped, the certificate of before pasted
  back to the byte, a site made, its certificate got and the site deleted: 37 checks, all passed.
  Faults planted in the code (145, the test kit's vhost4-plant.py), one at a time, each against the test that covers it:
  every one fails the check it breaks. Seven did so only after their test was made stronger; five that stopped the test
  with an exception now fail its check first; the root of a chain kept in the path is caught by SiteHttpsTest (a root
  whose dates are past), not by SiteAcmeTest (Pebble's root is in its dates). Two showed a line that did nothing, and
  the line went: a test for "#" in AcmeLog.rotates (a line commented out never starts with the log's path) and a test
  for null in SiteAcme.sentence (its only caller never gives null).

### Stage 5, done (06/12/2026)

- **The "New site" form** asks for the name, the aliases, the PHP and the certificate's source. The PHP list starts with
  "Default (PHP x.y)" and has the server's PHP only before the sites move to the jails. A version without its jail is
  shown but cannot be chosen ("install it from the PHP page"). The source is Let's Encrypt or a certificate given (pasted,
  or the parent site's, whose key the server copies). Let's Encrypt is chosen by itself when the name's zone is at one of
  the panel's Cloudflare accounts and acme.sh is installed, unless the administrator chose; acme.sh can be installed from
  the form. The outcome stays on the page, with a link to the site's page (focused) and one back to the Sites list.
- **Everything checked before anything is made**, and refused, never cleaned: the name; each alias (a name without a dot
  is one under the site's, "www"; until now an alias that was not a host name was dropped in silence); for Let's Encrypt,
  acme.sh and a name it can be asked for; for a certificate given, the PEM texts, the certificate against its key and its
  names; the PHP (one the form offers, its jail there); Cloudflare's custom address (until now checked after the site was
  made); a name being made already (409). The root part's gate takes `source` as `certificate` or `letsencrypt` only.
- **The making is a job** the page follows (`GET /insert_vhost?jobId=`; `?form=1` gives what the form offers), watched by
  RunningWork like the other jobs, so a restart does not cut it. With Let's Encrypt the certificate comes first
  (`SiteAcme.obtainForNew`, in the orders' turn): nothing of the site exists until it is got, and when it is not, the page
  says why in its reader's language with the log's place, and the order's key is gone. Then the folders, the
  certificate's files, the site's file drawn and tested, its pages, its user and its PHP (the version asked for); any
  failure undoes all of it, as a deletion would (its pool and its user too). Then the logs' rotation and the Cloudflare
  record. Let's Encrypt renews the site from the start. The audit log has SITE_CREATED with the source and the PHP.
- **A new alias on a site Let's Encrypt renews**: the site's form sent back with its certificate as it is and an alias the
  certificate does not cover now orders the certificate for the new names; the aliases change with its install, and a
  failure leaves the site as it was. Until now the form refused it ("does not cover the alias"), so such a site could
  never get one. A certificate pasted must still cover the aliases.
- **Deleting a site** also takes its system user away: its crontab copied into the archive first (root's 0600, without
  crontab's header; `pw userdel` removes the crontab), what still runs with its uid stopped (`pkill -KILL -U`, then `-u`
  for a program of its started by another), the user removed with `pw userdel` (never `-r`), the limits (rctl), pf's rules
  and cron.allow written again without it, in its PHP jail too. Its folder stays with its files, **closed to everyone but
  root (root:wheel 0700)**. The plan said the files would stay owned by the user's number, as FreeBSD does; measured on
  the VM, `pw` gives the next user the number after the highest in use, so the number of the last site deleted goes to
  the next site made, which would own the kept files, the private key included. A site made again with the same name
  gets the folder back, given to its new user. The deletion's question and its outcome say all of this.
- **The Sites list** has a PHP column (the server's PHP, or "PHP x.y" for a jail) and an HTTPS column (HSTS, two years,
  and the preload when a site asked for it, from `GET /api/vhost_https?all=1`), next to stage 4's certificate column. The
  table has a caption and its headers their scope.
- **Found on the way and fixed**: the query's values were trimmed (`" site"` taken as `"site"`); Cloudflare's custom
  address was trimmed too, and so was the parent site's name whose key is copied; the form trimmed the name before
  sending it. All are now sent and read as typed, and refused when they are not right (rule r4). An exception no step
  of the making expected left the site half made: it is undone as a step's failure is. Two makings started in the same
  millisecond had the same job id, one hiding the other: the id has a sequence number too. The making's answers say
  their charset.
- **Found by the review of the stage and fixed**: a site could be deleted while it was being made, the making then
  finishing a site with no nginx file: making and deleting now share one list of the names in use, and the second asks
  to wait (409). The crontab was looked for after the site's nginx file had moved to the archive, so a site in a PHP
  jail was taken for one on the server and its crontab was not copied: the jail is read before. When a making failed
  after nginx had taken the site and the undoing could not take it away, the folder was removed under a site still
  served: it stays now, and the page says so. Let's Encrypt's renewals were recorded after the order's key was deleted,
  so a failure there left neither: the record comes first, and a failure to record is said on the page, with "Renew
  now". A site deleted from a jail stayed in the jail's cron allow file: it is written again without it. The form chose
  a PHP whose jail is missing when the default was one: the first ready one is chosen. The root part's gate checks a
  shape without the spaces at the edges (for every field), so `"letsencrypt "` passes the gate: the handler refuses it.
- **Found by the browser flows of the stage and fixed**: a site deleted and made again with the same name got its kept
  folder back given to **another site's user**. The root part looked a name's uid up with `uid_from_user` (and a group's
  with `gid_from_group`), which keep every answer for the life of the process (pwcache(3)): it still held the uid the
  name had before, which `pw` had meanwhile given to the next site made. Measured as well, in one thread a name made
  after its first lookup was not found at all. Both are now asked to the system every time (`getpwnam_r`,
  `getgrnam_r`; NativeIdsTest, which fails 4 checks with the code of before). The sentence saying why a new alias orders
  a certificate stays on the certificate card with the order's log and outcome: as a notice it went away after ten
  seconds, while the order takes minutes. The suite found the tests' seam for the making (`CreateVhost.maker`) written
  without `volatile`, which a request could read stale: now volatile (HandlerStateTest).
- Tested: VhostRoutesTest (the making as a job with its real steps: every refusal before anything is made, the undoing
  at each failing step, Let's Encrypt first, a new alias ordering the certificate for the new names, the form's choices),
  SiteUserTest (a deletion with its user: the crontab copied, what still runs stopped, `pw`, the folder closed, each
  failure said), SitesIsolationTest, SiteAcmeTest (an order for a new site), NativeIdsTest, and the browser flow on the
  VM's panel against the bench of stage 4 (57 checks, all OK on 06/12/2026). 78 faults planted; the 20 that escaped
  the first run became checks or fixes, and each was caught on its second run.

### Stage 6, done (06/12/2026)

The sites out of root, in four stages of their own, each with its faults planted, the whole suite and the browser's
flows: `SITES-OUT-OF-ROOT.md` section 6. 6a (#197): the sites' APIs in one shape, the key off the edit page, the
confirmations and the audit lines. 6b (#198): Cloudflare and the name servers asked by the work part, every answer
checked by root, measured with pf's counters (root 0 packets to Cloudflare, to Let's Encrypt and to the name server).
6c (#199): the sites' pages served by the work part, every change made by root once per request. 6d: the file manager
served by the work part, root running the site's worker and writing the lines.

### Stage 7, done (12/12/2026)

The README says what the sites are now (one template, HTTPS of today, Let's Encrypt through Cloudflare's DNS, a new
site in one job, their pages without root). Then the whole of it tried the way an owner meets it, and what that found
fixed, each fix with its faults planted:

- **The bench of before**, five times: the VM with the old panel (92dd8f59) and its six hand-made sites, upgraded with
  `upgrade-panel.sh` to the branch's jar and taken back with `rollback-panel.sh` (exit 0, the old jar answering, the
  six sites 200). It found that the upgrade compared the state while the start's work still ran in its threads (the
  PHP jails wait up to 90 seconds after a boot): the start's work is now counted (StartWork), the line "the work at
  start is over" said once all of it is done, and `upgrade-panel.sh` waits for it. It found requests answered 404
  while a site that had its whole folder in a jail moved to its three mounts: the jail's PHP-FPM is now held still
  (SIGSTOP) from the unmount to the three mounts, half a second, and requests wait instead of failing; a move undone
  only once PHP-FPM is let go. The fourth run: the migrations once, the state as the snapshot, the second and third
  starts with nothing to do, 2632 requests during the upgrade, none answered otherwise than before; the flows on the
  sites after it all passed. The fifth, with the final jar after the closing round: 1274 requests during the upgrade,
  none answered otherwise than before, the same three starts, the 26 checks of the sites after it all passed.
- **A clean install from the README** on a VM reset to the clean copy: FreeBSD updated, the menu's options 1 to 5,
  the emergency code, the panel started from the menu, the passkey, the service installed from the Server page and
  started, the panel upgraded with the README's script, three sites made from the "New site" page, each in PHP 8.4's
  jail. It found: options 3, 4 and 5 paused at the end of their script and then printed what came after (PHP's jail,
  MySQL's socket, Kafka's access), gone at once with the menu: now one pause after the last line; the emergency code's
  window did not wrap and cut its instructions at the terminal's edge: every message window of the console is now the
  one that wraps; on the first start the root operations' socket was opened before the work part's group existed
  ("could not be opened: null") and the work part had no root operation until a restart: it is now opened once the
  group exists, and a failure says why; the stop said "LEFT: processes of daemoxcp_work still running" for a user not
  made yet: a user that does not exist runs nothing; started from the menu before option 3, the panel had no data
  folder and the work part did not start: it is made for the work part's log. The first start tried again on a fresh
  copy: no warning, the socket open, the work part answering.
- **The browser flows of the Sites pages** (new, `sitesflow.js`): a site made from the "New site" page, changed from
  its page (an alias its certificate does not cover refused and said, a certificate that covers it, caching, PHP's
  preset, the frames header, drawn again with nothing written, a fixed PHP version) and deleted from the list, while
  requests run on the other three sites the whole time: none answered otherwise than at the start.
- On the way: a notice whose text already began with "Error:" was read "Error: Error:" by screen readers; and the
  first run of the sites' flow on the clean install, with the VM busy, stopped once on Chrome's
  "net::ERR_TOO_MANY_RETRIES". Chrome's network log showed it is the bench, not the panel: with the VM's self-signed
  certificate every new connection fails its check and Playwright has Chrome start the request over; with the VM busy
  and the six connections of the panel's name in use, the request was started over until Chrome gave up. With a real
  certificate nothing of it happens, and the kit's Chrome now trusts the bench's key as it would a real certificate
  (no certificate error, no restart measured after). Looking for it, a real gap: an exception that escaped a route's
  handler made the JDK's server close the connection with no answer and nothing in the log. Every route the server
  answers itself now answers 500 with the generic text and says the route and the exception in the log, as the root
  part already did for a forwarded request.
- The closing round on the clean install found:
  - **MySQL's "restart needed" on every clean install.** The package was mysql84-server 8.4.13.1 while its mysqld says
    8.4.13, and the Home's versions and the MySQL 8.4 check compared the package's text with the running server's
    (the check as a prefix: "8.4.13" does not start with "8.4.13.1", and "8.4.13" would start with "8.4.1"). The
    running server is now compared with what the mysqld on the disk says of itself, the package only when the binary
    does not answer, and one release never taken for another (8.4.1 and 8.4.13, 8.4 and 8.4.13).
  - **acme.sh never installed on a clean install.** Right as the panel does it (only when a site's card asks for it),
    but three test classes stopped on an exception naming nothing: two now say what they need. acme.sh was installed
    from a site's certificate card, as a person does it: the package, the user acme, its log's rotation, the audit log.
  - **SiteAcmeTest ended half-way left its bench running** (Pebble and two name servers) and its names in acme's
    home, and the next run measured the earlier run's Pebble: it now stops the bench when ended by a signal, refuses
    to start on the bench's ports in use, and forgets its names at the start as at the end.
  - Two checks of the kit measured the VM's load, not what they are for (a 401 of a request still in flight at the
    logout right after the panel's restart; a Kafka status of 3.4 s during a snapshot, with the VM at 200 MB free): the
    first now waits for the page's data, the second tells the handlers' lock held (a call waiting the whole snapshot)
    from a busy machine.
- The closing round run again found:
  - **The Kafka page's topics answered 500 with Kafka well.** Each of Kafka's command-line tools is a JVM of its own,
    and its start alone took 6 to 10 s on the 4 GB VM when quiet, over 10 s during the round; the list had 10 s, a
    change 15, the quorum 10, the console consumer 25 with its own 10 s of waiting, each call its own. Now one limit in
    one place (KafkaTopics.TOOL_SECONDS, 30 s), and for the console consumer that limit and its own wait; a tool that
    never answers is still refused, not waited for.
  - PHP-FPM's reload test took the pid file away for 14 s for its "PHP-FPM not answering at all", and a first reload
    command of 5 s on the loaded VM made the panel's wait end after the file was back: the panel rightly reloaded the
    second time. The file is now away for the whole reload.
- The 20 test classes the suite's list leaves out (the real MySQL and Kafka behind seams, PHP-FPM's reload), run one
  after another with MysqlTlsConfTest last and alone: 19 green at once, and MysqlOwnershipTest read the MySQL page's
  list wrongly, not the panel. mot_a_1 has two rows in that list, newest first: mot_u1's and mot_dup's, made later and
  left in the panel's list when its account is dropped by hand. Looked for by the database alone, the row was mot_dup's
  whenever the two were made in two different seconds. Now looked for by the database and the user.

## 5. How it is tested

- SiteConfig: the template's text for every combination of settings; the reader refusing what it must (an `include`, a
  path outside the site, a directive it does not know); the write undone at each failing step.
- The migration: real files of every form the old writers made (the bench of before has them), drawn again, the
  differences said; hand-edited files kept.
- Certificates: the real acme.sh against Pebble, Let's Encrypt's test server, on the VM (`--server` to it, its CA with
  `--ca-bundle`), with Pebble's DNS server and a Cloudflare of the test's own, for the issue and the renewal; the
  install's checks (a link in acme's folder, a key of another site, a chain to no trusted root).
- On the VM: the real nginx (`nginx -t`, ALPN h2, the cipher list with `openssl s_client`, the headers), a real
  Let's Encrypt staging certificate if the owner gives a test zone on Cloudflare (choice 1).
- Browser flows of the Sites pages: make, change, delete, with requests running on the other sites.

## 6. Choices for the owner (taken on 01/12/2026)

1. **Certificates offered at a site's making.**
   - **(a)** Let's Encrypt through Cloudflare's DNS (acme.sh as `acme`), pasting, the parent's. Recommended: no port 80,
     works behind Cloudflare's proxy, renewed by itself, as DaemoxCP Mail does.
   - **(b)** (a) and Cloudflare's Origin CA (a 15-year certificate valid only behind Cloudflare; it needs an Origin CA
     key in the account, a second secret).
   - **(c)** Pasting and the parent's only, as today.
2. **The configuration file.**
   - **(a)** Drawn from the site's settings by one template; a hand-edited file kept and said, not merged. Recommended.
   - **(b)** Edited in place as today, with a test and a way back added to each writer.
3. **The TLS key in the site backups.**
   - **(a)** A backup that holds the key only for the roles that manage sites; for the operator, backups without `ssl/`.
     Recommended.
   - **(b)** As today (the operator downloads the key with the files).
4. **HSTS by default.**
   - **(a)** One year, without `includeSubDomains`; subdomains and `preload` turned on per site, said what they mean.
   - **(b)** As today (`includeSubDomains` on every site).
   - **Taken**: the owner's rule, «everything must always and only be https, always». So `includeSubDomains` on every site
     (its only risk, a subdomain still on HTTP, is what the rule forbids), two years (`max-age=63072000`, the length the
     browsers' preload list asks for); `preload` per site, since leaving that list takes months.

The site folders stay where they are (`/home/panel/<site>`): moving every production site's files buys nothing since the
jails (a site's PHP sees only its own folder) and would be the riskiest step of the server's migration.

Created by Pietro Giuseppe D'Amico.
