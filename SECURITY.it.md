# Sicurezza

[English](SECURITY.md) · **Italiano**

## Segnalare una vulnerabilità

Per favore non aprire una issue pubblica per un problema di sicurezza: tutti potrebbero leggerla prima che esista una
correzione.

Segnalalo in privato su GitHub: nella pagina di [DaemoxCP/DaemoxCP-web](https://github.com/DaemoxCP/DaemoxCP-web), *Security*, poi
*Report a vulnerability*. La segnalazione la vede solo chi mantiene il progetto, e la conversazione resta lì finché
non esce la correzione.

Scrivi:

- la versione e la build, dal pannello (*Aggiornamenti*, *La versione di DaemoxCP Web*);
- cosa può fare un attaccante, e da dove: da internet, da un sito, dall'utente di un sito, dal pannello, da un utente
  del server;
- i passi per riprodurlo. Provali solo su un server tuo, mai su quello di altri.

## Versioni supportate

| Versione | Correzioni di sicurezza |
|---|---|
| 1.0.x | sì |

Una correzione arriva come release nuova. Come installarla: [Tenerlo aggiornato](README.it.md#tenerlo-aggiornato).

## Di chi è una release

Ogni release è firmata. Questa è la chiave pubblica del progetto (Ed25519), la stessa per i due pannelli, nel README e dentro
ogni copia del pannello:

```
-----BEGIN PUBLIC KEY-----
MCowBQYDK2VwAyEAqyVRBNQWvAPJCBsgKh47187HhHlOu/x0nLzqeFv0WDA=
-----END PUBLIC KEY-----
```

Come controllare una release con l'`openssl` di FreeBSD, prima di eseguire qualunque cosa: [Il pannello](README.it.md#2-il-pannello).
Il pannello fa lo stesso controllo prima di ogni aggiornamento, e non installa niente che questa chiave non abbia firmato.

## Cosa riguarda

- il pannello;
- i suoi script di installazione e di aggiornamento;
- la configurazione che il pannello scrive per nginx, PHP-FPM, MySQL, Kafka e Kafka Connect (Debezium), fail2ban e pf,
  e gli utenti di sistema che crea per i siti.

Una vulnerabilità di uno di quei programmi va segnalata al suo progetto. La pagina *Aggiornamenti* del pannello
installa le loro correzioni appena FreeBSD le pubblica nei pacchetti. Se la configurazione del pannello peggiora un
problema del genere, o espone qualcosa che non dovrebbe, segnalalo qui.
