# Splitting the giant classes

27 November 2026. **Status: approved on 27/11, with the strict CSP (decision 1 (a)) and the order 1, 2, 3, 4; stage 1
done (section 4); stage 2 done: the shared base, the sign-in and the account (section 5), MySQL's pages (section 6),
the sites' pages (section 7), Kafka's page (section 8), the system pages (section 9), the last pages, one strict
policy and no admin_pages/ (section 10); stage 3 done as planned in section 11: `KafkaApi` (section 12), `SystemApi`
(section 13), `PhpConfigApi` and `KafkaEventStream` (section 14), what stage 1 left in `SSLWebServer` (section 15);
stage 4 under way (section 16): `Main` by part (#138), `SystemUpgrade` by what each part does (#139), the System
page's packages and MySQL 8.4 (#140), Kafka's maintenance (#143), MySQL's TLS by certificate (#144), the Cron page with
its locks kept (#145), the report between what it gathers and how it writes it (#150), the panel's database with
names in Java's form (4h): stage 4 complete.** The next item of the roadmap after the privilege separation (PRIVILEGE-SEPARATION.md, complete
with #100).

## In short

Two classes are half of the panel's code: `SSLWebServer` (20,156 lines) and `PanelContent` (15,508), 35,664 of
69,220. The next one has 1,828. The plan:

1. **`SSLWebServer`**: each of its 57 handlers into a file of its own, by area, with an English name in Java's form.
   What stays is the server itself (about 1,200 lines). A tool built on the compiler moves them. Each moved class is
   checked against its old bytecode, which must be the same apart from the names.
2. **The pages out of the Java**: each page's HTML, JavaScript and CSS become real files served by the panel. Then
   the panel's CSP can drop `'unsafe-inline'`, which r15 forbids and which it has today.
3. **The two giant handlers** (`Kafka_API` 3,988 lines, `System_API` 3,342) split by group of actions, then the
   other handlers above 1,000 lines.
4. **The other classes above 1,000 lines**, only where they have a natural seam.

Nothing changes in what the panel does, except stage 2, where the pages run under a strict CSP.

## 1. What is there today

### `SSLWebServer` (webserver/, 20,156 lines)
- 57 nested types (18,943 lines), almost all handlers, and the server itself (1,214 lines, 37 methods).
- The biggest handlers: `Kafka_API` 3,988, `System_API` 3,342, `Kafka_SSE` 1,240, `PHP_Config_API` 1,032,
  `MySQL_Config_API` 910, `SSLDiagnosticsAPI` 752, `VhostCheckerAPI` 666, `SqlImportStart` 490, `insert_vhost` 408.
- 25 handler names are not in Java's form (r26 asks for English names; r8 for classes in PascalCase):
  `insert_vhost`, `get_vhosts`, `delete_vhost`, `cron_api`, `Kafka_API`, `System_API`, `PHP_Config_API`, ...
  Two of them, `Modify_Virtual_Host` and `modify_vhost`, are different handlers.
- 36 files use it (12 of the program, 24 tests), and six tests read its source text (`SignInKeyTest`,
  `SiteFilesTest`, `KafkaSafetyTest`, `KafkaAuthTest`, `KafkaFollowupsTest`, `KafkaOperationTest`).
- A comment on HSTS names the owner's real server and two of his sites. That does not belong in a repository that
  will be public (the names come out in stage 1; the history is the publication's matter, as for DaemoxCP Mail).

### `PanelContent` (content/, 15,508 lines)
- Every page's HTML, JavaScript and CSS in Java text blocks (264 `"""`): 68 methods; 19 pages written to
  `admin_pages/` at every start.
- The biggest: Kafka's script 1,148 and body 786, the virtual hosts 1,014, MySQL's settings 998, the system page's
  scripts 898 + 741, PHP's settings 833.
- 67 `<script>` blocks, 204 inline event attributes (`onclick=` and others) and 143 `style=` attributes. The
  translations reach the scripts as an inline `window.I18N = ...`.
- For all of this the CSP has `script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'`. With
  `'unsafe-inline'`, any HTML injected into a page by mistake (a name not escaped) runs as script. Without it, the
  browser refuses it. r15: never `'unsafe-inline'`.

### The others above 1,000 lines
`SystemUpgrade` 1,828, `CronManagement` 1,207, `sqli/dataBaseManager` 1,182 (a class name in camelCase, and a
package name that says SQL injection), `Main` 1,158, `PeriodicReport` 1,102.

## 2. The plan

### Stage 1: the handlers out of `SSLWebServer` (done on 27/11: section 4)
- Each nested handler into its own file, in a package by area (`handlers.account`, `.system`, `.services`, `.vhost`,
  `.ssl`, `.cloudflare`, `.files`, `.mysql`, `.sql`, `.kafka`, `.php`). The server's core stays in `webserver`.
- Names in English and in Java's form (r26), chosen by reading what each handler does.
- Moved by a tool built on javac, never by search-and-replace (r26), and proven by the bytecode.
- The helpers and the state the handlers share stay in `SSLWebServer` for now, public where a handler needs them;
  they move to their areas in stage 3, with the actions.

### Stage 2: the pages out of the Java, and a strict CSP
- Each page becomes `pages/<page>.html` (the HTML, with `{{t:key}}` as today), `js/<page>.js` and the shared
  `css/panel.css`. They are resources of the jar, served by the web part like `/vendor/`, with the build number in
  the address so that a new version is never taken from the cache (r10).
- The 204 inline event attributes become `data-action` attributes, handled by one listener in the shared script
  (r9: one place). The 143 `style=` attributes become classes. The translations go in a
  `<script type="application/json">`, which the browser reads as data and never runs.
- At the end the CSP becomes `script-src 'self'; style-src 'self'`.
- Done by groups of pages, one PR each: the shared base with the sign-in and the account first (2a, section 5),
  then MySQL, the sites, Kafka, the system. A page that lives as files is served with the strict CSP at once,
  so each group is protected and tried in the browser as it lands; the last group leaves no page with the old one.
- `admin_pages/` is no longer written at every start (a follow-up of stage 2 of the privilege separation).
- **How it is proven:**
  - A test fails on any `<script>` with code, any `on...=` attribute and any `style=` left in a page.
  - In Chrome, every page of the menu opened with the strict CSP: the test fails on any CSP refusal (the browser's
    `securitypolicyviolation` event), on any JavaScript error, and on any button that does nothing.
  - The nine browser tests of the pages, all the Chrome flows of the privilege separation, the 52 generated pages.
  - Falsified: one inline handler put back must be caught by both, and a page with `'unsafe-inline'` must show the
    injected script running.

### Stage 3: the giant handlers split by action, and the shared state to its areas
- `Kafka_API` (67 actions) and `System_API` (64 actions): one class per group of actions (Kafka: topics,
  connectors, settings, installation...; system: packages, updates, services, report...). A table maps each action
  to its method, as `RootGate` maps routes.
- Then `KafkaEventStream` (`Kafka_SSE` before, 1,261) and `PhpConfigApi` (1,032).
- What stage 1 left public in `SSLWebServer` goes where it is used: the job registries (`importJobs`, `exportJobs`,
  `kafkaJobs`, `lePendingData`, `lePendingProcesses`) to the handlers of their area, the MySQL client certificates'
  paths to MySQL's, and the request helpers (`getRealIpAddress`, `check_host`, `getUserAgent`, `jsonError`...) to
  small classes of their own.
- Proven as stage 1: each method's bytecode the same apart from its owner, the suite, Chrome.

### Stage 4: the other classes above 1,000 lines
- Only where there is a natural seam. `sqli/dataBaseManager` gets a name in Java's form and an honest package.
- `Main` (1,158) holds the start of both parts: it splits by part.
- What has no seam stays as it is, and the reason is written here.

## 3. Decisions for the owner (taken on 27/11: 1 (a), 2 as recommended)

1. **The CSP target** (stage 2):
   - **(a)** strict for scripts and styles (`'self'` only). Recommended: it is what r15 asks, and it is the only
     setting where a mistake in a page's escaping cannot run code.
   - **(b)** strict for scripts, `'unsafe-inline'` kept for styles. Less work (the 143 `style=` stay); an injected
     style cannot run code, but it can still hide or fake parts of a page.
   - **(c)** as today.
2. **The order.** Recommended: 1, 2, 3, 4. Stage 1 is mechanical and provable, and every later stage is easier on
   small files. Stage 2 comes before 3 because it removes a real exposure; stage 3 only tidies.

## 4. Stage 1 in detail (27/11)

**What changed.** `SSLWebServer` went from 20,156 lines to 947: the server itself (its modes, the contexts, the
forwarding to the root part, the headers, the host check). Its 56 nested types are files of their own:

| Package | Types |
|---|---|
| `webserver` | `HealthCheck`, `StaticFiles`, `SimplePage`, `ExchangeHelpers` (`FileManagerUtil` before) |
| `handlers.account` | `Login`, `Logout`, `ThemeApi` |
| `handlers.system` | `Stats`, `SystemApi` (`System_API`), `CronApi` (`cron_api`) |
| `handlers.services` | `ServiceStatus`, `ServiceAction` (`Service_action`) |
| `handlers.vhost` | `CreateVhost` (`insert_vhost`), `ListVhosts` (`get_vhosts`), `VhostParentCertificates`, `DeleteVhost`, `VhostUsers`, `VhostCloudflareSync`, `EditVhostPage` (`Modify_Virtual_Host`, the page), `UpdateVhost` (`modify_vhost`, its API), `VhostPhpSettingsApi`, `FixPermissionsApi`, `VhostCachingApi`, `VhostRegenerateApi`, `VhostCheckerApi`, `NginxHealthApi` |
| `handlers.ssl` | `SslDiagnosticsApi`, `FixAllSslPermissionsApi` |
| `handlers.cloudflare` | `CloudflareApi` |
| `handlers.files` | `FilesApi`, `WebsiteBackupsApi` |
| `handlers.mysql` | `CreateMysqlUserDatabase`, `DeleteMysqlUser`, `ChangeMysqlUserPassword` (`change_mysql_user`), `UpdateMysqlDescription`, `ListMysqlUsersDatabases`, `PrimaryKeysApi`, `TruncateDatabaseApi`, `MysqlConfigApi` |
| `handlers.sql` | the import and the export: `SqlImportJob`, `SqlImportStart`, `SqlImportStatus`, `SqlImportCancel`, `SqlImportPrerequisites`, `SqlFilesList`, `SqlDatabasesList`, `SqlExportJob`, `SqlExportStart`, `SqlExportStatus`, `SqlExportsList`, `SqlExportDownload`, `SqlExportDelete` |
| `handlers.kafka` | `KafkaJob`, `KafkaApi` (`Kafka_API`), `KafkaEventStream` (`Kafka_SSE`) |
| `handlers.php` | `PhpConfigApi` (`PHP_Config_API`) |

`Mode` stays in `SSLWebServer`: it is the server's. The routes, the log lines and the translation keys
(`server.w.Files_API.1`...) keep their names: they are values, not names of classes.

**How.**
1. **The names**, with `tools/JavaRename.java` (`tools/renames/2026-11-27-class-split-names.txt`, 33 types): 214
   changes in 14 files; its check: all 175,408 uses of names point to the same declaration as before.
2. **The move**, with the new `tools/JavaMove.java` (`tools/renames/2026-11-27-class-split-moves.txt`):
   - each class cut by its positions in javac's tree, with the comments before it, one level less indented (a text
     block only where that leaves its text the same);
   - every reference rewritten by what it resolves to: `SSLWebServer.KafkaApi` becomes `KafkaApi` with an import; a
     static member of `SSLWebServer` used by its simple name in a moved class gets `SSLWebServer.` in front; the
     imports of a new file are the types it uses;
   - 31 declarations widened, as little as needed, and listed: 21 of `SSLWebServer` (the job registries, the MySQL
     client certificates' paths, `getUserAgent`, `jsonError`...), 7 of `ExchangeHelpers` and the class itself,
     `KafkaApi.kafkaTurnLabel` (a test reads it), `CreateVhost.isValidPEM` (package-private, for a neighbour);
   - its check: everything analysed again, all 148,279 uses point to the same declarations.
3. **The proof**, with the new `tools/SameBytecode.java`, on main's classes and the new ones (425 each):
   - every class printed with javap (code, constants, and the bootstrap methods, where the texts of the
     concatenations and the targets of the lambdas are), old names mapped to new;
   - all 419 classes of the program the same code; the table of an enum switch moved from `SSLWebServer$2` to
     `KafkaApi$1`, paired by its contents and the same; the wider access only on the 31 the move listed;
   - the route table is in it: `Routes` builds it with `KafkaApi::new` and the like, the same code;
   - the six tests that read the sources are the only classes that differ, changed on purpose (below).

**Falsified:**
- `SameBytecode`, nine faults planted in the compiled classes, all refused: a changed instruction, a call to the
  wrong method, a changed text in a concatenation, a changed plain text, a switch table changed, a class missing, a
  class more, an access widened by someone else, a widening listed but not made. The concatenation's text was
  missed at first: it lives in the bootstrap methods, which `javap -c` does not print; they are compared since.
- The six tests that read the sources (`SignInKeyTest`, `SiteFilesTest`, `KafkaSafetyTest`, `KafkaAuthTest`,
  `KafkaFollowupsTest`, `KafkaOperationTest`) read the new files, stop if one is missing, and read the whole web
  server where they check that something is gone. Eleven faults planted in the sources, all caught.

**Tested on the VM:** build 293 by `upgrade-panel.sh` on the separated panel (the second start with nothing to do);
- the whole suite (64 classes), the 52 generated pages, the nine browser tests of the pages, the real files and
  pf's rules the same before and after;
- in Chrome on the real panel: the separation flows (11), stage 6's sign-in (18), the 18 menu pages, stage 5 (29),
  stage 3 (19), the pages with the root part frozen (5);
- the cron page (41), the sign-in end to end (32), the separated service test (45).

**Found along the way:** a comment on HSTS named the owner's real server and two of his sites (example names now).
It also says that `includeSubDomains` is wrong for a panel served from the apex of a domain whose subdomains are
sites: the panel does not check it (a follow-up, not part of this plan).

## 5. Stage 2a in detail (28/11): the shared base, the sign-in and the account

**What every page shares left the HTML.** Files of the jar under `src/main/resources/assets/`, served at
`/assets/` by `StaticFiles` (public, as `/vendor/`; the web part serves them) with the fingerprint of their
content in the address (`Assets.url`, `?v=` the first 16 hex digits of the SHA-256): kept a year by the browser,
never stale after an upgrade (r10). An address without the fingerprint is answered `no-cache`.
- `panel.js`: the question window and the notices (`panelAsk`, `panelConfirm`, `panelPrompt`, `panelSay`), the
  confirmation of who you are (the wrapped `fetch`), the WebAuthn functions, the theme, the language buttons, the
  logout, the menu kept in view, the card tables, and `panelToken()`. And one listener for the whole page:
  `data-action="name"` with `panelActions({ name: function (event, element) })` in place of `onclick`
  (`data-on-change`, `-input`, `-submit`, `-keydown` for those events), with `this` the element and the same
  bubbling as `onclick`.
- `theme.js`: the theme before anything is drawn. `frame.css`: the windows, the notices, the footer.
  `panel.css`: the common styles.
- Every page loads `theme.js`, `frame.css` and `panel.js` from its head (`getThemeHead`), so the frame of every page
  (menu, top bar, windows, footer) has nothing inline any more; the footer's year is written by the server.
- The pieces were taken as Java evaluated them (the strings, with their escapes applied), and assembled by a
  script: the code is the same, character for character, only moved. What needs the page waits for
  `DOMContentLoaded`, since `panel.js` loads in the head.
- `panel.js` declares no global named like the pages' own: the pages declare `el` 66 times and `csrfToken` 21
  times with `const`/`let`, and a global function `el` next to them would stop the whole page.

**The pages that live as files.** `src/main/resources/pages/<page>.html` (`Pages.html`), with
`{{HEAD:page:title}}`, `{{SCRIPTS:page}}`, `{{FOOTER}}` and `{{ASSET:name}}`; their script and style in
`assets/pages/`. In 2a: the sign-in page (`sign-in`) and the account page (`account`). Both are served with
`SSLWebServer.STRICT_CSP`: `script-src 'self'; style-src 'self'`, no `'unsafe-inline'` (r15), plus
`object-src 'none'; base-uri 'none'; form-action 'self'`. `Login` draws the sign-in page itself instead of reading
`admin_pages/index.html`, and it is no longer kept by the browser (`no-store`, it carries a token).

**Tested:**
- `PageAssetsTest` (29): the pages as files and the frame clean in both languages, every `/assets/` address with
  the right fingerprint, every page loading the shared files once, the script files building no event or style
  attribute and using no `eval`, `panel.js`'s globals against every page's `let`/`const`/`class`, `/assets/`
  serving only its names (404 for the rest), the strict policy on the two pages (`Login` and the route).
  Fifteen faults planted, all caught.
- `I18nTest` reads the script files too, and checks the keys passed to `panelTr` (which nobody checked before).
- In Chrome on the real panel separated on the VM: both pages under the strict policy with no refusal from the
  browser (the theme, the steps, a wrong address, the language both ways, the passkey sign-in; the account's
  data, the theme of the top bar, the new passkey's window, a wrong email, the deletion's question cancelled); a
  page not moved yet working with `panel.js`; the logout of the top bar. The detector proven: a planted
  `onclick` and `style` are refused and both refusals seen.
- The whole suite on the VM (65 classes), the 52 generated pages (their scripts parsed with the files they load), the
  nine browser tests of the pages; in Chrome, build 297 by `upgrade-panel.sh`, the separation flows (11), stage 6's
  sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part frozen (5); the cron page
  (41), the sign-in end to end (32), the separated service test (45). `RolesTest`'s list of public routes and the two
  test servers that build their routes by hand learnt about `/assets/`.

**Next in stage 2:** MySQL's pages, then the sites (`icona-cloudflare`, a class name in Italian in the menu, goes
there), Kafka and the system; the last group removes `admin_pages/` and the transitional `getThemeScript`,
`getLogoutScript` and `getWebAuthnScript`, which return nothing now.

## 6. Stage 2b in detail (28/11): MySQL's pages

**The nine pages** live as files and are served with the strict CSP: the databases and users (`databases`), a new
one (`database-add`), the password (`database-password`), the primary keys, SQL import and export, emptying a
database (`database-truncate`), MySQL's configuration and its TLS. `PanelContent` went from 14,615 to 10,827 lines.
- Taken as Java evaluated them by a converter that does the safe part (the head, the page's own styles without the
  common ones, the script, the footer); the event and style attributes converted by hand, one by one.
- 43 event attributes became `data-action`, `data-on-change` and `data-on-input`. 38 style attributes became rules of
  the page's CSS: by id where the inline style had to win over Bootstrap's and the common rules (the dark theme sets
  every border and background), by class elsewhere.
- Where a script shows a part with `style.display = ''` (MySQL's TLS), a CSS rule would have kept it hidden: those
  parts carry the `hidden` attribute and the script sets `hidden`. Where it shows with `'block'` or `'flex'` (the
  primary keys), a rule hides them at first.
- `databases.js`: what the database pages share, the menu's item (`databaseOption`) and the password generator.
- `Pages`: the page writes its own title after `{{HEAD:page}}`, and its CSRF field where it has it (in a form, at the
  top, or a `<meta>`); `{{SCRIPTS:page}}` is Bootstrap's script and the page's own.

**Found along the way, fixed here**
- The page of a new database made the MySQL user's password with `Math.random`: now the browser's cryptographic
  generator, the one the password page already had (`databasePassword`).
- The TLS page's copy buttons read `event.currentTarget` in the promise, after the copy, when it is `null`: the
  "copied" mark never showed, and the console had an error. They receive the button now.
- The list's "change password" button is a link (`<a href>`, r9: navigation), and the delete button carries the names
  in `data-` attributes, not inside a JavaScript string where a quote broke the call.

**Tested:**
- `PageAssetsTest` (83): the nine pages clean in both languages, and a new rule for every page route: the strict policy
  exactly when nothing is written in the page. Four more faults planted (a MySQL page without it, a page not converted
  with it, a style back in a template, an onclick back in a script), all caught.
- In Chrome on the real panel separated on the VM (`cspmysql`): every page under the strict policy, with no refusal
  and no error; a database made from its page (the names and the password regenerated), its row's link and buttons,
  the description's window, the deletion's preview; the password generated; the primary keys analysed, filtered and
  searched; import and export listing; emptying's button only with the right words (nothing emptied); my.cnf written
  in CodeMirror; the TLS page's hidden parts hidden, the address and the JDBC string shown and hidden, the
  certificate's kind switched, the copy marked; the database deleted at the end with the passkey.
- The tests and flows that found the delete button by its `onclick` find it by its action.
- The whole suite on the VM (65 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  302 by `upgrade-panel.sh`, `cspflows` (28) and `cspmysql` (49), the separation flows (11), stage 6's sign-in (18), the
  18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part frozen (5); the cron page (41), the sign-in
  end to end (32), the separated service test (45).

**Next in stage 2:** the sites (section 7), then Kafka, then the system and the rest, which removes `admin_pages/` and
the transitional pieces.

## 7. Stage 2c in detail (28/11): the sites' pages

**The six pages** live as files and are served with the strict CSP: the virtual hosts (`vhosts`), a new one
(`vhost-add`), its edit page (`vhost-edit`), the files, the sites' backups (`site-backups`) and Cloudflare.
`PanelContent` went from 10,827 to 8,190 lines.
- 35 event attributes became `data-action` and `data-on-change`; Cloudflare's account buttons carry the account's
  number in `data-id`, given back as a number, since the functions compare with `===`.
- 32 style attributes became rules of the page's CSS. The parts the script shows with `style.display = ''` carry the
  `hidden` attribute: the fix's confirmation and nginx's refresh button (virtual hosts), the caching's fields (edit
  page), the unsaved mark (files), Cloudflare's cancel button and token hint. The folder tree's indentation, which
  depends on the depth, is set by the script on the element (`el.style.padding`, which the policy allows), not written
  in the HTML it builds.
- The edit page is drawn from its file in the jar instead of `admin_pages/mod_vhost.html`; the site's data go into its
  HTML only. It carries the site's private TLS key: it is never kept by the browser (`no-store`) and has its charset
  (r15), which it lacked.
- `icona-cloudflare`, a class name in Italian, is `cloudflare-icon` (r26), in the menu and in `panel.css`; the two
  pages with Cloudflare's colour use it instead of a style.

**Tested:**
- `PageAssetsTest` (119): the six pages clean, and the rule on every page route (strict exactly when clean).
- `VhostRoutesTest` opens the edit page of an existing site: 200, its name in it, nothing inline, the strict policy,
  `no-store`, the charset; two faults planted in the handler (no strict policy, no `no-store`), both caught.
- In Chrome on the real panel separated on the VM (`cspsites`), every page under the strict policy with no refusal and
  no error: the virtual hosts' checker, SSL diagnosis and nginx's health in their windows (the refresh button shown
  once hidden); the edit page (no-store, the site's name, the caching's fields shown and hidden, nothing saved); the
  files (a site chosen, a folder opened with its children indented, a file opened, written, the unsaved mark shown,
  closed without saving); the backups listed; Cloudflare's hidden parts and the token shown and hidden.
- The whole suite on the VM (65 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  306 by `upgrade-panel.sh`, `cspflows` (28), `cspmysql` (45), `cspsites` (30), the separation flows (11), stage 6's
  sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part frozen (5); the cron page
  (41), the sign-in end to end (32), the separated service test (45).

## 8. Stage 2d in detail (28/11): Kafka's page

**The page** lives as a file (`pages/kafka.html`, with `assets/pages/kafka.js` and `kafka.css`) and `/kafka` is served
with the strict CSP. `PanelContent` went from 8,190 to 5,905 lines: the page's head, body and script, the uninstall and
migration scripts and the databases' options script are gone from it.
- 56 event attributes, in the HTML and in the HTML the script builds, became `data-action`, `data-on-change` and
  `data-on-input`. Their arguments travel in `data-` attributes: the connector's and the topic's names, the preset's
  index (given back as a number), the phase's connector; `data-with-topics` says whether a connector is deleted with
  its topics, `data-lock` whether the packages are locked or unlocked. The presets' file input is hidden and answers
  with `data-on-change`.
- 32 style attributes became rules of the page's CSS (by id where the inline style had to win) or small classes for
  what the script builds (column widths, scrolled logs, small icons, the bars' heights). The TLS box, shown with
  `box.hidden = false`, carries the `hidden` attribute.
- **Widths that depend on a number** (the snapshot's progress, a connector's and a preset's creation) cannot be a CSS
  rule and cannot be a `style=`: the bars carry `data-width`, and `panel.js` sets the width on the element (CSSOM,
  which the policy allows), at load and whenever the page draws a new bar (a `MutationObserver`), clamped to 0-100%.
  The mechanism is shared: any page can use it.

**Tested:**
- `PageAssetsTest` (161): Kafka's page clean in both languages, `/kafka` strict, and a new check on every page that
  lives as a file: it loads its own script and styles when it has them (a page that did not would do nothing).
- `KafkaStreamTest` reads the page together with its script: every `EventSource` opens `/kafka_sse?job=...`, no
  password in a URL.
- `kafka-browser-test.js` (the page with `/kafka_api` simulated) serves it with the strict policy, as the panel does,
  and fails on any refusal from the browser, in both languages; a new check reads the snapshot's progress bar, as wide
  as its percentage.
- Eight faults planted, all caught: `/kafka` without the strict policy, a `style=` back in the page, an `onclick` and a
  `style=` back in the script, the page without its script (`PageAssetsTest`, `KafkaStreamTest`); in Chrome, `panel.js`
  without the widths, a `style=` back in the script, a `style=` in the page (`kafka-browser-test.js`).
- In Chrome on the real panel separated on the VM (`cspkafka`, 27 checks), where Kafka is not installed: the page under
  the strict policy with no refusal and no error, `no-store` and its charset, the services' state read, every action
  that only reads pressed (status, diagnostics, health, TLS, snapshot, sizing, orphans, topics, connectors, presets,
  the broker's and the memory's settings), the preset's and the full reset's windows opened (the reset's button only
  with the word), and no request that changes the system sent.
- The whole suite on the VM (65 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  310 by `upgrade-panel.sh`, `cspflows` (28), `cspmysql` (45), `cspsites` (30), `cspkafka` (27), the separation flows
  (11), stage 6's sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part frozen
  (5); the cron page (41), the sign-in end to end (32), the separated service test (45).

**Next in stage 2:** the system pages and the rest, which removes `admin_pages/` and the transitional pieces
(`getThemeScript`, `getLogoutScript`, `getWebAuthnScript`). Done in two PRs: 2e-i the system pages (section 9), 2e-ii
the rest.

## 9. Stage 2e-i in detail (28/11): the system pages

**The five pages** live as files and are served with the strict CSP: Home, Updates, Server, Settings and the page of a
refused access (403, drawn by `Access`). `PanelContent` went from 5,905 to 2,745 lines.
- **What they share** is in two files: `system-api.js` (the CSRF token, read once from the page's field, and the calls
  to `/system_api`; loaded by the four) and `system.js` (the system's cards; Updates, Server, Settings). A page names
  them in `{{SCRIPTS:page:system-api.js,system.js}}`: Bootstrap, then the shared files in that order, then its own
  script, which can call what they define as soon as it runs. Server and the 403 page have no script of their own.
- **74 event attributes**, in the HTML and in the HTML the scripts build, became `data-action`; where they carried
  arguments, `data-` attributes: a service and its operation on Home (`data-service`, `data-op`, numbers), a package's
  name, a detail's index, the release's target, a boot environment's name, a MySQL backup's id. The last three were
  written inside a JavaScript string. The addresses' guide built its buttons from code as text (`"addrDo('add-ipv4')"`):
  now from an action and its data (`step`, `goal`, `family`, `ask`).
- **37 style attributes** became classes. The system pages repeat a few, so they are in `panel.css`: `start-hidden`
  (hidden until a script shows the element with `style.display = 'block'`), `pre-wrap`, the logs' maximum heights
  (`mh-200` ... `mh-420`, `mh-22rem`, `mh-24rem`), some widths; Bootstrap's `overflow-auto` and `w-auto`. Two scripts
  assigned a style as text (`pre.style = '...'`): the classes now go in `className`. The update window's bar starts
  from `data-width` (stage 2d).
- **The 403 page** has the strict policy and `no-store`, like the others.
- Gone from `PanelContent` with the pages: their eleven scripts and cards, the Home's second half and the row builder
  that wrote the service buttons' `onclick`.

**Tested:**
- `PageAssetsTest` (247): the five pages clean in both languages, their routes strict, and a new check on every page
  that lives as a file: **every action it names (`data-action`, `data-on-...`, written in its HTML or in the HTML its
  scripts build) is registered by a file it loads**. Found on the way: one of the guide's actions (`addrAddV6`) that the
  conversion had not registered; the check at first missed registrations written `name: name` (database-add,
  database-password), corrected.
- `RolesTest`: the 403 page under the strict policy, `no-store`, nothing inline.
- **The browser tests serve the converted pages with the strict policy** (`tests/strict-policy.js`, eight tests: the
  system scripts, packages, versions and branch, layout, Kafka, the databases' descriptions, emptying a database, SQL
  import) and fail on any refusal; `system-scripts-browser-test.js` also checks that the parts hidden until used are
  hidden.
- Eight faults planted, all caught: `/home` not strict, an `onclick` back in `system.js`, a `style=` back in Updates,
  an action not registered, the 403 page without the policy, Updates without `system.js` (`PageAssetsTest`,
  `RolesTest`); in Chrome, a `style=` built by `system.js`, `panel.css` without `start-hidden`.
- In Chrome on the real panel separated on the VM (`cspsystem`, 34 checks): the four pages under the strict policy
  with nothing inline in what the server sent, `no-store`, no refusal and no error; on Home the versions read again;
  on Updates the system's state, the packages (a detail opened, an update window opened and closed, nothing run), the
  branch, the release's check and steps, the boot environments, MySQL's backups; on Server the restart's preview,
  fail2ban, the automatic start and its preview; on Settings the report, the trusted proxy and the addresses' guide;
  no request that changes the system sent.
- The whole suite on the VM (65 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  313 by `upgrade-panel.sh`, `cspflows` (28; its page not moved yet is now Cron), `cspmysql` (45), `cspsites` (30),
  `cspkafka` (27), `cspsystem` (34), the separation flows (11), stage 6's sign-in (18), the 18 menu pages, stage 5
  (29), stage 3 (19), the pages with the root part frozen (5); the cron page (41), the sign-in end to end (32), the
  separated service test (45).

## 10. Stage 2e-ii in detail (28/11): the last pages, one policy, no admin_pages/

**The last three pages** live as files: Administrators, Cron and PHP's configuration. Every page of the panel now
does, and `PanelContent` keeps one method per page: from 2,745 lines to 238 (15,508 before stage 2).
- **Administrators**: the roles' cards, the "who can do what" table and the roles' choices are still built from the
  real roles and permissions (`AuthStore`), into `{{ROLE_CARDS}}`, `{{ROLE_MATRIX}}` and `{{ROLE_OPTIONS}}` of its
  file: copied into the file they would have stopped following the code.
- **Cron** had nothing inline but its script (it already used listeners): moved as it was.
- **PHP's configuration**: 7 event attributes became `data-action` (an extension's name in `data-ext`, no longer inside
  a JavaScript string); 9 style attributes became classes; the install log, shown with `style.display = ''`, carries
  the `hidden` attribute; OPcache's bar takes its width from `data-width`.

**One policy.** `addSecurityHeaders` sends the strict policy with every answer, and `'unsafe-inline'` is gone from the
code: `SimplePage` lost its per-page switch, `strictPolicy()` is gone. Found on the way: **the site's edit page had only
the policy**, not the other security headers (HSTS, nosniff, `X-Frame-Options`, `Referrer-Policy`), because it never
called `addSecurityHeaders`; it does now. The 403 page for an address fail2ban blocks gets them too.

**No admin_pages/.** The pages are no longer written to `admin_pages/` at every start: nobody read them since stage 2.
`OldPageFiles`, at startup, removes the 17 page files the panel wrote there (the git history has no other name), as
plain files only, never through a link. What else is in the folder stays: in particular `nginx_default/`, which the
console's NGINX + PHP installer put there (an unused web root with a `phpinfo()` file: removed since by
`NginxDefaultRoot`, and the installer no longer makes it). The folder goes only when empty; a second start changes nothing and says nothing. `PanelSeparation` no longer
checks that `admin_pages/index.html` is readable.

**Tested:**
- `PageAssetsTest` (279): the three pages clean in both languages (Administrators as the panel serves it, with its
  roles' table); every answer carries the strict policy; no other policy anywhere in the code (comments aside); the 23
  page routes' pages clean.
- `VhostRoutesTest`: the edit page with HSTS, nosniff, `X-Frame-Options` and `Referrer-Policy`.
- `OldPageFilesTest` (new, 12): the 17 files removed next to `nginx_default/` and another file, which stay with the
  folder; a second start silent; only pages: the folder goes too; a link named like a page stays, and what it points
  to; `admin_pages` itself a link is not entered; the start runs it and nothing writes the pages any more.
- The browser tests serve every page strictly (`strict-policy.js` has no list of pages left out any more); the cron
  test, against the panel's own test server, records the refusals too.
- Eight faults planted, all caught: links followed, the folder removed when not empty, a name missing (`OldPageFiles`
  test); the old policy back, the edit page without the headers, a `style=` in PHP's page, the roles' table not
  filled, the start without the cleanup.
- On the VM, by `upgrade-panel.sh`: the first start removed the 17 files (the one migration line it listed), the
  second said nothing; `admin_pages/` holds only `nginx_default/`, untouched.
- In Chrome on the real panel separated on the VM (`cspfinal`, 16 checks): Cron, Administrators and PHP's
  configuration under the strict policy, nothing inline in what the server sent, `no-store`, no refusal and no error;
  the crontabs drawn; the roles' table with its 8 areas and 4 roles; PHP's seven tabs, php.ini in CodeMirror, OPcache's
  bar as wide as its percentage, the extensions read again, the install log hidden; nothing that changes the system
  sent. `cspflows` now finds the strict policy on Cron, the last page moved.
- `MockKeysTest`: `viewport` (a Playwright option) was found in `src/main/java` only by chance, in the pages'
  `<meta name="viewport">`; with the pages gone it is in the list of the tools' options.
- The whole suite on the VM (66 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  316 by `upgrade-panel.sh`, `cspflows` (28), `cspmysql` (45), `cspsites` (30), `cspkafka` (27), `cspsystem` (34),
  `cspfinal` (16), the separation flows (11), stage 6's sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the
  pages with the root part frozen (5); the cron page (42), the sign-in end to end (32), the separated service test (45).

**Stage 2 is complete.** Next: stage 3, the giant handlers split by action and the shared state to its areas (section
2).

## 11. Stage 3: the plan in detail (28/11, for the owner's go)

**What there is.** `KafkaApi` (4,010 lines) answers 67 actions from one `switch` of 789 lines, then 131 helper methods;
`SystemApi` (3,382) answers 64 from a `switch` of 569 lines, then its helpers (about 2,800 lines). Most cases are a line
that calls a helper; some carry their code inside (up to 44 lines: starting a migration, a TLS certificate from Let's
Encrypt). The helpers are instance methods, but neither class has state of its own: what they share is static (the
jobs, the session cookie's name).

**The groups.**
- `KafkaApi`: the services (status, start, stop, diagnostics, health, repair, logs), maintenance and migration
  (preflight, backup, sizing, snapshot, orphan topics, compression, the upgrade to 4.x, uninstall, restore), topics,
  connectors, presets, the broker's and the memory's settings, the jobs, the MySQL data a connector needs, and **MySQL's
  TLS** (13 actions of the MySQL SSL page, which calls `/kafka_api` for historical reasons: the same permission as its
  page, so no defect; the group goes to `handlers.mysql`, still answered on `/kafka_api`).
- `SystemApi`: packages and updates, MySQL 8.4, the package branch, the panel's release, the report, FreeBSD's
  release and boot environments, the restart, the network (proxy, the panel's port, port 80, addresses), the
  automatic start, fail2ban.

**How.**
- Each action becomes a method of its group, `static JSONObject createTopic(KafkaCall call)`, and the handler keeps
  what is common (session, CSRF, Kafka's turn, the answer) and a table action -> method, as `RootGate` maps routes.
  An unknown action answers as today.
- The helpers move to the group that uses them, as static methods; those used by several groups stay in a common
  class of the area.
- Done by a tool built on javac (`tools/JavaSplit.java`), as stage 1's: it reads the cases and the methods from the
  compiler's tree, copies their text, and changes only what it must: `break` that leaves the switch becomes
  `return response;` (a `break` inside a loop stays), the variables the case uses come from the call at its start,
  a call to a method moved elsewhere gets its class's name.

**How it is proven.** Not "the same bytecode" as stage 1 said: a case is not a method today, and a helper that becomes
static changes its bytecode everywhere (`this` leaves the first slot). Instead:
- the tool checks its own work on the compiled result: each new method's text, without the lines it added and with
  `return response;` back to `break;`, is the case's text character for character; each moved helper's text is the
  same apart from `static` and the qualifiers; and every name in the moved code points to the same declaration as
  before (JavaRename's check);
- the table has exactly the old switch's actions, each to the method made from its case;
- faults planted in the tool's result (a `break` turned into a return inside a loop, an action missing from the table,
  a qualifier to the wrong class) must be caught;
- the suite (Kafka's and the system's tests call these actions through the real handlers), the browser tests, the
  Chrome flows on the real panel.

**In four PRs**: 3a `KafkaApi`, 3b `SystemApi`, 3c `KafkaEventStream` (1,261) and `PhpConfigApi` (1,063), 3d what
stage 1 left public in `SSLWebServer` (the job registries `kafkaJobs`, `importJobs`, `exportJobs`, `lePendingData`,
`lePendingProcesses` to their areas, the MySQL client certificate's paths to MySQL's, `getUserAgent`, `jsonError` and
the request helpers to small classes of their own). Nothing the panel does changes.

## 12. Stage 3a in detail (28/11): `KafkaApi`'s actions by group

**The tool.** `tools/JavaSplit.java`, built on javac like `JavaMove`, does what section 11 says, from a spec
(`tools/splits/2026-11-28-kafka-api.txt`: the handler, its method, the answer's variable, the names of the call and of
an action, the groups with their actions and a line on each). It plans first and refuses what it cannot copy as it is:
a case that falls into the next one with code of its own, a `return` or a labelled `break` in a case, a variable of
another case, a case that assigns a variable it receives, a member used by a group that cannot become static (it
overrides, or uses `this`). Then it writes, then it checks what it wrote, analysed again (or alone: `check`, against
a copy of the sources from before).

**What it found and did.**
- 67 actions in 66 cases ("start" falls into "stop", one method for both); the default stays where the switch was.
- `KafkaApi` keeps the request (session, CSRF, Kafka's turn, the answer) and the table: from 4,010 lines to 768.
- The groups: `KafkaServices` (9 actions), `KafkaMaintenance` (16), `KafkaTopics` (4), `KafkaConnectors` (12),
  `KafkaPresets` (5), `KafkaSettings` (4), `KafkaJobs` (4), and in `handlers.mysql` `MysqlTlsActions` (13). Of the
  handler's 110 members, 76 went to the one group that uses them; 17 used by several groups (the logger, running a
  command, checking a service's port, the names' checks...) or also from outside stay, now static; the rest are the
  handler's own (the request, the answer, the session).
- `KafkaCall` carries the method's variables the cases used, **the answer object included**: an action fills the
  object the handler made, so when one fails half way the handler's catch adds its error to what it had written, as
  it did with the switch. (Two cases replace the answer and then still do something: a block's end and a `finally`
  that frees a turn; nothing there can fail.)
- `MysqlTlsActions` lives in another package: two paths of `KafkaEventStream` (the Debezium keystores) became public,
  and the tool lists them.

**How the tool was itself proven.** Its check passed on the split: it compiles; the table's 67 actions each to the
method made from its case; the 66 methods and the 110 members the same text line by line and every name the same
declaration; the other 233 files the same. Then seven faults planted in what it wrote, each caught: a loop's `break`
turned into a `return`, an action missing from the table, a statement dropped from a moved method, a call that now
reaches another method with the same name (the text the same once the class names are left out: caught by the
names), a text changed in a case, the default changed, and a loop's `break` inside an action turned into
`return response;` (a case written for it, since none of the real actions has a loop with a break): this last one
showed that the check read every `return response;` back as a `break` and would have let it pass; it now does so only
where a break could have left the switch.

**Tested:**
- `KafkaFollowupsTest` and `KafkaOperationTest` read the whole package (the stream last). `KafkaOperationTest`: the
  actions that take Kafka's turn are exactly those that change it, and the route's permissions name only actions of
  the table (a misspelt one planted, caught).
- The whole suite on the VM (67 classes), the 52 generated pages, the nine browser tests of the pages; in Chrome, build
  324 by `upgrade-panel.sh`, `cspflows` (28), `cspmysql` (45, whose TLS page calls the 13 actions now in
  `MysqlTlsActions`), `cspsites` (30), `cspkafka` (27), `cspsystem` (34), `cspfinal` (16), the separation flows (11),
  stage 6's sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part frozen (5); the
  cron page (42), the sign-in end to end (32), the separated service test (45).
- `tests/separation-service-test.sh` read its classes from `/root/sp/classes` without saying so: a cleanup of the VM's
  old files removed that folder and its run failed 4 checks. It now takes `CLASSES=` and stops at once without them.

## 13. Stage 3b in detail (28/11): `SystemApi`'s actions by group

**Before the split, one fix by hand.** The tool refuses a handler's instance state, and `SystemApi` had one field:
why the read of the protected packages did not answer, written by `lockedUpdates()` and read just after it. Routes
builds each handler once and every request reaches that one object, from several threads: two requests could read
each other's reason. `lockedUpdates()` now returns the list and its reason together (a record), and the
maintenance's plan carries the reason to its preview. The same answers.

**What the tool learned.**
- A handler's nested static type (that record) is a member like the others: it goes to the one group that uses it,
  or stays; code elsewhere names it with its class in front. An inner class (not static) is refused.
- `this::method` to a method that is or becomes static becomes the class's name; `Handler::method` names the class
  where the method lives now; through anything else, to a member that moves, it is refused.
- **Doc comments.** The first split passed the tool's check but not the build: a moved comment said
  `{@link #out(String)}`, and `out` stays in the handler. The tool now compiles with doclint as the build does
  (`-Xdoclint:reference/private`), so a reference that names nothing fails its check; it writes a reference with the
  class where the member lives when the comment goes to another class (the full name from another package), refuses
  a comment of another file that names a member which moves, and its check compares what every reference names.
- **Nothing else.** The check also says that the handler and its groups hold nothing but the members of before, the
  actions' methods, the table and the groups' private constructors.
- Run again on the tree before stage 3a, the tool writes `KafkaApi`'s split exactly as it was merged.

**What it found and did** (`tools/splits/2026-11-28-system-api.txt`).
- 64 actions in 64 cases; the default stays where the switch was. `SystemApi` keeps the request (session, CSRF, the
  answer) and the table: from 3,384 lines to 535.
- The groups: `SystemPackages` (12 actions: the packages, their locks, the updates and their jobs, the versions;
  1,365 lines), `SystemMysql84` (7: my.cnf and the move to MySQL 8.4; 1,316), `SystemBranch` (3), `SystemRelease` (3),
  `SystemReport` (6), `SystemFreebsd` (13: the system's summary, patches, the release jump, boot environments),
  `SystemServer` (11: restart, rc.d, fail2ban), `SystemNetwork` (9: the trusted proxy, the panel's port, port 80, the
  addresses, the family). The last five only call the `system` package's classes, so they took no helper; the
  branch took one (the change's job).
- Of the handler's 85 members, 57 went to the one group that uses them; 20 used by groups stay, now static where they
  were not (11 used by several groups: the logger, the jobs, running a command and reading its output, the package
  names' check, the services' list, my.cnf's path, its 8.4 rules and their checks; 9 also used by the code
  that stays); the rest are the handler's own.
- The answer (`resp`) had no value before the switch, so it is not carried: each action makes its own, as each case
  did.

**Found by a new test.** `HandlerStateTest` builds every route's handler as the server does and wants every
instance field final. Besides `SystemApi`'s (fixed above) it found `UpdateVhost` keeping the path of the site's file
it was changing in a field: two sites changed at the same time could each be written into the other's file. The path
now comes from the request's domain where it is used; `ListVhosts` and `Stats` read the sites' folder from
`VirtualHost.VHOSTS` instead of a field. Not in this test: the static `COOKIE_NAME` that about twenty handlers write
on every request. They all write the same value (the panel's cookie prefix), so nothing is mixed up; reading the
session from the request goes to a shared helper in stage 3d, with the other request helpers.

**How the tool was proven this time.** Its check passed on the split (64 actions, 64 cases, 85 members, the other 243
files the same). Faults planted in what it wrote, each caught: a method added to a group, a field added to the handler,
a doc reference turned to another method with the same text (a method of that name planted in the group), a word
changed in a moved comment; the first output, with its broken reference, now fails the check. Controls: the reference
written with the handler's full name passes; a comment of another file naming a member that moves is refused.

**Tested:**
- `HandlerStateTest` on this build (96 routes, 67 handler classes); a field planted in `SystemApi`'s built jar: caught.
- The whole suite on the VM (68 classes), the 52 generated pages, the nine browser tests of the pages (among them the
  system pages' `system-scripts`, `packages` and `versions-branch`, which call these actions); the real files and pf's
  rules the same before and after.
- In Chrome, build 334 by `upgrade-panel.sh`: `cspflows` (28), `cspmysql` (45), `cspsites` (30), `cspkafka` (27),
  `cspsystem` (34, the Home, Updates, Server and Settings pages calling `/system_api`), `cspfinal` (16), the separation
  flows (11), stage 6's sign-in (18), the 18 menu pages, stage 5 (29), stage 3 (19), the pages with the root part
  frozen (5); the cron page (42), the sign-in end to end (32), the separated service test (45).

## 14. Stage 3c in detail (28/11): `PhpConfigApi` and `KafkaEventStream` by what their members do

**Why another way.** Section 11 planned the actions of each handler as methods of groups. These two are not like
`KafkaApi` and `SystemApi`: `PhpConfigApi` answers 25 actions from two switches whose cases are a line or two that call
a helper (one, the extension's installation, is 40 lines), and `KafkaEventStream` has a switch of three. Their weight
is in the helpers: about 750 lines in the first, 1,000 in the second. So the switches stay, and the helpers go to
classes by what they handle, with the same rule as before for what goes along.

**What the tool learned: mode members.** A spec with `mode members` names, for each group, the handler's members it
takes (all of a name's overloads); the members only they use go along, the others stay (the same rule as for the
cases). Code that stays names a moved member with its new class. Another file that used a moved member through the
handler names its new class as it named the handler: a simple name, with the new class's import in place of the
handler's once nothing else there uses the handler, or in full; reached any other way it is refused. The check
compares such a file without the split classes' names in front and its imports of them, every name to the same
declaration. The check also leaves out the trees javac writes itself (an implicit lambda parameter's type, which has
no end in the text): the first run stopped on one.

**What it found and did.**
- `PhpConfigApi` (`tools/splits/2026-11-28-php-config-api.txt`): from 1,063 lines to 338, the request (session, CSRF,
  the GET and POST actions) and the logger, used by all the groups. The groups: `PhpIni` (php.ini read, its quick
  parameters, checked and saved; 246 lines), `PhpFpm` (the version, the service's state, restart and reload, the pool;
  174), `PhpExtensions` (those loaded, those the panel installs, the installation and its jobs; 183), `PhpOpcache`
  (79), `PhpErrorLog` (54), `PhpBackups` (117). 42 members, the other files unchanged.
- `KafkaEventStream` (`tools/splits/2026-11-28-kafka-event-stream.txt`): from 1,261 lines to 253, the stream (the
  offer, the request, Kafka's turn, the events) and what several groups share (the logger, Kafka's address, an event
  written, a command's output). The groups: `DebeziumTls` (Debezium's certificate, keystore and truststore, the
  connectors moved to them at startup; 178), `ConnectorMysql` (the MySQL side: the root connection over TLS, the
  source's requirements, the tables with a primary key; 196), `ConnectorCreation` (a connector created step by step
  over the stream, the snapshot followed; 561), `KafkaFullCleanup` (Kafka's full reset; 151). 36 members; `Main` now
  starts `DebeziumTls.migrateTlsAtBoot()` and the MySQL SSL page reads `DebeziumTls`'s keystore paths, each importing
  `DebeziumTls` instead of `KafkaEventStream`.
- Run again on the trees before stages 3a and 3b, the tool writes their splits exactly as merged.

**How the tool was proven this time.** Both checks passed (ALL OK). Faults planted in what it wrote, each caught: a
statement added in `Main` next to the renamed call, the keystore's path swapped for the truststore's in the MySQL SSL
page, the stream's call turned to a method with the same name planted in another group, a statement dropped from a
moved method, a member moved to the wrong group (its callers changed to match), and in `PhpConfigApi` a call turned to
a twin planted in another group. Controls: the output as written passes, and so does `Main` naming `DebeziumTls` in
full.

**Tested:**
- `KafkaFollowupsTest` and `KafkaOperationTest` looked for four declarations with their modifiers and for the reset's
  call without its class: they now look for the declarations without modifiers and for
  `KafkaFullCleanup.runFullCleanupWithSSE`. With the MySQL check before the tables changed, a remote MySQL without TLS
  required and the reset inside the handlers' lock planted, they fail those three checks.
- The whole suite on the VM (68 classes), the 52 generated pages, the nine browser tests of the pages; the real files
  and pf's rules the same before and after.
- In Chrome, build 340 by `upgrade-panel.sh` (the same sources as the branch's end, which changed tests only):
  `cspflows` (28), `cspmysql` (45, the TLS page reading `DebeziumTls`'s paths), `cspsites` (30), `cspkafka` (27),
  `cspsystem` (34), `cspfinal` (16, every tab of the PHP page), the separation flows (11), stage 6's sign-in (18), the
  18 menu pages, stage 5 (29, php.ini saved through the page and put back), stage 3 (19), the pages with the root part
  frozen (5); the cron page (42), the sign-in end to end (32), the separated service test (45). Kafka is not installed
  on the VM: the stream itself runs in `KafkaStreamTest` (the offer, the request, the session) and the creation and
  the reset only through the tool's check.

**Left for 3d.** `KafkaEventStream` reads the session cookie by a prefix of its name when the panel's configuration
has none, and writes the name it found into its static `COOKIE_NAME`; the session is checked all the same, but the
cookie's reading belongs to the shared request helper planned there, with the other handlers' `COOKIE_NAME`.

## 15. Stage 3d in detail (28/11): what stage 1 left public in `SSLWebServer`

`SSLWebServer` goes from 965 lines to 556: what is left is the server itself (the routes, the forwarding to the root
part, the lock of the handlers, the TLS context).

**Before the split, by hand.** The restart lock's watches on the Kafka and SQL jobs (`RunningWork`, added on 28/11)
were a static block of `SSLWebServer`. They moved to the
handlers that start the jobs (`KafkaApi`, `SqlImportStart`, `SqlExportStart`, built when the server starts): they
belong there, and `tools/JavaSplit.java` splits a class without static blocks.

**The job registries and MySQL's TLS files** (`tools/splits/2026-11-28-ssl-web-server.txt`, mode members):
`handlers.sql.SqlJobs` (the import and export folders next to the jar, their jobs), `handlers.mysql.MysqlTlsFiles` (the
certificates' folder, the client certificate's paths, how long the panel's certificates last, the Let's Encrypt
challenges waiting), `handlers.kafka.KafkaJobRegistry` (the background Kafka jobs). The check: 68 of 68 members where
the plan says with the same text and names, the 16 files that use them the same apart from the class's name, the other
256 the same.

**The request helpers** (`tools/splits/2026-11-28-ssl-web-server-requests.txt`), to small classes in the same package:
`RequestOrigin` (the address that connected, the visitor's behind Cloudflare, the user agent), `HostCheck` (the Host
header), `Responses` (the security headers with the strict policy, a JSON error). The check: 53 of 53 members, the 64
files that use them, the other 211 the same. In both splits the new files' imports were tidied by hand and the check
passed again; the imports the first split left unused went in a commit of their own, applied to the tree the second
check compared against.

**The session cookie, read once** (`SessionCookie`). This is not a move: 39 copies of the reading in the handlers, in
ten versions, most reading the cookie's name from the database at each request into a static `COOKIE_NAME` shared by
every request (27 handlers), and three more helpers (`PageRenderer.sessionIdOf`, `AuthHandlers.sessionId`,
`ExchangeHelpers.cookie`), each splitting the header its own way: a handler could read another cookie than the one the
access check had accepted, and the Kafka stream took any cookie whose name began with the panel's. All of them now read
it with `SessionCookie.token`, the way the access check did (the name from `WebConfig`, its default without one, each
pair split at its first "="). The 39 files were changed by a script that removed exactly the forms listed (the database
block, the field, the method) and refused to finish if anything named `COOKIE_NAME` was left; the Kafka stream and the
three helpers by hand; two readers nobody called removed.

**Proven:**
- `SessionCookieTest` (new): the reading (spaces, a name that begins like another, two headers, a value with "="), the
  configured name and its default, and in the sources no copy left, the name read from the database only by `WebConfig`.
- `HandlerStateTest`: no route's handler has a static field the requests write (final or volatile only); it would have
  found the 27 `COOKIE_NAME`.
- Six faults planted, each caught.
- The suite, the generated pages and their browser tests, and the Chrome flows on the real panel: every handler
  answered with the session the access check accepted.

## 16. Stage 4 in detail (30/11): the other classes above 1,000 lines

**What there is** (30/11, after the root reduction): `SystemUpgrade` 1,874 lines, `dataBaseManager` 1,523, `SystemPackages`
1,365, `Main` 1,340, `SystemMysql84` 1,326, `KafkaMaintenance` 1,234, `CronManagement` 1,231, `PeriodicReport` 1,102,
`MysqlTlsActions` 1,011. All but two hold only static members: `PeriodicReport` keeps its scheduler, `dataBaseManager`
its connections and which tables are its own (ROOT-REDUCTION.md).

**How.** With `tools/JavaSplit.java` in its members mode (section 14), run on the VM on a copy, as for stage 3: each
group names the members it takes, their private helpers follow, the code that stays and the other files name a moved
member with its new class; the tool's check, then the suite and the flows. New for stage 4: a static initializer stays
where it is, and the tool refuses to split when it uses a member of the class (a member it uses could move away);
the spec names the stage its new files mention (`stage 4`).

**4a, `Main` by part (#138, done).** Main held the start of every part. Now:
- `WorkPartMain`: the work part's process (`--work-part`);
- `WebPartMain`: the web part's process (`--web-part`);
- `ConsoleCommands`: what the server's terminal does without the web (the one-time access code, the address family,
  the panel's port, the console's language, the emergency access, MySQL's root password from the menu);
- `RootPartStart`: the root part's start (the database and the repairs of every start, the work part and the web part
  started, the web server);
- `Main` keeps the shared state (`dbManager`, `sessionsManager`), the scripts the menu runs, `main()` and its menu:
  1,340 lines to 594.

The tests that read the start's steps in `Main.java` read `RootPartStart.java`; the one that reads the attempts of the
separation by reflection reads them there.

**4b, `SystemUpgrade` by what each part does (#139, done).** FreeBSD's upgrades, 1,874 lines, in six classes of
`system` (spec `tools/splits/2026-11-30-system-upgrade.txt`):
- `FreebsdRelease` (592): the versions there are, the checks before a release upgrade, whether it is published, the
  steps a person does on the console, the check after;
- `FreebsdPreparation` (155): the preparation before those steps;
- `FreebsdPatches` (307): the patches of the same release, previewed and applied;
- `ServerReboot` (198): the restart, scheduled, refused and why, cancelled;
- `BootEnvironments` (149): the ways back, listed and deleted;
- `VersionJump` (493): the guided continuation, its state across restarts, the old libraries;
- `SystemUpgrade` (85) keeps what they share: the job's log, a step of it, the services' list, the copies' folder.

The tool's check passed (52 of 52 members; 5 files that use a moved member the same apart from its class; the 319
others the same). It learned one thing: the check's view of a file counts the same edit twice as one, since an
anonymous class's type is in the compiler's tree twice at the same place (`new SystemUpgrade.JobLog() {...}` in
`SystemFreebsd`); two different edits there still stop it. Proven with the tool's regression: stage 3c's split, run
again on its own base with this tool, gives the same files byte for byte.

**4c, the System page's packages and MySQL 8.4 (#140, done).** Two of stage 3b's groups, split again by what each
part does (specs `tools/splits/2026-11-30-system-packages.txt` and `...-system-mysql84.txt`), in `handlers.system`:
- `SystemPackages` 1,365 -> 301 lines, keeping the packages' overview, their locks and the leftovers: `PackageUpdates`
  (358, the updates, the advice for a big jump, the locked ones held back, the job), `PackageMaintenance` (328, the
  guided maintenance, its signed plan and its job), `PackageUpgrade` (389, one package on its own), `SystemVersions`
  (57, the versions the pages show);
- `SystemMysql84` 1,326 -> 89 lines, keeping where mysqld, its data and its log are and a query: `Mysql84Config` (335,
  my.cnf for 8.4), `Mysql84Preflight` (253, the checks before), `Mysql84Upgrade` (416, the move in a job),
  `Mysql84Backups` (300, the copies and the way back to 8.0).

The tool's checks passed (42 of 42 and 36 of 36 members; `SystemApi`'s table the same apart from the classes' names;
the other files the same).

**4d, Kafka's maintenance (#143, done).** Stage 3a's `KafkaMaintenance` (1,234 lines), split by what each part does
(spec `tools/splits/2026-11-30-kafka-maintenance.txt`), in `handlers.kafka`. It keeps 47 lines: where the move's
backups are and the latest of them, the installation script, a number read from a command. Out of it:
- `KafkaSnapshots` (282): the snapshot's progress and each connector's phase, both kept a while; the orphan topics;
- `KafkaMigrationChecks` (250): the checks before the move to KRaft and after it, the disk the new snapshot needs;
- `KafkaMigration` (318): the move, with the connectors' backup, the packages' lock, Connect's compression and the
  connectors put back;
- `KafkaUpgrade` (182): the upgrade to Kafka 4;
- `KafkaRemoval` (252): the full reset in a job and the uninstall.

The tool's checks passed (52 of 52 members; `KafkaApi`'s table and `KafkaInputsTest` the same apart from the classes'
names; the other files the same). By hand: the handler's description and the comments that had drifted from their
members; two tests that read the sources by file now read the new files (`WorkPartTest` the snapshots and every part,
`RootEscapesTest` the full reset), each proven red with a fault planted in the new classes.

**4e, MySQL's TLS by certificate (#144, done).** Stage 3a's `MysqlTlsActions` (1,011 lines), split by the certificate
each part deals with (spec `tools/splits/2026-11-30-mysql-tls.txt`), in `handlers.mysql`. It keeps 256 lines: the
configuration and its options, what writes it to my.cnf and to the users, a certificate's expiry and its check against
the CA. Out of it: `MysqlTlsServerCert` (self-signed or imported), `MysqlTlsLetsEncrypt` (with a DNS record, in a
job), `MysqlTlsClientCert` (made, its rights, downloaded, described), `MysqlTlsDiagnostics`.

The handler had a static initializer, and the tool learned two things from it:
- **What a static initializer uses stays with it, and a group may not name it.** Until now any use stopped the split;
  `leJobs` stayed, and a spec naming it is refused.
- **The report notes a static initializer when members move.** It runs when the handler is first used, which a moved
  member no longer does, and the check cannot see what that changes. Here it did change something: the initializer
  registered the restart's watchers on the Let's Encrypt jobs and on the certbots waiting for their DNS record.
  - The certbots are put in their map by `MysqlTlsLetsEncrypt`, so its first action could start one before
    `MysqlTlsActions` had ever been used, and the restart would not have waited for it.
  - By hand, the jobs, the challenges' state and both watchers went to `MysqlTlsLetsEncrypt`, which every Let's
    Encrypt action initializes.
  - The same rule moved the Kafka jobs' watcher from `KafkaApi` to `KafkaJobRegistry`, with its map. There it held
    only because every job came through KafkaApi's table.
- **`RestartLockTest` checks the rule in all the sources.** A watcher registered by a static initializer watches its
  own class's field, or one that only its own file fills. It also checks it running: with only the Let's Encrypt
  class initialized, a waiting certbot makes the restart wait. Both checks are red with the watcher where the tool
  had left it.

The tool's checks passed (32 of 32 members; `KafkaApi`'s table the same apart from the classes' names; the other files
the same). Its regression: stages 3c, 4c and 4d, done again with it on their own bases, give the same files.
By hand, besides the watchers: the handler's description and unused imports, and `RootEscapesTest`'s TLS check
reading every part (its eight guards of the certificates' folder are in four files now).

**4f, the Cron page with its locks kept (#145, done).** `CronManagement` (1,231 lines) has 15 `static synchronized`
methods. They exclude each other on the class's monitor, so one crontab change at a time. Moved to a group's class,
each would lock that class instead: two changes in different classes could overlap. The split's check compares texts
without their modifiers and would not have seen it.

The tool learned it, in two steps (first commit):
- **The split refuses** to move a synchronized method, or to make one static, and says to make the lock explicit
  first. Proven: the cron spec on the class as it was is refused, and nothing is written.
- **The new lock mode:** `java tools/JavaSplit.java lock <classpath> <class>` turns `static synchronized T m() { body }`
  into `static T m() { synchronized (C.class) { body } }`. That is the same monitor by the language's definition
  (JLS 8.4.3.6), and the block names the class wherever the method goes. Its own check:
  - it compiles;
  - each such method is static, not synchronized, and holds one statement synchronized on C.class, the same class;
  - its body is the old one, four spaces further right;
  - the rest of the file is the same, and no other file changed.
  - Proven red with three faults planted in the tool: a lock on another class, the body not moved, the modifier kept.

Then the split (spec `tools/splits/2026-11-30-cron.txt`), in `system`: 83 of 83 members; the four files that use a
moved member the same apart from the classes' names; the other files the same.
- `CronManagement` keeps 488 lines: the crontabs listed and read, the users and the read-only ones, the system as the
  page sees it (`OsAccess`), and the runs under way with the static initializer that makes the restart wait for them
  (`runs` is its own field, as 4e's rule wants).
- `CronEdits` (270): a job saved, switched, deleted, the variables, the whole text.
- `CronMoves` (215): jobs moved to their site's user, and the old off marks at every start.
- `CronVersions` (139): the copies, and the version a text is (the spec names `version`, and the digest of a text
  shares the action's name).
- `CronHistory` (86): what cron ran, from its log.
- `CronRuns` (205): "run now".

By hand:
- the handler's description, which says the operations hold its monitor wherever they live, and its unused imports;
- `RootEscapesTest` reads "run now" in `CronRuns`;
- `CronManagementTest` checks the locks running: while another thread holds CronManagement's monitor, one operation of
  each class waits for it (about 600 ms each). With `CronVersions.versions` planted on its own class's monitor, it did
  not wait (16 ms): red.

**4g, the report between what it gathers and how it writes it.** `PeriodicReport` (1,102 lines, the report by email)
keeps an instance of its own, the scheduler, so only its static members move. Opened, the seam was already in the file:
two sections, "the data" and "the text", that only call each other through the gathered JSON (spec
`tools/splits/2026-11-30-periodic-report.txt`), in `system`:
- `PeriodicReport` keeps 470 lines: the scheduler, the settings and the SMTP's, the schedule (`slot`, `isTime`), the
  preview and the send, one at a time with its lock, and the date formats both parts use;
- `ReportData` (414): what there is to do, each failed measurement as something that could not be checked, the
  panel's certificate, the support table's dates, Cloudflare's lists, the catalog's and the vulnerabilities' age;
- `ReportText` (261): the email written from it, in lines of a fixed width. Replaced on 21/12/2026 by `ReportMail`, the email made like DaemoxCP Mail's (REPORT-LIKE-MAIL.md).

First, by hand, one declaration of four constants became four lines: the tool reads one member per line, and stopped
("code after SUCCEEDED on its line"). The tool's check passed (47 of 47 members; the two tests that use a moved member
the same apart from its class's name; the 360 other files the same). By hand: the sections' titles in the new
classes, five imports no longer used, and the class's description naming its parts. The report's preview and status
from the real panel, with main's jar and with this one from the same state, are the same apart from the boot
environment the installation itself made.

**4h, the panel's database with names in Java's form.** `dataBaseManager` cannot be split this way (it has state of its
own: its connections and which tables are its own). What it needed was its name: a class in camelCase, next to one
called `database`, in a package called `sqli`, which reads as SQL injection. Now `org.daemoxcp.web.db.DatabaseManager`
and `org.daemoxcp.web.db.Database`, with the test of that package (`SettingsMigrationTest`).

The rename tool needed no extension after all: its `package` mode moves a package and its files, and its `type:`
selector already renames a top-level type with its file. Two passes on the VM, each with its check: every one of the
225,818 occurrences of every name points to the same declaration as before (141 pieces of the package's name became
141 of the new one; 143 occurrences of the two types in 40 files). Then the proof on the bytecode
(`tools/SameBytecode.java`, the move's map and the types' map): 596 classes compiled before and after, the same code
instruction by instruction, 4 under a new name, no access widened.

The package is `db`, not `database`: `.gitignore` keeps any folder called `database/` out of git (the panel's own data
is in one, next to the jar), and the new package's folder would have been left out without a word: git saw the old
files deleted and no new ones. Keeping that rule as it is matters more than the package's name.

By hand, what the compiler does not see: the comments that named the old classes, and three tests that read the
sources by their path (`AuthDatabaseTest` read `sqli/dataBaseManager.java`, `SessionCookieTest` left out
`org/daemoxcp/web/sqli/`). Measured with the old paths: `AuthDatabaseTest` fails (the file is not there),
`SessionCookieTest` passes but checks the database's files it means to leave out (they happen to pass it). The members keep their names (`get_connection`, `database_`...): renaming them is a change of its
own, with the same tool, when it is worth it.

