# Design notes

How the larger parts of the panel were thought out and made, stage by stage, with what was measured on the way. The
comments in the code and the tests name these files by their name alone (`PHP-JAILS.md`): they are all here. They are
the notes of when the work was done; how the panel works now is in the [README](../../README.md).

| File | What it is about |
|---|---|
| [PRIVILEGE-SEPARATION.md](PRIVILEGE-SEPARATION.md) | the panel in parts: root, the web part, the work part, and what each may do |
| [ROOT-REDUCTION.md](ROOT-REDUCTION.md) | root only where it is needed |
| [SITES-OUT-OF-ROOT.md](SITES-OUT-OF-ROOT.md) | the sites' pages, files and certificates out of root |
| [PHP-JAILS.md](PHP-JAILS.md) | a PHP version for each site, each version in a jail of its own |
| [SITE-JAIL-BOUNDARY.md](SITE-JAIL-BOUNDARY.md) | the boundary between a PHP jail and the server |
| [VHOST-OVERHAUL.md](VHOST-OVERHAUL.md) | the virtual hosts: one template, certificates, history |
| [MYSQL-ACCOUNT-CERTS.md](MYSQL-ACCOUNT-CERTS.md) | every MySQL account opens only with its own certificate |
| [ONE-CLICK-UPDATE.md](ONE-CLICK-UPDATE.md) | the panel updates itself from a signed release |
| [UPDATES-LIKE-MAIL.md](UPDATES-LIKE-MAIL.md) | the Updates page: everything in one place, with a way back |
| [REPORT-LIKE-MAIL.md](REPORT-LIKE-MAIL.md) | the server report by email |
| [PAGES-SHAPE.md](PAGES-SHAPE.md) | one shape for every page's API |
| [CLASS-SPLIT.md](CLASS-SPLIT.md) | the large classes divided by what each part does |
| [MAIL-PARITY.md](MAIL-PARITY.md) | level with DaemoxCP Mail |
