<div align="center">

<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/daemoxcp-web-logo-dark.svg">
    <img src="docs/images/daemoxcp-web-logo-light.svg" alt="DaemoxCP Web" width="360">
  </picture>
</h1>

**Un pannello di controllo nativo per l'hosting web — per il sistema operativo [FreeBSD](https://www.freebsd.org)®.**

nginx · PHP-FPM · MySQL · Apache Kafka® + Debezium · fail2ban · Cloudflare

<sub>FreeBSD is a registered trademark of The FreeBSD Foundation. DaemoxCP non è affiliato alla FreeBSD Foundation, né da essa sponsorizzato o approvato. Gli altri nomi appartengono ai loro titolari: [TRADEMARKS.md](TRADEMARKS.md).</sub>

`solo FreeBSD 15.1+` · `amd64 / arm64` · `Java 25` · `AGPL-3.0` · `niente Docker, niente strato Linux` · `accesso senza password`

<a href="https://buymeacoffee.com/pietrogdamico"><img alt="Offrimi un caffè" src="https://img.shields.io/badge/Buy%20me%20a%20coffee-FFDD00" /></a>
<a href="https://www.paypal.com/paypalme/pietrogdamico28"><img alt="Dona con PayPal" src="https://img.shields.io/badge/PayPal-donate-00457C" /></a>
<a href="https://www.patreon.com/cw/pietrogdamico"><img alt="Dona con Patreon" src="https://img.shields.io/badge/Patreon-donate-000000" /></a>

[Novità su Telegram](https://t.me/DaemoxCP) · [Chat su Telegram](https://t.me/DaemoxCPchat)

[English](README.md) · **Italiano**

Scritta: 17 novembre 2026 · Ultima modifica: 30 dicembre 2026

<img src="docs/screenshots/it/home.png" alt="La dashboard di DaemoxCP Web: i servizi, i siti e cosa c'è da fare sul server" width="900">

</div>

> [!IMPORTANT]
> **DaemoxCP Web gira su FreeBSD, e solo su FreeBSD 15.1 o successivo.** È costruito attorno al sistema base di
> FreeBSD: `pkg`, `rc.d`, `pf`, `bectl`, `freebsd-update`, `newsyslog`. Non gira su Linux, macOS, altri BSD o
> FreeBSD 14 e precedenti, e non è previsto che ci giri.

> [!NOTE]
> DaemoxCP Web è il fratello di [DaemoxCP Mail](https://github.com/DaemoxCP/DaemoxCP-mail), fatto allo stesso
> modo: la 1.0.0 è la sua prima release pubblica.

---

## Indice

- [Che cos'è](#che-cosè)
- [Che cosa fa](#che-cosa-fa)
- [Screenshot](#screenshot)
- [Requisiti](#requisiti)
- [I programmi](#i-programmi)
- [Sicurezza](#sicurezza)
- [Che cosa cambia sul tuo server, e come toglierlo](#che-cosa-cambia-sul-tuo-server-e-come-toglierlo)
- [Installazione](#installazione)
- [Tenerlo aggiornato](#tenerlo-aggiornato)
- [Kafka e Debezium](#kafka-e-debezium)
- [Da FreeBSD Web Panel](#da-freebsd-web-panel)
- [Riferimento](#riferimento)
- [Sostieni il progetto](#sostieni-il-progetto)
- [Autore e licenza](#autore-e-licenza)

---

## Che cos'è

DaemoxCP Web trasforma un server FreeBSD in un hosting web e lo gestisce da un pannello. Installa nginx e MySQL dai
pacchetti di FreeBSD, e PHP in jail di FreeBSD, una per versione, ognuna coi pacchetti ufficiali di quella versione;
crea i siti, dà a ogni sito il suo utente di sistema e la versione di PHP che sceglie, e gestisce database,
certificati e copie di sicurezza. Per i siti che lo chiedono aggiunge la cattura delle modifiche da MySQL a Kafka con Debezium.

È **nativo**: ogni servizio è il pacchetto di FreeBSD, sotto `rc.d`, con la configurazione in `/usr/local/etc`. Ciò che è dei
siti (i loro file, la loro configurazione di nginx, i certificati di MySQL) sta in `/home/panel`, che non è nei boot
environment: tornare a un sistema di prima li lascia come sono. I database, in `/var/db/mysql`, in un'installazione normale ci
sono dentro, e tornano indietro col sistema: `daemoxcp-web-update rollback --full` ci porta quelli di oggi, un `bectl activate`
scritto a mano no. È **prudente**:

- le configurazioni di nginx, PHP-FPM, MySQL e del firewall le controlla, prima di usarle, il programma che le legge
  (`nginx -t`, `php-fpm -t`, `mysqld --validate-config`, `pfctl -nf`);
- un sito che non partirebbe viene rimesso com'era;
- eliminare un sito non cancella mai i suoi file.

---

## Che cosa fa

**Siti**
- **Siti su nginx, disegnati da un solo modello**: le impostazioni di ogni sito (i suoi nomi, da dove viene il suo
  certificato, HSTS, le intestazioni, la cache, le impostazioni degli errori PHP) stanno nel database del pannello, e il
  suo file di nginx viene disegnato da quelle, controllato, provato con `nginx -t` e rimesso com'era se nginx lo
  rifiuta. Le ultime tre copie di ogni file restano fuori dalla cartella di nginx. Un file che modifichi a
  mano resta come l'hai scritto, e una modifica fatta nella pagina entra solo nelle sue righe (vedi
  [Quello che cambi a mano resta](#quello-che-cambi-a-mano-resta)). Creare, modificare, disegnare di nuovo, controllare,
  cache dei file statici e impostazioni degli errori PHP per sito.
- **L'HTTPS di oggi su ogni sito**: HTTP/2; il profilo TLS intermedio di Mozilla (TLS 1.2 e 1.3, solo con forward
  secrecy, e lo scambio di chiavi post-quantistico X25519MLKEM768 dove l'OpenSSL di nginx lo ha); la catena del
  certificato inviata davvero; l'OCSP stapling quando il certificato indica un responder; HSTS per due anni con i
  sottodomini (l'elenco preload scelto sito per sito) e le solite intestazioni di sicurezza (la pagina del sito può spegnere
  `X-Content-Type-Options`, `Referrer-Policy` e `X-Frame-Options`, per un sito che mette le sue); l'indirizzo vero del
  visitatore dietro Cloudflare.
- **Certificati di Let's Encrypt tramite il DNS di Cloudflare**, senza la porta 80: acme.sh gira con un utente suo,
  `acme`, che non ha mai né il token di Cloudflare né la chiave privata di un sito (il pannello scrive e toglie da sé i
  record TXT, e fa la chiave e la richiesta come root). Li rinnova il pannello. La scadenza di ogni certificato si vede
  nell'elenco dei siti, nella pagina del sito e nel rapporto periodico, che nomina quelli che scadono entro 21 giorni.
  Un certificato tuo, incollato e controllato con la sua chiave e i suoi nomi, o quello del sito padre (la cui chiave la
  copia il server, mai la pagina), funziona ancora.
- **Un sito nuovo in un solo lavoro**: il modulo chiede il nome, gli alias, la versione di PHP e da dove viene il
  certificato; tutto viene controllato prima di fare qualcosa, con Let's Encrypt il certificato viene per primo, e
  qualunque errore disfa tutto. **Eliminare un sito** archivia il suo file di nginx, il suo pool di PHP e il suo
  crontab, toglie il suo utente di sistema e i record di Cloudflare da cui non dipende nient'altro; la sua cartella resta, chiusa
  a tutti tranne root.
- **Le pagine dei siti girano senza root**: nella parte di lavoro del pannello, come `daemoxcp_work`. Root fa per loro
  solo un elenco chiuso di operazioni, ognuna controllata, al massimo una volta per richiesta, e scrive le loro righe
  del registro di controllo. Cloudflare e i name server li interroga la parte di lavoro, mai root (misurato coi
  contatori di pf: root non manda loro nessun pacchetto).
- **Un utente di sistema per ogni sito**: il PHP di ogni sito gira in un suo pool PHP-FPM, nella jail della sua
  versione di PHP, con quell'utente, col suo socket, i suoi file temporanei, le sue sessioni e i suoi registri. Un sito non legge i file di un altro, né la
  propria chiave TLS. I suoi cron girano con lo stesso utente.
- **Gestione file**, limitata ai file del sito: cercarli per nome, modificarli, caricarli (fino a 4 GB l'uno, anche
  trascinandoli sulla pagina), scaricarli, spostarli, copiarli, rinominarli ed eliminarli, uno o più insieme; aprire un
  archivio `.zip`; tornare a una delle ultime 10 versioni di un file salvato o sostituito dal pannello. Lavora come utente
  del sito, non come root, quindi può fare solo quello che potrebbe fare il sito stesso. Mostra i collegamenti simbolici
  ma non li apre e non ci passa mai attraverso: cancellare una cartella cancella i collegamenti che contiene, mai quello a
  cui puntano.
- **Permessi dei file**, a parole (normali, privati, sola lettura, bloccata) o uno per uno, per un elemento o per tutto
  ciò che c'è in una cartella. Il pannello rifiuta quelli che farebbero scrivere il server web o leggere un altro sito,
  dice quali elementi sono più aperti di così e li chiude con un pulsante. Un file sostituito tiene i permessi che aveva.
  Ogni notte il pannello li guarda tutti da solo e chiude quelli troppo aperti; quello che hai chiuso di più resta chiuso.
- **Utenti FTP**, per chi lavora su un sito con un programma FTP; spento finché non lo accendi. Ognuno ha un nome suo, una
  password che crea il pannello e che si vede una volta sola, e vede solo i file pubblici del suo sito, o una loro cartella.
  Sempre cifrato (FTP con TLS esplicito), con un certificato Let's Encrypt per un nome tutto suo o con quello del server.
  Dici tu da quali indirizzi IPv4 e IPv6 può entrare ogni utente; per tutti gli altri le porte non rispondono.
- **Copie dei siti**. L'utente del sito archivia le sue cartelle e root aggiunge solo `ssl/`; i collegamenti restano
  collegamenti. Gli archivi li legge solo root; i dump SQL e i file SQL da importare, la parte di lavoro del pannello.
- **Cron**: i lavori del sito, col registro di ogni esecuzione. Il crontab di root, e quello di ogni altro account
  con uid 0 (come `toor` di FreeBSD), si vede ma in sola lettura: ogni sua riga sarebbe un comando come root. Lo stesso
  vale per quello dell'utente della parte web, `daemoxcp_web`: le sue righe girerebbero come la parte web del pannello.
- **PHP**: la configurazione di PHP-FPM, come testo. Il processo principale di PHP-FPM gira come root, quindi le righe
  che gli farebbero caricare o aprire qualcosa vengono rifiutate, col numero di riga: un'estensione con un percorso o
  non installata, `extension_dir`, un preload, `include`, registri fuori da `/var/log`, un utente del pool diverso da
  `www`.
- **Versioni di PHP, ognuna in una jail tutta sua** ([PHP-JAILS.md](docs/design/PHP-JAILS.md)): su FreeBSD due versioni di PHP
  non si possono installare insieme, quindi ogni versione che i siti possono scegliere ha una jail completa, un FreeBSD
  intero con quel PHP dentro, in un dataset ZFS tutto suo. La pagina PHP le installa e le rimuove: il sistema base di
  FreeBSD della release, il cui SHA-256 è confrontato con l'elenco che FreeBSD firma (il pacchetto
  `freebsd-release-manifests`; per una release così nuova che l'elenco non ce l'ha ancora, con quello accanto al file scaricato,
  che non è firmato, e il registro lo dice), aggiornato alla patch dell'host, i pacchetti della versione
  con le estensioni che ha il PHP dell'host, avviata a ogni boot. Le versioni offerte sono le due definitive più nuove
  nel repository di FreeBSD.
- **Ogni sito sceglie la sua versione di PHP** dalla sua pagina: «Predefinita (PHP 8.4)», che segue la versione
  predefinita, oppure una versione fissa, oppure, finché i siti non sono passati, il PHP del server. Nella jail il sito
  ha il suo utente con gli stessi UID e GID, solo le sue `public_html`, `tmp` e `site_logs` montate allo stesso
  percorso, senza setuid (mai i suoi log, le sue chiavi, né le cartelle degli altri siti), il suo pool, e la cartella del socket di MySQL in sola lettura. Lo spostamento: prima il pool
  nuovo, poi nginx provato e ricaricato, il pool vecchio tolto solo quando i worker di nginx di prima hanno finito:
  nessuna richiesta persa (misurato: 120 richieste durante ogni spostamento, tutte con risposta). Il primo sito che
  passa in una jail sposta il socket di MySQL in `/var/run/mysql/mysql.sock` (MySQL riavviato una volta; il socket
  predefinito di PHP lo indica, sul server e nelle jail, e gli altri client di MySQL lo leggono dalla sua configurazione).
- **Tutti i siti nelle jail, con un passo guidato** dalla pagina PHP: la jail della versione predefinita creata se non
  c'è, ogni sito che gira sul PHP del server spostato su «Predefinita» uno alla volta con lo stesso spostamento, poi il
  PHP-FPM del server spento e fermato; da lì un sito nuovo va direttamente nella jail della versione predefinita, e il
  PHP del server non è più una scelta (anche il server la rifiuta). Un sito che non si sposta resta dov'era, indicato per
  nome, e per lui il PHP-FPM del server resta acceso. La strada di ritorno, finché il PHP del server è installato,
  riporta indietro tutti i siti. Lo stato e i pulsanti di PHP-FPM nella Home seguono: dopo lo spostamento sono quelli
  delle jail. Ogni passo è nel registro di audit.
- **Il server senza PHP**: quando ogni sito gira in una jail, la pagina PHP propone di togliere i pacchetti del PHP del
  server (rifiutato finché un sito è ancora lì, il suo PHP-FPM gira, la jail della versione predefinita non è avviata, o
  un altro pacchetto ne ha bisogno, indicato per nome). Prima la sua configurazione viene messa da parte nella cartella
  di root, e a ogni fallimento i blocchi dei pacchetti tornano come prima; la via di ritorno reinstalla gli stessi
  pacchetti con la loro configurazione e i loro blocchi, con il suo PHP-FPM spento. Da lì la jail di una versione nuova
  prende estensioni e php.ini dalla jail della versione predefinita (le impostazioni scelte dalla pagina PHP), o quelli
  del pannello se non ce n'è. Un server nuovo non ha mai PHP: il passo 3 del menu del terminale installa nginx e crea la
  jail della versione predefinita (PHP 8.4), e anche un server senza MySQL mette i suoi siti nelle jail (installare
  MySQL dopo dà loro il suo socket).
- **La pagina PHP per versione**: in cima si sceglie quale PHP (quello del server, la jail di ogni versione, con
  Predefinita e quanti siti serve ciascuno) e ogni controllo agisce sul PHP scelto: php.ini e le impostazioni rapide
  (controllati con le estensioni di quella versione), le estensioni (`pkg -j`), OPcache, il registro degli errori, le
  copie di prima, lo stato di PHP-FPM, riavvio e ricarica. Lì si sceglie la versione predefinita: i siti su Predefinita
  la seguono uno alla volta, e se uno non può torna la predefinita di prima. Il pannello legge e scrive i file di una
  jail da fuori senza mai seguire un collegamento che la jail potrebbe averci messo, e cambia utenti e rc.conf della
  jail da dentro. Ogni modifica è nel registro di audit, anche i pulsanti dei servizi della Home.
- **Il cron di ogni sito dove gira il suo PHP**: un sito in una jail ha il suo crontab in quella jail, eseguito dal cron
  della jail come l'utente del sito con il PHP della jail. La pagina Cron lo legge e lo scrive lì e lo dice, «Esegui
  ora» lo esegue lì, e quando un sito si sposta il suo crontab lo segue (installato nel posto nuovo prima di essere tolto
  dal vecchio). Ogni jail ha cron acceso con un crontab di sistema del pannello (solo la rotazione dei registri) e il
  suo elenco di chi può usare crontab.
- **Gli aggiornamenti delle jail di PHP** nella pagina Aggiornamenti: per ogni jail il suo FreeBSD accanto a quello del
  server, i pacchetti da aggiornare e quelli vulnerabili; «Aggiorna» fa prima una snapshot ZFS della jail, porta il suo
  FreeBSD al livello di patch del server (`freebsd-update -j`) e i suoi pacchetti in pari (`pkg -j`), e ricarica il suo
  PHP-FPM senza perdere richieste. Se un passo non riesce, la jail torna alla snapshot; «Torna qui» la riporta indietro a
  mano, tenendo i crontab dei siti. Quando il server passa a una release di FreeBSD più nuova, «Passa alla release» ci
  porta anche la jail (`freebsd-update -j -r`, con una configurazione del pannello che non si ferma mai a fondere i file,
  così quelli che il pannello ha cambiato nella jail restano come sono; fra due versioni maggiori i suoi pacchetti
  reinstallati per la nuova), dopo una snapshot e con la stessa via di ritorno.
- **Cloudflare**: i record DNS seguono i virtual host. Un sottodominio nuovo riceve tutti i record di indirizzo del
  padre, l'A e l'AAAA, ognuno col suo stato proxy. Eliminando un sito si tolgono solo i record da cui non dipende
  nient'altro: niente che serva la posta, un altro sito o una regola SPF.

**Database**
- **Database e utenti** MySQL, con password generate e i privilegi che servono a ogni utente. *Rivela la password* ne fa
  rivedere una: un utente alla volta, dopo la conferma che sei tu, con una riga nel registro delle attività ogni volta.
- **Importazione ed esportazione SQL**, **svuotare un database**, il **controllo delle chiavi primarie** (le tabelle
  senza chiave primaria rompono replica e CDC).
- **Configurazione di MySQL**: chi lo raggiunge da fuori (solo questa macchina, un elenco di indirizzi e nomi, tutti), TLS per MySQL, e le impostazioni che servono a Kafka/Debezium.
- **Passaggio da MySQL 8.0 a 8.4**, con una copia per tornare indietro.

**Kafka**
- Kafka 4 (KRaft, senza ZooKeeper) e Kafka Connect con **Debezium**, per la cattura delle modifiche da MySQL.
- Connettori da modelli pronti, impostazioni del broker e della memoria, avanzamento e spazio degli snapshot,
  diagnosi e riparazione, manutenzione e aggiornamenti, azzeramento completo. Ogni connettore entra in MySQL con un
  utente suo, e gli utenti dei siti non hanno diritti di replica ([Kafka e Debezium](#kafka-e-debezium)).

**Server**
- **Aggiornamenti** di FreeBSD e dei pacchetti, con i pacchetti dell'hosting protetti da un semplice `pkg upgrade`,
  il ramo dei pacchetti (`quarterly` o `latest`), e il passaggio a una nuova release di FreeBSD.
- **fail2ban** a guardia dell'accesso al pannello, e **blocchi a mano** di un indirizzo per il tempo che scegli; il **vero indirizzo del client** dietro Cloudflare, l'**avvio
  automatico** del pannello, i **riavvii** programmati, i **rapporti periodici** via email.
- **Il rapporto periodico** (*Impostazioni* › *Rapporto periodico via email*): prima quello che c'è da fare, in ordine
  di urgenza, poi lo stato del server. Parte ogni giorno, ogni lunedì o il primo del mese, all'ora che scegli, nell'ora
  del server, attraverso un server SMTP che scegli tu: TLS o STARTTLS col certificato verificato, in chiaro solo verso
  questa macchina. Se in quel momento il pannello era spento, parte una volta appena torna. Un errore si riprova sei
  ore dopo, e un rifiuto definitivo (un 5xx) al prossimo appuntamento. *Invia adesso* ne manda uno subito senza spostare
  la pianificazione. Ogni cambio delle impostazioni e ogni invio finiscono nel registro di controllo.
- Accesso senza password: **passkey** (WebAuthn), codici monouso via email, o un codice dalla console del server.
  Amministratori con ruoli.
- Interfaccia in **italiano e inglese** (un'altra lingua è un file in più: vedi [Lingue](#lingue)).

**Che cosa non fa**
- **Non è un server di posta, né un server DNS, né un firewall per una rete.** Per la posta c'è
  [DaemoxCP Mail](https://github.com/DaemoxCP/DaemoxCP-mail), su un server tutto suo.
- **La funzione `mail()` di PHP non funziona nei siti.** La porta 25 è chiusa per loro apposta, così un sito a cui hanno rubato
  una password non può mandare spam dal tuo indirizzo. Un sito spedisce attraverso un fornitore SMTP, sulla 465 o sulla 587,
  con una libreria che si autentica (PHPMailer, Symfony Mailer, un plugin di WordPress).
- **Nessuna pagina per le direttive di nginx tue.** Una riscrittura o un'intestazione che il pannello non ha, la scrivi tu nel file del
  sito con il tuo editor: resta lì (vedi [Quello che cambi a mano resta](#quello-che-cambi-a-mano-resta)), e `nginx -t` lo lanci tu.
- **Una jail per ogni versione di PHP, non una per ogni sito.** Dentro una jail i siti sono separati dai loro utenti, dai
  permessi e da ciò che è montato; la jail tiene PHP lontano dal server. Le jail usano la rete del server
  (`ip4 = inherit`, `ip6 = inherit`): che cosa può raggiungere un sito lo decide `pf`, per utente.
- **Gestisce un server solo**: niente cluster, niente rivenditori, niente account per i clienti.
- **Non è ancora nei ports di FreeBSD**: arriva dalle release di questo repository, firmate. `pkg` non lo conosce, e non c'è una
  pagina di manuale. Su un sistema base installato a pacchetti (pkgbase) gli aggiornamenti di FreeBSD restano a te.
- **Non fa la copia di sicurezza del server.** Fa copie di un sito e di un database quando le chiedi, sullo stesso disco: quelle
  tenute altrove le organizzi tu.

---

## Screenshot

<table>
<tr>
<td width="50%"><img src="docs/screenshots/it/login.png" alt="Pagina di accesso: passkey, un codice via email, o un codice dalla console del server"><br><sub>Accesso: una passkey, un codice via email, o un codice dalla console del server. Nessuna password.</sub></td>
<td width="50%"><img src="docs/screenshots/it/sites.png" alt="Pagina dei siti: ogni sito con la sua versione di PHP e il suo certificato"><br><sub>Siti: ognuno con la sua versione di PHP e il suo certificato.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/it/site.png" alt="La pagina di un sito: la sua versione di PHP, come PHP mostra gli errori e la cache dei file statici"><br><sub>La pagina di un sito: la versione di PHP, come PHP mostra gli errori, la cache dei file statici.</sub></td>
<td><img src="docs/screenshots/it/files.png" alt="File manager: le cartelle di un sito ad albero, i suoi file in una tabella con chi può aprirli, e cosa si può fare con quelli scelti"><br><sub>File: le cartelle ad albero, chi può aprire ogni file, e cosa fare con quelli scelti.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/it/ftp.png" alt="Pagina degli utenti FTP: il server FTP con come collegarsi, e ogni utente col suo sito, la sua cartella e gli indirizzi da cui può entrare"><br><sub>Utenti FTP: chi può lavorare su un sito con un programma FTP, da quali indirizzi, sempre cifrato.</sub></td>
<td><img src="docs/screenshots/it/php.png" alt="Pagina PHP: ogni versione in una jail tutta sua, coi siti che serve"><br><sub>PHP: ogni versione in una jail tutta sua, e i siti che serve.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/it/databases.png" alt="Pagina dei database: database e utenti di MySQL"><br><sub>Database: database e utenti di MySQL.</sub></td>
<td><img src="docs/screenshots/it/updates.png" alt="Pagina Aggiornamenti: Aggiorna il server, FreeBSD, i pacchetti e le jail di PHP"><br><sub>Aggiornamenti: tutto il server in un solo lavoro, con la protezione e la strada del ritorno.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/it/server.png" alt="Pagina Server: il controllo dell'installazione, il riavvio programmato, i limiti di ogni sito e l'avvio automatico del pannello"><br><sub>Server: il controllo dell'installazione, il riavvio programmato, i limiti di ogni sito e l'avvio automatico del pannello.</sub></td>
<td><img src="docs/screenshots/it/home-dark.png" alt="La dashboard col tema scuro"><br><sub>Tema scuro.</sub></td>
</tr>
<tr>
<td><img src="docs/screenshots/it/security.png" alt="Pagina Fail2ban: gli indirizzi bloccati, i blocchi automatici, cosa chiude un blocco e gli indirizzi mai bloccati"><br><sub>Fail2ban: chi è bloccato e per quanto, cosa chiude un blocco, chi non viene mai bloccato.</sub></td>
<td align="center"><img src="docs/screenshots/it/mobile-home.png" alt="La dashboard sul telefono" width="260"><br><sub>Sul telefono.</sub></td>
</tr>
</table>

<sub>Screenshot da un server di prova con domini di prova (`*.test`). Gli indirizzi sono quelli riservati alla
documentazione (`203.0.113.0/24`, `2001:db8::/32`).</sub>

---

## Requisiti

| Cosa | Serve |
|---|---|
| Sistema operativo | **FreeBSD 15.1-RELEASE o successivo**, amd64 o arm64. Nient'altro. FreeBSD 15.0 ha finito il suo supporto il 30 settembre 2026 e non riceve più correzioni di sicurezza. Nell'installatore di FreeBSD scegli **Distribution Sets**: su un sistema di base installato come *Packages* (pkgbase) il pannello funziona, ma gli aggiornamenti di FreeBSD li installi tu. |
| File system | **ZFS**: la jail di ogni versione di PHP è un dataset ZFS, con una snapshot prima di ogni aggiornamento; gli aggiornamenti del pannello usano gli ambienti di avvio (boot environment). Senza ZFS le jail vengono rifiutate. |
| Disco | oltre ai siti e a MySQL, circa 550 MB per la jail di ogni versione di PHP (un FreeBSD intero e quel PHP). |
| Memoria | almeno 2 GB, e quella che serve ai tuoi siti e a MySQL. Con Kafka 8 GB: Kafka e Kafka Connect prendono un ottavo della memoria ciascuno quando vengono installati, e Connect lavora meglio con 1–2 GB (la pagina *Kafka* cambia tutti e due). |
| Rete | un indirizzo pubblico. IPv4, o IPv4 e IPv6, è la strada più semplice; con il solo IPv6 i siti funzionano lo stesso, ma GitHub non ha un indirizzo IPv6: i file del pannello si scaricano su un altro computer e si copiano sul server. |
| Cloudflare | **consigliato, non obbligatorio** (basta il piano gratuito). Con il dominio di un sito su Cloudflare il pannello ne scrive i record DNS e ne chiede e rinnova il certificato Let's Encrypt. [Senza Cloudflare](#senza-cloudflare) dice che cosa cambia. |
| Accesso | root, da un tuo utente con una chiave SSH. |
| Java | OpenJDK 25 (`pkg install openjdk25`). |
| Un nome per il pannello | le passkey vogliono che il pannello si raggiunga con un nome, non con un indirizzo IP. |

DaemoxCP è provato su macchine virtuali in [UTM](https://mac.getutm.app) (open source); il suo autore lo usa su server
di Hetzner, dietro Cloudflare. Non serve nessuna delle tre cose: va bene qualunque server o macchina virtuale con ciò
che dice la tabella.

---

## I programmi

| Programma | Ruolo | In ascolto su |
|---|---|---|
| **nginx** | i siti | 443; 80 solo per mandare `http://` su `https://`, se acceso |
| **PHP-FPM 8.4, 8.5** | una jail di FreeBSD per versione; un pool per sito, nella jail della sua versione, con l'utente del sito | socket Unix nelle jail |
| **MySQL 8.4** | i database dei siti | 3306 (locale; da fuori solo come scegli nella pagina MySQL) |
| **Kafka 4 (KRaft)** | broker e controller in un solo processo | 9092, 9093 |
| **Kafka Connect + Debezium** | cattura delle modifiche da MySQL | 8083 |
| **fail2ban** | ban dal registro degli accessi al pannello, e da quello del server FTP quando è acceso | — |
| **pure-ftpd** | gli utenti FTP dei siti, chiuso in una jail; solo se acceso | 21, 2100-2199 |
| **DaemoxCP Web** | il pannello | 2096 |

---

## Sicurezza

| Cosa | Gira come | Note |
|---|---|---|
| **DaemoxCP Web**, parte root | `root` | Gestisce la macchina: pacchetti, servizi, siti, utenti. Decide anche l'accesso: verifica le passkey e i codici, tiene le sessioni e scrive gli amministratori. Non apre nessuna porta di rete: serve solo la parte web, su un socket unix (`/var/run/daemoxcp-web/root.sock`, che apre solo l'utente della parte web) |
| **DaemoxCP Web**, parte di lavoro | `daemoxcp_work` | Le pagine che non hanno bisogno di root passano qui, un'area alla volta (ROOT-REDUCTION.md; per ora gli account Cloudflare, le pagine dei database, l'importazione ed esportazione SQL, i connettori della pagina Kafka, con la loro creazione ed eliminazione, topic e preset, le letture della pagina MySQL, le pagine dei siti e il gestore dei file): il loro codice gira come questo utente, coi soli segreti che gli servono, così un difetto lì dà questo utente, non root. Quello per cui serve ancora root (una riga del registro di controllo, la conferma con passkey, un file da importare che root ha lasciato illeggibile) lo chiedono su un socket di root solo per loro (`/var/run/daemoxcp-web-ops/ops.sock`), e solo mentre è in corso la richiesta dell'amministratore che lo richiede o, per il lavoro che quella richiesta ha avviato, entro 30 minuti dalla sua fine. Non apre nessuna porta di rete: la parte root le inoltra le richieste che ha già controllato, su un socket unix suo (`/var/run/daemoxcp-web-work/work.sock`, che apre solo root), con chi ha fatto l'accesso, mai la sessione. Se non parte, le sue pagine lo dicono col motivo, e niente torna a root |
| **DaemoxCP Web**, parte web | `daemoxcp_web` | La porta del pannello (2096), la pagina d'accesso e le pagine del menu, chiedendo alla parte root se ogni sessione è valida. Di chi non ha fatto l'accesso arrivano alla parte root solo le richieste dell'accesso stesso (la risposta della passkey, il codice digitato), controllate dall'elenco chiuso; ogni altra richiesta ci arriva solo con una sessione valida |
| nginx master | `root` | apre le porte web, legge le chiavi TLS |
| nginx worker | `www` | servono le richieste |
| acme.sh | `acme` | chiede e rinnova i certificati Let's Encrypt dei siti; non ha mai né il token di Cloudflare né la chiave privata di un sito |
| PHP-FPM master | `root` della jail della sua versione | non esegue pagine: crea il pool e il socket di ogni sito. La jail vede solo `public_html`, `tmp` e `site_logs` dei suoi siti, montate allo stesso percorso senza setuid, e la cartella del socket di MySQL in sola lettura |
| il pool PHP di ogni sito | l'utente del sito, nella jail | col nome preso dal dominio; possiede i file del sito |
| MySQL | `mysql` | |
| Kafka, Kafka Connect | `kafka` | |
| fail2ban | `root` | comanda pf e legge i registri |
| pure-ftpd, se acceso | `root` di una jail senza shell, poi l'utente del sito | nella jail ci sono solo il suo programma e la `public_html` dei siti con un utente FTP, da cui non si può eseguire niente; ogni collegamento diventa l'utente del sito appena è entrato |
| il programma che dice chi entra via FTP | `daemoxcp_ftp` | fuori dalla jail; legge solo l'elenco degli utenti FTP, con le password come HMAC-SHA256 con una chiave di questo server, mai le password |

**Accesso e dati**
- **Nessuna password e nessuna credenziale di fabbrica.** Un amministratore entra con:
  - una **passkey**;
  - un **codice monouso** via email;
  - un **codice di 12 cifre** dalla console del server, la strada per rientrare se si perdono passkey ed email.
- **I segreti stanno fuori dal database**, in `config/panel-secrets.properties` accanto al jar, leggibile solo da
  root. Sono:
  - la password di root di MySQL e quella SMTP;
  - le password di Kafka e quella del keystore di Debezium, dove Kafka è installato;
  - la chiave privata TLS del pannello;
  - le chiavi che cifrano (AES-256-GCM) le password degli utenti MySQL salvate e i token di Cloudflare, e la chiave
    propria dell'accesso per l'email degli amministratori.
- **La parte web ha un file di segreti suo**, `config/web-secrets.properties`, che scrive la parte root: solo la chiave
  TLS. Né le chiavi dell'accesso né la password SMTP: l'accesso lo fa la parte root, che manda anche i codici.
- **La parte di lavoro ha un file di segreti suo**, `work-config/work-secrets.properties`, che scrive la parte root:
  la chiave che cifra i token di Cloudflare e le password MySQL dei siti, la password di root di MySQL per le pagine
  dei database, e la password dell'API di Kafka Connect per i connettori. I suoi dati (`work/`, col suo database
  `work.db`: gli account Cloudflare, gli utenti MySQL dei siti) sono solo suoi, 0700; la parte root non li apre mai, e
  chiede alla parte di lavoro quello che le serve.
- **Chi prendesse la parte web non potrebbe farsi amministratore**: niente database dell'accesso, niente sessioni sue,
  nessuna voce su chi ha fatto l'accesso o ha confermato. Potrebbe agire solo mentre un amministratore vero è
  collegato, coi permessi di quello: questo limite resta finché il browser parla con la parte web.
- **La parte web non lancia nessun comando di sistema**: ogni processo del pannello parte da un punto solo, che nella
  parte web li rifiuta tutti, e una prova del repository fallisce su qualunque altro. Inoltra solo l'elenco chiuso qui
  sotto.
- **I file del pannello sono privati; ciò che lancia si comporta come all'avvio del server.**
  - Il pannello parte con umask 077 comunque venga avviato (al boot, dal suo programma di aggiornamento, dalla sua pagina): la
    imposta il suo script rc.d, e `daemoxcp_web_umask` in `/etc/rc.conf` la cambia. Ciò che scrive da sé lo legge solo
    root, a meno che non dia altri permessi apposta. Anche la sua parte web e la sua parte di lavoro restano a 077.
  - Ogni programma che lancia riceve 022, l'umask che rc dà a ogni servizio al boot: un servizio riavviato dal
    pannello, un installatore, un lavoro cron eseguito subito si comportano esattamente come dopo un riavvio del server.
  - I topic e i log di Kafka (`/var/db/kafka`, `/var/log/kafka`, 0700) e i dati di MySQL (`/var/db/mysql`, 0750) sono
    chiusi agli altri utenti della macchina a ogni avvio: i topic contengono righe dei database dei siti.
- **La parte root accetta dalla parte web un elenco chiuso**: ogni rotta coi suoi metodi, ogni valore con la sua
  forma. Quello che finisce in un comando, in un percorso o in una configurazione di root (un sito, un pacchetto, un
  database, il nome di un file, un certificato) deve avere la sua forma stretta, altrimenti la richiesta viene
  rifiutata prima di qualunque gestore.
- **Il database del pannello** (`database/daemoxcp-web.db`) è leggibile solo da root, e così `database/auth/`, con gli
  amministratori, le loro passkey e i codici monouso.
- **Certificati client MySQL, revocabili uno per uno.** Ogni account MySQL dei siti ha un certificato tutto suo
  (`configurations_files/mysql/ssl/accounts/<account>/`, 0750 e 0640, gruppo `daemoxcp_work`): il sito ne ha la sua
  copia, e l'importazione SQL del pannello si collega con quello. Un'app che ha bisogno di un certificato client
  riceve il suo, scaricato dalla pagina *SSL di MySQL*, dove ognuno si può revocare da solo: il pannello tiene una
  lista dei certificati revocati firmata dalla sua CA (`ca-crl.pem`, l'`ssl_crl` di MySQL), da quel momento MySQL
  rifiuta il certificato revocato e gli altri continuano a funzionare. Fino al 30/11/2026 il pannello teneva una copia
  dell'ultimo certificato creato, con la sua chiave, dove tutti gli utenti della macchina potevano leggerla: all'avvio
  il pannello la revoca e la toglie da solo. Con una CA importata la lista non c'è: i suoi certificati li revoca chi
  la possiede. Quando la CA del pannello cambia, il certificato client di Debezium viene rifatto con la nuova, e i
  connettori che lo usano riavviati.
- **Il pannello risponde solo al suo nome.** Gli accessi falliti vanno in `/var/log/daemoxcp-web-auth.log`, che legge
  la jail di fail2ban `daemoxcp-web-auth`. Dopo cinque fallimenti in dieci minuti l'indirizzo viene bloccato per
  un'ora (numeri e tempo [si possono cambiare](#chi-resta-fuori-fail2ban-e-i-blocchi-a-mano)):
  - in pf, su tutte le porte tranne quella di SSH, o anche su quella se scegli così;
  - dal pannello stesso, che risponde 403. Quando il nome del pannello passa dal proxy di Cloudflare, pf vede solo
    gli indirizzi di Cloudflare, mai quello del visitatore, quindi conta il blocco del pannello. Un indirizzo IPv6
    viene bloccato con tutto il suo /64;
  - da nginx su ogni sito, che per lo stesso motivo risponde 403 anche lui, se non lasci fuori i siti.
- **Le operazioni pericolose chiedono prima chi sei**: pacchetti, aggiornamenti e sistema, i servizi (PHP, MySQL,
  Kafka), le impostazioni del pannello e gli amministratori; il modulo di modifica di un sito (i suoi nomi, il suo
  certificato e la sua chiave), la sua eliminazione e la sua chiave; eliminare e scaricare una copia di un sito; gli
  utenti FTP e il loro server; gli account Cloudflare; le tue passkey e la tua email. Si
  conferma con la passkey, con un codice via email o con
  un codice dalla console del server (`java -jar daemoxcp-web.jar --access-code <nome>`); vale 5 minuti, solo per
  quella sessione. Ogni domanda ha «Annulla» per primo, così Invio ed Esc dicono no.

**Rete**
- **pf fa entrare solo ciò che serve**, scritto dal pannello a ogni avvio: SSH, sulla porta 22 e su ogni porta di sshd (lasciato
  esattamente com'era), i siti (443), il pannello (2096, solo dagli indirizzi di Cloudflare quando il suo nome
  passa da Cloudflare), e MySQL solo come dice la pagina MySQL (qui sotto). In uscita passa tutto, tranne
  ciò che i programmi dei siti non devono raggiungere: la porta 25 di qualunque server (la posta esce da un fornitore,
  sulla 465 o sulla 587), e il pannello, Kafka e il server FTP su questa macchina; e il servizio dei metadati del fornitore
  risponde solo a root. Se
  `/etc/pf.conf` ha regole tue, il pannello lo lascia com'è e lo scrive nel suo registro.
- **La porta 80 è chiusa di serie.** Dietro il proxy di Cloudflare è Cloudflare stesso a mandare `http://` su
  `https://` (*Always Use HTTPS*) e a raggiungere il server sulla 443. Per i nomi il cui DNS punta dritto al server,
  accendi *Impostazioni* › *Porta 80 (http://)*. Allora un solo server nginx sulla 80, IPv4 e IPv6, risponde a ogni
  nome con un 301 verso lo stesso indirizzo in `https://`, e pf fa entrare la 80. Non fa nient'altro.

  Con la modalità SSL di Cloudflare *Flexible* il rimando girerebbe in tondo: usa *Full (strict)*. I certificati
  usano la verifica via DNS, quindi non hanno mai bisogno della porta 80.
- **L'FTP è chiuso di serie.** Acceso, pf fa entrare nelle sue porte (21, e 2100-2199 per i file) solo gli indirizzi dei
  suoi utenti; tutti, solo se crei un utente che può entrare da ovunque, e allora fail2ban tiene fuori per un'ora chi
  sbaglia dieci volte. Sulle porte 2100-2199 si raggiungono solo i processi di un sito con un utente FTP, e i programmi
  dei siti non raggiungono la porta 21 dal server stesso. Chi non cifra viene rifiutato prima di mandare la password. Il
  proxy di Cloudflare non trasporta l'FTP: un nome mostra l'indirizzo del server, quindi la pagina offre anche il
  certificato del server stesso, senza un nome.
- **MySQL ascolta solo su 127.0.0.1**, senza il protocollo X (33060), finché non scegli altro nella pagina MySQL, in
  *Chi raggiunge MySQL da fuori da questa macchina*:
  - *Solo questa macchina*, la scelta di serie: i siti e il pannello.
  - *Solo gli indirizzi, le reti e i nomi dell'elenco qui sotto*: MySQL ascolta su ogni indirizzo IPv4 e IPv6
    (`bind-address = *`), e pf fa entrare solo gli indirizzi, le reti e i nomi dell'elenco che sta sotto. Un nome
    (`casa.example.net`) viene risolto quando lo aggiungi e di nuovo ogni 5 minuti, ed entrano i suoi indirizzi. Se
    smette di risolversi, gli indirizzi che aveva restano fino a un giorno. Usa un nome che controlli solo tu: chi
    controlla il suo DNS decide chi entra. Nessuna voce: nessuno da fuori.
  - *Tutti*: pf fa entrare ogni indirizzo. L'elenco resta salvato per quando lo scegli di nuovo.

  Cifratura e certificato del client li scegli tu, nella pagina *SSL di MySQL*: TLS obbligatorio o facoltativo, e un
  certificato del client firmato dal pannello obbligatorio oppure no per gli utenti aperti da fuori. La pagina MySQL
  dice quali valgono, e avvisa quando MySQL, aperto a tutti, è protetto solo dalla password, o quando una password può
  viaggiare in chiaro. Ogni utente MySQL dei siti si apre da fuori uno per uno, nella pagina dei database. Un server
  con `bind-address` a `0.0.0.0` (scritto prima del 26 novembre 2026) ascolta solo in IPv4, e la pagina lo dice:
  scegli *Solo questa macchina*, poi di nuovo la tua scelta.
- **I siti rispondono in IPv4 e IPv6**: ogni virtual host ha `listen 443 ssl;` e `listen [::]:443 ssl;`. Altrimenti un
  nome con il solo record AAAA, o passato da Cloudflare in IPv6, riceverebbe "connessione rifiutata" (l'errore 521 di
  Cloudflare). Un sito creato prima del 26 novembre 2026, il cui file non ha cambiato nessuno, viene disegnato di nuovo
  dalle sue impostazioni al primo avvio del pannello, con la riga IPv6, dopo un `nginx -t`.
- **Funziona anche un server con il solo IPv6.** Le connessioni del pannello escono in IPv6 quando il server non ha
  una rotta predefinita IPv4: l'API di Cloudflare, gli elenchi di indirizzi di Cloudflare e il server di posta del
  rapporto. Java prova solo il primo indirizzo di un nome, IPv4 se non gli si dice altro, quindi prima fallivano
  subito con "Network is unreachable". Un server con IPv4 continua a uscire prima in IPv4, come prima. Il pannello
  guarda le rotte quando parte: dopo aver aggiunto o tolto l'IPv4, riavvialo. Per il server di posta del rapporto,
  se il primo indirizzo non risponde, il pannello prova anche l'altra famiglia. GitHub non ha indirizzi IPv6, quindi
  un server senza IPv4 non può controllare le nuove release, e la pagina lo dice.
- **I campi per un host accettano un indirizzo IPv6**: l'indirizzo pubblico di MySQL, il server di posta del rapporto e
  l'indirizzo del pannello nella console. Scrivilo così com'è (`2001:db8::10`) o tra parentesi quadre; il pannello lo
  tiene nella forma breve e lo mette tra parentesi quadre ovunque finisca in un URL
  (`jdbc:mysql://[2001:db8::10]:3306`). Fa eccezione il server MySQL di un connettore Kafka: lì Debezium accetta solo
  nomi e indirizzi IPv4, quindi per un MySQL raggiunto in IPv6 scrivi un nome con un record AAAA, e il connettore si
  collega in IPv6.
- **Gli indirizzi del server, IPv4 e IPv6, e la strada fra l'uno e l'altro** (*Impostazioni* › *Indirizzi del
  server*). La scheda mostra cosa ha il server in ogni famiglia (indirizzo, strada di default, se arriva su internet)
  e lo guida, un passo e un pulsante alla volta, verso IPv4 e IPv6, solo IPv4 o solo IPv6, e indietro:
  - aggiungere l'IPv6: indirizzo e strada mentre il server è acceso, senza toccare l'IPv4; un controllo che l'IPv6
    arrivi su internet; solo allora `/etc/rc.conf`, con una copia messa da parte. Se il controllo non passa, tutto
    torna com'era. Su Hetzner indirizzo e gateway si compilano dal servizio di Hetzner stesso;
  - togliere l'IPv6, riprendere l'IPv4 col DHCP, e pulire quello che resta dell'IPv4 quando il provider l'ha tolto (il
    pannello non toglie mai un IPv4 che funziona);
  - quale famiglia accettano i siti, il pannello e un MySQL aperto. I servizi ascoltano sempre su tutte e due; decide
    solo pf, e l'altra famiglia riceve subito un rifiuto, così i browser passano a quella che funziona senza
    aspettare. Non riparte niente. SSH non ne fa mai parte, e `java -jar daemoxcp-web.jar --ip-family both` rimette
    tutte e due dal terminale;
  - i passi che il server non può vedere (il firewall del provider, i record DNS) li confermi tu. Un passo che
    interromperebbe la connessione da cui arriva la pagina aspetta finché non entri dall'altra famiglia.

  Mai `service netif restart` o `service routing restart`: toglierebbero ogni indirizzo, o ogni strada, compresa
  quella da cui arriva SSH. Ogni passo lascia il suo registro in `/var/db/daemoxcp-web/server-addresses/jobs/`.
- Kafka (9092, 9093, 8083) ascolta solo su 127.0.0.1, e entrano solo il pannello e Kafka Connect, ognuno con la
  sua password: vedi [Kafka e Debezium](#kafka-e-debezium).
- **Il pannello dietro Cloudflare, solo dai tuoi indirizzi (consigliato)**: il suo nome col proxy di Cloudflare, la
  2096 aperta dal fornitore solo agli indirizzi di Cloudflare, e una regola personalizzata di Cloudflare che blocca
  ogni indirizzo tranne i tuoi, così nessun altro vede nemmeno la sua pagina di accesso (*Installazione*, *Prima di
  cominciare*).
- **Gli indirizzi di Cloudflare, sempre aggiornati.** Il pannello usa gli indirizzi di Cloudflare tre volte: per
  credere all'indirizzo vero di chi visita (`CF-Connecting-IP`) solo quando il collegamento arriva da Cloudflare, in
  nginx per lo stesso motivo sui siti, e nel pf. Una volta al giorno, dieci minuti dopo l'avvio e poi ogni giorno,
  scarica
  <https://www.cloudflare.com/ips-v4> e <https://www.cloudflare.com/ips-v6>, li confronta con l'elenco in uso,
  aggiunge le reti nuove e toglie quelle sparite. *Impostazioni* › *Indirizzo reale di chi bussa* mostra l'elenco,
  l'ultimo controllo e cosa ha cambiato, e *Controlla adesso* lo fa subito. Un elenco di chi è fidato non deve
  cambiare su una risposta qualsiasi, quindi un elenco nuovo si prende solo se tutti e due gli scaricamenti hanno
  risposto bene, ogni riga è una rete valida, nessuna più larga di una /10 (IPv4) o di una /16 (IPv6), e nessuna
  famiglia perde più di metà delle sue reti in una volta. Altrimenti l'elenco resta com'è, e la pagina e il rapporto
  periodico dicono perché. Quando l'unico motivo è che sparirebbe più di metà di una famiglia (un giorno Cloudflare
  potrebbe farlo davvero), la pagina mostra cosa aggiungono e tolgono gli elenchi nuovi, e *Prendi gli elenchi nuovi*
  li prende dopo che hai confermato chi sei.
- **La porta del pannello solo da Cloudflare.** Quando il nome del pannello passa dal proxy di Cloudflare (si risolve
  solo in indirizzi di Cloudflare), il pf fa entrare la 2096 solo dagli indirizzi di Cloudflare, una tabella che
  l'aggiornamento qui sopra rinfresca subito senza ricaricare il resto del pf. Così chi conosce l'indirizzo del
  server non arriva al pannello direttamente, anche se mancasse la regola del fornitore. Dove il nome non passa da
  Cloudflare non cambia niente, così nessun pannello resta irraggiungibile; se per un momento il nome non si risolve
  (subito dopo un riavvio), il pf tiene quello che ha, e ogni ora il pannello guarda di nuovo. Per far entrare di nuovo
  ogni indirizzo (un nome che è cambiato, il proxy di Cloudflare spento), dal terminale del server, da root:

  ```bash
  cd /home/panel && java -jar daemoxcp-web.jar --panel-port everyone
  ```

  Riscrive subito il pf, col pannello acceso o spento. Entra nel pannello, sistema quello che serve, poi riaccendila,
  dal terminale o dall'interruttore della pagina *Impostazioni*:

  ```bash
  cd /home/panel && java -jar daemoxcp-web.jar --panel-port cloudflare
  ```

### Chi resta fuori: fail2ban e i blocchi a mano

La pagina *Fail2ban* dice chi è bloccato, da chi e fino a quando, e ti fa scegliere.

Che cosa fa:

- **Blocca da sola** chi sbaglia troppe volte l'accesso al pannello: cinque volte in dieci minuti vale un'ora fuori. I tre
  numeri li cambi tu (da 1 a 100 tentativi, entro un tempo da 30 secondi a 24 ore, fuori da 1 minuto a 365 giorni).
- **Blocca un indirizzo che scegli tu, per il tempo che scegli tu**: da un minuto a 365 giorni, o per sempre; un indirizzo
  IPv4 o IPv6, o una rete. Vale subito e finisce da solo, entro mezzo minuto dalla sua ora. Il tempo si può cambiare, e
  il blocco togliere, quando vuoi. Un blocco a mano funziona anche con fail2ban fermo.
- **Lascia SSH fuori dai blocchi**, o chiude anche quello: un pulsante. Un'installazione nuova lo lascia fuori, così uno
  sbaglio all'accesso del pannello non ti chiude fuori dal server. Un server preparato prima di questa scelta tiene quella che aveva.
- **Chiude anche i siti dietro il proxy di Cloudflare**: lì `pf` vede gli indirizzi di Cloudflare e non quello del visitatore,
  quindi chi è bloccato lo rifiuta nginx, con un 403. Un pulsante lascia fuori i siti.
- **Tiene un elenco di indirizzi mai bloccati**, per l'accesso al pannello e per quello di FTP.
- Rifiuta di bloccare quello che chiuderebbe fuori te o tutti: l'indirizzo da cui sei collegato, quelli del server,
  quelli di Cloudflare, quelli che non sono di nessun visitatore (`127.0.0.0/8`, il collegamento locale, il multicast), e
  le reti più grandi di `/16` (IPv4) o `/32` (IPv6).
- Scrive ogni cambiamento nel registro delle attività, con chi l'ha fatto.

Che cosa non fa:

- Non fa rifiutare ai siti dietro Cloudflare chi è bloccato da **un'altra jail di fail2ban**, compresa quella di FTP: quei blocchi
  stanno solo in `pf`.
- Non ferma chi cambia indirizzo a ogni tentativo. A proteggere l'accesso è che non ci sono password da indovinare: ci
  sono le passkey, e codici con il loro limite di tentativi.
- Col pannello fermo, un blocco a mano in `pf` non finisce finché il pannello non riparte.

Come è fatto: la parte di fail2ban è la sezione `[daemoxcp-web-auth]` di `/usr/local/etc/fail2ban/jail.local`, dove la
pagina cambia solo i valori che scegli. I blocchi a mano sono righe di `/var/db/daemoxcp-web/banned-by-hand.list`, e in `pf`
un'ancora tutta loro, `f2b/daemoxcp-by-hand`: `/etc/pf.conf` non cambia. Il file lo puoi modificare anche tu: la pagina
riscrive solo la riga che cambia, e una riga che non è un blocco che il pannello può fare non blocca nessuno: diventa
un commento. Per i siti il pannello scrive una riga `deny` per ogni indirizzo bloccato in
`/usr/local/etc/nginx/daemoxcp-http.d/banned.conf`, che legge solo root, e la fa rileggere a nginx: entro mezzo minuto da un
blocco, e dalla sua fine. Con `# off` su una riga di quel file il pannello non ci mette nessun indirizzo.

Le stesse cose dal terminale del server, da root (`198.51.100.7` è un esempio):

```bash
fail2ban-client get daemoxcp-web-auth banip --with-time   # chi ha bloccato fail2ban all'accesso del pannello, fino a quando
fail2ban-client unban 198.51.100.7                        # toglie i blocchi di fail2ban a un indirizzo
cat /var/db/daemoxcp-web/banned-by-hand.list              # i blocchi a mano
sed -i '' -E '/^198\.51\.100\.7( |$)/d' /var/db/daemoxcp-web/banned-by-hand.list   # ne toglie uno, entro mezzo minuto
pfctl -a f2b/daemoxcp-by-hand -t daemoxcp_by_hand -T show   # quali di loro blocca adesso pf
cat /usr/local/etc/nginx/daemoxcp-http.d/banned.conf      # chi rifiuta nginx adesso sui siti
```

---

## Che cosa cambia sul tuo server, e come toglierlo

### Che cosa cambia

Il pannello usa i pacchetti di FreeBSD e ne scrive la configurazione. Qui c'è quello che tocca, prima per momento, poi posto
per posto. Su un server che fa già qualcos'altro, leggilo prima di installare.

Su un server così l'installazione prima guarda. Si ferma, senza che la parte a cui è arrivata abbia cambiato niente, quando un
altro programma occupa la porta 443, quando FreeBSD dovrebbe togliere pacchetti che ci sono già (MariaDB, per esempio, per
installare MySQL), o quando c'è un MySQL con dei database. Chiede prima di sostituire un `nginx.conf` scritto da qualcuno: i
siti che contiene smettono di rispondere, i loro file restano.

| Quando | Che cosa cambia |
|---|---|
| **Apri il menu da terminale** | niente del server: finché non scegli un passo il menu scrive solo nelle cartelle del pannello, `/home/panel/` e `/var/db/daemoxcp-web/` |
| **Menu, 1** | il fuso orario, `ntpd` in `/etc/rc.conf`, il DNS: ognuno solo se lo cambi. Per il DNS, `local_unbound_enable`, `local_unbound_forwarders` e `local_unbound_tls` in `/etc/rc.conf`, e i file della tabella qui sotto |
| **Menu, 3**: Nginx e PHP | i pacchetti nginx, sqlite3, zip e fail2ban (che porta con sé il suo Python). `nginx.conf` viene riscritto: di uno cambiato a mano, che il menu prima nomina con una domanda, resta una copia accanto. PHP va in una jail tutta sua, in un dataset ZFS, con il suo `/etc/jail.conf.d/daemoxcp_php84.conf`. I registri dei due si ruotano ogni notte, a meno che non lo faccia già un tuo file di newsyslog. Con fail2ban si accende il firewall `pf`, solo se sul server non c'è un `/etc/pf.conf`: SSH resta aperto com'era, poi la 443, la porta del pannello e ciò che serve alla rete stessa. Un `pf.conf` tuo resta com'è |
| **Menu, 3**: MySQL | i pacchetti mysql84-server, mysql84-client e pv, `my.cnf` (di uno cambiato a mano, che il menu prima nomina con una domanda, resta una copia accanto) e i certificati di MySQL in `/home/panel/configurations_files/mysql/`. Un MySQL che ha già dei database non viene toccato; la manutenzione del menu li mette da parte, mai cancellati |
| **Menu, 5** | il pacchetto kafka con la sua configurazione, il connettore Debezium, e il nome del server in `/etc/hosts` se non c'è |
| **Menu, 4** | il servizio `/usr/local/etc/rc.d/daemoxcp_web`, e `daemoxcp_web_enable="YES"` in `/etc/rc.conf` |
| **A ogni avvio del pannello**, dal primo | `pf` come qui sopra, se non c'è ancora. Alcune righe in `/etc/sysctl.conf`, se le tue non dicono altro: nessun utente vede i processi di un altro né fa un hard link a un file di un altro. `/var/cron/allow`, chi può usare crontab: root, le persone e gli utenti dei siti ancora sul PHP del server. `/boot/loader.conf.d/daemoxcp-web.conf`: il conteggio delle risorse, per i limiti di ogni sito, dal prossimo riavvio. Due utenti senza password e senza shell, `daemoxcp_web` e `daemoxcp_work`. I programmi degli aggiornamenti `/usr/local/sbin/daemoxcp-web-update` (del pannello) e `/usr/local/sbin/daemoxcp-web-java` (di Java) |
| **Ogni sito** | un utente senza password e senza shell, la sua cartella in `/home/panel/`, il suo file di nginx, il suo pool PHP nella jail, la rotazione dei suoi registri, i suoi limiti di processi e processore in `/etc/rctl.conf`; il suo crontab, se gliene dai uno |
| **Un certificato di Let's Encrypt** | il pacchetto acme.sh, eseguito da un utente suo, `acme` |
| **Il server FTP**, acceso da *Utenti FTP* | il pacchetto pure-ftpd, il servizio `/usr/local/etc/rc.d/daemoxcp_ftp`, le cartelle `/usr/local/daemoxcp_ftp/`, `/usr/local/etc/daemoxcp-ftp/` e `/var/log/daemoxcp-ftp/`, l'utente `daemoxcp_ftp`, una regola di fail2ban. Spento, il servizio e la sua jail vanno via; gli utenti restano per la prossima volta |

**Lo stesso, posto per posto.** Un programma che prepara un server deve dire dove mette le mani. Una prova del progetto
legge il codice e fallisce quando nomina un posto del sistema che non è né in questa tabella né nell'elenco, scritto nella prova,
di quelli che il pannello legge soltanto o che crea un pacchetto.

| Dove | Che cosa ci scrive il pannello |
|---|---|
| `/etc/rc.conf` | una riga per ogni servizio che fa partire: `nginx_enable`, `mysql_enable`, `pf_enable`, `fail2ban_enable`, `daemoxcp_php_jails_enable`, `daemoxcp_web_enable`; con Kafka `kafka_enable`, `kafka_connect_enable` e le loro impostazioni; con il server FTP `daemoxcp_ftp_enable`; per l'orologio `ntpd_enable` e `ntpd_sync_on_start`; con un DNS che passa dal risolutore del server `local_unbound_enable`, `local_unbound_forwarders`, `local_unbound_tls`; `php_fpm_enable="NO"` quando i siti di una versione di prima sono passati nelle jail; gli indirizzi del server, solo se li cambi dalla pagina *Server*. Le jail di PHP hanno un servizio tutto loro, così `jail_enable` e le tue jail in `jail_list` restano come le hai tu; quelle del pannello che ci aveva messo una versione di prima vengono tolte. Un'impostazione che tieni in `/etc/rc.conf.local` viene cambiata lì: lo fa `sysrc` |
| `/etc/pf.conf` | il file intero, quando non c'è; poi tiene aggiornato quello che ha scritto. Quando il pannello accende `pf`, o mette regole che chiudono dove non ce n'erano, le connessioni aperte in quel momento vengono chiuse, come fa `tcpdrop`, e i programmi le riaprono; le sessioni SSH verso questo server continuano. Se cambi una regola il file è tuo: il pannello non lo tocca più, e lo dice. Per le tue regole c'è `/etc/pf.conf.local`: vedi [più sotto](#le-tue-regole-del-firewall) |
| `/etc/sysctl.conf` | `security.bsd.see_other_uids=0`, `security.bsd.see_other_gids=0`, `security.bsd.hardlink_check_uid=1`. Una riga tua che dice altro resta, e il kernel viene lasciato com'è |
| `/boot/loader.conf.d/daemoxcp-web.conf` | `kern.racct.enable="1"`: il kernel conta quanto consuma ogni utente, e serve ai limiti dei siti |
| `/etc/rctl.conf` | i limiti dell'utente di ogni sito, fra due righe che dicono di chi sono; il resto del file resta |
| `/etc/jail.conf.d/` | `daemoxcp_php84.conf` e il suo `.fstab`, una coppia per ogni versione di PHP |
| `/etc/passwd` e `/etc/group`, con `pw` | `daemoxcp_web`, `daemoxcp_work`, un utente per ogni sito, `acme` con Let's Encrypt, `daemoxcp_ftp` con il server FTP. Nessuno ha una password o una shell |
| `/var/cron/` | `allow`: root, le persone e gli utenti dei siti che sono ancora sul PHP del server; i nomi che avevi messo tu restano, e uno che togli resta tolto. `tabs/<utente del sito>`: il crontab di uno di quei siti, solo se gliene dai uno. Un sito in una jail ha l'uno e l'altro dentro la sua jail, `/usr/local/daemoxcp_php/<versione>/var/cron/` |
| `/etc/hosts` | il nome del server, solo con Kafka e solo se non c'è |
| `/etc/localtime`, `/etc/resolvconf.conf`, `/etc/resolv.conf` | il fuso orario e il DNS, solo quando li cambi, dal passo 1 del menu o dalla pagina *Server*. I file del DNS di prima restano accanto, col nome `.before-daemoxcp` |
| `/etc/dhclient.conf` | solo una riga che ci scriveva il menu di una versione di prima, e che teneva fuori i server DNS della rete: viene tolta quando scegli un DNS |
| `/var/db/pkg/.daemoxcp-catalogs` | gli elenchi dei pacchetti di prima, messi da parte mentre si scaricano quelli di un altro ramo; alla fine va via |
| `/var/cache/pkg/` | quello che pkg ha scaricato. pkg lo tiene per sempre; una volta al giorno il pannello gli fa togliere le versioni che un'altra ha sostituito, anche nelle jail di PHP (`pkg clean`) |
| `/var/unbound/` | la configurazione di `local_unbound`, il risolutore di FreeBSD, solo se scegli un DNS che passa da lì |
| `/usr/local/etc/nginx/` | `nginx.conf` e `daemoxcp-http.d/` |
| `/usr/local/etc/mysql/` | `my.cnf`, `conf.d/panel-ssl.cnf`, `conf.d/panel-socket.cnf`, e `backups/`, le copie di `my.cnf` prima di ogni cambiamento |
| `/usr/local/etc/fail2ban/` | la sezione `[daemoxcp-web-auth]` di `jail.local`, `filter.d/daemoxcp-web-auth.conf`, `action.d/daemoxcp-web-panel.conf`; una sezione e un filtro in più con il server FTP |
| `/usr/local/etc/newsyslog.conf.d/` | `daemoxcp-services.conf`, `daemoxcp-sites.conf`, `daemoxcp-web-auth.conf`, e `daemoxcp-acme.conf` con Let's Encrypt: la rotazione dei registri |
| `/usr/local/etc/cron.d/`, `/usr/local/etc/daemoxcp-site-logs/` | `daemoxcp-site-logs`: la rotazione dei registri propri di ogni sito, eseguita come utente del sito; `kafka-logs` con Kafka |
| `/usr/local/etc/kafka/`, `/usr/local/kafka/`, `/var/db/kafka/`, `/var/log/kafka/`, `/var/log/panel-kafka-health.log`, `/usr/local/share/kafka/plugins/debezium/`, `/root/kafka-migration-backup/` | solo con Kafka |
| `/usr/local/etc/php-fpm.conf`, `/usr/local/etc/php-fpm.d/`, `/usr/local/etc/php/`, `/usr/local/etc/php.ini` | solo dove PHP gira sul server stesso e non in una jail: un server che viene da FreeBSD Web Panel, finché i suoi siti non si sono spostati. Un PHP che hai installato lì per qualcosa di tuo è lasciato stare: i suoi file, il suo registro, i suoi pacchetti |
| `/var/db/panel-mysql84/` | solo se passi da MySQL 8.0 a 8.4: la copia a cui tornare |
| `/usr/local/etc/pkg/repos/zz-panel-branch.conf` | solo se cambi il ramo dei pacchetti (`quarterly` o `latest`) dalla pagina *Aggiornamenti* |
| `/usr/local/etc/rc.d/`, `/usr/local/sbin/` | i servizi `daemoxcp_web`, `daemoxcp_php_jails` e, con il server FTP, `daemoxcp_ftp`; `daemoxcp_web_java` solo mentre si aggiorna Java; i programmi `daemoxcp-web-update` e `daemoxcp-web-java` |
| `/usr/local/daemoxcp_php/` | le jail di PHP, un dataset ZFS per ogni versione, con uno snapshot prima dei suoi aggiornamenti; `/usr/local/daemoxcp_ftp/` è la jail del server FTP |
| `/home/panel/` | il pannello, i siti e la loro configurazione: [Dove stanno le cose](#dove-stanno-le-cose) |
| `/home/daemoxcp-web-update-<data>/` | ciò che ogni aggiornamento del pannello ha visto e tenuto, compresa una copia dei dati del pannello: solo di root |
| `/var/db/daemoxcp-web/` | lo stato del pannello e i suoi registri, `panel.log`, `panel-web.log` e `panel-work.log`, che mette da parte da solo oltre i 10 MB; `by-hand.json`, `by-hand/` e `drawn/`, per [quello che cambi a mano](#quello-che-cambi-a-mano-resta). `/var/db/acme/` è di acme.sh; `/var/db/panel-maintenance-locks` dura quanto un lavoro sui pacchetti |
| `/var/log/` | `daemoxcp-web/` (le installazioni), `daemoxcp-web-auth.log` (gli accessi, giusti e sbagliati), `mysql/` (gli errori di MySQL), `daemoxcp-ftp/` con il server FTP. `/var/log/nginx/` diventa di root; `/var/db/mysql/` e `/var/db/kafka/` sono chiuse agli altri utenti |
| I pacchetti | quelli che installa sono bloccati (`pkg lock`), così un `pkg upgrade` scritto a mano non cambia la versione di MySQL sotto i siti: la pagina *Aggiornamenti* li sblocca, li aggiorna e li blocca di nuovo. `pkg lock -l` li elenca |
| I boot environment | uno prima di ogni aggiornamento del server o del pannello: li mostra `bectl list` |

MySQL parte dalle impostazioni della sua versione. Che cosa cambia il pannello in `my.cnf`: ascolta solo su questa macchina, il
registro binario dura 7 giorni (è ciò che legge Debezium, e ciò che riporta un database a un certo minuto), fino a 500
connessioni, e una parte della memoria per InnoDB. La password di un utente nuovo è di `caching_sha2_password`.

**Non cambia mai** la configurazione di SSH (la porta, le chiavi, chi entra), gli altri utenti e le loro cartelle, un
`pf.conf` che non è il suo (la pagina *Fail2ban* ci aggiunge una riga, `anchor "f2b/*"`, solo se glielo chiedi), e i
pacchetti e i servizi che non sono in questa tabella, se non li aggiorni tu dalla pagina *Aggiornamenti*. Una cosa da sapere su SSH: un indirizzo che sbaglia cinque volte l'accesso al pannello resta
bloccato per un'ora. In un'installazione nuova il blocco lascia fuori SSH; in una fatta con la versione 1.0.6 o prima chiude anche
la porta di SSH, finché non lo lasci fuori dalla pagina *Fail2ban*.

### Quello che cambi a mano resta

Il server è FreeBSD, il pannello è solo la sua facciata: **ciò che scrivi tu nei file del server, il pannello lo vede, lo mostra e
lo lascia com'è.** Ci scrive sopra il suo solo quando glielo chiedi tu.

Il pannello si occupa dei file e delle impostazioni nella tabella qui sotto. A ogni avvio li legge uno per uno, e ne scrive uno
solo quando nessuno l'ha toccato da quando il pannello l'ha lasciato: un'impostazione che manca ancora, un elenco con un sito in
più, o qualcosa che una versione nuova del pannello scrive in un altro modo. I file nominati qui senza cartella stanno sotto
`/usr/local/etc`.

| Che cosa | Di che cosa si occupa |
|---|---|
| Ogni sito | il suo file di nginx, `/home/panel/configurations_files/vhosts/<sito>.conf`, disegnato dalle sue impostazioni; il suo pool PHP, `<utente del sito>.conf` in `php-fpm.d/` della jail in cui gira, o del server |
| nginx | la riga di `nginx.conf` che legge `nginx/daemoxcp-http.d/`, e in quella cartella `realip.conf` (gli indirizzi di Cloudflare), `default-443.conf` (nessun certificato per un nome di nessun sito), `banned.conf` (gli indirizzi bloccati) e `redirect.conf` (la porta 80), che c'è finché il suo interruttore è acceso |
| PHP | in `php-fpm.conf`, `process_control_timeout`: una ricarica lascia finire le richieste in corso; `php/zz-daemoxcp-isolation.ini`, dove PHP gira sul server stesso |
| Le jail di PHP | `/etc/jail.conf.d/daemoxcp_php<versione>.conf`; dentro ogni jail il suo cron in `/etc/rc.conf`, `/etc/crontab`, `/var/cron/allow` e la rotazione del registro di PHP-FPM |
| MySQL | in `my.cnf`, solo ciò che non dice: `bind-address = 127.0.0.1`, `mysqlx = OFF`, `secure-file-priv = NULL`; in `conf.d/panel-ssl.cnf`, l'elenco dei certificati client revocati |
| Kafka | la password che chiede, in `server.properties`; `cron.d/kafka-logs` |
| fail2ban | `filter.d/daemoxcp-web-auth.conf`, `action.d/daemoxcp-web-panel.conf` e la jail del pannello in `jail.local`; con il server FTP, il suo filtro e la sua jail |
| Il server FTP | i file in `daemoxcp-ftp/`: seguono gli utenti e i siti |
| Il sistema | in `/etc/sysctl.conf`, le tre righe della tabella qui sopra; `/boot/loader.conf.d/daemoxcp-web.conf`; le righe del pannello in `/etc/rctl.conf`; `/var/cron/allow`; i file `daemoxcp-…` in `newsyslog.conf.d/`, `daemoxcp-site-logs/` e `cron.d/` |
| Il firewall | `/etc/pf.conf`: vedi [le tue regole](#le-tue-regole-del-firewall) |

**Quando ne hai cambiato uno, o l'hai tolto**, la pagina *Server*, *Modificato a mano*, ha le tue righe accanto a quelle del
pannello, e a che cosa servono. La Home dice quante sono, in una riga. I pulsanti sono due:

- **Usa quella del pannello** scrive le righe del pannello. Prima i tuoi file vengono copiati in `/var/db/daemoxcp-web/by-hand/`,
  e se non si riesce a scriverle, o nginx o PHP-FPM le rifiutano, i tuoi tornano com'erano;
- **Lascia la mia** la toglie dalla Home, finché non cambia di nuovo. Non premere nessuno dei due per il server è lo stesso: non
  viene scritto nulla.

**Il file di un sito cambiato a mano** continua a funzionare con la pagina del sito. La pagina mostra ciò che è scritto nel file,
e dice quali righe sono tue. Una modifica fatta nella pagina entra nelle sue righe, e ciò che hai scritto intorno resta. Quando
nel file non c'è posto per quella modifica, il pannello non cambia nulla e nomina le righe, così le scrivi tu. *Rigenera la
configurazione*, nella stessa pagina, disegna tutto il file da capo dalle impostazioni; quello di prima resta nella storia del
sito. Un certificato che nomini tu nel file è quello del sito: le pagine mostrano quello, e a Let's Encrypt non se ne chiede un
altro. Gli altri file che il pannello disegna da un elenco (i registri dei siti, i loro limiti, gli indirizzi bloccati, quelli di
Cloudflare) funzionano allo stesso modo: un sito nuovo entra, e le tue righe restano.

**Un collegamento resta un collegamento.** Se `sysctl.conf` o il file di un sito è un link a un file che tieni altrove, per esempio
la tua configurazione in git, il pannello legge il tuo, e *Modificato a mano* dice dove porta il link. Ai suoi avvii non ci scrive nulla. Una modifica che
chiedi in una pagina entra nel tuo file, e il link resta; *Usa quella del pannello* mette un file del pannello al posto del link, e lascia il tuo com'è.
Quando il link è la cartella, quel pulsante scrive nel tuo file, dopo averne fatto una copia. Le cartelle per arrivare al tuo file devono essere di root, e nessun altro deve poterci scrivere: altrimenti il pannello non cambia
nulla e dice quale cartella è.

**Come fa a saperlo.** In `/var/db/daemoxcp-web/by-hand.json` annota un'impronta di ciò che ha lasciato in ogni posto, e in
`/var/db/daemoxcp-web/drawn/` tiene l'ultimo testo che ha disegnato. Se le note non si possono leggere, non scrive sopra a nulla.
Dal terminale: `grep HandEdits /var/db/daemoxcp-web/panel.log`.

**Che cosa questo non copre.** Le versioni fino alla 1.0.6 ridisegnavano i file dei siti, e quasi tutti questi, a ogni avvio. Dopo la
1.0.6, il primo avvio del pannello considera tuo tutto ciò che è diverso da come lo scriveva quella versione, commenti compresi; solo un
file che avevi tolto del tutto torna, una volta. Dopo una più vecchia, che
ne scriveva alcuni in un altro modo, scrive il suo, con una copia di ciò che c'era in `/var/db/daemoxcp-web/by-hand/`. Se torni a una di
quelle versioni, scriverà di nuovo sopra alle tue modifiche a ogni avvio. Se poi aggiorni di nuovo, il pannello guarda tutto come dopo il primo aggiornamento. L'installazione dal menu scrive `nginx.conf` e `my.cnf` da capo, con una copia dei tuoi accanto;
un tuo file a cui portava un collegamento resta com'è.

**Rimesso ancora a posto a ogni avvio**, perché senza il pannello o i siti non funzionano, o non sono al sicuro:

| Che cosa | Perché |
|---|---|
| I programmi del pannello: il suo servizio, quello delle jail di PHP, i programmi dei suoi aggiornamenti e di quelli di Java | sono parte di lui, non configurazione |
| I certificati di MySQL, gli utenti e le password che usa il pannello stesso, e che cosa può fare l'utente MySQL di ogni sito | li fa il pannello, e devono essere uguali dalle due parti |
| Proprietari e permessi delle cartelle dei siti, di quelle di MySQL e di Kafka, e dei file con una password o una chiave | nessun sito legge i file di un altro, e una chiave la legge solo chi ne ha bisogno |
| Il fuso orario e i DNS dentro le jail di PHP | sono quelli del server: si cambiano lì |
| Un'installazione o un aggiornamento interrotti a metà, per esempio dalla corrente | il pannello li finisce, o torna indietro |

### Le tue regole del firewall

`/etc/pf.conf.local` è tuo: il pannello lo legge alla fine del suo `pf.conf` e non lo scrive mai. Per esempio, per far entrare
un tuo servizio e tenere fuori una rete (`198.51.100.0/24` è un esempio):

```
pass in proto tcp to port 8443 keep state
block in quick proto tcp from 198.51.100.0/24
```

Il file deve essere di root, e solo root deve poterlo scrivere. Dopo un cambiamento: `service daemoxcp_web restart`. pf prende
le regole tutte o nessuna, e FreeBSD lo fa partire senza regole quando trova un errore. Per questo il pannello chiede prima a pf,
e `pf.conf` legge una copia del tuo file come pf l'ha accettato, `/var/db/daemoxcp-web/pf.conf.local.accepted`. Un file con un
errore, o che possono scrivere anche altri, non viene preso: restano le regole che pf aveva accettato prima, e il registro e il
controllo dell'installazione dicono perché. Uno sbaglio fatto dopo non può lasciare il server senza firewall al prossimo avvio.

I commenti che scrivi nell'`/etc/pf.conf` del pannello restano sopra le regole di cui parlano. Se togli il file, il pannello non lo
rimette: `pf` resta spento finché non lo accendi dalla pagina *Fail2ban*.

Puoi anche tenere un `pf.conf` tutto tuo. Allora il pannello non lo tocca, e **queste protezioni le scrivi tu**:

- i blocchi in pf: la pagina *Fail2ban* ci mette le loro righe, sopra le tue regole, solo se glielo chiedi;
- la porta del pannello solo dagli indirizzi di Cloudflare;
- la porta 25 chiusa ai programmi dei siti, e chiusi a loro il pannello, Kafka e il server FTP;
- il servizio dei metadati del fornitore (`169.254.169.254` e `fd00:ec2::254`) solo per root;
- MySQL e il server FTP solo dagli indirizzi che hai scelto nelle loro pagine;
- ciò che non è fatto entrare, scartato.

Le tue regole possono stare anche in un altro file, quello che `pf_rules` nomina in `rc.conf`. È tuo allo stesso modo: il pannello non
scrive un `/etc/pf.conf` accanto e non accende `pf`, e la pagina *Fail2ban* dice che cosa serve ai blocchi; quella riga ce la metti tu.

`java -jar daemoxcp-web.jar --pf-rules`, da `/home/panel`, stampa le regole che il pannello scriverebbe, e non cambia niente. Se
il firewall del server è `ipfw`, il pannello lo lascia stare e non accende `pf` accanto.

### A che cosa si collega

Il pannello non manda al suo autore niente di te o del tuo server: non ci sono statistiche né controlli di licenza. Queste
sono le connessioni che apre da solo, e a che cosa serve ognuna:

| Dove | Quando | A che cosa serve |
|---|---|---|
| `api.github.com` | una volta al giorno | se c'è una versione nuova. Si può spegnere dalla pagina *Aggiornamenti* |
| `github.com` | quando installi un aggiornamento del pannello | i file della release, controllati con la firma |
| `www.freebsd.org` | una volta al giorno | fino a quando la tua release di FreeBSD riceve correzioni |
| il DNS che hai scelto: da solo, il server chiede a chi pubblica ogni nome; con Cloudflare, Google, Quad9 o indirizzi tuoi chiede a loro | ogni volta che serve un nome | i nomi che il tuo server cerca. Con Cloudflare, Google e Quad9 le domande viaggiano cifrate (porta 853); se la tua rete non fa uscire da quella porta, il pannello lo dice, e viaggiano in chiaro |
| `update.freebsd.org`, `pkg.freebsd.org` e i suoi mirror | quando apri *Aggiornamenti* o premi *Cerca aggiornamenti*, o guardi il controllo dell'installazione; prima del rapporto via email; a ogni installazione o aggiornamento | le patch e i pacchetti di FreeBSD, firmati da FreeBSD |
| `vuxml.freebsd.org` | ogni notte, con il controllo dei pacchetti di FreeBSD; all'avvio del pannello, se il server non ce l'ha ancora; quando apri *Aggiornamenti* (per le jail di PHP) o premi *Cerca aggiornamenti*; prima del rapporto via email | l'elenco delle vulnerabilità conosciute. Si scarica intero: quali pacchetti hai resta sul server |
| `download.freebsd.org` | quando installi una versione di PHP | il sistema base per la sua jail, controllato con l'elenco firmato di FreeBSD; per una release troppo nuova per esserci, con l'elenco accanto al file scaricato, che non è firmato |
| `www.cloudflare.com` | una volta al giorno | gli indirizzi di Cloudflare |
| `api.cloudflare.com` | solo con un tuo account Cloudflare nel pannello | i record DNS |
| `acme-v02.api.letsencrypt.org` | solo con i certificati di Let's Encrypt | per chiederli e rinnovarli |
| il nome del pannello stesso | quando guardi il controllo dell'installazione | che cosa vede un estraneo da fuori |
| `169.254.169.254` | quando guardi gli indirizzi del server | il servizio di Hetzner, dentro la sua rete, per l'indirizzo e il gateway IPv6 |
| `repo1.maven.org` | solo quando installi Kafka o aggiorni Debezium | il connettore Debezium |
| l'autorità di un certificato (il suo server OCSP) | quando nginx apre un sito il cui certificato ne nomina uno | se il certificato è ancora buono: la risposta va ai browser insieme a lui |
| i server dell'ora di `ntpd`, quello di FreeBSD | sempre, quando l'orologio è tenuto giusto | l'ora |
| i server dei nomi di un dominio | dopo aver scritto un record DNS per un certificato | se c'è già |
| `pkg.freebsd.org`, `www.cloudflare.com` | quando cambi gli indirizzi del server | se con quelli nuovi il server raggiunge ancora la rete |
| il tuo server SMTP | quando manda un codice, un avviso o il rapporto | il server di posta che hai scelto |

### Togliere il pannello e tenere i siti

I siti non girano dentro il pannello: nginx, le jail di PHP e MySQL vanno avanti senza, anche dopo un riavvio. **Si ferma**
quello che il pannello faceva per loro:

- non rinnova più i certificati di Let's Encrypt, né il certificato con cui ogni sito entra in MySQL (dura al massimo un
  anno: quando scade, MySQL rifiuta il sito). Un certificato di Cloudflare (*Origin*) dura anni e non ne ha bisogno;
- non aggiorna più le jail di PHP, a cui gli aggiornamenti di FreeBSD non arrivano: si fa a mano, come qui sotto;
- non aggiorna più gli indirizzi di Cloudflare, e non manda più i rapporti.

Se il server FTP è acceso, spegnilo prima, dal pannello: chiede a un programma del pannello chi può entrare, e il pannello chiude
anche le sue porte in `/etc/pf.conf`. I comandi lo fermano comunque, e tolgono ciò di cui era fatto. Poi, da root:

```bash
cp -p /home/panel/config/panel-secrets.properties /root/   # contiene la password di root di MySQL (mysql_root_password)
service daemoxcp_web stop
[ ! -f /usr/local/etc/rc.d/daemoxcp_ftp ] || service daemoxcp_ftp onestop   # il server FTP, se è ancora acceso
# ciò di cui era fatto FTP; non si cancella niente finché la cartella di un sito è ancora montata lì
mount | grep -q ' on /usr/local/daemoxcp_ftp/' || rm -rfx /usr/local/daemoxcp_ftp /usr/local/etc/daemoxcp-ftp /usr/local/etc/rc.d/daemoxcp_ftp /var/run/daemoxcp-ftp /var/log/daemoxcp-ftp
service fail2ban stop
pfctl -a f2b/daemoxcp-by-hand -F rules
pfctl -a f2b/daemoxcp-by-hand -t daemoxcp_by_hand -T kill
rm -f /usr/local/etc/nginx/daemoxcp-http.d/banned.conf && service nginx reload
sysrc -ix daemoxcp_web_enable fail2ban_enable daemoxcp_ftp_enable
rm -f /usr/local/etc/rc.d/daemoxcp_web /usr/local/sbin/daemoxcp-web-update /usr/local/sbin/daemoxcp-web-java
rm -f /usr/local/etc/fail2ban/jail.local /usr/local/etc/fail2ban/filter.d/daemoxcp-web-auth.conf /usr/local/etc/fail2ban/action.d/daemoxcp-web-panel.conf
rm -f /usr/local/etc/fail2ban/jail.d/daemoxcp-ftp.conf /usr/local/etc/fail2ban/filter.d/daemoxcp-ftp.conf
rm -f /usr/local/etc/newsyslog.conf.d/daemoxcp-web-auth.conf /var/log/daemoxcp-web-auth.log*
mkdir -p /etc/pf-tables
grep -o '"/var/db/daemoxcp-web/[^"]*"' /etc/pf.conf | tr -d '"' | xargs -I % cp -p % /etc/pf-tables/
sed -i '' 's#/var/db/daemoxcp-web/#/etc/pf-tables/#' /etc/pf.conf
pfctl -nf /etc/pf.conf && rm -r /var/db/daemoxcp-web /var/log/daemoxcp-web
rmdir /etc/pf-tables 2>/dev/null   # solo se pf.conf non legge nessun elenco
cd /home/panel && rm -r daemoxcp-web.jar config database work work-config install_scripts
chown -R root:wheel /home/panel/sql_exports /home/panel/sql_imports /home/panel/configurations_files/mysql/ssl/accounts
pw userdel daemoxcp_web
pw userdel daemoxcp_work
id -u daemoxcp_ftp >/dev/null 2>&1 && pw userdel daemoxcp_ftp
rm -f /var/mail/daemoxcp_web /var/mail/daemoxcp_work /var/mail/daemoxcp_ftp
ls -d /home/daemoxcp-web-update-* 2>/dev/null | xargs rm -r
pkg unlock -y nginx mysql84-server mysql84-client sqlite3 zip pv openjdk25 kafka librdkafka pure-ftpd
pkg query -x '%n' '^py3[0-9]*-fail2ban$' | xargs pkg unlock -y
```

- fail2ban si ferma, e i suoi file vanno via, perché le sue uniche regole riguardano chi entra, nel pannello e con FTP. Se gliene
  hai date altre, salta le righe su fail2ban, e `fail2ban_enable` in quella con `sysrc`; togli solo la sezione `[daemoxcp-web-auth]` da
  `/usr/local/etc/fail2ban/jail.local` e il file `jail.d/daemoxcp-ftp.conf`.
- Le due righe con `f2b/daemoxcp-by-hand` tolgono da `pf` i blocchi a mano, e quella dopo toglie i blocchi dai siti: senza il
  pannello nessuno li farebbe finire.
- `/etc/pf.conf` resta e continua a proteggere il server: da adesso è tuo. Le tue regole stanno nella copia che legge, non in
  `/etc/pf.conf.local`. Le righe con `pf-tables` spostano quella copia e gli elenchi di indirizzi che legge: senza, al riavvio `pf` partirebbe senza regole. Se `pfctl -nf` scrive un errore, la cartella
  non viene cancellata: correggilo prima. La porta del pannello (`2096`) si può togliere dalle ultime righe di
  `/etc/pf.conf`; poi `service pf reload`.
- Le cartelle `/home/daemoxcp-web-update-…` contengono i dati del pannello com'erano prima di ogni aggiornamento, segreti
  compresi: per questo vanno via. I boot environment di quegli aggiornamenti si chiamano `before-daemoxcp-web-update-…`: li
  mostra `bectl list`, e `bectl destroy` ne toglie uno.
- Con i pacchetti sbloccati, da adesso un `pkg upgrade` aggiorna anche nginx e MySQL.

**Che cosa resta, perché serve ai siti**: `/home/panel/<sito>/` e `/home/panel/configurations_files/`; il servizio
`daemoxcp_php_jails` con le jail in `/usr/local/daemoxcp_php/`; la rotazione dei registri dei siti
(`/usr/local/etc/cron.d/daemoxcp-site-logs`, `/usr/local/etc/daemoxcp-site-logs/`, `daemoxcp-services.conf` e
`daemoxcp-sites.conf` in `/usr/local/etc/newsyslog.conf.d/`); i limiti di ogni sito (`/etc/rctl.conf`,
`/boot/loader.conf.d/daemoxcp-web.conf`); `/var/cron/allow`, le tre righe in `/etc/sysctl.conf`, gli utenti dei siti; con
Let's Encrypt, `/var/db/acme/`, l'utente `acme` e `daemoxcp-acme.conf` in `/usr/local/etc/newsyslog.conf.d/`; con Kafka, Kafka
stesso e `/usr/local/etc/cron.d/kafka-logs`. Sono tutte cose normali di FreeBSD: si leggono, e si tolgono quando non le vuoi più.
Se hai cambiato il DNS dal pannello, i file di prima stanno accanto a quelli in uso, con `.before-daemoxcp` alla fine del nome.

Per aggiornare a mano una jail di PHP, prima FreeBSD, poi i suoi pacchetti, poi un riavvio del suo PHP (`84` è la versione):

```bash
freebsd-update -j daemoxcp_php84 fetch install
pkg -j daemoxcp_php84 upgrade
service -j daemoxcp_php84 php_fpm restart
```

Per togliere tutto, compresi siti e database, salva quello che ti serve e riparti da un server nuovo: è più veloce e più
sicuro che disfare una cosa alla volta.

---

## Installazione

Da un server FreeBSD appena creato a un pannello che torna da solo dopo un riavvio. Fai i passi in quest'ordine: ognuno si
appoggia ai precedenti. Gli esempi usano `web1.example.net` e `203.0.113.10`: al loro posto metti il tuo nome e il tuo
indirizzo. Sul server ci vuole circa mezz'ora, quasi tutta di download.

Che cosa serve prima di cominciare:

- **Un server** con FreeBSD 15.1 o successivo su **ZFS**, con un indirizzo pubblico: vedi [Requisiti](#requisiti).
- **L'accesso da root**: da un tuo utente che entra via SSH con una chiave, poi `su -`.
- **Un nome di dominio** per il pannello. Questa guida lo tiene su Cloudflare (basta il piano gratuito), con un
  certificato fatto lì: è la strada che consigliamo, e la spiega la parte qui sotto. Se non usi Cloudflare, leggi invece
  [Senza Cloudflare](#senza-cloudflare).

### Prima di cominciare: il nome del pannello, Cloudflare e il firewall del fornitore

Il modo più sicuro di raggiungere il pannello è solo attraverso Cloudflare, e solo dai tuoi indirizzi. Tieni un dominio
solo per i pannelli, separato da quelli dei siti e della posta:

| Dominio (esempio) | A che cosa serve | Su Cloudflare | Chi può aprirlo |
|---|---|---|---|
| `example.net` | **solo i pannelli**: `web1.example.net` per questo server, e `mail1.example.net` se usi anche [DaemoxCP Mail](https://github.com/DaemoxCP/DaemoxCP-mail) su un altro | **Proxy** (nuvola arancione) | **solo i tuoi indirizzi** |
| `example.org`, e tutti gli altri | i siti | **Proxy** (nuvola arancione) | tutti |

**Perché un dominio solo per i pannelli.** Così una sola regola di Cloudflare chiude tutto il dominio a chiunque non sia
tu, senza eccezioni da azzeccare: un sito o una webmail aggiunti dopo non possono restare chiusi per sbaglio, e un
pannello non può restare aperto per sbaglio. A quel dominio non serve altro: né siti, né posta. Ne basta uno per tutti i
tuoi server.

```
tu, da un indirizzo del tuo elenco       ──► Cloudflare ──► firewall del fornitore ──► il pannello (2096)
chiunque altro, col nome del pannello    ──► Cloudflare: bloccato, non vede nemmeno la pagina di accesso
chiunque, con l'indirizzo del server     ──► firewall del fornitore: nessuna risposta
```

1. **Il nome del pannello.** Nel dominio dei pannelli, su Cloudflare, un record **A** per `web1` con l'IPv4 del server
   (un record **AAAA** col suo IPv6, su un server che ha solo IPv6), **Proxy** (nuvola arancione): Cloudflare fa da
   proxy HTTPS sulla 2096, la porta del pannello. Ogni server ha il suo nome. Se non hai un dominio da tenere per i
   pannelli, usa almeno un nome che usa solo il pannello, mai quello di un sito: il punto 4 dice come cambia la regola.
   Il menu ti lascia scrivere un'altra porta (*Tutto in una pagina*): dietro Cloudflare deve essere 2053, 2083, 2087 o
   8443, e la stessa va nel firewall del tuo fornitore e nella regola del punto 4.
2. **Modalità di cifratura SSL/TLS: Full (strict)**, e un **certificato d'origine** per il nome del pannello
   (*SSL/TLS* › *Origin Server* › *Create Certificate*). Cloudflare mostra la chiave privata solo qui, mai più:
   salva tutti e due, li incolli nel menu al passo 3.
3. **Il firewall del fornitore**, se ne ha uno. Hetzner Cloud ce l'ha (*Firewalls*), altri fornitori no. Ferma le
   richieste prima che arrivino al server. Le regole in ingresso (l'uscita lasciala com'è):

   | Regola | Protocollo | Porte | Sorgenti |
   |---|---|---|---|
   | SSH | TCP | 22 (o la porta di sshd) | **solo il tuo indirizzo** |
   | Siti | TCP | 443 (e 80, se accendi *Porta 80* nelle *Impostazioni*) | qualunque IPv4, qualunque IPv6 |
   | Pannello | TCP | 2096 | **solo gli indirizzi di Cloudflare**, pubblicati su <https://www.cloudflare.com/ips-v4> e <https://www.cloudflare.com/ips-v6> |

   Questa regola tiene fuori chi si collega direttamente all'indirizzo del server, saltando Cloudflare. Il pannello
   fa lo stesso anche sul server, come secondo muro: quando il suo nome passa dal proxy di Cloudflare, il suo pf fa
   entrare la 2096 solo dagli indirizzi di Cloudflare (vedi *Gli indirizzi di Cloudflare, sempre aggiornati* qui
   sopra). L'elenco di Cloudflare cambia ogni tanto: il pannello lo segue da solo, la regola del fornitore invece la
   aggiorni tu.

   **Il fornitore non ha un firewall?** Vai avanti: ci pensa pf, il firewall di FreeBSD, sul server, dove le richieste
   arrivano e vengono scartate; le regole le tiene in ordine il pannello. Col nome del pannello dietro Cloudflare, la
   2096 si apre lo stesso solo agli indirizzi di Cloudflare. Senza Cloudflare resta aperta a tutti: chiunque può vedere
   la pagina di accesso, e nessuno entra senza la tua passkey o un codice. Anche la porta 22 la vedono tutti: fai
   entrare in SSH solo con la chiave, senza password.
4. **Al pannello arrivano solo i tuoi indirizzi (consigliato).** Senza una passkey o un codice non entra nessuno, ma
   nessun altro ha bisogno di vedere nemmeno la sua pagina di accesso. Una regola personalizzata di Cloudflare blocca
   ogni richiesta al pannello che non viene dai tuoi indirizzi, prima che arrivi al server. Il piano Free lo permette:
   5 regole personalizzate e un elenco.

   Quando il pannello gira, *Impostazioni* › *Chi può aprire questo pannello* scrive questa regola per te: conosce
   l'indirizzo da cui sei, aggiungi gli altri, copi la regola e la incolli su Cloudflare. «Controlla da fuori», nello
   stesso riquadro, dice che cosa trovano tutti gli altri. A mano, o prima di installare il pannello:

   1. **L'elenco dei tuoi indirizzi.** Nell'account, *Configurations* › *Lists* › *Create new list* (ci porta anche
      il link *Manage lists* accanto al valore di una regola; i nomi cambiano con la lingua della dashboard):
      tipo di contenuto **IP**, un nome come `panel_admins` (solo lettere minuscole, cifre e `_`), e i tuoi
      indirizzi: il tuo IPv4 e, se ce l'hai, la tua rete IPv6 come `/64`, perché l'indirizzo IPv6 di casa di solito
      cambia dentro il suo `/64`.

      Il piano Free dà un elenco solo per tutto l'account. Se Cloudflare dice che hai raggiunto il limite dei tuoi
      elenchi e quello che hai non è un elenco di indirizzi tuoi, l'elenco non serve: scrivi gli indirizzi dentro la
      regola, separati da uno spazio (la regola del punto 2, con *Edit expression*):

      ```
      (not ip.src in {198.51.100.7 2001:db8:1:2::/64})
      ```

   2. **La regola.** Nella zona del pannello, *Security rules* › *Create rule* › *Custom rules*:
      campo **IP Source Address**, operatore **is not in list**, valore `panel_admins`, azione **Block**.
      L'espressione che ne viene fuori:

      ```
      (not ip.src in $panel_admins)
      ```

      Questa blocca tutta la zona, ed è giusto per un dominio tenuto per i pannelli. In un dominio che serve anche
      dei siti, limitala al nome del pannello (*Edit expression*), così i siti restano aperti a tutti:

      ```
      (http.host in {"panel.example.com" "panel.example.com:2096"} and not ip.src in $panel_admins)
      ```

   3. **Controlla, quando il pannello è partito.** Dal tuo indirizzo il pannello si apre; da un altro, per esempio un
      telefono sulla rete mobile, Cloudflare mostra la sua pagina di blocco. Con l'indirizzo del server non risponde a
      nessuno, nemmeno a te:

      ```bash
      curl -sk -m 8 -o /dev/null https://203.0.113.10:2096/ && echo "APERTO: guarda il firewall del fornitore" || echo "chiuso, come deve essere"
      ```

   Se qualcosa non va:

   | Che cosa vedi | Perché, e che cosa fare |
   |---|---|
   | La pagina di blocco di Cloudflare, dal tuo indirizzo | La pagina mostra l'indirizzo da cui arrivi: non è nell'elenco. Spesso è quello IPv6, perché il browser usa IPv6 quando può: aggiungi il suo `/64` |
   | Funzionava, e adesso sei bloccato | Il tuo indirizzo è cambiato: aggiungi quello nuovo all'elenco dalla dashboard di Cloudflare, che raggiungi da ovunque |
   | Non sai quale di queste cose sia | *Impostazioni* › *Chi può aprire questo pannello* › *Controlla da fuori* lo dice, e che cosa fare |
   | Il pannello si apre anche dal telefono | La regola è in un altro dominio, o non è attiva, oppure il record del pannello è **Solo DNS**: mettilo **Proxy** |
   | Errore 521 o 522 | Cloudflare non raggiunge il server: il pannello è fermo, oppure il firewall del fornitore non fa entrare gli indirizzi di Cloudflare sulla 2096 |
   | «Misdirected request: this server does not answer to this name» | Il pannello risponde solo al suo nome. Dagli il nome che hai aperto nel passo 2 del menu, oppure correggi il record DNS: porta a un altro server |
   | Errore 525 o 526 | Il certificato che hai dato al pannello (passo 2 del menu) non è per il nome del pannello, o è scaduto: fanne uno d'origine per `web1.example.net` |
   | Il pannello risponde con l'indirizzo del server | La porta 2096 è aperta a tutti. Il firewall del fornitore deve far entrare solo gli indirizzi di Cloudflare; sul server, accendi *Solo da Cloudflare* nella pagina *Impostazioni* |

   La regola tiene solo insieme alla regola del firewall qui sopra, dove la 2096 accetta solo gli indirizzi di
   Cloudflare.

### Senza Cloudflare

Il pannello e i siti funzionano anche senza. Che cosa cambia:

| Con Cloudflare | Senza |
|---|---|
| Il nome del pannello passa dal proxy di Cloudflare, e lì una regola fa entrare solo i tuoi indirizzi | Il record **A** del nome, dove tieni il DNS, porta dritto al server. Nel firewall del fornitore fai arrivare alla porta 2096 **solo i tuoi indirizzi**: fa lo stesso lavoro. Se il fornitore non ha un firewall, la pagina di accesso la vedono tutti |
| Il certificato del pannello è quello d'origine di Cloudflare, che vale fino a 15 anni | Un certificato per il nome del pannello, di una qualunque autorità che il tuo browser riconosce, con la sua catena: lo incolli nel passo 2 del menu, e prima che scada ci incolli quello nuovo. Finché non ce l'hai il pannello ne fa uno suo, e il browser avvisa |
| Il pannello scrive i record DNS dei siti | Li scrivi tu, dove tieni il DNS |
| I certificati Let's Encrypt dei siti li fa e li rinnova il pannello: dimostra che il dominio è tuo attraverso il DNS di Cloudflare | A ogni sito dai un certificato tuo, dalla sua pagina, e quello nuovo prima che scada. Il pannello non chiede niente a Let's Encrypt per un sito che non ha il DNS su Cloudflare |
| Cloudflare manda `http://` su `https://` | Accendi *Impostazioni* › *Porta 80 (http://)*, e fai entrare la 80 nel firewall del fornitore |

Nel menu, il passo 2 dice che il nome porta dritto al server, senza Cloudflare in mezzo: è giusto così, scegli *Vai
avanti lo stesso*.

### 1. Il sistema base e Java

```bash
freebsd-update fetch install
```

`freebsd-update fetch` mostra l'elenco dei file che sta per cambiare in un visualizzatore: premi `q` per andare avanti.
Tiene il sistema com'era in un boot environment (`bectl list` lo mostra) e può riavviare `sshd`: la sessione SSH in cui
sei resta aperta. Se ha installato un kernel nuovo, riavvia (`shutdown -r now`) e rientra prima di andare avanti.

Se risponde che non funziona con il sistema di base a pacchetti (*packaged base*), FreeBSD è stato installato come
*Packages*. Su un server nuovo reinstallalo e scegli **Distribution Sets**: il pannello porta gli aggiornamenti di
FreeBSD con questo stesso comando.

```bash
pkg update && pkg upgrade
```

La prima volta `pkg` si offre di installarsi: rispondi sì. Poi Java:

```bash
pkg install openjdk25
```

OpenJDK su FreeBSD vuole `procfs` su `/proc`:

```bash
grep -q '^proc' /etc/fstab || echo 'proc /proc procfs rw 0 0' >> /etc/fstab
```

Montalo adesso, se non è già montato (`mount /proc` su un `/proc` già montato fallisce), poi controlla Java:

```bash
mount | grep -q ' on /proc ' || mount /proc
```

```bash
java -version
```

Deve dire `25`.

### 2. Il pannello

**Da una release.** Sul server, da root, in una cartella di root:

```bash
install -d -m 700 /root/panel-release
```

```bash
cd /root/panel-release
```

Scarica i quattro file della [release](https://github.com/DaemoxCP/DaemoxCP-web/releases) più nuova: il jar, la sua
descrizione, la firma della descrizione e il programma di aggiornamento.

```bash
fetch https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web.jar https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-release.txt https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-release.txt.sig https://github.com/DaemoxCP/DaemoxCP-web/releases/latest/download/daemoxcp-web-update.sh
```

Controllali prima di eseguire qualunque cosa, con l'`openssl` di FreeBSD. Questa è la chiave pubblica del progetto (Ed25519). È la
stessa in questa pagina, in [SECURITY.it.md](SECURITY.it.md), sul [sito](https://daemoxcp.github.io/it/) e in ogni copia del
pannello: segnatela la prima volta, e confrontala la prossima.

```bash
printf '%s\n' '-----BEGIN PUBLIC KEY-----' 'MCowBQYDK2VwAyEAqyVRBNQWvAPJCBsgKh47187HhHlOu/x0nLzqeFv0WDA=' '-----END PUBLIC KEY-----' > key.pem
```

```bash
openssl pkeyutl -verify -pubin -inkey key.pem -rawin -in daemoxcp-web-release.txt -sigfile daemoxcp-web-release.txt.sig
```

Deve rispondere `Signature Verified Successfully`. La descrizione firmata contiene lo SHA-256 del jar, e questo comando li
confronta; scrive `OK` quando sono uguali:

```bash
[ "$(sha256 -q daemoxcp-web.jar)" = "$(sed -n 's/^sha256=//p' daemoxcp-web-release.txt)" ] && echo OK
```

Il programma di aggiornamento è uno script di shell, e il suo SHA-256 è nelle note della release: `sha256 daemoxcp-web-update.sh`.
Leggilo, se vuoi sapere che cosa fa da root.

Poi lascia che installi il pannello. Fa da solo gli stessi due controlli, mette il jar in `/home/panel` solo se sono giusti
tutti e due, e installa se stesso come `/usr/local/sbin/daemoxcp-web-update`, per gli aggiornamenti:

```bash
sh daemoxcp-web-update.sh install --source /root/panel-release
```

Il pannello vive in `/home/panel`, non in `/root`: la sua parte web e la sua parte di lavoro girano con utenti loro,
che devono poter leggere il jar, e `/root` è chiusa agli altri utenti. `/home` deve essere un dataset a sé
(`zroot/home` in un'installazione standard), fuori dai boot environment, così il ritorno completo di un aggiornamento
non riporta mai indietro i siti insieme al sistema: il programma avvisa se non lo è.

**Oppure costruisci il jar da te**, su un qualsiasi computer con Java 25 e Maven, da questo repository:

```bash
tools/build-jar.sh
```

Scrive `target/daemoxcp-web.jar` con dentro la versione, il numero di build e il commit, e stampa lo SHA-256 del jar.
Mettilo in `/home/panel` sul server:

```bash
install -d -m 755 /home/panel
```

```bash
scp target/daemoxcp-web.jar root@203.0.113.10:/home/panel/
```

**Il certificato del pannello** (un certificato d'origine di Cloudflare per `web1.example.net`, o il tuo). Al passo 3 lo
incolli nel menu, direttamente dalla pagina di Cloudflare: non c'è niente da copiare. Se preferisci dei file, mettili in una cartella
che apre solo root; il pannello se ne fa una copia sua. Dal tuo computer:

```bash
ssh root@203.0.113.10 'install -d -m 700 /root/certs'
```

```bash
scp panel-cert.pem panel-key.pem root@203.0.113.10:/root/certs/
```

Senza un certificato, all'avvio il pannello ne crea uno autofirmato: il browser avvisa, e Cloudflare in modalità *Full
(strict)* lo rifiuta.

### 3. Il menu del terminale

Aprilo dal tuo computer (`ssh -t root@203.0.113.10`). Basta una finestra normale di 80 × 24 caratteri.

```bash
cd /home/panel && java -jar daemoxcp-web.jar
```

La prima volta chiede in che lingua deve parlare: quella del tuo terminale è già selezionata. Si ricorda la risposta, e
con **L** la cambi quando vuoi. È solo la lingua del menu: nel browser ogni amministratore sceglie la sua.

<img src="docs/screenshots/it/terminal-menu.png" width="640" alt="Il menu del terminale: i quattro passi dell'installazione in ordine, ognuno con il suo stato, poi quello che serve più avanti: Kafka, il codice di emergenza, il controllo, la manutenzione, la lingua">

**Il prossimo passo è già selezionato: premi Invio**, un passo dopo l'altro, finché il pannello è acceso.

| | Che cosa fa | Che cosa non tocca, e perché |
|---|---|---|
| **1** Fuso orario, orologio e DNS | Mostra il fuso orario, l'orologio e il DNS che il server ha adesso, e cambia solo quello che scegli tu. **Fuso orario**: da un elenco, l'area e poi la città. **Orologio**: tenuto giusto da `ntpd`, che fa parte di FreeBSD, perché con l'ora sbagliata i certificati e i codici di accesso vengono rifiutati. **DNS**: il server da solo, col risolutore di FreeBSD (consigliato), Cloudflare, Google, Quad9, quelli del tuo fornitore, o indirizzi tuoi. Dopo un cambio il pannello controlla che i nomi si trovino, che le loro firme (DNSSEC) vengano verificate e che le domande viaggino cifrate; se i nomi non si trovano, rimette da solo il DNS di prima; se la rete non fa uscire le domande cifrate, tiene quello che hai scelto, gli chiede in chiaro, e lo dice. Tutto si può cambiare anche dopo dal browser, nella pagina *Server* | Quello che non cambi |
| **2** Nome del pannello, certificato e amministratore | Chiede una cosa alla volta e controlla ogni risposta prima della successiva. *Tutto in una pagina* ha anche la porta | Il DNS e Cloudflare: ti dice quale record creare, e riprova quando sei pronto |
| **3** Installa il server web | Nginx, PHP 8.4 in una jail tutta sua, fail2ban e MySQL 8.4, uno dopo l'altro. Se i tuoi siti non usano database, togli il segno a MySQL: lo puoi aggiungere dopo | I siti e i database che ci sono già. PHP non viene mai installato sul server vero e proprio |
| **4** Accendi il pannello | Prima dice che cosa cambia sul server il suo avvio, e perché. Poi lo avvia come servizio di FreeBSD, adesso e ogni volta che il server parte, e lo chiede col suo nome, come farebbe un browser. Poi mostra l'indirizzo e un codice per il primo accesso | I siti, i database e gli altri servizi: funzionano anche col pannello spento |
| **5** Kafka e Debezium | Li installa, per chi ha bisogno di [quello che fanno](#a-che-cosa-servono) | Ai siti non servono, e senza di loro il pannello non ha nessuna pagina che ne parla |
| **6** Codice di accesso di emergenza | Un codice di 12 cifre che fa entrare l'amministratore che scegli, una volta sola, entro 15 minuti. Resta scritto nel registro attività del pannello, e un'email avvisa quell'amministratore, se il pannello ha un server di posta con cui spedire | Le sue passkey e la sua email restano come sono |
| **7** Controlla l'installazione | Guarda tutto dall'inizio, e dice che cosa fare per ciò che non va | Non cambia niente |
| **8** Manutenzione | Reinstalla Nginx e la jail di PHP, oppure MySQL; cambia la password di root di MySQL | I siti restano. I database di MySQL vengono messi da parte, non cancellati |

Come ci si muove: frecce e Invio, oppure il numero di una voce; la barra spaziatrice mette e toglie un segno; Tab porta ai
pulsanti; Esc torna indietro senza cambiare niente. Prima di cancellare o reinstallare qualcosa il menu chiede, e la
risposta già selezionata è *No*.

**Passo 2, il certificato e la chiave.** Incolla quello che mostra Cloudflare, oppure scrivi i percorsi
`/root/certs/panel-cert.pem` e `/root/certs/panel-key.pem`. Un certificato per un altro nome, o una chiave che non è la
sua, è rifiutato subito. Il nome viene cercato nel DNS: se non c'è, o non è su *Proxy*, il menu ti dice quale record
creare, con l'indirizzo di questo server.

**Passo 3, mentre installa.** Prima di toccare qualcosa guarda che cosa lo fermerebbe a metà: niente rete, disco pieno,
niente ZFS, un FreeBSD sbagliato, un FreeBSD senza le ultime correzioni. La pagina mostra che cosa è fatto e che cosa sta
facendo. L'installazione non dipende dalla tua connessione: se cade, rientra e apri il menu, e la ritrovi lì. Se una
parte non riesce, la pagina dice che cosa è successo e che cosa fare, e *Riprova* riparte da quella parte. Tutto quanto
resta scritto in `/var/log/daemoxcp-web/install.log`.

**Se qualcosa non funziona, adesso o più avanti: 7, Controlla l'installazione.** Ripassa tutto dall'inizio, non cambia
niente, e per ogni cosa che non è come dovrebbe dice perché e che cosa fare. Chiede il pannello col suo nome, passando da
Cloudflare, come farebbe un estraneo: così ti dice anche se altri vedono la tua pagina di accesso. Lo stesso senza il
menu, col pannello acceso o spento:

```bash
cd /home/panel && java -jar daemoxcp-web.jar --check
```

```
 [OK      ] Sistema: FreeBSD 15.1-RELEASE-p2 (aarch64).
 [OK      ] Il nome del pannello: web1.example.net
 [GUARDA  ] Il certificato del pannello: È autofirmato, nessuna autorità lo
            garantisce: il browser avvisa, e Cloudflare in modalità Full
            (strict) lo rifiuta (errore 526).
            -> Col proxy di Cloudflare: su Cloudflare, SSL/TLS, Origin
               Server, Create Certificate per web1.example.net. Senza: un
               certificato per web1.example.net di un'autorità che i
               browser conoscono. Poi menu del terminale, opzione 2.
 [OK      ] Il pannello su questo server: Risponde sulla porta 2096.
 [SISTEMA ] Che cosa vede un estraneo: Cloudflare rifiuta il certificato del
            pannello (errore 526): non è per web1.example.net, è scaduto, oppure
            è autofirmato.
```

**Database già presenti sul server.** L'installazione non li tocca mai: si ferma e lo dice. La *Manutenzione* può partire
da un MySQL vuoto: quello che c'era resta da parte intero, con i suoi utenti, le impostazioni e i certificati, e
`java -jar daemoxcp-web.jar --mysql-back` lo elenca e lo rimette al suo posto.

### 4. Il primo accesso

1. Apri `https://web1.example.net:2096`, scegli **Codice dalla console del server** e scrivi il codice che
   ti ha mostrato il passo 4 del menu. Vale 15 minuti: il numero 6 ne fa un altro.
2. In **Account** registra una passkey (impronta, volto, PIN del dispositivo o una chiave hardware), meglio due su due
   dispositivi, e l'email di accesso. I codici via email partono dal server SMTP che imposti in *Impostazioni* › *Rapporto
   periodico via email*; fino ad allora entri con una passkey o con un codice dalla console.
3. Prova un riavvio, adesso che il server non lo usa ancora nessuno: `shutdown -r now`, e dopo un minuto o due il
   pannello risponde di nuovo da solo. Il passo 4 del menu lo ha reso un servizio di FreeBSD, `daemoxcp_web`: dalla
   shell, `service daemoxcp_web status`, `start`, `stop`, `restart`.
4. **Cloudflare**, se vuoi che il DNS dei siti lo gestisca il pannello: nella pagina *Cloudflare* aggiungi il tuo account
   con un token API. La pagina dice come crearlo: modello *Edit zone DNS*, permessi **Zone › DNS › Edit** e **Zone › Zone ›
   Read**, solo per i domini che gestisci qui. Mai la Global API Key.
5. **Il primo sito**: *Virtual host*.
6. **Controlla tutto**: il numero 7 del menu, o `java -jar daemoxcp-web.jar --check` da `/home/panel`.

---

## Tenerlo aggiornato

- **FreeBSD e i pacchetti**: la pagina *Aggiornamenti*, coi pacchetti dell'hosting protetti e aggiornati uno alla
  volta. *Aggiorna tutto* fa FreeBSD, i pacchetti e le jail di PHP in un lavoro solo. Non resta mai a metà: se va via
  la corrente o il pannello si ferma nel mezzo, al riavvio il pannello rimette in ordine pacchetti e servizi, poi
  prosegue da solo con i cambiamenti che hai confermato e nient'altro, una volta, e dice com'è finita. Un aggiornamento
  di FreeBSD lasciato a metà da qualcuno viene finito per primo: finché resta così, `freebsd-update` rifiuta ogni patch
  nuova. Due passaggi non vengono ripresi, perché ognuno ha la sua copia e la sua strada per tornare indietro: MySQL
  da 8.0 a 8.4 e Kafka da 3 a 4.
- **La Java su cui gira il pannello**: è l'ultimo passo di *Aggiorna tutto*, da sola. Java non si può sostituire sotto
  un programma acceso: il pannello fa i controlli, la scarica e passa il lavoro a un suo piccolo programma
  (`/usr/local/sbin/daemoxcp-web-java`), che ferma il pannello, e con lui Kafka, Kafka Connect e l'FTP dei siti se sono
  accesi, cambia Java, la prova e riaccende tutto: circa un minuto. I siti, PHP e MySQL non si fermano. La pagina
  *Aggiornamenti* aspetta, va alla pagina di accesso quando il pannello è tornato, e dice com'è andata. Se la Java nuova
  non parte, o uno di quei servizi non risponde, quella di prima torna da sola al suo posto. Se va via la corrente nel
  mezzo, all'avvio dopo il server rimette quella di prima, prima che partano Kafka e il pannello.
- **Una nuova versione di FreeBSD** (la 15.2 dopo la 15.1): il pannello legge quali versioni ci sono, e fino a quando
  ognuna è supportata, sulla [pagina di FreeBSD](https://www.freebsd.org/security/), una volta al giorno e con *Cerca
  aggiornamenti*. La pagina *Aggiornamenti* propone poi il passaggio, dentro la stessa versione maggiore, e ti
  guida: lo scaricamento della versione nuova è un comando da terminale, il resto è sulla pagina. Una volta partito,
  né un riavvio né la corrente che va via lo lasciano a metà: il server prosegue da solo. La richiesta non dice niente del tuo server (FreeBSD ne vede
  l'indirizzo, come con ogni aggiornamento).
- **Il pannello**: col suo programma di aggiornamento, `daemoxcp-web-update.sh`, che controlla la firma della release
  e lo SHA-256 del jar, fa un boot environment, avvia due volte il jar nuovo e confronta lo stato del server prima e
  dopo; al primo segnale sbagliato rimette da solo il pannello di prima. `rollback` torna al pannello di prima,
  `rollback --full` a tutto il sistema, tenendo tutto quello che i siti hanno scritto nei loro file e in MySQL nel
  frattempo (i topic di Kafka tornano al momento dell'aggiornamento). [tools/upgrade/README.it.md](tools/upgrade/README.it.md) lo spiega. Ogni cambiamento su disco che serve a
  una versione nuova lo fa la versione nuova stessa, al suo primo avvio.

  Quando esce una versione nuova, il pannello te lo dice. Una volta al giorno legge l'elenco delle release di
  [DaemoxCP/DaemoxCP-web](https://github.com/DaemoxCP/DaemoxCP-web/releases) su GitHub. Se una è più nuova del
  pannello lo dice, col link alla pagina della release, nella pagina *Aggiornamenti* (che ha anche *Controlla adesso*)
  e nel rapporto periodico. Il controllo da solo non scarica e non installa niente. Manda a GitHub solo la richiesta
  (GitHub vede l'indirizzo del server), e si spegne dalla pagina *Aggiornamenti*. Un pannello beta (0.x) viene
  avvisato anche delle pre-release; un pannello 1.x solo delle release. GitHub non ha indirizzi IPv6: su un server
  senza IPv4 il controllo non lo raggiunge, e la pagina *Aggiornamenti* lo dice.

  Con una release più nuova, la pagina *Aggiornamenti* mostra anche **Installa la versione X**: confermato, il
  pannello scarica i file della release (lo fa la sua parte di lavoro: root non scarica mai niente) e li passa allo
  stesso programma di aggiornamento, che prima di tutto ne controlla la firma. La pagina segue i passi mentre il
  pannello riparte, poi dice com'è finito e, quando c'è, il comando per tornare indietro. Il pulsante aspetta, e dice
  perché, quando un lavoro del pannello, un riavvio programmato o un salto di versione di FreeBSD resterebbero a metà
  ([Dal pannello](tools/upgrade/README.it.md#dal-pannello)).

  Un pannello più vecchio del pulsante (0.9.0) non ha né il pulsante né il programma: il suo primo aggiornamento si fa
  dal terminale del server, coi quattro file della release, come in
  [L'aggiornamento](tools/upgrade/README.it.md#2-laggiornamento):
  `sh daemoxcp-web-update.sh upgrade --source <cartella>`. Da lì in poi il pannello installa il programma a ogni
  avvio, e gli aggiornamenti successivi possono venire dal pulsante.

  Un server su cui gira ancora FreeBSD Web Panel, il nome del pannello fino a novembre 2026 (il servizio
  `webpanel`), passa a DaemoxCP Web allo stesso modo, con `upgrade` e mai con `install`: il programma dà al pannello
  vecchio i suoi nomi nuovi, e i suoi ritorni indietro glieli ridanno
  ([Da FreeBSD Web Panel](tools/upgrade/README.it.md#da-freebsd-web-panel)).

---

## Kafka e Debezium

### A che cosa servono

**La cattura delle modifiche** (change data capture). Debezium legge il log binario di MySQL e scrive ogni modifica in
un topic di Kafka: ogni riga aggiunta, cambiata o cancellata nelle tabelle che scegli. Un altro programma, per esempio
un indice di ricerca, una cache o un database per i resoconti, segue i dati mentre cambiano senza interrogare MySQL. Un
server a cui non serve non installa Kafka, e niente di Kafka gira.

### Installarli

Dal menu del terminale, numero **5**. L'installazione:

- installa `kafka` e `librdkafka` dai pacchetti di FreeBSD. Vuole Kafka 3.9 o successivo e rifiuta una versione più
  vecchia;
- sceglie la versione di Debezium adatta a Kafka:

  | Kafka | Debezium |
  |---|---|
  | 4.3 e successivi | 3.6.1 |
  | 4.0–4.2 | 3.5.2 |
  | 3.9 | 2.5.0 |

- scarica il connettore MySQL di Debezium da Maven Central e lo confronta con lo SHA-512 scritto nel pannello prima di
  scompattarlo. Il plugin in uso viene sostituito solo quando quello nuovo è pronto;
- fa girare Kafka in modalità KRaft, col broker e il controller in un solo processo e senza ZooKeeper;
- fa girare i servizi `kafka` e `kafka_connect` con l'utente `kafka`, che non ha una shell di accesso;
- aggiunge il nome del server a `/etc/hosts` (127.0.0.1 e ::1) se non c'è, perché a Kafka Connect serve, e annota le
  righe che ha aggiunto, così la disinstallazione toglie esattamente quelle;
- dà a Kafka e a Kafka Connect un ottavo della memoria del server ciascuno, fra 512 MB e 2 GB, la prima volta. Lasciati
  fare, Kafka prendeva 1 GB e Connect fino a 2 GB qualunque cosa avesse il server. La pagina *Kafka* la cambia, e una
  scelta fatta lì resta alla prossima installazione;
- cancella i registri di Kafka più vecchi di 14 giorni (`/usr/local/etc/cron.d/kafka-logs`).

Subito dopo l'installazione il pannello accende l'autenticazione: vedi [Chi entra in Kafka](#chi-entra-in-kafka).

Se un passo non riesce, l'installazione si ferma con un errore e il pannello non segna Kafka come installato.
Rilanciarla tiene i topic, i connettori e il punto a cui sono arrivati nel binlog. Calcola la memoria come in
[Requisiti](#requisiti).

### I connettori

Nella pagina *Kafka* crei un connettore per un database.

**Quando MySQL gira su questo server**, ogni connettore ha un utente MySQL suo, che si chiama `cdc_<database>_<12
caratteri>`. L'utente:

- entra solo da 127.0.0.1;
- ha solo quello che serve a Debezium: `SELECT` su quel database, e `RELOAD`, `SHOW DATABASES`, `REPLICATION SLAVE`
  e `REPLICATION CLIENT`;
- ha una password casuale che conosce solo Kafka Connect.

L'utente viene tolto col suo connettore, e anche quando una creazione non riesce. All'avvio il pannello toglie anche
gli utenti `cdc_` che nessun connettore usa più. Tiene ogni utente nominato in un connettore salvato prima del
passaggio a Kafka 4.

**Gli utenti MySQL dei siti non hanno mai i diritti di replica.** Prima del 26 novembre 2026 il pannello dava
all'utente di ogni sito `REPLICATION SLAVE`, `REPLICATION CLIENT` e `RELOAD` su tutti i database, per Debezium. Con
quei diritti un sito il cui PHP viene preso da qualcun altro poteva leggere dal binlog le righe di tutti gli altri
database. Al primo avvio questa versione toglie quei diritti. Un connettore fatto prima che entra con l'utente di un
sito riceve prima un utente suo, come un connettore nuovo: il nome, gli offset e i topic restano, e Debezium riprende
da dove era. Se il suo task girava prima e con l'utente nuovo non gira entro due minuti, il connettore torna com'era,
l'utente del sito tiene i suoi diritti, e il pannello lo scrive nel registro.

**Quando MySQL gira su un altro server**, il connettore usa l'utente che indichi, che deve avere i diritti qui sopra.
La connessione deve essere cifrata (`required`, `verify_ca` o `verify_identity`). `preferred` e `disabled` vengono
rifiutati, perché con loro la password potrebbe viaggiare in chiaro. I modelli esportati in un file non portano mai le
password: quella di un MySQL remoto si riscrive dopo l'importazione. Col MySQL di questo server, invece, Debezium
mostra un certificato client tutto suo, che l'utente di ogni connettore richiede. Il suo keystore sta in
`/usr/local/etc/kafka/debezium-ssl/` (di root, gruppo `kafka`, permessi 0640); la password è casuale e sta nel file dei
segreti del pannello.

**Prima di creare un connettore, il pannello controlla il MySQL che leggerà.** Per un altro server usa l'utente che
hai dato, con TLS; per questo server, root. Controlla:

- la connessione;
- il binlog acceso e in formato `ROW`, e un `server_id`;
- `REPLICATION` per un utente remoto;
- che il database esista.

Anche le tabelle da catturare le legge da quel MySQL: quelle con una chiave primaria che l'utente può leggere. Poi
Kafka Connect controlla la configurazione (`config/validate`), e quello che rifiuta lo mostra campo per campo, senza
creare niente. Senza quel passo Connect risponde a una configurazione così con un errore Java, senza un motivo. Mentre
gira la prima copia dei dati (lo snapshot), il resto del pannello continua a rispondere, e la pagina ricontrolla dopo
5, 10 e 20 secondi, poi ogni 30.

**Un connettore che si ferma.** Kafka Connect non fa mai ripartire un connettore il cui lavoro è fallito. Il pannello
li guarda ogni 30 secondi:

- **Uno che ha perso la connessione** (succede a ogni riavvio di MySQL, e a un avvio del server in cui MySQL arriva dopo
  Kafka Connect) riparte appena il suo MySQL risponde, da dove era arrivato: non si perde niente. Se continua a
  fermarsi, il pannello riprova dopo 1, 2, 5 e 15 minuti, poi ogni ora.
- **Qualsiasi altro** resta com'è, e la pagina *Kafka* dice perché con parole semplici: MySQL rifiuta il suo utente, o
  un errore da leggere nel registro di Kafka Connect. Uno messo in pausa a mano resta in pausa.
- **Uno che MySQL ha lasciato indietro** (il registro binario che doveva leggere è già stato cancellato,
  `binlog_expire_logs_seconds`, 7 giorni come lo imposta il pannello) riparte solo con **Nuova copia**: ogni riga delle
  sue tabelle torna in Kafka, come alla sua creazione. La pagina chiede conferma prima.

La *Home* lo dice quando un connettore è fermo da più di tre minuti, e il resoconto lo nomina.

**Ogni connettore ha un segnale periodico.** Debezium salva il punto a cui è arrivato solo quando manda una modifica. Un
connettore le cui tabelle nessuno scriveva per una settimana teneva il suo punto in un registro binario che MySQL poi
cancellava, e il riavvio successivo di MySQL lo fermava per sempre. Con `heartbeat.interval.ms` salva il suo punto ogni
minuto, nel topic `__debezium-heartbeat.<prefisso>`, che si cancella con gli altri topic del connettore. I connettori
creati prima lo ricevono da soli mentre funzionano, con un solo riavvio del loro lavoro.

### Aggiornamenti, la strada indietro e l'azzeramento

- **Da Kafka 3 a Kafka 4** (la pagina *Kafka*, *Manutenzione e aggiornamento di Kafka*): una versione principale nuova
  vuole un cluster nuovo. Prima di svuotare `/var/db/kafka`, il pannello salva in
  `/root/kafka-migration-backup/<data>/`, leggibile solo da root:
  - la configurazione di ogni connettore;
  - la configurazione di Kafka;
  - `meta.properties`;
  - le impostazioni dei servizi e la versione del pacchetto.

  L'ultimo passo della pagina crea di nuovo i connettori da quella copia. Una reinstallazione che non è il passaggio a
  una versione nuova non svuota mai i dati.
- **L'azzeramento completo** cancella ogni connettore (ognuno col suo utente MySQL), ogni topic e tutto
  `/var/db/kafka`, poi riavvia Kafka vuoto. Prima ti chiede di confermare chi sei. I processi di Kafka rimasti vengono
  chiusi per PID, solo quelli dell'utente `kafka`.
- **Disinstallazione** (pagina *Kafka*, accanto all'azzeramento completo): Kafka e Debezium vanno via così come li ha
  messi l'installazione. Chiede una parola scritta a mano e scrive ogni passo:
  - ogni connettore col suo utente MySQL;
  - i servizi fermati e le loro impostazioni in `rc.conf`;
  - il pacchetto `kafka`, e `bash` solo se è arrivato con Kafka e non serve ad altro;
  - le cartelle fatte dall'installazione;
  - le righe di `/etc/hosts` che aveva annotato, e nessun'altra;
  - l'utente e il gruppo `kafka`;
  - le password di Kafka nel file dei segreti del pannello.

  Cosa resta: i preset, i backup salvati in `/root/kafka-migration-backup`, la libreria `librdkafka` (può usarla
  l'estensione `rdkafka` di PHP), e MySQL com'è.
- **Un'operazione su Kafka alla volta.** Un azzeramento, una cancellazione, una creazione, un cambio di impostazioni
  col suo riavvio, un aggiornamento o una disinstallazione: ognuno prende un turno. Chi chiede mentre ne gira un altro
  viene avvisato di quale e da quando. Mentre gira un azzeramento o uno snapshot, il resto del pannello continua a
  rispondere.
- **Cancellare un connettore con i suoi topic** toglie anche la sua posizione in Kafka Connect (`connect-offsets`): il
  connettore viene prima fermato, poi i suoi offset cancellati.
- **Il rapporto periodico** dice quanti connettori girano, sono in pausa o falliti, nomina quelli falliti e li mette fra
  le cose da fare.

### Chi entra in Kafka

Solo il pannello e Kafka Connect, ognuno con la sua password. Kafka (9092, 9093) e Kafka Connect (8083) ascoltano solo
su 127.0.0.1, e sul server stesso:

- **Kafka** chiede un utente e una password (SASL PLAIN). Gli utenti sono due: `panel`, per i comandi del pannello, e
  `connect`, per Kafka Connect e per il registro degli schemi di Debezium. Anche la porta del controller KRaft chiede
  una sua password. Senza password, un programma del server, compreso il PHP di un sito, non legge e non crea topic.
- **L'API REST di Kafka Connect** chiede una password che ha solo il pannello. Senza password la risposta è 401.
- **La configurazione di un connettore** non contiene né la sua password MySQL né quella di Kafka: stanno in file che
  leggono solo root e l'utente `kafka`, e la configurazione li nomina (`${file:...}`). L'unica password scritta lì è
  quella del keystore di Debezium, un file che possono aprire solo root e `kafka`.

Le password le fa il pannello (32 lettere e cifre) e le tiene nel suo file dei segreti. I file che legge Kafka stanno
in `/usr/local/etc/kafka/auth/`. I comandi del pannello passano le password in un file, mai sulla riga di comando, che
ogni utente del server può leggere.

Gli utenti stanno nella configurazione di Kafka, non nei suoi dati, quindi un riavvio, l'azzeramento completo e il
passaggio a Kafka 4 li tengono. Con Kafka 4.3.1 gli utenti SCRAM creati con `kafka-configs` sparivano dopo un riavvio
del broker: per questo il pannello usa PLAIN. PLAIN manda la password così com'è, qui solo sul loopback, che un utente
senza root non può leggere.

Un server installato prima del 26 novembre 2026 riceve l'autenticazione al primo avvio del pannello. Il pannello:

1. scrive la configurazione;
2. riavvia Kafka e Kafka Connect;
3. controlla di entrare con la sua password e che senza password non entri nessuno;
4. toglie le password dalle configurazioni dei connettori che ci sono già.

Se un passo non riesce, tutto torna com'era e il registro dice perché. La diagnosi della pagina *Kafka* ha una riga
*Autenticazione*.

---

## Da FreeBSD Web Panel

DaemoxCP Web si chiamava *FreeBSD Web Panel* fino al 17 novembre 2026. Un server installato con quel nome passa al
nuovo **da solo, al primo avvio di questa versione**:

| Cosa | Prima | Adesso |
|---|---|---|
| servizio | `service webpanel …` | `service daemoxcp_web …` |
| jar | `freebsd_web_panel-1.jar` | `daemoxcp-web.jar` |
| dati | `/var/db/webpanel/` | `/var/db/daemoxcp-web/` |
| database del pannello | `database/web_panel.db` | `database/daemoxcp-web.db` |
| jail di fail2ban | `webpanel-auth` | `daemoxcp-web-auth` |
| registro degli accessi | `/var/log/webpanel-auth.log` | `/var/log/daemoxcp-web-auth.log` |
| opzioni di Java | `-Dwebpanel.*` | `-Ddaemoxcp.web.*` |

Ogni passo viene controllato e, se non riesce, rimette le cose com'erano. I ban della jail di prima non passano alla
nuova: scadono entro l'ora.

**I siti** passano allo stesso avvio. Il file di nginx di ogni sito viene confrontato con quello che disegnano le sue
impostazioni: un file fatto dal pannello di prima viene disegnato di nuovo dalle sue impostazioni dopo un `nginx -t`, e
il file di prima resta nella storia del sito. Uno modificato a mano [resta com'è](#quello-che-cambi-a-mano-resta), e la
pagina *Server* lo mostra. Le copie `.conf.backup.<ms>` del pannello di prima lasciano la cartella di nginx
per quella storia, e se ne tengono le ultime tre. Un sito il cui nuovo disegno nginx rifiuta resta com'era, e
l'avvio dopo ci riprova. Un sito il cui PHP gira in una jail con tutta la sua cartella montata lì, come faceva il
pannello di prima, tiene nella jail solo `public_html`, `tmp` e `site_logs`: mentre si sposta, il PHP-FPM della jail
resta fermo per circa mezzo secondo, e le sue richieste aspettano invece di fallire. Il secondo avvio non scrive niente.

---

## Riferimento

### Comandi

| Comando (da `/home/panel`) | Cosa fa |
|---|---|
| `java -jar daemoxcp-web.jar` | il menu del terminale |
| `java -jar daemoxcp-web.jar --web` | solo il server web, senza menu (quello che esegue il servizio) |
| `java -jar daemoxcp-web.jar --access-code [nome]` | un codice di accesso monouso di 12 cifre, per l'amministratore indicato |
| `java -jar daemoxcp-web.jar --check` | tutta l'installazione guardata, con che cosa fare per ciò che non va (da root; non cambia niente) |
| `java -jar daemoxcp-web.jar --panel-port everyone\|cloudflare` | la porta del pannello aperta a ogni indirizzo, o solo a quelli di Cloudflare quando il suo nome passa da Cloudflare (da root; il pf si riscrive subito) |
| `java -jar daemoxcp-web.jar --pf-rules` | le regole di pf che il pannello scriverebbe adesso, per chi tiene un `pf.conf` suo (da root; non cambia niente) |
| `java -jar daemoxcp-web.jar --mysql-back [nome]` | i MySQL messi da parte dalla manutenzione del menu, con i loro database; con un nome, quello rimesso al suo posto (da root) |
| `java -jar daemoxcp-web.jar --ip-family both\|ipv4\|ipv6` | la famiglia che accettano i siti e il pannello (da root; il pf si riscrive subito, SSH non ne fa mai parte) |
| `service daemoxcp_web start\|stop\|restart\|status` | il pannello come servizio |

### In caso di emergenza, dal terminale del server

Cosa fare quando il pannello non si raggiunge o non riesci a entrare. Tutto qui si fa da root via SSH. Se non risponde
nemmeno SSH, forse il tuo indirizzo è bloccato, e un blocco chiude anche SSH se hai scelto così, o su un server preparato con la versione 1.0.6 o prima.
Una sessione SSH già aperta continua, se il blocco non è stato fatto a mano: usa quella. Altrimenti entra da un altro indirizzo (la
connessione di un telefono) o dalla console del fornitore, e toglilo con `fail2ban-client unban <indirizzo>`:
l'indirizzo è quello che mostra `fail2ban-client banned`, e con IPv6 il blocco di uno tiene fuori tutto il suo /64. I comandi che cominciano con
`java` si lanciano dalla cartella del pannello, `/home/panel`, col pannello acceso o spento.

<img src="docs/screenshots/it/terminal-emergency.png" width="880" alt="Una shell di root in /home/panel: --panel-port everyone apre la porta 2096 a ogni indirizzo, --panel-port cloudflare fa entrare di nuovo solo Cloudflare, ognuno con la riga di registro del cambio di pf e dove è stato conservato il pf.conf di prima; --access-code stampa un codice monouso (qui 1234 5678 9012)">

I valori d'esempio (`panel.example.com`, il codice `1234 5678 9012`) stanno al posto dei tuoi. Un cambio di pf
stampa anche la sua riga di registro, in inglese, con la copia del `pf.conf` di prima.

| Cosa è successo | Cosa fare |
|---|---|
| **Non sai che cosa non va** | `cd /home/panel && java -jar daemoxcp-web.jar --check` guarda tutto, dal server a ciò che vede un estraneo passando da Cloudflare, e dice che cosa fare |
| **Il pannello non si apre, e il suo nome passa da Cloudflare**: il nome è cambiato, il proxy di Cloudflare è stato spento, o Cloudflare non funziona, quindi il pf, che fa entrare la porta del pannello solo da Cloudflare, ti tiene fuori | `cd /home/panel && java -jar daemoxcp-web.jar --panel-port everyone` fa entrare subito ogni indirizzo. Sistema quello che serve dal pannello, poi riaccendila: `java -jar daemoxcp-web.jar --panel-port cloudflare` (o l'interruttore della pagina *Impostazioni*) |
| **Il pannello non risponde più dopo un cambio di famiglia** (*Impostazioni* › *Indirizzi del server*): adesso accetta solo la famiglia da cui non arrivi, o Cloudflare lo raggiunge da quella chiusa | `cd /home/panel && java -jar daemoxcp-web.jar --ip-family both` fa entrare subito di nuovo tutte e due le famiglie |
| **Cloudflare mostra la sua pagina di blocco**: il tuo indirizzo è cambiato e non è più nel tuo elenco su Cloudflare | non sul server: aggiungi l'indirizzo nuovo all'elenco nella dashboard di Cloudflare (*Configurations* › *Lists*), che raggiungi da ovunque |
| **Il pannello risponde "Troppi accessi falliti dal tuo indirizzo"**: fail2ban l'ha bloccato dopo degli accessi falliti | finisce da solo, dopo un'ora o il tempo che hai scelto. Per finirlo subito: `fail2ban-client set daemoxcp-web-auth unbanip <indirizzo>` (l'indirizzo che la pagina mostra). Libera l'indirizzo in pf, nel pannello ed entro mezzo minuto sui siti |
| **Il pannello risponde "Un amministratore ha bloccato il tuo indirizzo"**: è stato bloccato a mano nella pagina *Fail2ban* | lo toglie da lì un altro amministratore, oppure togli la sua riga da `/var/db/daemoxcp-web/banned-by-hand.list` (`vi`, o la riga con `sed` [qui sopra](#chi-resta-fuori-fail2ban-e-i-blocchi-a-mano)): vale entro mezzo minuto, col pannello acceso |
| **Non riesci a entrare**: la passkey è persa, il codice per email non arriva | `cd /home/panel && java -jar daemoxcp-web.jar --access-code` (o `--access-code <nome>` per un amministratore preciso): un codice monouso per la pagina di accesso, *Codice dalla console del server*. Lo stesso comando dà il codice quando un'azione pericolosa chiede di confermare chi sei |
| **Il pannello non risponde proprio** | `service daemoxcp_web status`, poi `service daemoxcp_web restart`. Cosa ha fatto è nel suo registro: `tail -n 50 /var/db/daemoxcp-web/panel.log`; quello della parte web è `/var/db/daemoxcp-web/panel-web.log` |
| **Il pannello deve tornare a un processo solo**, come prima della separazione (per escluderla mentre cerchi un guasto) | `sysrc daemoxcp_web_opts="-Ddaemoxcp.web.separation=off"`, poi `service daemoxcp_web restart`. Per tornare a due processi: `sysrc -x daemoxcp_web_opts` e riavvio. Quando la separazione non può partire (un utente `daemoxcp_web` che non è del pannello, una porta sotto la 1024), il pannello non parte piuttosto che servire la sua porta da root: nel registro dice perché, e il menu del terminale funziona come sempre |
| **Hai reinstallato MySQL e i database non ci sono più** | ci sono ancora: la manutenzione del menu li ha messi da parte. `cd /home/panel && java -jar daemoxcp-web.jar --mysql-back` dice quali sono e che cosa scrivere per rimetterli al loro posto, con i loro utenti, le impostazioni e i certificati |
| **Un aggiornamento del pannello è andato male** | `daemoxcp-web-update rollback --full`, poi `shutdown -r now` (solo il pannello, senza riavvio: `daemoxcp-web-update rollback`): vedi [tools/upgrade/README.it.md](tools/upgrade/README.it.md) |
| **Il pannello non è tornato dopo l'aggiornamento della sua Java** | `daemoxcp-web-java status` dice a che punto è, o com'è finito; `daemoxcp-web-java finish` rimette in ordine un aggiornamento interrotto a metà, e riaccende quello che aveva fermato |
| **La pagina *Fail2ban* dice che fail2ban rifiuta la sua configurazione** | uno sbaglio in un file cambiato a mano: la frase riporta le parole di fail2ban, con il file e la riga. Correggilo, poi `service fail2ban start`; `fail2ban-client -t` dice la stessa cosa dal terminale. Intanto nessuno viene bloccato in automatico, e i blocchi fatti a mano restano |
| **Il pf sembra bloccare qualcosa che non dovrebbe** | `pfctl -sr` mostra le regole in uso; il pannello tiene una copia di ogni `/etc/pf.conf` che ha sostituito in `/var/db/daemoxcp-web/config-backups/`. `pfctl -d` spegne il pf per il momento e `pfctl -e` lo riaccende: riaccendilo tu, perché il pannello lascia com'è un pf che qualcuno ha spento |
| **Ti serve il menu del terminale** (cambiare nome, porta o certificato del pannello) | `cd /home/panel && java -jar daemoxcp-web.jar`, col pannello acceso o spento. Se cambi qualcosa che il pannello legge solo quando parte, il menu si offre di riavviarlo |

### Dove stanno le cose

| Percorso | Cosa |
|---|---|
| `/home/panel/` | il jar, `database/` (i dati del pannello; `database/auth/`, gli amministratori, le loro passkey e i codici monouso), `config/` (i segreti), `install_scripts/` |
| `/home/panel/<sito>/` | la cartella di un sito: i file del suo utente (`public_html/`, `tmp/`, `site_logs/`, le copie del gestore dei file), i registri di nginx del sito (`logs/`, leggibili dal suo utente) e `ssl/` (solo di root: il suo certificato e la sua chiave) |
| `/home/panel/configurations_files/vhosts/` | i file di nginx dei siti, disegnati dal pannello |
| `/home/panel/configurations_files/vhost-history/<sito>/` | le ultime tre copie del file di nginx di ogni sito; solo root |
| `/home/panel/configurations_files/vhosts_deleted/` | i file di nginx e i crontab dei siti eliminati; solo root |
| `/var/db/acme/` | la casa di acme.sh, del suo utente (`acme`): il suo account Let's Encrypt e i certificati ricevuti |
| `/var/db/daemoxcp-web/acme-keys/`, `acme-requests/`, `acme-logs/` | le chiavi dei siti fatte per un ordine e i registri di ogni ordine, solo root; le richieste, leggibili da `acme` |
| `/home/panel/websites_backups/` | le copie dei siti; solo root (0700, file 0600) |
| `/home/panel/sql_exports/`, `sql_imports/` | i dump SQL e i file SQL da importare; solo della parte di lavoro (0700, file 0600). Un file copiato lì come root le viene dato al prossimo avvio, o quando lo si importa |
| `/home/panel/work/`, `work-config/` | i dati della parte di lavoro (il suo database `work.db`), solo suoi (0700); il suo file di segreti, scritto da root |
| `/var/db/daemoxcp-web/` | lo stato del pannello e il suo registro, `panel.log`; il registro della parte web, `panel-web.log`; quello della parte di lavoro, `panel-work.log` (ognuno, oltre i 10 MB, copiato in `.1` e svuotato); quello del menu del terminale, `menu.log` |
| `/var/run/daemoxcp-web/` | il socket fra la parte root e la parte web, e i pid della parte web |
| `/var/run/daemoxcp-web-work/` | il socket e i pid della parte di lavoro |
| `/var/run/daemoxcp-web-ops/` | il socket delle operazioni di root che la parte di lavoro può chiedere |
| `/var/log/daemoxcp-web-auth.log` | gli accessi, per fail2ban |
| `/usr/local/daemoxcp_ftp/`, `/usr/local/etc/daemoxcp-ftp/` | la jail del server FTP e la sua configurazione, solo di root; `/usr/local/etc/rc.d/daemoxcp_ftp` il suo servizio |
| `/var/log/daemoxcp-ftp/` | chi è entrato via FTP e chi è stato rifiutato, anche per fail2ban; `jail/`, quello che dice il server FTP |
| `/usr/local/etc/rc.d/daemoxcp_web` | il servizio |
| `/usr/local/daemoxcp_php/php84/`, `php85/` | la jail di ogni versione di PHP, in un dataset ZFS tutto suo (`<pool>/daemoxcp_php/phpXY`), con le sue snapshot prima di ogni aggiornamento (`@before-update-<UTC>`) |
| `/etc/jail.conf.d/daemoxcp_phpXY.conf`, `.fstab` | la configurazione di ogni jail, e le cartelle dei siti che monta |
| `/var/db/daemoxcp-web/php-jails/` | i registri dei lavori sulle jail di PHP e (solo root) la configurazione del PHP del server messa da parte per la via di ritorno, una volta tolto |
| `/var/run/mysql/` | il socket di MySQL, montato in sola lettura nelle jail |
| `/var/db/mysql/` | MySQL |
| `/var/db/kafka/` | il log di Kafka e i metadati KRaft |
| `/usr/local/etc/kafka/` | la configurazione di Kafka e di Kafka Connect; `debezium-ssl/`, il keystore di Debezium; `auth/`, i file dell'autenticazione |
| `/usr/local/share/kafka/plugins/debezium/` | il connettore MySQL di Debezium |
| `/var/log/kafka/` | i registri di Kafka, tenuti 14 giorni |
| `/var/log/nginx/` | i registri di nginx, tenuti 14 notti; quelli di ogni sito sono nella sua cartella, `logs/`, tenuti 14 notti anche loro |
| `/root/kafka-migration-backup/` | quello che il passaggio a Kafka 4 ha salvato, solo root |

### Porte

| Porta | Servizio | Aperta a |
|---|---|---|
| 443 | i siti | tutti |
| 80 | `http://` mandato su `https://`, solo se acceso nelle *Impostazioni* | tutti |
| 2096 | il pannello | te (o Cloudflare) |
| 21, 2100-2199 | FTP, solo se acceso in *Utenti FTP* | gli indirizzi dei suoi utenti |
| 3306 | MySQL | il server stesso, se non scegli altro nella pagina MySQL |
| 9092, 9093 | broker e controller di Kafka | il server stesso |
| 8083 | REST di Kafka Connect | il server stesso |

### Lingue

Il pannello parla italiano e inglese. Usa, in quest'ordine:

1. la lingua scelta col globo nella barra in alto, salvata con l'account (ti segue su ogni browser);
2. quella scelta prima di entrare;
3. la lingua preferita dal browser, fra quelle del pannello;
4. l'inglese.

Ogni testo dell'interfaccia sta in `src/main/resources/lang/`, un file per lingua col suo codice ISO 639-1
(`it.json`, `en.json`): chiavi piatte, nessun testo nelle pagine o nel codice. Una lingua nuova è un file nuovo:

1. Copia `en.json` col codice nuovo, per esempio `es.json`, e traduci i valori. Lascia come sono le chiavi e i
   `{valori}` fra graffe. I testi `.html` possono usare solo `<strong>`, `<em>`, `<code>`, `<kbd>` e `<br>`.
2. Le forme del plurale. Un testo con un numero ha `chiave.one` e `chiave.other`. Una lingua con più forme
   aggiunge quelle che le dà CLDR (`chiave.few`, `chiave.many`…). Il pannello sceglie la forma con le regole di
   CLDR: `I18n.pluralCategory` sul server, `Intl.PluralRules` nel browser. Per una lingua che non è in
   `I18n.PLURAL_RULES` prima va scritta lì la sua regola.
3. Ricostruisci il jar (`tools/build-jar.sh`) e fai girare `I18nTest` e `layout-browser-test.js`
   ([tests/README.md](tests/README.md)). Rifiutano una chiave che l'italiano non ha, un `{valore}` che manca e una
   forma del plurale che la lingua non ha.

Al riavvio la lingua è nell'elenco del globo, in alto a destra in ogni pagina e in quella di accesso, scritta
nella sua lingua (*Español*, *Français*). Il file può essere parziale: un testo che manca si vede in inglese,
poi in italiano. Le date nelle pagine seguono la lingua. I pulsanti delle finestre del menu a schermo vengono da
Lanterna, che ha le sue traduzioni; quelle italiane stanno in
`src/main/resources/multilang/lanterna-ui_it.properties`, e una lingua nuova può volere il suo file anche lì. I
log restano in inglese, uguali per tutti.

---

## Sostieni il progetto

Accetto donazioni, da questi link:

- [Offrimi un caffè](https://buymeacoffee.com/pietrogdamico)
- [PayPal](https://www.paypal.com/paypalme/pietrogdamico28)
- [Patreon](https://www.patreon.com/cw/pietrogdamico)

**Bug e richieste** vanno nelle [Issues](../../issues) di questo repository.

**Domande, idee e aiuto**: il [gruppo Telegram](https://t.me/DaemoxCPchat). Le novità del progetto: il
[canale Telegram](https://t.me/DaemoxCP). Non scriverci mai password, codici di accesso, chiavi private o l'indirizzo del
tuo server.

---

## Autore e licenza

**Created by Pietro Giuseppe D'Amico.**

Copyright © 2024–2026 Pietro Giuseppe D'Amico.

DaemoxCP Web è software libero, distribuito con la **GNU Affero General Public License, solo versione 3**
([LICENSE](LICENSE)). Puoi usarlo, studiarlo, modificarlo e condividerlo. Se distribuisci una versione modificata, o
la fai usare ad altri attraverso la rete, devi dare loro il suo codice sorgente con la stessa licenza, insieme a
questa nota di copyright.

Le note che i titolari dei marchi chiedono, parola per parola:

FreeBSD is a registered trademark of The FreeBSD Foundation. Cloudflare, the Cloudflare logo, and Cloudflare Workers are
trademarks and/or registered trademarks of Cloudflare, Inc. in the United States and other jurisdictions. Apache, Apache
Kafka and Kafka are either registered trademarks or trademarks of The Apache Software Foundation in the United States
and/or other countries; no endorsement by The Apache Software Foundation is implied by the use of these marks. Linux® is
the registered trademark of Linus Torvalds in the U.S. and other countries.

Le note di tutti gli altri titolari sono in [TRADEMARKS.md](TRADEMARKS.md): DaemoxCP non è affiliato a nessuno
di loro, né sponsorizzato o approvato da loro, e non mostra nessuno dei loro loghi. Le librerie che il pannello
contiene mantengono le loro licenze, elencate con i loro testi in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md). Il 😈 è
una semplice emoji, un omaggio al BSD Daemon: il disegno ufficiale del BSD Daemon è © Marshall Kirk McKusick e qui
non è incluso. Debezium e tutti gli altri programmi che DaemoxCP Web installa appartengono ai loro autori, con la loro
licenza.
