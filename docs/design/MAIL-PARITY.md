# DaemoxCP Web: level with DaemoxCP Mail 1.0.3, then 1.0.0 (plan)

The owner's words of 17/12/2026 (translated): «we obviously have to bring the web panel level». Between 12/12 and 17/12 the
mail panel took about forty fixes that are not about mail but about the panel itself (pages, sessions, commands,
logs, files written by root), and its 1.0.3 updates itself with one click from a signed release. The web panel
stopped on 14/12 at 0.9.0 (build 698). This plan brings it level, then makes it 1.0.0.

Nothing is released, tagged or pushed to DaemoxCP/DaemoxCP-web before the whole of it is done and the final round is
green (the owner's rule of 24/11/2026).

## 1. In short

- **Two real defects first.** The Updates page's `pkg update` is killed half way with pkg 2.9 (the mail defect of
  #376, here worse: pkg is left running alone with its lock, and the jails' jobs may say "nothing to do"); a stop of
  the service while it starts leaves the web part or the work part running alone (#366).
- **Security.** Every route answers only at its own path (#301); pf.conf written by one writer, checked before and put
  back if pf refuses it (#320); root never copies a folder of mysql's as root (#283); the MySQL CA key private from
  its first byte (#317); state files written whole, an unreadable one put aside (#336); the boot environment found
  by its exact name (#363).
- **Commands.** Every command has a time limit that really fires, and the output is read while it runs (#314, #316,
  #317, #375); values travel as arguments, never inside the shell's text (SHELL-VALUES, #358-#364).
- **Pages.** The session ends after 30 idle minutes with a warning first, and the pages' own refreshes are not activity
  (#289, #378); one HTML escaper (#285); a refused answer is said, never drawn as "none" (#338); an unknown count is
  "-", never 0 (#354); notices inside the open dialog (#334); headings, tables, labels, touch targets and motion
  (#286, #287, #288).
- **Code.** Logger instead of prints, English only, doc comments attached, no unused imports, each guarded by a test
  (#279, #302, #312, #321, #326, #332, #345); periodic tasks survive an Error (#313); logs set aside while the panel
  runs (#319); temporary copies of interrupted writes cleaned (#368).
- **One-click update** from a signed release, as in mail 1.0.3 (#367-#371), with what is the web's own: the sites stay
  up, three processes instead of two, the PHP jails and MySQL outside the boot environment.
- **Footer links, logo, icons** (#369, #370), then **1.0.0**: README EN/IT, the final round from a clean install.

## 2. What there is today

Read in the code on 17/12/2026 (main f94f4b0b) by four surveys, one per family of mail fixes, each mail PR checked
against the web code (file:line in the surveys, kept with the work notes). Measured on a fresh install from the
README the same evening (FreeBSD 15.1-p8, pkg 2.9.2): the install works end to end.

| Mail fix | Web | Note |
|---|---|---|
| #376 pkg update and pkg 2.9 | **defect** | `PackageUpdates.java:123`, `PackageMaintenance.java:84`: `pkg update -q` through `sh -c`, 300 s (no limit outside the slow reads); the limit kills `sh`, pkg stays with its lock; no package turn; `pkg upgrade -n` without `-U`. Jails: 120/300 s (`JailUpdates.java:151,188,363`) |
| #366 stop during start | **defect** | `PanelSeparation.java:351` and `WorkPart.java:273` register the shutdown hook after the part answers |
| #313 periodic tasks and Error | applies | `SiteAcme` renewals, `CloudflareRanges`, `ReleaseCheck` catch less than Throwable; `PeriodicReport` is right |
| #319 logs while running | applies | `panel.log` and `panel-web.log` are set aside only at start |
| #301 exact paths | applies | the JDK matches by prefix: `/homeX` is Home, `/` catches everything; root part `routeFor` takes the longest prefix |
| #320 pf.conf | partly | `PfPolicy.apply` is right, its rollback writes in place; `Fail2ban` writes pf.conf in place and leaves a file pf refused |
| #283 links planted by a service | one gap | `Mysql84Upgrade.java:217` `cp -Rp` of mysql's data folder as root, given back to mysql on a rollback |
| #317 key 600 from the start | one gap | the installer's MySQL CA key is 644 in a `root:mysql 750` folder until its chmod |
| #336 state whole or nothing | applies | `version-jump.json` written in place, an unreadable one read as "nothing in progress"; `mysql-clients.json` not put aside; `RcService`, `HttpRedirect`, `Fail2ban`, `KafkaAuth` write in place |
| #368 leftover copies | applies (low) | `AtomicReplace` copies left by a kill are never removed |
| #363 boot environment name | applies | `FreebsdPreparation.java:130`, `FreebsdPatches.java:127` match by prefix; `BootEnvironments.java:136` greps with the name as a pattern |
| #314 #316 #317 #375 time limits | applies | 45 hand-built processes, several with no limit or a limit that never fires (output read to the end first) while holding the handlers' lock; no CommandTimeLimitTest |
| #358-#364 SHELL-VALUES | applies | about 165 `sh -c` texts with values pasted in; all traced values are whitelisted today: hardening, as in mail |
| #289 #378 idle sessions | applies | the cookie lives 1 hour from sign-in whatever one does, with no warning; every request is activity, Kafka refreshes forever |
| #285 one escaper | applies | nine local escapers, five of them do not escape quotes (two used in attributes); `escHtml(null)` writes "null" |
| #338 refused answers | applies | site backups, SQL export/import, databases draw a refusal as "none" or empty |
| #354 unknown counts | applies | MySQL counts are 0 when MySQL does not answer, and Home says "Total: 0" |
| #334 notices in dialogs | partly | the shared notice goes on top of the page, outside an open dialog |
| #286 #287 #288 accessibility | applies | no h1, three pages with no title, dialogs titled by h5; 62 `th` without scope, 41 unnamed tables, 14 labels not tied; no 44 px / 16 px rule for fingers, no reduced-motion rule |
| #302 #312 #345 logs | applies | about 87 prints in service classes (a DEBUG line per Cloudflare request, colour codes in a log) |
| #321 #326 #332 #279 code | applies | 22 detached doc comments, 27 log tags naming another class, 85 unused imports; no guard tests |
| #262 #280 #281 #282 #293 #297 #303 #341, colours | done or not applicable | the panel's data is SQLite, no Logs page, names already checked, one service state, TLS speaks through the log, both themes measured |
| #367-#371 one-click update | missing | the update round exists as `tools/upgrade/upgrade-panel.sh` and `rollback-panel.sh`, by hand (stage 9: ONE-CLICK-UPDATE.md) |
| #369 #370 links, logo | done (stage 10) | was: the footer the copyright only; `fa-server` as mark; no icons; `StaticFiles` without svg/png types |

## 3. Stages

Each stage is one or more PRs, in this order; each PR with the tests that fail without it (a planted fault each), run
on the VM: the full suite, the browser tests of what it touches, and the live check on the installed panel.

1. **The two defects.** `CatalogRefresh` as in mail: one refresh at a time, pkg as an argument list (the limit kills
   pkg itself), 1800 s, holding the package turn; the page waits 45 s and then says the refresh goes on; `-U` on
   every simulation after it. The jails the same, one refresh per jail. Then #366 for both parts.
2. **What keeps running.** #313 (Throwable, a test listing every periodic task), #319 (copy and truncate past 10 MB),
   #368.
3. **Security.** #301, #320 (one `PfConfFile` for both writers), #283, #317, #336, #363.
4. **Time limits.** Every process through `Shell` with a limit and a reason; CommandTimeLimitTest reads the sources.
5. **SHELL-VALUES.** The same groups as in mail, file by file; ShellValuesTest checks every file.
6. **Pages.** Sessions first (#289, #378: 30 idle minutes as in mail, the cookie follows the session, a warning two
   minutes before, the pages' own refreshes marked), then #285, #338, #354, #334.
7. **Accessibility.** #287, #286, #288, with the mail's page tests ported (headings, tables, labels, touch and motion).
8. **Code.** #302/#312/#345, #321, #326, #332, #279, #298: each with its guard test.
9. **One-click update.** `daemoxcp-web-update.sh` (check, upgrade, install, rollback, status), `tools/release-files.sh`,
   `PanelUpdate`, the Install button on *Updates*; the old scripts in `tools/upgrade/` become its wrappers.
   What differs from mail:
   - only the panel's data is copied, never the whole `/home/panel` (the customers' sites are there);
   - three processes: the stop and the leftovers cover the work part too;
   - before and after, every site's answer is compared (with retries: a slow site must not undo an update);
   - the PHP jails are not snapshotted (the update does not change them, and a snapshot of the update's would be
     destroyed by a jail's own way back): the full way back refuses when a jail changed since the update
     (ONE-CLICK-UPDATE.md, decision 7);
   - the first start may take long (StartWork): the page waits for "the work at start is over".
10. **Footer links, logo, icons.** The four links after sign-in only; the web mark (a browser window with `</>`),
    favicon and touch icon; svg/png served with their types.
11. **1.0.0.** Version, README EN/IT (install from the release with the update program, as in mail), then the final
    round: a clean install from the README on a reset VM, the full suite, every browser test, the live checks, the
    update from 0.9.0 and from the panel of before, the way back.

## 4. Choices taken by default (the owner can change them)

- **The signing key.** The same Ed25519 key as DaemoxCP Mail: the signed manifest names the product, so a mail
  release cannot pass for a web one; one key to guard instead of two.
- **Root does not go on the network.** As decided in ROOT-REDUCTION 7a, the download is done by the work part into a
  folder of its own; root checks the signature and the SHA-256 before using anything from it.
- **The PHP jails in the way back.** A ZFS snapshot of each jail's dataset before the update, kept with the boot
  environment; the full way back rolls them back (and says that PHP package updates made since are undone).
- **Idle sessions.** 30 minutes, as in mail. The absolute limit is twelve hours from the sign-in, as in mail too
  (before, every request renewed a one-hour cookie, so a session never ended while a page re-read itself). A page's
  own refreshes and job follow-ups are not activity, and the warning comes two minutes before.

## 5. Stages done

1. **The two defects** (17/12/2026): #207 (pkg update one at a time, pkg itself under a half-hour limit, the pages wait
   45 s), #208 (a stop during the start never leaves the work part or the web part running alone).
2. **What keeps running** (17/12/2026): #209 (every periodic task survives an Error), #212 (the three logs set aside
   past 10 MB while the panel runs), #211 (nothing left behind by a write or a job stopped halfway); with #210.
3. **Security** (18/12/2026): #217 (#301, every route only at its own path), #224 (#320, one writer of /etc/pf.conf),
   #222 (#283, MySQL's data copied and moved by mysql), #216 (#317, the MySQL CA's key 0600 from the start), #220
   (#336, state files whole or not at all), #219 (#363, a boot environment only by its whole name); with #223.
4. **Time limits** (18/12/2026): #225 (every command with a time limit that fires, or its reason; CommandTimeLimitTest).
5. **SHELL-VALUES** (18/12/2026): #226 (group A, MySQL 8.4's move, way back and copies), then #227 (group B, packages,
   rc.d, Kafka and the rest): every script of the panel fixed text, its values "$1", "$@"; ShellValuesTest checks every
   file. With #228 (a value that changes nothing leaves the secrets files as they are).
6. **Pages** (18/12/2026): #229 (a session ends after half an hour without the administrator, twelve hours
   at most, with a warning first; the pages' own requests marked), then #231 (one HTML escaper for every page, escHtml,
   OneHtmlEscaperTest; the Kafka page's connector deletion followed again, page-names-browser-test.js), #230 (the
   suite takes every test class), #232 (no private test machine names), #233 (a refused reading said on every page,
   never drawn as data, editors never read never saved; panelRefused, refused-answers-browser-test.js), #234 (every job
   a page follows: nothing answered asked again, a refusal said and the following stopped; panelNoAnswer,
   refused-jobs-browser-test.js), #235 (the counts not read shown as "-", never 0, first part: the home page, the sites,
   the administrators and the account, the packages, the PHP-FPM state; shownCount, tnShown, counts-browser-test.js),
   #236 (the notices inside the open window, from DaemoxCP Mail's pull request 334; panelNoticeBox, panelTopWindow,
   dialog-notices-browser-test.js), then the counts not read, second part: the MySQL 8.4 move (free space, the
   inventory, a copy's size and fingerprint never 0 or "intact" unread, the way back only with a verified copy), the
   sites' folder not read stopping the PHP moves (the server's PHP-FPM no longer stopped under its sites), and OPcache's
   card (php.ini's settings, not the statistics of the panel's own php command) as #237; then the reads that failed,
   third part: fail2ban's jail.local and pf.conf never written again unread, its client not answering never "nobody
   banned"; the PHP jails' pkg failing never "up to date, nothing vulnerable"; /etc/passwd or hw.ncpu not read leaving
   the sites' limits and pf's rules as they are; Cloudflare's accounts' table, an account not answering, a parent's
   records and a page of a list never "none"; the report's disk space and Kafka's connectors in no known state said; the
   MySQL page's status "-" where MySQL gave nothing, as #238.
7. **Accessibility** (18/12/2026, done): first touch and motion, from DaemoxCP Mail's pull request 288: under a
   finger every button, field, menu entry, tab and check box's label at least 44 px and a field's text 16 px (the file
   editors' own field too), for who asked for less motion no transition and no smooth scrolling, in every page and
   with a mouse nothing changed (touch-and-motion.css, panelScrollBehavior; TouchAndMotionTest,
   touch-motion-browser-test.js) as #239; then pages a screen reader can use, from DaemoxCP Mail's pull request 287:
   every table named and its headers scoped, the name that opens a row its header, the links that act buttons, every
   button that is only an icon, every field and the file editors named, every help text tied to its field
   (PageAccessibilityTest, screen-reader-watch.js in twenty browser tests) as #240; then the outline, from DaemoxCP
   Mail's pull request 286: one h1 per page, first, the levels without skips, a card's title a heading with the
   header's look, every dialog titled by an h2, the headings the scripts write in their place too
   (PageHeadingsTest, the outline in screen-reader-watch.js, headings-browser-test.js) as #241.
8. **Code** (18/12/2026, done): first the code's hygiene, from DaemoxCP Mail's pull requests 332, 321 and 279:
   no import left unused (88 removed), every doc comment above the member it describes (27 moved, merged or
   dropped), every comment in English (two headings put into English, six quotations of old Italian names marked as
   quoted)
   (UnusedImportsTest, DocCommentsAttachedTest, EnglishCodeCommentsTest); then the logs, from DaemoxCP Mail's pull
   requests 302, 312 and 345: the service's classes write through their logger, with the time, the level and the
   class (100 prints in 17 classes; a line per request through Cloudflare and per health check now FINE; a WARNING
   only where something went wrong, since upgrade-panel.sh stops at every warning of a start), no escape code
   outside the terminal's classes, every log line English (TerminalPrintsTest, EnglishLogsTest); from pull request
   326, a log line's tag that is a class's name names its own file (seven did not) (LogTagsTest). The classes the
   split made still write with their parent's logger (142 calls in 29 classes): left as they are, since each line's
   header names the class that writes it (the logger finds its caller: CronEdits's lines in the VM's log say
   CronEdits). Pull request 298 (a killed panel's SQLite copy left in /tmp) measured: after a day of suites the VM's
   /tmp held only the running root part's own copy, with its lock; the web and work parts have temporary folders of
   their own, and the SQLite driver removes a copy without its lock when it loads. Nothing to do.
9. **One-click update** (ONE-CLICK-UPDATE.md, done 18/12/2026): first the program, from the terminal, from DaemoxCP
   Mail's pull requests 367 and 368: `daemoxcp-web-update.sh` (check, install, upgrade from a signed release in a
   folder or with a jar of its own, rollback, rollback --full, status), `tools/release-files.sh`, the old scripts as
   its wrappers; root never downloads, the light way back is the panel's data and jar only, all three logs count,
   the full way back refuses when a PHP jail changed and carries MySQL's data as mysql (PanelUpdateScriptTest).
   Measured on the VM: updates, the way back by itself four ways, the light and the full way back with restarts.
   Then the button on *Updates* (stage 2): the work part downloads the release into its hand-off folder, root starts
   the program detached and the page follows it through the restart and the sign-in, back to its outcome; installed
   for real on the VM from a release signed with a test key, then the light way back. Last, the README: a new server
   from the release files, and the first update of a 0.9.0 panel from the terminal.
10. **Footer links, logo, icons** (done 18/12/2026). The footer's links came earlier (the project's six links on every
   page, the sign-in page too, as the owner asked on 18/12). The mark is DaemoxCP Web's from the owner's image set of
   16/12 (a browser window with `</>` and the family's horns): in the menu before the name and above it on the sign-in
   page, decorative; the browser tab's icon and the home screen icon of an iPhone or iPad in every page's head;
   StaticFiles serves svg and png with their types; the README's title is the logo, light and dark (BrandIconsTest,
   brand-icons-browser-test.js on the test machine's panel).
   Then, as the owner asked on 18/12 for both panels ("a free Font Awesome icon on everything that has one"): every
   button, button-looking link, tab, menu entry, heading and notice of every page has its icon, the ones that scripts
   write too. A script that changes a button's or a title's words keeps the icon (panelIconText in panel.js); every
   notice shows an icon for its kind as well as its colour (frame.css); the language switch has the icon that names
   it. Every icon is decorative, the words say what it is (icons-browser-test.js on the test machine's panel, signed
   in, over all the pages; IconsKeptTest on the sources). Then the badges: a green, red or yellow one shows the icon
   of its colour (frame.css draws it, as for the notices), every role its own, and the grey ones with words of a state
   theirs; numbers, versions and names stay text. DaemoxCP Mail got the same on 18/12/2026 (its pull request 384).
11. **1.0.0** (18-19/12/2026). The version is 1.0.0; security fixes are for 1.0.x, as in DaemoxCP Mail.
   The update from 0.9.0, measured on a copy of the test machine of before (0.9.0 of 11/12/2026, its six sites of
   the old shape), from the terminal as the README says for a panel older than the button, with a release signed
   with a test key: the update, requests on every site's every name all the while (none answered otherwise), the
   sites' files drawn again once and a third start writing nothing; then the light way back, an update whose jar
   cannot start (the panel from before back by itself) and the full way back with the restart. It found a defect:
   every start, the way back's too, waited for the line of the start's work over, which a panel from before 12/12
   never writes, so the way back to such a panel waited fifteen minutes and called a panel that ran a failure. The
   line is now awaited only from a jar that writes it (PanelUpdateScriptTest, falsified); after the fix the light
   way back took 13 s and the way back by itself 35 s.
   Then the final round on a clean install from the README (FreeBSD 15.1, the release installed with
   daemoxcp-web-update, the terminal menu, the passkey, the autostart, three sites, Kafka from the menu): the full
   suite, every browser test, the live checks on the installed panel, and the Install button for real (1.0.0 to a
   1.0.1 signed with the test key, then the light way back). It found two more defects. Building a Kafka command on
   a server without Kafka wrote Kafka's client file, and the folders above it, into /usr/local/etc (the suite's real
   files were not the same after it): now only where Kafka's folder is (KafkaAuthTest, falsified). And a refused
   update ("a job is running": opening Updates refreshes the PHP jails' package catalogs) took the Install button's
   place, so nothing was left to press when the job had finished: now the button stays, the reason under it as an
   alert (release-notice-browser-test.js, falsified). DaemoxCP Mail's page has the same defect: fixed there apart.
   The closing run on the same panel (the Chrome flows, the sign-in, the cron page, the service test, every security
   group, the Kafka rounds, the sites' flows measured by pf) found one more: the start's refusal ("NOT STARTED", the
   panel not serving its port as root) has been written with the tag of the method since 18/12, while a panel from
   before, which the way back starts again, writes the tag of the class; the way back saw that refusal only once the
   service had stopped, and called it "not running". The update program now reads both (PanelUpdateScriptTest and
   SystemAroundSitesTest, falsified with a program that reads only the new one). The README said that a separation
   that cannot start runs the panel as one process, as root: it refuses instead, since 28/11, and now says so. The
   rest of the run's reds were the tests': the access-denied page's title is an h1 since 18/12, the service test read
   the tags of before, and the Run now flow opened a page that is no longer there.
