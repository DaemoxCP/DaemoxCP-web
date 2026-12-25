# DaemoxCP Web: the Updates page made like the mail panel's (plan)

The owner's words of 20/12/2026 (translated): «the web panel lacks Update the server, to update everything
together», then «make the updates part as in the mail panel», then «I think I told you to make something simple, and
in the mail panel you managed it; I am not saying I do not want package protection and everything else, but in the
backend, so to speak, while the user must be able to update everything easily, in complete calm, exactly as in the
mail panel».

So: the page the administrator sees is the mail panel's, card for card and word for word where the words fit a web
server; every protection the web panel has today stays, and more come from the mail panel, but they run behind the one
button, never as a step the administrator must take.

## 1. What the administrator sees (the mail panel's page)

Top to bottom, as in DaemoxCP Mail 1.0.4 (`update-center-card.html`, `panel-release-card.html`, `branch-card.html`):

1. **The restart strip**, on every page of the panel, only when FreeBSD's patches ask for a restart (the kernel
   installed is not the one running) or advise one (new libraries), with "Restart now..." (in 1, 5 or 15 minutes, a
   scheduled restart can be cancelled).
2. **Updates and protection**: the title and one sentence (the panel checks whether this update would break this web
   server, and blocks the ones that would).
3. **A notice after an interrupted job**: the packages still unprotected, or the job the panel completed.
4. **Update the server**: "Reread" and "Check for updates" (downloads the lists: packages, vulnerabilities, FreeBSD
   patches, the PHP jails' catalogues; installs nothing), the job in progress whoever started it, then the rows:
   - **Update everything**: the list of the steps, in order, and ONE button; one confirmation that lists them; the
     job's progress and outcome under the row, its log collapsed.
   - **FreeBSD (the base system)**: the patches ready (installed as a step of "Update everything"), the restart left
     when there is one; a newer release as a four-step guide inside the row.
   - **Packages**: how many, how they are updated (steps of "Update everything"), the vulnerabilities; collapsed below,
     the packages one by one (versions, security, protection).
   - **The PHP versions' jails** (the web's own): what each jail has to update; their updates are steps of "Update
     everything", after FreeBSD.
   - **MySQL 8.4** (a special procedure), only when MySQL is older: "Prepare", its checks, its plan, one button.
   - **Restart**: "Not needed", or why and "Restart now...".
5. **DaemoxCP Web version**: as today (it is already the mail panel's card).
6. **Package branch**: as in the mail panel, at the bottom.

The cards of today that go: "System status" (its facts move into the rows), "Packages" with its row buttons and its
five bulk buttons, "Upgrading to a new FreeBSD release" with its five buttons (into the FreeBSD row), "The PHP
versions' jails" card (into its row), "MySQL 8.0 → 8.4 migration" card (into its row). Nothing they did is lost: it
runs inside "Update everything" or inside its row.

## 2. What "Update everything" does behind the button

The order: `os` (the host's FreeBSD patches), `plain` (the packages nobody protects, one signed plan), `package` (each
protected family: nginx, php<N> with its extensions, mysql<N>-server with its client, Kafka...), `jails` (each PHP
jail: its FreeBSD patches and its packages, a ZFS snapshot first), `java` (the panel's own JDK, always the last, with
the panel stopped: section 6).

A protected package the others' new versions depend on goes before them, before `plain` too if one of those needs it,
and is unlocked while they are updated (`PackageOrder`, section 5): with it locked, pkg puts something else in its place.

Around the whole job, each time:

- **One job at a time** (the package turn): the job is refused while another package or FreeBSD job runs, and the
  page says who holds the turn and what it is doing.
- **A way back before the first step**: a boot environment `packages-before-<UTC>-update-everything`; removed at the
  end if nothing changed, otherwise the oldest pruned (three kept). If it cannot be made, nothing is touched.
- **The plans are signed**: each step runs only the plan the administrator confirmed (signature, or every change in
  the approved list); a plan that removes or downgrades a package is refused; the catalogue downloaded again just
  before installing, and if the plan grew the step stops.
- **Protection kept**: the protected packages are unlocked one family at a time, the list written to disk before, and
  locked again always, after an error too; at the start the panel finishes or relocks a job that died half way.
- **Services checked**: before and after each step, which services run and listen; for each service of a family its
  configuration test first (nginx -t, php-fpm -t, MySQL), then the restart, then the check that it came back with a new
  process. A service that fell is an error, and the job stops at the first step that does not go well, saying which
  steps did not start.
- **The log on disk** (0600, the last 200 jobs), and the page says "running" until the job's last line is written.
- **The sites keep answering**: the jails' updates roll back to their snapshot when php-fpm does not come back.

## 3. Stages, each its own pull request, each tested on the VM

1. **The job and its way back** (no visible change), in two pull requests:
   - **1a**: one job model with the visible status of the mail panel (running until the end line) and the log on
     disk (`UpdateJob`, `JobJournal`); the package turn across processes (an fcntl lock, the running job's trace with
     packages and services at its start, who wrote the list), and the startup relock that waits for it; the boot
     environment before a package job, removed when nothing changed (`PackageWayBack`); `elapsedSeconds` in seconds
     in every job. The steps of stage 2 are built on these.
   - **1b**: the interrupted job completed by the running panel (the mail panel's `InterruptedJobRecovery`: what
     changed compared with the trace, `pkg check -s`, each service of the changed packages tested and restarted or
     started, then verified) and its notice on disk, which the actions of stage 4 show and dismiss.
2. **Signed plans for the packages**: the `plain` step from the mail panel (plan, signature, approved, no removals or
   downgrades, fetch and recheck, outcome and inventory checked, services before and after); the `package` step out of
   `PackageUpgrade.runGuidedUpgrade` (the same checks, no end of job of its own), which the one-package upgrade of
   today already runs, on the new job with its way back. The `family` of each package in the overview moves to stage
   4, where "Update everything" makes its steps from the overview.
3. **FreeBSD and the jails as steps**: the host's patches on the turn, with the mail panel's checks (free space, no
   other freebsd-update, `bectl check`, up to three install rounds, the restart state on disk); each jail after the
   host.
4. **The actions**: `update_everything` (its checks of the steps, the `family` of each package in the overview),
   `updates_search`, `package_turn`, `reboot_state`,
   `interruption_status` and `interruption_dismiss`; system.manage with the recent identity confirmation, refused while
   a restart is scheduled.
5. **The page**: the cards of section 1, the restart strip on every page, the texts in English and Italian, the old
   cards removed.
6. **The whole on the VM**: a real "Update everything" with packages and patches waiting, on a clone of the bench and
   on a clone of a server moved from the old panel; an interrupted job; a step that fails; the browser tests (layout,
   contrast, touch, keyboard, screen-reader names) in both languages and themes.

## 4. Where it stands

- Stages 1 to 5: merged (pull requests #266 to #271).
- Stage 5c, the old update actions removed, and stage 6, the real runs on the VM: one pull request. The real runs found
  two bugs, fixed there: a job killed halfway was never completed after the restart (the Updates page's catalog
  refresh wrote its trace over the dead job's), and a step that pkg stopped before changing anything said "Upgrade
  done". The test kit's `prep6.sh` builds the local package repository these runs need, and its
  `stage6-real.js` runs them (`MODE=fail`, `interrupt`, `moved`).

## 5. A protected package the others need (22/12/2026)

Found by rehearsing, on a clone with the same 128 package versions and the same 37 locks, the first "Update everything"
of a real server on the `latest` branch. Two faults, each enough to stop it, and to stop it again every time after:

- **The lock.** pkg never touches a locked package, and when the new version of another one depends on it pkg does not
  stop: it looks for something else that gives the same library, even when the locked one is up to date. PHP 8.4.28's
  SQLite extensions use sqlite3, which was protected, and the plan installed `sqlite-icu`, a second SQLite with the same
  files. The step of PHP stopped. fail2ban's installation (py312-sqlite3 uses the same library) stopped halfway, "Half
  done", for the same reason; once installed, the plain packages would have stopped too. Measured with eight dry runs on
  copies of pkg's database: with sqlite3 unlocked each plan is clean and does not touch it. An older sqlite3 also has to
  be updated first, in its own step, and its step came after PHP's.
- **The new pkg.** pkg 2.9 writes why a new package comes ("sqlite-icu: 3.55.0,1 [FreeBSD-ports] (required by
  php84-sqlite3)", `src/utils.c`, `display_summary_item`). The panel could not read the line, so with pkg 2.9 every plan
  that installs a new package was refused. pkg updates itself in the first step, so the later ones already met it.

What the panel does now:

- `PackageOrder` asks the catalogue what the new versions depend on, directly, through a package that changes or
  through one not installed yet, and keeps the protected ones that have an update. `packages_overview` gives the page the
  order of the steps (`order`) and what each needs (`needs`); the page lists, checks and sends them so.
- A needed package that is up to date is only unlocked while the step runs, not changed, and locked again: the
  confirmation says so. One that is older is updated before, in its own step; the plan of a family, made before any step
  runs, counts it with the family. The step of the plain packages does not start while one is older.
- A step whose needed package cannot be updated is left out of the confirmation, with the reason.
- A step that finds its packages already updated by an earlier one says so and goes on.
- An installation from the panel (fail2ban, a PHP extension, the server's PHP put back) does the same: it unlocks what
  the new packages use, the list on disk first, and locks it again however it went. If one is older it is refused before
  anything changes, and says to run "Update everything" first.
- What such an installation adds is protected at once, by the panel's own rule (its packages locked, except those an
  administrator unlocked). The rule ran only at the panel's start: fail2ban stayed unprotected, and "Update everything"
  stopped to have it protected by hand.

Tests: `PackageOrderTest`, pkg 2.9's own lines in `PackagePlanTest`, the places of the steps in `UpdateEverythingTest`,
the page's order and what it leaves out in `update-center-browser-test.js`; each seen red with its piece taken away.

## 6. The Java the panel runs on (24/12/2026)

Until then the page held that package back and said why: its files replaced under the running JVM, no command starts
any more, not even the one that locks the packages again (30/08/2026: none of 34). It had to be done by hand, with
the panel stopped. DaemoxCP Mail already did it by itself; here Kafka, Kafka Connect and the FTP's sign-in run on the
same Java too.

- **The step** (`JavaStep`), while the panel runs: the package's usual checks and its own (space for the new one and for
  the copy of the old one, no restart of the server scheduled, no FreeBSD upgrade halfway, no update of the panel, no
  program of others on that Java), the plan confirmed, the download on a copy of pkg's database so that nothing is
  unlocked meanwhile, the wait for the panel's other jobs (up to 30 minutes, then it gives up with Java untouched). It
  writes the plan and hands it over: the job ends as done, its boot environment stays.
- **The program** (`upgrade/daemoxcp-web-java.sh`, carried by the jar, installed at every start as
  `/usr/local/sbin/daemoxcp-web-java`), detached from the panel with daemon(8): it takes the package turn and the lock of
  the panel's own update, plans again and goes on only if pkg would do exactly what was confirmed, keeps the package of
  now as a file, stops the panel, the FTP, Kafka Connect and Kafka until no program is left on that Java, changes it,
  tries it, locks it again, starts everything and waits for each to answer where it answered before.
- **The way back by itself**: pkg that fails, a Java that does not start, a service that does not answer on it. Nothing
  stopped is left stopped: also when it refuses before touching Java.
- **Cut in the middle**: its steps killed or a signal, the same program puts things in order (a whole Java, locked, what
  ran started; the new one is kept only if everything answers on it). The power gone: a step of the server's start,
  there only while the update is under way and before Kafka and the panel, puts the Java from before back, because
  nothing can be tried at that moment. The whole program killed with the panel up: the panel asks for it within a minute.
- **Meanwhile** every request that changes something is refused with its reason (409), no other job takes the package
  turn, and the page follows: running, stopped, back (the sign-in page, then here again), how it went and why.

Tests: `JavaUpdateScriptTest` (the real program on a small server made of scripts: every refusal, every way back, a cut at
every step), `JavaUpdateTest`, `JavaStepTest`, `RestartLockTest` (409), `update-center-browser-test.js` (the page).
