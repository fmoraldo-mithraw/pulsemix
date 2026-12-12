# Les transitions dans PulseMix — état des lieux

Ce document décrit **toutes** les transitions sonores de l'application :
qui les déclenche, comment elles sont réalisées techniquement, dans quels
cas elles s'appliquent, et où sont leurs limites. Il est écrit à partir du
code (`player/PlayerCore.kt`, `player/DeckEngine.kt`, `player/DjMixer.kt`,
`player/PlaybackService.kt`, `player/AlarmClock.kt`, `mix/MixEngine.kt`) et sert de référence : quand le
comportement change, ce fichier doit changer avec.

Les sections finales listent les anomalies relevées par la première
relecture (§7), les améliorations qui en ont découlé (§8) et la refonte du
moteur de fondu des modes ExoPlayer (§9).

---

## 1. Vue d'ensemble

PulseMix a **deux moteurs de lecture**, donc deux familles de transitions :

| Mode | Moteur | Transitions | Réglage utilisateur |
|---|---|---|---|
| **NORMAL** (lecture classique, playlists, file) | ExoPlayer (media3) | fondu croisé « deux platines » entre morceaux entiers, avec échange de basses | *Fondu croisé* on/off + durée 3-15 s |
| **DOUCE** (sélection du plus doux au moins doux) | ExoPlayer | identiques à NORMAL | idem |
| **MIX** (plan de mix : phases → morceaux entiers) | ExoPlayer | identiques à NORMAL, plus l'enchaînement en fondu d'un mix au suivant | idem |
| **DJ** (set : phases → *passages forts* d'une minute) | `DjMixer` (AudioTrack + décodage maison) | jonctions battues, comptées en mesures : calage de tempo partagé, filtres, échange de basses ; en pro : loop roll, reverb wash, brake, spinback, normales ×2 | *Transitions pro* on/off |

À côté de ces deux familles, trois mécanismes « transversaux » modifient le
son au moment d'un changement : le **micro-fondu de pause/reprise**, la
**minuterie de sommeil** (fondu de 30 s), et le **réveil** (canal alarme,
rampe de volume). Ils sont traités au §5.

Deux principes valent partout :

- **Deux sources sonnent réellement ensemble.** Un fondu croisé n'est jamais
  un fondu vers le silence suivi d'une montée : le morceau sortant continue
  pendant que l'entrant arrive.
- **Un son qui s'entend ne change jamais de lecteur.** Le morceau sortant
  finit là où il jouait, sans y être touché ; c'est l'entrant qui démarre
  ailleurs, depuis le silence (§2.1, et un seul flux de sortie en DJ, §3).
- **Un geste prime toujours sur l'automatisme.** Suivant, précédent,
  déplacement dans le morceau, nouveau lancement : ce qui attendait est
  appliqué ou jeté, mais jamais rejoué *par-dessus* le geste.

---

## 2. Modes ExoPlayer (NORMAL, DOUCE, MIX) : le fondu croisé « deux platines »

### 2.1 Principe : un son qui s'entend ne change jamais de lecteur

Un ExoPlayer ne peut pas se superposer à lui-même : un fondu croisé demande
deux lecteurs. PulseMix en a donc **deux, identiques et permanents** — les
*platines* A et B (`ExoDeck`), pilotées par un moteur pur (`DeckEngine`,
sans dépendance Android, testé en JVM). À tout instant :

- l'une est **active** (`PlayerCore.exo`) : elle porte la file, la
  répétition et l'ordre aléatoire, le focus audio, les écouteurs du lecteur
  et la session média ;
- l'autre est la **réserve** : vide, ou chargée d'avance (§2.3).

Une transition — fin de morceau ou geste — se déroule toujours ainsi :

1. la cible (un élément de la file, à une position) est **chargée sur la
   réserve**, muette et à l'arrêt ;
2. prête, elle est **lancée, toujours muette** ;
3. quand elle **sort réellement du son** (elle joue et sa position a avancé
   d'au moins 40 ms : la sortie audio consomme ses échantillons), **les
   rôles s'échangent** : la réserve devient l'active, l'ancienne active
   devient la **sortante** ;
4. deux rampes de volume : l'active monte, la sortante descend (§2.5) ;
5. à zéro, la sortante est arrêtée et vidée : elle redevient la réserve.

**La platine qui s'entend n'est jamais touchée** : pendant toute la
transition elle continue exactement le flux qu'elle jouait — ni seek, ni
changement de vitesse, ni rechargement ; seul son volume bouge. C'est
l'invariant du moteur, et c'est lui qui rend saccades et décalages
**impossibles par construction** à l'amorce d'un passage : il n'existe plus
de raccord. Aucune position n'est comparée entre les deux platines, aucune
horloge n'est recalée.

> **Ce que cela remplace.** Jusqu'à la refonte, le fondu confiait la *fin
> du morceau en cours* à un second lecteur (la « queue ») pendant que le
> lecteur principal partait au morceau suivant. Il fallait donc raccorder
> deux lecteurs indépendants sur le même son, à la milliseconde : latences
> d'amorçage apprises par sortie, biais de lecture Bluetooth, seeks
> compensés, glissements de vitesse, pont de bascule, bascule sèche au-delà
> de 150 ms d'écart… Chaque correctif réduisait l'écart moyen sans pouvoir
> l'annuler : un bout de son rejoué ou sauté restait possible à chaque
> amorce de transition. Tout ce mécanisme a disparu, avec ses réglages
> appris (effacés des préférences).

Ce qui **suit la platine active** à l'instant de l'échange
(`engineHost.onSwapped`), avant que les rampes ne partent — les deux
platines jouent alors à niveau constant, rien n'y est urgent :

- **la file** : recopiée autour du morceau que la nouvelle platine joue
  déjà (`mirrorQueue` : ajout des éléments avant et après — simple
  changement de timeline, sans discontinuité), avec la répétition et le
  **même ordre aléatoire** ;
- **le focus audio** : rendu par l'ancienne platine *sans la mettre en
  pause*, puis pris par la nouvelle (dans cet ordre : le demander d'abord
  enverrait une perte de focus à l'ancienne) ; mêmes attributs audio des
  deux côtés, aucun tampon de sortie n'est vidé ;
- **les écouteurs du lecteur** (`mainListener`) et les déclencheurs de fin
  de morceau ;
- **la session média et la notification** : `PlaybackService` passe la
  session sur la nouvelle platine (`MediaSession.setPlayer`) — Bluetooth,
  écran verrouillé et voiture pilotent toujours la platine active.

Les deux platines sont construites à l'identique : **tampon de sortie de
2 s** (au lieu des 250-750 ms par défaut de media3 — le temps dont dispose
le décodeur quand une autre application accapare le CPU), vitesse appliquée
par l'AudioTrack (`setPlaybackParams` : le cran de vitesse manuel reste
instantané), et **un égaliseur chacune, créé une fois pour toutes** : plus
aucun AudioEffect n'est inséré ni retiré au moment d'un fondu.

**Ces 2 s sont la taille réelle de la piste de sortie, et elle doit rester
petite** (`DeckBufferSize`, §9.1). Android ne fait sortir aucun son d'une
piste — sa tête de lecture ne bouge pas — tant que son tampon n'a pas été
rempli une première fois jusqu'en haut (seuil de démarrage = capacité), et
un lecteur n'y écrit que ce qu'il décode, une dizaine de fois le temps
réel. Le temps qu'une platine met à sortir son premier son après son
lancement vaut donc à peu près *taille du tampon ÷ 10*, plus la latence de
la sortie : ~0,2 s pour 2 s de tampon. Le fournisseur de taille par défaut
de media3 multiplie la sienne par 8 dès que la vitesse passe par
l'AudioTrack : sans `DeckBufferSize`, les « 2 s » en font seize.

### 2.2 Quand le fondu de fin de morceau se déclenche

Fenêtre de déclenchement, calculée sur la **fin musicale** `end` du morceau
et le réglage `CROSSFADE_MS` (3-15 s, 10 s par défaut) :

- `end` = la fin **audible** mesurée à l'analyse (`musicEndMs` : dernier bloc
  au-dessus de 3 % du niveau musical) quand elle est plausible — seconde
  moitié du morceau, à moins de 20 s de la fin réelle —, sinon la durée du
  fichier. Un titre qui se termine par trois secondes de silence encodé ne
  fond plus « dans le vide » ;
- point de départ du fondu : `fadeAt = end − CROSSFADE_MS − CROSSFADE_LEAD_MS`
  (`CROSSFADE_LEAD_MS` = 2 s de marge) ;
- conditions (`autoFadeRemainMs`) : fondu activé, lecture en cours, **un
  morceau à enchaîner**, aucune transition déjà en vol, ce morceau n'a pas
  déjà eu son fondu (`crossfadedFrom`), et le morceau est **plus long que
  la fenêtre + 3 s** (un titre de 12 s ne part pas en fondu dès sa première
  seconde).

Le morceau à enchaîner (`autoNextIndex`) est celui que la lecture jouerait
d'elle-même : le suivant dans l'ordre de lecture (aléatoire et répétition
de la liste compris), ou **le morceau lui-même en répétition du morceau**.

Deux déclencheurs coexistent, avec les mêmes gardes :

1. **Messages de timeline** (`PlayerMessage`, ancrés sur la position de
   lecture de la platine active) : livrés par le thread de lecture quand la
   lecture *atteint* la position, écran allumé ou non. C'est le déclencheur
   principal. Ils sont reprogrammés à chaque changement de morceau ou de
   platine, quand la durée devient connue (READY / timeline), après un
   seek, et à la reprise après pause. Un **jeton de génération** invalide
   toute livraison périmée. Si la position courante a **déjà dépassé** un
   point, le rappel est tiré immédiatement.
2. **Ticker de 500 ms** (Handler) : filet de sécurité. Il peut être retardé
   de plusieurs secondes écran éteint — d'où les messages.

Plancher : sous `MIN_AUTO_CROSSFADE_REMAIN_MS` (2 s) on ne lance plus de
fondu, il n'aurait plus le temps d'exister ; ExoPlayer enchaîne alors sans
blanc (gapless). Un déclenchement tardif n'a plus rien de dangereux : le
fondu est borné par ce qu'il reste au sortant (§2.5), et si le morceau se
termine avant que l'entrant ne sonne, la transition est abandonnée sans que
rien n'ait été touché (§2.4).

### 2.3 Le pré-armement

Dès que le reste du morceau passe sous `CROSSFADE + LEAD + 15 s`
(`PREARM_AHEAD_MS`), le morceau suivant est **chargé sur la platine de
réserve** (`DeckEngine.prearm`) : fichier ouvert, décodeur prêt, à l'arrêt,
muette. Le ticker s'en charge, et un message de timeline (7,5 s avant le
fondu) sert de filet. À l'heure du fondu il ne reste qu'à la lancer ;
l'échange a lieu **quand elle sort réellement du son**, quelques dixièmes de
seconde plus tard (sa piste de sortie finit de se remplir — un lecteur à
l'arrêt ne décode qu'un petit lot par seconde — puis vient la latence de la
sortie). Ce temps est journalisé à chaque fondu (`entrant audible en N ms`,
§5.4) et la marge de déclenchement de 2 s l'absorbe.

Le pré-armement n'est qu'une **avance** : il n'aligne rien (il n'y a rien à
aligner) et n'est pas indispensable — sans lui, la transition ouvre le
fichier à ce moment-là, c'est tout. Il se refait de lui-même si la suite
change (file remaniée, aléatoire, répétition), est abandonné si la lecture
sort de la fenêtre (retour en arrière), à la pause, ou quand le fondu est
désactivé ; un chargement en échec n'est pas retenté en boucle. Un geste
qui vise le même morceau (un « suivant » dans les dernières secondes)
profite de la platine pré-armée.

### 2.4 L'échange des platines, et ses garde-fous

- **Dernière vérification** juste avant l'échange (`confirm`) : la lecture
  est toujours voulue et permise (ni pause, ni appel en cours), la cible
  est toujours à sa place dans la file, et — pour l'enchaînement
  automatique — le morceau qu'il devait quitter est toujours celui qui
  joue. Sinon la transition est **abandonnée**.
- **L'entrant lancé mais pas encore audible n'est pas une erreur** : le
  moteur ATTEND qu'il sonne. Rien ne presse — la platine active joue
  toujours, intacte — et seul le délai de la demande borne l'attente. (Un
  délai propre à cette étape, 1,5 s, a existé : plus court que le démarrage
  réel d'une platine, il supprimait tous les fondus — §9.1.)
- **Abandon** (fichier illisible ; délai de la demande dépassé — 2,5 s sur
  un geste, 6 s sur l'automatique —, que ce soit à l'ouverture du fichier
  ou parce que l'entrant, lancé, n'a jamais sorti de son ; entrant qui
  s'arrête ; transition devenue caduque) : la réserve est vidée, **la
  platine active n'a rien vu**. Un geste a lieu quand même, directement
  (`quickSwitch` : saut et remontée en 250 ms) ; l'enchaînement automatique
  laisse la platine active enchaîner d'elle-même, sans blanc.
- **Fin naturelle pendant qu'une transition attend** : automatique, elle
  est jetée (l'enchaînement qui vient d'avoir lieu *est* son intention) ;
  de geste, elle est appliquée tout de suite.
- **La sortante ne peut pas entamer la suite de sa file** : le fondu est
  borné pour finir avant la fin de son fichier (§2.5) ; si elle termine ou
  quitte son morceau malgré tout, elle est retirée aussitôt ; et un
  **verrou de fin de fichier** — un message ancré sur sa position de
  lecture, exécuté par son propre fil de lecture — coupe son rendu 150 ms
  avant la fin de son morceau, même si le fil principal prenait du retard.
- **Pause, perte de focus, casque débranché, arrêt** : tout ce qui est en
  vol s'arrête (`dropTransition`) — rien ne continue ni ne démarre derrière
  une pause. Un enchaînement automatique jeté ainsi pourra être
  redéclenché à la reprise.
- **Focus refusé à la nouvelle platine** (cas limite) : elle est mise en
  pause par media3, la sortante est retirée — la lecture s'arrête
  proprement.

### 2.5 Les deux fondus et l'échange de basses

- **Sortie** de la platine sortante : cosinus (equal-power) ; **entrée** de
  l'active : sinus — puissance constante d'un bout à l'autre. La durée
  effective est le réglage, **borné par ce qu'il reste de fichier au
  sortant moins 750 ms** (250 ms quand il reste moins de 3 s) : le sortant
  est à zéro avant la fin de son fichier. S'il ne reste pas de quoi fondre
  (< 150 ms), **arrivée franche** : l'entrant monte en 250 ms pendant que
  le sortant s'efface sur ce qu'il lui reste.
- Les courbes sont **calées sur l'horloge réelle** (pas de 20 ms) : un fil
  principal en retard saute des pas, il n'étire pas le fondu.
- **Échange de basses** (enchaînement automatique seulement) : deux lignes
  de basse qui cohabitent dix secondes, c'est ce qui rend un mix boueux.
  Le sortant perd ses graves (−15 dB, bandes < 250 Hz) entre 25 % et 55 %
  du fondu, l'entrant — arrivé sans — les reçoit entre 35 % et 65 % : une
  seule ligne de basse à la fois. Réalisé avec les égaliseurs des deux
  platines, par-dessus le réglage de l'utilisateur ; les graves sont rendus
  quoi qu'il arrive, même si le fondu est interrompu. Tant que le fondu
  croisé est activé, les égaliseurs restent **en service même à plat** :
  aucun effet n'est mis en service ou hors service sur une platine qui
  s'entend.

Le volume de la platine active = normalisation × facteur de sommeil × gain
de fondu (`applyVolume`) ; la sortante garde le niveau qu'elle avait à
l'échange, multiplié par son propre fondu. Les fondus s'appliquent **sur la
sortie**, pas dans le tampon : aucune latence ajoutée par les 2 s de tampon.

### 2.6 Les gestes : suivant, précédent, déplacement

Tous passent par le **même mécanisme** (`DeckEngine.request`), avec des
**durées courtes** — sur « suivant », l'utilisateur attend le morceau
demandé ; sur un déplacement, deux passages du même morceau superposés dix
secondes sonnaient faux :

| Geste | Fondu | Comportement |
|---|---|---|
| **Suivant** | 2,5 s au plus (borné par le réglage) | vers l'index suivant (cible **absolue** arrêtée à l'appui). En bout de file sans répétition : « Fin de la file d'attente ». |
| **Précédent** | 2,5 s au plus | > 3 s dans le morceau : retour à son début ; sinon morceau précédent. |
| **Double appui** (suivant ou précédent, < 3 s) | **aucun** | **coupe** : la transition en cours est achevée net (sortant coupé, morceau demandé seul) ; rien en cours : saut direct sans fondu. L'appui de coupe remet le compteur à zéro. Journal : `coupe franche (double appui)`. |
| **Barre de progression** | 1,5 s au plus | à la lecture : l'endroit visé démarre sur l'autre platine et croise le passage qu'on quitte ; **à l'arrêt : seek direct silencieux**. |
| **Choix dans la file** (appli ou session média) | — | saut direct, sans fondu ; purge tout ce qui attendait. |
| **Deux gestes rapprochés** | | le premier est **appliqué** avant le second (deux « suivant » = deux morceaux). Une transition *automatique* en attente est au contraire **jetée** par un geste. |
| **Geste pendant un fondu** | | le sortant du fondu en cours **s'efface en 150 ms** (sa platine est la réserve : elle doit se taire avant de resservir), puis la nouvelle transition part. |

Sans fondu possible (fichier trop lent, erreur, fondu désactivé, lecture à
l'arrêt, bout de file) : **`quickSwitch`** — saut immédiat et remontée en
250 ms depuis le silence ; un sortant encore audible finit de s'effacer, il
n'est pas coupé.

Remanier la file (retirer, déplacer, « lire ensuite », aléatoire,
répétition) règle d'abord ce qui visait l'ancienne file (`prepareQueueEdit`) :
un geste en attente est appliqué, un enchaînement automatique sera
redéclenché sur la file remaniée. Un fondu **déjà en cours** n'est pas
concerné : la platine sortante ne dépend plus de la file.

### 2.7 Micro-fondu de pause / reprise

Pause : le gain descend en ~120 ms avant `pause()` — couper net fait un
clic ; si un fondu est en vol, **les deux platines** descendent, et la
sortante est retirée. Reprise : montée en 150 ms. En DJ : rampe du volume
de l'AudioTrack, 80 ms avant la pause, 120 ms après la reprise (§3.11).

### 2.8 Cas particuliers

- **Répétition du morceau** (`REPEAT_MODE_ONE`) : la fin du morceau fond
  *dans son propre début* (la réserve charge le même élément, depuis 0).
- **Sauter les intros parlées** : items rognés (`ClippingConfiguration`) ;
  la réserve charge **le même élément de la file**, rognage compris, et la
  fin musicale est exprimée dans le même repère.
- **Pré-écoute** (« meilleur passage ») : un seul item rogné, sans suivant :
  aucun fondu.
- **Normalisation du volume** : gain par morceau appliqué à la platine
  active ; la sortante garde celui qu'elle avait.
- **Aléatoire** : l'ordre de lecture suit la platine active d'un échange à
  l'autre ; les cibles de « suivant » suivent l'ordre de lecture réel.
- **Cran de vitesse pendant un fondu** : il s'applique à la platine active ;
  la sortante finit à la vitesse qu'elle avait (elle n'est jamais touchée).
- **Mode DJ** : il n'utilise pas ce moteur. La platine active y boucle sur
  une piste silencieuse (focus audio, session) ; les deux decks du
  `DjMixer` sont mélangés dans **un seul flux de sortie**, à l'échantillon
  près (§3) — il n'y a pas de second lecteur à raccorder là non plus.

---

## 3. Mode DJ : le moteur `DjMixer`

### 3.1 Architecture

Le mode DJ ne joue **pas** par ExoPlayer. `DjMixer` décode lui-même
(`AudioDecoder`, un thread par deck), mélange en float sur un thread audio
temps réel (blocs de 2 048 frames à 44,1 kHz) et écrit dans un
**AudioTrack** de ~2,3 s de tampon. ExoPlayer boucle pendant ce temps sur
une **piste silencieuse** à volume nul : il garde le focus audio et la
session média (Bluetooth, notification, voiture), et ses
play/pause/suivant/précédent sont routés vers le moteur.

Un set = une liste de **passages** (`Segment` : morceau + index de phase),
uniquement les morceaux **analysés** (BPM connu). Un deck (`Deck`) est un
passage ouvert : décodeur, file de ~4 s de son décodé d'avance, position,
tempo courant, filtres, capture de boucle, section de sortie.

### 3.2 Le passage joué

Pour chaque morceau, l'analyse a retenu son **passage fort** (`bestStartMs`,
`segmentMs` : la fenêtre de 60 s la plus énergique). Le deck :

- démarre sur l'**ancre** (`anchorFor`) : le **début de la section DROP**
  la plus proche du passage fort (à ± une phrase) quand la structure est
  connue — le « 1 » du drop, recalé sur le saut de basses à l'analyse —,
  sinon le premier beat détecté dans le passage, sinon son début ;
- joue `segmentMs × facteur de phase` (0,85 à 1,15), **jamais moins de
  60 s**, arrondi aux phrases de 16 temps ;
- **cale sa fin sur la structure** (`snapEndToStructure`) : frontière de
  section la plus proche à ± une phrase, de préférence la fin d'un temps
  fort — jamais sous 20 s de lecture ; la section qui contient cette fin
  est sa **section de sortie** (§3.5) ;
- **premier morceau du set** : commence au début du fichier (ou au début de
  la musique si « sauter les intros ») ; **dernier morceau** : lu jusqu'à
  la vraie fin — sauf si un set suivant vient s'y greffer (§4).

**Passages par rôle** (`Passages`, pur, testé en JVM). La « meilleure
minute » n'est plus la seule : au lancement du set, chaque morceau reçoit
un passage selon l'**humeur de sa phase** (`Phase.mood`), dérivé *sans
réanalyse* de la structure et du profil phrase par phrase déjà en base :

| Rôle | Ce que c'est | Dérivation |
|---|---|---|
| **FORT** | le passage de l'analyse (`bestStartMs`) | toujours disponible ; calage historique ci-dessus (ancre sur le drop, pré-roll) |
| **MONTÉE** | de la montée au drop | section BUILD (≥ 1 phrase) qui finit à ± une mesure de l'ancre du fort, jouée jusqu'à la fin du fort |
| **GROOVE** | la matière rythmique | suite de phrases d'énergie moyenne (0,55–0,78 de la crête) la plus **stable** (faible écart-type), kick présent (basses ≥ médiane), sans hook |
| **CALME** | la respiration | suite de phrases calmes (< 0,55, hors silence) la plus **musicale** (relief des médiums), bonus dans un BREAK, malus intro/outro |

Un candidat ne chevauche jamais le fort (sauf MONTÉE, par définition),
tient **≥ 2 phrases** de 16 temps et s'arrête avant les 15 dernières
secondes ; morceau de **moins de 3 min** : un seul passage, le fort. Sans
profil, la structure seule sert (énergie déduite du type de section) ;
sans l'un ni l'autre : rien d'autre que le fort.

Humeurs par type de mix : **Peak**, **Vague**, **Relance** → FORT seul
(jamais de calme quand ça tape) ; **Chill**, **Accalmie**, **Chauffe**,
**Pause**, **Prélude/Épilogue** → CALME, puis GROOVE, puis FORT ; **Montée**
(soirée, montée progressive, épique) → MONTÉE puis FORT ; **Flow**,
**Décollage** → GROOVE puis FORT ; **Auto-DJ**, **similaires** → FORT et
GROOVE en alternance. `Passages.choose` prend le premier rôle préféré que
le morceau offre et que l'utilisateur n'a pas **refusé**
(`Track.passageRefused`, réglable dans « Meilleur passage », avec écoute de
chaque candidat) ; **rotation** : le rôle joué la dernière fois
(`PlayHistory.lastPassage`, mémorisé à l'annonce du deck) cède la place au
suivant compatible, pour ne pas rejouer la même minute à chaque set.

Le deck d'un passage par rôle part **sur son début** (pas de pré-roll : une
montée se joue entière sous le blend, un calme n'a pas de drop à faire
tomber) ; longueur, plancher d'une minute, allongement des transitions pro,
arrondi aux phrases et calage de fin s'appliquent comme au fort. La
programmation de la transition lit la **même ancre** (section d'entrée,
choix du style pro). Journal : `passage « Titre » : calme (1:30 → 2:00,
3 connus)`.

À la fin du passage, une **boucle de sortie** (les 8 derniers temps, couture
fondue) tient le deck sous le fondu si nécessaire ; chaque répétition
au-delà de la première s'atténue (×0,82, plancher 0,35). Depuis que la
phrase prime sur la durée du fondu (§3.6), elle ne sert plus qu'aux
imprévus (deck lent, fader manuel tenu).

### 3.3 Ouverture du deck entrant

Le deck suivant est ouvert **8 s avant** l'heure du fondu
(`PREOPEN_LEAD_S`), sur un thread dédié (`DjOpen`). Il n'est confié au
mixeur qu'avec **~2 s de son décodé d'avance** (`prebuffer`, 3 s d'attente
maximum ; 750 ms sur un geste). Un seek reçu pendant cette ouverture la
**supplante** (jeton de génération) : le deck ouvert pour rien est refermé.
Échec d'ouverture : le morceau est sauté.

### 3.4 Calage de tempo — partagé

`splitRates` : chaque deck fait **la moitié du chemin** (en log : tempo
cible = moyenne géométrique des tempos naturels, avec double/moitié de
tempo admis pour l'entrant). Le sortant glisse vers sa part à ~2 %/s
pendant l'avance d'ouverture (`pretargetRate`), l'entrant ouvre directement
à la sienne. Chaque deck reste dans **±4 %** (`MIN_LOCK_RATE`..`MAX_LOCK_RATE`)
— au-delà, l'étirement s'entend comme un désaccordage sur tout ce qui est
chanté ou acoustique —, ce qui rend calables des morceaux jusqu'à **8 %**
d'écart. Hors plage : chacun à son tempo naturel, et la jonction sera une
coupe courte. Sur un saut manuel, pas le temps de glisser : l'entrant prend
tout (`computeRate`).

Pendant le fondu, un **verrou de kicks** (`OnsetTracker`) micro-corrige le
tempo de l'entrant (±0,02 % par bloc, cumul borné ±0,4 %). Après le fondu,
le nouveau deck **revient à son tempo naturel** : 4 s de répit, puis ~1 %/s.
Le cran de vitesse manuel (±8 % par cran) se multiplie à tout cela.

### 3.5 Choix de la technique et de la durée

`fadeSpec` (mode standard) choisit **par paire de morceaux** — tempos
calables ou non, tonalités (Camelot), caractère (énergie, son tenu ou
percussif, brillance) — avec un tirage stable qui ne répète jamais la
technique précédente, puis la **section locale** de la jonction corrige la
palette quand la structure est connue :

| Situation | Technique |
|---|---|
| saut manuel | `KIND_EQ` neutre |
| tempos **non calables** | `KIND_CUT` coupe + echo-out |
| tempos calés **et** tonalités compatibles | `KIND_HARMONIC` long blend + mid swap |
| deux morceaux tenus / entrant calme / sortant brillant | plutôt `KIND_DARK` (le sortant s'étouffe) ou normal |
| deux morceaux percussifs et énergiques | coupe / normal / `KIND_EQ` |
| **on sort d'un DROP** | geste franc (coupe, échange de basses), **jamais** de sweep grave |
| **on sort d'un BREAK / d'une OUTRO** | blend, **jamais** de coupe |
| **on entre directement dans un DROP** | pas de sweep grave |

`fadeSpecPro` — toggle **Transitions pro** — choisit à chaque jonction
un **geste par situation**, comme un DJ — jamais deux fois le même
d'affilée :

| Style | Quand | Ce qu'on entend |
|---|---|---|
| **Reverb wash** (`KIND_WASH`) | le sortant sort d'un **BREAK** ou d'une **OUTRO**, ou deux morceaux calmes (énergie < 0,08) — **et tonalités compatibles** (Camelot ≥ 0,8) ou inconnues ; tempos calés ou non | 2 mesures où le sortant part de plus en plus dans une longue réverbe (sans ses basses), coupé sur le « 1 » ; la réverbe s'éteint sur 2 mesures pendant que l'entrant arrive en un temps |
| **Loop roll** (`KIND_ROLL`) | tempos calés, le sortant sort d'un **DROP** (structure inconnue : morceau énergique) **et** l'entrant arrive sur **son drop** (structure inconnue : énergique, ≥ 0,12) | le premier temps des 2 dernières mesures est capturé et rejoué en boucles de 1, ½, ¼ puis ⅛ de temps sous un passe-haut montant ; l'entrant tombe plein sur le « 1 », queue d'écho discrète |
| **Spinback** (`KIND_SPINBACK`) | tempos **non calables**, sortie chaude vers l'entrée forte de l'entrant (mêmes critères que le roll) | le disque du sortant est rattrapé (en 8 % du geste, sans saut) et lancé en arrière jusqu'à 3× : la relecture remonte ce qu'il vient de jouer, ralentit et s'éteint sur 2 temps (0,6 à 1,1 s) ; l'entrant part plein sur le « 1 » |
| **Brake** (`KIND_BRAKE`) | tempos **non calables**, morceau qui a du corps (jamais entre deux morceaux calmes) | le sortant ralentit jusqu'à l'arrêt sur ses 2 derniers temps (0,6 à 1,2 s), comme un vinyle qu'on stoppe ; l'entrant part plein sur le « 1 » |
| **Normale ×2** | tout le reste | la palette ci-dessus (sweep, échange de basses, blend harmonique, coupe écho), **durée doublée** : 8 mesures (8 à 12 en harmonique, 4 pour une coupe), plafond à 35 % du passage |

Tempos non calables : wash si permis, sinon spinback, sinon brake, sinon
coupe écho. Saut manuel : fondu court neutre.

**Critères d'écoute du choix.** Un geste qui fait *monter* la tension
(roll, spinback) doit se résoudre sur un temps fort : sortie chaude **et**
entrée forte, sinon il tombe dans le vide. Une réverbe garde la note du
sortant sous l'entrant : le wash exige des tonalités compatibles. Le brake,
comique sur un morceau calme, n'est pris que sur un morceau qui a du corps.
Jamais deux fois le même geste d'affilée.
Journal : `transition … : <technique>, style geste sur le 1|normale longue|coupe, …`.

**Les gestes « sur le 1 »** (roll, wash, brake) ont la géométrie du drop
swap : c'est le « 1 » — fin de l'effet, coupe du sortant, départ de
l'entrant sur son ancre, sans pré-roll — qui est calé sur la **phrase** du
sortant ; l'effet le précède (2 mesures pour roll et wash, 1 pour le
brake, 2 pour le spinback qui doit avoir de quoi remonter), la queue le
suit (2 mesures pour le wash, 1 sinon). Tout le traitement est dans
`SwapFx` (code pur : captures, réverbe `WashReverb` — Freeverb réduit à 4
peignes + 2 passe-tout), alloué au moment de programmer le fondu, jamais
dans la boucle par bloc ; toutes ses queues s'éteignent avant la fin du
fondu.

**Banc d'écoute** (`SwapFxListenTest`) : chaque geste est rendu entre deux
morceaux synthétiques à 90, 128 et 174 BPM (et entre tempos non calables
pour wash, brake, spinback), avec le code exact du moteur, et doit passer
cinq critères : aucun clic (pic isolé de la dérivée seconde > 5× son
niveau local sur 10 ms), aucun trou > 100 ms sous −20 dB, aucune bosse
> +3 dB en sonie momentary (400 ms, EBU R128), « 1 » tenu (entrant muet
avant, plein après ; sortant muet 10 ms après), queue éteinte avant la fin
du fondu. Il a trouvé et fait corriger : le passage du direct à la boucle
du roll et l'amorce de son écho (sauts), l'envoi de réverbe coupé net du
wash, le lissage du spinback parti de zéro. Le medley (va-et-vient de 20-30 s) a été
retiré : désagréable à l'écoute.


**Drop swap : supprimé.** La transition où le drop de l'entrant
remplaçait celui du sortant a été retirée du code : jugée trop discrète
dans sa première version, puis désagréable en version « explosive »
(riser, silence, impact). Le sortant n'est plus calé sur la fin d'une
montée. Ses gains de coupe (`swapCutGainA/B`) et son passe-haut montant
(`rollHpFc`) restent ceux des gestes « sur le 1 ».

**Passages allongés.** En mode pro, chaque passage est **allongé de la
~26 s** (`longBars`, `Deck.init`) pour que la minute
forte se joue entière avant que l'entrant ne réponde ; les durées de plan
(`MixEngine.trackLenMs`, `DJ_LONG_BLEND_MS`) en tiennent compte. Avec le
pré-roll d'entrée (§3.6), l'entrant arrive par sa montée et son drop tombe
à la fin du blend.

**Durée en mesures** (`fadeBars`) : coupe 2 mesures, blend harmonique 4
(6 sur un passage d'au moins 48 mesures), le reste 4 ; jamais plus d'**un
cinquième du passage sortant**, jamais moins d'une mesure. Normale ×2
(mode pro) : durées doublées, plafond à 35 % du passage ; roll 2 + 1,
wash 2 + 2, brake 1 + 1, spinback 2 + 1 mesures autour du « 1 ». Un DJ compte des
mesures, pas des secondes (8 s à 90 BPM font trois mesures, une jonction
hors de toute structure). Sans tempo connu : plafond en secondes
(`clampFadeS`, 15 % du passage, 8 s). La durée est arrêtée **avant**
l'ouverture du deck pour que le pré-roll (§3.6) soit calculé dessus.

### 3.6 Pré-roll et calage sur la grille — la phrase d'abord

L'entrant d'une transition **automatique** démarre **un fondu avant son
ancre** (`preRollMs`, arrondi à la mesure) *seulement s'il y entre par une
montée détectée* (BUILD adjacente à l'ancre) : sous le fondu on entend sa
montée, et son drop tombe quand le sortant s'efface. Structure connue
sans montée : **pas de pré-roll**, le deck part sur son ancre (avant, il
partait N mesures plus tôt, n'importe où dans un couplet). Pas de
pré-roll non plus sur un saut manuel ni un seek.

Le départ du fondu est **quantisé sur la grille du sortant, la phrase de
16 temps d'abord** — et le fondu s'y plie : si la phrase suivante ne laisse
plus la place au fondu, on part à la phrase **précédente** avec un fondu
allongé (au plus deux mesures de plus) si elle est encore devant nous,
sinon à la phrase suivante avec un fondu **raccourci** (jamais sous une
mesure). Partir hors phrase est précisément ce qui fait amateur. Mesure et
temps ne restent que pour les sauts manuels (réponse rapide) et les cas
sans matière. Journal : `calée sur phrase [(fondu allongé|raccourci)]`.

### 3.7 Ce qui se passe pendant la jonction

Principe commun : **une seule source par bande à chaque instant**.

- **Entrant** (toutes techniques sauf coupe) : passe-bas 2 pôles dont la
  coupure monte de 140 Hz à 16 kHz ; ses basses sont **coupées avant le
  « 1 » du swap** et libérées d'un geste après.
- **Sortant**, selon la technique : passe-haut balayé (`NORMAL`) ; passe-bas
  qui reste fermé (`DARK`) ; échange de basses **net sur le « 1 »** de la
  dernière mesure avant la fin du fondu (`EQ`, `HARMONIC`), puis *mid swap*
  pour l'harmonique.
- **Coupe** (`CUT`) : sortie raide, entrée franche, **echo-out** d'un temps.
- **Loop roll** (`ROLL`, §3.5) : le sortant remplacé par sa boucle de
  plus en plus courte (fenêtre anti-clic de 96 échantillons), passe-haut
  montant 30 → 350 Hz jusqu'au « 1 », coupé en 10 ms ; entrant brut,
  plein en 3 ms ; écho d'un temps nourri par le dernier temps du roll.
- **Reverb wash** (`WASH`, §3.5) : envoi réverbe du sortant (sans basses)
  en t² jusqu'au « 1 », retour ×0,55 éteint en cosinus sur la queue ;
  sortant coupé en 10 ms, entrant brut qui monte en un temps.
- **Brake** (`BRAKE`, §3.5) : le sortant capturé puis relu à vitesse
  décroissante (1 → 0, interpolation linéaire), son niveau en √vitesse ;
  entrant brut, plein en 3 ms sur le « 1 ».
- **Spinback** (`SPINBACK`, §3.5) : relecture de la capture à vitesse
  +1 → −vmax (bornée par ce qui a été capturé, ≤ 3) puis vers 0, passe-bas
  ~6 kHz contre le repliement, niveau plein sur le premier tiers puis
  cosinus jusqu'au silence sur le « 1 » ; entrant brut, plein en 3 ms.
- **Limiteur doux** de sortie, renfort dynamique des basses gelé pendant les
  fondus, écrêtage dur ±1 en dernier recours.

Fin de fondu : le deck sortant est fermé, l'entrant devient le deck actif,
annonce du morceau à l'interface **différée de la latence de sortie**
(~2,3 s). La bascule **attend** tant que le crossfader manuel est tenu.

### 3.8 Gestes en mode DJ

| Geste | Comportement |
|---|---|
| **Suivant** | vraie transition battue vers le morceau d'après le deck actif — ou d'après la transition en vol ; 2 mesures, départ à la prochaine mesure. |
| **Précédent** | transition vers le passage précédent ; au premier, repart de son début. |
| **Double appui** (< 3 s) | **coupe** (`cutNow`) : la transition en vol est achevée en 80 ms (`CUT_FRAMES`, sans traitement spectral ni écho) ; deck encore en ouverture : arrivée directe dès qu'il est prêt ; rien en vol : « suivant » coupé dès l'ouverture. **Tampon de sortie purgé** (`flushOutput`, ~2,3 s jetées) quand l'entrant n'y est pas encore, ou à peine (< 200 ms) : la coupe s'entend tout de suite au lieu de 2,3 s plus tard — au-delà, le tampon est gardé pour ne pas jeter le début (le drop) de l'entrant. Annonce du morceau immédiate après une purge. Journal : `coupe franche (double appui) … tampon purgé (N ms)`. |
| **Barre de progression** | un second deck est ouvert **sur le même morceau** à la position visée, et on y fait une transition de **deux mesures**. Point visé borné pour laisser une **vraie transition** derrière (avance d'ouverture 8 s + quatre mesures, ~16 s à 120 BPM ; 10 s sur le dernier passage) — avant, un déplacement vers la fin laissait la jonction se faire en 1,8 s. Prend la main sur une ouverture en cours ; ignoré si une transition est déjà en vol (L4). |
| **Mixer maintenant** | = suivant. |
| **Crossfader manuel** | pendant une transition : la position remplace la progression du fondu ; hors transition : n'atténue que le deck actif. Saisie et retour « Auto » en rampe de 250 ms. |
| **Kill basses A/B**, **boucle de sortie manuelle**, **nudge tempo**, **boucle live**, **effets live** | inchangés (voir code) ; rendus par le moteur, donc **entendus après la latence de sortie (~2,3 s)** — voir §6, L12. |

### 3.9 Répétition des transitions

Chaque deck est **rouvert à 15 s de sa fin** juste après son annonce ; on
n'entend que les jonctions (~0,5 s de silence par morceau, L11).

### 3.10 Fin de set et enchaînement

12 s avant la fin du dernier passage, le moteur prévient (`onSetEnding`) ;
si un set suivant est prêt, il est **greffé** (§4) et l'alerte est levée.
Sinon le dernier passage se termine par un fondu de fin de 0,5 s.

### 3.11 Pause, reprise, arrêt, volumes

Pause : rampe du volume de l'AudioTrack (80 ms) puis pause ; reprise :
`play()` puis rampe de 120 ms. Arrêt (`stop`) : pause + flush, jeton de
génération. **Volume maître** (`setMasterVolume`, sur l'AudioTrack) : porte
le fondu de la minuterie de sommeil ; la normalisation reste un gain
**par deck**, figé à l'ouverture.

---

## 4. Enchaînement d'un mix / set au suivant — en fondu

Quand un mix (MIX) ou un set (DJ) arrive au bout, un **nouveau mix du même
type** est régénéré (`MixSpec`) pendant les dernières secondes, avec un
décompte à l'écran. Dès que le plan est prêt et que la lecture tourne
encore, il est **greffé sur la lecture en cours** (`chainNow`) :

- **mix** : ses morceaux rejoignent la file ExoPlayer (ceux déjà dans la
  file sont ignorés), les déclencheurs sont reprogrammés et, la fin étant
  proche, le fondu croisé habituel part tout de suite ;
- **DJ** : ses passages rejoignent le set (`DjMixer.appendPlan`, indices de
  phase continus) ; le moteur enchaîne le dernier deck sur le premier
  nouveau par une jonction ordinaire.

Le plan affiché devient le nouveau, ses phases s'ajoutent aux anciennes.
Si rien ne peut être greffé (fin déjà passée, lecture arrêtée, aucun
morceau nouveau), l'ancien chemin — décompte puis lancement franc — reste
le filet. Un **wakelock borné** couvre le décompte ; l'annulation par
l'utilisateur ne se redéclenche pas pour cette fin.

---

## 5. Mécanismes transversaux

### 5.1 Minuterie de sommeil

Fondu du volume sur les **30 dernières secondes**, puis pause — dans tous
les modes (en DJ via le volume maître du moteur).

### 5.2 Réveil musical

`AlarmClock.launchNow` : la musique du réveil sort sur le **canal ALARME**
(`USAGE_ALARM`, volume « alarme ») — les deux platines et le moteur DJ.
Il ne dépend pas du volume média, souvent à zéro au coucher, et traverse
« ne pas déranger » / l'heure du coucher, qui peuvent couper le média. Rampe
de ce volume d'un quart du maximum (jamais sous 2 crans) jusqu'au maximum
sur *N* minutes (abandonnée si l'utilisateur touche au volume), puis
lancement en Douce, en aléatoire, ou en set DJ.

**Sortie externe branchée** (Bluetooth, casque, USB) : le réveil reste sur
le **canal alarme quand même**. Android le diffuse alors sur le haut-parleur
*en plus* de la sortie externe, et c'est voulu : une version passait au
canal média dans ce cas, et un réveil parti vers des écouteurs restés
connectés la nuit laissait le téléphone muet. `chooseChannel` journalise
les sorties audio et les volumes au lancement.

**Retour au canal média** : au premier geste sur le lecteur (pause/reprise,
suivant, précédent, déplacement, arrêt — l'utilisateur est réveillé), à
l'arrêt ou à la répétition du réveil, quand l'utilisateur lance autre
chose, **dès qu'une sortie externe se CONNECTE** (voiture, enceinte,
casque — `PlayerCore.outputWatcher` ; une sortie déjà là au déclenchement
ne compte pas, journal `canal média rendu (sortie connectée : …)`), et de
toute façon **rampe + 30 min** après le lancement. Avant, le
canal alarme restait posé tant que le réveil n'était pas explicitement
arrêté : une journée entière pouvait sortir du haut-parleur *et* du
Bluetooth. Le changement en cours de lecture : côté ExoPlayer, un fondu en
vol s'arrête d'abord, puis nouveaux attributs sur les deux platines et seek
sur place de l'active (changer les attributs vide le tampon de ~2 s sans
reculer le décodeur) ; côté DJ, sortie **reconstruite au bloc sur la
même session audio** (l'égaliseur suit), avec réécriture de ce que
l'ancienne avait en tampon sans l'avoir joué (copie glissante `RING_FRAMES`,
~4,5 s) — ni saut, ni blanc ; muet si cela tombe pendant une pause. Le même
mécanisme sert à une sortie morte (`AudioTrack.write` < 0). Journal :
`[Réveil] canal média rendu (geste)`, `[DJ] sortie audio reconstruite (…)`.

**Filet sonore** : bibliothèque pas lue en 30 s, exception au lancement, ou
rien qui n'a *jamais* joué 20 s après le lancement → sonnerie de secours.
Le filet surveille en continu : le premier son entendu ou le premier geste
sur le lecteur le désarme (une musique coupée à la main n'est pas un réveil
muet — l'ancien filet, qui ne regardait que la 20e seconde, lançait la
sonnerie sur un arrêt volontaire). La sonnerie de secours est un
MediaPlayer **local** (jamais un Ringtone système, dont la lecture peut
partir dans SystemUI et survivre à l'appli), une seule instance, coupée par
« Arrêter le réveil » ou tout geste sur le lecteur, et au plus 5 minutes.
Chaque étape est journalisée (`[Réveil]`).

### 5.3 Reprise après fermeture

L'état est restauré (file, index, position) **à l'arrêt** ; en DJ, le
moteur repartira **au début de la phase** au prochain « lecture ».

### 5.4 Diagnostic

`Réglages > Diagnostic > exporter le journal` concatène `service_log.txt`
(PlayerCore, PlaybackService, `[DJ]`, `[Réveil]`), `dj_log.txt` et
`crash_log.txt`. Lignes utiles :

- `fondu déclenché (message|ticker filet), reste X ms [(fin musicale, N ms
  de silence évités)]` ;
- `platine de réserve pré-armée : « titre »` ;
- `échange des platines A → B (fin de morceau|geste) : « titre », suivi en
  N ms` (N = temps passé à faire suivre file, focus et session) ;
- `fondu croisé : X ms[ (réglage Y ms, borné par la fin du sortant)]
  [, platine pré-armée][, geste], entrant audible en N ms` / `arrivée
  franche : le sortant n'avait plus de quoi fondre…` — **N est LA mesure à
  surveiller** : le temps que la platine de réserve, une fois lancée, a mis
  à sortir du son (quelques dixièmes de seconde ; au-delà de ~1,2 s le
  fondu de fin est raccourci d'autant) ;
- `transition sans fondu (raison) : saut direct|enchaînement direct du
  lecteur` — raisons : `ouverture impossible`, `délai dépassé : le fichier
  ne s'est pas ouvert à temps`, `délai dépassé : l'entrant, lancé, n'a pas
  sorti de son`, `délai dépassé : le fondu précédent n'était pas terminé`,
  `l'entrant s'est arrêté`, `caduque`. **Cette ligne à chaque transition =
  les fondus n'ont pas lieu** ;
- `sous-alimentation audio (platine A|platine B) : tampon X ms, Y ms sans
  données` ;
- `enchaînement en fondu (mix|DJ) : N morceau(x)/passage(s) ajoutés` ;
- `[DJ] transition « A » → « B » : technique, fondu X ms, calée sur
  phrase/mesure/temps, pré-roll Y ms, tempo entrant ×r[, geste]` ;
- `[DJ] jonction terminée avec : famine sortant/entrant, boucle de sortie,
  sous-alimentations, limiteur` (seulement quand quelque chose a manqué) ;
- `[Réveil] sonnerie / bibliothèque chargée / volume alarme / lancement /
  lecture en cours 20 s après / sonnerie de secours (raison)`.

---

## 6. Limites connues (par conception)

- **L1** — En DJ, seuls les morceaux **analysés** (BPM) sont joués.
- **L2** — Le mode DJ **ignore** le réglage de durée du fondu croisé : ses
  jonctions se comptent en mesures (§3.5).
- **L4** — En DJ, un déplacement **pendant une transition** est abandonné
  (la fraction visait le deck sortant). La barre retombe au bout de 20 s.
- **L5** — La normalisation DJ est figée **à l'ouverture du deck**.
- **L6** — La position d'un set DJ n'est **pas persistée**.
- **L8** — Ancre sur le drop, pré-roll dans la montée, technique par section
  et fin musicale supposent une analyse récente (structure v3, fin
  musicale v4) ; les anciennes analyses retombent sur le comportement
  historique jusqu'au prochain scan automatique.
- **L9** — Sur un morceau de moins de ~15 s, aucun fondu de fin.
- **L10** — Calage de tempo limité à ±4 % par deck (8 % entre morceaux) :
  au-delà, coupe.
- **L11** — En **répétition des transitions**, ~0,5 s de silence par morceau
  (réouverture sur le fil audio).
- **L12** — Les contrôles du panneau **Performance** (fader, kills, nudge)
  et les effets live sont entendus **~2,3 s après le geste** : c'est le prix
  du tampon anti-saccades. Arbitrage assumé (robustesse contre réactivité),
  non modifié à la demande de l'auteur ; le panneau est un outil de
  préparation plus que de jeu live.

(L3 et L7 de la première version sont levées : sortant effacé en douceur sur
un geste, enchaînement des mix en fondu.)

---

## 7. Anomalies relevées par la première relecture

| # | Constat | Traitement |
|---|---|---|
| A1 | Pause/reprise en DJ sans micro-fondu (clic) | corrigé (rampe AudioTrack 80/120 ms) |
| A2 | Minuterie de sommeil sans fondu en DJ | corrigé (volume maître) |
| A3 | Barre de progression DJ sourde pendant l'ouverture du deck suivant | corrigé (jeton d'ouverture, le seek prend la main) |
| A4 | Decks de seek / de saut sans réserve décodée | corrigé (même réserve, attente courte) |
| A5 | Chemin de seek direct mort qui contournait le fondu | supprimé |
| A6 | Répétition : réouverture sur le fil audio | documenté (L11) |
| A7 | Journal 9 : bascule sèche à chaque fondu — la vitesse plateforme de la queue faisait diverger la position rapportée d'~1 s à chaque glissement | corrigé à l'époque (queue en vitesse logicielle…) ; **sans objet depuis la refonte** (§9) : plus de queue à aligner |
| A8 | Journal 11 : petit accroc à chaque raccord sur Bluetooth — la position de la queue lue juste après son seek est en avance de ~340 ms (première horodate media3), le raccord « aligné » ne l'était pas | atténué à l'époque (biais de lecture appris) ; **supprimé à la racine par la refonte** (§9) : plus de raccord |

## 8. Améliorations issues de la seconde relecture (« fonctionnements pas optimaux »)

| # | Constat | Traitement |
|---|---|---|
| 1 | L'alignement à l'heure du fondu mangeait la fenêtre (7 à 10 s pour un réglage de 10 s) | alignement au pré-armement, puis **plus d'alignement du tout** (§9) : le pré-armement ne fait plus qu'ouvrir le fichier (§2.3) |
| 2 | Deux morceaux à pleine bande dix secondes (mix boueux) | **échange de basses** par égaliseurs (§2.5) |
| 3 | Fondu aveugle au contenu (silence encodé de fin) | **fin musicale** mesurée à l'analyse, v4 (§2.2) |
| 4 | Gestes aussi longs que l'automatique | 2,5 s / 1,5 s (§2.6) |
| 5 | Pas de fondu entre deux mix | **greffe du plan suivant** sur la lecture (§4) |
| 6 | Queue coupée net sur un geste ; EQ créé à la bascule ; pont fixe | effacement 150 ms ; un égaliseur permanent par platine ; plus de pont (§9) |
| 7 | Durées en secondes, techniques aplaties par le plafond | **mesures** par technique (§3.5) |
| 8 | Phrase sacrifiée quand le fondu ne rentre pas | **la phrase d'abord**, fondu adapté (§3.6) |
| 9 | Tout l'étirement sur l'entrant | **calage partagé** (§3.4) |
| 10 | Coût de plan linéaire, aveugle à la falaise blend/coupe | marche à 8 % (`MixEngine.cost`) |
| 11 | Technique choisie sur le caractère moyen, ancre sur le premier beat | **section locale** + **ancre sur le drop** (§3.2, §3.5) |
| 12 | Pré-roll sans montée détectée | pré-roll seulement dans une montée (§3.6) |
| 13 | Drop-swap écrasé par le limiteur pendant la montée | sortant tenu à 0,8 (§3.7) |
| 14 | Boucle de sortie comme rustine de planification | résolu par 8 |
| 15 | Panneau Performance retardé de 2,3 s | **non modifié** à la demande de l'auteur (L12) |
| 16 | Seek DJ de 8 s | deux mesures (§3.8) |
| — | Réveil muet (rapporté) | canal alarme, plancher audible, filet sonore, journal (§5.2) |

## 9. Refonte du moteur de fondu ExoPlayer : deux platines qui échangent leurs rôles

**Constat.** Malgré A7, A8 et les améliorations 1 et 6, des décalages
restaient audibles à l'amorce des transitions. La cause n'était pas un
réglage : c'était l'architecture. Confier le son *en cours* à un second
lecteur oblige à raccorder deux lecteurs sur le même son ; toute mesure de
position a une incertitude (latence d'amorçage, horodatage Bluetooth,
granularité des seeks), donc tout raccord a un résidu.

**Refonte.** Le son en cours ne change plus de lecteur (§2.1). L'ancienne
mécanique est supprimée en bloc : queue de raccord et queue pré-armée,
latences d'amorçage et biais de lecture appris, médiane de résidu, seeks de
recalage, glissements de vitesse, pont de bascule, bascule sèche, égaliseur
de queue, destruction différée.

**Ce qui est prouvé, et comment.** `DeckEngine` est une machine à états
pure, cadencée par une horloge injectée ; `DeckEngineTest` la fait tourner
sur de fausses platines qui **lèvent une erreur à la moindre commande de
chargement, de lancement ou d'arrêt reçue alors qu'elles s'entendent**.
Tous les scénarios y passent : fondu nominal, fondu borné par la fin du
sortant, sortant qui finit tôt, pré-armement réutilisé / remplacé / en
échec, geste en plein fondu, demandes rapprochées, abandons (fichier
illisible, trop lent, entrant lent ou muet, caduque), arrêt net ou doux,
pause en plein fondu, saut direct, hôte qui arrête tout pendant l'échange,
fil principal en retard. Ce que ces tests ne voient pas — media3 derrière
les platines, et le TEMPS qu'une vraie sortie audio met à sonner — est
l'objet du banc d'essai (§9.2).

### 9.1 Première livraison : plus aucun fondu — cause et correction

**Symptôme.** Avec la première version de ce moteur, plus aucune
transition : chaque fin de morceau enchaînait à sec, chaque geste sautait
directement. Le journal aurait montré, à chaque fois, `transition sans
fondu (l'entrant n'a pas démarré)`.

**Cause.** Deux erreurs qui se sont additionnées :

1. *Le tampon de sortie des platines faisait seize secondes, pas deux.* Le
   fournisseur de taille par défaut de media3 multiplie sa taille par la
   vitesse maximale dès que la vitesse passe par l'AudioTrack
   (`DefaultAudioSink.MAX_PLAYBACK_SPEED` = 8). Or une piste Android ne
   sort aucun son avant d'avoir été remplie jusqu'à son seuil de démarrage,
   qui vaut par défaut sa capacité entière (AudioFlinger,
   `Track::isReady()` ; documentation d'`AudioTrack.play()` et de
   `getStartThresholdInFrames()`), et media3 la remplit à une dizaine de
   fois le temps réel — ordre de grandeur estimé d'après son code : les
   décodeurs audio du système acceptent quatre trames à la fois, un tour
   de boucle toutes les 10 ms, et un seul par seconde quand le lecteur est
   prêt mais à l'arrêt, donc le pré-armement ne la remplit presque pas.
   Une platine lancée mettait ainsi 1,5 à 2 s à sortir son premier son. L'ancien moteur avait ce tampon sur son lecteur
   principal seulement (d'où, très probablement, une part des décalages
   d'amorce qu'il compensait par des latences « apprises ») ; sa queue,
   elle, avait un vrai tampon de 2 s. En construisant « deux platines
   identiques », la refonte a donné les seize secondes à la platine de
   réserve.
2. *Le moteur renonçait au bout de 1,5 s* si l'entrant, lancé, ne sonnait
   pas encore — moins que le temps réel de démarrage d'une platine.

**Correction.** (1) `DeckBufferSize` : la piste de sortie fait 2 s de PCM,
exactement, quelle que soit la vitesse maximale annoncée — premier son en
~0,2 s (lancement d'un morceau et sauts directs compris : eux aussi
attendaient près de deux secondes). (2) `DeckEngine` n'a plus de délai de
démarrage : il attend que l'entrant sonne, borné par le seul délai de la
demande (§2.4). (3) Le journal donne le temps de démarrage mesuré à chaque
fondu (§5.4).

**Arbitrage.** La réserve anti-saccades de la platine active passe de
seize secondes (accidentelles) aux deux secondes voulues depuis l'origine —
huit fois le minimum par défaut de media3. Si des sous-alimentations
réapparaissaient (`sous-alimentation audio (platine …)` au journal),
`OUTPUT_BUFFER_MS` peut être relevé : chaque seconde de tampon coûte
environ un dixième de seconde au démarrage d'une platine.

### 9.2 Le banc d'essai : le vrai lecteur, sur une sortie qui se comporte comme un téléphone

`TransitionBenchTest` (tests JVM, Robolectric) fait tourner le **vrai**
`PlayerCore` — ses deux platines ExoPlayer, son moteur, ses déclencheurs,
et le vrai `PlaybackService` dans un scénario — en temps réel, sur des
fichiers WAV générés et une sortie audio simulée (`RealTimeAudioTrack`).
Il vérifie ce qu'on entend : pendant un fondu, **deux sorties sonnent en
même temps**, assez longtemps, et le bon morceau est en cours à la fin.

La sortie simulée reproduit ce qui a manqué à la première livraison :
capacité **réellement demandée** par le lecteur, **seuil de démarrage**
(aucun son avant le premier remplissage complet, à chaque lancement),
**débit du décodeur** (un lot de son par tour de boucle du lecteur),
**latence de sortie**. Trois profils : téléphone ordinaire (×10 le temps
réel, 60 ms), téléphone lent en Bluetooth (×5, 300 ms), sortie très lente
(1,5 s avant le premier son). Sur le code de la première livraison, tous
les scénarios échouaient (quinze sur quinze ; le seizième a été ajouté
ensuite) avec la ligne de journal ci-dessus (tampon mesuré : 16 000 ms ;
premier son après 1,8 s) ; ils passent avec la correction (entrant audible
en 0,26 à 0,33 s sur le profil ordinaire, 0,7 à 0,8 s sur le profil lent).

Les seize scénarios : fin de morceau, deux fins de suite, suivant,
précédent, déplacement, service média, pause puis reprise, aléatoire,
répétition du morceau, fondu de 10 s, taille du tampon, délai du premier
son ; sur téléphone lent en Bluetooth : fin de morceau, suivant,
déplacement ; enfin la sortie très lente, où le moteur doit attendre
l'entrant au lieu de renoncer.

**Limites, à garder en tête.** Les profils sont des *modèles* (débit et
latences estimés d'après le code de media3 et d'Android), pas des mesures
d'un appareil ; le décodage réel (MP3, AAC, FLAC…), le mélangeur audio, le
Bluetooth et les égaliseurs du téléphone ne sont pas simulés. Le banc
prouve que la chaîne complète fonctionne sous ces hypothèses ; l'écoute sur
l'appareil et son journal restent le juge.

