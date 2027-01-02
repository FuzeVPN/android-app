# Architecture et comportement Android

Audit de qualification du 14 octobre 2026 : [Q008](VALIDATION.md#q008), [Q009](VALIDATION.md#q009), [Q010](VALIDATION.md#q010), [Q011](VALIDATION.md#q011), [Q014](VALIDATION.md#q014), [Q017](VALIDATION.md#q017), [Q018](VALIDATION.md#q018), [Q025](VALIDATION.md#q025), [Q026](VALIDATION.md#q026), [Q027](VALIDATION.md#q027), [Q028](VALIDATION.md#q028), [Q029](VALIDATION.md#q029), [Q032](VALIDATION.md#q032).


Version source **1.4.4+80404**. Ce guide décrit le comportement implémenté
dans ce client. Les réponses API
attendues ci-dessous sont les contraintes du client ; ce document ne remplace
pas le contrat serveur et ne constate pas l'état de la production. Les
propriétés décrites à partir du code ne constituent pas un résultat d'essai
sur téléphone.

La préparation du poste et les contrôles sont dans
[DEVELOPMENT.md](DEVELOPMENT.md). Les versions, patches, imports et verrous
des moteurs VPN sont dans [NATIVE_DEPENDENCIES.md](NATIVE_DEPENDENCIES.md).

## Répartition du code

| Partie | Responsabilité | Sources |
| --- | --- | --- |
| Flutter | Interface, compte, appels API et coordination des opérations | `lib/app.dart`, `lib/app_controller*.dart`, `lib/features/` |
| Contrat réseau | Requêtes, validation des réponses, erreurs structurées et diagnostics | `lib/core/` |
| Localisation | Registre des langues, packs de traduction et catalogues générés | `lib/l10n/` |
| Bridge Android | Opérations typées, stockage chiffré, autorisation VPN et cycle des tunnels | `lib/native_vpn_bridge.dart`, `android/app/src/main/kotlin/com/fuzevpn/android/` |
| Moteurs natifs | WireGuard Android, AmneziaWG 3.1 et Xray-core (mode furtif) dans `libwg-go` (voir [NATIVE_DEPENDENCIES.md](NATIVE_DEPENDENCIES.md#moteur-furtif-xray-core)), et OpenVPN 3 Core/OpenSSL via JNI | `android/third_party/wireguard-android/`, `android/app/src/main/cpp/` |

`VpnAppController` reste le point d'entrée de l'interface et publie les
changements. Ses fichiers `part` orchestrent les opérations. Les objets
ci-dessous possèdent chacun leur propre état privé, dans des bibliothèques
Dart distinctes. Ils sont créés pour une instance du contrôleur.

| État | Fichier dans `lib/` | Règle à préserver |
| --- | --- | --- |
| Tentative de connexion, mutation d’identité et arrêts | `core/connection_work.dart` | Vérifier le propriétaire après une attente. L'indicateur affiché ne donne aucun droit sur la tentative. La tuile reste réservée entre l’arrêt et la reconnexion. |
| Renouvellement d'accès | `session_renewals.dart` | Rattacher la réponse à sa session. La fin d’une ancienne requête ne doit pas libérer celle qui l'a remplacée. |
| Accès invité et passage à Google | `core/guest_operations.dart` | Distinguer une action de l’utilisateur, une lecture en cours et une relance programmée. |
| Favoris et applications exclues | `device_selections.dart` | Conserver le dernier choix pendant l’écriture et ignorer une liste d'applications arrivée après une actualisation plus récente. |
| Listes et choix de destination | `core/list_refresh.dart` | Seule la dernière lecture peut publier la liste et terminer son chargement. Respecter les choix et refus de capacité survenus depuis la demande. |
| Appareils de la session | `core/device_inventory.dart` | Une liste demandée pendant une modification ne peut pas en confirmer le résultat. Un renouvellement ne peut lever que le doute qui l’a déclenché. |
| Suivi du tunnel | `core/tunnel_monitor.dart` | En arrière-plan, maintenir le suivi d’OpenVPN et des reprises. Attendre la fin d’une mesure avant la suivante. |
| Consentement et export du diagnostic | `core/diagnostic_workflow.dart` | Ordonner les changements de consentement avant de notifier les observateurs. Un rapport effacé ne doit plus partir en export. |

Côté Android, `AndroidVpnBridge.kt` distribue les appels, coordonne les
moteurs et assure l’ordre des accès au tunnel. Pour suivre un appel, partir
de `onMethodCall` et de la tâche qui l’exécute. Une commande de tunnel
prend son rang dès sa réception. `TunnelTarget` conserve ensemble le compte,
l’appareil, l’identifiant et le nom de la destination active.

* `VpnChannels.kt` rattache un écouteur à un seul moteur Flutter. L’état
  initial porte le numéro de la dernière publication qu’il contient. Les
  événements déjà couverts et ceux d’un moteur remplacé sont ignorés.
* `BridgeArguments.kt` définit `BridgeOperation`. Le fil du canal choisit
  l’opération et capture la session. Le fil de travail valide les arguments
  et exécute l’opération. Le pont répond sur le fil principal. Les commandes
  qui annulent une reprise gardent leur effet immédiat à la réception.
* `SessionLifecycle.kt` ordonne les écritures et la fin de session.
  `SessionStorage.kt` contrôle les accès invités et la sélection du compte.
  Les écritures successives sont intentionnelles. Une écriture disque
  refusée peut déjà avoir modifié la vue en mémoire.
* `DeviceProfiles.kt` lie les profils préparés au compte, à l’appareil et à
  la destination. `BridgePreferences.kt` partage le verrou des exclusions
  avec le démarrage du tunnel. `VpnActivityRequests.kt` suit les dialogues
  et l’export associés à l’activité Android.
* `PhysicalNetworkMonitor.kt` rapproche les rappels Android des lectures
  du réseau physique. `AndroidVpnProtection.kt` interprète les réponses
  du service et les réglages Android selon l’interface établie.
* Chaque reprise associe une tâche à son service Android. `SystemRestoreHost`
  suit le service depuis le premier déverrouillage. `SystemRestoreAttempt`
  gère les attentes réseau et les refus temporaires de stockage.
  `RestoreAccess` garde la lecture initiale du VPN permanent et les
  renouvellements propres à cette reprise.
* Le pont vérifie le propriétaire avant de réserver, après l’écriture et
  au retour du démarrage du service. En cas d’annulation avant admission,
  il rend la réservation et libère le service provisoire si personne ne
  l’a repris. `ResumeDisplay.kt` protège l’état affiché contre une relecture
  tardive du stockage.
* Sous le verrou du tunnel, `WireGuardRound.kt` suit les chemins d’un nœud,
  la génération du réseau et les délais de nouvel essai.
  `OpenVpnRecoveryPolicy.kt` décide du nouvel essai après une interruption.
  `OpenVpnRenewal.kt` applique les quotas et les règles de renouvellement du
  certificat. Tant qu’une écriture reste incertaine, il faut vérifier
  l’identité en place avant de rendre la réservation.
  Le pont décide quand démarrer ou arrêter chaque moteur.

Les deux moteurs partagent un seul mutex pour les opérations sur le tunnel.
Seules les commandes et les tentatives de reprise qui prennent la main
doivent rendre cette priorité à la sortie. Un arrêt non confirmé conserve
le moteur actif. Une bascule de transport ou un redémarrage de Core peut
garder l’interface et ne constitue pas un arrêt définitif.

Une reprise peut lancer plusieurs tentatives sur le même service Android.
Lors d’une perte de service, `HostLoss` identifie le tunnel et la tâche de
reprise. La perte bloque encore la réservation si la tentative vient de
s’arrêter. Une connexion de remplacement garde son propre tunnel.
L’application et la tuile suivent chaque ouverture des réglages VPN par
une référence distincte. Un échec tardif ne peut annuler que cette visite,
même si deux ouvertures concernent le même tunnel.

`VpnState` réunit le statut et le contexte de reprise affichés. Les lecteurs
prennent cet instantané sans attendre le verrou de publication. Les lectures
Android et l’encodage pour Flutter se font hors de ce verrou. Une réponse
tardive ne peut modifier que l’état dont elle est partie.

Pour suivre une opération depuis Flutter, partir de la méthode publique dans
`lib/app_controller.dart`, puis de la partie qui en porte les règles.

| Opération | Fichiers dans `lib/` | Règle à préserver |
| --- | --- | --- |
| Restaurer un compte | `app_controller_account_restoration.dart` | Lier le profil à la session avant de publier le compte. |
| Renouveler ou terminer une session | `app_controller_session_renewal.dart`, `app_controller_session_end.dart` | Distinguer une nouvelle session d’un renouvellement, et une expiration d’une déconnexion volontaire. |
| Ouvrir un tunnel | `app_controller_connection.dart`, `app_controller_activation.dart`, `app_controller_amneziawg.dart` | Ignorer les réponses d’une tentative annulée. Seul le moteur confirme la connexion. |
| Changer de serveur | `app_controller_location_change.dart`, `app_controller_migration.dart` | Distinguer la sélection à l’écran de la migration de l’appareil côté service. |
| Modifier un choix | `app_controller_preferences.dart`, `app_controller_account_settings.dart` | Sérialiser les écritures locales. Pour SmartDNS et le bloqueur, limiter les réponses à la session du compte. |

Les routes et leurs réponses métier sont dans `core/api_client.dart`.
Le transport `core/api_http_transport.dart` gère les connexions réutilisables,
l'annulation et les limites de temps et de taille. Le client réexporte son
interface pour les appelants existants.

L'application porte l'identifiant `com.fuzevpn` et requiert Android 8
ou ultérieur. Le namespace Kotlin `com.fuzevpn.android` reste celui des classes
et des symboles JNI ; les composants du manifeste sont entièrement qualifiés.
Elle utilise l'origine `https://api.fuzevpn.com/`. La variable
de compilation `FUZEVPN_API_BASE_URL` n'est lue qu'en debug ; release et profile
utilisent toujours l'origine de production. Les requêtes natives (dont le
renouvellement du certificat OpenVPN) suivent la même règle : Gradle lit cette
variable dans `dart-defines` pour le seul type de build debug
(`BuildConfig.DEBUG_API_BASE_URL`), sous la forme que Flutter utilise (requête
et fragment retirés, IPv6 littérale comprise). Le natif n'accepte que HTTPS, le
trafic en clair étant interdit par le manifeste : une adresse qu'il ne peut pas
suivre arrête le build debug (`DEBUG_API_BASE_URL_REFUSED`), au lieu de laisser
le natif viser la production pendant que Flutter vise le laboratoire.

`MainActivity`, l'activité Flutter, est exportée pour le lanceur : toute app
peut la démarrer. Le lanceur, la tuile, la notification et les autres apps la
trouvent à la racine d'une tâche à elle (`singleTask`, affinité vide qu'aucune
autre app ne peut revendiquer) et, si elle existe déjà, lui remettent leur
intention par `onNewIntent`. Elle remplace l'intention reçue par celle du
lanceur, au démarrage comme dans `onNewIntent` : Flutter et ses plugins n'en
lisent ni extras ni données, et moteur, point d'entrée, route et options du
moteur sont fixes. L'app n'a aucun lien profond. Les options que `flutter run`
passe par extras (`--route`, `--start-paused`, `--dart-flags`…) sont donc sans
effet. Seule une instance à la racine de sa tâche et démarrée sans demande de
résultat exécute Dart et reçoit les ponts natifs (VPN, facturation, connexion
Google, Turnstile). Android garde un démarrage pour un résultat dans la tâche
de l'appelant : cette copie se ferme aussitôt sans exécuter Dart, même si
l'appelant s'est fermé et l'a laissée à la racine. Une instance qui en remplace
une autre encore vivante (tâche vidée par une autre app) reprend les ponts ; les
demandes que l'ancienne attendait (autorisation VPN, permission de
notification, export de diagnostic) échouent au lieu de rester ouvertes. Toute
réouverture de la tâche, depuis l'icône, la tuile, la notification ou une autre
app, ferme ce qui était ouvert au-dessus de `MainActivity` (autorisation
Android, achat Play, sélecteur de fichier) : l'opération est annulée.

## Interface et choix d'emplacement

La charte reprend celle du site officiel : ivoire `#F3EFE6`, surfaces
`#FAF8F3`, encre `#101820`, panneau réseau `#17242C` et signal doré `#F4C95D`.
Archivo compose les titres et le texte ; IBM Plex Mono les valeurs et petits
libellés. Noto Sans Arabic est embarquée en police de repli pour les textes
arabes, persans et ourdous. Les ressources sont embarquées. `lib/app_theme.dart` définit les
thèmes clair et sombre et `lib/widgets/fuze_design.dart` leurs panneaux,
entêtes et états vides. Les boutons dorés portent un texte encre ; les liens,
contrôles de sélection et champs actifs utilisent une couleur contrastée.

La connexion associe l'état réel du tunnel, un motif réseau décoratif, l'action
VPN et la destination. Sur un écran court, les espacements et le motif se
réduisent pour garder l'action visible ; avec des caractères agrandis, les
textes restent complets et le contenu défile. La navigation passe d'une barre
inférieure à une barre latérale à partir de 720 points. Authentification,
inscription, restauration, fin de session et diagnostics suivent cette même
charte. Les compositions et flèches tiennent compte du sens de lecture ; le
logotype latin conserve son sens d'origine.

Sur un téléviseur, les flèches de la télécommande lisent aussi les textes : un
appui ne fait jamais défiler plus que ce que l'écran montre, et un contrôle
sorti de l'écran perd le focus, donc OK ne peut plus l'actionner
(`lib/widgets/remote_reading.dart`). Un bouton grisé garde le focus et peut le
prendre (`lib/widgets/television_remote.dart`) : sinon il reviendrait au bouton
choisi avant lui, et un second OK sur « Réessayer » pourrait couper le VPN.
Fermer le clavier (`closeKeyboard`) ne retire le focus qu'à un champ : le bouton
« Se connecter » le garde après un refus, sinon il passerait aux contrôles de la
page cachée derrière. Un message placé au-dessus d'un champ est lu jusqu'au bout
avant que le focus n'aille au champ.
L'action principale d'une page prend le
focus à son ouverture et quand elle change, seulement si aucun autre contrôle
ne l'a, si elle est à l'écran et si aucune autre page ne la recouvre
(`lib/widgets/main_action_focus.dart`).
L'anneau autour de l'élément choisi a deux bandes contrastées, visibles sur un
fond clair comme sur un fond sombre (`lib/widgets/remote_focus.dart`).

Au démarrage, l'application demande ensemble le thème et la langue puis
les affiche sans attendre l'API. Elle lit ensuite le protocole et la destination
en parallèle. Un événement du tunnel reçu pendant la lecture de son état
initial a priorité sur la réponse tardive. Le catalogue public, `GET /v1/me` et
`GET /v1/devices` partent ensuite sans s'attendre. Sans compte, l'accueil
s'affiche avant la réponse du catalogue. Avec un compte, il attend `/v1/me`, puis
5 s au plus la liste des appareils et 5 s au plus le catalogue : un service muet
sur l'une de ces listes ne retient pas un compte accepté, et la liste arrive
ensuite sur l'accueil. Si un VPN tourne déjà, elle montre son état et permet
de le couper pendant cette attente, comme la page de restauration du compte. Ce
bouton ne prend jamais le focus de lui-même : un appui sur OK pendant
l'ouverture ne coupe pas le VPN. Quand l'API ne dit rien et qu'un tunnel préparé
peut partir sans elle, la page de restauration la remplace au bout de 5 s
(`isStartupHeld`) : voir
[Mode furtif et protocole Automatique](#mode-furtif-et-protocole-automatique).

L'affichage de cette offre ne déclenche aucune relecture des appareils. Après
le démarrage effectif du tunnel préparé, le client conserve la réponse déjà
reçue. Il peut relire la liste à travers ce tunnel si la requête initiale n'a
pas abouti. Après les 5 s d’attente de la liste des appareils, l’accueil
s’ouvre sans réinitialiser le budget de trois envois. Une pause demandée par
le serveur ou une dernière requête en cours se poursuit en arrière-plan,
y compris au retour dans l’application. Si la requête est perdue pendant
la lecture locale de migration, la relance reste possible dans ce budget.
La reprise automatique de `/me` à travers le tunnel préparé conserve la
lecture des appareils de cette restauration tant qu’elle reste applicable.

Sur un téléviseur, les licences des composants s'ouvrent sur leur propre page
(`_showLicenses`) : à cette largeur, la page de Flutter les afficherait à côté de
la liste, où la télécommande ne peut ni les atteindre ni les faire défiler.

Chaque avis dit s'il annonce un succès, une information ou un échec
(`AppNoticeKind`) ; sa carte en tire son icône et ses couleurs, sans deviner
d'après son texte. Une lecture réussie du catalogue ou de la liste des appareils
retire l'avis d'échec de la lecture précédente de la même liste, jamais un
autre. Quand la dernière lecture des appareils a échoué, la carte « Gérer mes
appareils » garde la liste connue et dit qu'elle n'est peut-être pas à jour.

Quand une connexion est refusée ou échoue, la carte d'état de l'écran de
connexion en dit la raison (`connectionFailure`), à la place du conseil « Connectez
le VPN… » ou à côté de ce qu'une erreur ou un tunnel en place laisse protégé,
même pendant une reconnexion.
L'avis complet, avec sa référence et ses boutons, reste sous la carte, souvent
sous le bord de l'écran. Seul l'avis né d'une connexion, d'un arrêt ou d'une
erreur du tunnel est une raison : ni celui du catalogue, ni ce qui est dit
pendant un démarrage qui réussit ou un arrêt, ni ce qui arrive une fois la
demande abandonnée (« Annuler », « Se déconnecter », « Pas maintenant », autre
emplacement, fin de session) même si elle finit plus tard, ni celui d'un
appareil, sauf quand il explique l'échec qu'il remplace (téléphone retiré du
compte ailleurs). Un refus plus récent prend aussi la place de la cause que la
carte donne pour une erreur (« Un autre VPN a pris la place… »). Un démarrage
lancé ensuite par la tuile ou par Android retire la raison et son avis, qui
cacheraient pourquoi ce démarrage échoue à son tour. Le même refus, redemandé,
est un nouvel avis : la carte le dit de nouveau. Quand la connexion a été refusée
faute d'abonnement ou d'adresse confirmée, ou parce que le profil attendu n'est
pas arrivé, la raison et son avis partent dès qu'un profil relu permet le VPN
(`profile`), et dès l'achat pour l'abonnement, même si ce profil tarde. Choisir un
autre protocole retire de même celle qui le demandait. L'avis « Heure de
l'appareil en avance » n'est jamais une raison : il parle de la session et reste
sous la carte d'un essai à l'autre.
L'emblème, décoratif, cède sa place pour que la raison et le bouton restent
visibles ensemble sans défiler, aux tailles courantes de téléphone et sur un
téléviseur. Avec un texte agrandi ou un écran trop court, la page se place
d'elle-même sur la raison, avec le bouton quand les deux tiennent ; elle ne
ramène pas quelqu'un parti lire plus bas. Le lecteur d'écran annonce l'état et la
raison d'un seul tenant ; l'avis sous la carte ne les répète pas.

Les autres pages gardent ce qu'elles ont à dire au-dessus de leur partie qui
défile (`PageMessages`, `lib/widgets/page_messages.dart`) : page de bienvenue,
restauration du compte, « Mon compte », emplacements, tunnel fractionné,
SmartDNS, diagnostics, connexion et création d'un compte, connexion avec Google,
mot de passe oublié, FuzeVPN Premium. Ce qu'une action a donné se lit ainsi là
où l'on vient d'appuyer, même tout en bas de la page. Rien n'est recouvert : la
page cède la hauteur qu'il faut, la moitié au plus, et un message plus long
défile dans sa zone. Un message qui arrive sous un plus ancien y est amené en
vue. Ce que la page montre ne bouge pas à l'écran : le contrôle
touché ou choisi, et ceux qui le suivent, restent à leur place, sauf s'il faut
descendre pour garder ce contrôle visible. Un début de page qui change en même
temps que le message, comme l'introduction du tunnel fractionné, est compensé
aussi (`PageHeader`). Tant que rien n'est touché, c'est
l'action principale de la page (`PageMainAction`) qui reste en vue : « Se
connecter » ou « Se déconnecter » sur la restauration du compte, dès
l'ouverture. Le clavier ouvert, le champ que l'on remplit garde sa ligne
entière : le message cède la place et revient à sa fermeture. Ce qui attend un
geste, comme la reconnexion demandée par le tunnel fractionné, suit l'avis dans
la même zone (`reminders`). Son bouton (`action`) reste visible sous les
messages, même longs : la zone prend alors les trois cinquièmes de la page au
plus. Il vient à la fin des messages sur une page trop basse et sur un
téléviseur, où la télécommande lit avant d'agir. Une page nouvelle qui défile et
peut annoncer un résultat passe par ce composant, sans copie (`_PageBody` pour
celles de l'accueil, avec `_PageError`). Le résultat d'une action de la carte d'abonnement
(`BillingController.outcomeMessageKey`) est ainsi dit par « Mon compte », pas par
la carte. Ce que l'app a trouvé sans qu'on le demande, à l'ouverture de l'onglet
par exemple (`foundMessageKey`), reste dans la carte, sous ses boutons : la page
n'y perd pas de place. La raison durable qui empêche un achat s'y trouve aussi,
et s'efface tant que la page la dit.

L'accueil monte d'abord la page de connexion. Les onglets Emplacements et
Compte se chargent à la première visite. Ensuite, chaque page conserve sa
position dans `IndexedStack`, y compris quand la barre de navigation change
de côté. La recherche et la position de défilement restent disponibles.
L'écran de connexion affiche l'état natif, l'emplacement actif, la durée et
les compteurs reçus/envoyés. WireGuard et AmneziaWG ajoutent l’âge de la
dernière poignée de main.
Ces mesures proviennent du moteur local et ne créent pas d'historique serveur
de navigation ou de trafic.

Les emplacements suivent la hiérarchie pays → villes → serveurs. La zone
principale d'une carte de pays ou de ville propose une sélection automatique ;
la zone avec chevron ouvre le niveau suivant sans lancer de connexion. Le choix
automatique prend le serveur actif compatible du groupe, sinon le serveur
sélectionné compatible, sinon le premier nom dans l'ordre naturel. Il ne
prétend pas mesurer le serveur le plus rapide.

Choisir un autre emplacement ouvre une confirmation indiquant le serveur exact.
Confirmer revient sur Connexion, attend l'arrêt du tunnel existant, sélectionne
la destination et lance la connexion avec le protocole enregistré, même si le
tunnel en cours en utilise un autre (repli d'Automatique, ancien profil relancé
par la tuile). Annuler ne change rien. Une opération concurrente, un arrêt non
confirmé ou un changement de session empêche la suite du démarrage. Le contrôle
correspondant est `changeLocationAndConnect()` dans
`lib/app_controller_location_change.dart`.

La question est posée de nouveau si, pendant qu'elle était affichée, un tunnel
est apparu, s'est arrêté, a été remplacé, ou si le serveur a perdu l'autorisation
P2P avec laquelle il était proposé.

Un tunnel n'est arrêté pour un autre qu'une fois vérifié tout ce que
l'application sait déjà refuser : abonnement, adresse à confirmer, protocole
absent de l'emplacement, mode furtif refusé, délai imposé avant une nouvelle
demande OpenVPN ou AmneziaWG, certificat illisible. Un tel refus laisse
le tunnel en place et « Connecté » affiché, avec l'avis. La suite dépend de la
demande :
- **changement d'emplacement** : l'arrêt précède les appels à l'API. L'API est
  jointe à travers le tunnel, et l'on change souvent de serveur parce que le
  sien ne répond plus. La confirmation annonce cette déconnexion ;
- **« Reconnecter » pour les apps hors VPN** : l'arrêt vient en dernier, voir
  [Apps hors VPN](#apps-hors-vpn-split-tunneling).

Dès la confirmation, un arrêt reçu de la tuile, d'une notification ou des
réglages Android annule le changement, y compris pendant la relecture des
préférences ou le renouvellement de l'accès invité. L'arrêt demandé par le
changement lui-même permet de poursuivre. Juste avant cet arrêt, l'app vérifie
de nouveau le serveur par son identifiant dans le dernier catalogue publié.
Si le serveur a perdu le protocole demandé ou le P2P confirmé, le tunnel reste
en place et l'app en donne la raison. L'omission temporaire d'un serveur déjà
admis ne suffit pas à retirer une capacité.

La page se tire vers le bas pour relire le catalogue. Le bouton « Actualiser »,
à la suite des filtres, permet aussi la relecture au clavier et à la
télécommande. Une coche indique le filtre sélectionné lorsque le focus se déplace.

La recherche locale ignore la casse, les accents latins et les séparateurs.
Elle compare ville, nom de serveur, code pays et noms de pays des langues
embarquées. La première recherche indexe les libellés du catalogue dans la
langue affichée. Un changement de catalogue ou de langue invalide cet index.
Les échantillons identiques d’une reprise du tunnel ne relancent pas la
recherche, même si l’onglet reste monté en arrière-plan. Recherche
et favoris affichent directement les serveurs ; quitter ces modes retrouve la
navigation hiérarchique. Les serveurs incompatibles avec le protocole enregistré,
celui que suivra le changement, ne sont pas sélectionnables, quel que soit le
protocole du tunnel en cours.

Le filtre « P2P », à côté de « Favoris », garde la navigation pays, ville,
serveur, limitée aux serveurs dont `p2p_allowed` vaut `true`. Un badge doré
« P2P » suit le nom :
- d'un serveur qui autorise le P2P ;
- d'un pays ou d'une ville dont le serveur qu'ils sélectionnent (le serveur
  choisi quand il s'y trouve, sinon le choix automatique) l'autorise.

Dans le filtre « P2P », chaque ligne porte le badge, y compris les pays et les
villes sans serveur compatible avec le protocole enregistré. Ces groupes restent
consultables et leur sélection est désactivée. Revenir depuis les pays du filtre
réaffiche tous les emplacements.

Les favoris sont des identifiants d'emplacement stockés dans une préférence
Android chiffrée, locale au téléphone et indépendante du compte, avec une limite
de 500. Ils survivent à la déconnexion et à l'absence temporaire d'un serveur
du catalogue. Le filtre « Favoris » permet de retirer individuellement les
identifiants absents du catalogue complet. À la limite, la page indique le
plafond et propose aussi ce retrait hors du filtre. La suppression est ignorée
si le serveur est revenu entre-temps. Un catalogue vide ne suffit jamais à
déclarer tous les favoris indisponibles.
Les écritures sont ordonnées ; un échec rétablit les étoiles dans
leur dernier état sauvegardé, aussi dans la mémoire du stockage chiffré : une
écriture suivante (le thème, par exemple) ne fait pas revenir la liste refusée.
Les autres préférences d'interface prennent effet dans la session même si leur
enregistrement échoue, avec un message explicite ; toucher de nouveau le même
protocole ou le même emplacement l'enregistre alors, sans rien connecter. Ce
message, qui vient après les nouveaux essais du stockage, ne remplace pas la raison
d'une connexion demandée depuis ce choix et qui a échoué.

Au démarrage, un thème, une langue, un protocole ou un emplacement que le
stockage ne rend pas pour le moment (`secure_storage_read_failed`) n'est pas pris
pour un choix jamais fait. L'app le relit à la fin de ce démarrage, à
« Réessayer », au retour au premier plan ; avant une connexion ou un changement
d'emplacement aussi, pour le protocole et l'emplacement. Cette relecture dure 5 s
au plus et s'annule avec la connexion ; elle ne change jamais une connexion en
cours ni un choix fait entre-temps. Tant qu'elle échoue, l'app utilise les choix
affichés (Automatique, premier emplacement) sans bloquer la connexion, et un avis
demande de les vérifier. Toucher le protocole ou l'emplacement affiché suffit à
le choisir. Cet avis laisse sa place à la cause d'un arrêt du VPN, à un appareil
retiré du compte, à une mise à jour exigée par le mode furtif et à un choix dont
l'enregistrement vient d'échouer. Un choix perdu pour de bon compte comme jamais
fait.

L'emplacement relu garde deux règles du catalogue : celui d'un profil AmneziaWG de
cet appareil est repris même si le catalogue ne le propose plus, et la destination
d'un déplacement en cours reste sélectionnée jusqu'à sa fin, ou le devient si c'est
elle que l'on vient de relire.

Le catalogue utilise `GET /v1/locations`, sans requête de disponibilité par
serveur. Un refus `409 server_full` ou `503 capacity_unavailable` retire
localement la destination et provoque une seule actualisation du catalogue.
L'erreur initiale reste visible si cette actualisation échoue. Une actualisation
ultérieure réussie peut réadmettre la destination. Le client ne choisit pas
automatiquement un autre serveur pour relancer la connexion.

Sans destination connue, « Se connecter » demande une fois la liste, même si
la lecture initiale tarde. Le bouton indique l'actualisation et les appuis
suivants attendent son résultat. Une liste vide donne lieu à un avis. Dès
qu'une destination apparaît, y compris grâce à la première lecture, un
nouvel appui permet d'établir le tunnel.

Si l'emplacement choisi n'est plus dans le catalogue, le premier de la liste est
sélectionné. Exception : l'emplacement auquel un profil AmneziaWG lie l'appareil
reste sélectionné, avec la mention « Emplacement indisponible » sur Connexion,
jusqu'au choix d'un autre emplacement ou au retrait du profil. En sélectionner
un autre d'office déplacerait l'appareil et libérerait ce profil. Quand le catalogue
est arrivé avant le compte ou la liste des appareils, cet emplacement reprend sa
place dès que la liste est lue. Si c'est la connexion qui la lit, elle s'arrête avec
« Protocole indisponible » avant de libérer le profil, et l'appui suivant vise cet
emplacement.
Dans les autres cas, ce remplacement n'est pas un choix non plus : l'emplacement
choisi est resélectionné dès que le catalogue le redonne, sauf sous un tunnel ou
pendant une connexion.

Une connexion refusée parce que l'emplacement n'offre plus le protocole se juge
sur la ligne gardée. À l'appui suivant, le client relit une fois le catalogue
avant de refuser de nouveau ; cette lecture s'annule comme une connexion et
n'arrête ni ne déplace rien. Au retour dans l'app, il le relit en arrière-plan
dans ce même cas, sans changer l'emplacement choisi, même s'il n'y est plus.

Les drapeaux, polices et noms de pays sont embarqués. Un pays inconnu utilise un
globe ; son libellé reste accessible. Le compte donne accès aux appareils, à
l'apparence, à la langue, à la protection Android, aux diagnostics et aux
informations. Le panneau des appareils conserve son état ouvert pendant le
défilement grâce au stockage de page. L'application et les surfaces Android suivent la même préférence
de langue ; voir [la procédure de localisation](DEVELOPMENT.md#localisation).

### Demande d'avis Google Play

L'app demande l'avis de l'utilisateur avec la fenêtre officielle de Google Play
(In-App Review API, `com.google.android.play:review`). Play seul décide de
l'afficher et ne dit jamais ce que l'utilisateur a fait. Les règles sont dans
`ReviewPromptState` (`lib/core/review_prompt.dart`) :
- **Première demande** : après une déconnexion demandée par l'utilisateur
  depuis un tunnel connecté, une fois cinq connexions réussies.
- **Deuxième demande** : quatre semaines après la première, au même moment.
- **Dernière demande** : trois mois (90 jours) après la deuxième.

**Ce qui compte comme connexion réussie :** chaque passage à « Connecté » vu
par l'app. Une reprise de la même connexion (OpenVPN, WireGuard, reprise
système) ne compte pas.

**Ce qui ne déclenche rien :**
- une annulation pendant la connexion ;
- un arrêt en erreur ;
- un arrêt fait depuis la tuile.

**Quand l'arrêt passe par les réglages VPN d'Android** (Android 8 et 9, VPN
permanent), la demande attend le retour dans l'app, et seulement si le tunnel y
a bien été arrêté. Quand ces réglages ne s'ouvrent pas (appareil qui n'en a
pas), l'arrêt se fait dans l'app et la demande suit la règle d'un arrêt dans
l'app : rien n'attend un retour des réglages.

Une seule commande `requestInAppReview` transmet au pont le prochain numéro et
sa date UTC. Android demande d'abord à Play de préparer la carte. Cette étape
ne l'affiche pas. Si Play refuse ou si l'activité a déjà quitté le premier
plan, aucun crédit n'est consommé. Aucune écriture d'annulation n'est donc
nécessaire pour un refus de Play, même si le processus s'arrête aussitôt.

Après la préparation, Android enregistre la réservation et l'état antérieur
ensemble dans le stockage chiffré. Seule l'écriture peut être réessayée,
hors du fil d'interface, quatre fois au maximum. Le pont appelle
`launchReviewFlow` une seule fois après confirmation, sur la même activité
restée au premier plan. Une pause suivie d'un retour invalide aussi l'essai.

Si l'activité quitte le premier plan pendant l'écriture, Android enregistre
un identifiant aléatoire d'annulation dans `fuzevpn.privacy.v1` et rétablit
le compteur. Cet identifiant seul ne contient ni date, ni compteur, ni
donnée de compte. Si la restauration du compteur échoue, le prochain
processus lit l'ancien état chiffré uniquement si l'identifiant et la
réservation correspondent. La prochaine écriture remplace cet état.

Si aucun des deux stockages ne peut enregistrer cette annulation ou si la
réponse après lancement est incertaine, le pont ne confirme pas de refus.
L'application conserve alors la réservation pour éviter une nouvelle demande
immédiate. Elle garde aussi en mémoire la dernière demande pour qu'une
lecture périmée ne la fasse pas oublier.

L'état (connexions, demandes, date de la dernière en UTC) est une préférence
opaque du stockage natif chiffré (`fuzevpn.preference.review.prompt`),
indépendante du compte. Un enregistrement illisible ne fait plus jamais
demander. Une horloge reculée fait attendre la demande suivante. Rien de
tout cela n'apparaît à l'écran et ne touche au VPN.

## Compte invité et connexion depuis Réglages

L’identité invitée porte les droits et appareils sans email ni mot de passe.
**Créer mon compte** transforme cette même identité ; le client conserve la
session initiatrice, les clés et le tunnel lors d’un claim confirmé.
La fenêtre **Se connecter** des Réglages, ajoutée dans **0.2.4+74010**, propose
email/mot de passe et Google pour un compte existant. Elle vérifie la session
cible avant son adoption. Fermeture, annulation et échec préservent l’invité ;
une connexion réussie remplace le compte sans fusion ni transfert d’abonnement.
Voir [GUEST_ACCOUNTS.md](GUEST_ACCOUNTS.md) et
[GOOGLE_AUTH.md](GOOGLE_AUTH.md) pour les contrats et limites de qualification.

Gestionnaire de mots de passe (audit du 9/12/2026, B9) : les formulaires de
connexion, d’inscription et de **Créer mon compte** ne proposent leurs
identifiants à l’enregistrement d’Android qu’une fois acceptés par le serveur,
formulaire encore affiché : une connexion séparée ferme d’abord la session
invitée, ce qui recrée toute l’application avant la fin de la connexion. Un
formulaire qui disparaît autrement (fermeture, Retour, « Plus tard », refus,
compte à rejoindre, saisie jamais envoyée) abandonne son contexte de
remplissage sans rien proposer. **Créer mon compte** garde son formulaire tant
que la demande n’a pas de réponse, même si une autre actualisation affiche
déjà le compte créé, et un message affiché au-dessus ne le recrée pas. Hors de
portée : Android valide aussi de lui-même la session de remplissage quand
l’activité se termine.

## Contrats API appliqués

Le client valide les types, identifiants, états et statuts HTTP attendus. Les
routes d'appareil, d'activation et de migration exigent une réponse
`Cache-Control: no-store`. Une réponse incompatible produit
`invalid_api_response` ; le client n'invente aucun endpoint, port ou profil de
secours. Les identifiants incorporés aux chemins sont encodés.

Un corps `2xx` doit être de l'UTF-8 valide et tenir dans 1 Mio. Le corps
d'une autre réponse n'est qu'une enveloppe d'erreur : s'il est mal encodé
(octets non UTF-8, `Content-Encoding` invalide) ou dépasse 1 Mio, une fois
décompressé compris (la lecture s'arrête alors au plafond et le corps est
ignoré), le statut HTTP et `Retry-After` sont conservés, de sorte qu'un `5xx`
reste une indisponibilité temporaire. Il en va de même, dès lors que les
en-têtes sont arrivés avant l'échéance, pour un corps tronqué, un découpage
`chunked` invalide, une connexion fermée ou un corps encore incomplet à
l'échéance : la réponse garde son statut avec un corps vide, sans prolonger
l'échéance, et aucune enveloppe partielle n'est interprétée. Un corps `2xx`
dans ces cas reste une erreur réseau. Derrière un proxy
d'environnement, la réponse `CONNECT` est lue comme par le SDK (fins de ligne
CRLF ou LF seul, obs-fold, réponse fragmentée en plusieurs lectures), dans la
limite de 16 Kio d'en-têtes au total, réponses intermédiaires comprises, et de
quatre réponses intermédiaires.

Ce proxy vient seulement des variables d'environnement du processus
(`https_proxy`, `no_proxy`), absentes sur un téléphone. Le proxy réglé dans les
paramètres Wi-Fi d'Android n'est pas utilisé : sur un réseau qui l'impose, la
connexion au compte, le catalogue et la préparation des profils échouent comme
une API injoignable. C'est une limite choisie : WireGuard, AmneziaWG et Furtif
ne savent pas passer par ce proxy et le profil OpenVPN refuse les directives de
proxy, de sorte que le VPN ne s'y connecterait pas non plus.

Les requêtes SmartDNS n'utilisent que l'IPv4, dont le service autorise
l'adresse. Quand leur lecture échoue avant toute connexion (étape `dns` ou
`connect`), l'application demande le catalogue, libre d'utiliser l'IPv6. S'il
répond et qu'une seconde lecture échoue de même, l'écran dit que ce réseau ne
fournit pas d'IPv4 ; sinon, que le réglage n'a pas pu être chargé.

| Opération | Réponse attendue / traitement |
| --- | --- |
| Connexion et inscription | `POST /v1/auth/login` et `/v1/auth/register` : `201` |
| Déconnexion et renvoi de vérification | `POST /v1/auth/logout` et `/v1/auth/email/resend` : `204` |
| Confirmation d'e-mail | `POST /v1/auth/email/verify` : `200` avec `email_verified: true` |
| Réinitialisation de mot de passe | `/v1/auth/password/reset/request` : `202` ; `/confirm` : `204` |
| Profil du compte | `GET` et `PUT /v1/me` : `200`. L'absence de `email_verified` signifie inconnu, pas faux. |
| Bloqueur de publicité | `GET` et `PUT /v1/me/dns-filter` : `200`, `no-store`. Le `PUT` envoie `ad_blocking`. Un `404` vaut service non proposé. Voir [Bloqueur de publicité](#bloqueur-de-publicité). |
| SmartDNS | `GET /v1/me/smartdns`, `PUT` et `DELETE /v1/me/smartdns/ip`, `PUT /v1/me/smartdns/node` : `200`, `no-store`, chacun avec l'état complet. L'autorisation envoie `confirm: true`, sans adresse ; le choix du serveur envoie `node` (`default` ou un identifiant). Toujours en IPv4. Un `404` vaut service non proposé. Voir [SmartDNS](#smartdns). |
| Catalogue | `GET /v1/locations` : `200`. `supported_protocols` détermine les protocoles proposés. `supported_ip_families` n'est qu'un indice : IPv6 n'est proposé que si la valeur est une liste qui contient à la fois `ipv4` et `ipv6` (comparaison exacte, casse comprise), quel que soit l'ordre ; ses autres éléments (doublons, familles inconnues ou futures, autre casse, valeurs non textuelles) sont ignorés. Une liste à laquelle manque l'une de ces deux valeurs, ou une forme inattendue (champ absent, texte, objet), laisse l'emplacement en IPv4. Aucune de ces formes n'invalide le catalogue ni la liste des appareils. Une ligne dont `display_name` est un texte que le natif refuserait (vide ou blanc, plus de 96 unités UTF-16, caractère de contrôle ISO) n'est pas proposée ; les autres lignes restent disponibles. La ville et le pays (`country_code`) ne servent qu'à l'affichage : une ville invalide est remplacée par `display_name`, un pays qui n'est pas un code de deux lettres par `ZZ` (région indéterminée), et la ligne reste proposée ; il en va de même pour l'emplacement d'un appareil. Un `display_name` absent ou non textuel et des identifiants dupliqués refusent toujours tout le catalogue. `p2p_allowed` (choix du propriétaire du nœud) n'autorise le P2P que s'il vaut exactement `true` ; absent ou d'une autre forme, il vaut `false` sans invalider la ligne. |
| Activation WireGuard | `POST /v1/devices` : `201`. Envoie nom, clé publique locale et `location_id`, puis importe l'activation dans le composant natif. |
| AmneziaWG direct | Création par `POST /v1/devices`, rattachement, lecture ou retrait par `POST`, `GET` ou `DELETE /v1/devices/{id}/profiles/amneziawg`. Voir [AmneziaWG direct](#amneziawg-direct). |
| Offre du mode furtif | `GET /v1/me/stealth` : `200`, `no-store`. `available: false`, quels que soient les autres champs, ou `available: true` avec `location_ids`, `transports` et `engine` (`name` `xray-core`, `min_version`). Un `404` vaut API antérieure au mode. Voir « Mode furtif et protocole Automatique ». |
| Accès furtifs de l'appareil | `POST /v1/devices/{id}/stealth` : `200`, `no-store`. Envoie `transports` (`vless-reality-raw`, `vless-reality-xhttp`) et `engine_version` ; le `device_id` de la réponse doit être celui demandé. Le corps brut est remis au natif, qui le vérifie de nouveau et le garde chiffré. |
| Liste et suppression d'appareils | `GET /v1/devices` : `200` ; `DELETE /v1/devices/{id}` : `204` |
| Métadonnées des profils | `GET /v1/devices/{id}/profiles` : `200`, sans activation ni secrets |
| Création / renouvellement OpenVPN | `POST /v1/devices/{id}/profiles/openvpn` et `/renew` : `201`, avec `csr_pem` |
| Révocation OpenVPN ciblée | `DELETE /v1/devices/{id}/profiles/openvpn` : `204` |
| Migration OpenVPN | `POST /v1/devices/{id}/location-migrations` : `200` ou `202` ; suivi `GET .../{migration_id}` : `200` |

Une demande double pile ajoute `ip_families: ["ipv4", "ipv6"]` aux activations
qui le permettent. Le modèle valide la cohérence des adresses et familles
retournées ; aucune route IPv6 n'est déduite d'une donnée manquante. Familles,
adresses et routes d'une activation sont lues comme des ensembles, dans
l'ordre choisi par le serveur : IPv4 obligatoire, IPv6 facultatif, aucun
doublon ni valeur inconnue, chaque adresse rattachée à sa famille. Le natif
reçoit toujours la forme canonique (IPv4 puis IPv6). Les
adresses IPv4 reçues (DNS, endpoint OpenVPN, adresses de tunnel) suivent la
forme décimale stricte du natif : quatre octets de 0 à 255 en chiffres ASCII,
sans signe, espace ni zéro initial.

Un appareil logique peut porter les profils WireGuard, AmneziaWG et OpenVPN
au même emplacement. La liste accepte aussi un appareil navigateur avec `location: null`
et un profil `browser_proxy` : il reste gérable, mais n'est pas un protocole VPN
sélectionnable. Un refus `device_limit` doit conduire à la gestion des appareils,
pas à une création supplémentaire. Deux lignes portant le même `device_id`
refusent toute la liste, et la dernière liste valable reste affichée ; un
nombre d'appareils supérieur à `limit` est accepté.

Le libellé textuel d'emplacement d'un
appareil existant, quelle que soit sa longueur, est ramené à une forme acceptée
par le natif (contrôles remplacés, 96 unités au plus, identifiant de
l'emplacement s'il est vide ou blanc) sans écarter l'appareil. Un nom d'appareil
absent ou vide reste vide dans le modèle ; l'interface affiche alors un libellé
traduit. Pour les homonymes, elle affiche aussi l'heure locale d'ajout si elle
est connue et un numéro dans la liste actuelle. Ce numéro suit l'ordre d'ajout,
l'identifiant départageant les dates égales ou manquantes sans être affiché.
Le bouton de retrait annonce le même repère que la ligne et la confirmation.

### Bloqueur de publicité

Dans Compte > Protection, un interrupteur garde un seul choix pour tous les
appareils du compte, invités compris. Le résolveur des serveurs VPN l'applique :
rien n'est stocké sur l'appareil ni transmis au natif, et le tunnel ne se
reconnecte pas. Le choix est lu une première fois dans la session, puis à
chaque retour sur l'écran Compte. Les retours pendant une lecture déclenchent
une seule relecture à sa fin, si la même session est encore ouverte et que le
service propose toujours ce réglage. Cette règle vaut aussi pendant la lecture
qui suit la perte de la réponse à un enregistrement.

L'interrupteur montre aussitôt le nouveau choix ; un refus rétablit celui du
compte et le dit. Si la réponse se perd, le serveur a peut-être enregistré la
demande : le choix est relu au lieu d'être deviné, et l'interrupteur attend une
lecture réussie si cette relecture échoue aussi. `available: false` signifie
que le service l'a arrêté pour tous : le choix reste enregistré et modifiable,
mais rien n'est filtré.

Un « DNS privé » réglé sur un fournisseur dans Android 9 et plus s'applique
aussi au réseau du VPN : les noms demandés par les apps partent alors, dans le
tunnel, vers ce fournisseur et non vers le résolveur qui filtre. Pendant que le
VPN est connecté et le bloqueur actif, la carte prévient donc que ce réglage
peut empêcher le blocage. Le pont dit seulement si le réseau du VPN porte un tel
réglage (`privateDnsProviderOnVpn`), jamais lequel ; une réponse impossible ne
dit rien. Il est relu à chaque connexion et à chaque retour sur l'écran Compte.
En mode « Automatique », ce sont les DNS du VPN qui servent. Vérifié sur une VM
Android 15 (22/12/2026) : le réseau du VPN porte alors le nom du fournisseur, et
les demandes partent vers lui, dans le tunnel, par le port 853. L'effet sur le
blocage lui-même n'a pas été observé.

### SmartDNS

SmartDNS sert aux appareils du domicile qui ne peuvent pas utiliser de VPN (TV,
console, routeur). Le compte autorise l'adresse IPv4 publique de son domicile,
ces appareils utilisent les adresses DNS du service, et le serveur choisi relaie
les services compatibles. Le tunnel de l'appareil Android n'est jamais modifié
et rien n'est stocké sur l'appareil. SmartDNS n'est pas proposé aux comptes
invités. Le code se trouve dans `lib/app_controller_smart_dns.dart`,
`lib/features/home/smart_dns_page.dart` et `lib/core/smart_dns.dart`.

Le service lit l'adresse sur la connexion qui porte la requête. Il en découle :
- chaque requête SmartDNS part en IPv4, sur une connexion neuve qu'elle ne
  laisse pas ouverte : une connexion réutilisée montrerait l'adresse du réseau
  sur lequel elle a été ouverte ;
- tant qu'un tunnel de l'app est actif, en cours ou peut avoir survécu à une
  erreur, la page demande de déconnecter le VPN et ne propose aucune adresse ;
  l'état est relu une fois le VPN arrêté ;
- si le VPN d'une autre app est actif à la fin de la lecture, la page avertit que
  l'adresse est peut-être la sienne, sans rien bloquer : ce VPN peut aussi
  filtrer sur l'appareil et garder l'adresse du réseau. Au début de la lecture,
  Android peut encore montrer le tunnel de l'app, à peine arrêté ;
- l'état est relu juste avant une autorisation. Si l'adresse n'est plus celle
  affichée, rien n'est autorisé et la nouvelle s'affiche.

L'autorisation ne transmet pas l'adresse affichée. Si le réseau change entre la
relecture et l'autorisation, le service enregistre donc celle du nouveau
réseau : l'app ne peut pas l'empêcher, elle le constate dans la réponse et
le dit.

L'état appartient à une session du compte ; une réponse tardive ne modifie pas
la session suivante. Il est relu à l'ouverture de la page, au retour sur l'écran
Compte ou dans l'app, et quand l'abonnement commence ou se termine. Une seule
modification part à la fois. Demandée pendant une lecture, elle attend sa fin.
Une lecture demandée pendant une modification n'a pas lieu : la réponse à la
modification donne déjà l'état complet.
Comme pour le bloqueur de publicité, une réponse perdue conduit à une relecture.

| Refus | Réaction du client |
| --- | --- |
| `smartdns_ip_change_limited` | Bloque le bouton et affiche l'heure du prochain changement, d'après `Retry-After` ou `next_change_at`. Page ouverte au premier plan, l'état est relu à cette heure, puis chaque minute si la limite demeure. |
| `smartdns_ip_is_vpn` | Demande de déconnecter le VPN. |
| `smartdns_ipv4_required`, `smartdns_ip_not_public`, `smartdns_ip_taken` | Explique pourquoi l'adresse de ce réseau ne peut pas être autorisée. |
| `smartdns_ip_unverified`, autre `429` | Invite à réessayer plus tard. |
| `smartdns_node_unavailable` | Relit les serveurs proposés et le dit sous leur liste. |
| `subscription_required`, `smartdns_unavailable` | Affiche l'absence d'abonnement actif ou l'arrêt du service ; l'état reste lisible. |
| `account_login_required`, `404` | La session reste ouverte. SmartDNS disparaît du compte. L'app efface la fiche en mémoire, ferme la confirmation de retrait éventuelle et signale l'indisponibilité sur la page déjà ouverte. |

Un refus disparaît à la modification suivante, à la prochaine lecture réussie ou
quand la page est rouverte.

### AmneziaWG direct

AmneziaWG est disponible en sélection manuelle et en deuxième étape du
mode Automatique. Pour le proposer, le client vérifie dans
`GET /v1/locations` que `supported_protocols` contient `amneziawg` et que
`protocol_capabilities.amneziawg` annonce la version `3.1` et IPv4. Il faut
aussi que l’application contienne le moteur (`amneziaEngine` du pont Android) :
le runtime Maven de debug n’en a pas. Sans réponse positive, il ne crée ni clé
ni profil.
Le client lit la disponibilité d’IPv6 dans
`protocol_capabilities.amneziawg.supported_ip_families`. Si le réseau bloque
UDP 51821, le choix manuel aboutit à un échec. Automatique continue en mode
furtif si l’appareil a les accès requis.

`lib/app_controller_amneziawg.dart` crée l’appareil avec sa clé publique
AmneziaWG ou rattache le profil à l’appareil existant, y compris pour un
invité. Dans l’autre sens, `POST /v1/devices/{id}/profiles/wireguard`
permet d’ajouter WireGuard à ce même appareil. Le rattachement conserve la
place dans le quota. L’API lie un profil AmneziaWG à son nœud : le client
le retire lui-même quand l’appareil change d’emplacement (voir
[Déplacement et révocation](#déplacement-et-révocation)). L’interface ne
propose aucun retrait manuel.

Le client mémorise l’identifiant dès l’acceptation, y compris sur `202`.
Pendant `activating`, il relit le profil avec une attente bornée et annulable
(`Retry-After`, deux secondes par défaut). Un refus avec délai n’est pas
redemandé avant sa fin : le délai d’un `429` vaut pour tout le compte, celui
d’un `503` seulement pour l’emplacement qui l’a donné, et un autre reste
donc ouvert. Sur `amneziawg_ipv6_profile_locked`,
il relit le profil existant et exige la double pile. Les erreurs temporaires
conservent l’identité. Le remplacement de la clé AmneziaWG révoquée exige
confirmation. Quand la révocation n’était pas affichée au moment du geste (choix
relu, ou clé refusée pendant une attente), la connexion s’arrête avec un avis qui
la nomme ; « Se connecter » ouvre ensuite cette confirmation.

Si l’API refuse la clé WireGuard avec
`409 device_identity_revoked` lors du rattachement, ou lors d’une connexion
WireGuard alors que la clé AmneziaWG a déjà été refusée, le pont contrôle le
compte, l’appareil et la clé refusée. Il renouvelle uniquement la clé
WireGuard et le client réessaie une fois. La clé AmneziaWG n’est pas touchée.
Quand le stockage refuse la nouvelle clé, l’ancienne est déjà effacée : la même
demande, refaite, crée la nouvelle.

Quand l’identifiant enregistré change, le pont efface la clé AmneziaWG, les
profils préparés et la tuile de l’appareil précédent. Il garde la clé dans un
seul cas : l’appareil vient d’être inscrit avec elle. Le client transmet alors
la clé publique inscrite (`amnezia_public_key`) et le pont la compare à la clé
rangée. Une clé différente est effacée, et l’identifiant n’est pas écrit si le
stockage est illisible.

Pour `ready`, `lib/core/amneziawg.dart` et le pont Android vérifient le schéma
JSON 1, la version réseau 3.1, l’adresse IPv4 du nœud, les paramètres, les
adresses et les routes. Le moteur utilise le service VPN partagé et protège
les sockets UDP avant l’activation du pair. `WireGuardController` valide la
connexion dès la poignée de main avec le pair prévu. La
[surveillance initiale](#mode-furtif-et-protocole-automatique) intervient
ensuite. La réponse de l’API ne conditionne pas l’état « connecté ».

La qualification sur un nœud réel reste à faire. Elle doit comparer l’IP
de sortie observée à une référence externe, tester séparément IPv4 et IPv6,
la résolution AAAA, la reprise après redémarrage, la protection lors des
changements de réseau et le blocage après révocation.

### Déplacement et révocation

L’API refuse de déplacer un appareil qui porte un profil AmneziaWG
(`409 device_location_locked`) et n’a pas de migration pour ce profil. Si
le client détecte ce profil à un autre emplacement que la destination, il
le libère lui-même avant le déplacement, sans rien demander à l’utilisateur
(`_releaseAmneziaForMove`) : tunnel arrêté, `DELETE` du profil, clé
AmneziaWG locale effacée. Les autres profils sont préservés, et la
préparation qui suit rattache un profil AmneziaWG au nouveau nœud. Si ce
profil était le seul de l’appareil, l’API retire l’appareil avec lui : le
client remplace alors son identité locale et la connexion enregistre de
nouveau l’appareil à la destination. Une session sans compte ne pourrait plus
l’enregistrer (voir
[Appareil d’une session sans compte](GUEST_ACCOUNTS.md#appareil-dune-session-sans-compte)) :
le client y rattache d’abord un profil WireGuard, et ne retire rien s’il ne le
peut pas. Si l’API refuse le retrait, rien n’est
déplacé et le profil reste en place. Un rattachement concurrent peut encore
faire échouer un déplacement par `device_location_locked` : le client ne
retire alors rien, et l’essai suivant libère le profil.

Une clé AmneziaWG révoquée ne doit plus servir, même si « Annuler » arrive
avant la réponse. Dès que l’API accepte le retrait, la clé locale est effacée
et le profil quitte la liste. Un tunnel ou une connexion plus récents ne sont
jamais arrêtés pour cela : la clé est alors effacée avant son prochain usage.
Il en va de même quand la réponse s’est perdue et que la liste relue ne montre
plus le profil : la préparation en arrière-plan ne le recrée pas à cet
emplacement, même après un passage par un autre, où elle en prépare un comme
d’habitude. Seul l’utilisateur l’y redemande. Un retrait qui n’a pas eu lieu (demande jamais partie,
refus, ou liste relue qui montre encore le profil) ne change rien : ce profil
reste préparé. Ce rappel (`_amneziaRevocation`) ne vit qu’en
mémoire : si le processus meurt entre l’envoi et l’effacement, la clé reste rangée et c’est le
refus de l’API (`409 device_identity_revoked`) qui la fait remplacer, après
confirmation.

À l’arrêt du tunnel, Android détruit les sockets du réseau du VPN, et une
connexion ouverte dans l’instant qui suit part encore par lui : le `DELETE`
du profil peut mourir avant d’atteindre l’API. Ce retrait est idempotent :
sur un échec de transport (hors délai dépassé), le client le renvoie après
0,4 s puis 1,2 s. Un `404` à un renvoi signifie que le premier envoi avait
abouti et que sa réponse s’est perdue ; le déplacement continue. La lecture
du catalogue qui ouvre toute connexion est renvoyée de la même façon dans
les cinq secondes qui suivent la fin d’un tunnel, arrêté par l’application,
par la tuile ou par Android : c’est la première requête d’un changement
d’emplacement. La demande de certificat OpenVPN l’est aussi, avec la même
CSR, qui obtient le même certificat : pour « Reconnecter », c’est elle qui
suit l’arrêt. Le sont encore la liste des appareils d’une connexion, la
révocation du profil OpenVPN, la demande de migration et la lecture de son
état, et le retrait d’un appareil : comme pour AmneziaWG, un `404` à un
renvoi de ce retrait vaut réussite.

L’enregistrement de l’appareil l’est encore, car il suit l’arrêt quand
l’appareil a été retiré du compte ou que sa clé vient d’être remplacée.
`POST /v1/devices` présente la même clé publique WireGuard, comme à chaque
connexion, et l’API rend l’appareil qui la porte ; un rattachement nomme
l’appareil. Aucun des deux ne crée donc un second appareil. La création par
AmneziaWG n’est renvoyée que si la requête n’est jamais partie (DNS,
connexion ou TLS), ou si l’API l’a refusée pour un moment : rien n’établit
que l’API rend l’appareil d’une clé AmneziaWG déjà connue.

Lors d’un changement d’emplacement en OpenVPN, l’app peut perdre la réponse
HTTP d’une lecture du catalogue, des appareils ou de l’état de la migration
après les cinq secondes (`network_unavailable`, étape `http`). Elle refait
alors cette lecture une fois si elle l’avait lancée dans les cinq secondes
suivant l’arrêt du tunnel et si l’opération et son accès sont inchangés.
Un envoi différé par le serveur est daté à nouveau. Une lecture réémise
après un renouvellement sur `401` et les écritures, y compris le démarrage
de la migration, ne bénéficient pas de cette reprise tardive. Les pertes de
transport et les refus temporaires de l’API partagent un budget de deux
renvois par requête. Si le catalogue échoue aussi, seule une perte de
transport de la liste des appareils dans les cinq secondes suivant cette
réponse ou avant elle peut déclencher une relecture dans ce même budget.
Une erreur interne du client ou une annulation interdit cette relecture.
Pour la liste des appareils, le décompte inclut aussi le renvoi avec un
nouvel accès après un `401`. L’échéance `Retry-After` reste propre à la
liste de cette session et survit à la rotation de l’accès. Avant de couper
le tunnel pour un déplacement qui exige la liste, l’application vérifie
que ce délai est écoulé.

L’API refuse certaines requêtes pour un moment seulement, celles-ci comme celles
des comptes, des achats, des réglages et de Google. Le client renvoie alors la
même, deux fois au plus, tant que l’action n’est pas annulée ni la session
terminée (`_resendPassingRefusal`) :

- `409 account_changed_concurrently`, une autre demande du même compte tient
  ses appareils : après 0,4 s puis 1,2 s ;
- `409 openvpn_operation_pending`, le nœud n’a pas encore confirmé le profil,
  que la même CSR obtient ensuite, et `503 target_unavailable`, l’un des deux
  nœuds d’une migration n’a pas encore confirmé sa liste. La pause par
  défaut est de deux secondes. Pour un renouvellement OpenVPN, le client
  redemande le certificat uniquement si le serveur indique un délai de
  cinq secondes au plus. Il conserve le même CSR.
- tout `429` ou `503` qui donne un `Retry-After` ;
- tout `429` ou `5xx` sans délai, mais seulement pour une demande qui donne deux
  fois le même résultat et ne compte dans aucune limite horaire : une lecture
  (compte, catalogue, appareils, état d’une migration, profil AmneziaWG,
  abonnement, contexte d’achat, contexte Google), un réglage (blocage des
  publicités, SmartDNS), la vérification d’un reçu, la demande d’entrées
  furtives, l’abandon d’une tentative Google et la fin au serveur d’une session
  que l’app n’a pas gardée : après 0,4 s puis 1,2 s. Venu plus de cinq secondes
  après la demande, un tel refus n’est pas redemandé : un relais met une quinzaine
  de secondes à dire que le serveur derrière lui est éteint, et l’ouverture de
  l’app attendrait trois fois ce temps avant de proposer « Réessayer ».
  `503 capacity_unavailable` reste un refus : le client relit alors le
  catalogue.

Le catalogue suit cette règle au démarrage, à la demande de l’utilisateur,
après un refus de place et pour savoir si l’API répond en IPv6. Une échéance
commune à ces lectures conserve le délai annoncé, même après la fin
de la requête. L’horloge monotone de l’app s’arrête pendant la veille : ce
délai, comme celui de la liste des appareils, finit donc aussi à l’heure du
téléphone. Tant qu’il court, l’ouverture du compte et le retour dans
l’app ne déclenchent aucun envoi de rattrapage pour cette ressource. Seule
l’échéance survit au changement de compte. L’attente locale indique le temps
restant sans invalider la session ni bloquer le retrait d’un profil. Si un
changement de serveur AmneziaWG exige une nouvelle lecture, l’app conserve
le tunnel et la sélection en cours. Un profil prêt à destination reste
utilisable. WireGuard et OpenVPN peuvent omettre la lecture des capacités IP.

`Retry-After` prime sur ces pauses. Au-delà de cinq secondes, le client
n’attend pas : il affiche le refus. Une connexion Automatique n’attend pas non
plus des entrées furtives refusées : elle continue sans elles, et la préparation
suivante les redemande. Seule exception, `409 account_changed_concurrently`, que
le serveur accepte aussitôt après : elle renvoie la demande une fois, car sur
certains réseaux seul le Furtif passe. Tout autre refus revient aussitôt. C’est le
cas d’un changement des appareils qui reçoit un `5xx` sans délai : le serveur y
nomme le plus souvent une décision (nœud, IPv6 ou signataire indisponible) qui a
déjà sa suite, et chaque création de certificat compte dans la limite horaire,
même refusée. C’est aussi le cas d’une connexion, d’une inscription, d’un compte
invité ou d’un e-mail, que le serveur limite de 15 minutes à une heure. Pour
`openvpn_operation_pending`, le serveur garde lui-même chaque demande jusqu’à
8 s avant de répondre : les trois envois et leurs pauses peuvent durer 28 s, et
32 s après une migration refusée. « Annuler » reste possible tout du long.

Une demande perdue par le réseau n’est pas renvoyée ainsi : l’app le dit, et un
nouvel essai ou un retour dans l’app aboutit. Deux demandes le sont pourtant,
après les mêmes pauses, parce que personne ne les referait : la lecture du compte
qui suit un achat vérifié, et la fin au serveur d’une session que l’app n’a pas
gardée.

À la montée d’un VPN, Android ferme les connexions des autres applications,
mais pas celles de FuzeVPN : une connexion à l’API gardée ouverte depuis
avant part ensuite par un autre chemin et reste sans réponse ni refus. À
chaque étape du tunnel (montée, déplacement, reprise, arrêt) et au retour de
l’application au premier plan, les clients HTTPS gardés de l’API et des
diagnostics sont donc retirés : une requête en cours se termine sur sa
connexion, la suivante en ouvre une neuve. Limites : une requête déjà
envoyée quand le tunnel monte peut attendre son délai de 20 s, et un
changement de réseau pendant que l’application est affichée n’est pas
signalé à Flutter. Les requêtes que le pont envoie lui-même (renouvellement
de la session et du certificat OpenVPN, déconnexion) ferment leur connexion
avec la réponse (`Connection: close`) : aucune ne reste ouverte pour la
suivante.

Pendant tout le travail de connexion de l’application (de l’appui à la fin
de l’essai), Flutter le signale au pont (`setAppRequest`) ; un changement
d’emplacement le signale avant d’arrêter son tunnel. Tant qu’aucun tunnel n’existe, la tuile affiche alors
« Opération VPN en cours… », inactive, au lieu de proposer le profil
enregistré que cette demande est en train de remplacer, et un clic ne
connecte rien. Le signal ne vit qu’en mémoire et tombe avec l’activité qui
l’a posé.

Ensuite, WireGuard tente directement
`POST /v1/devices` avec la destination. Si le serveur renvoie
`device_location_locked`, le client révoque uniquement le profil OpenVPN.
Après le `204`, il efface atomiquement l'identité OpenVPN locale et
retente WireGuard une seule fois. La session, le `device_id` et la clé WireGuard
restent préservés. Ce chemin ne lance pas de migration d'appareil.

Le `204` peut arriver après « Annuler » et une nouvelle connexion. Le nettoyage
ne vaut donc que pour les clés telles qu'elles étaient à la demande : le pont
compte chaque préparation et chaque démarrage qui se sert des clés OpenVPN, le
client lit ce compte avant la révocation (`getOpenVpnIdentityUse`) et le rend
avec le nettoyage (`identity_use`). Si le compte a changé, le pont ne touche à
rien : ni tunnel, ni clés, ni état de reprise. Si ces clés étaient bien celles
que le serveur a révoquées, la requête suivante reçoit
`409 openvpn_profile_revoked`, qui les nettoie. Le nettoyage n'arrête jamais un
tunnel WireGuard, n'annule aucune connexion en cours et ne retire qu'un état de
reprise OpenVPN du même appareil. Un nettoyage qu'un échec du stockage interrompt
garde la marque de l'identité révoquée, qui bloque toute connexion avec elle,
mais n'est plus annoncé « en cours » : l'état passe en erreur
(`openvpn_identity_cleanup_pending`) au lieu de rester sur une déconnexion, et
le nettoyage suivant le termine.

OpenVPN utilise les états `draining`, `activating`, `ready` et `blocked` de la
migration asynchrone. L'identifiant opaque, l'appareil, la destination et l'état
sont chiffrés avec une portée compte/appareil. `Retry-After` (secondes ou
HTTP-date, mesurée depuis l'en-tête `Date` de la réponse) prime sur
`retry_after_seconds` ; sans valeur lisible, l'attente est de 0,5 s, puis 1 s,
puis deux secondes, et l'écran n'affiche pas de délai. Un
délai supérieur à 300 s est ramené à 300 s et un délai illisible est ignoré : il
ne fait jamais perdre une migration acceptée. Chaque réponse assortie d'un
délai fixe une nouvelle échéance UTC chiffrée avec la migration, même si
l'état et le délai se répètent. Cela inclut les refus `429` et `503` de la
lecture de l'état. Si « Annuler » précède la réponse à cette lecture,
le client garde uniquement son délai pour la même migration du même appareil
et du même compte. La connexion annulée reste arrêtée. Une reprise demandée
entre-temps attend cette réponse avant de calculer la prochaine lecture.
Toute reprise, automatique ou demandée,
attend seulement le temps restant, au plus le délai initial si l'horloge
recule. Pour une ancienne fiche sans échéance, le délai court à partir de
la lecture. Le nombre de vérifications est borné. L'état `ready` est
enregistré avant sa vérification : une lecture des
appareils doit ensuite confirmer la destination avant de préparer le tunnel.
Quand cette lecture échoue, la reprise la refait seule, sans relire la migration,
que l'API a pu effacer entre-temps, ni arrêter un tunnel.

Si l'application a été fermée entre `ready` et cette vérification, la liste
des appareils lue à la restauration suffit à confirmer le même appareil à la
destination prévue. L'application efface alors la migration et libère les
choix de protocole et de lieu, même si le serveur ne propose plus le protocole
mémorisé. Si la liste manque, si le rattachement diffère ou si l'effacement
échoue, « Reprendre le changement » relit la liste sans relancer la migration
ni arrêter un tunnel déjà en service. Si la liste ne contient plus l'appareil,
retiré ailleurs, il n'y a plus rien à déplacer et l'API bloque une migration
inachevée : elle est effacée à la fin de son suivi ou par la connexion
suivante, qui inscrit l'appareil de nouveau.

Si l'API ne connaît plus une migration mémorisée (`404`), la redemander ne
donnerait jamais autre chose : le client relit la liste des appareils. Elle
montre l'appareil à la destination : la migration est finie. Ailleurs, ou
absent : la migration est effacée et l'écran dit que le changement n'est pas
confirmé. Si la liste ne peut pas être lue, l'enregistrement reste, à
reprendre. Sans ce `404`, la liste seule ne termine jamais une migration en
attente. Le serveur actuel ne supprime une migration qu'avec le compte.

Une migration mémorisée encore en attente n'est suivie d'elle-même, à la
restauration du compte ou au renouvellement du jeton invité, que sans tunnel
à couper : tunnel au repos, ou erreur publiée une fois le tunnel libéré (l'arrêt
préalable d'une erreur OpenVPN ne coupe alors rien). Un arrêt refusé ou resté
sans réponse ne prouve rien : le suivi attend et l'avis de cet arrêt reste
affiché. Ces deux cas valent même si le service VPN de l'app reste actif
sans tunnel, par exemple après l'échec d'une connexion par la tuile des
réglages rapides, sur Android 9 comme sur Android 14 : ce service ne porte
aucun trafic. Un
tunnel qui tourne déjà (lancé par exemple par la tuile, qui ne lit pas la
migration : celle-ci lui retire l'ancien emplacement quand elle est
enregistrée) n'est jamais coupé sans demande : la carte de migration et son
bouton de reprise restent, et c'est la reprise qui l'arrête. Dès que ce
tunnel ne tourne plus (échec, « Se déconnecter », « Annuler » ou arrêt hors
de l'app, jugés comme ci-dessus), le suivi retenu part de lui-même, une
fois, sans rien connecter. Une connexion, un changement d'emplacement ou
d'identité, ou un arrêt en cours le diffère jusqu'à l'état suivant du
tunnel ou la fin de l'arrêt. Il tombe si le compte, l'appareil, la session
ou la migration change ; « Reprendre le changement » le remplace. Un suivi que
le réseau a interrompu, y compris celui d'une connexion qui attend la fin de sa
migration, est retenu de même : il repart au plus tard au retour dans l'app.
Après un refus de l'API qui dure, seule la reprise demandée le relance.

Limite, inchangée depuis la 1.1.0 : l'arrêt préalable d'une erreur OpenVPN
laisse actif le service VPN de l'app resté sans tunnel et publie le repos, qui
ne propose pas de l'arrêter. Après l'échec définitif d'une reprise OpenVPN par
le VPN permanent, qui garde ce service, le suivi remplace donc l'erreur de la
reprise par « Déconnecté » et met fin à son enregistrement de reprise, déjà
bloqué. « Reprendre le changement » fait de même.

**Départ sans migration.** L'API n'accepte une migration que si le nœud quitté
est prêt lui aussi, et l'état `draining` attend ensuite ce nœud sans limite de
temps, en refusant tout autre changement. Un nœud en panne ou en maintenance
retenait donc ses appareils OpenVPN et AmneziaWG. Le client déplace alors
l'appareil sans migration (`_reregisterDeviceAt`) : tunnel arrêté, profil
OpenVPN révoqué puis identité OpenVPN locale effacée, et même clé WireGuard
inscrite à la destination, ce qui rend le même `device_id`. La connexion crée
ensuite un nouveau profil OpenVPN, ou rattache AmneziaWG, à la destination. Ce
départ est choisi :

- avant toute migration, si le catalogue ne donne plus l'emplacement quitté, ou
  le donne sans OpenVPN. Un nœud en panne ou en maintenance en sort en quelques
  secondes. Un nœud complet en sort aussi : le départ coûte alors un nouveau
  certificat, sans autre effet ;
- après un `503 target_unavailable` qui persiste sur le POST initial ;
- après un `409 target_ca_mismatch` ;
- après un `409 location_migration_blocked`, si le certificat local manque,
  est expiré ou expire dans l'heure : l'API refuse la migration d'un certificat
  qui a moins de cinq minutes à vivre. Avec un certificat encore valable, c'est
  le serveur qui a bloqué la migration, et le message le dit.

Ces refus concernent la demande initiale de migration. Une fois la migration
acceptée, un `503` lors du suivi ou de la vérification des appareils conserve
la fiche et ne déclenche aucune révocation.

Le départ exige que la destination figure au catalogue et que la liste des
appareils montre un profil WireGuard actif, sans lequel l'API créerait un
second appareil.
Sinon le refus est affiché et rien n'est révoqué. Une étape qui échoue ou
« Annuler » laissent le même appareil, sans profil OpenVPN au plus : la
connexion suivante reprend le départ, ou recrée le profil là où est l'appareil.
Chaque départ compte une création dans la limite horaire de l'API.

Limite : une migration acceptée attend encore, sans limite de temps, que le nœud
quitté confirme sa liste (`draining`), puis que le nœud visé confirme la sienne
(`activating`). Si l'un des deux tombe à ce moment, l'appareil attend son retour.
L'API refuse alors toute autre migration, retour compris, le retrait du profil
OpenVPN ou de l'appareil, l'inscription avec la même clé WireGuard même sur
place, un rattachement AmneziaWG et tout certificat OpenVPN. Le client n'a donc
pas d'issue qui garde l'appareil. Une nouvelle clé en ferait un second, qui
prend une place alors que le premier ne peut pas être retiré ; un invité n'y a
pas droit. Le client ne le fait pas de lui-même : seule une échéance côté
serveur donnerait une sortie propre.

La migration normale conserve l'identité OpenVPN. Après une révocation ciblée,
la prochaine création OpenVPN produit une nouvelle clé P-256 et un nouveau CSR.
Une révocation distante échouée ne vaut pas autorisation d'effacer les secrets
locaux nécessaires à sa reprise. Confirmée, elle les efface même après
« Annuler ».

Ces secrets peuvent pourtant survivre à leur profil : réponse de la révocation
perdue, app tuée avant l'effacement, ou révocation refusée par
`openvpn_signer_unavailable`, que l'API a déjà mise en file et termine seule. Le
signataire rend alors, pour la même CSR, le certificat révoqué, que l'API refuse
(`503 openvpn_signer_invalid_response`) ; un renouvellement ne trouve plus de
profil (`404`). Si la liste des appareils, lue juste avant cette demande, ne
montre plus de profil OpenVPN, le client efface l'identité locale et crée une
fois un profil avec une clé neuve, dans la même connexion. Si la liste montre
encore le profil, rien n'est effacé et le refus est affiché. De même, le
certificat n'est gardé après une migration que si l'appareil avait encore un
profil OpenVPN.

### Profil et renouvellement OpenVPN

L'activation fournit un endpoint IPv4 sans port ; l'adaptateur natif impose
UDP/1194. Le client refuse ici DNS, URI, port explicite et endpoint de transport
IPv6. Le tunnel peut transporter IPv6 indépendamment de cet endpoint.
L'adresse IPv4 d'activation reste le CIDR `/32` reçu. La validation TLS impose
`remote-cert-tls server` et `verify-x509-name` avec le `server_name` fourni.
Le Core épinglé applique `remote-cert-tls server` grâce au rétroportage amont
de CVE-2026-106017 (`patches/openvpn3`, voir
[NATIVE_DEPENDENCIES.md](NATIVE_DEPENDENCIES.md)) : le certificat du serveur doit
porter une extension d'usage de clé et l'usage étendu d'authentification de
serveur TLS (serverAuth). Le validateur refuse tout autre `remote-cert-tls` et
toute directive `remote-cert-ku` ou `remote-cert-eku`, et l'adaptateur n'en
ajoute aucune : chacune remplacerait une moitié de ce contrôle.

L'adaptateur natif ajoute au profil validé des directives fixes
(`openvpn_core_directives.h`) et ses réglages de compression et de TLS avant de
le donner au Core :

- compression désactivée (mode `no` du Core) : du serveur, seul le cadrage
  `compress stub-v2`, sans compression, est accepté ; une compression ou un
  autre cadrage poussé termine la session (`openvpn_compression_failed`) ;
- TLS 1.2 au minimum, TLS 1.3 dès que le serveur le propose ;
- le profil de certificats `preferred` (niveau de sécurité OpenSSL 2) : clés
  RSA, DSA et DH d'au moins 2 048 bits, clés EC d'au moins 224 bits, aucune
  signature SHA-1 ni suite TLS 1.2 à MAC SHA-1. Ces seuils valent pour toute
  la chaîne du serveur (sauf la signature de la racine) et pour la clé du
  certificat client (P-256 : accepté) ;
- un chiffrement de données poussé par le serveur n'est accepté que s'il
  figure dans la liste `data-ciphers` validée. Tout autre, `none` compris, est
  refusé par un `pull-filter` du Core avant l'ouverture du canal de données et
  termine la session (`openvpn_client_restart`). Une liste vide ou un nom hors
  `A-Z`, `0-9` et `-` est refusé avant le Core (`profile_rejected`).

Avant de créer un profil, une action de connexion consulte le `NotAfter` X.509
et sa métadonnée chiffrée. Un certificat expiré ou arrivant à échéance dans les
sept jours passe directement par `/renew`. Le renouvellement utilise deux
générations Keystore : l'identité active reste disponible pendant l'appel, le
nouveau CSR est réutilisé après interruption et la nouvelle génération n'est
publiée qu'avec une activation validée. La même écriture chiffrée désigne
l'ancienne génération à effacer. Si le premier démarrage échoue, la prochaine
preuve native de connexion déclenche cet effacement, même après un redémarrage
du processus et une reconnexion locale. Un échec du nettoyage conserve la
marque pour la preuve suivante. Une divergence entre `not_after` API et le
certificat produit `openvpn_certificate_expiry_mismatch`.
Un certificat encore valide dont Android a perdu la clé est tenu pour à
échéance (`expiring`) : la connexion, la tuile et les reprises le renouvellent
avec la clé de l'autre génération, sans rien demander. Seule le prouve l'absence
de la clé, ou une clé toujours là mais jugée abîmée comme celle du stockage
([Stockage et confidentialité](#stockage-et-confidentialité)) ; un Keystore qui
échoue ne remplace rien. Une clé perdue avant son
premier certificat est refaite à la création du profil.
La clé et le CSR en attente d'un renouvellement ne sont pas remplacés non plus
quand le stockage ou le Keystore échoue un instant : le serveur a pu déjà
émettre leur certificat, et répond de nouveau au même CSR. L'étape échoue alors
avec le code du stockage (`secure_storage_read_failed` ou
`secure_storage_write_failed`), que les reprises réessaient ; les codes
`openvpn_identity_*` et `openvpn_profile_unavailable` restent ceux d'une
identité ou d'un profil vraiment perdus.
Avant de persister le certificat ou de démarrer Core, le natif vérifie qu'il
porte la clé de l'appareil et n'a pas expiré ; il ne juge pas son `NotBefore`,
que le serveur vérifie avec sa propre horloge (audit du 9/12/2026, B7). Un
téléphone dont l'horloge retardait sur celle du signataire refusait auparavant
un certificat tout juste émis, renouvellement compris, comme celui d'une autre
identité (`openvpn_certificate_identity_mismatch`).

Les reconnexions que le natif fait seul renouvellent aussi un certificat à
échéance : reprise après une perte de transport ou un changement de réseau,
clic sur la tuile, reprise système du VPN permanent. Sans Flutter, le pont
envoie alors la seule requête API qu'il connaisse, `POST .../openvpn/renew`
(`OpenVpnRenewalContract`, `OpenVpnRenewalApi`), avec le jeton de la session
stockée (renouvelé d'abord s'il expire dans moins de 5 min, voir « Sessions
renouvelables ») et le CSR de la génération en attente, puis démarre Core avec
l'activation reçue, validée comme celle d'une connexion Flutter. La requête
n'envoie pas `ip_families` : le serveur garde les familles de l'appareil. Elle
part sur un réseau physique validé (`Network.openConnection`), parce que le TUN
retenu pendant une reprise rejette tout paquet routé par le VPN ; Android le
permet à l'application propriétaire du VPN, y compris avec « Bloquer les
connexions sans VPN ». Après une réponse perdue, elle n'est pas répétée
aussitôt : la tentative suivante présente le même CSR, auquel le serveur répond
par le certificat déjà émis. Un `409 openvpn_operation_pending` qui annonce un
`Retry-After` (2 s : le nœud n'a pas encore appliqué le renouvellement) la répète
au plus deux fois après ce délai, avec le même CSR ; un délai de plus de 5 s se
garde comme celui d'un `429`. Sans `Retry-After`, une autre opération de
l'appareil est en cours et l'API a compté la demande dans sa limite horaire :
seule la tentative suivante la refait. Si le certificat déjà émis a expiré
depuis, le serveur ne retrouve
plus le profil et répond `409 openvpn_renewal_expired` (avant, `503` à chaque
fois) : le pont jette la clé en attente, en crée une nouvelle et renouvelle
aussitôt avec son CSR, une seule fois. Une commande reçue entre-temps
l'abandonne aussitôt.

Un refus (session, abonnement, profil révoqué, réponse invalide, second
`openvpn_renewal_expired`) termine comme avant ce renouvellement : arrêt avec
`openvpn_renewal_required`, notification, reprise bloquée. Le certificat à
remplacer ne sert jamais à contourner ce refus.

Quand le renouvellement est seulement impossible pour le moment (pas de réseau
physique pour la requête, API injoignable, délai dépassé, réponse `5xx`,
renouvellement encore en attente, `429`, stockage qui échoue un instant), un
certificat à échéance mais encore utilisable démarre quand même Core ; le
renouvellement reste en attente et la reconnexion suivante le redemande avec le
même CSR. Utilisable veut dire : pas expiré, sa clé présente dans le Keystore,
et pas refusé la dernière fois que ce processus l'a présenté au serveur. Un
renouvellement dont la réponse s'est perdue a pu révoquer ce certificat : le
serveur le refuse alors une fois, il n'est plus présenté, et seul le
renouvellement reste. Il en va de même quand Core ne démarre pas avec ce
certificat pour une autre raison (configuration refusée, clé que Core ne peut pas
utiliser), même s'il ne la donne que pendant son arrêt : le démarrage finit comme
son renouvellement a échoué, et la reprise continue, l'interface TUN gardée. Une
reprise après interruption ou une reprise système y revient aussi quand le
serveur refuse ce certificat entre la connexion et sa preuve. Seul ce qu'aucun
renouvellement ne répare y met fin : un moteur dont l'arrêt n'est pas prouvé, ou
l'autorisation VPN d'Android retirée. Sans certificat utilisable, une reprise
après interruption ou une reprise système réessaie plus tard (voir « Tunnels et
protection Android ») ; la tuile s'arrête sur le code de l'échec. Un `429` finit en
`openvpn_renewal_rate_limited` (voir ci-dessous). Un `401` qu'une rotation de la
session explique (voir « Sessions renouvelables ») est renvoyé une fois, avec l'accès qu'elle laisse. L'identité
active et le CSR en attente sont
conservés ; une connexion lancée dans l'application renouvelle alors avec le
traitement d'erreurs du compte. Seuls un motif fixe ou le statut HTTP sont
journalisés, jamais le corps, l'URL ni le jeton. Après un renouvellement
réussi, l'état de reprise et le profil de la tuile sont réécrits pour la
nouvelle identité et le réseau de l'activation, sans rendre la reprise sur
échec déjà consommée. L'identité renouvelée est active avant le démarrage de
Core, enregistrée dans la même écriture que ce que devient la tuile et, pendant
une reconnexion, que l'état de reprise prêt de ce tunnel : si l'app est tuée
avant la preuve, sa relance reconnaît la nouvelle identité. Si le
stockage la refuse, l'ancienne identité et la tuile restent telles quelles. Si
ce démarrage reste sans réponse, la tentative suivante de la même
reprise, locale, prouve cette identité et réécrit l'état et la tuile pour elle.
Il en va de même si la session renouvelée se perd avant que sa preuve soit
écrite, et si une connexion refusée fait repartir la reprise entre-temps.

Création et renouvellement sont limités par l'API à six essais par heure et
par appareil, dans une heure fixe (UTC) ; un rejeu exact qui retrouve le
profil enregistré n'est pas compté. Au-delà, le `429 rate_limited` donne en
`Retry-After` les secondes jusqu'à la fin de l'heure. Le pont garde cette
échéance pour l'appareil (`OpenVpnRequestGate`, en mémoire, sur une horloge
monotone qui compte la veille profonde) :
rien n'est envoyé avant, ni par Flutter, ni par la tuile, une reprise ou la
relance du VPN permanent. Flutter lit le délai restant dans
`getOpenVpnCertificateStatus` (`retry_after_seconds`) avant toute création ou
tout renouvellement, et donne au pont celui d'un `429` reçu
(`deferOpenVpnProfileRequests`). L'app affiche alors « Trop de tentatives »
et « Réessayez dans X minutes », sans rien envoyer. Un renouvellement natif refusé
ainsi par un clic sur la tuile finit en `openvpn_renewal_rate_limited` et ouvre
l'app ; l'état d'erreur publié porte l'échéance (`retry_at`, en millisecondes) pour le
même message. Une reprise après interruption ou une reprise système attend
cette échéance (TUN gardé, ou état restant réservé), puis renouvelle. L'échéance est
perdue à la mort du processus : la requête suivante reçoit alors du serveur le
délai restant. Un `409 openvpn_renewal_expired` reçu par Flutter, à une
création comme à un renouvellement, est traité comme dans le pont : nouvelle
clé (`getOrCreateOpenVpnCsr` avec `replace_pending`), un seul renouvellement
aussitôt, puis connexion avec la nouvelle génération.

Un tunnel resté connecté n'est pas interrompu pour renouveler : le serveur
révoque l'ancien certificat à chaque renouvellement. Il l'est à sa prochaine
reconnexion. S'il reste connecté jusqu'à l'échéance, le serveur refuse le
certificat à la renégociation TLS suivante (`tls_certificate_expired`) : le
certificat étant alors à échéance ici, ce refus vaut une interruption, que la
reprise répare en renouvelant, TUN gardé. Il en va de même pour tout refus du
certificat ou de l'authentification par le serveur quand le certificat est à
échéance, et quand Android a perdu la clé sous le tunnel. Le même refus d'un
certificat que l'appareil tient pour valide reste définitif. Une signature ou une lecture du
certificat que le Keystore refuse un instant à la renégociation TLS est
redemandée deux fois en 250 ms ; s'il échoue encore, la session se termine par
une interruption (`secure_storage_read_failed`), que la reprise répare. Les
options de connexion n'affichent ni l'échéance du certificat
ni action de renouvellement : rien n'est demandé à l'utilisateur. Le
contrôleur garde un renouvellement explicite (`renewOpenVpnProfile`), qu'aucun
écran n'appelle : avant d'arrêter le tunnel, il relit la liste des appareils
pour connaître l'emplacement de l'appareil actuel. Si le lieu reste inconnu
ou si le catalogue y exclut OpenVPN, le renouvellement est suspendu. Si la
liste est injoignable et qu'aucun tunnel n'est actif, la demande reste en
attente dans le pont et la prochaine connexion renouvelle. Sinon, il
renouvelle le certificat et reconnecte OpenVPN en transmettant au pont le
lieu confirmé, même si la préférence mémorisée désigne un autre lieu.

### Erreurs et reprises

| Code ou situation | Réaction du client |
| --- | --- |
| `401 unauthorized` sur le contrôle du compte | Session renouvelable : un seul renouvellement forcé puis une seule reprise de l'appel ; un refus du renouvellement termine la session. Session classique ou refus : termine la session et le tunnel concerné, puis demande une reconnexion. |
| `403 email_verification_required` | Affiche l'encadré « Confirmez votre adresse e-mail » et son bouton de renvoi, avec le délai de renvoi applicable. Après une connexion par e-mail, cet encadré s'affiche déjà quand le profil (`GET /v1/me`) porte `email_verified: false` pour un compte inscrit. Il reste affiché tant que le profil le dit, même si le VPN est permis (invité devenu compte personnel). Tant qu'il l'est, le profil est relu au retour dans l'app, et avant une connexion que ce profil refuserait ; si cette lecture échoue, l'app montre cette erreur. Un rappel qui ne peut pas être enregistré n'empêche ni l'ouverture ou la restauration du compte, ni une connexion VPN. |
| `device_identity_revoked`, `openvpn_profile_revoked` | Invalide l'identité concernée et exige une action explicite. |
| `device_limit`, `account_login_required`, ou `404` à l'inscription, pour une session sans compte | Voir [Appareil d’une session sans compte](GUEST_ACCOUNTS.md#appareil-dune-session-sans-compte). |
| `openvpn_profile_exists` | Réutilise l'état local idempotent ; ne régénère pas une clé par défaut. |
| `409 openvpn_renewal_expired` | Le certificat obtenu par ce CSR a expiré : nouvelle clé et nouveau CSR, puis un seul renouvellement aussitôt, y compris après une création. |
| `503 openvpn_signer_invalid_response`, ou `404` à un renouvellement OpenVPN | Si la liste des appareils ne montre plus de profil OpenVPN, les clés locales sont celles d'un profil révoqué : elles sont effacées et un profil est créé une fois avec des clés neuves. Sinon, affiche le refus. |
| `429 rate_limited` sur une création ou un renouvellement OpenVPN | Affiche le délai de `Retry-After` (« Réessayez dans X minutes ») ; le pont garde l'échéance de l'appareil et rien n'est envoyé avant, par l'app ou sans elle. |
| `429 rate_limited` sans `Retry-After` | Le serveur limite un appareil ou un changement de serveur pour une minute : « Réessayez dans quelques instants ». Il limite aussi pour une minute la vérification d'un reçu Google Play sans compte, par une restauration ou au début d'un achat : l'app dit le service temporairement indisponible. Il limite la connexion à un compte, l'inscription, la réinitialisation, l'e-mail à confirmer et la création d'un invité ou de son compte de 15 minutes à une heure : l'app annonce alors une attente qui peut durer une heure. |
| `openvpn_operation_pending` | Au renouvellement, Flutter et le pont gardent le même CSR et renvoient la demande deux fois au plus si l’API indique un délai de cinq secondes au plus. Sans délai, ils s’arrêtent dès le premier refus. Au-delà de cinq secondes, le pont conserve l’échéance de l’appareil. Les autres opérations gardent une pause par défaut de deux secondes. |
| `account_changed_concurrently` | Renvoie la même demande, deux fois au plus, puis invite à réessayer. La préparation en arrière-plan est replanifiée. |
| `location_migration_pending` | Garde une attente contrôlée et l'opération en cours, sans multiplier les activations. Pour un renouvellement fait par le pont, c'est un refus définitif (`openvpn_renewal_required`). |
| `location_migration_blocked`, `target_ca_mismatch` | Départ sans migration si le certificat local est inutilisable ou si l'autorité diffère ; sinon conserve l'état et indique l'intervention nécessaire. |
| `location_migration_conflict` | Actualise les appareils avant un nouvel essai contrôlé. |
| `target_unavailable`, `node_unavailable`, `openvpn_signer_unavailable` | Affiche l'indisponibilité et respecte les délais applicables sans recréer l'appareil. `target_unavailable` sur une migration est d'abord renvoyé, puis mène au départ sans migration. |
| `stealth_entries_unavailable` | Furtif exige des accès valables pour le profil WireGuard actif du nœud sélectionné. S’ils manquent, la tentative échoue, y compris sans API. Le choix reste Furtif. Automatique peut essayer ses étapes directes sans ces accès. |

Le `Retry-After` d'une erreur accepte des secondes ou une HTTP-date (mesurée
depuis l'en-tête `Date`, sinon l'horloge locale) ; une valeur supérieure à
24 h est ramenée à 24 h au lieu d'être perdue, et des en-têtes répétés gardent
le délai lisible le plus long. Une valeur illisible, ou une date qui n'existe
pas (31 février), est ignorée au profit du délai du corps JSON. Un délai
exact sous forme d'HTTP-date suppose l'en-tête `Date` : sans lui, une horloge
d'appareil en avance sur le serveur raccourcit le délai, et une date passée
vaut 0 (réessai immédiat), comme `Retry-After: 0`. Une date JSON qui n'existe
pas rend la réponse invalide au lieu d'être décalée.

Les messages sont des identifiants traduits au moment de l'affichage, avec des
paramètres sûrs. Un changement de langue actualise les notices déjà visibles.
Un code inconnu utilise un repli traduit ; les corps API et les textes libres
du moteur ne sont pas affichés.

## Tunnels et protection Android

Les commandes de tunnel sont sérialisées : arrêt confirmé, préparation,
autorisation Android, démarrage, puis preuve native. WireGuard et AmneziaWG
requièrent une poignée de main après démarrage. OpenVPN requiert
l’événement Core `CONNECTED`.
Un arrêt expiré interdit le lancement d'un deuxième tunnel. L'état porte alors le
code de cet arrêt, la notification dit l'interruption, et un nouvel arrêt reste
possible.

Le fil principal reçoit les commandes, les rappels d'Android et les clics de la
tuile : il n'attend jamais une écriture du stockage chiffré. `SessionLifecycle`
sépare pour cela deux verrous. Celui du stockage ordonne les écritures d'une
session et l'effacement à sa fin ; celui de la publication, court, ordonne ce que
le pont affiche et la fin d'une session. La fiche de reprise d'un tunnel prouvé
s'écrit avant l'affichage de « connecté » ; si un arrêt, une fin de session ou la
perte de l'hôte passe entre les deux, rien n'est affiché et la fiche revient à ce
qu'elle était. Le certificat et les signatures que Core demande sont lus et
calculés hors du verrou des événements du moteur, que ce fil prend aussi : la
réponse est rejetée si la session a été interrompue ou a pris fin entre-temps.
L'échec d'identité que Core signale alors pour une session interrompue ne vient
que de ce refus : il ne termine pas sa reprise.

Une demande d'autorisation VPN appartient à l'activité et à la commande qui l'ont
faite. Un arrêt ou une fin de session reçus ensuite la retirent, avant sa boîte de
dialogue comme derrière elle ; une activité remplacée n'ouvre pas la sienne sur la
suivante. Chaque boîte a son propre code de requête : la réponse d'une demande
retirée n'en termine aucune autre.

Avec l'AAR local approuvé, `GoBackend$VpnService` est l'unique `VpnService`
partagé entre les trois protocoles. Le contrôleur décide de la restauration
locale et de la libération du service. Le démarrage WireGuard protège les
sockets avant d'ajouter les pairs ; le détail des patches est dans
[NATIVE_DEPENDENCIES.md](NATIVE_DEPENDENCIES.md).

`SharedVpnHost` démarre et arrête ce service sur le fil principal, où ses
`onCreate()` et `onDestroy()` s'exécutent d'un bloc : publié juste avant
`startForeground()`, un hôte arrêté entre les deux fait tuer l'application par
Android 8 à 11, et un démarrage tombé au milieu de `onDestroy()` ne démarre rien.
Un arrêt attend la fin de `onDestroy()` ; un passage au fil principal expiré est
annulé, il ne démarre ni n'arrête plus rien ensuite. Le moteur WireGuard ne laisse
que 2 s à un service qui se crée : le contrôleur le fait donc démarrer et l'attend
juste avant lui, 5 s au plus, une fois passé tout ce qui peut encore refuser la
connexion (identité, port local, moteur Furtif) : un tel refus ne laisse aucun
service. Un service qui n'est toujours pas là donne `vpn_host_unavailable`, pas un
échec du moteur (`wireguard_start_failed`).

Le tunnel peut rester actif en arrière-plan. Le VPN permanent et le blocage
des connexions sans VPN sont deux réglages Android distincts que l'utilisateur
active dans les paramètres système. Une notification persistante ne prouve pas
que le blocage est activé. Si le VPN permanent empêche un arrêt applicatif,
l'interface et la tuile orientent vers les réglages Android. C'est aussi le cas
sur Android 8 et 9, où ce réglage ne peut pas être lu. Le pont note alors le
tunnel concerné, le temps de ce passage par les réglages, quel que soit le
bouton de l'app ou la tuile qui les a ouverts : la note est levée dès que l'app
revient à l'écran, et au plus tard après cinq minutes (un passage ouvert par la
tuile peut finir sur l'écran d'accueil), ou après une minute quand rien ne dit si
les réglages se sont ouverts (tuile touchée pendant le démarrage de l'appareil,
Android 14 et plus). Des réglages qui n'ont pas pu s'ouvrir ne notent rien. Pendant ce passage, sa révocation, la destruction de l'hôte et
la fin que le moteur en signale (tunnel WireGuard tombé, interruption OpenVPN
`tun_permission_revoked`) sont l'arrêt demandé : l'état finit « Déconnecté »,
sans code d'erreur, sans reprise, et rien n'est restauré ensuite. Les autres
pannes OpenVPN de ce tunnel gardent leur reprise. Sans ce passage par les
réglages, ou après lui, une révocation reste signalée
(`tun_permission_revoked`).

L'app ne décide elle-même que l'arrêt d'un tunnel connecté, d'après les
réponses d'Android que le pont publie pour le VPN qu'il a établi : VPN
permanent actif ou inconnu, les réglages ; inactif, l'arrêt dans l'app. Pour
tout autre état, elle confie la décision au pont (`disconnectByUser`). Ce
qu'une reprise système affiche sans tunnel s'arrête dans l'app (voir plus
bas). Le reste suit la réponse directe d'Android pour le service, pas l'état
publié : c'est le cas d'une erreur qui a pu garder un moteur (arrêt non
confirmé) et d'une reprise de tunnel. Leur VPN n'est plus forcément tenu pour
établi (interface peut-être partie, copie de l'interface OpenVPN absente), et
l'état publié dit alors le VPN permanent « inconnu » sur Android 12 et plus :
l'app, qui lisait cet « inconnu », envoyait l'arrêt dans les réglages d'Android
même sans VPN permanent, au lieu de réessayer l'arrêt (septième relecture,
27/11/2026). Android répond « inactif » : le pont arrête, ou réessaie l'arrêt,
dans l'app ; « actif », ou rien (Android 8 et 9) : les réglages. Dès le premier
appui, les appuis suivants partagent la lecture du VPN permanent et la commande
d'arrêt, y compris si les réglages ne peuvent pas s'ouvrir. Après la réponse,
l'utilisateur peut renouveler un arrêt qui a échoué.

Certains appareils n'ont pas ces réglages (Google TV 16, par exemple) : leur
ouverture échoue. Sur Android 8 et 9, où l'arrêt d'un tunnel connecté passe
par eux, l'app ne pouvait alors plus arrêter le VPN : sur Android 9, réglages
VPN désactivés pour simuler un téléviseur qui n'en a pas, « Se déconnecter »
d'un tunnel WireGuard connecté n'ouvrait rien et ne l'arrêtait pas ; l'app
restait « Connecté » sous la phrase qui renvoie à ces réglages, le trafic
passait toujours par le tunnel, et un second appui faisait de même (campagne VM
du 11/12/2026). Quand les réglages ne s'ouvrent pas, l'arrêt se fait désormais
dans l'app, par le chemin ordinaire d'un arrêt sans VPN permanent : l'app, dont
l'ouverture a échoué, demande l'arrêt au pont (`disconnectByUser`) ; le pont
essaie à son tour les réglages et, faute de pouvoir les ouvrir, arrête le
tunnel dans l'app au lieu de répondre `vpn_settings_unavailable`. Seul
`openVpnSettings` répond encore cette erreur, que l'app ne montre pas. Il en
va de même pour les arrêts que le pont décide seul (« Annuler » d'une reprise
de tunnel, « Se déconnecter » d'une erreur dont le service reste). L'état finit
« Déconnecté », sans code d'erreur, rien n'est restauré ensuite, et la demande
d'avis suit la règle d'un arrêt dans l'app. Un second appui pendant cet arrêt
n'en lance pas un autre. Après un premier échec d'ouverture, la phrase qui
renvoie aux réglages (jamais affichée sur un téléviseur) disparaît jusqu'à la
destruction de `MainActivity` : le moteur Flutter, détruit avec elle (touche
Retour sur l'accueil de l'app, par exemple), oublie cet échec même quand le
service VPN garde le processus, et l'app rouverte affiche de nouveau la phrase
jusqu'au prochain échec. Sur Android 10 et plus, l'arrêt du service suit la
règle de tout arrêt dans l'app : il s'arrête, sauf si Android le dit VPN
permanent. « Annuler » suit la même règle, comme tout arrêt interne qu'aucun
tunnel ne suit (appareil retiré, changement refusé par le serveur) : seule une
demande de l'app encore en cours garde le service, pour son prochain tunnel.

Limites connues de ce cas. Sous Android 10, l'app n'arrête jamais le service
(le VPN permanent ne s'y lit pas) : il reste au premier plan, et sa
notification dit « Action requise dans les réglages Android », réglages
absents sur ces appareils (texte inchangé, aucune nouvelle traduction). Le clic
de la tuile qui envoie l'arrêt dans des réglages qui ne s'ouvrent pas ne fait
toujours que la rafraîchir, tunnel maintenu : il y faudrait un autre chemin
d'arrêt du pont pour la tuile, et aucun cas n'a été observé (la campagne
passait par l'app). Si FuzeVPN est malgré tout le VPN permanent d'un tel
appareil (réglage posé sans ces réglages, par une gestion d'appareil par
exemple), « Se déconnecter » arrête quand même le tunnel dans l'app, et le pont
ne restaure rien de lui-même. Sous Android 10, le service reste ; sur Android
10 et plus, il s'arrête aussi : le pont ne lit la réponse d'Android qu'une fois
l'interface fermée, et Android répond alors « inactif » même au VPN permanent
(toujours pour une reprise OpenVPN dont le VPN n'est plus établi, d'ordinaire
aussi pour un tunnel connecté, dont l'interface est fermée avant cette
lecture). Un démarrage ultérieur par Android (au redémarrage de l'appareil, par
exemple) ne trouve aucun état prêt : il finit en erreur, service gardé, avec
« Se déconnecter », comme après tout arrêt explicite. Avec le blocage
d'Android, le trafic reste bloqué sans tunnel jusqu'à une nouvelle connexion.

L'arrêt demandé par l'utilisateur (dans l'app, par la tuile ou dans les réglages
VPN d'Android) ne dépend pas du stockage, et ne l'attend pas : l'état de reprise est
marqué inutilisable avant l'arrêt, en un seul essai. S'il est refusé (Keystore en
échec, téléphone plein), le tunnel s'arrête d'abord ; le pont redemande ensuite, avec
la patience de tout accès au stockage, puis supprime cet état s'il ne peut toujours
pas l'écrire. S'il ne peut faire ni l'un ni l'autre, il affiche l'erreur
(`secure_storage_write_failed`) sans tunnel. L'état reste alors sur le disque : il n'arme aucune reprise dans ce
processus, mais un démarrage ultérieur par Android peut le reprendre. L'arrêt qui
précède un changement de tunnel garde l'ordre inverse : refusé par le stockage, il
laisse un tunnel connecté en place, protection comprise ; un tunnel OpenVPN en
reprise se termine, faute de reprise pour le rétablir.

L'app relit l'état une fois l'arrêt confirmé. Si cette seule relecture échoue ou se
tait, elle garde le dernier état publié par le pont, sans avis. Si le pont n'a rien
publié depuis la demande (il a ouvert les réglages d'Android), l'état d'avant reste
affiché, jamais « Déconnecté ».

Pendant son démarrage, SystemUI peut créer plusieurs fois la même tuile et laisser
les premières derrière elle. Il lie lui-même la première, et le service de la tuile
garde le jeton de sa première liaison : tant que cette instance vit, elle dessine sur
la tuile abandonnée. SystemUI la libère 30 secondes après son dernier usage, sauf si
une demande de l'app y attache aussi la tuile visible : celle-ci restait alors sur un
ancien état et n'ouvrait plus rien (VM Android 15 du 23/12/2026, 3 démarrages sur 5 avec
le VPN permanent). Trois règles l'évitent :

- aucune demande pendant les 90 premières secondes de l'appareil, ni pendant les 60
  premières d'un processus de l'app né dans ses trois premières minutes, sauf si l'utilisateur a affiché l'app
  ou touché la tuile : SystemUI est alors prêt ;
- aucune demande non plus tant que vit une instance née pendant ce délai (au plus 60
  secondes de plus) : une fois écoutée, elle dessine seule chaque changement d'état,
  ce qui suffit si sa tuile est la bonne ;
- à la fin de cette instance, une demande : la nouvelle dessine sur la tuile visible.

Écran déverrouillé, un appui ne passe pas par `unlockAndRun`, qui répond par la tuile de la
première liaison et se perdait donc avec elle. Un appui dans la première minute connecte ou
arrête donc le VPN, mais la tuile peut n'en montrer le résultat qu'environ 30 secondes après la fermeture du volet :
un second appui, entre-temps, arrête le VPN qu'elle dit encore « Prêt » à connecter. Avec le
VPN permanent, elle peut dire « Prêt » pendant l'attente alors que le VPN est connecté ;
depuis Android 14, une tuile abandonnée n'ouvre ni l'app ni les réglages, et sans erreur.
Écran verrouillé, la tuile retient dès l’appui l’action et l’identité de la connexion.
Elle attend ensuite `unlockAndRun`, qui peut encore perdre l’appui pendant ce court moment.
Si le tunnel a disparu ou a été remplacé, la tuile abandonne l’arrêt. Une reprise du VPN
par Android garde l’arrêt demandé jusqu’au bout, même si elle passe à un autre essai ou
aboutit entre-temps ; une commande de l’app, elle, l’annule. Si une reprise
a connecté le VPN, elle abandonne le démarrage. La notification, elle, est toujours à
jour. Ce délai est du temps d'éveil : si l'appareil dort entre-temps, la tuile se
met à jour plus tard.

Jusqu'à Android 14, une mise à jour de l'app peut aussi faire perdre la tuile. Si elle a
servi dans les 30 secondes d'avant, SystemUI la lie de nouveau une seconde après l'arrêt
de l'ancienne version. Cette tentative échoue si l'app est encore gelée par la mise à
jour, ou reste sans réponse si la fin de la mise à jour arrête le processus qu'elle a
lancé. SystemUI n'essaie plus : la tuile ne change plus et ses appuis n'arrivent pas,
tant qu'il n'a pas libéré cette liaison, 30 secondes après son dernier usage. Une
demande de l'app faite avant la retenait : la tuile disait « Connecté » sans VPN, sans
fin (VM Android 14 des 25 et 26/12/2026). Sur Android 10 à 14, un processus lancé dans
la minute qui suit une mise à jour ne demande donc rien pendant 35 secondes après
l'arrêt du précédent, ou pendant 5 secondes si cet arrêt date de moins d'une seconde,
SystemUI n'ayant alors encore rien tenté. Android 10 ne dit pas quand ce précédent s'est
arrêté : l'attente y finit au plus tard 41 secondes après la mise à jour. Dès que
SystemUI lie la tuile, la demande part. SystemUI compte ses 30 secondes en temps
d'éveil, et l'attente aussi. Une tâche réveille le processus à la fin de l'attente, car
Android gèle vite une app sans tunnel ; s'il reste plus d'une seconde, l'appareil ayant
dormi, une autre la suit, une minute plus tard au moins. Un processus lancé avant la fin
reprend ce qui restait au précédent.

Un appui fait sur une liaison perdue n'est pas oublié : SystemUI le garde et le remet
avec la liaison suivante, celle que l'app demande à la fin de l'attente. Il reconnectait
donc le VPN jusqu'à 35 secondes plus tard, même après « Se déconnecter », et bien plus
tard si cette demande arrivait trop tôt : SystemUI ne l'oublie jamais. Quand une demande
de l'app faite après une attente, la première ou une autre, ramène la tuile, un appui
remis dans la seconde qui suit le début de son écoute est donc ignoré, et la tuile se
redessine. Un appui de l'instant, lui, lie la tuile sans aucune demande, et compte :
pendant l'attente comme après. L'app lui laisse le temps d'arriver le premier : réveillée
en retard d'un gel par Android, elle attend encore une seconde avant sa demande, et un
processus lancé alors que le précédent attendait aussi ; la tâche, elle, demande aussitôt.
Deux limites, rares : un appui de l'instant fait dans la seconde même de cette demande est
ignoré, et il faut toucher de nouveau ; si l'app a été arrêtée après une demande faite
trop tôt, la suivante ne sait plus qu'un ancien appui peut revenir.

Depuis Android 15, SystemUI lie de nouveau la tuile seul. Limites : l'app ne sait pas si
SystemUI tenait la tuile, et attend donc même quand il ne la tenait pas ; pendant
l'attente, la tuile garde son ancien état ; un appui sur une liaison perdue peut la
prolonger, si le volet est encore ouvert quand SystemUI l'aurait libérée : la demande
arrive alors trop tôt. Une demande de l'app, ou un appui, encore sans réponse quand la
mise à jour arrête l'app retient aussi cette liaison (provoqué sur VM Android 14 le
26/12/2026). Ouvrir puis fermer le volet libère alors la liaison : la tuile est juste au
premier changement d'état ou au premier appui fait au moins 30 secondes après. Mais la
demande de l'app retient la liaison perdue si elle arrive dans ces 30 secondes, et il faut
refermer le volet une fois de plus. C'est fréquent : Android gèle l'app avant la fin de
l'attente, et la tâche qui la réveille n'a pas d'heure limite. Mesuré sur VM Android 14 du
26 au 28/12/2026, volet ouvert juste avant la mise à jour : 9 appuis perdus sur 41 mises à
jour ; une fermeture a suffi 5 fois sur 9, et une seconde les 2 fois où elle a été
essayée, l'app s'étant réveillée environ 20 secondes après la première. Il en va de même
d'une tuile déjà figée avant la mise à jour, par une version plus ancienne (VM Android 11
du 26/12/2026).
Android 8 et 9, où une mise à jour laisse le VPN coupé, n'ont pas cette attente, qui y
montrerait « Connecté » tout du long : la tuile peut y rester figée.

SystemUI enregistre l'état d'une tuile active et le montre au démarrage suivant,
avant tout processus de l'app. Un appareil éteint pendant une connexion affichait
donc « Connecté » sans aucun VPN (VM Android 15 du 23/12/2026 ; le code de la 1.4.0
avait le même défaut). À l'annonce de l'extinction (`ACTION_SHUTDOWN`), l'app dessine la
tuile sans tunnel, prête à connecter, et ne répond à Android qu'une seconde après, le
temps que SystemUI l'enregistre (cinq secondes au plus ; une seule si ce processus n'a
pas dessiné la tuile ou si elle a été retirée). Android sert d'abord ses propres
récepteurs (priorité 1000, réservée au système) et s'arrête au bout de 10 secondes : un
appareil éteint alors qu'il est encore occupé par son démarrage peut s'arrêter sans
avoir prévenu l'app (VM Android 14 et 17 du 23/12/2026, 4 extinctions sur 23, toutes
moins de deux minutes après le démarrage). Dans ce cas, comme après un arrêt brutal, la
tuile est redessinée une fois au démarrage du processus de l'app, avec la même attente
(VM Android 14, 15 et 17 : ancien état jusqu'à 90 secondes, ou une minute après le
démarrage de ce processus sur une VM lente, puis « Prêt » sans ouvrir l'app) ; si Android
gèle ce processus entre-temps, elle garde son ancien état jusqu'à la prochaine ouverture
de l'app. Android refuse les demandes d'un utilisateur qui n'est pas
à l'écran : sa tuile garde elle aussi l'ancien état.

Sans tunnel, la tuile n'affiche « Prêt » qu'après avoir lu dans le stockage
chiffré ce que son appui y lirait. Une lecture refusée un instant par Android
Keystore ne dit rien du profil : la tuile garde ce qu'elle montre, et le pont
relit après 150 ms, 350 ms puis 1 s (une seule fois quand l'appareil s'éteint). Un
tunnel terminé ne reste pourtant pas affiché pendant ces pauses : une tuile encore
active dit aussitôt le VPN interrompu, ou « Opération VPN en cours… » après un arrêt.
Si la panne dure, la tuile invite à ouvrir l'application, ou dit le VPN interrompu
après une erreur du tunnel. Rien d'autre ne la redessinerait : une nouvelle lecture
est donc demandée 5 secondes plus tard, puis de moins en moins souvent, jusqu'à une
fois toutes les vingt minutes environ. L'appui, lui, lit et écrit avec la patience de
tout accès au stockage ([Stockage et confidentialité](#stockage-et-confidentialité)).

La tuile reste cliquable (active) pendant une reprise de tunnel, WireGuard
comme OpenVPN (« Reconnexion… »), et pendant ce qu'une reprise système affiche
sans tunnel entre ses essais (son attente d'un réseau, sa pause) : son clic
décide comme « Annuler » dans l'app. Pendant une reprise OpenVPN, VPN permanent
de FuzeVPN actif ou inconnu, les réglages VPN d'Android s'ouvrent et la reprise
continue ; sinon la reprise s'arrête dans l'app. La tuile d'une reprise OpenVPN
était grisée (`STATE_UNAVAILABLE`) : SystemUI ne transmettait aucun clic, et
avec FuzeVPN en VPN permanent elle ne pouvait pas ouvrir les réglages (campagne
VM du 28/11/2026, E3). Sans VPN permanent, elle laissait la reprise ; une tuile
active qui ne fait rien tromperait, elle l'arrête donc comme « Annuler ». Le
clic sur ce qu'affiche une reprise système termine cette reprise dans l'app.
La poignée de main d'une connexion (explicite, de la tuile, essai d'une reprise
système) garde sa tuile grisée, comme avant. Sous Android 10, une tuile n'a pas
de sous-titre : active et seulement « FuzeVPN », l'attente ou la pause d'une
reprise système, sans aucun tunnel, se rendait exactement comme un tunnel
connecté. Une tuile active autre que celle d'un tunnel connecté (reprise de
tunnel, attente ou pause d'une reprise système) y porte donc le détail dans son
libellé (« En attente de réseau · WireGuard », « Reconnexion… · OpenVPN ») ; le
tunnel connecté garde « FuzeVPN », et rien ne change à partir d'Android 10, où
le sous-titre le dit (relecture d'E1-E3, 28/11/2026). Un clic d'arrêt reste un
arrêt : la tuile transmet au pont l'intention qu'elle a décidée sur l'état lu
(tunnel connecté, reprise), et si ce tunnel s'est terminé pour de bon entre-temps
(fin définitive d'une reprise, révocation), le pont ne connecte rien au lieu de
recalculer une connexion depuis le profil de la tuile (même relecture).

Une erreur publiée pendant qu'un service VPN de l'app tourne sans tunnel de
l'app le dit (`host_without_tunnel`) : le service que garde, pour le VPN
permanent d'Android, une reprise qui échoue pour de bon (démarrage par Android
sans état prêt, par exemple après un arrêt explicite puis un redémarrage), ou
celui qu'a démarré le moteur d'une connexion explicite. L'app n'offrait que
« Se connecter » sous « Connexion indisponible », et rien dans l'app n'arrêtait
ce service (campagne VM du 28/11/2026, E2). Elle offre aussi « Se déconnecter »
(accueil ; page de démarrage ; page de restauration du compte, qui est aussi
l'écran d'un démarrage hors ligne ; page d'accueil sans compte, après une
déconnexion du compte puis un redémarrage). Ce bouton s'ajoute à
« Se connecter » et ne le remplace jamais : après un échec, la page de
restauration propose toujours le profil préparé, seul moyen de se connecter
quand l'API est injoignable. Tant que le VPN d'un démarrage demandé là n'est pas
établi, il l'annule dans l'app, comme « Annuler » sur la carte de connexion :
Android ne dit encore rien du VPN permanent, et ses réglages n'ont rien à
arrêter. Le pont décide cet arrêt comme tout arrêt
d'une erreur : dans l'app sur Android 10 et plus, dans les réglages VPN d'Android sur 8 et 9. Sur Android 10
et plus, c'est aussi le cas de l'erreur ordinaire d'une connexion explicite
après le démarrage de son moteur (poignée de main WireGuard absente, OpenVPN
sans réponse, TLS ou authentification refusés) : son service reste, et
« Se déconnecter » l'arrête. Sous Android 10, l'app n'arrête aucun service et
les réglages n'arrêtent qu'un VPN établi : seule l'erreur d'une reprise système
y porte le champ, jamais celle d'une connexion explicite, dont rien dans les
réglages ne pourrait arrêter le service, qui reste là jusqu'à la fin du
processus (relecture d'E1-E3, 28/11/2026). Une erreur qui ne laisse aucun
service de l'app garde son seul « Se connecter » (refus de l'API, identité
invalide avant tout moteur), et la page de restauration ne propose plus
« Se déconnecter » pour elle. Le pont lit le service au moment de chaque
publication et de chaque `getState` ; quand ce service disparaît sans tunnel ni
reprise (arrêté par Android, par exemple), l'erreur est publiée de nouveau sans
lui, avec la vue de la reprise qu'elle était. Désactiver le VPN permanent, ou le
confier à une autre app, ne l'arrête pas : Android ne révoque que le service
d'un VPN établi (`prepareInternal`), et celui-ci n'en a jamais établi ;
« Se déconnecter » reste donc, et l'arrête dans l'app sur Android 10 et plus.
Sur Android 8 et 9, les réglages ouverts par « Se déconnecter » ne l'arrêtent
pas non plus : on y gère le VPN permanent, et le service reste jusqu'à la fin
du processus (limite connue). Une erreur que l'app construit pour sa propre
étape ratée (un « Se connecter » qui échoue avant tout moteur) garde le service
que le pont disait gardé.

Une reprise OpenVPN dont le VPN n'est plus établi (sa copie de l'interface a
échoué, l'arrêt de Core n'est pas confirmé, ou l'échec d'un redémarrage a
libéré la copie) fait exception, pour « Annuler »
comme pour la tuile : Android y répond « inactif » sans le savoir, même à l'app
VPN permanent, et « Annuler » arrêtait alors dans l'app le VPN permanent de
FuzeVPN et son service, sans ouvrir les réglages. Le pont ne prend plus ce
« inactif » pour une réponse et décide d'après ce que l'app peut savoir : sur
Android 10 et 11, le réglage du VPN permanent (FuzeVPN, ou illisible : les
réglages ; aucune app ou une autre : l'arrêt dans l'app) ; sur Android 12 et
plus, le blocage lu (activé, pour quelque app que ce soit : les réglages, par
prudence, puisque le VPN de l'app était établi jusqu'à la reprise et qu'une
autre app VPN permanent l'en aurait empêchée), sinon la dernière réponse
qu'Android a donnée tant que le VPN de l'app était établi (« actif », ou jamais
lue : les réglages ; « inactif » : l'arrêt dans l'app). Les réglages ouverts, la
reprise continue avec son service ; l'arrêt dans l'app ne vise qu'un tunnel que
les réglages disent hors VPN permanent, dont le service peut alors s'arrêter.
Seule exception, un appareil dont les réglages VPN d'Android ne s'ouvrent pas :
l'arrêt s'y fait dans l'app même quand le VPN permanent est lu, et son service
s'arrête alors (voir plus haut).
L'annulation d'une connexion explicite, le tunnel connecté, une reprise qui
garde son interface et l'erreur d'un arrêt non confirmé suivent toujours la
réponse d'Android (seconde relecture de la septième, 28/11/2026).

Limites connues : quand l'interface d'un moteur gardé par un arrêt non confirmé
est déjà partie, Android répond « inactif » même si FuzeVPN est le VPN
permanent. « Se déconnecter » de cette erreur reste alors dans l'app (nouvel
essai d'arrêt, puis arrêt du service), comme avant le suivi du VPN établi. Le
cas est ancien et étroit (VPN permanent, arrêt du moteur expiré, interface
déjà partie) et il est laissé tel quel : l'app y a encore un moteur à arrêter,
ce que les réglages d'Android ne feraient pas, et l'état publié garde le
blocage que dit le réglage. Sur Android 12 et plus sans blocage, l'arrêt d'une
reprise OpenVPN dont le VPN n'est plus établi suit la dernière réponse
d'Android : un VPN permanent sans blocage choisi ou retiré dans les réglages
pendant la reprise est lu comme avant. Une fin que le pont n'apprend qu'après
coup n'est levée qu'alors : quand Core interrompt lui-même sa session (coupure
du transport, keepalive) sans copie de l'interface, il ferme le seul
descripteur, et l'« inactif » d'Android compte jusqu'au début de l'arrêt de ce
moteur par la reprise ; une relecture y dit « Protection système inactive » et
« Annuler » y arrête dans l'app le VPN permanent de FuzeVPN. Lever « établi »
dès l'échec signalé toucherait toute interruption OpenVPN sans copie, y compris
celles qui finissent en erreur sans reprise : ce n'est pas fait (troisième
relecture de la septième, 28/11/2026). De même, un arrêt non confirmé qui
libère lui-même la copie (l'arrêt du moteur interrompu par la reprise, ou celui
du démarrage raté d'un redémarrage) n'est levé qu'au retour de cet arrêt ou de
ce démarrage, comme l'interface qu'un redémarrage n'a pas pu copier et que Core
ferme à l'arrêt de son démarrage raté : le pont ne sait pas d'avance qu'un
arrêt ne sera pas confirmé.

Un seul VPN est actif à la fois sur Android. Quand le VPN d'une autre app prend
la place (campagne Android 17 du 20/11/2026), Android appelle `onRevoke()`,
puis `onDestroy()` du même hôte pendant l'arrêt lancé par la révocation. Le
pont traite cette perte une seule fois : l'état finit en
`tun_permission_revoked`, sans `vpn_host_destroyed`, qui part en rapport
automatique. Sous « Connexion indisponible », l'app indique qu'un autre VPN a
pris la place, ou que le VPN a été coupé dans les réglages d'Android, et
qu'« Se connecter » reprend la protection.

Pour les autres erreurs, l'état dit que le VPN n'est pas connecté et que le
trafic n'est pas protégé, avec un lien vers le guide de la protection Android
(pas sur un téléviseur : ce guide, écrit pour un téléphone, mène aux réglages
VPN d'Android, qu'aucun bouton dédié de l'app ne propose sur TV, pas même sur
la page d'une fin de session bloquée ; un arrêt demandé dans l'app
(« Se déconnecter », « Annuler » d'une reprise de tunnel) y est pourtant encore
envoyé sur Android 8 et 9, comme sur un téléphone, et se fait dans l'app quand
le téléviseur n'a pas ces réglages ; audit du 9/12/2026, B10, et campagne VM du
11/12/2026) ;
il garde le message général si Android bloque les connexions sans VPN, ou si un
arrêt non confirmé (du pont ou de l'app) a pu laisser le moteur actif. Si
le pont ne confirme pas la libération du tunnel, l’accueil et la restauration
conservent « Se déconnecter ». Après expiration du délai, l’arrêt reste indiqué
comme non confirmé même si l’avis est fermé. Seule la confirmation de la fin
du tunnel rend de nouveau disponible la commande de connexion. Si le pont
publie la fin avant de terminer le traitement de l’arrêt utilisateur, le délai
de réponse de 15 secondes ne rétablit pas un arrêt incertain. Un changement
de serveur attend en revanche la réussite de sa propre commande. Sans compte,
un arrêt incertain peut aussi être réessayé depuis la page de bienvenue.
Une erreur construite par l'app garde la dernière protection connue. La
notification d'une erreur dit « non connecté · trafic non protégé », dans les
mêmes cas seulement, et jamais tant qu'un tunnel ou son interface retenue reste
en place (une connexion refusée avant d'arrêter le tunnel précédent, faute de
consentement VPN par exemple) ; sinon, « interrompu ». Pendant une reprise, l'état et la notification
annoncent le blocage du trafic quand le moteur conserve l'interface du tunnel.
Pour OpenVPN, le pont transmet `openvpn_interface_held` et réévalue cette
information à chaque tentative. Sans copie du descripteur, Core peut laisser
le trafic passer hors du tunnel pendant son arrêt. Si Android ne signale pas
de blocage, l'accueil indique alors que le VPN ne protège pas le trafic.
Si le pont ne précise pas l'état de la copie, l'accueil décrit uniquement
la connexion en cours. Une reprise système n'a pas encore d'interface : sauf blocage par Android, son état
et sa notification disent que le trafic n'est pas protégé, avec le même lien.
C'est aussi le cas de la relance qui, après la mort du processus, attend le
réseau. Tant qu'une reprise système (cette relance, ou le démarrage du VPN
permanent par Android) attend un réseau, la notification et la tuile disent
« En attente de réseau · OpenVPN » (ou WireGuard), comme pendant la reprise
WireGuard, et l'état publié porte `resume_state` `waiting_network` (campagne VM
du 28/11/2026, E1). Avec blocage, c'est le texte de la notification, et rien
n'y dit « non protégé ». Sans blocage connu, l'attente devient le titre et le
texte garde « OpenVPN non connecté · trafic non protégé » : les deux restent
visibles dans la notification repliée sur toute version d'Android, sans nouvelle
chaîne, et l'avertissement reste à la place où la restauration le dit aussi,
avant chaque essai et pendant ses pauses. L'accueil de l'app suit le même
partage depuis l'audit du 9/12/2026 (B11 ; il disait « Reconnexion… ») : il
titre « En attente de réseau », avec en détail l'absence de réseau si Android
bloque le trafic, sinon « trafic non protégé » et le lien du guide. La page de
restauration du compte, affichée tant que le profil n'est pas chargé (un
démarrage hors ligne), dit toujours « Connexion en cours ». Limite connue,
ancienne : pendant la poignée de main d'un essai, sans blocage, la notification
du moteur dit « Connexion OpenVPN en cours » (ou WireGuard) sans cet
avertissement ; au retour du réseau, « non protégé » n'apparaît donc qu'un
instant avant elle (relecture d'E1-E3, 28/11/2026). Une pause entre deux
essais, réseau présent, n'est pas une attente : elle dit la restauration
(`restoring`, « Reconnexion… »). Un réseau perdu pendant
cette pause redevient une attente, dite dès qu'elle commence ; le réseau revenu,
la reprise dit de nouveau sa restauration avant son essai, puis « connecté ».
Les mots de la notification viennent de `VpnNotificationText`, que la suite
hôte du pont compile et rend. Sans langue choisie dans l'app, la notification et
la tuile suivent celle d'Android : `FuzeVpnApplication` signale au pont chaque
changement, même sans activité, et les deux sont redessinées. Android ne dit le blocage qu'au service d'un VPN établi ; avant, il
répond « inactif » sans le savoir, et le pont lit le réglage. Pour le pont, le
VPN d'un tunnel est établi à partir de son état connecté, et le reste pendant
une reprise qui garde son interface, jusqu'au début de son arrêt, à la perte de
son interface retenue ou de son service : jamais pendant la poignée de main
d'une connexion (explicite, de la tuile, essai d'une reprise système). Core
n'établit l'interface d'OpenVPN qu'une fois connecté, jusqu'à 30 s par essai,
avec de nouveaux essais. Une reprise OpenVPN dont la copie de l'interface a
échoué ne le garde pas, ni un redémarrage de reprise dont l'échec a libéré la
copie. Chaque fin que le pont décide est marquée avant qu'il arrête le moteur
qui tient l'interface, y compris l'arrêt, par une reprise, d'un Core qui tient
seul le descripteur (copie absente) ; une perte du service l'est dès qu'Android
la signale. Une réponse « inactif » d'Android ne compte que si
la même interface est restée établie pendant toute la lecture. Une lecture
commencée pendant la poignée de main ou terminée après le début de l'arrêt
écarte cette réponse. Une reprise OpenVPN qui conserve l'interface garde
le même marqueur. Si elle perd l'interface puis en établit une nouvelle,
le marqueur change même si la connexion garde son numéro. L'échantillon du
VPN permanent, pris toutes les deux secondes pendant la connexion, suit
la même règle. Les fins que
le pont n'apprend qu'après coup, ou dont un arrêt non confirmé libère lui-même
la copie, sont des limites connues (voir plus haut). Seul l'état
connecté du tunnel lui-même le pose, sous
le verrou du tunnel : une republication de cet état (la réponse à un refus des
notifications, lue sur le fil principal) ne le repose jamais, sans quoi un
arrêt commencé entre-temps retrouverait un VPN « établi » et son erreur
reprendrait l'« inactif » d'Android. Android 12 et plus
laissent toute app lire `always_on_vpn_lockdown` (mais pas `always_on_vpn_app`),
qu'Android écrit à 1 exactement quand le VPN permanent bloque le trafic sans
lui, quelle que soit l'app ; Android 8 à 11 laissent lire les deux, et seul le
blocage de l'app qu'ils nomment VPN permanent compte. L'état publié (`lockdown`)
porte ce blocage connu comme la notification : sans tunnel de l'app, l'app et la
notification disent la même chose, et ne disent « non protégé » que sans
blocage connu. Un réglage illisible compte comme sans blocage, par prudence.

La préparation d'une connexion depuis l'app (`prepareTunnelRequest`) annule une
reprise système en cours, mais laisse au tunnel actif sa reprise automatique et
son état de reprise : seule la commande qui l'arrête ou le remplace les retire.
Une demande abandonnée entre-temps (un renouvellement dépassé, par exemple)
laisse donc le tunnel protégé ; sans tunnel actif, la préparation invalide
l'état de reprise comme avant. Une connexion (depuis l'app ou la tuile) ne
retire l'état de reprise qu'après son dernier contrôle (consentement VPN
d'Android, arguments, tunnel d'un autre compte), juste avant d'arrêter le
tunnel en place : refusée avant, elle le laisse à ce tunnel, que la relance
après une mort du processus restaure encore (audit du 9/12/2026, B5). Limite
connue : la reprise automatique OpenVPN de ce tunnel est, elle, retirée dès la
réception de la commande ; après une connexion refusée, l'interruption suivante
signalée par Core n'est pas reprise et termine le tunnel
(`openvpn_recovery_exhausted`). Un tunnel déjà en cours de reprise à la
réception de cette connexion garde, lui, sa reprise : elle repart après le
refus, TUN gardé.

Si une autre app est le VPN permanent, Android refuse l'autorisation à FuzeVPN
sans rien demander, que cette app soit connectée ou non. Le pont, qui reçoit le
refus, en cherche la cause (`refusedForAnotherVpn`) : le VPN d'une autre app
couvre l'app (réseau par défaut en `TRANSPORT_VPN`, jamais pendant un tunnel de
l'app), ou le VPN permanent d'Android est une autre app, ce qu'Android 8 à 11
laissent lire. Il publie alors `vpn_permission_other_vpn` avant de répondre ;
le contrôleur lit cet état et reprend ce code, sans poser sa propre question
(`anotherVpnActive` ne regarde que le réseau, et ne sert plus qu'à SmartDNS).
Android 12 et plus ne disent pas quelle app est le VPN permanent : le refus y
reste `vpn_permission_denied` quand l'autre app n'est pas connectée, et son
texte dit quoi vérifier si aucune demande ne s'est affichée. Un refus revenu
très vite n'y prouve rien : l'utilisateur peut refuser aussi vite, et un
appareil lent tarder à fermer une demande qu'il n'affiche pas. L'app n'accuse
donc pas une autre app d'après ce délai. Les deux messages proposent d'ouvrir
les réglages VPN d'Android, sauf sur un téléviseur, qui n'en a pas. Ces deux
codes ne sont jamais envoyés en rapport automatique.

### Remplacement d'une interface VPN

Android laisse sortir des paquets hors du VPN chaque fois qu'une interface VPN en
remplace une autre, même quand la nouvelle est établie avant la fermeture de
l'ancienne : il retire les routes de l'une avant de poser celles de l'autre.
Mesures sur machine virtuelle, avec un trafic continu, en comptant les paquets
sortis par le réseau physique. Les durées dépendent de la charge et ne donnent
qu'un ordre de grandeur :

| Changement | Android | Fuite sans verrouillage | Durée (médiane, maximum) | Fuite avec « Bloquer les connexions sans VPN » |
| --- | --- | --- | --- | --- |
| Établir la même configuration, puis fermer l'ancienne aussitôt | 10 | 110 fois sur 110 | 53 ms, 85 ms | 104 fois sur 110, requêtes DNS seulement |
| La même chose | 14 | 110 fois sur 110 | 30 ms, 77 ms | 80 fois sur 110, requêtes DNS seulement |
| La même chose | 16 | 110 fois sur 110 | 404 ms, 2 s | 108 fois sur 110, requêtes DNS seulement |
| Établir la même configuration, puis fermer l'ancienne 300 ms après | 14 | 110 fois sur 110 | 224 ms, 1,1 s | non mesuré |
| Fermer l'ancienne, puis établir la nouvelle | 14 | 65 fois sur 65 | 2,5 s, 35 s | 98 fois sur 100, requêtes DNS seulement |
| Établir avec d'autres applications exclues, puis fermer l'ancienne | 14 | 61 fois sur 61 | 3,1 s, 16,7 s | non mesuré |
| Garder l'interface et n'en copier que le descripteur (`dup`) | 10, 14 et 16 | 0 fois sur 330 | aucune | 0 fois sur 330 |

Changer sur place les adresses d'une interface demande des méthodes qui ne sont pas
publiques : Android les refuse à une app qui vise le SDK 36. Un tunnel connecté garde donc son interface tant que rien n'oblige à
en changer :

- la reprise d'un tunnel WireGuard, AmneziaWG ou Furtif n'en établit jamais une
  autre. Seule l'adresse du pair change (voir « Reprise en Automatique » dans
  [Mode furtif et protocole Automatique](#mode-furtif-et-protocole-automatique)) ;
- la reprise OpenVPN réutilise l'interface en place, par une copie de son
  descripteur, quand le plan réseau est identique : adresses, routes, DNS, MTU et
  applications exclues ;
- le VPN permanent ne démarre rien quand un tunnel est déjà en place.

L'interface change, ou disparaît, dans les cas suivants, et du trafic peut alors
sortir hors du VPN :

- la reprise OpenVPN quand le serveur envoie un autre plan, par exemple une autre
  adresse après un renouvellement, ou quand Android ne donne plus l'interface en
  place comme celle du VPN. Android la remplace pendant « Reconnexion… ». Ce cas
  précis n'a pas été mesuré ; les applications exclues n'y changent pas, ce qui le
  rapproche des changements à même configuration. **Limite assumée :** le tunnel ne peut pas
  servir avec l'ancienne adresse, et la notification dit « trafic bloqué » pendant
  ce court passage. Si Android n'a pas pu copier le descripteur au démarrage du
  tunnel, l'interface disparaît dès l'arrêt du moteur : la notification ne parle
  alors plus de trafic bloqué ;
- « Reconnecter » après un changement d'applications exclues, un changement
  d'emplacement ou de protocole : l'ancien tunnel s'arrête avant que le nouveau
  démarre. L'état n'est plus « Connecté » pendant ce temps, qui dure autant que la
  connexion. Seul l'écran des exclusions l'annonce avant l'appui ;
- un arrêt demandé, une révocation, la fin de session, le retrait de l'appareil ou de
  ses clés, un moteur qui s'arrête de lui-même, un échec définitif de la reprise
  OpenVPN ou la mort du processus : il n'y a plus de VPN.

Avec « Bloquer les connexions sans VPN », Android retient alors le trafic, sauf des
requêtes DNS.

### Apps hors VPN (split tunneling)

« Options avancées » ouvre la liste des apps à garder hors du VPN : elles
passent par le réseau habituel, avec l'adresse IP réelle. L'app ne liste que
les apps qui ont une icône dans le lanceur : le manifeste déclare seulement
cette intention dans `<queries>`, jamais `QUERY_ALL_PACKAGES`. FuzeVPN
lui-même n'est jamais exclu ; quelques-unes de ses requêtes à son API passent
pourtant par le réseau physique, la fin de session par exemple.

Deux limites viennent d'Android. Un VPN ne couvre que le profil où il est
installé : les apps d'un profil professionnel, d'un espace privé ou d'un autre
utilisateur n'y passent pas, et ce profil a besoin de son propre VPN. L'écran le
dit. Et l'exclusion porte sur l'identifiant système (UID) : des paquets qui le
partagent, surtout des composants système, sortent ensemble du VPN alors qu'un
seul est coché. L'écran ne le montre pas.

La liste est enregistrée tout de suite, en noms de paquets, dans une
préférence chiffrée (`fuzevpn.preference.vpn.excluded_apps`). Le pont la lit à
chaque nouveau tunnel, qu'il vienne de l'app, de la tuile ou du VPN permanent,
et n'y exclut pas les apps désinstallées depuis : Android refuse d'établir un
VPN qui exclut un paquet inconnu.

Une lecture refusée un instant par Android Keystore est refaite après 150 ms,
350 ms puis 1 s. Cette première lecture précède l'arrêt du tunnel en place et la demande faite
à Android, qui coupe le VPN d'une autre app : ces pauses n'allongent jamais le temps
sans tunnel. La liste est ensuite relue une fois, sans pause, juste avant la création
de l'interface, pour prendre un choix fait entre-temps. Si cette relecture-là est
refusée, la première liste sert au tunnel, sans jamais être réenregistrée. Une liste
qui reste illisible n'empêche jamais une connexion : le tunnel démarre sans exclusion,
donc tout passe par le VPN, et la liste enregistrée n'est pas modifiée. L'état publie
alors une liste vide : l'écran montre l'écart avec la liste enregistrée et propose de
se reconnecter. Une liste dont le contenu est abîmé pour de bon n'exclut rien non plus.

Une app installée de nouveau sous le même nom ne doit pas hériter de
l'exclusion. Deux moments retirent donc une app de la liste enregistrée :
- le démarrage d'un tunnel demandé depuis l'app ou la tuile, si Android répond
  que le paquet n'existe plus. Une réponse impossible ne retire rien. Le
  démarrage par Android non plus, même annulé pendant la lecture de la liste : à
  l'allumage, un stockage amovible et ses apps peuvent manquer. Flutter relit
  la liste à chaque connexion établie, même après un démarrage raté qui n'a
  rien nommé : sinon il proposerait de se reconnecter pour rien, et le choix
  suivant y remettrait l'app ;
- le chargement des apps du lanceur par l'écran, pour celles qui n'y figurent
  plus (désinstallées, désactivées ou sans icône). Seul le dernier inventaire
  demandé compte, et il n'efface jamais un choix fait après sa demande.

Une app désinstallée puis réinstallée sans aucun de ces deux moments entre-temps
garde son exclusion. WireGuard reçoit la liste dans sa configuration
(`ExcludedApplications`), que `GoBackend` passe à
`VpnService.Builder.addDisallowedApplication` ; OpenVPN l'applique à chaque
`establish()`, et l'interface retenue pendant une reprise n'est réutilisée que
pour la même liste. Les reprises d'un tunnel gardent la liste de son
démarrage.

Android applique la liste à la création de l'interface VPN. L'état connecté
publie les exclusions transmises au moteur au démarrage (`excluded_apps`) et,
s'il y en a, les paquets introuvables alors (`skipped_exclusions`). En OpenVPN,
une app désinstallée entre cette vérification et la création de l'interface est
refusée par Android sans bloquer le tunnel : l'état la compte parmi les paquets
introuvables, et une interface retenue garde les exclusions acceptées à sa
création. En WireGuard, la même disparition fait échouer le démarrage : l'état
ne peut pas annoncer une exclusion que l'interface n'a pas. Les paquets
introuvables ne motivent pas de reconnexion tant que le lanceur ne les propose
pas de nouveau. La disparition d'une icône ne retire jamais un paquet de la
liste du tunnel en cours. Aucune de ces listes n'entre dans les diagnostics.

Les options avancées et l'écran des exclusions distinguent la connexion en
cours et les choix du prochain démarrage. Sans liste native connue, le résumé
ne garantit rien sur les exclusions. Quand le blocage Android est actif, il
concerne les paquets effectivement exclus. Le message qui désigne les cases
cochées ne s'affiche que si elles correspondent à la liste du tunnel connecté.
Sans ce tunnel, Android 12 et plus peuvent annoncer le blocage d'un autre VPN,
qui n'applique jamais cette liste.

« Reconnecter » reprend le même emplacement et le protocole du tunnel en cours,
même s'il diffère du choix enregistré. Automatique reste Automatique quand il
couvre ce protocole : la reconnexion peut alors passer de WireGuard à AmneziaWG,
ou l'inverse. Hors Automatique, un tunnel Furtif repart en Furtif, jamais en
direct, et le choix Furtif s'applique même à un tunnel direct. Une clé AmneziaWG
refusée par l'API ne peut rien démarrer : le choix enregistré s'applique alors.
Un choix que le stockage n'a pas rendu est d'abord relu, comme avant une
connexion ; s'il reste illisible, le protocole du tunnel en cours est repris tel
quel, Furtif compris, et un tunnel arrêté pendant cette lecture n'est pas
relancé. Si le catalogue ne propose plus ce protocole à cet emplacement,
l'écran permet de l'actualiser et le tunnel reste en place. La progression,
l'état final du VPN et l'éventuel message d'erreur s'affichent sur l'écran des
exclusions.

Le tunnel en place n'est arrêté qu'une fois le suivant prêt à démarrer : les
appels à l'API, la permission Android et les refus passent avant, et un refus le
laisse en service. Exceptions, que le code natif refuse tant qu'un tunnel est en
place : la demande d'un nouveau certificat OpenVPN et le remplacement d'une clé
WireGuard révoquée viennent après l'arrêt. Si ce tunnel tombe en erreur
entre-temps, son arrêt est redemandé, sauf quand le code natif annonce qu'il n'en
reste rien.

Aucune interface VPN n'existe entre les deux tunnels : le trafic de toutes les apps,
cochées ou non, passe alors par le réseau habituel, avec l'adresse IP réelle.
L'écran le dit avant l'appui, sauf si « Bloquer les connexions sans VPN » bloque
ce trafic. Établir la nouvelle interface avant de fermer l'ancienne ne l'éviterait
pas (voir [Remplacement d'une interface VPN](#remplacement-dune-interface-vpn)).

La reprise système utilise seulement un profil local ayant déjà obtenu une
preuve native de connexion, avec vérification de sa session et de son identité.
Elle ne prépare pas une nouvelle identité par l'API, sauf pour renouveler un
certificat OpenVPN à échéance (voir « Profil et renouvellement OpenVPN »).
La tuile utilise également le dernier profil validé. Le
[cache de préparation](#mode-furtif-et-protocole-automatique) sert à une
connexion demandée depuis l’app même si le service devient inaccessible.
La préparation seule n’établit aucune preuve de connexion.
L'accès au stockage
Keystore peut nécessiter le premier déverrouillage après redémarrage. La
reprise système attend un réseau physique validé aussi longtemps qu'il le
faut, et ne réserve l'état qu'avec un réseau : le démarrage du VPN permanent
par Android comme la relance après la mort du processus attendent ce réseau
avant de rien réserver, l'état restant prêt (voir plus bas). Sans réseau, un
état absent, bloqué ou déjà réservé, une session ou une identité perdue et
un consentement retiré échouent aussitôt, sans attente affichée ; l'empreinte
de la session et celle de l'identité ne sont comparées qu'à la réservation :
un état qui ne leur correspond plus affiche l'attente, puis est refusé au
retour du réseau. Une fois l'état réservé, il le reste jusqu'à la preuve du
tunnel : un démarrage resté sans réponse (réseau perdu après la réservation,
pas de réponse du serveur, transport perdu pendant la négociation, service VPN
d'Android en retard, en WireGuard et AmneziaWG seulement) est relancé
après un changement de réseau ou une pause bornée (5 s, doublée jusqu'à une
minute, qui repart de 5 s quand le réseau revient ou change), sans publier
d'erreur pour cette tentative. Un stockage chiffré ou un Keystore qui échoue un
instant est réessayé de même ; à partir de trois échecs de suite, avant comme après
la réservation, l'état « Reconnexion… » porte `recovery_issue`, comme celui d'une
reprise (ci-dessous).
Un renouvellement OpenVPN que l'API
retient (`429`) attend de même son `Retry-After`, compté aussi pendant la
veille du téléphone. Limite : une extinction ou
une mort du processus pendant ces essais laisse l'état réservé, qui n'est
jamais repris (garde contre une boucle de plantages) ; y échappent l'attente d'avant
la réservation et, pour une app qu'une mise à jour a pu priver de réseau (`UpdateNotes`,
plus bas), ce qui sépare deux essais et l'extinction de l'appareil pendant l'un d'eux.

Un accès refusé par le stockage chiffré (Keystore ou disque, sans donnée perdue)
ne termine pas une reprise et ne bloque pas son état, qu'il s'agisse de l'état,
de la session, de l'identité, de la réservation ou d'une relecture d'un essai,
pour le démarrage par Android comme pour la relance. Une seule lecture refusée
bloquait l'état pour tous les démarrages suivants, ou laissait la relance
abandonner sans un mot (audit du 24/12/2026). La même étape reprend, avec tous
ses contrôles, après une pause de 5, 10, 20, 40 puis 60 s, qu'un changement de
réseau abrège : « Reconnexion… » est affiché, le service au premier plan, et une
commande explicite y met fin aussitôt. Avant la réservation, l'état reste prêt et
la relance armée pendant ces pauses ; après, l'état reste réservé. Si le stockage
refuse encore au sixième essai de suite, la reprise finit en erreur avec sa cause
(`secure_storage_read_failed` ou `secure_storage_write_failed`) et une
notification qui dit si le trafic n'est plus protégé. L'état est alors rendu prêt,
et le démarrage suivant le reprend. Cette écriture est tentée deux fois, et compte
seulement si le disque l'accepte : ce que le disque refuse reste lu par ce seul
processus. Refusée encore, la même erreur s'affiche, mais les essais continuent
derrière elle toutes les 60 s : l'état laissé réservé ne serait plus jamais repris.
La reprise aboutit alors seule dès que le stockage répond.

Une relance qui a réservé, puis à qui Android refuse son service, finit aussitôt,
sans rien afficher, comme toute relance sans service, et rend l'état prêt. Si le
stockage refuse aussi cette écriture, elle est tentée de nouveau après les mêmes
pauses, puis toutes les 60 s, tant que le processus vit, jusqu'à ce que le disque
l'accepte ou qu'une commande termine cet état. Un démarrage par Android survenu
entre-temps, qui a un service, commence par rendre cet état : ses essais et son
erreur s'affichent comme pour tout accès refusé. La même règle vaut pour une
réservation que le disque a refusée et que ce processus relit pourtant. Limite :
sans service, Android peut geler ou arrêter le processus avant que l'état soit
rendu. Il reste alors réservé, sans message, et le VPN permanent ne reprend plus
qu'après une nouvelle connexion.

Après la réservation, chaque nouvel essai réécrit d'abord l'état réservé : tant que
le disque le refuse (téléphone plein), aucun tunnel n'est monté pour être coupé
faute de pouvoir écrire sa preuve. L'identité OpenVPN qu'une reprise a renouvelée
est retenue telle que l'activation la donne, sans relecture : ses essais suivants
la reconnaissent, quoi que le stockage refuse ensuite. Si la même reprise renouvelle
deux fois et que le stockage refuse la seconde activation, la première identité
reste en place et la reprise la reconnaît encore. L'état rendu prêt nomme
l'identité en place, la nouvelle ou l'ancienne si le stockage a refusé cette
activation ; tant que rien ne dit laquelle, les essais continuent. Un moteur dont
l'arrêt n'est pas confirmé, une valeur abîmée ou une clé perdue ne sont jamais pris
pour un refus passager.

Tout autre
échec de reprise reste bloqué jusqu'à une nouvelle connexion explicite. Une
commande explicite admise (une connexion, un ancien clic de tuile que cet
échec laisse passer) met fin aussitôt à la reprise en attente, réservée ou
non. Un ancien clic de tuile, reçu avant le démarrage par Android et encore en
lecture, passe tant que ce démarrage n'a rien réservé, donc pendant toute son
attente du réseau : sa connexion remplace l'état de reprise (si elle échoue
faute de réseau, plus rien n'est repris), et s'il est refusé avant d'être
admis, son erreur s'affiche par-dessus une attente qui continue.

Après une interruption, la reprise OpenVPN garde l'interface TUN : tant qu'elle
dure, le trafic est bloqué, jamais envoyé hors du tunnel. Elle attend un réseau
validé sans délai limite, réveillée par le rappel réseau d'Android, sans
interrogation périodique, puis redémarre le moteur. Un redémarrage resté sans
réponse est relancé après la même pause bornée, qu'un changement de réseau
abrège et fait repartir de 5 s ; un renouvellement que l'API retient (`429`)
sans certificat encore utilisable attend son `Retry-After`, TUN gardé, compté
aussi pendant la veille du téléphone. Un stockage chiffré ou un Keystore qui
échoue un instant, à n'importe quelle étape, est réessayé de même et ne bloque
pas l'état de reprise : l'état, la session et l'identité sont revérifiés avant
que quoi que ce soit redémarre. À partir de trois échecs de suite du stockage,
l'état publié porte `recovery_issue` (le code du stockage) et l'app l'affiche
une fois par reprise ou par relance ; elle continue. Une clé du stockage perdue ou une
valeur corrompue reste un échec définitif. La perte du réseau dont se sert le
moteur, et la première autre interruption, redémarrent après 2 s ; cette reprise sur
échec est unique par connexion explicite et conservée avec l'état de reprise. Ce réseau
est le réseau physique par défaut au moment où Core ouvre sa socket (`openVpnCarrier`) ;
s'il ne l'est plus à la preuve, toute perte suivante compte, et s'il ne peut pas être lu,
toute perte compte. Si Android donne à l'app seule un autre réseau par défaut que celui du
système (réglage de certains fabricants), la perte du bon réseau n'est vue qu'au délai de
Core, 40 s. La perte d'un autre n'interrompt rien : l'app coupait et refaisait la connexion
chaque fois qu'une autre app allumait puis rendait les données mobiles à côté du Wi-Fi
(VM Android 15 du 27/12/2026). Une interruption
suivante d'une session prouvée depuis moins de cinq minutes attend 30 s, ou un
changement de réseau, avant son redémarrage. Dès cinq minutes, elle attend 2 s.
Le pont mesure la durée depuis chaque preuve avec `SystemClock.elapsedRealtime()`,
veille comprise. Il réserve l'heure civile à l'affichage de `connected_at`. Un redémarrage que
le serveur annonce à ses clients (`RESTART`, à l'arrêt propre d'un nœud) est une
interruption comme les autres ; seul celui qui suit une option refusée est
définitif (`openvpn_client_restart`). Un échec que Core
signale pour un redémarrage de la reprise elle-même ne la termine pas. Seuls
« Se déconnecter », la révocation par un autre VPN, la fin de session, un
changement d'identité (un autre appareil ou une autre session enregistrés
pendant l'attente terminent le tunnel avec `openvpn_recovery_exhausted`) ou un
échec définitif (refus TLS ou d'authentification, profil ou certificat
inutilisable, renouvellement refusé, autorisation VPN retirée, arrêt non
confirmé) libèrent l'interface : la protection prend fin. La reprise ne
contourne ni une révocation ni un renouvellement refusé. Un arrêt demandé la
retire dès sa réception. S'il échoue avant d'arrêter le tunnel (arrêt qui précède
un changement, état de reprise impossible à effacer), l'interface n'a plus rien
pour la reconnecter : le tunnel se termine après la réponse à la commande et
l'erreur est affichée. Quand elle
reconnecte avec le même plan réseau, la reprise réutilise l'interface TUN
conservée au lieu d'en établir une nouvelle : sur Android 11 à 16, chaque
nouvelle interface fait couper par le système les connexions TCP en cours. Un
remplacement laisse aussi sortir des paquets hors du VPN (voir
[Remplacement d'une interface VPN](#remplacement-dune-interface-vpn)).
L'interface conservée est identifiée par `ioctl(TUNGETIFF)` sur son descripteur :
une app release n'est pas « dumpable » et, sur Android 11, son propre
`/proc/self/fdinfo` lui est illisible.

Sur Android 11 seulement, le `ConnectivityManager` est unique par processus. Une
mise à jour de proxy que le système envoie à tous les processus (à chaque fin de
réseau VPN, par exemple) et qui arrive pendant le démarrage du processus le lie
au paquet « android » jusqu'à la mort du processus : l'abonnement réseau et la
lecture des capacités lèvent alors `SecurityException`. Le démarrage ne doit pas
en mourir. Le pont journalise une fois « Physical network callback refused by
Android » et continue sans abonnement : WireGuard ne suit plus les pertes de
réseau ; tant qu'OpenVPN est actif, les réseaux physiques sont relus chaque
seconde et un réseau disparu déclenche la reprise comme l'abonnement l'aurait
fait ; toute autre interruption garde la reprise unique. Chaque relecture
réveille aussi une reprise en attente de réseau. Le réseau par défaut, le
type VPN et les interfaces se lisent par les appels sans contrôle de paquet
(`getAllNetworks`, `getActiveNetworkInfo`, `getNetworkInfo`, `getLinkProperties`).
Android 12 a corrigé la cause.

Le Core OpenVPN envoie chaque paquet UDP de façon synchrone sur son unique fil.
Si les paquets sont retenus sous le socket sans être jetés, cet envoi attend sans
limite. Le tunnel ne transporte plus rien, aucun événement ne remonte, et une
demande d'arrêt n'est jamais traitée. L'adaptateur natif garde une copie du
socket de transport protégé et s'en sert de deux façons :
- **pendant la connexion :** une surveillance suit les battements que le Core
  émet chaque seconde (`clock_tick`). Quinze regards de suite sans battement,
  tunnel connecté, comptent comme une interruption récupérable
  (`openvpn_reconnect_required`) et lancent la reprise habituelle ;
- **à l'arrêt :** si le fil du Core n'a pas fini au bout de 3 s, l'adaptateur
  coupe ce socket (`shutdown`) ; il le coupe aussitôt quand ce fil a déjà été
  signalé figé. L'envoi bloqué échoue, et l'arrêt se termine bien avant les
  10 s qu'Android lui accorde.

Les requêtes d'état au moteur (connexion, compteurs) n'attendent jamais plus de
2 s derrière un démarrage ou un arrêt en cours : une session dans cet état est
rapportée non connectée. Une défaillance publiée après une demande d'arrêt de
l'app appartient à cet arrêt, qui la rapporte lui-même : elle ne lance pas de
reprise. De même, l'état que lit l'app (`getState`, au démarrage, au retour au
premier plan et chaque seconde pendant la connexion) n'attend pas plus d'une
seconde une commande en cours, par exemple une connexion lancée par la tuile ou
une reprise système jusqu'à sa poignée de main : il rend alors le dernier état
publié. Les autres lectures de la restauration du démarrage suivent la même
règle : la révocation OpenVPN enregistrée est alors lue telle quelle, et la
réécriture de la session qui vient d'être lue, qui ne changerait rien, répond
sans attendre. Une écriture qui change la session attend toujours son tour.

Après la mort du processus, Android ne relance pas le service VPN qu'il a déjà
délié. Un service sans liaison ni premier plan, `SystemVpnResumeSentinel`
(START_STICKY), est donc démarré tant qu'une mort serait suivie d'une reprise :
Android 10 ou plus, état de reprise prêt, aucune commande d'arrêt ni perte du
service en cours, et soit un tunnel établi par ce processus, avec ou sans VPN
permanent et toujours en place, soit une reprise qui attend le réseau ou le stockage chiffré avant de
rien réserver (relance ou démarrage par Android, voir plus bas). Un état prêt seul n'arme rien : après
un démarrage de l'appareil, personne n'a demandé de tunnel à ce processus. La
relance était réservée au VPN permanent. Sans lui, une mort du processus laissait
la notification et la tuile sur « Connecté » pendant que le trafic sortait hors
du VPN, jusqu'à l'ouverture de l'app (VM Android 15 du 23/12/2026). Un état prêt
que le stockage a refusé d'effacer pendant un arrêt, une déconnexion du compte ou
une perte du service n'arme rien non plus : son tunnel n'est plus là.
Une commande d'arrêt le désarme dès sa réception. Relancé par Android, il
vérifie d'abord sans rien écrire ni afficher l'état, la session, l'identité,
le consentement et l'absence d'un autre VPN.

Sans réseau physique validé, la relance attend ensuite le réseau sans délai
limite. Elle abandonnait après 30 s, et rien ne la reprenait au retour du
réseau : le trafic sortait alors hors du VPN (campagne du 26/11/2026, N4).
Pendant cette attente :
- le service VPN tourne au premier plan : Android ne met pas le processus en
  veille, ne le gèle pas et lève ses blocages réseau (Doze, économiseur de
  batterie) ;
- l'état publié et la notification disent que le trafic n'est pas protégé,
  sauf blocage des connexions sans VPN connu par le réglage (voir plus haut,
  Android 8 et plus), et la notification et la tuile disent « En attente de
  réseau » (campagne VM du 28/11/2026, E1, voir plus haut) ;
- Android répond au service, qui n'a établi aucun VPN, que le VPN permanent et
  le blocage sont inactifs, sans le savoir. Sans VPN établi par l'app (voir
  plus haut : aucun tunnel, ou un tunnel encore dans sa poignée de main, en
  cours d'arrêt ou sans interface), l'état publié ne reprend jamais ces
  « inactif » d'un service qui tourne, quels que soient l'état affiché et ce
  qui tient ou a laissé ce service : cette attente, celle du démarrage par
  Android, la poignée de main d'une connexion (essai d'une reprise, connexion
  explicite ou de la tuile, OpenVPN comme WireGuard), l'erreur d'une reprise qui
  échoue pour de bon en gardant son service pour le VPN permanent d'Android
  (identité WireGuard invalide, session expirée, aucun état prêt au démarrage
  par Android), l'erreur d'une connexion explicite dont le moteur l'a démarré,
  et ce qui remplace ces états sans établir de tunnel (déconnexion interne,
  changement de lieu, renouvellement refusé, nouvel essai qui échoue). Il dit
  alors ce que disent les réglages, ou « inconnu » (le VPN permanent, sur
  Android 12 et plus). Seul « actif » vient toujours d'Android. Sans service, l'état publié
  dit « inconnu », sauf pour ce que la reprise affiche sans tunnel, où les
  réglages répondent encore : cette règle-là suit l'état affiché, pas la tâche
  de la reprise ni la présence du service, jusqu'à l'état qui le remplace
  (« Déconnecté », connecté, état d'une commande, erreur d'une perte du service,
  fin de session), donc aussi pendant le nettoyage qui arrête le service
  d'attente. Ce service s'arrête avant l'état « Déconnecté » qui termine
  l'attente, et un « Déconnecté » publié pendant qu'il tournait encore
  (« Annuler », déconnexion interne) est publié de nouveau une fois ce service
  arrêté, avec ce qui est connu sans lui. Une relecture (démarrage à froid,
  retour au premier plan) n'affiche donc jamais « Protection système inactive »
  tant que FuzeVPN reste dans les réglages le VPN permanent avec blocage ;
- l'état de reprise reste prêt et la relance reste armée : une nouvelle mort
  pendant l'attente est suivie de la même reprise (il en va de même de
  l'attente du démarrage par Android, voir plus bas). La relance n'arme qu'une
  fois le service au premier plan, car Android refuse le démarrage de la
  sentinelle à une app inactive ; un service en retard (fil principal occupé)
  est attendu, et la relance est armée de nouveau dès qu'il tourne ;
- une commande explicite ou la fin de session y mettent fin aussitôt.
  « Annuler » et « Se déconnecter » l'arrêtent dans l'app, même quand le VPN
  permanent est inconnu (ailleurs, un VPN permanent inconnu envoie l'arrêt dans
  les réglages d'Android) : une reprise sans tunnel n'a rien que les réglages
  puissent couper, et l'attente y continuerait (voir la limite connue
  ci-dessous). Le service s'arrête avec elle, et rien n'est restauré ensuite.
  Sur Android 8 et 9, l'app ne peut arrêter aucun service : l'arrêt dans l'app
  termine la reprise, mais le service du VPN permanent reste au premier plan
  avec la notification « Action requise dans les réglages Android ».
  Il en va de même jusqu'à l'état qui remplace ce que la reprise affiche,
  service d'attente déjà arrêté ou non : pour l'erreur d'une reprise qui garde
  son service (Flutter confie au natif l'arrêt de toute erreur, qu'elle ait
  laissé un tunnel ou non), pour le « Déconnecté » qui vient de terminer l'attente quand
  l'arrêt que Flutter a envoyé pour elle arrive après lui, ou quand Flutter
  l'a déjà lu mais que l'écran montrait encore « Annuler » (Flutter confie au
  natif l'arrêt demandé depuis un « Déconnecté », sauf pendant sa propre
  connexion, et depuis une connexion qu'Android n'a pas encore établie, essai
  d'une reprise compris), et pour un clic sur la tuile. Sur Android 8 et 9, une fois la reprise terminée,
  « Se déconnecter » de son erreur ouvre en revanche les réglages VPN
  d'Android, comme avant le suivi de cette erreur : l'app n'y arrêterait pas
  le service gardé. Cette exception ne vaut que pour cette erreur et pour ces
  versions : à partir d'Android 10 l'arrêt reste dans l'app, comme, sur
  Android 8 et 9, celui du « Déconnecté » qui a terminé l'attente et celui
  d'une reprise qui tourne encore, son moteur déjà lancé ou non (sinon l'arrêt
  serait suivi d'une restauration). Un « Déconnecté » qui n'a terminé aucune reprise suit la
  réponse d'Android (sans service : inconnue, donc les réglages). Le
  démarrage du VPN permanent par Android la remplace et reprend ce service, sans
  afficher « Déconnecté » entre les deux, même pendant le nettoyage de la
  relance (qui décide et publie « Déconnecté » en une étape avec ce
  démarrage) ; s'il se termine avant d'avoir rien
  affiché, il retire l'attente affichée. Ce démarrage par Android ne réserve
  rien sans réseau, comme au démarrage de l'appareil : il poursuit l'attente
  avec le service qu'Android a démarré, l'état prêt et la relance armée, et une
  nouvelle mort pendant la suite de l'attente est suivie de la même reprise
  (voir « Démarrage par Android sans réseau » plus bas). Il remplace aussi
  une relance qui n'a rien réservé jusqu'à la fin de son nettoyage, au lieu
  d'être refusé pendant ce nettoyage, y compris quand sa réservation a été
  refusée ou n'a pas pu être écrite (l'état reste prêt) ; une fois ce nettoyage
  fini, la relance ne retient plus sa place. Rejoué après l'arrêt du service
  d'attente, il n'est accepté qu'à ces conditions, avant qu'un service soit
  lancé pour lui, et reprend de même l'attente affichée, même quand une
  commande a terminé la relance. Chaque démarrage accepté exécute son
  nettoyage, même annulé avant d'avoir commencé.

La relance qui trouve un réseau à son premier regard n'attend pas : la
réservation regarde de nouveau le réseau sous le verrou du tunnel, juste avant
de rien lire ou écrire. Un réseau disparu entre les deux regards ramène la
relance à l'attente avec son service, son état affiché et la relance armée,
jamais à une attente sans service ni état.

Le réseau revenu, la réservation vérifie tout de nouveau : état, session,
identité, consentement, absence d'un autre VPN et VPN permanent (là où Android
le dit), avant toute préparation. Un autre VPN, le VPN permanent passé à une
autre app ou un état qui n'est plus prêt arrêtent la relance sans rien réserver
ni préparer : le service lancé pour l'attente s'arrête, et sa notification avec
lui. Sinon, la relance réserve l'état, démarre le moteur puis suit la reprise
système. Entre la validation du réseau par Android et la poignée de main
(quelques secondes), aucun tunnel n'existe encore : seul le blocage des
connexions sans VPN retient alors le trafic. Rien n'est restauré sur Android 8
et 9 ni dans le runtime de debug, ni quand Android 10 ou 11 dit que le VPN
permanent est une autre app, ou qu'il a été désactivé pendant l'attente de cette
relance (voir la limite connue pour Android 12 et plus ; désactivé entre la mort
et la relance, le tunnel revient) ; une reprise
interrompue par une nouvelle mort après la réservation n'est pas retentée.

Démarrage par Android sans réseau (audit du 9/12/2026, A3). Le démarrage du
VPN permanent par Android (démarrage de l'appareil, service relancé par
Android) attend de la même façon : sans réseau, une fois l'état lu prêt, la
session et l'identité lues et le consentement vérifié, il affiche l'attente
(« En attente de réseau ») sur le service qu'Android a démarré, sans rien
réserver ni admettre. L'état reste prêt, et la relance est armée pendant cette
attente à partir d'Android 10, même quand Android ne dit pas encore le VPN
permanent actif (aucun tunnel n'est établi) : une extinction ou une mort du
processus pendant l'attente est suivie de la même reprise, par le démarrage
suivant d'Android ou par la relance. Sur Android 8 et 9, rien n'est armé :
seul le démarrage suivant d'Android reprend, ce que l'état resté prêt permet.
Le réseau revenu, le pont revérifie sous le verrou du tunnel l'état, la session,
l'identité, le consentement et le réseau. Avant chaque préparation, y compris
la première après déverrouillage, il abandonne si un autre VPN transporte
désormais le trafic de l'app ou si le réglage lisible ne désigne plus FuzeVPN.
Le tunnel du processus mort n'est pas un autre VPN : un appareil occupé le liste
encore quelques secondes après la fin de ce processus (VM Android 14 du
26/12/2026, 3,6 s), et la reprise renonçait alors pour de bon, sans rien dire.
Chaque reprise attend donc d'abord, 10 secondes au plus, qu'il disparaisse. S'il
reste, elle le remplace là où Android dit à l'app que ce VPN est le sien (Android
11 et plus) ; Android 10 ne le dit pas, et elle abandonne. Là où Android le dit,
le VPN d'une autre app n'est jamais attendu.
Tant que cet ancien tunnel existe, Android peut aussi relancer pour lui un
service dans le nouveau processus, puis le détruire avec lui. Une relance après
un arrêt attend donc également la fin de ce service, dans le même délai, avant de
démarrer le sien. Cette fin n'est pas la perte de son propre service, qui, elle,
bloque l'état de reprise ; une révocation y met toujours fin.
Le service d'attente peut survivre à ce changement. L'état reste alors prêt.
Sinon, le pont réserve l'état, ce qui désarme la relance jusqu'à la preuve du
tunnel. Chaque tentative après réservation revérifie aussi le choix du VPN.
Si ce choix a changé, la reprise interrompue garde sa réservation et demande
une nouvelle connexion explicite.
Un réseau disparu entre le réveil de l'attente et ce regard ramène à
l'attente, sans rien réserver ni afficher de nouveau. Une relance dont le service
attend déjà, pour un réseau ou pour le stockage, suit la même règle. Une commande explicite,
la fin de session ou la perte du service terminent cette attente comme toute
reprise ; quand la commande laisse l'état de reprise en place, le
« Déconnecté » qui la termine relit cet état (prêt), au lieu de garder
l'attente affichée. Un second démarrage par Android pendant l'attente est
refusé comme pendant tout démarrage en cours.

Le service lancé pour l'attente s'arrête dès que l'attente finit sans tunnel,
sans reprise en cours et sans rien d'autre à afficher, quel que soit l'ordre
dans lequel finissent l'attente et la commande qui l'a arrêtée : une
déconnexion interne de l'app, qui affiche « Déconnecté » et ne garde le service
que pour une demande de l'app encore en cours, ne le laisse plus au premier
plan.
Une connexion explicite qui l'a repris le garde, connectée ou avec son erreur.

Limites connues, sur Android 12 et plus : Android ne laisse pas lire quelle app
est le VPN permanent (`always_on_vpn_app`), et il répond au service sans VPN
établi que le VPN permanent est inactif, avant comme après un changement. Elles
valent pour l'attente de la relance comme pour celle du démarrage par Android.
- Si l'utilisateur retire FuzeVPN du VPN permanent pendant l'attente puis active
  une autre app VPN qui n'établit son interface qu'une fois le réseau revenu,
  rien ne la voit : la préparation de FuzeVPN au retour du réseau lui retire
  alors son autorisation. Il faut un VPN établi pour qu'Android le dise (une
  interface sans tunnel pendant l'attente le permettrait).
- Si l'utilisateur retire seulement FuzeVPN du VPN permanent pendant l'attente,
  sans autre app VPN, rien ne le signale à l'app : son service d'attente n'est
  lié à rien qu'Android révoque, et `VpnService.prepare()` prépare de nouveau,
  sans rien demander, l'app déjà consentie. Au retour du réseau, la relance
  restaure donc le tunnel, alors que le VPN permanent est désactivé ; l'attente
  peut avoir duré des heures (elle durait 30 s au plus avant la correction de
  D1). Le blocage lisible ne suffit pas à le voir (il ne bouge pas s'il était
  déjà inactif), et le pont n'en tire aucune heuristique. Android 13 et plus
  envoient à l'ancienne app un événement `VpnManager`
  (`CATEGORY_EVENT_ALWAYS_ON_STATE_CHANGED`) ; FuzeVPN ne déclare aucun service
  pour le recevoir. Pour arrêter l'attente : « Annuler » dans l'app, qui l'arrête
  sans passer par les réglages d'Android. Une fois connecté, le tunnel s'arrête
  comme d'habitude (« Se déconnecter »).

Quand le processus meurt pendant qu'Android délie son service VPN,
ActivityManager retire ce service du processus mort sans l'arrêter. Sa fiche
reste au premier plan, sans processus, avec la dernière notification du
processus mort : « Reconnexion… · trafic bloqué » sans aucun tunnel, même
après « Déconnecté » (campagne du 26/11/2026, N4). Le service VPN que lance le
processus suivant reprend cette fiche et remplace la notification. Sinon, au
démarrage du processus, une fois traité ce que le fil principal avait en
attente, et sans tunnel ni reprise en cours, le pont arrête cette fiche. Android
ne la liste jamais à l'app : `getRunningServices` ne montre à une app que ses
services qui ont un processus. Le pont arrête donc, par son composant, chaque
service VPN de l'app qu'aucun de ses processus ne fait tourner : `stopService`
retrouve la fiche laissée par le processus mort, et Android la retire avec sa
notification ; sans fiche, il ne fait rien. Une relance qui se termine sans
restaurer fait de même. Rien n'est arrêté tant qu'un service VPN tourne dans le
processus, ni un service qu'Android y a déjà créé quand le pont lit la liste (il
est listé avec ce processus avant même son `onCreate`).

Android ne laisse pas lire la liste et arrêter d'un seul geste. Si Android
démarre son VPN permanent entre les deux (FuzeVPN choisi de nouveau dans les
réglages), il crée le service dans ce processus, et l'arrêt du pont l'arrête
avec lui ; Android ne renvoie pas ce démarrage. Il n'est pas perdu : le service
l'a reçu (`onStartCommand`), et le pont compte chaque démarrage d'Android avant
de rien poster. Quand l'arrêt a trouvé une fiche, le fil principal traite
d'abord ce qu'Android lui a envoyé avant l'arrêt (création, démarrage, puis
arrêt du service), un service créé entre-temps est attendu jusqu'à son
`onDestroy()`, puis le pont relance ce démarrage avec un service à lui, comme
s'il était arrivé juste après. De même, un démarrage d'Android qui atteint le
service d'attente pendant que la relance l'arrête est différé à la fin de cet
arrêt, puis relancé de la même façon : il n'est plus refusé, ni tué avec le
service (deux `vpn_host_destroyed`). Pas après une commande ou une perte du
service survenue pendant l'arrêt, ni par-dessus le VPN d'une autre app.

Limite : sur Android 15 et plus, un redémarrage qu'Android a seulement
programmé pour un service qu'il avait démarré lui-même (START_STICKY, processus
mort avant `establish()`) n'a pas encore de processus quand le pont lit la
liste. Il ressemble alors à une fiche laissée par un processus mort, et l'arrêt
l'annule. Un état RESERVED n'est jamais repris de toute façon : seule l'erreur
qu'aurait affichée ce redémarrage est perdue. Un état resté prêt (mort pendant
l'attente du réseau, avant toute réservation) n'est pas perdu non plus : la
relance, armée pendant cette attente, passe avant ce nettoyage.

Ce nettoyage demande que le processus redémarre. Sans relance armée (Android 8
et 9, notamment), seul un autre composant le relance (la tuile Réglages rapides,
si elle est ajoutée) ou l'ouverture de l'app : sans tuile, la notification
périmée reste jusque-là.

Android 10 à 13 abandonnent parfois ce redémarrage quand un autre composant (la
tuile, une tâche d'une bibliothèque) relance d'abord le processus (observé sur
Android 11 à 13). Tant que la sentinelle est armée, une tâche JobScheduler en
attente (`SystemVpnRestartMark`, prévue dans 30 jours) la marque.
Chaque démarrage du processus consomme cette marque et lance la même reprise,
sur Android 11 ou plus, si le processus principal vient de mourir (2 min au
plus) d'une mort qu'Android fait suivre d'un redémarrage : plantage, signal,
mémoire, ANR, ressources, permission retirée ou fournisseur mort. Un arrêt forcé
annule la marque, même processus déjà mort ; un démarrage d'appareil l'efface.
Android 10 n'enregistre pas la raison d'une mort : seule la sentinelle y reprend.

Une mise à jour de l'app arrête aussi le processus, son tunnel et la sentinelle,
et Android ne relance rien d'autre que son VPN permanent : sans lui, le trafic
sortait hors du VPN jusqu'à l'ouverture de l'app (audit du 24/12/2026). Android
l'annonce à la nouvelle version (`ACTION_MY_PACKAGE_REPLACED`), reçue par
`SystemVpnUpdateReceiver`, non exporté : seul le système l'atteint, et Android 12
et plus laissent démarrer un service au premier plan depuis ce signal. Le
démarrage du processus passe avant lui et consomme la marque ; il retient qu'elle
était posée. Mais en se terminant, avant de s'annoncer, la mise à jour arrête encore
ce que la tuile ou une tâche a relancé entre-temps (VM Android 14 du 25/12/2026 : le
VPN ne revenait pas). Un démarrage qui trouve la marque dans la minute qui suit une
mise à jour (dix à partir d'Android 16, qui la date, compile l'app, puis seulement
l'arrête), quand celle-ci a terminé le processus précédent, laisse donc à l'annonce,
qui seule la lit, une seconde marque du même genre, valable pour cette mise à jour
seulement. L'annonce la consomme ; une connexion, « Se déconnecter », un arrêt forcé
ou un démarrage de l'appareil l'annule, et elle expire d'elle-même après une minute.
Le récepteur lance alors la reprise de la relance, avec tous ses contrôles, au plus
une fois par processus, si la mise à jour a terminé le processus armé, ou s'il venait
de mourir (1 min au plus) d'une mort qu'Android fait suivre d'un redémarrage.
Tant qu'une reprise attend son hôte, celle-ci ou celle du démarrage du processus, le
récepteur ne répond pas à Android, 8 secondes au plus, appareil éveillé : une app que
rien d'autre ne retient est la première qu'Android tue quand la mémoire manque, et le
VPN ne revenait alors pas (VM Android 15 en pages de 16 Kio du 26/12/2026, 88 ms après
une réponse immédiate).
Android 14 et plus nomment cette fin, et un arrêt « demandé par l'utilisateur »
d'après la mise à jour ne la cache pas : c'est elle qui le fait en se terminant.
Android 11 à 13 la classent avec les arrêts demandés par l'utilisateur, et seule
son heure, à une minute au plus de celle de la mise à jour, l'en distingue.
Android 10 n'a que la marque. Un démarrage encore en cours quand la mise à jour
gèle l'app ou se termine (une ouverture depuis l'icône, la tuile) est abandonné, et
Android réécrit alors la fin la plus récente, quelle qu'elle soit, en arrêt du
système (« INVALID START », VM Android 14 du 26/12/2026) : à une minute au plus de
la mise à jour, ou dans les dix qui la suivent à partir d'Android 16, cette fin compte
comme la sienne. Rien n'est repris après
« Se déconnecter » ou un arrêt forcé, ni après un arrêt depuis le gestionnaire de
tâches d'Android 13 et plus, sauf dans deux cas rares : sur Android 13, si la mise à
jour le suit de moins d'une minute ou arrête, avant qu'il ait lu la marque, un
processus relancé depuis ; et, sur toutes ces versions, si l'app, jamais relancée
depuis cet arrêt, est ouverte à l'instant même où la mise à jour la gèle ou se
termine, la fin réécrite ne disant plus qui l'avait arrêtée. Avec le VPN
permanent, le démarrage par Android remplace cette relance, comme toute autre.
La tuile est redessinée au démarrage du processus, restauration ou non (sur
Android 10 à 14, après l'attente et avec les limites dites plus haut). Limite :
sur Android 8 et 9, où la marque n'est jamais posée, une mise à jour coupe le VPN
et seul le VPN permanent d'Android le rétablit ; la tuile cesse le plus souvent de
dire « Connecté », mais peut rester figée, et aucune notification n'annonce la coupure.
Avant la 1.4.2, l'app ne posait cette marque qu'avec le VPN permanent, mais elle
écrivait déjà la fiche de reprise à chaque connexion prouvée. Sans marque, l'annonce
lance donc la même reprise quand Android 11 ou plus dit que la mise à jour a terminé
le processus pendant que son service au premier plan tournait en arrière-plan
(`updateEndedForegroundService`). Android 14 et plus nomment cette fin, dans la minute
qui précède la mise à jour ou les dix qui suivent : Android 16 la date, compile l'app,
puis seulement l'arrête. Android 11 à 13 la classent avec les arrêts demandés : il y
faut aussi les mots de l'installateur, à une minute au plus. Ce service au premier plan
ne prouve pas un tunnel, car il reste aussi avec une erreur ou en attendant un réseau.
C'est la fiche qui tranche : la reprise la lit d'abord et ne fait rien, sans rien
montrer, si elle n'est pas `READY` ; « Se déconnecter » l'efface. Une commande reçue
avant l'annonce l'annule aussi. Dès que la 1.4.3 ou une version suivante pose une
marque, l'app le note (`UpdateNotes`), et l'absence de marque veut de nouveau dire qu'il
n'y a rien à rétablir. Restent coupés, sans VPN permanent, sans retour ni notification, après
une mise à jour depuis une version d'avant la 1.4.2 : Android 10 et avant, qui ne disent
rien de cette fin ; une app affichée à l'écran quand la mise à jour l'arrête ; une app
ouverte ou une tuile touchée à l'instant où la mise à jour la gèle (« INVALID START »).
À l'inverse, à la première mise à jour vers la 1.4.3 ou une suivante, même depuis la
1.4.2 qui posait déjà la marque sans le noter, le VPN peut revenir dans deux cas rares :
si elle arrête l'app pendant un arrêt demandé depuis la tuile, avant que la fiche soit
effacée ; et après un échec affiché que le stockage avait refusé d'écrire sur la fiche.

Android 10 à 16 ont un défaut que l'app ne peut ni voir ni réparer : si le système
apprend la mise à jour d'une app VPN avant d'avoir fermé son tunnel, il lui applique la
règle prévue pour les autres apps, « rien n'entre que par ce tunnel », et ne la retire
plus. L'app n'a alors aucun réseau, ni pour l'API ni pour un tunnel, jusqu'au
redémarrage de l'appareil ; les autres apps vont bien (`PermissionMonitor` d'Android ;
VM Android 16 du 26/12/2026). La correction de Google est dans Android 17. L'app retient
donc après quelle mise à jour le réseau lui est resté : un serveur lui a répondu, même
mal, par l'API ou par un tunnel, ou la mise à jour n'a trouvé aucun tunnel ouvert, et
aucune autre avant elle, depuis le démarrage de l'appareil, n'en avait coupé un sans que
rien ne réponde ensuite (Android 10 ne dit ni l'un ni l'autre : le doute y dure jusqu'à
une réponse). Sans cela, quand l'appareil n'a pas redémarré depuis et qu'Android juge le réseau bon
(`UpdateNotes.networkMaybeCut`), un échec resté sans réponse conseille de redémarrer
l'appareil, à la place de son message habituel : `VpnAppController._adviseRestart` pour
l'app, et une ligne de plus dans la notification dès qu'un essai de tunnel a échoué.
La première réponse, de l'API ou d'un tunnel, retire ce conseil.
Chaque essai de WireGuard monte alors un tunnel auquel rien ne répond, et qui retient
toutes les autres apps : dès le quatrième échec de suite, sa reprise n'essaie plus que
toutes les dix minutes (`ReconnectBackoff`). Une réponse, ou un autre réseau par défaut,
met fin à cette attente ; des données mobiles qu'une autre app allume à côté du Wi-Fi, non.
Après chaque essai resté ainsi sans réponse, OpenVPN compris, la fiche
redevient `READY` jusqu'à l'essai suivant, même si le réseau part entre-temps : le
redémarrage conseillé doit laisser le VPN permanent la reprendre. De même quand Android
annonce que l'appareil s'arrête (`ACTION_SHUTDOWN`) pendant un essai, et aucun autre ne
commence alors dans la minute. Exclure
l'app de son propre tunnel éviterait ce défaut, mais la preuve de connexion passe par lui.

La tuile Réglages rapides reconnecte ce dernier profil validé sans nouvelle
préparation par l’API, sauf renouvellement d’un certificat OpenVPN à échéance.
Elle ouvre
l'application lorsqu'une préparation ou un consentement VPN est requis, ou
quand ce renouvellement est refusé. Elle n'annonce « Prêt » que ce que son clic
peut lancer : le rendu et le clic passent par les mêmes contrôles locaux
(`checkQuickTileProfile`) de la session, de l'appareil, de la clé, des accès
Furtif d'un profil Furtif et du délai imposé par l'API à un renouvellement
nécessaire. Un clic que ces contrôles refusent n'arrête, ne prépare et ne démarre
rien. L'appareil n'a qu'un profil OpenVPN, celui de sa dernière activation : la
tuile garde l'empreinte de l'identité avec laquelle son tunnel a été prouvé, et
refuse le profil d'un autre lieu que cette activation a remplacé. Une tuile
active n'est relue que sur demande : une session qui expire sans autre événement
laisse le rendu précédent jusqu'à la lecture suivante, et le clic refuse. La déconnexion du compte et la suppression de
l'identité invalident ce raccourci. Le runtime Maven de debug ne propose pas
le mode VPN permanent.

## Mode furtif et protocole Automatique

Dans Connexion > Options avancées > Protocole, l’app présente toujours les
cinq mêmes choix, dans cet ordre : Automatique, WireGuard, OpenVPN,
[AmneziaWG](#amneziawg-direct) et Furtif (`ProtocolOptions.order`). Chacun
porte une description de ce qu’il apporte, pas de son fonctionnement. Un
choix que l’emplacement ou le compte n’offre pas reste listé, libellé
« indisponible » et inactif : l’offre Furtif est décidée par l’API pour
chaque compte. Seul un refus connu le rend inactif, jamais une offre qui n’a
pas encore été lue (voir « Disponibilité de Furtif »). La préférence
`fuzevpn.preference.ui.selected_protocol` conserve le choix de l’utilisateur. Une valeur inconnue ou absente vaut
Automatique. Une connexion réussie laisse ce choix intact.

| Choix | Ordre des essais au même emplacement |
| --- | --- |
| Automatique (par défaut) | WireGuard direct, puis AmneziaWG, puis Furtif. Chaque étape nécessite son profil et ses accès. Le premier succès arrête la séquence. Un tunnel qui ne répond plus continue comme décrit dans « Reprise en Automatique ». |
| WireGuard | WireGuard direct uniquement. |
| OpenVPN | OpenVPN uniquement, sur sélection manuelle. |
| AmneziaWG | AmneziaWG 3.1 uniquement, aux emplacements compatibles. |
| Furtif | WireGuard via les entrées furtives, dans l’ordre de l’API. Aucun essai direct. |

**Préparation.** Dès que la session autorise l’accès VPN et que l’API a
fourni le catalogue et les appareils, `lib/app_controller_preparation.dart`
prépare les profils en arrière-plan, quel que soit le mode choisi. L’app
réévalue les besoins au retour au premier plan et à l’actualisation des
données du compte. Si l’utilisateur se connecte pendant l’inscription du
premier appareil, la connexion attend le rattachement en cours pour éviter
deux inscriptions. Si l’API l’a inscrit et qu’une écriture locale échoue ensuite,
elle continue avec cet appareil, l’écrit de nouveau et affiche l’erreur de
stockage si elle dure. Une fois WireGuard prêt, Automatique attend les autres
profils 5 s, ou 10 s quand l’API a déjà accepté AmneziaWG et que son nœud
l’active encore ; la préparation continue, et ce qu’elle obtient sert à la
connexion suivante. La préparation ne démarre aucun tunnel.

**Liste des appareils en doute.** Un profil préparé n’est réutilisé que si la
liste des appareils en mémoire le confirme. Cette liste est mise en doute
(`VpnDeviceDoubt`) :

- pendant et après une demande qui crée, déplace ou retire l’appareil ou l’un
  de ses profils, tant que son issue est inconnue (annulation, réponse perdue,
  erreur du serveur). Un refus de l’API ne change rien ;
- quand aucun serveur n’a répondu à un démarrage WireGuard, AmneziaWG ou
  Furtif, ou quand l’application revient au premier plan pendant une
  reconnexion ;
- quand l’API ne connaît plus l’appareil pour ses entrées furtives.

Seule une lecture demandée après ce moment lève le doute. L’app la fait en
arrière-plan, au plus une fois toutes les 30 s et jamais avant le délai imposé
par l’API ; entre-temps, elle ne prépare rien. Une connexion la fait elle-même avant de partir d’un profil préparé, et
l’attend 5 s au plus : une API injoignable ne l’empêche pas de partir. Cette
limite vaut pour tout ce qu’une connexion attend de l’API avant un profil
préparé : l’accès à renouveler (compté depuis l’envoi de la demande, même par
une autre action), la liste, les configurations redemandées et les accès
furtifs échus. Dès qu’une de ces attentes reste ou finit sans réponse (délai
passé, réseau qui abandonne), la connexion n’attend plus rien de l’API
(`IpActivationAttempt.apiSilent`) : seules des réponses reçues, même lentes, se
suivent. La demande continue : un accès reçu ensuite est adopté, un refus
termine la session. Sans profil préparé utilisable, la connexion attend l’accès
(25 s au plus) avant d’interroger l’API. Un invité à moins de deux
minutes de la fin de sa session suit la même règle : son renouvellement resté
5 s sans réponse n’arrête plus un profil préparé, si le téléphone voit un
réseau. La nouvelle session, qui retirerait la connexion en cours, attend que
celle-ci se termine (`_GuestRenewal.overtakenBy`), ou la rejoint si elle doit
elle-même enregistrer l’appareil de nouveau. Reçue pendant que la connexion relit
encore les choix ou la liste des emplacements, elle attend de même la fin de cette
relecture, puis elle est enregistrée et la connexion continue avec elle ;
« Annuler » reste possible jusqu’au bout. Un refus tardif termine la session
et le démarrage en cours. Sans démarrage en cours (après « Annuler » ou un
départ qui a échoué), ou une fois le tunnel établi, il est seulement annoncé :
la prochaine connexion redemande l’accès et termine la session s’il est encore
refusé. Après
deux démarrages de suite sans réponse, les configurations WireGuard et
AmneziaWG sont aussi redemandées, car le serveur a pu changer de clé ou
d’adresse.

Si la première lecture de la liste est encore en cours quand le compte s’ouvre,
puis échoue, l’app la redemande en arrière-plan à la fin du délai imposé par
l’API (30 s sans délai), puis au plus une fois toutes les 30 s. Un échec déjà
connu à l’ouverture donne seulement un avis. Ces relectures s’arrêtent quand
l’app est cachée, ou quand une connexion ou une relecture à la main est en cours
à leur échéance : la liste est ensuite relue par une connexion, à la main, ou au
retour au premier plan une fois le délai de l’API passé.

Un appareil que l’API a créé pour une action annulée entre-temps occupe une
place : son identifiant est gardé, sans démarrer de tunnel. Si la réponse à une
création AmneziaWG est perdue et que la liste contient des appareils, l’app
n’inscrit pas WireGuard en arrière-plan : ce serait un second appareil. La
connexion suivante présente la même clé AmneziaWG. Le signe en est cette clé,
rangée avant l’envoi alors qu’aucun appareil n’est connu ici
(`hasAmneziaIdentity`, qui ne crée rien) : la règle tient aussi après la mort
du processus, et vaut de même après un refus. Un stockage illisible ne prouve
rien, et l’app n’inscrit rien. Limite : une connexion demandée avec WireGuard
ou OpenVPN avant toute connexion AmneziaWG inscrit bien un second appareil.

Si la liste ne contient plus l’appareil courant, un avis le dit une fois.
L’app ne l’inscrit de nouveau qu’à la connexion suivante demandée par
l’utilisateur, et elle n’arrête pas le tunnel en cours.

1. Pour un nouvel appareil, l’app inscrit WireGuard à l’emplacement choisi.
   Sur un appareil existant, elle réutilise son identifiant et rattache
   WireGuard si nécessaire via `POST /v1/devices/{id}/profiles/wireguard`.
2. À un emplacement compatible, elle prépare le profil AmneziaWG sur le
   même appareil via `POST /v1/devices/{id}/profiles/amneziawg`. Les deux clés
   sont distinctes et les deux profils occupent ensemble une place dans le
   quota. La préparation ne déplace aucun appareil.
3. Dès que WireGuard est actif, l’app peut obtenir ses entrées furtives.
   Cette demande est indépendante du succès d’AmneziaWG. Une entrée
   furtive mène au nœud du profil WireGuard de l’appareil, y compris
   lorsqu’elle utilise un relais.

**Disponibilité de Furtif.** Le moteur
[Xray-core](NATIVE_DEPENDENCIES.md#moteur-furtif-xray-core) doit atteindre
la version minimale de l’offre (`min_version`). L’app tient compte des
emplacements annoncés (`location_ids`), de l’appareil courant et des
accès encore valables (`valid_until`). Si le mode enregistré est Furtif
et qu’il est indisponible, la connexion échoue sans changer de mode.
Trois états en découlent (`_stealthOffer`) :
- refusé : application sans moteur, moteur trop ancien, appareil refusé,
  connexion au compte exigée, API sans ce mode ou offre fermée
  (`available: false`). Le choix et « Se connecter » sont inactifs ;
- inconnu : offre pas encore lue, ou `409 stealth_unavailable` sans accès encore
  valables. Le choix reste actif et la connexion suivante redemande l’offre ou
  les entrées. L’app ne propose ni n’utilise Furtif d’elle-même ;
- offert.

Un moteur trop ancien (minimum de l'API plus
élevé, ou `409 stealth_engine_outdated`) fait afficher dans les options qu'une
mise à jour est nécessaire. Les deux liens de mise à jour ouvrent la fiche
Google Play si Android identifie Play comme installateur. Sur Fire TV, pour
un APK installé directement ou si l'installateur est inconnu, ils ouvrent le
guide des APK du projet en français ou en anglais. Le guide indique les
canaux de mise à jour et les contraintes de signature. Ce choix du lien ne
change pas les droits de facturation.

**Offre et accès.** À chaque ouverture de session, démarrage et retour
au premier plan, l’app vérifie l’offre par `GET /v1/me/stealth`. Un
`404` indique une API antérieure au mode furtif. Un
`409 account_login_required` suspend l’offre jusqu’à une lecture réussie.
Sur erreur temporaire, l’app conserve les informations disponibles.

Avec une offre compatible (`available: true`, version du moteur suffisante),
l’app demande les entrées par `POST /v1/devices/{id}/stealth` pour l’appareil,
l’emplacement et la destination WireGuard (`IPv4:51820`). Elle renouvelle
les entrées quand la cible change ou à partir de `refresh_after`, par le
tunnel s’il est ouvert. Elle cesse de les utiliser à `valid_until`. Aucune
demande ne part pendant une migration d’emplacement.

Après l’échec de tous les candidats (`stealth_handshake_timeout`), l’app
peut anticiper le renouvellement une fois. Si les mêmes entrées et les
mêmes identifiants reviennent, elle attend `refresh_after`.

| Réponse à la demande d’entrées | Traitement |
| --- | --- |
| `404` ou `409 device_not_wireguard` | Effacer les accès et suspendre les demandes pour cet appareil. |
| `409 stealth_unavailable` | Conserver les accès encore valables. Réessayer à la connexion ou au changement d’emplacement suivant : « Se connecter » reste actif. |
| `409 stealth_engine_outdated` | Inviter à mettre à jour l’app et suspendre les demandes avec ce moteur. |
| `409 account_login_required` | Appliquer la même règle que pour l’offre. |
| `invalid_json` ou `invalid_stealth_request` | Bloquer la répétition de la demande invalide. |
| `409 account_changed_concurrently` | Renvoyer la même demande, deux fois au plus, une seule pendant une connexion Automatique. |
| `429` | Respecter `Retry-After`, attendu sur place jusqu’à cinq secondes. S’il manque, renvoyer deux fois au plus, puis attendre 60 s. |
| Erreur temporaire du serveur | Renvoyer deux fois au plus, puis garder les accès valables pour une tentative ultérieure. |
| Erreur du réseau | Garder les accès valables pour une tentative ultérieure. |

**Cache chiffré.** Les configurations WireGuard et AmneziaWG sont stockées
séparément dans la portée du compte. Pour réutiliser un profil préparé,
Android vérifie le protocole, le compte, l’appareil, l’emplacement et
l’empreinte de la clé locale correspondante. Ces deux configurations
restent distinctes du dernier profil de connexion validé pour la tuile et
la reprise système. Si le serveur confirme le retrait d’un profil, l’app
écarte sa configuration. Le retrait de WireGuard invalide également les
entrées furtives associées.

Pour les entrées furtives, Flutter vérifie la réponse puis en remet le corps
brut au natif, qui la vérifie de nouveau (même `device_id`, appareil courant), la
rattache à la cible et la range, chiffrée, dans le créneau
`fuzevpn.stealth.current` de la portée du compte, avec les secrets porteurs qui
ouvrent les entrées (UUID VLESS, clé publique et `short_id` REALITY). Flutter
n'en relit que des métadonnées : emplacement, destination, `refresh_after`,
`valid_until` et une empreinte. Ce créneau, unique par compte, fait partie de la
session : la purge de fin de session l'efface. Il l'est aussi quand l'appareil
courant change ou est effacé, quand l'identité du compte est supprimée, après
un `404` ou un `409 device_not_wireguard`, et quand l'enregistrement relu est
illisible.

**Ordre des entrées.** Le pair WireGuard envoie ses datagrammes au moteur
Xray local sur `127.0.0.1`. Chaque nouvelle séquence furtive commence à la
première entrée de la réponse (`policy.order: as_listed`), même si le dernier
succès passait par un relais. Le client parcourt les entrées dans cet ordre,
le nœud d’abord puis les relais. Pour chaque entrée, il essaie REALITY sur
TCP brut (`vless-reality-raw`) puis XHTTP (`vless-reality-xhttp`) quand
proposé. Pour chaque transport, IPv4 précède IPv6 si l’entrée dispose
d’IPv6 et que le réseau physique a une route IPv6 par défaut. Les trois
entrées possibles donnent au plus douze candidats. Si aucun port local
n’est libre, Furtif échoue avec `stealth_engine_unavailable`. En Automatique, un
moteur Furtif qui ne démarre pas ou des accès expirés entre-temps laissent leur tour
aux étapes qui restent ; sans autre étape, ou si aucune ne répond, ce code est celui
de l’échec. Une reprise que ces étapes laissent sans réponse est réessayée.

**Connexion et gel initial.** Chaque essai direct et chaque candidat
furtif disposent d’environ 8 s après démarrage pour obtenir une poignée
de main du pair attendu. En mode furtif, le compteur de réception de la
sortie Xray permet d’écarter un paquet tardif du chemin précédent. Une
fois la poignée de main obtenue, le pont publie l’état connecté. Une
connexion furtive porte `transport: stealth`. L’interface indique le mode
utilisé, même avec la préférence Automatique.

Juste après la connexion, le pont surveille la progression du trafic reçu.
Au besoin, il lance en arrière-plan des sondes HTTPS sans authentification
vers `GET /healthz` à travers le réseau VPN du profil, au début du suivi,
puis après 5 et 10 s. Le statut HTTP n’entre pas dans la preuve de connexion.
Si les envois restent sans réponse pendant environ 15 s, le client considère
l’essai comme bloqué et passe au prochain essai possible sur la même interface
(voir « Reprise en Automatique »). Un tunnel au
repos sans envoi, un relevé de compteurs manquant ou un seul relevé sans
réponse ne suffisent pas à conclure à un gel, et le temps de veille de
l’appareil ne compte pas. Pendant une même séquence furtive, le pont poursuit
au candidat suivant, dans le même tunnel. Un changement de réseau interrompt ce suivi initial :
le tunnel a de nouveau environ 15 s pour recevoir une réponse par le nouveau chemin. Une autre
commande qui se prépare sans encore arrêter ce tunnel ne l’interrompt pas.
Le tunnel n’est pas arrêté pour autant : il passe en « Reconnexion… », son
interface retient le trafic, et la reprise du VPN permanent reste prête. La
réponse à une poignée de main n’est pas une réponse aux envois : certains
réseaux laissent passer les poignées de main et rien d’autre.
Les [essais sur téléphone](DEVELOPMENT.md#essais-sur-téléphone) doivent
encore permettre d’ajuster ces deux délais.

**Mémoire des blocages.** Le pont retient en mémoire les échecs de
WireGuard direct et d’AmneziaWG pour le compte, l’appareil, l’emplacement
et le réseau physique en cours, seulement quand une autre étape de la même
connexion réussit sur ce même réseau. Si toute la séquence échoue, le nœud ou
le réseau était peut-être en panne : le pont ne retient rien et oublie les
blocages déjà notés. La reprise d’un tunnel qui avait déjà fonctionné ne note
rien non plus. Une connexion gelée dès son suivi initial note aussi les étapes
essayées sur son interface, Furtif compris, quand aucune n’a répondu et qu’une
étape autorisée demande une autre interface : la connexion suivante commence par
celle-ci. Si elle échoue à son tour, tout est oublié. Si le tunnel gelé finit par
répondre, ce qu’il avait noté est oublié : le nœud était en panne. « Annuler », une
autre commande ou un changement de réseau avant la fin de ces essais ne laisse rien
noter. Ils durent environ 15 s, plus 8 s par candidat Furtif, soit près de deux
minutes avec douze candidats. Au prochain démarrage, Automatique commence par
les étapes qui ne sont pas bloquées et n’essaie les autres qu’après leur échec. Parmi
elles, la dernière qui a réussi passe en premier : après un passage à Furtif dans le
tunnel gelé, la connexion suivante repart de Furtif, avant AmneziaWG qui n’a pas été
essayé et pourrait geler à son tour. Un changement de réseau physique Android
(`INTERNET` et `NOT_VPN`), la perte puis le retour du réseau ou 24 h
écoulées depuis le premier blocage rétablissent l’ordre initial. Un
redémarrage du processus efface aussi cette mémoire. Les échecs hors
réseau ou pendant un changement de réseau ne marquent aucune étape. Un essai pendant lequel le
réseau par défaut a changé est refait une fois depuis la première étape, même si
la liste des réseaux est restée identique. En Automatique, cette règle couvre
aussi le refus du moteur Furtif lors du dernier essai, y compris si celui-ci
partage un appel avec WireGuard direct. Une erreur de configuration ou des
accès expirés en fin de séquence ne déclenchent aucune relance. Quand les deux lectures identifient
le même réseau par défaut, des données mobiles venues ou parties à côté du
Wi-Fi ne font rien refaire. Si l’une des lectures est inconnue, la génération
de l’inventaire physique sert de repère. Une sélection manuelle ignore ces blocages.
Le pont ne conserve aucun
SSID ni aucun rang de relais pour les prochains essais.

**Reprise du tunnel.** En cas de perte du réseau physique, la reprise
furtive repart du premier candidat. Elle relit les accès conservés,
y compris ceux renouvelés depuis le dernier démarrage. Sans preuve, elle
essaie le candidat suivant après environ 8 s et applique une attente
croissante après chaque tour complet, remise à zéro sur un autre réseau ; le temps
de veille de l’appareil ne compte pas. Un refus de lecture reporte la tentative
sans avancer dans le tour. Le pont commence la fenêtre d’observation dès qu’il
constate l’ouverture du candidat. Si le moteur termine après l’expiration de
l’appel, le pont attend son résultat avant de demander une autre bascule.
Si la liste change, le tour reprend au premier candidat de cette liste.
Les sondes reprennent à l’ouverture de chaque candidat. Sans elles, un téléphone
au repos ne recevrait aucune donnée pendant sa fenêtre, même par un candidat
qui passe. En mode Furtif manuel, si aucun accès n’est utilisable, le tunnel
existant reste en place. Après la première fenêtre de 8 s, chaque nouvelle
lecture sans accès utilisable ajoute aux 8 s une pause de 5 s, puis 10 s,
20 s, 40 s et enfin 60 s. Une ouverture réussie ou un changement de réseau
réinitialise cette attente (voir « Reprise Stealth sans accès utilisable »
dans les [corrections de reprise](#corrections-de-reprise-02774013)).

**Reprise en Automatique.** WireGuard direct et Furtif partagent un seul moteur.
Quand un réseau est présent et que le tunnel reste sans réponse pendant environ
15 s, le pont fait donc passer ce même tunnel de l’un à l’autre : seule
l’adresse du pair change, l’interface et ses routes ne bougent pas et rien ne
sort du VPN. En Furtif, chaque candidat a d’abord sa fenêtre. Un changement de
réseau pendant ce tour en fait recommencer le compte. Le retour au nœud peut
alors attendre un tour entier de plus. Si la liste relue reste la même et que
la dernière fenêtre se termine sans réponse, le pont revient au nœud sans
rouvrir le premier candidat. Il recommence après une pause de 5 s, doublée
jusqu’à une minute, ou dès que les réseaux changent. Un protocole choisi à la
main ne change jamais. L’état reste « Reconnexion… » d’un bout à l’autre,
l’état de reprise système reste prêt, et « Annuler », la tuile, la fin de
session et la perte du service VPN gardent leur effet immédiat.

AmneziaWG demande un autre moteur, donc une autre interface Android. Or Android
laisse sortir des paquets hors du VPN chaque fois qu’une interface en remplace
une autre, quel que soit l’ordre (mesures dans
[Remplacement d’une interface VPN](#remplacement-dune-interface-vpn)). Un tunnel
annoncé « Connecté » ne passe donc jamais de lui-même à AmneziaWG, et un tunnel
AmneziaWG ne passe jamais de lui-même à WireGuard ou à Furtif, même quand la
connexion a gelé dès son suivi initial. **Limite assumée :** sur un réseau qui ne
laisse passer que l’autre moteur, il reste en « Reconnexion… », trafic retenu,
jusqu’à « Annuler » puis « Se connecter ». Après un gel initial, cette nouvelle
connexion commence par l’étape qui n’a pas pu être essayée, à condition que le
tunnel ait eu le temps d’essayer les autres (voir « Mémoire des blocages »).

**Tuile, VPN permanent et reprise système.** Le dernier profil validé
conserve le mode demandé. Quand Automatique démarre depuis le profil
WireGuard, la tuile et la reprise conservent ce point de départ même
après un succès par AmneziaWG ou Furtif. Elles suivent le même ordre
de tentatives en tenant compte des blocages encore mémorisés.
Si seul AmneziaWG est prêt au premier démarrage, le profil chiffré
conserve le choix Automatique. Dès qu’un profil WireGuard est prêt sur
le même nœud, la tuile et la reprise le réintègrent à la séquence.
Pour un profil Furtif sans accès utilisable, la tuile invite à ouvrir
l’app et la reprise système signale `stealth_entries_unavailable`.
La préparation d’un profil ne remplace jamais ce dernier succès. Elle le
retire de la tuile, dans la même écriture, quand le serveur a donné au
même appareil un profil pour un autre emplacement : le nœud de l’ancien
ne connaît plus l’appareil, et la tuile invite à ouvrir l’app jusqu’à la
prochaine connexion réussie. Une activation OpenVPN pour un autre
emplacement en retire de même un profil WireGuard ou AmneziaWG. Une
migration acceptée par le serveur l’en retire aussi, quel que soit son
protocole, dès qu’elle est enregistrée : le serveur la termine même si
l’utilisateur annule la connexion.
Avant d’envoyer une demande qui peut déplacer l’appareil (inscription à un
autre emplacement ou migration), l’app retire de la tuile le profil de
l’ancien (`leaveQuickTilePlace`). Une annulation, une réponse perdue, un délai
dépassé ou la mort du processus la laissent ainsi inviter à ouvrir l’app.
Seule la preuve que rien n’a bougé (refus de l’API, manque de capacité, ou
requête jamais partie) rend ce profil à la tuile (`keepQuickTilePlace`), sauf
si elle a changé entre-temps, même pendant l’attente du stockage. Le pont ne le
garde qu’en mémoire, et ne l’oublie qu’une fois rendu : un retrait ou un retour
que le stockage refuse peut être redemandé. Le même retrait redemandé plus de
cinq secondes après son refus est tenu pour une autre demande : la première a pu
partir depuis et déplacer l’appareil, et rien n’est rendu.

Chaque retrait du profil, y compris dans l’écriture d’une migration, invalide
un appui en attente. Le pont vérifie la révision du profil au déverrouillage,
après les lectures locales et avant d’admettre le démarrage du moteur.
Pendant l’attente du service et la connexion, tout retrait annule encore
l’appui. Le pont arrête un moteur déjà lancé sans réinscrire l’ancien profil.
La commande peut renouveler le certificat OpenVPN au même emplacement.

La tuile prête nomme le mode demandé par son profil. Elle affiche
« Automatique » même si seul AmneziaWG était prêt à la dernière connexion.
Une fois le tunnel établi, elle indique le transport utilisé. En cas
d’interruption, la tuile conserve ce transport et précise séparément
« Automatique » quand un appui relancera ce mode. Si Android refuse la
notification juste après l’état connecté, la tuile et la notification d’erreur
gardent le nom du transport qui avait établi le tunnel.

**Connexion sans API.** Depuis l’app, `connectPreparedProfile` peut
démarrer un profil préparé avec une session locale utilisable et une
identité correspondante. Les étapes directes d’Automatique restent
possibles sans entrées furtives. Si seul le profil AmneziaWG est prêt,
Automatique peut utiliser ce profil. Le choix Furtif exige toujours des accès
valides pour l’appareil, l’emplacement et l’endpoint du profil WireGuard.
Un cache incohérent ou absent ne permet jamais d’emprunter la configuration
d’un autre appareil ou d’un autre nœud. OpenVPN conserve son parcours de
certificat et de renouvellement séparé.

Quand l’échec d’une requête mène à un démarrage sans API, seule une panne du
réseau l’autorise : DNS, connexion, TLS, échange HTTP ou délai dépassé
(`ApiNetworkException`). Une réponse du service, même invalide, l’exclut. Une
erreur interne du client HTTP (étape `client` de la référence) aussi : elle
garde la session, ne dit rien du réseau et affiche « Service indisponible ».

Au démarrage à froid, si une erreur réseau empêche la lecture de
`GET /v1/me`, ou le renouvellement d’un accès expiré qui la précède,
l’écran de restauration peut proposer de se connecter à l’emplacement
enregistré. Un service qui ne dit rien ne le retient pas plus de 5 s, au
démarrage comme après « Réessayer » : la proposition apparaît, et la demande
continue jusqu’à son propre délai. Sa réponse, même tardive, garde tous ses
effets : le compte accepté s’ouvre, après la fin d’un démarrage déjà demandé,
ou redemandé après « Annuler » ; un refus retire la proposition, et rien ne
démarre après lui. Un démarrage qui relit d’abord les choix que le stockage avait
refusés compte dès l’appui sur « Se connecter » : ni le compte accepté ni un
service occupé pendant cette relecture ne l’annulent. Si les choix relus n’ont pas
de profil préparé, la page le dit, sauf si le service a accepté ou refusé le compte
entre-temps. Un service occupé pendant un démarrage, puis muet, ne laisse pas la
page sans bouton si ce démarrage échoue : les 5 s comptent aussi pendant lui, et la
proposition revient dès sa fin. Si le tunnel est monté avant que cette première demande n’abandonne, `/me` est relu à travers
lui dès qu’elle a fini. La session locale doit être encore utilisable, liée au compte de
l’appareil, sans migration en attente. Une session renouvelable le reste après
l’expiration de son accès d’une heure (voir
[Sessions renouvelables](#sessions-renouvelables)) ; tant qu’aucun
renouvellement n’a abouti, seul le natif sait si elle l’est, et
`readPreparedTarget` refuse une session terminée. Si le service répond au
renouvellement (429 ou 5xx, par exemple), rien n’est proposé : le pont joint
alors toujours un délai d’au moins une seconde, même pour `Retry-After: 0`, et
son absence signifie que la dernière requête est restée sans réponse. `readPreparedTarget`
renvoie uniquement les identifiants de compte, d’appareil et d’emplacement
et le nom de l’emplacement. Le pont vérifie de nouveau la cible au démarrage
du tunnel. L’app relance la lecture de `/me` après la poignée de main.
Un refus explicite du service exclut ce parcours : celui du compte (`4xx`,
hors `429`) jusqu’à la prochaine ouverture de l’app, et celui d’un service
occupé ou en panne (`429`, `5xx`) pour cette lecture seulement. Une panne du
réseau à l’essai suivant propose donc la connexion.

## Sessions renouvelables

Le serveur convertit la session de 30 jours d'un compte personnel en un accès
d'une heure et un droit de renouvellement de 365 jours (contrat
`session-renewal` de l'API). Le natif est le seul à faire tourner les jetons ;
Dart ne voit jamais le jeton de renouvellement.

- **Stockage.** L'accès garde son format `{access_token, expires_at}`. Deux
  créneaux propres au compte s'y ajoutent, purgés en fin de session :
  `fuzevpn.session.refresh` (droit de renouvellement) et
  `fuzevpn.session.renewal_pending` (demande en attente : route, jeton
  présenté, `request_id`). Les déconnexions que le serveur n'a pas encore
  confirmées vont dans `fuzevpn.session.logout_pending` (global, huit au plus),
  que la purge de fin de session ne touche pas.
- **Rotation (`SessionRenewal`).** La demande est enregistrée avant l'envoi et
  renvoyée à l'identique après un délai dépassé, une réponse perdue ou un
  redémarrage. Tant que le disque la refuse, rien ne part, à aucun essai. Un
  couple reçu que le disque refuse sert quand même, car l'ancien ne vaut plus rien
  pour le serveur ; après un redémarrage, la demande enregistrée le redonne. Le nouveau couple, la suppression de la demande et le
  déplacement de la reprise système vers le nouvel accès forment une seule
  écriture atomique. Un seul `SessionRenewal` par processus (celui du pont,
  unique) et son verrou de renouvellement sérialisent conversion et
  renouvellement : une demande en attente est toujours reprise avec son propre
  `request_id`, jamais doublée par une autre. Ce verrou précède toujours le
  verrou du tunnel, et un chemin qui tient déjà le verrou du tunnel ne l'attend
  jamais. Une rotation retire aussitôt l'accès précédent : quand le
  renouvellement d'un certificat OpenVPN sans Flutter reçoit un `401` pour
  l'accès gardé, une rotation restée sans réponse est reprise (même
  `request_id`) et le renouvellement renvoyé une fois avec le nouvel accès ;
  si un autre renouvellement tient le verrou, la tentative échoue comme sans
  réseau et une reprise réessaie plus tard. Les échéances (accès, droit,
  `Retry-After`) se jugent sur la durée annoncée par le serveur et une horloge
  monotone qui compte la veille profonde (`elapsedRealtime`), pas sur
  l'horloge de l'appareil.
- **Canal.** Dart appelle `sessionUpgrade` après l'établissement d'une session
  personnelle (jamais pour un invité), `sessionEnsureFresh` au démarrage, au
  retour au premier plan, avant les opérations principales et, avec `force`,
  une seule fois sur un `401`. Une rotation retire aussitôt l'accès précédent :
  ce renouvellement forcé nomme l'accès refusé (`refused_access_token`), le
  natif n'en fait aucun si la session en tient déjà un autre et renvoie
  celui-ci, et Dart partage un seul renouvellement entre les `401` reçus pour un
  même accès. Une demande ordinaire rejoint de même celle déjà en cours pour la
  session, au lieu d'attendre derrière elle. Un échec transitoire garde la session locale ; seuls un refus
  (`session_unauthorized`) ou un droit expiré (`session_refresh_expired`) la
  terminent. Une session personnelle que le natif n'a pas encore décrite
  (conversion en échec passager au démarrage) n'est pas jugée sur la date ni sur
  un `401` de son seul accès : Dart demande d'abord au natif si elle se
  renouvelle. Si le stockage du téléphone refuse la lecture ou l'écriture d'un
  renouvellement, l'avis nomme le stockage, pas le réseau, sur la page de
  l'abonnement aussi.
- **Déconnexion.** Avant l'effacement d'une session (invitée ou restreinte
  comprise), Dart appelle `sessionLogout` avec l'accès qu'il tient. Sans
  attendre le verrou du tunnel ni celui de renouvellement, le natif écrit la
  déconnexion à présenter : le jeton de renouvellement stocké (toute génération
  suffit), sinon cet accès et l'accès stocké s'il diffère, avec le dernier
  jeton de renouvellement reçu par le processus quand celui stocké est
  illisible. Une session encore en attente de son admission est présentée de même.
  Il répond `queued` une fois l'écriture faite,
  puis l'envoie sur un réseau physique si un tunnel de l'app existe (il
  s'arrête dessous), sinon par la route par défaut. Tout `2xx` la termine, un
  `401` (en-tête absent, défaut du client) l'abandonne ; toute autre issue la
  garde, renvoyée après 5, 10, 20… 300 s tant que le processus vit, puis au
  démarrage suivant. S'il n'a rien pu écrire, le natif répond `unsent` et Dart
  envoie lui-même la déconnexion avec son accès. Rien n'est affiché :
  l'effacement local ne dépend pas du serveur. Quand la session n'a pas pu être
  relue au démarrage, Dart demande la même chose sans compte ni accès : le natif
  prend le compte actif. « Réessayer » la relit, puis peut attendre son
  renouvellement ou son remplacement : la page de restauration et « Se
  déconnecter » restent là jusqu'à son admission, la déconnexion porte alors
  l'accès lu, et un retour dans l'app n'ouvre aucune autre session. Une session
  que le serveur vient d'ouvrir et que l'app n'adopte pas (écriture refusée,
  utilisateur parti entre-temps, compte non admis) est déconnectée avec l'accès
  reçu ; pour Google, l'annulation de l'intention le fait déjà.
- **Natif seul.** Une session est utilisable localement si son accès est
  valable ou si son droit de renouvellement l'est : la tuile, la reprise
  système et la reprise OpenVPN fonctionnent après une heure sans l'app. Pour
  un invité, sa credential tient lieu de ce droit : elle rouvre sa session
  avant le renouvellement d'un certificat OpenVPN, ou une fois après un `401`
  à celui-ci (voir [Contrat HTTP](GUEST_ACCOUNTS.md#contrat-http)).
- **Côté Dart.** L'identité d'une session survit à la rotation de son accès ;
  une nouvelle session reste reconnue comme différente. La facturation et le
  diagnostic obtiennent un accès frais avant leurs envois.
- **Serveur sans le contrat.** Un `404` à la première conversion garde la
  session classique, réessayée au démarrage suivant.

## Stockage et confidentialité

Les jetons, identités et préférences persistantes passent par des opérations
Android typées. Le canal Flutter/Kotlin n'accepte pas un nom arbitraire de clé
de stockage. Les données sensibles sont chiffrées avec AES-GCM et une clé
protégée par Android Keystore. Les portées compte/appareil empêchent la reprise
d'une opération dans une autre session. Une portée de compte est nommée par une
empreinte de son identifiant, jamais par l'identifiant lui-même. L'indication
« adresse e-mail à confirmer » y est rangée et part avec la session ; celle
qu'une version précédente rangeait sous une clé globale nommée par le compte
est déplacée à sa première lecture, tant que la session admet des écritures,
et cette lecture efface aussi ces anciennes clés pour tous les comptes. Une fin
de session les efface également, tout comme un démarrage sans compte connecté.

Android garde en mémoire une écriture que le disque a refusée. Pour ce qui ne sert
qu'une fois enregistré, le stockage revient donc à la dernière valeur enregistrée :
clés privées WireGuard et AmneziaWG, demande de signature OpenVPN, demande de
renouvellement de session, identifiant secret d'un invité, apps exclues, favoris
et compteur des demandes d'avis Play.
Sans cela, l'essai suivant enverrait au serveur une valeur que le téléphone perdrait
avec le processus : un appareil fantôme, ou une session fermée. Une réponse déjà reçue
du serveur et un choix d'interface restent au contraire appliqués, et une écriture
suivante les enregistre (`SecureStorageKeyPolicy.isConfirmedRecord`).

Le stockage chiffré refuse parfois un accès un instant, sans rien perdre : Keystore
occupé, écriture que le disque ne prend pas. Chaque lecture et chaque écriture que
Flutter demande est alors refaite après 150 ms, 350 ms puis 1 s
(`lib/core/storage_retry.dart`), tant que la session, l'appareil ou le choix qu'elle
sert est toujours là : ce qui a été annulé ou changé pendant une pause n'est jamais
écrit ensuite. Une action et la réponse du serveur qu'elle garde ne sont donc pas
perdues pour un seul refus. Un refus plus long est dit, comme décrit dans chaque
section, et les accès suivants ne sont plus attendus : cela cesse dès que le stockage
répond, ou dix secondes après son dernier refus, car rien ne lui a peut-être été
demandé depuis. La demande faite à Android avant un tunnel est refaite aussi, sans
montrer deux fois l'information sur le VPN ; « Se déconnecter » y met fin.
Les commandes du tunnel n'en font pas partie : le pont redemande alors lui-même au
stockage. Une valeur perdue pour de bon (`secure_storage_corrupt`) n'est jamais
redemandée.

Une clé Android Keystore peut être toujours là, mais abîmée : chaque lecture et
chaque écriture échoue, avec l'erreur que rend aussi un Keystore occupé
(`StorageKey`). Elle n'est tenue pour perdue que si elle échoue encore avant et après
l'essai d'une clé neuve, créée puis effacée aussitôt, qui fonctionne, et si Android
la déclare abîmée (Android 13 et suivants) ou si un processus précédent avait déjà
fait ce constat, sans aucune réussite depuis. Une réussite que le disque refuse de
noter compte aussi : la suivante l'enregistre. Une fois la perte prouvée, les lectures
disent la clé disparue : la session est à rouvrir et la mention VPN à accepter de
nouveau. L'écriture suivante crée une clé neuve. Dans le doute, la panne reste
passagère et rien n'est effacé. La clé P-256 d'une identité OpenVPN est jugée de la
même façon, avec une clé d'essai du même genre : perdue, elle est renouvelée avec son
certificat.

Un Keystore ou un disque occupé refuse un accès, puis sert le suivant. Chaque accès au
stockage chiffré, comme chaque demande faite au Keystore pour une clé OpenVPN, est donc
refait après 150 ms, 350 ms puis 1 s avant que son refus soit dit (`StoragePatience`).
Un seul refus ne termine ainsi ni une connexion, ni un tunnel qui marche, ni un clic sur
la tuile, ni une préparation, ni une déconnexion, et n'y change rien. Une valeur abîmée,
une clé disparue et toute autre erreur passent aussitôt. Le fil principal n'attend jamais,
et aucun verrou qu'il prend n'est tenu pendant ces attentes. Le rendu de la tuile et la
relecture des apps exclues entre deux tunnels n'attendent pas non plus ici, et
l'enregistrement de cette liste attend sans retenir un changement de tunnel.
Un refus qui dure davantage est dit avec le code du stockage
(`secure_storage_read_failed` ou `secure_storage_write_failed`). Les accès suivants du
même genre (lecture, écriture, effacement) ne sont alors tentés qu'une fois : les attentes
d'une opération qui en fait plusieurs ne s'additionnent pas. Cela cesse dès que l'un d'eux
réussit, ou dix secondes après le dernier refus, car rien ne lui a peut-être été demandé
depuis. Une clé OpenVPN peut être abîmée seule : ses refus ne disent rien du stockage, ni
ceux du stockage rien d'elle. Une reprise OpenVPN et une restauration ont leurs propres
pauses : leur essai qui suit un refus du stockage n'attend rien de plus tant que celui-ci
ne répond pas, et ne retient pas un arrêt demandé entre-temps. Un tunnel qui se termine, arrêté ou perdu, n'est jamais
montré connecté pendant ces attentes. « Se déconnecter » n'attend rien non plus tant que son
tunnel est en place : l'app lit juste avant la protection d'Android, et l'état de reprise n'y est
alors lu qu'une fois ; un refus passager y laisse ce qui était affiché. Une connexion demandée par l'utilisateur dont la preuve ne peut
toujours pas être enregistrée finit avec ce code. L'état lu sans tunnel est rendu quand
même : seul le suivi d'une révocation OpenVPN y garde sa dernière valeur connue. Une
marque de révocation illisible pour toujours ne cache pas non plus cet état et ne retient
pas l'ouverture du compte au démarrage de l'app (`getOpenVpnRevocation` n'annonce alors
aucune révocation) : elle refuse seulement OpenVPN sur cet appareil.

Pour chaque compte, Android génère et chiffre localement deux clés privées
X25519 distinctes, une pour WireGuard et une pour AmneziaWG, lors de la
préparation de chaque profil. Seules les clés publiques sont envoyées à
l’API. La clé P-256 OpenVPN est non exportable. Le fournisseur XKey amont
délègue les signatures à Keystore. Activation, CSR, certificat, profil et clé
`tls-crypt-v2` ne doivent pas entrer dans des journaux, captures ou rapports.
Le raccourci de reprise référence l'identité chiffrée sans dupliquer ces secrets.
Les profils préparés et les accès furtifs, secrets porteurs compris, ont
leurs propres créneaux chiffrés dans la portée du compte et partent avec
la session (voir [Mode furtif et protocole Automatique](#mode-furtif-et-protocole-automatique)).

La déconnexion du compte retire le jeton et conserve l'identité chiffrée du
compte pour retrouver le même appareil ; une révocation réussie efface les
secrets concernés. Le manifeste désactive la sauvegarde de l'application et le
trafic en clair. Une politique de build vérifie les permissions du manifeste
fusionné avant l'empaquetage.

## Diagnostics

Le pont Android identifie le tunnel par `amneziawg` pour l’interface.
Le schéma de diagnostic v1 accepte `wireguard`, `openvpn` et `unknown`.
Les rapports manuels et automatiques utilisent donc `unknown` pour
AmneziaWG. Ils excluent les clés et les paramètres du profil.

La référence affichée suit la forme `<étape> · <code stable>`, par exemple
`WG-STOP · wireguard_stop_timeout`. Le mapping est défini par
`_diagnosticStage()` dans `lib/app_controller.dart` et les erreurs API par
`lib/core/api_exception.dart`. Quand une erreur `500` porte un `request_id`,
la carte l’ajoute à la fin de la référence, et le bouton **Copier** le prend
aussi : l’assistance s’en sert pour retrouver l’erreur sur le serveur. Il
disparaît avec le message et n’entre ni dans les journaux, ni dans les
rapports de diagnostic, ni dans le stockage.

| Étape | Origine |
| --- | --- |
| `WG-START`, `WG-SERVICE`, `WG-CONFIG`, `WG-IDENTITY`, `WG-HANDSHAKE`, `WG-STOP` | Démarrage, service, configuration, identité, handshake ou arrêt WireGuard |
| `AWG-START`, `AWG-SERVICE`, `AWG-CONFIG`, `AWG-IDENTITY`, `AWG-HANDSHAKE`, `AWG-STOP` | Les mêmes étapes pour AmneziaWG, y compris quand le code natif, commun aux deux moteurs, commence par `wireguard_` |
| `WG-STEALTH`, `WG-CACHE` | Mode furtif (codes `stealth_*`) ou profil local indisponible (`cached_profile_unavailable`). Voir [Mode furtif et protocole Automatique](#mode-furtif-et-protocole-automatique). |
| `OVPN-SERVICE`, `OVPN-PROFILE`, `OVPN-TLS`, `OVPN-TUN`, `OVPN-CORE`, `OVPN-STOP` | Service, profil, TLS, interface TUN, Core ou arrêt OpenVPN |
| `VPN-AUTH`, `VPN-STORAGE`, `VPN-BRIDGE`, `VPN-STATE`, `VPN-STOP` | Autorisation, stockage, canal natif, état ou arrêt partagé |
| `API-HTTP-<statut>`, `API-NETWORK` | Réponse HTTP ou absence de réponse exploitable |
| `APP-*` | Erreur de coordination applicative |

`wireguard_stop_timeout` et `openvpn_stop_timeout` restent distincts.
`openvpn_core_status_error`, `openvpn_stopped_before_connected` et
`openvpn_connection_timeout` distinguent aussi les échecs avant connexion.
Le code original reste disponible même si plusieurs codes partagent une
traduction. Pour reproduire un défaut, relever ce code, le protocole, la version
et les étapes ; aucun secret n'est nécessaire.

Dans Compte > Diagnostics, l'envoi automatique des erreurs importantes est
désactivé par défaut. Le réglage chiffré contient l'empreinte du compte qui a
donné son accord. Au démarrage, seule une session restaurée et vérifiée par
`/me` pour ce même compte peut le réactiver. L'ancien booléen `true`, dont
le titulaire est inconnu, demande un nouvel accord. Une nouvelle admission
(connexion, inscription, Google, compte invité) retire l'accord en mémoire
puis dans le stockage. Le renouvellement du jeton d'un invité continue la même
session : un accord lu ou enregistré pendant ce renouvellement s'applique. La
purge de session efface aussi ce réglage.

Un refus coupe les envois automatiques dès l'appui. Le stockage tente à la
fois de poser un marqueur de refus indépendant et de supprimer l'accord
chiffré. Si les deux écritures échouent lors d'un refus manuel, l'écran
propose de réessayer la désactivation, même en session limitée. L'interrupteur
reste désactivé pendant ce temps. Jusqu'à l'enregistrement du refus, le même
compte peut retrouver son ancien choix après redémarrage. Un autre compte ne
peut pas utiliser cet accord.

Le diagnostic manuel et sa case d'envoi sont indépendants. Un utilisateur
déconnecté peut préparer et exporter un rapport, mais ne peut pas l'envoyer.
Une session sans compte (invité, ou téléphone dont l'invité a créé son compte
ailleurs) non plus : l'API répond `409 account_login_required`. L'app ne lui
envoie donc rien, ni à la demande ni automatiquement, l'explique sur les deux
écrans, et un accord donné auparavant ne peut qu'y être retiré.
L'export utilise le sélecteur de fichiers Android et un JSON lisible.

Le rapport contient des champs et codes autorisés, des observations et des
contrôles explicitement réussis, échoués, inconnus ou non exécutés. Il exclut
logcat, traces d'exception brutes, paquets, adresses IP, noms de serveurs,
historique de navigation, identités, profils, certificats, clés et jetons.
Une information absente ne devient pas un succès ou une valeur zéro.
Les lectures de diagnostic ne reprennent pas le VPN et ne nettoient pas le
stockage.

| Livraison | Limite appliquée |
| --- | --- |
| Route et schéma | `POST /v1/diagnostics`, schéma 1, origine API du client et jeton de session courant |
| Rapport simple / complet | 8 Kio / 512 Kio maximum |
| Rapport complet | 1 000 événements sur dix minutes, 64 contrôles maximum |
| File en mémoire | 32 rapports, 2 Mio, durée maximale de 24 heures |
| Réessais | Trois tentatives par rapport, `Retry-After` partagé par la file du compte même après le dernier essai, attente croissante avec aléa, plafond de 30 tentatives par heure |
| Erreurs automatiques | Au plus un nouveau rapport par minute |
| Accusé de réception | `201` ou `200` validé, identifiant client inchangé et expiration annoncée à 30 jours |

L'UUID et le contenu sont figés avant l'envoi et réutilisés à l'identique lors
des reprises. Un changement de compte retire les rapports de la session.
Désactiver le consentement automatique retire ses envois en attente ; annuler
un envoi manuel arrête ses reprises, sans retirer une requête déjà reçue par
le serveur. Une erreur du collecteur ne crée pas elle-même un rapport, ne
révoque pas la session VPN et ne réduit pas la protection Android.

Les rapports et événements restent en mémoire jusqu'à un export explicite.
La collecte ne récupère pas les événements antérieurs au processus ni les
crashes système. Elle ne lance aucun test réseau actif ni réparation : les
sondes Internet, DNS, routage et certificat restent non exécutées. L'état
« connecté » ne prouve donc ni l'efficacité du blocage hors VPN, ni l'accès
Internet, ni la fraîcheur du handshake. Ces propriétés nécessitent les essais
sur appareil décrits dans [DEVELOPMENT.md](DEVELOPMENT.md).

## Corrections de reprise 0.2.7+74013

Un tunnel WireGuard déjà établi reste créé quand tous les réseaux physiques
INTERNET/NOT_VPN disparaissent. Son état public devient `connecting` avec
`wireguard_waiting_network`. Le retour du réseau produit `wireguard_recovering` :
une première mesure fixe le compteur reçu et le handshake de référence ; seul un
handshake plus récent ou une augmentation des octets reçus confirme la reprise.
L'envoi de paquets et un ancien handshake ne constituent pas cette preuve. Après un
handshake seul, des données doivent suivre dans la fenêtre d'une preuve ordinaire
(environ 15 s) ; sinon la reprise recommence. Quand le tunnel s'est tu alors qu'un
réseau était présent, un handshake ne suffit plus : seules des données reçues le prouvent.
Une lecture échouée conserve l'attente. Pour obtenir une réponse, le pont envoie dans
le tunnel les sondes du suivi initial, espacées de 5 s puis jusqu'à une minute ; leur
résultat HTTP ne compte pas, et la preuve du pair ne certifie pas toutes les
destinations Internet.
La surveillance native continue sans interface Flutter, avec une mesure par seconde
pendant la reprise. Les événements d'une ancienne session ou instance sont rejetés.
Application, notification et tuile suivent ces états ; l'arrêt reste accessible.

Reprise Stealth sans accès utilisable (1.2.1). Un tunnel passé par le moteur
furtif sous la préférence Stealth a un troisième code de reprise,
`stealth_recovery_stalled` (statut `connecting`, transport `stealth`). Le pont
le publie quand une fenêtre entière de reprise s'est écoulée sans preuve et
qu'aucun accès Stealth stocké n'est utilisable (absent, passé `valid_until`, ou
d'un autre appareil, emplacement ou nœud). Il ne démonte alors rien :
l'interface VPN reste et retient le trafic, la sortie en place reste, le moteur
n'est pas appelé, l'état de reprise système reste prêt. Démonter le tunnel
laisserait sortir le trafic hors du VPN, sans action de l'utilisateur, dès que
le verrouillage Android n'est pas actif. Automatique n'est pas concerné : sans
accès utilisable, le même tunnel revient à son nœud.

Ce code compte comme une reprise WireGuard dans `VpnState.isWireGuardRecovery`
(Kotlin) et `VpnRuntimeState.isWireGuardRecovery` (Dart) : l'observateur natif
continue, la tuile reste active (« Reconnexion… · Stealth », un clic arrête),
l'accueil affiche « Reconnexion… » et « Annuler ». S'y ajoutent l'avis
« Stealth n'est pas prêt » (celui de `stealth_entries_unavailable` : posé une
fois par reprise, sans erreur enregistrée au diagnostic, retiré quand la
reprise finit) et le titre de notification « Ouvrez d'abord l'application »
au-dessus de « Reconnexion… · Stealth · trafic bloqué ». « Non protégé » n'est
jamais affiché : le trafic est bloqué.

Le pont ne met jamais fin à cet état de lui-même. Il finit par un arrêt par
l'utilisateur (« Annuler », tuile, réglages Android), par une preuve revenue
par la sortie en place (`connected`) ou par des accès redevenus utilisables,
que chaque redémarrage de la sortie relit (retour à `wireguard_recovering`).
Comme pour tout tunnel, la fin de session (déconnexion du compte, session
expirée ou refusée à son renouvellement) et la révocation par un autre VPN
libèrent aussi l'interface : la protection prend fin. Une attente de réseau le
suspend sans l'effacer : au retour en reprise il est redit aussitôt, tant
qu'aucune preuve n'est revenue. Flutter et la tuile arrêtent toujours le tunnel
avant de reconnecter.

Limites. L'app ne peut pas renouveler ses accès dans cet état : ses appels
passent par le tunnel, qui ne porte rien. Ouvrir l'app ne renouvelle donc pas
ces accès. Elle peut en revanche renouveler la session, que le natif envoie par
le réseau physique pendant une reprise : une session que le serveur refuse, ou
dont le renouvellement a expiré, prend fin et le tunnel avec elle, sans arrêt
demandé. Pour repartir, le seul geste utile est d'annuler, puis de se
reconnecter quand FuzeVPN est joignable, ce que ni le titre de notification ni
l'avis réutilisés ne nomment.
Sur un réseau où seul Stealth passe, annuler rend le seul tunnel qui pouvait
encore se reprouver. Hors verrouillage Android, Internet reste coupé jusqu'à
ce geste, comme pour un tunnel WireGuard choisi à la main qui ne revient pas,
et la notification est silencieuse. Si le processus meurt dans cet état, la reprise
système lit un profil Stealth sans accès utilisable et échoue pour de bon
(`stealth_entries_unavailable`, action requise). Un renouvellement natif des
accès à `refresh_after`, hors du tunnel, reste à prévoir.

L'application lance la lecture des favoris en arrière-plan au démarrage.
Après quatre secondes sans réponse, elle propose de réessayer et accepte
toujours le résultat tardif. Une nouvelle tentative réutilise la lecture
en cours. Avant une lecture réussie, les modifications
sont bloquées pour ne pas écraser des identifiants enregistrés mais inconnus.
Une erreur de lecture possède son propre message et une action de nouvelle tentative.
Les erreurs d'écriture conservent le retour au dernier ensemble durable.

Les formulaires conservent e-mail et mot de passe en mémoire après une erreur et
la fermeture de sa notice. Les titres adaptent leur taille de base à la largeur
des mots avec les polices et la langue actives, jusqu'à 20 points minimum, sans
limiter le TextScaler d'accessibilité ni tronquer le texte.

## Observation réseau WireGuard 0.2.8+74014

À partir d’Android 12, la requête INTERNET/NOT_VPN inclut les réseaux des autres
UID (`setIncludeOtherUidNetworks(true)`). Android filtre autrement les callbacks
aux réseaux applicables à l’UID appelant, ce qui peut masquer le réseau physique
pendant un VPN. L’observation utilise les capacités reçues par callback, sans
lecture synchrone dans le callback. Le filtre conserve INTERNET, NOT_VPN,
TRUSTED et NOT_RESTRICTED.

Un observateur natif continue chaque seconde pendant toute la durée du tunnel
WireGuard ou AmneziaWG établi. Après le suivi initial, sur un tunnel stable,
l’observateur et les lectures de l’application partagent le cache des événements.
Un recoupement avec l’inventaire Android toutes les 60 s détecte les changements
manqués, y compris si l’application consulte les statistiques chaque seconde.
Le délai inclut la veille, avec vérification au premier passage après l’échéance.
Les changements signalés, les périodes sans réseau et les attentes de preuve
conservent leurs contrôles immédiats. La lecture a lieu sur un worker IO et une
génération empêche ce recoupement d’écraser un callback plus récent. Une lecture
d’inventaire échouée conserve le cache. Si Android refuse la lecture ou qu’un
événement plus récent en invalide le résultat, le prochain contrôle sur tunnel
stable a lieu après 5 s. Seul un inventaire accepté rétablit le délai de 60 s.
Le recoupement couvre aussi Android 8–11,
où l’inclusion des autres UID n’est pas disponible.

Un tunnel connecté doit aussi se prouver quand les réseaux changent sans
coupure, par exemple quand le Wi-Fi disparaît alors que les données mobiles sont
déjà actives : le chemin pris n’a encore rien montré. Le pont envoie les sondes
du suivi initial et lit les statistiques du pair chaque seconde. Des données
reçues après le premier relevé suffisent, et rien d’autre n’est envoyé. Une
poignée de main plus récente ne suffit pas, et les octets qu’elle fait recevoir
ne comptent pas comme des données. Sans réponse après environ 15 s et trois relevés (une
minute si le tunnel n’a rien pu envoyer), l’état passe à `wireguard_recovering`
et l’interface reste. Sans changement de réseau, les statistiques sont lues
chaque minute : des envois restés sans aucune réponse pendant trois minutes
demandent la même preuve. Deux poignées de main séparées de moins de 100 s la
demandent aussitôt : WireGuard renouvelle une session après deux minutes, et en
redemande une 15 s après des données restées sans réponse. Un réseau qui se met à
ne laisser passer que les poignées de main se voit donc en une à trois minutes,
dès que l'appareil envoie des données.
Ces durées ne comptent pas la veille de l’appareil.
Limite : quand Android refuse le callback réseau, un tunnel connecté n’est plus
suivi après ses premières secondes.

La durée de cet observateur dépend de la session et de l’instance du tunnel,
pas du compteur des commandes de préparation. Une commande annulée ne retire
pas la surveillance d’un tunnel encore actif. Un arrêt ou un remplacement
annule l’observateur et empêche une publication tardive. Les conditions de
preuve de reprise et les trois affichages introduits en 74013 restent identiques.

Références Android : [état réseau](https://developer.android.com/develop/connectivity/network-ops/reading-network-state),
[portée des UID](https://developer.android.com/reference/android/net/NetworkRequest.Builder#setIncludeOtherUidNetworks(boolean)).

## Chargement WireGuard différé 0.2.9+74015

Le contrôleur conserve un backend lazy synchronisé. La construction de GoBackend
charge libwg-go et initialise le runtime Go ; elle se produit désormais sur le
worker WireGuard lors du premier démarrage natif. La construction du bridge, les
lectures d’état au repos, les statistiques sans tunnel, l’arrêt sans tunnel et
les opérations de clé publique n’initialisent pas ce moteur. OpenVPN et
l’interface ne dépendent donc pas de sa compatibilité avec un pont ARM de VM.

Le runtime Go ARM64 1.24.3 lit MIDR_EL1 lorsque HWCAP_CPUID est annoncé. Le pont
ndk_translation 0.2.3 des VM Android 13 rejette cette instruction ; les VM
Android 12 atteignent une assertion de l’optimiseur lors de WireGuard. Cette
correction isole les parcours inutilisant WireGuard ; elle ne modifie pas Go,
les moteurs précompilés, les verrous ou les paramètres cryptographiques.
Le vrai moteur reste initialisé à la connexion WireGuard et les blocages de
traduction sont reproduits dans les VM : [Q010](VALIDATION.md#q010).
La recette ARM native est bloquée par l’absence d’environnement :
[Q011](VALIDATION.md#q011).

## Statuts lisibles avec texte agrandi 0.2.10+74016

FuzeAdaptiveText partage la mesure des mots entre les titres et le statut de
connexion. Le statut conserve sa taille de base lorsqu’il tient, y compris
avec le scaleur non linéaire Android 14 et suivants. Si un mot dépasse la
largeur intérieure de la carte, sa taille de base est réduite, au minimum
14 points pour les statuts ; les titres gardent leur minimum de 20 points.
La police, les fallbacks, la langue et le TextScaler actifs sont utilisés.
Le TextScaler n’est pas plafonné ou remplacé ; les espaces et retours à la
ligne restent naturels, sans ellipse ajoutée. La ponctuation accolée, notamment
l’ellipse déjà traduite de Reconnexion, participe à la largeur du mot.
Le libellé, la région sémantique live et les actions de connexion/arrêt restent
identiques. Les neuf statuts utilisent cette même présentation.
