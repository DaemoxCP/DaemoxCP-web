# The boundary between a PHP jail and the host

Security review of 01/12/2026, the sites and jails group: F8, F13, F16, F20, F21, F25, F31, F34, F46, F55, F61, F62,
F64, F68, F69. Created by Pietro Giuseppe D'Amico.

## Who the attacker is

Root inside a PHP version's jail (a site's PHP taken over, then a local privilege escalation in the jail), or a site's
own user on the host. Neither may become root on the host, nor another site's user. The project already says so
(JailFiles, PHP-JAILS.md "Risks that remain"); these findings are the places where the host still trusted what such an
attacker writes.

## What the review found, in three families

1. **Host root works by path where the jail writes.** Each site's whole folder is nullfs-mounted read-write into its
   jail, and root inside a jail bypasses file permissions there. So the jail's root can put links, FIFOs and hard links
   anywhere in it: in `logs/`, where nginx's master (root) opens the access and error logs and newsyslog (root) rotates
   (F16, F46); in `ssl/`, which the vhost checker reads as root (F68); in `filemanager_backups/` and in place of
   `public_html/`, which the file manager opens by path (F20, F21, F55). The file manager also ran as root whenever
   the jail's pool file was missing or a link: the jail decided who ran it (F20, F21, F55).
2. **Mount points checked, then used by path.** `PhpJails.mountPoint` checks each folder on the way for links, then
   mount(8), `createDirectory`, `setOwner`... resolve the path again: a folder swapped for a link in between sends the
   mount or the chown onto a host folder (F13, F31, F64).
3. **Identity and provenance taken from what the attacker writes.** A site's user found by its GECOS comment, which
   every user may change with chpass (F25, F61); a cron job moved into a site's crontab from another site's own crontab
   (F8); a crontab read in a jail installed elsewhere at the panel's start (F34); crontabs read whole (F69); jail
   datasets with setuid on (F62).

## The design

### Stage 1: identity, provenance, limits (F8, F25, F34, F61, F62, F68, F69)

- **A site's user** is the account with the panel's name rule, the comment `Panel site <domain>` *and* the home
  directory `/home/panel/<domain>`. chpass(1) lets a user change its full name but not its home directory ("home
  directory" is a root-only field), so the home directory is the panel's own record of which site an account belongs
  to. The same rule everywhere: `siteUserOf`, `sitesByUser`, `CronAllow`.
- **The panel's own users** (`daemoxcp_web`, `daemoxcp_work`) are never a site's user nor a person for crontab(1).
- **Cron moves** only out of crontabs of root (uid 0) and of the server's people (uid from 1000, a real shell, not a
  site's user, not the panel's): a line in a site user's crontab naming another site is never moved there (F8).
- **At the panel's start** a site user's crontab follows its site only out of the host's crontabs; one found in a jail
  where the site's PHP does not run is left there and said in the log, never installed elsewhere (F34). Moving a site
  out of a jail still takes its crontab: that jail held the site, so its root could already run anything as the site.
- **Crontabs read with a ceiling**: the bytes and lines the panel itself writes at most (CronEdits' limits); a larger one
  is shown as too large, never parsed. The sites' list is read once per listing (F69).
- **Certificates** read only as regular files, opened without following a link, at most 1 MB (F68): the SSL
  diagnostics, the vhost checker, the edit page, the parent's certificates, and the parent's key a new subdomain copies.
  openssl runs only on a path that was a regular file a moment before; stage 2 takes `ssl/` out of the jail, which closes
  the moment in between.
- **Jail datasets with setuid=off** (new jails, and the existing ones at the panel's start, `zfs set`, which applies to
  the mounted file system at once: measured on the VM): PHP-FPM's master starts as root and needs no setuid program, and
  a setuid file left by the jail's root no longer gives root to whoever runs it from the host's path (F62). What a site's
  PHP loses in the jail: su, passwd, crontab, ping, and PHP's mail() through the local dma (setgid), none of which it
  may use anyway: its mail goes through an external SMTP (port 25 is closed to the sites' users by pf), its crontab is
  the panel's to write.

### Stage 2: the jail sees only what the site's PHP needs (F13, F16, F20, F21, F31, F46, F55, F64)

- **Three mounts per site instead of the whole folder**: `public_html/`, `tmp/` and a new `site_logs/` (the site's own
  logs: `php_errors.log`, `cron.log`), read-write and **nosuid** (measured on the VM: a setuid `id` in a site's folder
  mounted without nosuid gave root to nobody inside the jail; with nosuid, nothing). `logs/` (nginx's), `ssl/`,
  `errors/`, `filemanager_backups/` and the site's folder itself stay on the host, out of the jail's reach. Each mount
  is checked with `mount -p` once made: one that is not where it was asked is taken down and the move undone. A new
  site has no `tmp/` yet: the move makes it (its user's, 700, never through a link) with `site_logs/` before mounting
  them (until 05/12/2026 every new site failed there on a server whose sites all run in jails, and was taken away again).
  The site's folder gets its rights (root:www 751) before the mounts too: the jail's copy of every folder on the way to
  a mount point takes the host's owner and rights, and a new site's folder is root's alone until its isolation ends
  (until 05/12/2026 a new site's copy in the jail was root's alone, and its PHP answered "File not found." until the
  panel's next start).
- **The site's own logs** in `site_logs/`, the site user's folder (750, the logs 640), rotated every night by newsyslog
  **as the site's user**: one file per site, root's, `/usr/local/etc/daemoxcp-site-logs/<site>.conf`, run every hour
  by `/usr/local/etc/cron.d/daemoxcp-site-logs` with `newsyslog -r` (newsyslog's own times decide, as for root's).
  Root's newsyslog keeps only nginx's logs, in `logs/`, which nobody but root writes. `logs/php_errors.log` and
  `logs/cron.log` are links into `../site_logs/`, so jobs and pools written with the old path keep writing (as the
  site's user: nobody root follows them); a log of before found there as a file is kept as `<name>.before-site-logs`.
  In the jail, the site's own `logs/` (root and its group, 750) holds the same two links.
- **Pinned mount points**: every folder from the jail's root to a mount point is reached by descriptors, checked to be
  a folder, given the system flag `sunlnk` from the host, and checked again once the flag is on. Root in a jail cannot
  clear it (allow.chflags is off: measured on the VM, mv of the folder or of one above it, rmdir and chflags all
  refused; a link in its place needs the folder gone first), so from then on the path cannot change: mount(8), mkdir, chown and chmod land where they were checked. A link on the way is refused
  and not pinned; something mounted on the way is refused; the mount point already mounted with this very host folder
  (every start) is left as it is, the host's folder never flagged.
- **The guard**: at every start, at each isolation or "Fix permissions" and before a site's mounts, the links, FIFOs,
  sockets and devices a jail's root could have left where only root writes are removed by name inside the open folder,
  never followed: in the site's folder those with the name of one of its folders (anything else there is the
  administrator's), in `logs/` all but the two log links, in `ssl/` all, and in `site_logs/` (the site's own, where
  the jail's root writes too) those with the name of one of its two logs, which are then made again.
- **The file manager and the site backups** run as the site's user whenever the site has one, wherever its PHP runs;
  root only for a site without a user of its own. Nothing in the jail decides it any more (it was the jail's pool file).
- **At the panel's start** (once the jails run) each site still mounted whole gets its three mounts instead: its whole
  folder unmounted (if busy, the jail's PHP-FPM stopped first, then forced), the guard and `site_logs/`, the three
  mounts, its pool written again with its errors in `site_logs/`, PHP-FPM started again. The site's PHP stops for a few
  seconds. A site whose whole folder will not unmount even forced stays as it was and is said in the log, the next
  start tries again; a site that fails after it (a mount refused) is said and stays without PHP in that jail until the
  next start: the whole folder is never mounted again. Either way the jail's PHP-FPM is started again for its other
  sites.

Done on 05/12/2026: tests SiteJailMountsTest (new; in PHP's real jail on the VM with -De2e.vm=yes), SitePhpTest,
SiteUserTest, SafeTreeRaceTest, VhostStage1Test, SiteFilesTest, PhpJailsTest.

## Risks that remain

- A file a jail's root makes setuid in a site's `public_html` lives on the host's file system; it is mounted nosuid in
  the jail, and on the host only a process running as that site's user, or as www, could execute it from the host's
  path, and none does.
- Until the panel's start moved a site to its three mounts, its whole folder was the jail's: a key in its `ssl/` could
  have been read by the jail's root. A site whose jail may have been taken over should get a new certificate and key.
- Moving a site out of a jail takes its crontab and its files, as written by that jail: the site was the jail's, so its
  root could already act as the site.
- The pinned folders stay in the jail after a site leaves it (empty, the jail's root cannot remove them); the jail's
  own removal destroys its dataset with them. With the host's securelevel above 0 the host's root cannot set the flag
  either, and a site cannot go into a jail: the move says why.
- The flag on the jail's `/home`, `/var` and `/var/run`: sunlnk forbids only removing or renaming that folder itself,
  never what is made inside it, nor its owner and mode. An update of the jail's system or packages that wanted to
  remove or rename one of them would fail; not measured with an update that does (none so far).
- newsyslog run as a site's user stops at a log it cannot read (a link the jail's root left in `site_logs/`, measured):
  nothing of anyone else's is read, the site's other log is rotated all the same, compression waits until the next
  start's guard (or "Fix permissions") has put the file back.
