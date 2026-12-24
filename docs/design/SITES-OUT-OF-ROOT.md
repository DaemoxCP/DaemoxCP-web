# DaemoxCP Web: the sites out of root (plan)

5 December 2026. **Status: stages 6a, 6b, 6c and 6d done (section 6).** It is stage 6 of `VHOST-OVERHAUL.md` and
stage 6 of `ROOT-REDUCTION.md`, the one left for the sites (decision 4 (a) of 29/11: "stage 6 (the sites) together with
the vhost overhaul"). It needs no new decision of the owner's: the shape (the work part, decision 1 A), the key only to
who manages sites (choice 3 of `VHOST-OVERHAUL.md`) and the confirmation of the dangerous actions (its section 3.6) were
decided already. Section 8 says what is left for later, and why.

Read from the code of 05/12/2026 (stage 5, branch `vhost-stage5`). Section 1 says the code as it was before stage 6a.

## 1. Today

The work part (`daemoxcp_work`) serves 20 routes and parts of 3: Cloudflare's page, the databases, the SQL import and
export, part of the Kafka and MySQL pages. **Every site route still runs in root**: 18 routes of the Sites pages, the
file manager and the site backups.

What runs in root today, for those routes:

- **The requests' parsing and answers**: JSON, the query, the multipart uploads of the file manager.
- **Cloudflare, over the Internet**: the A and AAAA records of a site made or deleted (`SubdomainDns`), the zone's
  look-up for the "New site" form, and the TXT records of every Let's Encrypt order and renewal (`AcmeDns`). It is the
  last place where root reads answers from the Internet for an administrator's action.
- **The writes**: the site's folders, its `ssl/` (the private key), its nginx file (drawn by `SiteConfig` since
  stage 2), its user (`pw`), the lists that follow a user (cron.allow, pf, rctl), its PHP pool on the server or in a
  jail (mounts, `/etc/jail.conf.d`), the logs' rotation, the archive of a deleted site.
- **The reads**: the sites' files, their certificates and keys, nginx's error log, the services' state.

Found while reading, besides:

- **The edit page carries the site's private key** in its HTML (`EditVhostPage`, `{key}`), to anyone with
  `sites.manage`, every time the page opens.
- **No audit line** for deleting a site, a certificate or key changed, the caching, HTTPS, PHP errors, a regeneration,
  the permissions fixed, the keys secured, the nginx repair, the backups (made, deleted, downloaded).
- **No confirmation of who you are** for deleting a site, changing its key, or downloading a backup that holds its key
  (`sites.manage` and `files.manage` are not among `Access.CONFIRMED`).
- **The nginx health check's repair** (`/api/nginx_health`, autofix) writes `nginx.conf` with a plain write: no copy of
  before, no test before it is in place, no way back.

## 2. The shape

```
browser ─> web part (daemoxcp_web) ─> root: sign-in, Access, RootGate, the request token
                                        │
                                        └─> work part (daemoxcp_work): the site routes' handlers, their jobs,
                                              │                          Cloudflare
                                              └─> root: the site operations (a closed list), with the token
root's own: the renewals, the start-up repairs ─> work part: the TXT records at Cloudflare (acme_dns)
```

1. **The work part serves the site routes** (section 4): it reads the request, answers it, runs its jobs, and speaks to
   Cloudflare. A defect in that code gives `daemoxcp_work`, not root.
2. **Root keeps a closed list of site operations** (section 3), asked with the request's token as the other root
   operations are (`WorkOps`): only during a real request of a signed-in administrator, only those of that request's
   route, and a change only with a token that may change (Access.changes: `sites.manage`, the confirmation where asked).
3. **Each operation is a whole action, never a file or a command.** `site.make` makes a site from its name, aliases,
   PHP and certificate; it never takes "write this text there" or "run this". Root checks every value with the shapes
   it uses already (`SafeNames`, `VirtualHost.aliases`, `PemTls`, `SitePhp.validChoice`, `SiteConfig`'s reader), draws
   the nginx file itself from the settings (stage 2's `SiteConfig`), and undoes its own failures. So whoever takes the
   work part can do what an administrator with `sites.manage` does on the pages, while one is doing it, and nothing
   else: no file of their choice, no command, no nginx text of their own.
4. **The locks stay inside root.** `SiteConfig.write`, the certificate's install, the PHP move, the isolation, the
   orders' turn (`SiteAcme.TURN`) and the names in use (`VirtualHost.busy`) are taken inside the operations, because
   root's own renewals and start-up repairs take them too.
5. **The audit line is root's**, written inside each changing operation with the request's administrator and address
   (`WorkOps.Context`): the work part can neither skip it nor write it in someone else's name. Never a key, never a
   certificate's text: its source, names and fingerprint.
6. **Cloudflare only from the work part.** The records of a site made or deleted are the work part's job. The TXT
   records of an order are written by the work part too: when root runs an order (a renewal, or the order of a new
   site inside `acme.obtain`), it asks the work part over the internal call that exists already (`WorkPart.call`,
   new name `acme_dns`: add or remove one TXT record in a zone of the panel's accounts; the zone, the name and the
   value checked by root before, the answer checked after). Root then speaks to Cloudflare no more.
7. **Long operations have their own bound**: a certificate order up to 15 minutes (acme.sh's own bounds), a PHP move
   5, a making 5, the others 2 (`WorkOps.call` with the operation's bound; today one bound of 120 seconds for all).
8. **The jobs stay in the work part** (the making, a PHP move, an order from the page), with the request's token as the
   databases' deletion does (`AFTER_REQUEST_MS`, 30 minutes after the request). The making becomes two operations,
   `acme.obtain` and then `site.make`, and `site.make` undoes itself when a step fails. If the token lapses between
   the two, nothing of the site is made, and the order's key is removed by root at its next start (keys of an order
   older than a day with no site being made: a clean-up root does not have today).

## 3. The operations

Every value is checked in root before anything is done. "Audit" is the line root writes when the operation changes
something (`action detail`).

| Operation | Changes | Routes | What root does | Audit |
|---|---|---|---|---|
| `sites.list` | no | /get_vhosts | the sites, their aliases, PHP, certificate (source, names, expiry), HTTPS, isolation, Cloudflare sync | |
| `site.read` | no | /mod_vhost | one site: settings, certificate and chain (public), never the key | |
| `site.key` | no | /api/vhost_key (new) | the site's key, to a request with `sites.manage` and a confirmation of who you are | `SITE_KEY_SHOWN site=` |
| `site.parent` | no | /vhost_parent_certs | the parent's certificate: names, expiry; never its key | |
| `site.state` | no | /api/vhost_users, /api/vhost_https, /api/vhost_caching, /vhost_php_api, /api/vhost_certificate (GET) | the site's state as each page reads it today | |
| `php.offered` | no | /insert_vhost (form) | the PHP the form offers (`SitePhp.options`) | |
| `sites.check` | no | /api/vhost_checker (GET), /api/ssl_diagnostics, /api/nginx_health (GET) | nginx -t, the services' state, the ports, the last lines of nginx's error log, each site's files checked (a key matching its certificate said as yes or no, never the key) | |
| `acme.obtain` | yes, after request | /insert_vhost | `SiteAcme.obtainForNew` for a site not made yet (its TXT records through the work part) | |
| `site.make` | yes, after request | /insert_vhost | today's making from the folders on (certificate files, nginx file drawn and tested, pages, user, PHP, logs), undone on failure | `SITE_CREATED` (as today) |
| `site.update` | yes | /modify_virtualhost | aliases and certificate as `UpdateVhost` checks them; an empty key keeps the site's | `SITE_UPDATED site= aliases=before>after certificate=fingerprint before>after` |
| `site.setting` | yes | /api/vhost_caching, /api/vhost_https, /vhost_php_api, /api/vhost_regenerate | one setting of the site changed (the reader's shapes), its file drawn again | `SITE_SETTING site= name= before>after` |
| `site.delete` | yes | /delete_vhost | today's deletion but Cloudflare (the work part removes the records once root says it is deleted) | `SITE_DELETED site= user= folder kept` |
| `site.isolate` | yes | /api/vhost_users | `SiteUser.isolate` | `SITE_ISOLATED` (as today) |
| `site.php` | yes, after request | /api/vhost_users (php_version) | `SitePhp.place` | `SITE_PHP_VERSION` (as today) |
| `site.permissions` | yes | /api/fix_permissions | the site's files given back to its user (SafeTree) | `SITE_PERMISSIONS site=` |
| `sites.keys` | yes | /api/fix_all_ssl_permissions, /api/vhost_checker (POST) | `SiteKeys.secure`, the checker's fixes | `SITES_KEYS_SECURED` / `SITES_CHECKER_FIX` |
| `nginx.repair` | yes | /api/nginx_health (autofix) | nginx's main file from the panel's own, written atomically with a copy of before, tested, put back if refused; the service started | `NGINX_REPAIRED` |
| `acme.issue`, `acme.stop` | yes, issue after request | /api/vhost_certificate | an order for a site (its turn, its install), or the renewals stopped | `ACME_ISSUED` / `ACME_STOPPED` (as today) |
| `acme.install` | yes, after request | /api/vhost_certificate (install_acme) | acme.sh installed from packages (PackageQueue), `system.manage` as today | `ACME_INSTALLED` (as today) |
| `audit` | yes | the routes above | as today, for what the work part does alone (a Cloudflare sync flag) | |

The rows of root's database these touch (`site_config_`, `site_php_`, `site_acme_`, `acme_txt_pending`,
`vhost.cf_sync.`) stay root's and are written inside the operations.

## 4. The routes

| Route | After | Note |
|---|---|---|
| /virtualhosts, /add_vhost, /mod_vhost (pages) | root, as the other pages | the edit page no longer carries the key (section 5) |
| /get_vhosts, /vhost_parent_certs, /insert_vhost, /modify_virtualhost, /delete_vhost, /vhost_cf_sync | work part | |
| /api/vhost_users, /vhost_php_api, /api/fix_permissions, /api/vhost_caching, /api/vhost_https, /api/vhost_regenerate | work part | |
| /api/vhost_certificate, /api/vhost_checker, /api/ssl_diagnostics, /api/fix_all_ssl_permissions, /api/nginx_health | work part | |
| /api/vhost_key (new) | work part | the key, section 5 |
| /files_api | work part, stage 6d | the file manager already runs each action as the site's user |
| /api/website_backups/* | root | section 8; their audit and confirmation in 6a |

## 5. The key, the confirmation, the audit

- **The edit page no longer carries the key.** It shows the certificate and the chain; the key's field is empty and
  says "the site's key is kept as it is; paste a new one to change it". `site.update` with an empty key keeps the
  site's own, checked against the new certificate in root.
- **The key on request**: a "Show the key" button on the edit page, `/api/vhost_key`, `sites.manage`, a confirmation of
  who you are every time (the passkey, as the deletion of a database), an audit line. The page shows it in a field
  that is never kept by the browser.
- **A confirmation of who you are** (the recent confirmation, the passkey where the administrator has one): deleting a
  site, changing its certificate or key, showing the key, downloading a backup (it holds the site's `ssl/`). Decided
  by root, with the request's session, never by the work part (the `passkey_*` operations of the databases' deletion,
  opened to these routes).
- **Every site action in the audit log** (section 3): who, what, the value of before. The checker and the diagnostics
  only read and write none.

## 6. Stages

Each with its start-time migration where one is needed (silent the second time), its tests, its faults planted, the
whole suite, the VM, the browser flows, as the stages before.

- **6a. The key, the confirmations, the audit** (in root, before anything moves: what protects most for the least
  change). The key off the edit page, `/api/vhost_key` with its confirmation; the confirmation of section 5 on the
  deletion, the certificate's change and a backup's download; every audit line of section 3, written where the action
  is today; the nginx repair written atomically and tested.
- **6b. Cloudflare out of root.** `acme_dns` (root asks the work part for the TXT records; root's `AcmeDns` keeps the
  order's logic and checks every answer, and no longer holds an account's token); the zone's look-up of the "New site"
  form and the site records of a making or a deletion asked to the work part the same way. Measured on the VM with the
  e2e bench and pf's counters: no connection from root to Cloudflare's addresses.
- **6c. The routes to the work part.** The operations of section 3 with their own bounds, the locks inside them; every
  route of section 4 but the files and the backups served by the work part; the stale order keys cleaned at start.
- **6d. Files and backups.** The file manager's requests read by the work part and handed to root's operation that
  runs them as the site's user (as today, the same worker); the backups stay root's routes (section 8).

### Stage 6a, done (05/12/2026)

Still in root, as planned: what protects most for the least change. Every site route of section 4 now answers in one
way, refuses what is not right (rule r4) and writes its line in the audit log.

- **One shape for the sites' APIs** (`SiteApi`): JSON with its charset, never cached; a refusal is
  `{"success": false, "error": text}` in the panel's language; a session moved on by each request (401 without one); a
  method not allowed answered 405 with `Allow`; the CSRF token from the `X-CSRF-Token` header, compared in constant
  time; a body read up to 64 KB (413 beyond, never read whole), one that should be empty refused (400); the site's name
  taken as it came (never trimmed, never decoded twice) and refused when the panel has no such site (404). Until then
  each API had its own copy of these, and they differed: a token compared with `equals`, a body read whole, answers
  without charset, other methods left without an answer.
- **The key off the edit page.** The page shows the certificate and the chain; the key's field is empty and says that
  the site's own key is kept. `site.update` with an empty key reads the site's own (never through a link, never a
  FIFO, at most a key's size) and checks it against the certificate as a pasted one. The key itself: the "Show the key"
  button, `GET /api/vhost_key`, `sites.manage`, a recent confirmation of who you are every time
  (`Access.confirmingEvery`: a GET too, a sign-in alone not counting), a line `SITE_KEY_SHOWN`, an answer never kept.
- **Confirmations** (`Access.confirmedChanges`, a sign-in alone not counting): deleting a site, changing its
  certificate or key (`/modify_virtualhost`, `/delete_vhost`), deleting a backup. Downloading a backup asks one every
  time (`confirmingEvery`): it holds the site's `ssl/`.
- **The audit lines** (`SiteAudit`: who, what, the value of before and after, `success=true|false`, the address;
  never a key nor a certificate's text, only its source, names or fingerprint): `SITE_UPDATED` (aliases and certificate
  before and after, the key kept or new), `SITE_DELETED` (the user removed, how many records Cloudflare removed, the
  folder kept), `SITE_SETTING` (caching, HTTPS's switches, PHP's errors, Cloudflare's sync, a regeneration, each with
  its value of before), `SITE_PERMISSIONS` (fixed, isolated or not), `SITES_KEYS_SECURED`, `SITES_CHECKER_FIX`,
  `NGINX_REPAIRED`, `BACKUP_CREATED`, `BACKUP_DELETED`, `BACKUP_DOWNLOADED`, `SITE_KEY_SHOWN`. A failure has its line
  too (`success=false`), and an action that never started (a site the panel does not have, a refused value) none.
- **The nginx repair** (`NginxRepair`, the health page's autofix): the text made in memory, written in one step with
  the file of before kept beside it, tested with `nginx -t`, put back when nginx refuses it; one repair at a time and
  none while a site's file is written (SiteConfig's lock). Until then it wrote nginx.conf in place up to three times,
  left a refused file there, never made a missing one, and took an include of the sites outside the http block for one
  inside, then removed it: nginx was left with no site at all.
- **The backups**: named only as the panel names them (`<site>_<date>_<time>.zip`), read as regular files, never
  through a link; a site the panel does not have refused; the host checked; a backup root's 0600.
- **Faults found and fixed on the way**: the SSL diagnostics read nginx "not running" as running, and an EC key (the
  kind acme.sh makes) was never its certificate's (the moduli of `openssl x509` and `openssl rsa` compared): the
  certificates are now read in Java, the commands bounded in time. The diagnostics, the checker and the health page
  listed the sites from one folder and read them from the fixed one: all now read `VirtualHost.vhostsFolder()`. The
  checker's audit said success with issues left; the Stats page counted every `.conf` (a link, a name of no site's),
  answered 405 in English without `Allow`, and waited for `service status` with no bound and its output never read.
  The edit page showed only the first alias. Commands found through `PATH` (`pgrep`) now named by their full path.
  An exception's text no longer reaches a page (rule r19): the kind of error on the page, the text in the log.

Tests: **SiteApisTest** (new; the real handlers, a temporary SQLite database, a real session, the sites, the backups
and nginx.conf in a folder of the test's, nginx a fake: nothing of the server's touched), **NginxRepairTest** (new),
**RolesTest** (the confirmations), **VhostRoutesTest** and **SiteHttpsTest** (the shapes above). As root on the VM: all
green. 146 faults planted on the VM, all caught (four after a stronger test: nginx refusing the caching and the save, the key given on a save, the making's files refused).
In the browser, on the VM's panel with Let's Encrypt and Cloudflare stood in by the bench of VHOST-OVERHAUL.md stage 4
(06/12/2026, the jar of this stage): the flows of stage 5 again (57 checks, all OK in 550 s), then a site with a pasted
certificate and key: the edit page carries the certificate and not the key, its field says the site's own is kept;
"Show the key" right after signing in asks who you are first (a sign-in alone not counting) and puts the site's own
key in its field, with a `SITE_KEY_SHOWN` line; shown again within the confirmation's minutes, no new question and a
new line; saved with the field empty, the key file and the certificate unchanged and a `SITE_UPDATED` line ending
`key=kept`; a backup made (root's 0600), downloaded byte for byte, deleted after the panel's question, each with its
line; the site deleted with its user removed; no line of the flow with a key or a certificate's text; one confirmation
in all; no page errors (23 checks, all OK in 106 s).

### Stage 6b, done (05/12/2026)

Root holds no Cloudflare token and reads no answer of Cloudflare's or of a name server's: the work part does every
request and every DNS question, and root checks every value it is given back.

- **One internal call, `cloudflare_dns`** (`CloudflareDns.serve`, registered in `WorkPartMain`): an order's zones,
  its TXT records written, the zone's name servers asked until each answers with the value, the records removed; the
  "New site" form's look-up (`parent`); a new subdomain's A and AAAA records (`subdomain`); a site's records at its
  deletion (`site_plan`, then `site_remove` for each). An operation it does not know, or a value not of its shape (a
  name that is not a host name, an identifier that is not Cloudflare's, more than 200 items, a wait over 900 seconds),
  is refused before Cloudflare is asked.
- **The name servers asked in Java**, from the work part: JNDI's DNS client, nothing cached, each address of a name
  server's name tried until one answers, a server that does not answer given up after JNDI's own tries (about 6
  seconds). Until then root ran `drill` against them.
- **What root is told is checked.** A thing to say is a language key and its values: root translates only the keys it
  expects for that step, each value made printable ASCII and 200 characters at most (an account's label, Cloudflare's
  words).
- **Cloudflare's reasons travel as their key too.** When a reason is the panel's own words (`CloudflareManager.Reason`:
  "Cloudflare could not be reached ...", "A record already exists ...", "the account is no longer the panel's"), the
  work part sends its key and values, never text: root translates it in the language of whoever reads it, accents
  included (`CloudflareDns.reason`, only the keys of `CloudflareDns.REASON_KEYS`); Cloudflare's own words come as text,
  made printable. The work part's answer is the same whatever its own language. Measured in the browser before: an
  English page read "Errore: ..." (the work part's language), and an Italian one would have read "gi?" for "già".
- **A call that never got Cloudflare's answer is said by its kind** (`CloudflareManager.failure`: a timeout, a TLS
  handshake refused), the exception's text in the work part's log with what was asked (rule r19). Until then the page
  showed the exception's own text ("(unrecognized_name) Received fatal alert").
- **Every answer's shape is checked.** An identifier must have Cloudflare's shape, a zone must hold the name asked, a
  record's content must be an address of its type or a host name, a record that stays must say why and one that goes
  must not, a removal must answer for the one record asked. Anything else is "the work part's answer is not one",
  logged, and nothing of it is shown; no answer is said as such. An internal call's answer is read up to its bound
  (`RootChannel.answer`, the work part's channel too), never whole.
- **A removal never trusts an identifier alone.** The work part removes a record only when Cloudflare still shows,
  under that id, the very record root asked about (its type, its name, its content; for an order's TXT record its
  name and its value). An order's record whose id never came back (the work part did not answer, Cloudflare made it
  and timed out) is remembered before it is asked for, and removed at the next start by its name and its value, the
  order's own random one.
- **A zone found in one account is used even when another account fails** (a token revoked, Cloudflare down): a
  renewal does not wait for an account it does not need, as in stage 4. When no account holds the name and one
  failed, that failure is said with the account's label and Cloudflare's reason, not "no zone".
- **The accounts stay the work part's.** At start, root's table gone means the move is done
  (`WorkPart.useWorkPartTables`): root then reads and writes no account, even if a table of them appears again (an
  older jar, written by hand). Root no longer asks the work part for the accounts (`WorkCloudflare.fromWorkPart` is
  gone).
- **Root without Cloudflare, measured** (06/12/2026, on the VM): pf counted, by user, every packet towards the bench's
  Cloudflare, its Let's Encrypt and its name server (rules with a label each, in an anchor of their own, on the bench's
  own loopback), each counter first proved with a connection of root's and of the work part's, then reloaded at zero.
  During the browser's flows of stages 4, 5 and 6a (an order through Cloudflare's DNS, a renewal, Cloudflare
  unreachable, sites made with their records and deleted with them; 117 checks, all green): root 0 packets to
  Cloudflare, 0 to Let's Encrypt, 0 to the name server; the work part 332 to Cloudflare and 18 to the name server;
  acme.sh, as its own user, 1534 to Let's Encrypt.
- **Found on the way, by the browser's flows**: a move of a site's PHP (every new site makes one) waited for every
  "nginx: worker process" of the machine to end after the panel's reload, another nginx's too (the e2e bench's, one in
  a jail), which never ends at it: each new site took the whole 90 seconds of the wait. Only the children of the
  panel's nginx master (its pid file) are waited for now (`SitePhp.nginxWorkers`).
- **Found on the way, by the browser's flows**: one new site in many was refused with "I could not tell whether a
  server restart is scheduled", and no log said why. The panel reads it with pgrep; an answer it cannot read (an exit
  code other than 0 or 1, a line next to "none", words next to the numbers, a timeout) is now asked again after 300 ms,
  and each one is said in the log with its exit code and its first line, made printable and bounded. Two in a row
  still refuse every change, as before: "I don't know" never counts as "no restart" (`RestartLock.read`).

Tests: **CloudflareDnsTest** (new: the work part's side with a Cloudflare of the test's own, every lie of the work
part as root sees it, the "New site" form and a new subdomain through the real handlers, the TXT questions against a
DNS server of the test's own, the sources, the bounded answers), **VhostDeletionTest** (the work part's lies about a
deletion's plan and its removals), **WorkPartTest** (root reads no account once moved, and the start's switch),
**VhostRoutesTest**, **SiteApisTest**, **Ipv6WebTest**, **VhostStage1Test** (the deletion and the making asked of the
work part), **SiteAcmeTest** (a call that never got Cloudflare's answer said by its kind, its text in the work part's
log), **SitePhpTest** (the panel's nginx workers only), **RestartLockTest** (pgrep's answers, asked again, in the log),
**TranslatedTest**. As root on the VM: all green. 94 faults planted on the VM, all caught: 19 after a stronger test (a zone's
or a written record's id not of Cloudflare's shape, a remembered record's id, a challenge's name that only starts like
one, an account with a blank token, a wait without end, a subdomain's zone id, an account's failure in a deletion's
preview, another record of the name taken for the plan's, text from the work part not bounded, a host name over 253
characters or as it came, a refusal the order expects, a record already there or a failure of a type not expected, a
failure's words, more records than asked, an internal answer without end read by root or by the work channel), three
for what was fixed on the way (the internal call "rows" answered root with the accounts' rows; a record made without an
id said with Cloudflare's "created"; a host name with a space at its edge cleaned instead of refused), and one that
escaped because its line was redundant (an empty answer taken for none, which the internal call never gives): the line
went. Two that ended a test with an exception after its failed checks now fail only checks. Then 28 more for what the
browser's flows found (the reasons said by their key, the exceptions said by their kind, nginx's workers), with 7 of
the first ones again on the code they changed: all caught, two after a stronger test (a deletion's reason sent as the
work part's own sentence, in its language: the test's Cloudflare refused a deletion only with its own words, the same
either way; it now refuses one with a reason of the panel's, the work part speaking Italian and root reading English).
Then 15 for the restart's state (pgrep asked again after its pause, each answer it cannot read in the log, the
interrupt kept, the log's line printable and bounded): all caught, one after a stronger test (every line of pgrep's
answer in the log: the test's only answer of several lines had a first line long enough to hide the second).

### Stage 6c, done (05/12/2026)

Every site route of section 4 but the files and the backups is served by the work part (`WorkPart.ROUTES`): the pages'
code (JSON, the forms, the uploads of a certificate) runs as `daemoxcp_work`; what reads or changes a site runs in
root, as an operation of `SiteOps` asked with the request's token. Root checks every value it is given; the work part
holds no site file and writes no audit line.

- **Root's operations** (`SiteOps`, called with `WorkOps.call`): a site's settings (`site_state`, `site_setting`, the
  preload's list); the Sites list, the parent's certificate, the Cloudflare switch, the key, the permissions
  (`sites_list`, `site_parent`, `sites_sync`, `site_sync`, `site_key`, `site_permissions`); nginx's health and repair,
  every site's keys, the checker and its fix, the SSL diagnosis (`nginx_state`, `nginx_repair`, `sites_keys`,
  `sites_check`, `sites_fix`, `ssl_diagnostics`); the sites' users and PHP (`sites_users`, `site_php_state`,
  `site_isolate`, `sites_isolate`, `site_php`, `site_php_status`); a site's certificate card (`site_cert_state`,
  `sites_certs`, `site_cert_job`, `site_cert_issue`, `site_cert_stop`, `acme_install`); a site made, changed, deleted
  (`site_form`, `site_make`, `site_make_job`, `site_update`, `site_delete_preview`, `site_delete`). Each is bound to the
  routes that use it; one that changes something is refused to a request that may only read.
- **A name the panel does not have is no site** (`{"exists": false}`, the page's 404): nothing is read or written for
  it and no line is written. The parent's certificate of the "New site" form comes only from a site the panel has, never
  from the files a deleted site left, and never with its key.
- **The lines are root's**, with the administrator who signed in and the request's address (never the Host, never the
  session's token): `SITE_SETTING`, `SITE_KEY_SHOWN`, `SITE_PERMISSIONS`, `NGINX_REPAIRED`, `SITES_KEYS_SECURED`,
  `SITES_CHECKER_FIX`, `SITE_ISOLATED`, `SITE_PHP_VERSION`, `ACME_ISSUED`, `ACME_STOPPED`, `ACME_INSTALLED`,
  `SITE_CREATED`, `SITE_UPDATED`, `SITE_DELETED`.
- **The request's token** (`SSLWebServer.workToken`, made in one place): the route, whether the request may change
  something (the restart lock's rule, `Access.changes`), the action root read and checked the permission of, the
  administrator, the address. An operation bound to actions runs only for its own: an order only for an order's request,
  a stop only for a stop's, acme.sh's package only for its own request (`system.manage` and a recent confirmation, more
  than an order). A work part taken over cannot turn a stop into an order nor install a package.
- **Once per request**: every operation of the sites that changes something gives its own name to `Context.once` first
  thing, and a second call within the same request is refused. A work part taken over, with one request in flight,
  changes the one thing that request asked, never every site. A test reads `SiteOps` and checks all fifteen.
- **Root runs the jobs** (a making, an order, a PHP moved to another version); the pages follow them with operations
  that only read. A making or a deletion of a name holds it (`VirtualHost.busy`, by its name in lower case) until it
  ends: a second one of the same name is 409.
- **Root's answers in the request's language**: an operation runs with the language of the request that asked it.
- **The order keys no site needs**, removed at every start before the renewals are scheduled (`SiteAcme.cleanStale`):
  a key or a request of a name that is not a site (a making stopped by a restart, a site deleted by hand), or that is
  not an order's file (a folder, a link: removed, never followed). The key of a site kept for its next try stays.
- **No path and no exception's text on a page** (rule r19): what failed is said with the kind of error, its text and
  its paths in the log; the reasons root passes on are made without paths (`SSLWebServer.withoutPaths`). A test reads
  the sources of the sites' code and refuses an exception's text in an answer.
- **Faults found and fixed on the way**: the parent's certificate was read from a deleted site's leftover files, and
  through a link; the keys' page said "done" with no sites folder; nginx's repair line carried the Host instead of the
  request's address; the key's page said "no key" for a name that is no site's; the Cloudflare switch said saved when
  the table refused it; the token root opens for a forwarded request had no test of its own (the pages' tests open
  theirs in `FakeExchange`).

Tests: **SiteApisTest** (root's operations and the pages in the work part, the token of a forwarded request, the
sources), **WorkOpsTest** (each operation's routes, change and actions; once per request), **VhostRoutesTest** (the
making, the change and the deletion through root, once per request, a busy name), **VhostStage1Test** (the stale order
keys), **SiteUserTest**, **WorkPartTest** (the routes of the work part), **CloudflareDnsTest**, **SiteCertificateTest**.
As root on the VM: all green. 112 faults planted on the VM, all caught: 17 after a stronger test (the forwarded
request's token made elsewhere; an order, a PHP move and acme.sh's package asked in the session's name; a making's field
not copied; the deletion's lines missing, for a name not there, from the panel's address or in the session's name; a
failed deletion forgetting the Cloudflare switch; the making page without its token; the isolated sites isolated again;
the making, update and users pages reading a body without a bound; the certificate page comparing its token as text; a
deleted site's logs still rotated), and six that stopped a test with an exception now fail its check instead.

### Stage 6d, done (06/12/2026)

The file manager (`/files_api`) is served by the work part, in the shape of the sites' pages (`SiteApi`). Root runs the
worker as the site's user, as before (`SiteFiles`, `SiteFilesWorker`), and writes the lines. The backups stay root's
routes (section 8).

- **Root's operations**: `site_files_read` (a folder listed, a text file read, for any request of the page) and
  `site_files_change` (a file saved, a folder or a file made, an item renamed or deleted). A change runs only for the
  action root read in the request (`Access.apiByAction`), once: a work part taken over cannot turn a listing into a
  deletion, nor delete twice with one request. With it the changing operations of the sites are sixteen, each once per
  request (the test reads `SiteOps`).
- **The lines are root's**: `SITE_FILE_READ` (a file's content shown: it may hold a site's database password) and
  `SITE_FILES` (the action, the path and the name as the page sent them, printable, at most 120 characters each; the
  bytes of a save; the worker's code when it refused). Never a file's content.
- **The bounds**: a body over 8 MiB is 413, never read further (the page in root read it whole and only then measured
  it); a file over 8,000,000 bytes is refused by root before the worker starts.
- **The page as it was in root, fixed**: the CSRF token taken from the body (now the `X-CSRF-Token` header, compared in
  constant time, rule r14); an unknown action answered 200 with another page's text; the worker's own words or an
  exception's text on the page (rule r19: the sentence for the worker's code, the rest in the log); the query decoded
  twice (`%2541` became `A`); answers without their charset and kept by the browser (rule r15); another method refused
  in English without the methods allowed; no line for any change.

Tests: **SiteApisTest** (the page and root's two operations: each action, the token in the header only, the bounds, a
refusal said by its code, the action taken from the token and never from the arguments, the lines), **WorkOpsTest**
(the two operations' routes, change and actions), **SiteFilesTest** (the page asks root; root's every action goes to
`SiteFiles`), **WorkPartTest**, **RootGateTest**, **SeparationTest**. As root on the VM: all green. 42 faults planted
on the VM, all caught, eight after a stronger test: a request with another Host answered, a POST's site not checked, the
worker's own words on the page, a path trimmed before it is handed on, a site the worker refuses said as another error,
a reading that names another operation run as that operation, a reading's line saying success always, the page's
script sending the token in the body. In Chrome on the VM's panel, with this jar, the file manager driven by its own
page: a folder and a file made from the tree's menu, the file written and saved in the editor, renamed, deleted with
the panel's question, each change the site's user's and each with its line, never a file's content; the token in the
body, a path with a space at its edge and a path out of the site refused (19 checks); with the flows of stages 4, 5 and
6a (117 checks), all passed, root still at 0 packets to Cloudflare, to Let's Encrypt and to the name server.

## 7. What someone who takes a part gets, after

| Part taken | Today | After |
|---|---|---|
| web part | what a signed-in administrator does, while signed in | the same |
| the site routes' code (JSON, Cloudflare's answers, the uploads) | **root** | `daemoxcp_work`: the Cloudflare tokens and the databases, as today; of the sites only the operations of section 3, during a real request of an administrator with `sites.manage`, with a confirmation where section 5 asks one |
| root | root | root, with less code that reads from the network |

## 8. Not in this stage

- **The backups stay root's routes** (6a gives them the audit line and the confirmation). A backup reads every
  file of the site and its key, and is downloaded whole: moving it would only make the work part hand root's bytes
  along, the same power under another name (as section 3.2 of `ROOT-REDUCTION.md` says of the root routes).
- **acme.sh keeps its user** (`acme`, stage 4); certbot is the mail panel's, not this panel's.
- **The mail panel**: what stage 4 made safer here (acme.sh never as root, links never followed in its deploy) is
  brought to DaemoxCP Mail after this plan, and tested there (owner, 05/12/2026).

## 9. Tests

- **WorkOps**: every new operation refused without a token, with a token of another route, a changing one with a token
  that only reads, after the request (but those marked so); each value refused with its shape (a site's name with a
  path, an alias with a letter outside ASCII, a PEM that is not one, a setting's name the reader does not know).
- **The audit**: each changing operation writes its line, with the request's administrator and address, never a key.
- **The routes**: each served by the work part (root forwards it, the work part answers), and refused by root's gate
  as before; the pages unchanged for the user (the browser flows of stage 5 run again, plus the key's button).
- **Root without Cloudflare**: no `CloudflareManager` call left in root's code paths of the sites (checked in the
  sources, and on the VM with pf counting root's connections to Cloudflare's addresses during a renewal: none).
- **The work part taken**: a test that, as `daemoxcp_work`, asks every site operation without a token, with a closed
  one, with another route's: all refused, nothing written.
