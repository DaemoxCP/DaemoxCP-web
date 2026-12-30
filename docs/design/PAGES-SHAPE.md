# DaemoxCP Web: one shape for every page's API (plan)

6 December 2026. **Status: done.** Done: the file manager (SITES-OUT-OF-ROOT.md stage 6d), the SQL import and export
pages (section 3), the databases' pages (section 4), the MySQL settings page (section 5), the theme (section 6), Kafka's
page (section 7), the MySQL TLS page (section 8), the Home (section 9), the Cloudflare accounts' page (section 10), the
Cron page (section 11), the system API (section 12), the PHP page (section 13), the logout (section 14), the sign-in,
the Account page, the administrators and the language (section 15), the profiles of rule r4 (section 16), the
sites' pages (section 17), the exceptions' texts and the console's forms (section 18). Every page's API is in the
shape.

## 1. Why

The security review of 01/12/2026 and the stage 6d work found the same defects again and again, each page with its own
copy of the same few lines:

- another method refused with an English text (`{"error":"Method not allowed"}`) and without the `Allow` header the
  HTTP standard asks for (RFC 9110, 15.5.6);
- the request's body read whole, whatever its size, before anything looked at it (a page that needs a name read 2 GB
  if it was sent 2 GB);
- the session's CSRF token taken from the body, so the body had to be read and parsed before the token was checked;
- an exception's text sent to the page (`"error":"" + e.getMessage() + ""`): a path, a class name, an SQL state, and,
  written inside a JSON string by hand, a quote in it broke the answer (rule r19);
- files given by their whole path, links in a folder listed and followed;
- changes with no line in the audit log.

A shared shape removes the copies: each page says only what is its own.

## 2. The shape

`webserver/ExchangeHelpers.java`:

| Helper | What it does |
|---|---|
| `serve(ex, log, page, methods...)` | Security headers; a Host that is not the panel's: closed, no answer (HostCheck); no valid session: 401; another method: 405 with `Allow`, in the panel's language; then the page. An exception the page did not answer: logged with its stack, the page gets 500 "internal error", never its text. |
| `csrf(ex, session)` | The `X-CSRF-Token` header, compared in constant time (r14); 403 otherwise. Never a token in the body. |
| `request(ex, maxBytes)` | The body as JSON, read up to its bound: 413 beyond it, 400 when it is not JSON. |
| `fail(ex, status, key)` / `failText(ex, status, text)` | `{"success":false,"error":...}`, JSON with its charset, never kept. |
| `failure(e)` | What failed said by its kind ("It did not succeed (IOException): the panel's log has the details."), for a job's state. |
| `audit(ex, session, action, detail)` | The audit line with the session's administrator and the request's address. In the work part it goes to root (WorkOps `audit`), which writes it with the request's own administrator and address and accepts only the lines of the request's route (`WorkOps.AUDIT_LINES`); a request that may only read writes only a reading's line (`AUDIT_READ_LINES`). |

`handlers/vhost/SiteApi.java` delegates to the same helpers (the sites' pages kept their own names for them).

## 3. The SQL import and export pages (done, 06/12/2026)

All of them in the shape above, in the work part as before (ROOT-REDUCTION.md stage 5):

| Route | What changed |
|---|---|
| `/api/sql/databases` (GET) | Another method 405 with `Allow`; no exception's text. |
| `/api/sql/files`, `/api/sql/export/files` (GET) | Files by their names (no path); a link, a folder, a name that is not a file's (SafeNames.fileName) not listed; the folder no longer made when missing (it was made open to everyone). |
| `/api/sql/import/prerequisites` (GET) | The folder looked at without following a link. |
| `/api/sql/import/status`, `/api/sql/export/status` (GET) | A `jobId` that is not a job's identifier (a UUID): 400; unknown: 404. A job's file by its name. The export's console bounded to 500 lines. Finished jobs forgotten after a day, at most 50 kept (they stayed, with their whole console, until the panel stopped). |
| `/api/sql/export/start` (POST) | Token in the header; body bound 4 KiB; the database by its name, only one of the panel's list (as before); a second export writing the same file (same database, same minute): 409; line `SQL_EXPORT_STARTED`; a failure said by its kind. The job's end time written before its state. |
| `/api/sql/export/download` (GET) | The file by its name, never a link, its size from the file opened; a dump still being written: 409; `Content-Disposition` only with a file name; line `SQL_EXPORT_DOWNLOADED` with the bytes. It followed links and served any method. |
| `/api/sql/export/delete` (POST) | Token in the header; body bound 4 KiB; the file by its name, never a link; a dump still being written: 409; line `SQL_EXPORT_DELETED`. |
| `/api/sql/import/start` (POST) | Token in the header; body bound 4 KiB; the file by its name only (it came as a whole path); MySQL's refusal said by its error code (`ERROR 1045 (28000)`), its text in the log; the check that the user gets in stopped after 15 seconds even when mysql hangs (the output was read to its end before the wait); the copy without DEFINERs read and written as ISO-8859-1, so a BLOB dumped raw stays byte for byte (read as UTF-8, a byte that was not UTF-8 became U+FFFD), each clause counted once, and the copy removed when the import ends (it stayed in the temporary folder, as big as the dump, until the panel stopped); line `SQL_IMPORT_STARTED`. |
| `/api/sql/import/cancel` (POST) | Token in the header; body bound 1 KiB; the job's identifier checked; the job marked cancelled before mysql is stopped, so mysql's exit can no longer turn "cancelled" into "error"; not running: 409; line `SQL_IMPORT_CANCELLED`. |

The pages' scripts (`sql-import.js`, `sql-export.js`) send the token in the `X-CSRF-Token` header and the import's
file by its name.

**Open question for the owner**: `/api/sql/export/download` and `/api/sql/export/delete` are used by no page (the export
page lists the dumps but has no button for them). They are now safe; either the page gets the two buttons (the deletion
with a confirmation), or the two routes go.

Tests: `tests/org/daemoxcp/web/handlers/sql/SqlPagesTest.java` (every route above, with mysqldump replaced and a real
session), `StoredNamesTest` (the import's stored names and folder), `WorkOpsTest` (the lines only from their own route,
written by root with the request's administrator and address), `SqlImportConsoleTest`.

## 4. The databases' pages (done, 06/12/2026)

Measured before: none of the five pages that change a database wrote a line in the audit log (rule r22); the token came
in the body; a description with spaces at its ends was trimmed (rule r4: refused, never cleaned); the deletion and the
emptying put MySQL's words into the page, a path among them (rule r19).

| Route | What changed |
|---|---|
| `/get_mysql_user_db_list` (GET) | Security headers, no-store and charset (it had none); another method 405 with `Allow`; no session 401 instead of a redirect. |
| `/insert_mysql_user_db` (POST) | Token in the header; body bound 4 KiB; the switch `remote` true, false or absent ("yes" refused); line `MYSQL_DB_CREATED` (database, user, host). |
| `/change_mysql_user` (POST) | Token in the header; body bound 2 KiB; a pair not in the panel's list 404; no connection to MySQL said as such (it was a 500 with no text); line `MYSQL_PASSWORD_CHANGED` (never the password). |
| `/mysql_user_password` (POST) | Since 29/12/2026: the password of one user, for the databases list; confirmed first (`confirmingEvery`); compared with MySQL's hash, an old copy 409 and not shown; line `MYSQL_PASSWORD_REVEALED` (never the password), without which none is given. |
| `/update_mysql_description` (POST) | Token in the header; body bound 2 KiB; spaces at the ends refused; a pair not in the list 404 (it was "error updating"); line `MYSQL_DESCRIPTION_CHANGED`. |
| `/api/truncate_database` (POST) | Token in the header; body bound 2 KiB; a failed drop said by MySQL's error number and SQLSTATE; line `MYSQL_DB_EMPTIED` (how many went, whether all did), only when MySQL was asked. |
| `/delete_mysql_user` (GET, POST) | Token in the header (no answer carries it any more); refusals as `error`; MySQL's failures by number and SQLSTATE, the list's (SQLite) by kind; line `MYSQL_DB_DELETION_STARTED` when the job starts (database, user, copy). |
| `/mysql_user_remote` (POST) | Token in the header; body bound 1 KiB; its lines `MYSQL_USER_OPEN` / `MYSQL_USER_LOCAL` with database, user and host like the others. |

Every line is written by root with the request's administrator and address, and only from its own route
(WorkOps.AUDIT_LINES). `MysqlLocal.said(e)` is the one place that says a MySQL failure for a page.

The pages: `panel.js` has `panelPost(url, body)` (JSON with the token in its header) and `panelError(answer, fallback)`
(the `error` text, then an older `message`), used by the four database scripts. The description fields carry the server's
rule as their `pattern`, with the help linked by `aria-describedby`; the pen that edits a description is a real button
with a name (it was an icon the keyboard never reached). Across the pages, every window is named by its title
(`aria-labelledby`) and every close button by its text: fourteen windows and seven close buttons of five pages had
none, and PageAssetsTest now checks every page in both languages.

Tests: `DatabaseDescriptionTest` (the browser's rule is the server's, both fields), `MysqlOwnershipTest` (real MySQL:
creation, password change with two accounts, list, switch, every line), `DeleteDatabaseTest`, `EmptyDatabaseTest`,
`InputWhitelistTest`, and in Chrome `database-descriptions-browser-test.js` and `empty-database-browser-test.js`.

## 5. The MySQL settings page (done, 06/12/2026)

Measured before on `/mysql_config_api`: another method got an English 405 without `Allow`; the body was read whole
whatever its size; the token came in the body and went back in every answer; a failure put the exception's words into
the page (a path among them, rule r19) with a 200; a "lines" that was not a number answered 500; a parameter's value
with spaces at its ends was trimmed (rule r4); a process id that was not a number was skipped in silence; of all the
changes only the list of addresses wrote a line in the audit log (rule r22). Measured while testing it: two changes in
the same second failed (the second backup of my.cnf had the first one's name); a size such as "1.5G" was accepted and
failed after the backup; a restart that did not come back after a save was said as "saved and restarted"; a MySQL that
refused the connection failed with a NullPointerException, which said nothing.

| Action | What changed |
|---|---|
| The frame | `serve`: Host, session 401, `GET, POST` with `Allow`; the token in the header (`csrf`); body bound 256 KiB (my.cnf whole); an action that is not one 400, its name only when it is a name. |
| Readings (`info`, `get_params`, `variables`, `status`, `processlist`, `kafka_check`, `security_check`, `slow_log`, `get_mycnf`, `backups`, `remote_clients`) | A failure 500 "It did not succeed (MySQL error N, SQLSTATE S)" or the exception's kind (`MysqlLocal.said`), never its words; `lines` digits only (400 otherwise); my.cnf missing 404 without its folder. |
| `save_params` | Only the page's parameters; a value with a space at its ends refused, never trimmed; a size digits with K, M or G; the request refused whole, nothing written; MySQL not back 500; line `MYSQL_PARAMS_SAVED` (each parameter, the backup, the restart). |
| `save_mycnf`, `validate_mycnf` | The text printable ASCII, tabs and line breaks (its first other line said); MySQL not back 500; line `MYSQL_MYCNF_SAVED` (size, backup, restart). |
| `fix_kafka` | Only Kafka's parameters, each by its name; line `MYSQL_KAFKA_FIXED`. |
| `kill_processes` | Every id a number (at most 1000), or the request refused; line `MYSQL_PROCESSES_KILLED` (how many of how many, which), the work part's only line on this route. |
| `clear_slow_log`, `restore_backup`, `restart` | Lines `MYSQL_SLOW_LOG_CLEARED`, `MYSQL_MYCNF_RESTORED` (from which, the backup of the text before, the restart), `MYSQL_RESTARTED` (whether it worked); a backup that is not one 404. There was a `reload` until 27/12/2026: MySQL reads my.cnf only at its start, so it could not work. |

my.cnf's backups are named by the time in UTC (rule r13), `-2` and so on for a second one in the same second. The page's
script sends the token in the header and shows the server's `error`.
The list of my.cnf's backups (`backups`) is root's: their folder is root's only, and since root reduction stage 3 the
work part had answered it with no copy at all (found by the closing run on the VM's panel; `WorkPartTest` keeps it
out of the work part's actions).

Tests: `tests/org/daemoxcp/web/handlers/mysql/MysqlConfigApiTest.java` (the real handler, the VM's MySQL for the
readings and a connection of its own to kill, my.cnf in a temporary folder, the restart and pf replaced so
that MySQL is never restarted), `WorkOpsTest` (the kill's line only from its route and from a change), `InputWhitelistTest`,
`StoredNamesTest`, and in Chrome `mysql-config-browser-test.js`.

## 6. The theme (done, 06/12/2026)

Measured before on `/api/theme`: another method got an English 405 without `Allow`; the body was read whole whatever its
size; the token came in the body; a request without a theme saved "auto"; AuthStore saved any other value as "auto" and
said saved; the answers had no charset and could be kept by the browser; the button did not say when the save was
refused, and the theme saved in the account was never read back by any page.

| What | Now |
|---|---|
| The frame | `serve`: Host, session 401, `GET, POST` with `Allow`; the token in the header (`csrf`); body bound 256 bytes. |
| `POST {theme}` | "auto", "light" or "dark" as they are, or 400 and nothing saved (no trimming, no case folding, rule r4); AuthStore refuses another value too; an administrator not in auth.db 500. No audit line: a personal view, not the machine. |
| `GET` | The account's theme, "auto" for anything else in the row. |
| The button (panel.js) | `panelPost` (the token in the header); a refusal, an answer that is not JSON or a network failure said in a red notice with the server's reason, the theme staying in use in this browser. A browser with no choice of its own takes the account's theme, once. Only on a session's pages: the sign-in page has no account to ask (it did at first, and after every logout, whose Clear-Site-Data empties the browser's storage, that was a 401: found by the closing run on the VM's panel). |

Tests: `tests/org/daemoxcp/web/handlers/account/ThemeApiTest.java` (the real handler, auth.db and sessions),
`RootGateTest`, and in Chrome `theme-browser-test.js`.

## 7. Kafka's page (done, 06/12/2026)

Measured before on `/kafka_api` and `/kafka_sse`: another method got an English 405 without `Allow`, no session an
English 401; the body was read whole whatever its size, and the stream's work part read root's forward whole too; an
action that is not one, a busy turn and an action that failed were answered 200, with the exception's words (paths
among them, rule r19); a Connect that did not answer was said as an empty list; the settings and the services ran
shells of root's, and a value that was not one was guessed or cleaned (rule r4); a failed connector sent its whole Java
trace to the page; the full reset said "Deleting /var/db/kafka/*", wrote nothing in any log and went on after a step
that had failed; of all the changes only some wrote a line in the audit log (rule r22). Six actions no page asked for
(describe_topic, list_connectors, get_mysql_databases, full_cleanup, kafka_job_list, kafka_job_clear) are gone.

| What | Now |
|---|---|
| The frame | `serve`: Host, session 401, `POST` with `Allow`; the token in the header (`csrf`); body bound 2 MiB (the presets' import and a certificate chain are the largest); an action that is not one 400, its name only when it is a name; a change while another holds Kafka's turn 409; an action that failed 500 said by its kind; every refusal with its own status (`KafkaApi.refuse`). |
| Topics and connectors | Kafka or Connect down 503, a mute Connect 500, never an empty list; a connector deleted with its topics takes only those that are its alone (never another connector's prefix, a sink's topic or another's schema history; nothing by a guess when Connect or a configuration does not answer), what was not deleted said. Lines `KAFKA_TOPIC_CREATED`, `KAFKA_TOPIC_DELETED`, `KAFKA_CONNECTOR_DELETED`, `KAFKA_CONNECTOR_DELETION_STARTED`, `KAFKA_CONNECTOR_PAUSED`, `KAFKA_CONNECTOR_RESUMED`, `KAFKA_CONNECTOR_RESTARTED`, `KAFKA_CONNECTOR_DESCRIPTION_CHANGED`, `KAFKA_FAILED_CLEANUP_STARTED`. |
| Presets | Values refused, never cleaned, by the connector's rule; each refusal with its status and reason; lines `KAFKA_PRESET_SAVED`, `KAFKA_PRESET_CHANGED`, `KAFKA_PRESET_DELETED`, `KAFKA_PRESETS_IMPORTED`. |
| Settings (broker, memory) | No shell; values refused, never guessed; a reading that fails said; the values in use said as unchanged; the heaps bounded by the machine's memory; the previous state back when a service does not start; lines `KAFKA_BROKER_CHANGED`, `KAFKA_MEMORY_CHANGED`. |
| Services | No shell of root's; a service that is not one refused; Connect started once Kafka answers; a start, stop or repair not ending as asked said with its steps; the three in Kafka's turn; lines `KAFKA_STARTED`, `KAFKA_STOPPED`, `KAFKA_REPAIRED`, `KAFKA_LOGS_CLEARED`. |
| The move (checks, backup, locks, compression, restore, start) | No shell; kafka's meta.properties never followed; a size not measured refused with its status, never MySQL's words; a backup made whole or not at all and never with Connect down; the move refused when the backup lacks a connector; the restore fixing only the two producer values; a job no longer known said once; lines `KAFKA_BACKUP_MADE`, `KAFKA_PACKAGE_LOCKED`, `KAFKA_PACKAGE_UNLOCKED`, `KAFKA_COMPRESSION_SET`, `KAFKA_CONNECTORS_RESTORED`, `KAFKA_MIGRATION_STARTED`. |
| Upgrade and uninstall | No shell of root's; the move's gates for the upgrade too; the job's end said in the panel's words; lines `KAFKA_UPGRADE_STARTED`, `KAFKA_UNINSTALL_STARTED`. |
| The snapshot card | Connect or Kafka not answering said with its status; the sizes measured as kafka and the free space as df says it, without a shell; a phase only for a connector Connect has; a topic judged an orphan only when the panel can tell; each orphan deleted in the audit log. |
| `stream_start` | An operation that is not the stream's, or parameters that are not an object, 400; at most 100 jobs waiting (503); each one-time, bound to its session, for two minutes. |
| A connector's creation (`/kafka_sse`, in the work part) | The fields refused by the presets' rule; a remote MySQL without a password, another database or a prefix another connector writes under refused before anything is made; the name with its time; the row, the line `KAFKA_CONNECTOR_CREATED` and the turn given back once Connect has it; a failed connector said by its cause (the last "Caused by:", at most 300 characters), the trace only in the log; the longest wait said as such; a connector said deleted only when Connect no longer has it (a status not written yet, a 404 right after the creation or while Connect's workers share the work out again, is looked at again: found by the closing run on the VM's panel); MySQL's refusals by code and SQLSTATE, never their words; root's forward read up to the page's bound. |
| The full reset (`/kafka_sse`, root's) | Kafka and Connect stopped and their leftovers ended before anything is emptied, the controller included; the format through KafkaStorage; Connect's topics made compacted before Connect starts; authentication and the users checked; whatever is missing said and the reset said as not done; lines `KAFKA_RESET_STARTED` and `KAFKA_RESET_DONE` or `KAFKA_RESET_NOT_DONE`. |
| The page (kafka.js) | The token in the header; every refusal, timeout and lost stream said as an alert where its result goes, with the server's reason; the buttons usable again; the job's shape checked before the stream opens; the state asked by the connector's real name. |

Tests: `tests/org/daemoxcp/web/handlers/kafka/KafkaApiTest.java` (the frame, topics, connectors and presets on the VM's
real Kafka, with connectors named `kst-`), `KafkaSettingsTest`, `KafkaServicesTest`, `KafkaMigrationChecksTest`,
`KafkaMigrationTest`, `KafkaUpgradeTest`, `KafkaSnapshotsTest`, `ConnectorCreationTest`, `KafkaFullCleanupTest`
(their seams in place of Kafka's tools, services and Connect: nothing of the VM's Kafka is changed), `KafkaStreamTest`,
`KafkaUninstallTest`, `KafkaOperationTest`, `RootReductionTest`, and in Chrome `kafka-browser-test.js`.

## 8. MySQL's TLS page (done, 06/12/2026)

Measured before on its actions (all through `/kafka_api`): a mode that was not "optional" became "required", a
verification or a requirement that was not a number became 0, an empty port 3306, and the port, the address, the domain,
the user's name and the PEM were trimmed (rule r4); a MySQL restart that ended with an error counted as done, and the
users left without the client certificate's requirement were said nowhere; a self-signed set whose server step failed
left a new CA beside the old server certificate; an imported key that was not the certificate's was written (MySQL then
started without TLS); openssl's output with its commands and paths, `ls -la` of the clients' folder and MySQL's own
words (sockets, hosts, paths) reached the page, the latter on the Home page and in the diagnostics too (rule r19); a
client certificate asked after an import failed with "internal CA missing?"; a certbot that ended at once had its folder
removed before its reasons were read, a validation file half written read as empty and a TXT value that was not one
was said as "within 30 seconds"; Let's Encrypt's certificate in use was said not signed (checked against the panel's
CA); "N/A" in English for an expiry not known; and only some of the changes wrote a line in the audit log (rule r22).

| What | Now |
|---|---|
| The settings | Every value as it came, refused (400) when it is not one, nothing saved; only a change of the mode or of the client certificate's requirement put in use, MySQL not restarting said (500, saved and not in use), the users MySQL did not change or could not be reached said; line `MYSQL_TLS_OPTIONS_SET`. |
| The server's certificates (self-signed, import) | Made or checked in a folder of their own and put in place only when every step worked; an imported key that is not the certificate's, or a certificate out of its dates, refused before anything is written; each step said in the panel's words, the steps as `output` on a refusal; lines `MYSQL_TLS_SELFSIGNED_MADE`, `MYSQL_TLS_SELFSIGNED_NOT_MADE`, `MYSQL_TLS_IMPORTED`. |
| Let's Encrypt | The name and the e-mail refused as they came; one challenge at a time, confirmed once; certbot watched only once its value is read whole and checked, so a certbot that ends at once is said by its reasons (its Type and Detail lines, never its whole output); the certificate checked (its key, its dates, the name) before it is written in one step; lines `MYSQL_TLS_LE_STARTED`, `MYSQL_TLS_LE_NOT_STARTED`, `MYSQL_TLS_LE_CONFIRMED`, `MYSQL_TLS_LE_INSTALLED`, `MYSQL_TLS_LE_NOT_INSTALLED`, `MYSQL_TLS_LE_CANCELLED`. |
| Client certificates | The user's name and the certificate's number refused as they came; refused (409) when the CA's key in the folder is not the CA's (after an import); made in a folder of their own, said when the database did not keep one; the rights fixed and checked in Java, without a shell; a revocation refused for a serial the panel's own certificate shares, for an old CA or another's CA; lines `MYSQL_CLIENT_CERT_MADE`, `MYSQL_CLIENT_CERT_NOT_MADE`, `MYSQL_CLIENT_CERT_DOWNLOADED`, `MYSQL_CLIENT_CERT_PERMS_FIXED`, `MYSQL_CLIENT_CERT_PERMS_NOT_FIXED`, `MYSQL_CERT_REVOKED`, `MYSQL_CERT_NOT_REVOKED`. |
| The diagnostics and the status | Each certificate checked in Java against the one that signs it (Let's Encrypt's against its intermediate); expiries read in Java, "" when not known; MySQL's errors said by their code, the client's output and the exception's text only in the log. |
| The page (mysql-ssl.js) | The values as typed; the status decides, an answer that is not the panel's JSON said by its status; every refusal said as an alert with the server's reason and its steps; the log a live region; a certificate made but not kept, and saved certificates not read, said as such; every field with its label, the tables with caption and headers, no fixed English words. |

Tests: `tests/org/daemoxcp/web/handlers/mysql/MysqlTlsApiTest.java` (every action, with real openssl in a folder of its
own and a certbot of its own; its seams in place of MySQL's TLS folder, the restart, certbot and the revocation list:
nothing of the VM's MySQL, its users or Debezium's keystore is changed), `MysqlTlsConfTest` (run alone: it restarts
MySQL), and in Chrome `mysql-ssl-browser-test.js`.

## 9. The Home (done, 06/12/2026)

Measured before: `/services_action` took any number from 1 to 10 for the service and the action and gave it to
service_manager.sh, which also flushed MySQL's tables, status, privileges, logs and hosts and started, stopped and
listed Kafka's services; no page offered any of those, and MySQL's root password was read and put in the script's
environment for every action, a start of NGINX included. "1", 1.9 and true were taken as numbers; the token came in the
body; another method was refused in English without `Allow`; a failure was a bare `{"error": true}` that the page said as
"unknown". `/services_status` and `/stats` answered a refusal in shapes of their own, and the page showed a state it was
refused (a session gone) as "Stopped".

| What | Now |
|---|---|
| `/services_action` (ServiceAction) | The Home's eleven buttons and nothing else (`OFFERED`): two JSON integers, anything else refused (400); the script never asked otherwise; done or not said (500 with the service's name), line `SERVICE_ACTION` with the outcome, PHP-FPM's to the jails once every site runs in one (`where=jails`). |
| service_manager.sh (Services) | Only the Home's pairs and their three states, one `service <name> <verb>`; no MySQL password, no `mysql`, no Kafka. |
| `/services_status` (ServiceStatus) | `{"success": true, "running": ...}`: a state only when the script answered; the service's number refused when it is not 1, 2 or 3 as sent. |
| `/stats` (Stats) | In the shared frame: a refusal and a failure in the pages' shape. |
| The page (home.js) | `panelPost` and `panelAnswer` (panel.js, shared): the numbers as the button has them, the token in the header; the status decides; a refusal said with the server's reason; the row's buttons wait for the answer; a state or a count the panel did not give is "Not known", never "Stopped" nor a number. |

`panelAnswer(request)` in panel.js is the pages' one reader of an answer from now on: a 2xx JSON object as it is, any
other answer `{success: false, status, error}` with the answer's own `error` (never a success's `message`), its status
when it is not JSON, the network's error when there was none. The TLS and Kafka pages' own copies (`sslAsk`, `kafka.js`)
move to it next.

Tests: `tests/org/daemoxcp/web/handlers/services/ServiceActionTest.java` (the handlers with the script and the jails
replaced, then the real service_manager.sh run with a `service` of its own that writes down what it was asked), and in
Chrome `home-browser-test.js`. Faults planted: 38 (27 on the VM, 11 in the page and panel.js), all caught in the end; 33
at once. A status read from a query decoded twice was caught once the test sent `%2531`. The script's first `case`
refused a pair the second refused anyway, a line no test could tell: it went, and its fault planted on the second was
caught. Two faults in the page (the buttons not waiting, the state by its colour only) stopped the test with an error
instead of failing a check, and one escaped it (the states asked with a POST): the test now waits for a bounded time and
says what never came, and checks that every state is asked with a GET.

## 10. The Cloudflare accounts' page (done, 06/12/2026)

Measured before on `/cloudflare_api` (in the work part, which holds the tokens): the token came in the body; the label,
the e-mail address and the token were trimmed and any text taken (rule r4); another method was refused in English
without `Allow`; the body was read whole before its size was looked at; every refusal, a token Cloudflare refused
included, was answered with status 200; an account not saved said the database's own words (rule r19); and no change
wrote a line in the audit log (rule r22). The page trimmed every value, showed "no account" when the list was refused,
said "Edit" and "Delete" without the account, and wrote two of the table's headers in the script.

| What | Now |
|---|---|
| The list (GET) | The accounts with the token masked (four characters at each end), never whole. |
| A token tested (`test`, a reading) | The token refused (400) when it is not one as Cloudflare gives it (20 to 200 letters, digits, `_` and `-`), Cloudflare never asked; otherwise Cloudflare's answer said as it is, its words made printable and 200 characters at most. |
| An account added, changed, deleted | The label (a letter or a digit at each end, single spaces, 1 to 60), the address (empty, or one by rule r4's profile) and the token refused as they came, each with its own reason (400); a token Cloudflare does not take refused (400) with Cloudflare's words, nothing written; the account named by a JSON integer (400), one that is not there 404; changed without a token keeps its own; the storage refusing said (500), its words only in the log; lines `CLOUDFLARE_ACCOUNT_ADDED`, `CLOUDFLARE_ACCOUNT_CHANGED` (the label before and after, whether the address and the token changed), `CLOUDFLARE_ACCOUNT_DELETED`, never the token. A change asks for a recent confirmation (`confirmingChanges`), a test does not. |
| The page (cloudflare.js) | `panelPost` and `panelAnswer`: the values as typed; the status decides; a refusal said with the server's reason, a refused list said as one; the table with caption and column headers, each cell with its column for the narrow screen, each button naming its account; every field with its label and its help, the rules of the fields the server's own (`pattern` and `maxlength` equal to CloudflareApi's patterns). |

Tests: `tests/org/daemoxcp/web/handlers/cloudflare/CloudflareApiTest.java` (the real handler against a Cloudflare of the
test's own on 127.0.0.1, on this run's own database, the storage refused by triggers), and in Chrome
`cloudflare-browser-test.js` (also with every text of the language file marked by its key, so that a word the script
writes itself shows). Faults planted: 61; 59 caught at once, one more once the test read the marked texts, and the last
showed a line that did nothing (the page's own column names, which the shared card tables write), which went. The closing
run on the VM's panel then found the hint for editing ("leave empty to keep the current token") in sight while adding:
its display class won over its hidden attribute. It went, and the test now checks what is in sight.

## 11. The Cron page (done, 06/12/2026)

Measured before on `/cron_api` (in the root part): the token came in the body and went back in every answer; the body
was read before the token was looked at; a number, a boolean or null was taken for a string ("5" for a user, a version, a
text), "1" and 1.9 for an index; the schedule, the command, the description and a variable's name were trimmed on the
server and in the page (rule r4); crontab(1)'s refusal was shown with its own words (they name its temporary file), and
ten sentences carried an exception's text, a path among them (rule r19); a refusal was `{success: false, message}`; and
only moving a job to its site wrote a line in the audit log (rule r22), not saving, switching, deleting, the variables,
the text, a version put back, a run or a stop.

| What | Now |
|---|---|
| Reading (GET: the list, a crontab's text, a schedule explained, the versions, one version, the history, a run's status) | In the shared frame; an action that is not one 400 in the panel's language; a schedule with a space at an edge refused while it is written. A failure said by its kind (`IOException`), its words in the log. |
| A change (POST: save, toggle, delete, variables, text, restore, run, stop, move, move_all) | The token in the header and read before the body (200 000 bytes at most); every value of the type the page sends, each refused by its name otherwise (400); the schedule, the command and the description refused with a space at an edge, never trimmed, a variable's name too (a value keeps its spaces, which cron reads between quotes); crontab(1)'s refusal said in the panel's words, its own in the log. Lines `CRON_JOB_SAVED` (new, or the job's index), `CRON_JOB_SWITCHED`, `CRON_JOB_DELETED`, `CRON_VARIABLES_SAVED`, `CRON_TEXT_SAVED`, `CRON_VERSION_RESTORED`, `CRON_JOB_RUN` (started or not), `CRON_RUN_STOPPED` (the run by its first 12 characters) and `CRON_MOVED_TO_SITE` as before: whose crontab and which job, never a command, a value or a description; no line for a refusal or for a change with nothing to change. No answer carries the token. |
| The page (cron.js) | `panelPost` and `panelAnswer`: the values as written; the status decides; every refusal said with the server's sentence; a run's status asked again when nothing answered, a stop refused said. |

Tests: `tests/org/daemoxcp/web/system/CronManagementTest.java` (the real handlers with a fake system: crontab in memory,
the runs real without chroot), `SiteCronTest`, and in Chrome `cron-browser-test.js` against `CronTestServer`. Faults
planted: 77 (71 in the handlers and the classes behind them, 6 in the page), each caught by the check that says it.

## 12. The system API (done, 06/12/2026)

`/system_api` answers every action of the Home, Updates, Server and Settings pages (about seventy, each in its own
class since CLASS-SPLIT.md stage 3). Measured before: another method was refused in English (`"Method Not Allowed"`)
and without `Allow`; the body was read whole and only then measured against its 20 000 bytes; the token came in the
body; an action of no one's (or not a text) was a 200 with `success: false`; an exception no action answered was
`"Internal Server Error"` in English. The my.cnf fix for MySQL 8.4 put an exception's text into its answer (rule r19).

| What | Now |
|---|---|
| The frame | `serve`: another method 405 with `Allow: POST` in the panel's language; the token in the header only, looked at before the body; the body read up to 200 000 bytes (413 beyond, 400 when it is not JSON; 20 000 until 21/12/2026, when "Update everything" came to send the changes its confirmation showed, a line each); an action that is not a text or not in `ACTIONS` 400 ("Unknown action"); an exception 500 without its text. Each action answers as before (its own `success`, `error`, `message`). |
| The pages (`system-api.js`) | `panelPost` and `panelAnswer` in the one place every call goes through (`sysApiNow`): no token in the body, a refusal that is not a 2xx said with the server's sentence, a restart scheduled (409) still read by its `restart_scheduled`. |
| The slow reads | `SlowReads.key` no longer skips a token it can no longer find in the body. |
| my.cnf for 8.4 | A failure said by its kind, its words in the log. |

Tests: `tests/org/daemoxcp/web/handlers/system/SystemApiShapeTest.java` (the real handler and a real session; the action
run is `update_job_status`, which only reads a job kept in memory), `SlowReadsTest`, and in Chrome
`system-scripts-browser-test.js` (every call carries the token in its header and none in its body: it fails with the
script of before), `packages-browser-test.js`, `versions-branch-browser-test.js`, `home-browser-test.js`. Faults
planted: 8 (7 on the VM, 1 in the page), each caught by the check that says it.

## 13. The PHP page (done, 06/12/2026)

`/php_config_api` (in the root part) answers the PHP page: the server's PHP or a version's jail (PHP-JAILS.md). Measured
before: another method got no answer at all; a session that was not valid an English "Unauthorized"; the token came in
the body and went back in every answer; the body was read whole whatever its size; an unknown action was written back
into the answer as it came, with a 200; every refusal was a 200 with `success: false`; an extension's name was trimmed
(rule r4); a number was taken for a text; a save without its text wrote an empty php.ini; a save whose PHP-FPM did not
start again said it had; the number of the error log's lines was taken from any text (a word meant 100). An extension,
a jail, the sites moved or the default changed that failed put the exception's words on the page and in the job's log
(rule r19). The page added its own listener to "Logout" (two requests for one click), read every refusal from `message`,
took a check that could not be made for a syntax error, and lost the outcome of an extension's installation as soon as
it was shown: the list drawn again right after it took the outcome with it.

| What | Now |
|---|---|
| The frame | `serve` with GET and POST: another method 405 with `Allow: GET, POST`, a session not valid 401 in the panel's language. |
| The readings (GET) | An action not one of the eleven readings 400, never written back; a change asked with GET refused the same way; a PHP not there 404; the error log's lines digits only, from 1 (400 otherwise), cut to the bound. No answer carries the token. |
| The changes (POST) | The token in the header, read before the body (1 000 000 bytes at most: a php.ini whole); an action not one of the twenty changes 400; every value of the type the page sends, refused by its name otherwise (400); an empty php.ini or pool file never saved, said; an extension's name as it came, one of the list or refused (never written back). A refusal with its own status: 400 refused (a setting, an extension the jail does not have), 404 not there (a copy, a job), 409 in the way (a pool in a jail, another package job), 500 failed. A save whose PHP-FPM did not start again 500, said so, the file saved. Every change of a PHP through one place (`saved`) that writes its line in the audit log with its outcome; an extension's at the end of its job. |
| The jobs (an extension, a jail, the sites, the default, the server's PHP) | A failure said by its kind (`IllegalStateException`), on the page and in the job's log; its words in the panel's log. |
| The page (php-config.js) | `panelPost` and `panelAnswer` in the one place every call goes through (`apiCall`): no token in the body, every refusal said with the server's sentence (`panelError`); a check that could not be made said as such, nothing saved; the outcome of an installation kept when the list is drawn again; "Logout" only by the shared listener (panel.js). |

Tests: `tests/org/daemoxcp/web/handlers/php/PhpConfigApiShapeTest.java` (the real handler and a real session on a fake
jail of PHP 8.5: every command answered by the test, nothing run on the machine; the extension's job really started and
followed), `PhpPageTargetTest` (the writers' refusals with their status; every change of a PHP through `saved`), and in
Chrome `php-config-browser-test.js` (every change with the token in its header; a refusal of each kind said; the outcome
of an installation kept: it fails five checks with the script of before). Faults planted: 48 (42 on the VM, 6 in the
page), each caught by the check that says it.

## 14. The logout (done, 06/12/2026)

`/logout` (in the root part, public: a session is all it needs) ends the current session (rule r14): no code, the other
sessions of the same administrator left as they are. Measured before: another method was refused in English
(`"Method Not Allowed"`); the token came in the body; a session not found was a 400 in English; the expired cookie
carried the session's token back; nothing asked the browser to forget what it kept of the panel (rule r14 asks for
Clear-Site-Data).

| What | Now |
|---|---|
| The handler | `serve` with POST: 405 with `Allow: POST` and 401 in the panel's language; the token in its header, looked at before the body (1000 bytes at most, never read further); the session deleted, its cookie expired empty by the name it was given; `Clear-Site-Data: "cache", "storage"`. Never `"cookies"`: the browser clears those for the whole registrable domain, and the sites the panel serves may share it, each with its own sign-in. A refusal asks nothing of the browser. |
| The page (panel.js) | `panelPost` and `panelAnswer`: a session already over (401) goes to the sign-in page as well; any other refusal said, the page kept. |

Tests: `tests/org/daemoxcp/web/handlers/account/LogoutTest.java` (the real handler and real sessions), `SeparationTest`
(the root part's body bound, the token in its header), and in Chrome `login-browser-test.js` (logging out twice through
the real handlers). Faults planted on the VM: 10, each caught by the check that says it.

## 15. The sign-in, the Account page, the administrators and the language (done, 06/12/2026)

The routes of AuthHandlers (before login: a passkey's options and its answer, a code by email asked and checked, the
console's code; with a session: the Account page, the sign-in email changed, a passkey made or removed, the confirmation
of who you are, the administrators) and of PageRenderer (`/api/language`, the scripts' dictionary `/i18n/`), all in the
root part. Measured before: every token came in the body, read whole before it (the language's cut at 4 KB, so a
longer body was refused as not JSON); a body too large was a 400; the language's refusals were in English (`"Method not
allowed"`, `"Bad request"`, `"Unknown language"`, `"CSRF"`) and an exception left its request without an answer; no
answer said `Cache-Control: no-store`; the addresses, the administrators' names and a passkey's name were trimmed (rule
r4: refused, never cleaned); a passkey's name was up to 40 characters with `( )`, against the profile passkey_name; an
id written as text or with decimals (`"5"`, `5.9`) was taken as 5; the sign-in's answer carried the session's CSRF
token, which the next page brings itself; the dictionary answered another method with a 404.

| What | Now |
|---|---|
| Before login (PreLogin) | The Host, POST only (405 with `Allow`, in the panel's language), the one-time token in its header before the body, the body up to 32 KB (413 beyond it, never read further), not JSON 400. Every answer after the method, a refusal too, carries the next one-time token: the one sent is used up. The sign-in's answer says where to go, without the session's token. |
| With a session (Authenticated, AdminsApi) | `serve`: 401 and 405 in the panel's language; the session's administrator still there; a change wants the session's token in its header, then the body up to 32 KB. |
| The values | Each read exactly as sent and of its type (`text()`: a value that is not a string counts as missing, and is refused by the check that follows); an id only as a whole number (`id()`). A passkey's name from passkey_name: letters without accents, digits, `. _ -`, words separated by a single space, 1 to 32 characters; none given is "Passkey". A passkey's refusal said by its language key (`PasskeyException.key()`). |
| The administrators | Nobody changes or removes themselves: 409, said as such. The last superadmin is kept by the statement that would demote or remove them (`AuthStore.ANOTHER_SUPERADMIN_STAYS`, rules r22 and r16): until then only the handler counted the superadmins before writing, a count two requests at once could both pass. A role and an address are changed in one transaction (`AuthStore.updateAdmin`): until then the address was saved first, and a role refused afterwards left it changed with no line in the audit log. Each refusal of the store said as such (`AdminsApi.changed`). An address's length is its profile's (254 at most): the handlers' own check of it went, as it changed nothing, and nothing trims a checked address before it is saved or sent to. |
| `/api/language` | POST only; the session's token or, before login, the sign-in page's, in its header before the body (1000 bytes at most); a language not known 400 in the panel's language (`server.language.unknown`); JSON never cached. |
| `/i18n/` | Another method 405 with `Allow: GET`. |
| The pages | sign-in.js, account.js, admins.js and panel.js (the confirmation window, the language buttons) send through `panelPost` and read through `panelAnswer`; nothing typed is trimmed before it is sent; the page's passkey name is the server's (`maxlength="32"`). |

Tests: `tests/org/daemoxcp/web/webserver/AuthShapeTest.java` (the real handlers and real sessions: every route's frame,
the values, the language, the dictionary, and the sources), `AuthRoutesTest`, `StepUpTest` and `RolesTest` (their
requests with the token in its header, a token in the body refused, names and ids exact), and in Chrome
`layout-browser-test.js` (the language's token in its header) and `login-browser-test.js` (the whole sign-in through
the real handlers). Faults planted on the VM: 69 in the end, all caught; two after a stronger test (another Host, before
login and for the language), two once the administrators' fix was made (changing or removing themselves, now checked
with one superadmin and with two), ten on that fix itself (the statement's condition, the transaction, each refusal's
status); the handlers' own check of an address's length was removed as redundant (its fault could not fail a test).

## 16. The profiles of rule r4 for a name and an address (done, 06/12/2026)

Rule r4 wants each kind of value's characters and lengths in one place, feeding both the server's checks and the pages'
attributes. Measured before: the administrators' names were checked as `[a-zA-Z0-9_-]{3,50}` in two places
(SecurityUtils and the console's form), where r4 asks for a letter first and 3 to 32; the addresses with every
character RFC 5322 allows before the `@` (`! # $ & ' * / = ? ^ ` { | } ~` too, SmtpClient), except on the Cloudflare page,
which had r4's own; each page's script kept a copy of its own rule (sign-in.js, account.js, admins.js), each a little
different; the sign-in's, the account's and the administrators' address fields and the reports' two were email fields,
whose value the browser trims before a script reads it, so an address with a space at its edge was taken, never
refused; four helpers of SecurityUtils were never used (one of them cleaned a value instead of refusing it).

| What | Now |
|---|---|
| `InputProfiles` | The profiles username (a letter, then letters, digits, `_ -`; 3 to 32), email (letters, digits and `. _ % + -` before the `@`, at most 64, never a dot at an edge of it or two in a row; labels of letters, digits and hyphens; a top-level domain of letters or `xn--`; 6 to 254) and passkey_name (1 to 32). `fits()` takes a value exactly as sent: printable ASCII, the lengths, the whole pattern. |
| The server | `SecurityUtils.isValidUsername` (the administrators, RootGate's check), `SmtpClient.isValidEmail` (the sign-in, the account, the administrators, the mail, the reports, Let's Encrypt's address) and the Cloudflare page's address are the profiles; a passkey's name too; the console's form takes the name's profile and types only the address's characters. |
| The pages | `{{input:NAME}}` in a field (Layout, for every page and the generated ones) becomes the profile's `pattern`, `minlength`, `maxlength`, `autocomplete`, `inputmode`, `autocapitalize`, `autocorrect`, `spellcheck`; `{{input:NAME:off}}` with autocomplete off for a value that is not the user's own. A field a script makes takes the same from the page's template (`panelInputAttrs`). Every address field is a text field with `inputmode="email"`. |
| The scripts | `panelFits(field)` checks a value against its own field's attributes, the pattern compiled as the browser compiles a field's (the `v` flag); no script keeps a rule of its own. |

Tests: `tests/org/daemoxcp/web/security/InputProfilesTest.java` (each profile's cases written in the test, the server's
checks the profiles, the attributes and the template, every page's `{{input:}}` a profile that is there, no email field
in a page or a script, no class with a rule of its own), `AuthShapeTest` (the sources: the scripts' rules the fields'),
`CloudflareApiTest` (the page's address field the profile's), and in Chrome `input-profiles-browser-test.js` (each
field's pattern compiled by the browser takes and refuses what the profile does, `panelFits` the same, a value kept as
typed, the sign-in refusing an address with a space at its edge without asking the server). Faults planted on the VM:
28, all caught at the first run.

## 17. The sites' pages (done, 06/12/2026)

Measured once `SITES-OUT-OF-ROOT.md` stages 6a to 6d were in main: the sites' eleven APIs (CreateVhost, DeleteVhost,
ListVhosts, UpdateVhost, VhostCertificateApi, VhostCloudflareSync, VhostHttpsApi, VhostKeyApi, VhostParentCertificates,
VhostPhpSettingsApi, VhostUsers) and the ones beside them (the checker, the caching, the file drawn again, nginx's
health and repair, the permissions' fixes, the SSL diagnosis) answered another method each on its own; six took the CSRF
token from the body and sent the session's token back in their answers, which the pages took and sent again; and their
refusals came in three shapes (`{"success": false, "error"}`, `{"success": false, "message"}`, `{"error": true,
"message"}`), some with a 200.

| What | Now |
|---|---|
| The frame | Each on `serve`: Host, session 401, another method 405 with `Allow` in the panel's language; the token only in the `X-CSRF-Token` header (`SiteApi.csrf`), never in a body or an answer; the body read up to its bound. |
| Root's answers | `SiteApi.relay`: a success as root made it; anything else `{"success": false, "error"}` with root's status, or a 409, 400 or 500 when root said a refusal with a 2xx; root's other fields kept (a deletion's records, the sites isolated and not). |
| nginx's health | "success" says the diagnosis was made, "healthy" what it found (one field said both: a page could not tell a refusal from a problem of nginx's); a repair that did not finish is a failure with what was done and what is left; nginx's own words without the configuration's paths (rule r19), the log has them whole. |
| Every site isolated | Each site's steps in the answer, and a sentence that says how many finished when not all did. |
| A making, a change | The body goes to root as it came, after the token: root reads only its own fields and checks each one (`SiteMaking`, `SiteUpdate`). The work part and root each copied the fields read into a new request, two copies with no effect: a fault planted in the work part's copy changed nothing, and both went. |
| The pages (vhosts.js, vhost-add.js, vhost-edit.js, files.js, site-backups.js) | Every change a POST of exactly the fields the server reads, values as typed, the token in the header; every reading a GET without a body; the status decides (a 502 that says success is not one), a refusal said with the server's words, an answer that is not the panel's JSON by its status, no answer by the network's error; a list that could not be read never "no sites", a state never guessed; a refused deletion preview said as a refusal; the PHP error profiles a button each (the cards took only a click: no keyboard reached them, rule r9), the one in use pressed; the files' page says why the sites were not read. |

Tests: `SiteApisTest`, `VhostRoutesTest`, `VhostDeletionTest`, `SiteHttpsTest`, `SiteAcmeTest` (the routes, the frame
and the refusals' shape), and in Chrome `sites-browser-test.js` (new) and `server-text-browser-test.js`. Faults planted:
44 in the pages (41 caught at once, 3 once the browser test was extended: a refused deletion preview, a bare list taken
as sites, a 502 that says success on the backups' page) and 63 on the VM: 50 caught at once, 10 once the tests were
stronger (a PHP version sent as a number, an HTTPS save without a name, acme.sh's install while the packages' turn is
another's, the Cloudflare switch not saved, a repair whose diagnosis after still finds something, a file's path in an
isolated site's errors, nginx's words on a deletion, a deletion's refusal that stopped the test instead of failing a
check), and 3 in lines of `SiteApi.relay` with no effect (a CSRF token taken out of answers that carry none, a refusal
read as "message"), which went with them.

## 18. The exceptions' texts and the console's forms (done, 06/12/2026)

Measured again on 06/12/2026 in `src/main/java`: every page's API is in the shape; the three handlers outside `serve`
are a page (the site's edit page), the sign-in page (section 15) and Kafka's stream (section 7). Besides it:

- **An exception's text in an answer**: done on 06/12/2026 (phase B). Eight answers of the pages put the exception's
  text in the sentence (a version jump's check, a fix's comparison, pkg audit's JSON, the report's preview and its
  certificate read three ways, the repositories' folder, a branch change): each now says the exception's kind, and the
  same catch writes the exception to the log. `ExceptionTextTest` reads every class and fails on a translated sentence
  that carries `getMessage()`, but for the places left as they are, each printed with its reason: the server's console
  (read by root at its terminal), an operation's register shown on its page (left until the owner decides how much of
  it a page may show), a sentence the panel itself wrote, the JDK's reason for a chain it does not trust, a text only
  looked into. Faults planted on the VM: 19, all caught.
- **The console's forms**: done on 06/12/2026. The configuration's form (ModifyData) trimmed every field before it
  checked it, and saved the MySQL root password without a space it ended with; the console's MySQL root password took
  any text; the time zone was trimmed. Now each value is checked as typed: a space at its start or its end is refused
  with the field's name (a pasted PEM keeps the line ends around it, its own text; a path in its field does not), and
  the console's MySQL root password follows the form's rule (`ModifyData.mysqlPasswordProblem`). The form's email no
  longer keeps a rule of its own while it is typed. `ConsoleFormsTest`. Faults planted on the VM: 15, all caught.
