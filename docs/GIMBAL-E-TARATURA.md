# Il gimbal e la sua taratura

Il gimbal della Luna Ultra si comanda con il codice **226** (`0x00E2`). Sui firmware recenti lo
stesso comando sa anche **andare a un angolo** e **dire dove si trova** (sezione 0); sui vecchi
il gimbal **non dice mai dove si trova**, e tutto il resto di questo documento discende da
quella mancanza.

Codice: `gimbal/GimbalController.kt` (movimento, angoli e stima), `gimbal/GimbalCalibrator.kt`
(il flusso), `gimbal/GimbalGyroMeter.kt` (registrazione e misura), `stitch/InstaTrailer.kt`
(lettura del sensore) e `data/GimbalCalibration.kt` (il profilo salvato).

---

## 0. A gradi: SET_ANGLE e GET_ANGLE

Il campo 1 di `GIMBAL_CONTROL` porta un'azione. Oltre alle tre che usavamo (1 levetta,
2 ricentra, 3 fronte/selfie) lo schema dell'app ufficiale 2.34.5 ne ha altre due, che l'app non
manda mai ma il firmware esegue (trovate da `erik-sutton95/OpenInstaCine`, provate da loro sul
firmware 1.1.15):

| azione | corpo | risposta |
|---|---|---|
| **5 `SET_ANGLE`** | `08 05 2a <len> 15 <pitch float> 1d <yaw float>` | `grf = 1` e la posa di partenza se accetta; vuota se rifiuta |
| **6 `GET_ANGLE`** | `08 06` | `GimbalControlResp { grf = 1; roll = 2; pitch = 3; yaw = 4 }` |

- Gradi, **rispetto all'impugnatura**; yaw positivo a destra, pitch positivo in su. Lo zero è lo
  stesso dell'app: il fronte all'accensione.
- Nella richiesta pitch è il campo **2** di `Angle` e yaw il **3**; nella risposta pitch è il **3**
  e yaw il **4**. Gli assi a zero non si scrivono.
- Nella risposta a GET, `grf = 0` vuol dire arrivato; `1` in viaggio o bersaglio irraggiungibile.
- Lo yaw della camera sta in ±180°; il pan dell'app in un pezzo solo da -57° a +235°. Si taglia
  nel buco meccanico (-125°…-58°, centro -92°): `panFromCameraYaw`/`cameraYawFromPan`.
- La camera va **sempre alla sua velocità piena** (75-90 °/s misurati da OpenInstaCine): il
  comando non ha una durata.

### Misurato su questa camera, firmware v1.1.22 (31/10/2026)

Dal PC collegato al Wi-Fi della camera, prima con uno script di prova e poi con la prova dal
vivo `GimbalAbsoluteLiveTest`, che usa le classi dell'app. Si rilancia così, con la camera
accesa e il telefono staccato (la camera accetta un solo controllo alla volta):
`LUNA_LIVE=1` nell'ambiente e `testDebugUnitTest --tests "it.persoft.lunaultra.GimbalAbsoluteLiveTest"`.

| prova | risultato |
|---|---|
| GET_ANGLE a riposo | pan 0,00° · tilt -2,6° (la posa di riposo), risposta in 10-30 ms |
| levetta orizzontale +40 per 0,8 s | yaw **+17°**: il verso positivo della levetta è lo yaw positivo, come il pan dell'app |
| tilt 15° · pan 30° | arrivato in **0,6 s**, riletto 15,00° · 30,01° |
| tilt -20° · pan -40° | arrivato in **1,2 s**, riletto -20,00° · -40,01° |
| pan 120° da 0° | arrivato in 2,1 s |
| pan 200° (yaw -160°) da 120° | arrivato in 1,4 s, passando da 180° |
| tilt 80° | arrivato in 1,4 s |
| tilt -70° | **fermo a -54,5°**, `grf` resta 1 e la 8302 alza il fine corsa del pitch: il fine corsa basso di questo esemplare è -54,5°, non -57° |

**Il gimbal dorme.** Finché un'app non entra nel mirino la testa sta giù e i comandi vanno
persi: è il campo 5 (`sleep`) della notifica 8302. Da addormentato la camera **risponde lo
stesso** a SET_ANGLE (con `grf` 0 o 1, a caso) e a GET_ANGLE rilegge l'ultimo angolo come se
niente fosse: una lettura non basta a dire che il gimbal è lì. Lo sveglia il comando **118
`SET_ACCESS_CAMERA_FILE_STATE` con stato 5 (mirino)**, quello che l'app ufficiale manda
entrando nel mirino. Due dettagli misurati:

- circa **un secondo dopo il risveglio** la testa torna da sola in posa di riposo, e un SET
  mandato in quel secondo viene annullato: dopo il risveglio si aspettano 2 s;
- senza anteprima video (dal PC) il gimbal si **riaddormenta dopo circa un minuto**. Col
  telefono l'anteprima è accesa durante gli scatti, ma l'app non ci conta.

Come lo usa l'app:

- **A ogni connessione** chiede GET_ANGLE (`MainViewModel.syncGimbalFromCamera`): la posizione
  diventa quella vera e `GimbalController.absolute` dice se questo firmware lo sa fare. Un corpo vuoto vuol dire
  firmware vecchio, e resta la navigazione a stima.
- **Gli scatti fotografici** (panoramiche e sequenze di foto) vanno a gradi:
  `moveToPositionAtMaximum` manda SET_ANGLE e rilegge l'angolo ogni 80 ms finché `grf = 0`
  ed entro 0,5°. Se la camera rifiuta, ripiega sulla velocità invece di perdere lo scatto.
- **Il risveglio è automatico.** Prima di un SET, se l'ultima 8302 dice che il gimbal dorme
  (`GimbalLimitMonitor.asleep`), l'app manda il 118 «mirino» e aspetta 2 s. E se la camera
  accetta l'angolo ma la testa non si muove — addormentata senza che la notifica sia arrivata —
  la sveglia e riprova una volta.
- **Accanto a ogni foto va l'angolo riletto** a gimbal fermo, non il bersaglio (`ShotAngle.measured`).
  Un bersaglio fuori corsa la camera lo accetta e si ferma dove può: lo scatto si fa lì, con
  l'angolo vero e un avviso nel log.
- **Quelle foto non toccano la taratura.** Nel passaporto EXIF la scala vale **0**, che vuol dire
  «angoli letti dalla camera»: l'unione corregge la panoramica come sempre, ma non scrive niente
  nel profilo, che serve solo alla navigazione a stima (sezioni 2-4).
- **Lo zero di accensione** è un SET_ANGLE a 0/0, da qualunque lato. Dopo il mezzo giro fronte/selfie
  la posizione si rilegge: il selfie è a 180°, non a uno zero nuovo.
- **Un punto si salva con l'angolo letto** a gimbal fermo (`settledPosition`), non con la stima
  (dal 24/12/2026). Quel giorno il punto A era stato salvato a pan 12,4° mentre la camera, al primo
  SET_ANGLE, ne dichiarava -40,9°. I punti salvati a stima (`Waypoint.readFromCamera` falso) su
  una camera che sa dire l'angolo non si percorrono: l'app chiede di aggiornarli con «Qui».
- **Al punto di partenza si va con SET_ANGLE**, prima di registrare. Il «vai al punto» con i secondi
  va invece a velocità, e all'arrivo un SET_ANGLE rifinisce la posa esatta (non durante la
  calibrazione, che misura proprio la corsa a velocità).
- **Il movimento che si registra** — video e timelapse — resta a velocità, perché SET_ANGLE va solo a
  fondo scala: è descritto qui sotto.
- **Le immagini non spostano più il gimbal** dove l'angolo si legge: la miniatura si confronta e
  l'esito va nel log, niente impulsi. Il 31/10 quattro impulsi avevano portato il tilt da 1,6° a
  3,96° partendo da una posa esatta. Sui firmware vecchi la correzione visiva resta.
- Le letture ripetute durante uno spostamento non vanno nel log (`requestRaw(silent = true)`):
  dieci al secondo coprirebbero tutto il resto. Il primo GET di ogni connessione sì.
- **Ogni tratto di video e timelapse parte dalla posizione letta**, non da quella stimata: la
  stima può scivolare lungo un tratto, ma non si porta dietro l'errore dei tratti prima.

### Il movimento del video, senza scatti (`followPath`, 24/12/2026)

La camera accetta solo percentuali intere, e un gradino vale 0,65 °/s: un tratto lento cade quasi
sempre in mezzo a due comandi. Il ciclo di prima calcolava, dieci volte al secondo, la velocità
come «errore diviso il tempo di un giro»; il comando partiva arrotondato, ma la stima teneva il numero
con la virgola. Simulato sul tratto del 24/12 (-71,2° di pan e +2,9° di tilt in 30 s): venti
cambi di velocità sul pan, cento sul tilt fra 0 e 1%, e arrivo 5,4° prima del punto.

Adesso (`PathFollower`):

- la velocità è quella **del percorso**, più un ritocco lento verso la posizione vera (0,6 al
  secondo per grado di errore, mai oltre 0,3 °/s o il 15% della velocità);
- fra due comandi interi si **alterna**, quaranta volte al secondo (`commandRateHz`), tenendo il conto
  dei gradi dovuti: la media è esatta e l'inerzia della testa — un terzo di secondo — smussa il resto;
- la stima integra il comando **intero che è partito**, e ogni 250 ms si corregge con un GET_ANGLE
  che non ferma i comandi;
- a fine tratto c'è solo lo stop, niente ultimo colpo verso il punto.

`PathFollowerTest` lo prova contro un gimbal finto con curva e inerzia misurate. **Sulla camera
vera non è ancora stato provato**: come la testa risponde a impulsi di 25 ms all'1% lo dirà il
primo video.

### La calibrazione a gradi: la fa l'app, in un minuto

Dove la camera dice dove si trova il gimbal, la calibrazione non la deve fare nessuno.
`GimbalAngleCalibrator` misura le stesse due cose della calibrazione classica (sezioni 1-4),
leggendole invece di dedurle dalle immagini:

1. **i fine corsa**: SET_ANGLE apposta oltre la corsa — tilt -89° e +90°, pan -85° e 255°
   (quest'ultimo partendo da 215°, così la camera non può scegliere di girare dalla parte del
   fermo) — e si rilegge dove si ferma;
2. **il verso della levetta** su ogni asse, con una corsa breve al 20%, invece di presumerlo;
3. **la curva di velocità**: per le intensità 3, 5, 10, 20, 35, 50, 65, 80, 90 e 99% l'asse
   parte da un punto con tutta la corsa davanti, la levetta va a 40 colpi al secondo e l'angolo
   si rilegge ogni 50 ms. La velocità è la pendenza ai minimi quadrati (`steadyRate`), saltando i
   primi 0,35 s di rampa.

Ne esce un `GimbalCalibrationProfile` dello stesso formato (`buildAngleProfile`), con
`measuredByAngles = true` e la scala a 1: video, timelapse, levetta e pianificatore lo usano
senza sapere da dove viene. Il ritaglio del fotogramma resta quello misurato dall'unione.

Misurata sulla camera (firmware v1.1.22, 31/10/2026, `GimbalAbsoluteLiveTest`): **88 s** in
tutto. Fine corsa pan -58,8° … 233,7°, tilt -57,0° … 90,0°; levetta positiva = angolo crescente
su entrambi gli assi. La curva, regolare e crescente fino al 99%:

| intensità | 3% | 5% | 10% | 20% | 35% | 50% | 65% | 80% | 90% | 99% |
|---|---|---|---|---|---|---|---|---|---|---|
| pan °/s | 1,95 | 3,23 | 6,45 | 12,76 | 21,95 | 30,13 | 39,08 | 48,00 | 52,21 | 59,39 |
| tilt °/s | 1,65 | 2,74 | 5,47 | 10,84 | 18,37 | 25,97 | 32,85 | 40,31 | 45,45 | 50,76 |

**Il gimbal addormentato non sempre lo dice.** Messo a dormire apposta (118 con stato 1), la
camera non ha mandato la 8302, ha accettato il SET con `grf = 1` e ha riletto un angolo che
tremava di 0,14°. Per questo «non si è mosso» non vuol dire «nessuna variazione fra due
letture» ma **meno di 1,5° (o del 10%) di strada verso il bersaglio**: lì l'app lo sveglia e
riprova, e il secondo tentativo è arrivato esatto.

**Quando parte.** Da sola alla connessione (`MainViewModel.syncGimbalFromCamera`) se il profilo
non c'è, non è stato misurato a gradi o è di un altro firmware — quindi una volta sola per
firmware — e non se la camera sta registrando o gira una sequenza. Il pulsante di calibrazione,
su queste camere, fa questa invece di quella classica (`GimbalCalibrator.start`). La classica
da sette minuti resta per i firmware che gli angoli non li conoscono.

---

## 1. Navigazione a stima, e perché è fragile

Non c'è ritorno di posizione, quindi durante l'uso:

```
posizione += velocitàGiroscopicaMisurata × tempo
```

Prima la velocità nasceva dividendo gli estremi di catalogo per gli impulsi contati fra i fine
corsa. Il difetto era nel numeratore: **la corsa in gradi non l'aveva misurata nessuno** —

```
pan   −57° … +235°     (292° di corsa)
tilt  −57° … +120°     (177° di corsa)
```

Ora quei numeri servono solo a descrivere i limiti. La curva di velocità viene dal giroscopio
della camera: per ogni intensità registra un'andata e un ritorno e integra direttamente i gradi.

Nota sullo zero: i gradi seguono il sistema pubblicato da Insta360, dove **lo zero è
l'inquadratura frontale all'accensione**, non il punto medio meccanico. È per questo che la
Luna ha poca corsa a sinistra dello zero e molta di più a destra.

---

## 2. La scoperta: il gimbal si muove più di quanto gli si chiede

Le nove foto di una panoramica, misurate una contro l'altra riconoscendo i dettagli, dicevano
che a **32° chiesti ne corrispondevano 42**. Il verticale sbagliava del **31%**, l'orizzontale
del **22%**.

Il che implica una corsa reale di circa **232°** in verticale e **357°** in orizzontale. Quel
357 assomiglia a un giro intero troppo per essere un caso.

L'errore è **puramente moltiplicativo**, quindi non c'è niente da rifare: si moltiplica per un
fattore e tutta la scala si rimette a posto. I due fattori vivono nel profilo
(`panAngularScale`, `tiltAngularScale`) e li misura **l'unione delle panoramiche**, a ogni
unione, confrontando quanto le foto si sono spostate davvero con quanto era stato chiesto.

Misura del 26 agosto, nove scatti:

```
Inclinazione presa dalla gravità: 0°→6,9°, 32°→47,0°, −32°→−32,1°
(il gimbal si muove ×1,235 di quanto gli si chiede)
```

---

## 3. Il gimbal non è lineare

Le giunzioni della stessa panoramica, chiesto contro fatto:

| giunzione | chiesti | fatti | rapporto | dettagli |
|---|---|---|---|---|
| verticale 1→6 | +38,89° | +39,32° | ×1,011 | 236 |
| verticale 2→5 | +39,00° | +39,49° | ×1,013 | 11 |
| verticale 3→4 | +39,01° | +39,57° | ×1,014 | 294 |
| verticale 6→7 | +40,15° | +40,31° | ×1,004 | 56 |
| orizzontale 5→6 | −49,13° | −58,19° | ×1,184 | 12 |

Il verdetto lo dice in chiaro:

> **I rapporti ballano di 0,180: non è solo scala storta, il movimento risponde in modo
> diverso a seconda di dove si trova.**

(Quei rapporti sono già *dopo* la correzione ×1,235 sugli angoli nominali: quello che resta è
il residuo non lineare.)

Conseguenza pratica: **chi misura poco misura un tratto di corsa, non la corsa.** Una
panoramica corta, tutta nella stessa zona dell'asse, dà un fattore giusto **per quella zona** e
sbagliato altrove.

---

## 4. L'altalena, e la regola che ne è nata

Successe questo, in due unioni consecutive:

1. Una panoramica di **quattro** foto, verticale, con **una sola giunzione** misurata, a
   ±47°, riscrisse nel profilo un fattore ×1,111.
2. Il giro dopo, la panoramica di **nove** foto a ±32° lo riscrisse indietro a ×1,235.
3. Poi di nuovo le quattro, poi di nuovo le nove.

**Nessuna delle due misure era sbagliata.** Erano misure di due tratti diversi di un asse non
lineare, e ognuna, applicata all'altro tratto, peggiorava le cose.

La regola, per parole dell'utente: *la taratura va fatta solo su panoramiche che hanno almeno
un tot numero di foto.* Tradotta in codice
(`PanoramaStitcher`, costanti in fondo al file):

| costante | valore | perché |
|---|---|---|
| `CALIBRATION_MIN_SHOTS` | **6** | sotto, si sta misurando un tratto |
| `CALIBRATION_MIN_JUNCTIONS` | **2** per asse | una sola giunzione non dice se l'errore è costante |
| `CALIBRATION_MIN_TILT_LEVELS` | **3** altezze diverse | perché la gravità possa tirare una retta che significhi qualcosa |

In più il fattore **non si scrive mai se è stato preso in prestito dall'altro asse**
(`borrowed`): un pan dedotto dal tilt non è una misura del pan.

**Cosa resta comunque acceso.** Il gate riguarda **solo la scrittura del profilo**. La
correzione misurata su *questa* panoramica si applica lo stesso a *questa* panoramica — il che
è giusto: là il fattore è misurato esattamente dove serve. Il log dice sempre cosa è successo e
perché:

```
Scala orizzontale misurata ×1,111 non scritta nel profilo: servono almeno 6 scatti, qui sono 4
```

---

## 5. Le strade per misurare la scala

### 5.1 La curva completa: il giroscopio continuo (preferita)

Il blocco `0x0300` di un video — e del suo proxy LRV — contiene l'intera registrazione del
giroscopio a **1 kHz**. La taratura fa, per ogni intensità e per ogni asse:

1. avvia il live stream, indispensabile perché la Luna salvi la cattura;
2. registra un breve video e usa il tratto iniziale fermo per misurare il bias;
3. comanda un movimento positivo, una pausa e lo stesso movimento negativo;
4. scarica solo l'LRV, riconosce i due tratti e integra il quaternione tridimensionale;
5. media i gradi dei due versi e cancella solo il clip temporaneo appena creato.

Le intensità 1–10% durano due secondi, le altre uno. La misura non dipende dal campo visivo,
dalla scena o dalla corsa dichiarata.

### 5.2 Il tilt nelle foto: la gravità (controllo indipendente)

Con tre o più altezze diverse, la gravità dà l'inclinazione vera di ogni scatto e la scala è
la pendenza della retta «comandato → misurato». **Non dipende da niente di ottico**, non
dipende dal riconoscimento dei dettagli, non fallisce su una parete uniforme. È la misura
migliore che il sistema abbia per verificare a posteriori il verticale.

### 5.3 Le foto e la chiusura del giro (rifinitura)

Per il pan la gravità è cieca, ma il giroscopio continuo del video non lo è. Le foto restano
comunque un secondo righello:

- **le giunzioni orizzontali** della panoramica (nella tabella qui sopra: una sola, con 12
  dettagli — troppo poco per fidarsi);
- la **chiusura del giro**, riconoscendo che l'immagine è tornata dov'era.

Queste misure possono rifinire il profilo, ma non sono più la sorgente primaria della curva.

---

## 6. Le prove che il calibratore esegue

| prova | cosa misura | come |
|---|---|---|
| curva di risposta | gradi al secondo per ogni intensità 1…100 | andata e ritorno integrati dal giroscopio a 1 kHz nell'LRV |
| fine corsa | estremi raggiungibili e tempo per attraversarli | la camera annuncia il limite, il tempo si cronometra |
| andata e ritorno | se il modello sa muoversi | 45° in orizzontale, +45°/−30° in verticale al 30%, e si guarda quanto torna indietro |
| ripetibilità dello zero | se lo zero resta lo zero | ritorno a zero e confronto dell'inquadratura entro 28 px |

Il profilo è valido solo se ha almeno **8 intensità** misurate, fra cui **una sotto il 10%** e
**il 100%**, e fine corsa affidabili su entrambi gli assi. Quando non lo è, `invalidReason`
dice **quale intensità e quale asse** mancano — perché «Misure insufficienti (42/42)» non è una
diagnosi: quel 42 su 42 dice che tutti i campioni raccolti erano buoni, e nasconde che a
mancare erano quelli mai raccolti.

Nota su L/M/V: le tre velocità nominali **non entrano nel modello**. Il relativo comando può
andare in timeout e le prove fisiche indicano la stessa velocità; la variabile affidabile è
l'intensità 1…100 mandata direttamente al comando 226.

---

## 7. Riassunto: i numeri di oggi

| grandezza | valore | fonte | fiducia |
|---|---|---|---|
| corsa pan di catalogo | −57°…+235° | specifiche | usata per i limiti, non per la curva |
| corsa tilt di catalogo | −57°…+120° | specifiche | usata per i limiti, non per la curva |
| pan al 20% | **12,86 °/s** | giroscopio, andata/ritorno | scarto 0,12° |
| pan al 50% | **32,14 °/s** | giroscopio, andata/ritorno | scarto 0,42° |
| pan al 80% | **51,30 °/s** | giroscopio, andata/ritorno | scarto 0,02° |
| scostamento dello zero in tilt | **+6,9°** | gravità | ripetibile entro 0,1° |
| non linearità | ±0,180 sul rapporto | giunzioni | reale, non ancora modellata |

---

*© Persoft di Patassini Alessandro — licenza MIT*
