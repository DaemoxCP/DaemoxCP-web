# One-click update

MAIL-PARITY.md stage 9: DaemoxCP Web updates itself from a signed release, as DaemoxCP Mail does since its 1.0.3
(its pull requests 367-371), with what is the web's own: the sites stay up, three processes instead of two, the PHP
jails outside the boot environment, the customers' folders beside the panel's in /home/panel. Written on 18/12/2026
from a survey of both codes (kept with the work notes); each decision below says why, and can be changed.

## 1. What it is

One program, `daemoxcp-web-update` (`src/main/resources/upgrade/daemoxcp-web-update.sh`, carried in the jar, installed
by the panel at every start in /usr/local/sbin, and shipped with every release for a new server):

- `check --source DIR`: the release in DIR, its signature, whether it is newer than the running panel.
- `install --source DIR`: a new server, no panel yet: the jar in /home/panel, the program in /usr/local/sbin.
- `upgrade --source DIR`: the round below. `upgrade --jar FILE --sha256 HEX`: the same with a jar built by hand (what
  `tools/upgrade/upgrade-panel.sh` does today, and keeps doing as a wrapper).
- `rollback [FOLDER]`: the panel of before (its jar and its data), now. `rollback --full [FOLDER]`: the whole system of
  before, from the boot environment, at the next restart (what `tools/upgrade/rollback-panel.sh` does today).
- `status`: the last update's state, for a person and for the page.

The page's *Install version X* button asks the work part to download the release, then starts the program as root with
daemon(8), and follows its state until the panel is back.

## 2. Decisions

1. **Root never downloads** (ROOT-REDUCTION.md: root never reads what comes from GitHub over the network). The work
   part downloads the four release files into a hand-off folder of its own, `/var/db/daemoxcp-web/update-files`
   (daemoxcp_work, 0700); the program copies them, each a regular file and never a link, with a size limit, into a
   folder only root can write, and checks the signature and the jar's sha256 there. From the terminal the files come
   with `--source DIR`, downloaded by the administrator (README). The internal channel is not used for the jar: its
   answers stop at 16 MiB and the jar is about 32 MB. The signature makes the way the files arrive irrelevant to
   their integrity: a file changed on the way, or in the hand-off folder, is refused.
2. **The same key as DaemoxCP Mail** (one owner, one key for both products' releases): its public half in the program,
   the private half never in a repository, on a server or in a page.
3. **The light way back is the panel's own, never the sites'.** Mail's way back moves the whole panel folder aside and
   puts its copy back; here that folder holds every site, so the copy and the way back are only the panel's data
   (database, config, configurations_files, admin_pages, install_scripts, work, work-config) and its jar. After
   putting configurations_files back, nginx is reloaded only if `nginx -t` accepts it; MySQL is left running (its TLS
   files are read at its next start, and they are the ones the panel of before made).
4. **Every part's log counts.** A WARNING, an Exception or a FAILED in panel.log, panel-web.log or panel-work.log during
   a start stops the update, as the root part's alone does today.
5. **The program's state and logs in /var/log/daemoxcp-web** (root, 0700): outside the boot environment on FreeBSD's
   own ZFS layout, so a full way back does not take away the record of what happened. Its work folder (the copies,
   the start logs, the summary) is `/home/daemoxcp-web-update-STAMP`, beside the panel folder, outside it too.
6. **Not now** while the panel has work running (RunningWork names it: an SQL import or export, a site being made, a
   certificate, a PHP move, a package job), while a FreeBSD version jump is half done, while another update runs, or
   when the work part does not answer (nobody can download): the button says which, in words.
7. **The PHP jails are not snapshotted** by a panel update: it does not change them. The program writes the list of
   jails (name, dataset, FreeBSD version) into its work folder; a full way back compares it with the jails of now and,
   if one was made, removed or updated since, stops before changing anything and says which (their configuration is
   in the boot environment, their datasets are not, and the two would no longer match).
8. **MySQL's data is carried forward** by a full way back when it lives in the boot environment (the default
   /var/db/mysql): the databases of now go into the boot environment of before, so a site loses nothing it wrote
   since. Copied by mysql, never by root (as MysqlDataCopy does since #283: mysql could plant links in its own folder),
   with the copy of before kept beside it.
9. **Three of each kept**: the program removes its own boot environments (`before-daemoxcp-web-update-`) and work
   folders past the newest three, never the active one, never another program's (FreeBSD patches', version jumps',
   DaemoxCP Mail's).
10. **The automatic way back**: after the swap, any failure (a bad line in a start, a state that changed, a start that
    does not finish in 15 minutes, a signal) puts the panel of before back by itself, and the page says why.

## 3. The round

1. Checks: root, FreeBSD, the service enabled and running, the release's signature and sha256, newer than the running
   panel, `bectl check`, 1 GiB free, the panel folder not on the root dataset (going back would lose what the sites
   wrote), no pkg running, not now (decision 6).
2. The state before: every enabled service, MySQL, the listening ports, `nginx -t`, `php-fpm -t` in each jail, fail2ban,
   the panel's /health, every site's HTTP answer (asked again before calling it a change), the locked packages, the
   jails' list. Something already wrong: stop, nothing changed.
3. Stop the panel (its three parts, and any part left by an older panel), the boot environment, the copy of the panel's
   data and of the jar.
4. Swap the jar, checked again after the copy.
5. First start: its migrations listed, any bad line in any of the three logs stops; the state compared.
6. Second start: silent (no migration, no bad line); the state compared again.
7. Keep three (decision 9), the state done.

## 4. Stages

1. **The program and its tests**: `daemoxcp-web-update.sh`, `tools/release-files.sh`, the two old scripts as wrappers,
   PanelUpdateScriptTest (each rule falsified), and rounds on the test machine from the terminal: an update, an
   update that fails at each step and goes back by itself, a light and a full way back, an update from the panel of
   before.
   *Done 18/12/2026.* Measured on the test machine (three sites, one PHP jail, MySQL in the boot environment): an
   update with a jar of its own and one from a release signed with a test key, taken from a folder of daemoxcp_work's
   (the project's key refused it); a jar that cannot start, and a warning planted in the web part's log and in the work
   part's during the first start: each time the panel from before came back by itself; the light way back by hand;
   the full way back with two restarts, a database written after the update still there in the system of before;
   the newest three of its own copies kept, never another program's. Every round started from a panel without this
   program (main of 18/12, 0.9.0); the update from the older panels is MAIL-PARITY.md stage 11's.
2. **The button**: PanelUpdate (installs the program at start, starts it, reads its state), the work part's download
   into the hand-off folder, the routes and their permissions, the card on *Updates*, the sign-in that brings back to
   *Updates*; the browser test on the installed panel.
   *Done 18/12/2026.* Beside decision 6, the button also waits while a restart of the server is scheduled (as in
   DaemoxCP Mail) and while the hand-off folder is not usable (the work part says so at its start instead of failing).
   The release travels in a field of its own, `release`, with the program's shape of a version, checked by the web part
   before root (RootGate: `version` is a file's fingerprint there). The work part takes an earlier release out of the
   hand-off folder at its start: the program copied it before stopping the panel. Only for the tests, the work part
   also downloads over http from 127.0.0.1 or [::1], and both parts read the test release's address and key from the
   same `-Ddaemoxcp.web.update.*` properties. Measured on the test machine: a release 0.9.1 signed with a test key,
   served on the machine's own 127.0.0.1, installed with the button in the browser (the download, the restart, the
   sign-in back to Updates, "Updated to version 0.9.1 (from 0.9.0)", the audit line), then the light way back.
3. **The README**: a new server from the release files; the update from the panel of before (it has no button: the
   first update runs from the terminal).
   *Done 18/12/2026.* "2. The panel" starts from the release (four files, the program's SHA-256 against the release
   notes, `install --source`), building the jar stays beside it; "Keeping it up to date" says that a 0.9.0 panel runs
   its first update from the terminal. `install` measured on the test machine in a folder of its own: the project's
   key refuses a release signed with another, the test key installs the jar and the program root's, a second
   install, a jar changed after the signature and a panel already a service are refused, a folder on the root
   dataset is warned. Left to the 1.0.0 (MAIL-PARITY.md stage 11): a server still named FreeBSD Web Panel has no
   `daemoxcp_web` service, so the program refuses it; its first step is the jar by hand, whose first start renames
   everything (ProductRename).
