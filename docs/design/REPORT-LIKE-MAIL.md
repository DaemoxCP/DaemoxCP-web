# DaemoxCP Web: the server report made like the mail panel's (plan)

The administrator's request, 21/12/2026: the web server report has to be fixed, and made like the mail server report.

## 1. What differs today

| | DaemoxCP Mail | DaemoxCP Web before this plan |
|---|---|---|
| The message | text and HTML from the same sections (`multipart/alternative`), `Content-Language` | text only, lines of a fixed width under "WEB SERVER REPORT" |
| Who writes | "Mail control panel (server)" | "Control panel", or the name typed in the settings |
| The server's name | the name the mail server introduces itself with | `hostname(1)`: on a server installed from an image, often a generic name |
| The subject | "[server] Urgent: Apply 2 security fixes, and 1 more thing to do - report of 21 December 2026" | "[server] 3 things to do - 21/12/2026" |
| The things to do | a short title, its urgency written in words (and its colour), what happened, where in the panel | one sentence, a fixed-width urgency label |
| The state | sections of name/value rows, lists, sentences | lines of a fixed width |
| The footer | why it arrives, and how to change or stop it | one sentence |
| A package job interrupted halfway | in the things to do, until the panel completes it | only on the Updates page: whoever never opens the panel did not know |
| The sign-in codes | the same template: which panel and server, the code large, how long it lasts, from where it was asked, what to do if you did not ask | one line of text |

What stays different, because the servers are different: the web panel sends through the SMTP server the administrator chooses (it has no mail of its own), so delivery is the SMTP server's answer and the SMTP settings stay in the card. The mail panel's DKIM and sender mailbox have no counterpart here.

## 2. Stages, each its own pull request, each tested on the VM

1. **The template** (`PanelMail`): the envelope (text and HTML, quoted-printable, `Content-Language`, the automatic-mail headers), the look (no image, no font, no link, styles inside the elements, light only), "Web control panel (server)" with the panel's name rather than `hostname(1)`. The sign-in, confirmation and email-change codes on it (`CodeMail`).
2. **The report** (`ReportMail`): the mail panel's subject, status line, things to do and state, from the data the web report already gathers; a short title for each thing to do; the interrupted package job among the things to do; the preview with the sender and the subject, as in the mail panel. The old text composer removed.
3. **On the VM**: the Java tests; a real send through a test SMTP server, read back and checked (parts, encoding, headers); the HTML opened in Chrome at 320 px and on a wide screen, both languages, contrast measured; the preview in the page.

Stages 1 and 2 went into one pull request: the template alone would have left the report wrapping its old text in it.

## 3. Where it stands

Stages 1 and 2 are written (branch `report-like-mail`):

- `PanelMail` and `CodeMail` are the mail panel's, with "Web control panel" and the panel's name (`panel_host`): a value that is not a host name or an IPv4 address, the wildcard address or a loopback gives "web server" instead. `hostname(1)` is no longer asked, and the web part runs no command for it.
- `SmtpClient.send` takes the whole message and writes it as `multipart/alternative` (text, then HTML, both quoted-printable). The SMTP dialogue is unchanged.
- The sign-in, confirmation and email-change codes come from `CodeMail`; the email change does not say from which address it was asked, as in the mail panel.
- `ReportData` gives every thing to do a short title; "where in the panel" names the page and its card, as the mail panel writes it ("Updates (Update the server)"), now that the old "System status" tab is gone. The interrupted package job not yet completed by the panel is a thing to do.
- `ReportMail` writes the subject, the status, the things to do, the state (system, packages, vulnerabilities, the panel's certificate, the sites' certificates, services, Kafka's connectors when installed, disk space, ways back) and the footer. What could not be measured is said with why, never left out.
- The preview shows who it comes from and the subject, then the text, from its top.
- `ReportText` and its texts are gone.

Tests: `PanelMailTest` (new, from the mail panel's), `ReportMailTest` (the message checks for the two parts), `PackageCatalogTest` and `KafkaReportHeapTest` (on `ReportMail`), `LoginSecurityTest`, `StepUpTest`, `AuthRoutesTest`. Stage 3 runs them on the VM, with the real send and the browser.


## 4. Stage 3, on the VM (21/12/2026)

The branch's closing run on the bench: the whole suite (203 classes), the browser tests, the branch's jar installed by the update script, the live flows, the sign-in harness, and the sites' flows with Let's Encrypt through the test bench. The secrets' fingerprints were the same after every step.

It found one fault of the branch: the report's tables of names and values had no name for a screen reader (`PageAccessibilityTest`). Each now takes its section's title as `aria-label` (the heading above already shows it, so a visible caption would say it twice), and `PanelMailTest` checks that every data table of the message has one.

Three checks still expected what came before: the sign-in test the code email's old subject (it now reads it from `en.json`), the sites' flow the report's text on one line (the text is now wrapped at 72 columns, as in the mail panel), and one flow logged out while the theme button's saves were still on their way on a busy VM (it now waits for them). Run again after the fixes: all passed.

The sample messages (the three codes and the report, English and Italian), opened in Chrome at 320 px and 900 px, light and dark: 28 of 28 readable, with no sideways scrolling.
