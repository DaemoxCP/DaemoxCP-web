# Aggiornare il pannello

[English](README.md) · **Italiano**

Scritta: 26 novembre 2026 · Ultima modifica: 29 dicembre 2026

Come sostituire il pannello che gira su un server con una release più nuova, e come tornare indietro. Fa tutto un
solo programma, `daemoxcp-web-update.sh` (nel repository: `src/main/resources/upgrade/`; nella pagina della release,
accanto al jar):

- `upgrade` mette il jar nuovo al suo posto, si ferma al primo segnale che qualcosa non va, e allora torna da solo al
  pannello di prima;
- `rollback` rimette il pannello di prima (i suoi dati e il suo jar), coi siti accesi;
- `rollback --full` riporta tutto il sistema com'era prima dell'aggiornamento, senza perdere quello che i siti hanno
  scritto nel frattempo nei loro file e in MySQL (i topic di Kafka tornano a quel momento);
- `status` dice a che punto è l'ultimo aggiornamento, o com'è finito;
- `check` dice se una release è più nuova del pannello in uso, e se la sua firma è valida.

I due script di questa cartella, `upgrade-panel.sh` e `rollback-panel.sh`, restano per chi li chiama col vecchio
nome: chiamano il programma (accanto a loro, nel repository, o in `/usr/local/sbin`).

I siti funzionano per tutto l'aggiornamento: si ferma solo il pannello, mentre riparte. Un aggiornamento riavvia il
pannello, quindi tutti rientrano. Alcune versioni ricaricano anche nginx, PHP o MySQL mentre partono, e un sito può
non rispondere per un istante.

## Dal pannello

Quando esce una versione più nuova, la pagina **Aggiornamenti** del pannello mostra il pulsante **Installa la
versione X** (solo a chi gestisce il sistema, dopo aver confermato chi è). Premuto e confermato, il pannello scarica i
quattro file della release (lo fa la sua parte di lavoro, in `/var/db/daemoxcp-web/update-files`: root non scarica
mai niente), poi avvia come root questo stesso programma,
`daemoxcp-web-update upgrade --source /var/db/daemoxcp-web/update-files --version X`, che ne controlla la firma e fa
tutto quello che è scritto qui sotto. La pagina mostra i passi mentre vanno avanti, dice quando il pannello si sta
riavviando, propone di rientrare quando è tornato, e poi mostra com'è finito l'aggiornamento, col comando per tornare
indietro quando c'è. Il registro di quello che è successo è lo stesso che dal terminale. Al suo avvio successivo la
parte di lavoro toglie di nuovo i file scaricati da quella cartella: il programma li aveva già copiati.

Il pulsante non c'è, e la pagina dice perché, quando qualcosa resterebbe a metà: un lavoro del pannello in corso (un
import SQL, un sito in creazione, un certificato, un lavoro sui pacchetti...), un riavvio del server programmato, un
salto di versione di FreeBSD a metà, la parte di lavoro del pannello ferma, un altro aggiornamento in corso. Il
pannello installa il programma a ogni avvio come `/usr/local/sbin/daemoxcp-web-update`; un pannello più vecchio del
pulsante non ha né l'uno né l'altro, e il suo primo aggiornamento si fa dal terminale, come qui sotto.

## Cosa serve

Il programma controlla tutto questo prima di cambiare qualcosa, e si ferma se manca qualcosa:

- un server installato come descrive il [README](../../README.it.md) principale, col pannello che gira come servizio
  `daemoxcp_web` (o `webpanel`, il pannello col suo nome di prima: [Da FreeBSD Web Panel](#da-freebsd-web-panel));
- FreeBSD sui boot environment di ZFS (`bectl check` deve riuscire), con almeno 1 GiB libero nel pool;
- la cartella del pannello (`/home/panel`, coi siti) su un dataset suo, fuori dai boot environment, come in
  un'installazione standard di FreeBSD (`zroot/home`);
- nessun `pkg` o `freebsd-update` in corso nello stesso momento, e nessun salto di versione di FreeBSD a metà;
- una shell di root sul server.

## 1. I file

- **Da una release**: scarica i quattro file della
  [release](https://github.com/DaemoxCP/DaemoxCP-web/releases): `daemoxcp-web.jar`, `daemoxcp-web-release.txt` (il
  prodotto, la versione, la build, il commit e lo SHA-256 del jar), `daemoxcp-web-release.txt.sig` (la sua firma) e
  `daemoxcp-web-update.sh`. Il programma installa il jar solo se la firma è quella del progetto (la sua chiave pubblica
  è scritta nel programma), la versione è più nuova di quella in uso e lo SHA-256 del jar è quello firmato.
- **Costruito da te**: su un computer qualsiasi con Java 25 e Maven, dal repository al commit che vuoi:

  ```bash
  tools/build-jar.sh
  ```

  Scrive `target/daemoxcp-web.jar`, col numero di build e il commit dentro, e stampa lo SHA-256 del jar. Prendi lo
  SHA-256 sul computer dove l'hai costruito, non sul server. Il programma è
  `src/main/resources/upgrade/daemoxcp-web-update.sh` dello stesso commit.

Sul server:

```bash
install -d -m 700 /root/panel-upgrade
```

Dal tuo computer, nella cartella dove sono i file:

```bash
scp daemoxcp-web.jar daemoxcp-web-release.txt daemoxcp-web-release.txt.sig daemoxcp-web-update.sh root@203.0.113.10:/root/panel-upgrade/
```

(Con un jar tuo: il jar e `src/main/resources/upgrade/daemoxcp-web-update.sh`.)

## 2. L'aggiornamento

Da root, coi file di una release:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh upgrade --source /root/panel-upgrade
```

Con un jar tuo, e lo SHA-256 del passo 1:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh upgrade --jar /root/panel-upgrade/daemoxcp-web.jar --sha256 <SHA-256>
```

Ci vuole qualche minuto. Cosa fa, in ordine:

| Passo | Cosa fa | Si ferma se |
|---|---|---|
| 1 | i controlli | non è lanciato da root, o non su FreeBSD; la firma non è quella del progetto, la release non è più nuova, o lo SHA-256 del jar non è quello firmato (o quello atteso); il jar non è un archivio integro; il pannello non gira come servizio; questo jar è già in uso; non c'è un boot environment di ZFS, o c'è meno di 1 GiB libero; la cartella del pannello è dentro il boot environment; è in corso un `pkg` o un `freebsd-update`, o un salto di versione è a metà; è in corso un altro aggiornamento |
| 2 | la fotografia dello stato del server: i servizi accesi in `rc.conf`, MySQL, le porte in ascolto, `nginx -t`, `php-fpm -t`, ogni jail PHP e il PHP-FPM al suo interno, fail2ban, il pannello sulla sua porta, ogni sito a ognuno dei suoi nomi (un sito che non risponde viene richiesto tre volte), i pacchetti bloccati, e l'elenco delle jail PHP | qualcosa è già spento, in errore o non risponde: prima va sistemato quello |
| 3 | ferma il pannello e le sue due parti, crea il boot environment `before-daemoxcp-web-update-<data>`, copia i dati propri del pannello e il jar in uso | il pannello non si ferma, o `bectl` o la copia falliscono: riavvia il pannello di prima |
| 4 | mette il jar nuovo al suo posto e lo avvia, aspetta il lavoro che l'avvio fa in thread suoi dopo di sé (quello delle jail PHP, degli utenti MySQL dei siti, di Kafka: il registro dice `the work at start is over`), poi legge l'avvio nei tre registri: quello della parte root (`panel.log`), della parte web (`panel-web.log`) e della parte di lavoro (`panel-work.log`) | il pannello si ferma mentre parte, l'avvio e il suo lavoro non finiscono entro 15 minuti, o uno dei tre registri ha un avviso, un errore o un'eccezione |
| 5 | confronta lo stato con la fotografia | una riga è cambiata (un sito viene richiesto tre volte prima che la sua risposta conti come cambiata), o un pacchetto che era bloccato non lo è più (i pacchetti bloccati in più vengono solo elencati) |
| 6 | riavvia il pannello, e aspetta il suo lavoro in thread come al passo 4 | un registro del secondo avvio ha una migrazione o un avviso: un secondo avvio non deve trovare niente da fare |
| 7 | confronta di nuovo lo stato con la fotografia, poi toglie le sue copie più vecchie delle tre più recenti | come al passo 5 |

Un avviso che anche il pannello di prima ha scritto al suo ultimo avvio, con le stesse parole, è uno stato del tuo server e non
ferma niente: non l'ha creato il programma, e tornare indietro non lo toglierebbe.

I dati propri del pannello sono quelli che il pannello tiene nella sua cartella: `database`, `config` (i suoi
segreti), `configurations_files` (i virtual host e i certificati di MySQL), `admin_pages`, `install_scripts`, e della
parte di lavoro `work` (il suo database) e `work-config` (il suo file di segreti). I siti, `sql_imports`,
`sql_exports` e `websites_backups` sono dei clienti: il programma non li copia mai, e nessun ritorno indietro li tocca.

Il primo avvio di una versione nuova può eseguire le sue migrazioni: i cambiamenti che portano un server esistente in
linea con la versione nuova. Il programma le elenca. Devono riuscire tutte, e il secondo avvio non deve trovare niente
da fare.

Alla fine stampa `DONE`, e cosa lascia per tornare indietro.

### Il registro dell'aggiornamento

Tutto quello che il programma vede va in una cartella accanto a quella del pannello,
`/home/daemoxcp-web-update-<data>/` (la data è in UTC, e il programma stampa il nome della cartella quando comincia).
`/home` è fuori dai boot environment, quindi la cartella resta anche dopo essere tornati indietro. Contiene:

- `summary.txt`: i jar prima e dopo, il boot environment, dove MySQL tiene i suoi dati, l'esito e le migrazioni;
- la fotografia e lo stato dopo ogni avvio, con le differenze, e l'elenco delle jail PHP;
- i tre registri di ogni avvio, e le migrazioni che ha eseguito;
- la copia dei dati del pannello (`panel-data.tar`) e il jar di prima.

La cartella contiene anche i segreti del pannello (dentro `panel-data.tar`): la legge solo root. Il programma tiene le
tre più recenti di queste cartelle e dei suoi boot environment, e toglie le più vecchie dopo un aggiornamento finito
bene.

L'ultimo stato è in `/var/log/daemoxcp-web/panel-update.status`, anch'esso fuori dai boot environment:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh status
```

Per rileggere un registro con le stesse regole del programma:

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh --check-log /home/daemoxcp-web-update-<data>/first-start-web.log first
```

(`second` per il secondo avvio). Finisce con `outcome: go` o `outcome: STOPPED`.

### Se si ferma

Stampa `STOPPED`, il passo e il motivo:

- **nei passi da 1 a 3** il jar non è stato cambiato e non c'è niente da rimettere: se il pannello era fermo, il
  programma lo riavvia;
- **dal passo 4 in poi** torna da solo al pannello di prima (i suoi dati e il suo jar, poi il suo avvio), e stampa
  `BACK` e il perché. Il boot environment resta, per il ritorno completo.

## Da FreeBSD Web Panel

DaemoxCP Web si chiamava FreeBSD Web Panel fino a novembre 2026. Un server su cui gira ancora (il servizio
`webpanel`, il jar `/home/panel/freebsd_web_panel-1.jar`, il registro `/var/db/webpanel/pannello.log`) passa a
DaemoxCP Web con lo stesso `upgrade` di sopra, dagli stessi quattro file. Mai con `install`: su un server così si
rifiuta, perché un secondo pannello accanto a quello in funzione gli rinominerebbe i file sotto i piedi.

- **Deve girare come servizio.** Se gira dal suo menu nel terminale, prima si installa il servizio dalla sua pagina
  *Server* (*Avvio automatico del pannello*), poi `service webpanel start`.
- **La sua versione.** FreeBSD Web Panel non ha una versione di DaemoxCP Web: ogni release è più nuova, e il
  programma lo chiama `FreeBSD Web Panel 1`.
- **I suoi nomi nuovi.** Il jar nuovo prende il posto di quello vecchio, così lo avvia lo script di avvio vecchio. A
  quel primo avvio il pannello nuovo si dà i suoi nomi: `/var/db/webpanel` diventa `/var/db/daemoxcp-web` (il
  registro `panel.log`), lo script di avvio `webpanel` diventa `daemoxcp_web` con le sue variabili di `rc.conf`, il
  jar `/home/panel/daemoxcp-web.jar`. Il programma li segue mentre il pannello parte, e lo dice; da lì in poi parla
  del servizio `daemoxcp_web`. Quel primo avvio gira coi file del pannello privati (`umask 077`), come lo script di
  avvio nuovo fa girare ogni avvio dopo.
- **Le sue migrazioni.** Il primo avvio mette un server di FreeBSD Web Panel in linea con DaemoxCP Web: l'elenco è
  lungo, e il programma lo stampa. Devono riuscire tutte, e il secondo avvio non deve trovare più niente da fare,
  come per ogni aggiornamento.
- **MySQL da fuori si chiude.** L'installatore di FreeBSD Web Panel scriveva `bind-address = 0.0.0.0` sotto una riga
  `# Network`: MySQL rispondeva su ogni indirizzo IPv4. Il primo avvio trasforma esattamente quelle due righe in
  `127.0.0.1`, come lo installa DaemoxCP Web, e fa ripartire MySQL una volta (spegne anche il protocollo X e non lascia
  più leggere né scrivere file all'SQL, impostazioni che MySQL legge solo quando parte): per quei secondi (11 su una
  copia di prova di un server vero, 20/12/2026) i siti non raggiungono i loro database; `check` e `upgrade` lo dicono
  prima di cambiare qualsiasi cosa. Se dei programmi su altre macchine usano questo MySQL, scegli nella pagina MySQL chi lo raggiunge
  da fuori, subito dopo l'aggiornamento. Un `bind-address` scritto in qualunque altro modo è una scelta, e resta.
- **PHP-FPM lascia finire le richieste quando si ricarica.** Il pacchetto di PHP-FPM chiude ogni richiesta in corso quando
  si ricarica (`process_control_timeout = 0`), e l'isolamento di ogni sito lo ricarica. Il primo avvio scrive
  `process_control_timeout = 10s` nella sezione [global] di php-fpm.conf e ricarica PHP-FPM una volta: quella ricarica
  usa ancora l'impostazione vecchia, quindi una richiesta in corso in quel momento può ricevere un 502, una volta. Ogni
  ricarica dopo, comprese quelle degli isolamenti, lascia finire le richieste in corso, fino a 10 s, e quelle che
  arrivano intanto aspettano invece di fallire. Un valore scritto da te resta.
- **pf si accende.** Un server senza `/etc/pf.conf` e con pf spento riceve al primo avvio le regole pf del pannello,
  e pf si accende (`pf_enable=YES`): SSH come lo ha sshd, i siti (443), il pannello (2096), MySQL solo come dice la
  pagina MySQL. Se `/etc/pf.conf` c'è, resta com'è, e il pannello lo scrive nel suo registro. Un firewall del tuo
  fornitore davanti al server resta davanti a tutti e due.
- **Kafka riceve la sua password.** Kafka e Kafka Connect di FreeBSD Web Panel rispondono a chiunque sulla macchina.
  Il primo avvio accende la loro autenticazione, così entrano solo il pannello e Kafka Connect: Kafka e Kafka Connect
  ripartono una volta, e i connettori passano alla password (la cronologia degli schemi con la password, la password
  di MySQL in un file di Kafka). I connettori tengono i loro offset. Se Kafka Connect resta appeso nel suo arresto, il
  pannello chiude il suo processo e lo scrive nel registro. Se qualcosa non riesce, Kafka resta com'era, senza
  password, e l'aggiornamento si ferma e torna indietro.
- **I connettori ricevono utenti MySQL loro.** FreeBSD Web Panel faceva entrare un connettore con l'utente del database
  di un sito, e dava a quell'utente i diritti di replica su tutti i database. Un connettore così riceve un utente suo,
  come uno nuovo ([Kafka](../../README.it.md#kafka-e-debezium)), e gli utenti dei siti perdono quei diritti.
- **Ogni sito entra in MySQL con un certificato suo.** FreeBSD Web Panel lasciava un certificato client con la sua
  chiave in `/home/panel/configurations_files/mysql/ssl/client/`, che ogni utente della macchina può leggere, e i suoi
  siti si collegano con quello. DaemoxCP Web lo revoca al primo avvio e lega ogni account usato da un sito a un
  certificato suo: il sito lo trova nella sua cartella, `mysql_tls/<utente>.pem` (certificato e chiave in un file
  solo) accanto a `mysql_tls/ca.pem`. FreeBSD Web Panel non registrava il sito dei suoi account, quindi il pannello
  impara dai siti stessi quale sito usa quale account. Prima di cambiare qualsiasi cosa, `upgrade` (e anche `check`)
  legge i file di ogni sito, senza scrivere niente, ed elenca ogni sito che nomina il vecchio certificato: va avanti
  solo quando ognuno di loro nomina anche il suo, col nome dell'account nel percorso, così il sito funziona prima e
  dopo l'aggiornamento. Con mysqli (con PDO gli stessi tre file vanno a `SSL_KEY`, `SSL_CERT` e `SSL_CA`):

  ```php
  $cert = '/home/panel/example.com/mysql_tls/example_user.pem'; // certificato e chiave, un file solo
  $ca = '/home/panel/example.com/mysql_tls/ca.pem';
  $key = $cert;
  if (!is_readable($cert)) { // prima dell'aggiornamento
      $old = '/home/panel/configurations_files/mysql/ssl/client/';
      [$key, $cert, $ca] = [$old . 'client-key.pem', $old . 'client-cert.pem', $old . 'ca-cert.pem'];
  }
  $mysqli = mysqli_init();
  $mysqli->ssl_set($key, $cert, $ca, null, null);
  $mysqli->real_connect('127.0.0.1', 'example_user', $password, 'example_db', 3306, null, MYSQLI_CLIENT_SSL);
  ```

  L'elenco dice, per ogni sito, quali suoi file nominano solo il vecchio certificato, e quali account non sono del
  pannello o sono nominati da due siti; mai una riga di un file. Al primo avvio ogni account riceve il suo sito, come lo
  mostra la pagina dei database, e il suo certificato va nella cartella di quel sito; da lì le righe vecchie non vengono
  più raggiunte, e si possono togliere.

  Va preparato anche un sito che si collega senza certificato, o senza nessuna cifratura: dopo l'aggiornamento ogni
  account chiede una connessione cifrata, e uno di questa macchina anche il suo certificato. Quindi ogni account MySQL
  del pannello deve essere nominato dal sito che lo usa, e l'elenco dice quali non sono nominati da nessuno: fermano
  l'aggiornamento. Un sito così continua come adesso finché il suo certificato non c'è:

  ```php
  $cert = '/home/panel/example.com/mysql_tls/example_user.pem';
  $mysqli = mysqli_init();
  if (is_readable($cert)) { // dopo l'aggiornamento
      $mysqli->ssl_set($cert, $cert, '/home/panel/example.com/mysql_tls/ca.pem', null, null);
      $mysqli->real_connect('127.0.0.1', 'example_user', $password, 'example_db', 3306, null, MYSQLI_CLIENT_SSL);
  } else { // prima dell'aggiornamento
      $mysqli->real_connect('localhost', 'example_user', $password, 'example_db');
  }
  ```

  Per un account che non usa nessun sito (di un programma, o ormai di nessuno) dillo col suo nome, una volta per account:
  `daemoxcp-web-update upgrade --source CARTELLA --account-after UTENTE` (lo prende anche `check`). Non ferma più
  l'aggiornamento; ciò che dopo si collega con quell'account ha bisogno del suo certificato, dalla pagina SSL.

  Un sito che tiene una copia di quel certificato in una cartella sua (o di un altro certificato client della CA di
  MySQL) lo usa lo stesso: il primo avvio revoca tutti i certificati client di prima. Il programma non può vedere quale
  file del sito legge una copia, quindi un sito così è pronto quando il suo codice nomina `mysql_tls/<utente>.pem` come
  sopra, con la sua copia come certificato di prima. Fuori dai siti, una cartella di `/home/panel` i cui file nominano
  il certificato condiviso (un tuo programma, la cartella di un sito che non viene più servito) ferma anche lei
  l'aggiornamento: dopo, nessun account entra con quel certificato. Togli la riga se non la usa niente. Una cartella che
  tiene solo copie (un backup) viene elencata, e non lo ferma. Fuori da `/home/panel` non viene letto niente: cerca tu
  ogni altro programma che si collega a MySQL con quel certificato.

  Se lo usa un tuo programma in una cartella così, nomina la cartella quando aggiorni, una volta per cartella, col suo
  nome in `/home/panel`: `daemoxcp-web-update upgrade --source CARTELLA --own-cert-after NOME` (lo prende anche
  `check`). Quella cartella non ferma più l'aggiornamento, e l'elenco dice cosa succede dopo; un nome che non è una
  cartella così lo ferma, e un sito non si nomina mai così. Dal primo avvio il programma non raggiunge più MySQL, finché
  non gli dai un certificato suo per il suo account MySQL dalla pagina SSL: *Configura* in *Gestione SSL di MySQL*, poi
  in *Certificati client* scegli l'account e *Crea e scarica*, oppure, per un account fatto a mano, *Lega a un
  certificato suo* in *Account MySQL fatti fuori dal pannello*. Lo ZIP contiene il certificato, la sua chiave e la CA, e
  la chiave c'è solo lì: metti i file dove li legge solo l'utente del programma, fai puntare la configurazione del
  programma a loro, e tieni lo ZIP al sicuro. Se l'aggiornamento torna indietro, da solo o con `rollback`, il
  certificato di prima resta revocato: finché non aggiorni di nuovo, si può copiare per il programma la copia del
  pannello per quell'account, `configurations_files/mysql/ssl/accounts/<utente>/client.pem` (certificato e chiave) con
  `ca.pem` accanto, tutti e due di root.
- **I ritorni indietro** ridanno FreeBSD Web Panel coi suoi nomi. `rollback` rimette lo script di avvio `webpanel` e
  le sue variabili di `rc.conf` (dalle copie che il programma ha preso prima che partisse il jar nuovo), toglie quelli
  di DaemoxCP Web, ridà alla cartella dei dati e ai suoi file i nomi di prima, e avvia il jar vecchio. Ridà il
  pannello, non il sistema: pf, `my.cnf` e la password di Kafka restano come li ha lasciati il pannello nuovo, quindi
  la pagina Kafka del pannello vecchio non raggiunge più Kafka Connect. `rollback --full` lo fa col boot environment,
  dove stanno gli script di avvio, `rc.conf`, `/etc/pf.conf`, `my.cnf`, la configurazione di Kafka e `/var/db`, così
  dopo il riavvio anche pf, la configurazione di MySQL e Kafka sono com'erano. I dati di MySQL restano con tutti e due,
  compresi i suoi utenti e i loro diritti: dopo `rollback --full` un connettore che entrava con l'utente di un sito non
  gira (quell'utente non ha più i diritti di replica), e va rifatto nella pagina Kafka. Con tutti e due restano anche i
  certificati di MySQL, insieme ai suoi utenti: ogni account continua ad aprirsi col certificato suo, che il suo sito
  tiene in `mysql_tls/`. FreeBSD Web Panel fa girare il PHP di ogni sito come www, quindi tutti e due danno alla
  `mysql_tls/` di ogni sito il gruppo www (proprietario root, permessi uguali): con quel pannello www legge comunque
  tutti i file di tutti i siti, compresa la password del database. Misurato sulla prova generale: i siti tengono MySQL
  con tutti e due. Il prossimo aggiornamento ridà ogni cartella all'utente del suo sito.

## Tornare indietro

Una volta partito il jar nuovo, rimetti il jar di prima solo col programma. Copiare il jar vecchio sopra quello nuovo
non è un ritorno indietro: le migrazioni della versione nuova possono aver cambiato i dati del pannello in modi che il
pannello di prima non conosce.

### Solo il pannello

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh rollback
```

Ferma il pannello, mette da parte i suoi dati di adesso (nella cartella dell'aggiornamento), rimette la copia e il jar
di prima, e lo avvia. I siti restano accesi. Dopo aver rimesso i file dei virtual host ricarica nginx, ma solo se
`nginx -t` li accetta; altrimenti nginx continua a servire quello che aveva, e il programma lo dice. Un virtual host
aggiunto dopo l'aggiornamento non viene più servito (i suoi file restano nella sua cartella): il programma lo elenca, e
lo si può aggiungere di nuovo dal pannello. Senza una cartella usa quella dell'ultimo aggiornamento; se ne può indicare
una più vecchia: `rollback /home/daemoxcp-web-update-<data>`. I certificati di MySQL (`configurations_files/mysql/ssl`)
restano come sono adesso: gli utenti di MySQL, che restano coi suoi dati, si aprono con quelli, e la sua configurazione
li nomina.

### Tutto

```bash
sh /root/panel-upgrade/daemoxcp-web-update.sh rollback --full
```

```bash
shutdown -r now
```

Non riavvia da solo, così scegli tu il momento. Cosa fa:

- **Prima guarda le jail PHP.** La loro configurazione è nel boot environment, i loro dataset no: se dopo
  l'aggiornamento una jail è stata creata, tolta o aggiornata, le due cose non combacerebbero più, quindi si ferma e
  dice quale. In quel caso non cambia niente.
- **Tiene i database dei siti.** Su FreeBSD MySQL tiene i suoi dati in `/var/db/mysql`, dentro il boot environment,
  quindi un semplice `bectl activate` perderebbe tutto quello che i siti hanno scritto dopo l'aggiornamento. Il
  programma ferma MySQL e copia i suoi dati di adesso nel boot environment di prima, come utente `mysql` (mai da root,
  che leggerebbe quello che `mysql` può mettere nella sua cartella); i dati del momento dell'aggiornamento restano
  accanto, in `/var/db/mysql.before-rollback-<data>`. MySQL resta fermo fino al riavvio, così non viene scritto niente
  che la copia perderebbe: fino ad allora i siti non raggiungono i loro database.
- **Si ferma prima** se MySQL stesso è stato aggiornato dopo il pannello (i dati scritti da un MySQL più nuovo non
  partono con quello più vecchio), se nel pool non c'è spazio per la copia, o se nella cartella di MySQL c'è qualcosa
  che non è di `mysql`. In quel caso non cambia niente.
- **Attiva il boot environment** creato dall'aggiornamento, per il prossimo avvio: pacchetti, configurazioni, utenti,
  crontab e il registro del pannello tornano a quel momento.
- **Torna indietro anche Kafka.** I suoi dati (`/var/db/kafka`) sono nel boot environment e non vengono copiati: i topic,
  gli offset e i connettori tornano al momento dell'aggiornamento, e quello che è stato scritto nei topic dopo è perso.
  Un connettore rilegge poi da MySQL quello che è venuto dopo, finché MySQL conserva quei log binari.
- **Rimette i dati del pannello e il suo jar** dalle loro copie. I dati di dopo l'aggiornamento restano nella cartella
  dell'aggiornamento.
- **I file dei siti non vengono toccati.** Sono fuori dal boot environment. Tornando a FreeBSD Web Panel cambia solo il
  gruppo della `mysql_tls/` di ogni sito (www), perché il suo PHP legga il suo certificato.
- **I certificati di MySQL restano come sono adesso**, coi suoi utenti, come nel ritorno del solo pannello, e il file
  TLS di MySQL di prima (`/usr/local/etc/mysql/conf.d/panel-ssl.cnf`, nel boot environment) riceve la riga del loro
  elenco delle revoche (`ssl-crl`, valido 20 anni: nessuno deve rinnovarlo), così un certificato revocato dal pannello
  nuovo resta rifiutato. Solo se quel file nomina la CA del pannello; altrimenti il programma dice che lì MySQL non
  controllerà le revoche. Se il pannello di prima riscrive il file (la sua pagina SSL), la riga se ne va, fino al
  prossimo aggiornamento.

Quindi torna indietro quello che il *pannello* ha registrato dopo l'aggiornamento. Il programma lo elenca alla fine:

- un virtual host aggiunto dopo l'aggiornamento non viene più servito dopo il riavvio; i suoi file restano nella sua
  cartella, e lo si può aggiungere di nuovo dal pannello;
- un database creato dopo l'aggiornamento è ancora in MySQL, ma il pannello non lo elenca più.

Dopo essere tornati indietro, lo stesso aggiornamento si può rifare.

## Dopo

- *Aggiornamenti* → *La versione di DaemoxCP Web* mostra la versione nuova.
- I siti rispondono, e la pagina *Home* mostra i servizi accesi.

Il programma tiene i suoi tre boot environment e le sue tre cartelle più recenti. Per toglierne uno prima, quando il
pannello nuovo ha funzionato per qualche giorno:

```bash
bectl destroy -o before-daemoxcp-web-update-<data>
```

```bash
rm -r /home/daemoxcp-web-update-<data>
```

Dopo essere tornati indietro con `--full`, si possono togliere anche i dati MySQL del momento dell'aggiornamento, una
volta che i siti funzionano:

```bash
rm -r /var/db/mysql.before-rollback-<data>
```

Gli aggiornamenti fatti prima di questo programma (`upgrade-panel.sh` fino alla 0.9) hanno lasciato
`before-panel-upgrade-<data>` e `/home/panel-upgrade-<data>`: il programma non li toglie mai, e
`rollback --full /home/panel-upgrade-<data>` ci torna ancora.
