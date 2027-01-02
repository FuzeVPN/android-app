# Android 1.4.4+80404 — 2027-01-02

## Français

Cette version raccourcit l’attente à l’ouverture et corrige des défauts.

- Mise à jour de l’app : elle coupe le VPN. Si vous aviez la 1.4.2 ou la 1.4.3,
  il revient seul peu après sur Android 10 et plus. Sinon, ouvrez l’app et
  touchez « Se connecter ». Si rien ne répond, redémarrez l’appareil.
- Ouverture de l’app : elle attend moins quand le réseau ou le service est
  lent. Sans compte, la page de bienvenue n’attend plus la liste des serveurs.
  Avec un compte, même invité, l’app attend chaque liste (appareils, puis
  serveurs) cinq secondes au plus, au lieu de vingt. Une liste en retard
  s’affiche quand elle arrive. Si c’est le compte lui-même qui tarde, l’attente
  ne change pas.
- « Annuler » pendant que le VPN se connecte : sur Android 10 et plus, la
  notification de FuzeVPN disparaît une fois la connexion arrêtée. Avant, elle
  restait sans aucun VPN. Elle peut encore rester sur Android 8 et 9, ou avec
  « VPN permanent ».
- Changement d’emplacement : l’app vérifie plus de choses avant de couper le
  VPN en cours. Si elle sait déjà que le changement sera refusé (le protocole
  ou le P2P n’y est plus proposé, le service demande d’attendre), le VPN reste
  où il est et un message s’affiche. Un refus reçu après la coupure reste
  possible.
- App fermée pendant un changement d’emplacement : si le service a demandé
  d’attendre, l’app rouverte n’attend que le temps restant, sans tout
  recommencer.
- Arrêt du VPN non confirmé : l’accueil continue de proposer « Se
  déconnecter » au lieu de « Se connecter ».
- Téléphone lent ou très occupé : en WireGuard, AmneziaWG et Furtif, l’app
  laisse cinq secondes à Android pour lancer le VPN, au lieu de deux. Si cela
  ne suffit pas, le retour automatique du VPN réessaie au lieu de s’arrêter.
- Sans aucun réseau, l’app le dit aussi en WireGuard et AmneziaWG, au lieu
  d’accuser le serveur. Si la liste des serveurs manque, « Se connecter » la
  redemande au lieu d’annoncer « Protocole indisponible » ; touchez de nouveau
  le bouton quand elle arrive.
- Automatique : si le téléphone passe du Wi-Fi aux données mobiles, ou
  l’inverse, pendant que le VPN se connecte, WireGuard est essayé une fois de
  plus, même si les deux réseaux restent disponibles. Si Furtif ne peut pas
  démarrer, les protocoles restants sont essayés.
- Furtif : pendant que le VPN se connecte, après huit secondes sans réponse
  d’une adresse du serveur, la suivante est le plus souvent sollicitée
  aussitôt. Avant, cela pouvait prendre jusqu’à cinq secondes de plus.
- OpenVPN : le VPN revient aussi quand Android ferme l’app pendant une
  reconnexion, juste après le renouvellement du certificat (Android 10 et
  plus).
- OpenVPN, sécurité : reprise de deux corrections publiées par OpenVPN,
  CVE-2026-126707 et CVE-2026-126709. Elles concernent un format de données
  qui ne sert que si le serveur l’active.
- Tuile : sur écran verrouillé, un appui pour arrêter le VPN ne peut plus
  devenir une connexion si l’état a changé avant le déverrouillage, ni
  l’inverse. Après une coupure en Furtif, la tuile et la notification
  n’affichent plus « WireGuard ». Sans VPN, la tuile affiche « Automatique »
  si c’est votre choix (Android 10 et plus).
- Achats Google Play : quand la confirmation tarde, l’app ne reste plus sur
  « Vérification de l’achat… ». Elle invite à toucher « Restaurer les
  achats », et distingue cette attente d’un paiement en attente.
- Création de compte avec Google : si la tentative expire pendant la
  vérification de sécurité, l’app le dit et le bouton Google revient.
- Appareils du compte : ceux qui portent le même nom sont numérotés, et la
  confirmation de retrait rappelle la date d’ajout.
- Emplacements : le bouton « Actualiser » (flèche ronde) existe aussi sur
  téléphone et tablette, et une coche marque le filtre choisi. Les favoris qui
  ne sont plus proposés peuvent être retirés.
- Diagnostic : si le téléphone n’a pas pu enregistrer l’arrêt de l’envoi
  automatique, l’app propose « Réessayer la désactivation ». Avant, un nouvel
  appui réactivait l’envoi.
- Comptes invités, Android 8 à 10 : sur un petit écran, le champ touché après
  « Déjà abonné ? Se connecter » ne passe plus sous le clavier.
- Lecteur d’écran : le bouton « Retirer » annonce l’appareil concerné.

En complément des tests automatisés, les cinq modes ont transmis du trafic
sur des émulateurs Android 8, 9, 10, 11, 14, 17 et Android TV 16, avec une
version de test séparée. « Annuler » et le changement d’emplacement en OpenVPN
y ont aussi été essayés. Après une réinstallation de cette version de test en
WireGuard, le VPN est revenu seul sur Android 10, 14, 17 et Android TV 16.
Aucun plantage n’a été relevé.

Aucun appareil physique n’a servi pour cette version. Les bascules entre
réseaux, la tuile sur écran verrouillé, les achats Google Play réels,
l’inscription et la connexion au compte, le lecteur d’écran et le clavier
tactile restent à vérifier sur un appareil physique. Les traductions autres
que l’anglais n’ont pas été relues par des locuteurs natifs.

## English

This version shortens the wait when the app opens and fixes defects.

- App update: it cuts the VPN. If you had 1.4.2 or 1.4.3, the VPN comes back by
  itself shortly after on Android 10 and later. Otherwise, open the app and tap
  Connect. If nothing responds, restart the device.
- Opening the app: it waits less when the network or the service is slow.
  Without an account, the welcome page no longer waits for the server list.
  With an account, even a guest one, the app waits for each list (devices, then
  servers) up to five seconds, instead of twenty. A late list is shown when it
  arrives. If the account itself is slow, the wait does not change.
- Cancel while the VPN is connecting: on Android 10 and later, the FuzeVPN
  notification disappears once the connection is stopped. Before, it stayed
  without any VPN. It can still stay on Android 8 and 9, or with "Always-on
  VPN".
- Change of location: the app checks more before it cuts the current VPN. If it
  already knows that the change will be refused (the protocol or P2P is no
  longer offered there, the service asks to wait), the VPN stays where it is
  and a message appears. A refusal received after the cut remains possible.
- App closed during a change of location: if the service asked to wait, the
  reopened app waits only for the time left, without starting over.
- VPN stop not confirmed: the home page keeps offering Disconnect instead of
  Connect.
- Slow or very busy phone: with WireGuard, AmneziaWG and Stealth, the app gives
  Android five seconds to start the VPN, instead of two. If this is not enough,
  the automatic return of the VPN tries again instead of stopping.
- With no network at all, the app now says so with WireGuard and AmneziaWG too,
  instead of blaming the server. If the server list is missing, Connect
  requests it again instead of showing "Protocol unavailable"; tap the button
  again when the list arrives.
- Automatic: if the phone moves from Wi-Fi to mobile data, or back, while the
  VPN is connecting, WireGuard is tried once more, even if both networks remain
  available. If Stealth cannot start, the remaining protocols are tried.
- Stealth: while the VPN is connecting, after eight seconds without a response
  from one address of the server, the next one is usually contacted at once.
  Before, this could take up to five seconds more.
- OpenVPN: the VPN also comes back when Android closes the app during a
  reconnection, just after the certificate renewal (Android 10 and later).
- OpenVPN, security: two fixes published by OpenVPN are included,
  CVE-2026-126707 and CVE-2026-126709. They concern a data format used only if
  the server turns it on.
- Tile: on a locked screen, a tap to stop the VPN can no longer become a
  connection if the state changed before the screen was unlocked, nor the
  reverse. After an interruption in Stealth, the tile and the notification no
  longer show "WireGuard". Without a VPN, the tile shows Automatic if it is
  your choice (Android 10 and later).
- Google Play purchases: when the confirmation takes long, the app no longer
  stays on "Verifying purchase…". It invites you to tap Restore purchases, and
  tells this wait apart from a pending payment.
- Creating an account with Google: if the attempt expires during the security
  check, the app says so and the Google button comes back.
- Devices of the account: those with the same name are numbered, and the
  removal confirmation shows the date they were added.
- Locations: the Refresh button (round arrow) is also on phones and tablets,
  and a check mark shows the chosen filter. Favorites that are no longer
  offered can be removed.
- Diagnostics: if the phone could not save that automatic sending is off, the
  app offers "Retry turning off sharing". Before, another tap turned sending
  back on.
- Guest accounts, Android 8 to 10: on a small screen, the field you tap after
  "Already subscribed? Sign in" no longer goes under the keyboard.
- Screen reader: the Remove button announces the device concerned.

In addition to automated tests, all five modes carried traffic on emulators
running Android 8, 9, 10, 11, 14, 17 and Android TV 16, with a separate test
build. Cancel and the change of location with OpenVPN were also tried there.
After this test build was reinstalled while WireGuard was connected, the VPN
came back by itself on Android 10, 14, 17 and Android TV 16. No crash was
found.

No physical device was used for this version. Switching networks, the tile on a
locked screen, real Google Play purchases, sign-up and account sign-in, screen
reader use and the touch keyboard still need testing on a physical device.
Native speakers have not reviewed the translations into languages other than
French and English.

# Android 1.4.3+80403 — 2026-12-28

## Français

Cette version corrige des défauts et n’ajoute pas de fonction.

- Mise à jour de l’app : installée pendant une connexion, elle coupait le VPN,
  qui ne revenait pas sans « VPN permanent ». Elle le coupe encore un instant,
  puis il se rétablit de lui-même sur Android 10 et plus. Si vous venez d’une
  version d’avant la 1.4.2, ce retour demande Android 11 ou plus et une app qui
  n’est pas ouverte à l’écran ; sinon, cette mise à jour-ci coupe encore le VPN :
  ouvrez l’app et reconnectez-vous. Sur Android 10 à 14,
  la tuile peut montrer son ancien état pendant 35 secondes environ, parfois
  plus longtemps, et un appui peut alors rester sans effet. Si cela dure, ouvrez
  puis fermez le volet des réglages rapides et attendez une demi-minute. Si la
  tuile ne répond toujours pas, recommencez une fois. Elle redevient juste au
  prochain appui ou au prochain changement d’état du VPN. En attendant, l’app
  marche toujours. Rien ne change sur Android 8 et 9.
  « Se déconnecter » garde le dernier mot.
- Défaut d’Android 10 à 16, corrigé par Google dans Android 17 : une app VPN
  mise à jour pendant une connexion peut perdre tout accès au réseau jusqu’au
  redémarrage de l’appareil. L’app ne peut pas l’empêcher. Quand plus rien ne lui
  répond après une mise à jour, elle conseille maintenant de redémarrer
  l’appareil, à l’écran et dans la notification, et espace les essais de
  WireGuard pour laisser Internet aux autres apps.
- Panne d’un instant : un refus passager du serveur ou du stockage chiffré du
  téléphone ne fait plus échouer la plupart des actions. L’app réessaie
  d’elle-même, et le dit si la panne dure.
- Retour du VPN après une coupure, un arrêt de l’app par Android ou, avec
  « VPN permanent », un redémarrage du téléphone : une telle panne n’arrête
  plus le VPN pour de bon. L’app réessaie et affiche « Reconnexion… ». Sur un
  téléphone très occupé, elle ne prend plus non plus son propre ancien VPN,
  qu’Android n’a pas fini de fermer, pour celui d’une autre app.
- OpenVPN : quand le service demande de patienter quelques secondes, ce n’est
  plus pris pour un refus. Un certificat proche de sa fin mais encore valable
  suffit à la tuile et au retour automatique du VPN quand le service de
  renouvellement ne répond pas.
- OpenVPN sur le Wi-Fi : quand une autre app allumait puis éteignait les
  données mobiles, l’app coupait sa connexion et la refaisait. Elle ne le fait
  plus.
- OpenVPN, changement d’emplacement : on peut quitter un serveur en panne ou
  en maintenance, et changer d’emplacement quand le certificat de l’appareil a
  expiré. Si l’un des deux serveurs tombe en panne pendant le déplacement,
  l’appareil attend encore son retour.
  Lors du changement de lieu, l’app peut relancer une lecture commencée
  juste après la fermeture du tunnel si l’erreur réseau arrive tardivement.
- Lors de l’inscription, l’app distingue un achat en cours sur le site
  d’un achat déjà payé qui reste à rattacher au compte.
- Sur Android x86_64, le moteur VPN vérifie la taille des pages mémoire
  lorsque le système doit émuler des pages de 16 Kio.
- Furtif : quand une adresse du serveur ne répond plus, l’essai suivant par
  une autre adresse, s’il y en a une, n’est plus perdu.
- « Se connecter » n’attend plus que cinq secondes un service qui ne répond
  pas, quand une connexion est déjà prête sur le téléphone, y compris au
  démarrage de l’app. Avant, l’attente pouvait aller jusqu’à cinquante
  secondes. OpenVPN n’est pas concerné.
- Messages visibles : la raison d’un refus ou d’un échec s’affiche juste
  au-dessus du bouton de connexion ou en haut de la page, et non plus hors de
  l’écran. Pages concernées : Bienvenue, Connexion, Emplacements, Apps hors
  VPN, Compte, Fuze Premium, Diagnostic, SmartDNS, connexion au compte et
  « Compte temporairement indisponible ». Sur la page Connexion, cela vaut pour
  la connexion et l’arrêt du VPN ; les autres messages restent sous la carte.
- Apps hors VPN : la ligne d’une app reste sous le doigt quand on la coche ;
  sauf cas rare, un second appui n’en coche plus une autre par erreur, pas non
  plus après « Reconnecter ». Tout en haut de la page, elle peut encore
  descendre sous un message.
- Tuile et apps hors VPN : une panne d’un instant du stockage n’affiche plus
  « Ouvrez d’abord l’application » et ne fait plus passer par le VPN les apps
  que vous avez exclues.
- Autre app réglée comme « VPN permanent » : l’app explique pourquoi Android
  ne montre pas sa demande d’autorisation et propose d’ouvrir les réglages
  Android (sauf sur téléviseur). À partir d’Android 12, elle ne peut pas
  savoir si c’est la cause : elle dit quoi vérifier.
- Comptes invités : la session de trente jours est prolongée quand l’app
  s’ouvre dans les dix derniers jours. Même échue, elle ne bloque plus la
  tuile ni le retour automatique du VPN. Un abonné sans compte qui a retiré
  son propre téléphone peut le réinscrire avec l’achat Google Play présent sur
  ce téléphone ; sans cet achat, l’app l’invite à créer un compte ou à se
  connecter.
- Connexion Google : une tentative laissée en plan, puis reprise après
  plusieurs jours, ne bloque plus « Continuer avec Google ».
- Compte : une lecture ratée de la session au lancement ne ferme plus le
  compte. Si l’app ne peut pas enregistrer ses données, elle demande de
  libérer de l’espace. Si Android a perdu la clé qui les protège, elle demande
  de se reconnecter, au lieu de fermer le compte sans rien dire.
- Achats : l’app n’annonce plus « Abonnements bientôt disponibles » quand un
  achat n’est pas possible. Elle dit pourquoi (adresse à confirmer, paiement
  en attente, abonnement suspendu) ou, si le serveur ne le précise pas, quoi
  vérifier. Un abonnement payé sur le site est indiqué comme géré sur le site.
  Sur Android 8 et 9, la première visite n’annonce plus à tort que Google Play
  manque.
- Diagnostic : sans compte, l’app prépare le rapport, vous laisse
  l’enregistrer et dit qu’il faut se connecter pour l’envoyer. Avant, elle
  proposait un envoi toujours refusé.
- Traductions : 765 textes corrigés dans 64 langues.

En complément des tests automatisés, les cinq modes ont transmis du trafic
sur un téléphone ARM64 sous Android 13 avec une version de test séparée.
En Furtif, le trafic a repris par le VPN après une coupure de 40 secondes
des données mobiles. Ce téléphone utilise des pages de 4 Kio.

Sur un émulateur Android 15 en pages de 16 Kio, l’app s’est arrêtée une fois
après une réinstallation sous WireGuard pendant laquelle elle a été ouverte
plusieurs fois. La cause reste inconnue.

La reprise après mise à jour et la tuile ont été essayées uniquement sur
émulateur. Les bascules entre réseaux, les achats Google Play réels, le
lecteur d’écran et la télécommande restent à vérifier sur appareil physique.
Les textes autres que le français et l’anglais n’ont pas été relus par des
locuteurs natifs.

## English

This version fixes defects and adds no feature.

- App update: when installed while connected, it cut the VPN, which did not
  come back without "Always-on VPN". It still cuts it for a moment, then the
  VPN comes back by itself on Android 10 and later. If you come from a version
  before 1.4.2, this needs Android 11 or later and the app not open on the
  screen; otherwise this update still cuts the VPN: open the app and connect
  again. On Android 10 to 14, the
  tile can keep its former state for about 35 seconds, sometimes longer, and a
  tap may then do nothing. If it lasts, open then close the Quick Settings panel
  and wait half a minute. If the tile still does not respond, do it once more.
  It is right again at your next tap or at the next change of the VPN. In the
  meantime, the app always works. Nothing changes on Android 8 and 9.
  Disconnect keeps the last word.
- A defect of Android 10 to 16, corrected by Google in Android 17: a VPN app
  updated while connected may lose all access to the network until the device
  restarts. The app cannot prevent it. When nothing answers it any more after an
  update, it now advises restarting the device, on the screen and in the
  notification, and spaces out the tries of WireGuard to leave the internet to
  the other apps.
- Momentary failure: a passing refusal from the server or from the phone’s
  encrypted storage no longer makes most actions fail. The app tries again by
  itself, and says so if the failure lasts.
- Return of the VPN after a cut, after Android ends the app or, with
  "Always-on VPN", after a phone restart: such a failure no longer stops the
  VPN for good. The app tries again and shows "Reconnecting…". On a very busy
  phone, it also no longer takes its own former VPN, which Android has not
  finished closing, for another app’s.
- OpenVPN: when the service asks to wait a few seconds, it is no longer taken
  for a refusal. A certificate close to its end but still valid is enough for
  the tile and for the automatic return of the VPN when the renewal service
  does not answer.
- OpenVPN over Wi-Fi: when another app turned mobile data on and off, the app
  cut its connection and made it again. It no longer does.
- OpenVPN, change of location: you can leave a server that is down or under
  maintenance, and change location when the device’s certificate has expired.
  If either server goes down during the move, the device still waits for it to
  return. During an OpenVPN location change, the app can retry a read
  started just after the tunnel closed if the network error arrives late.
- During sign-up, the app distinguishes a purchase in progress on the
  website from a paid purchase that still needs to be linked to an account.
- On Android x86_64, the VPN engine checks the memory page size when the
  system emulates 16 KiB pages.
- Stealth: when one address of the server no longer responds, the next attempt
  through another address, if there is one, is no longer lost.
- Connect now waits only five seconds for a service that does not answer, when
  a connection is already prepared on the phone, including when the app
  starts. The wait used to last up to fifty seconds. This does not apply to
  OpenVPN.
- Visible messages: the reason for a refusal or a failure appears just above
  the connection button or at the top of the page, no longer off screen. Pages
  affected: Welcome, Connection, Locations, Apps outside the VPN, Account,
  Fuze Premium, Diagnostics, SmartDNS, account sign-in and "Account
  temporarily unavailable". On the Connection page, this applies to connecting
  and stopping the VPN; other messages stay below the card.
- Apps outside the VPN: the row of an app stays under your finger when you
  tick it; except in rare cases, a second tap no longer ticks another one by
  mistake, nor after "Reconnect". At the very top of the page, it can still move
  down below a message.
- Tile and apps outside the VPN: a momentary storage failure no longer shows
  "Open the app first" and no longer sends the apps you excluded through the
  VPN.
- Another app set as "Always-on VPN": the app explains why Android does not
  show its permission request and offers to open the Android settings (except
  on a TV). From Android 12, it cannot know whether this is the cause: it says
  what to check.
- Guest accounts: the thirty-day session is extended when the app opens during
  the last ten days. Even once expired, it no longer blocks the tile or the
  automatic return of the VPN. A subscriber without an account who removed
  their own phone can register it again with the Google Play purchase found on
  that phone; without that purchase, the app invites them to create an account
  or sign in.
- Google sign-in: an attempt left unfinished, then resumed several days later,
  no longer blocks "Continue with Google".
- Account: a failed read of the session at launch no longer closes the
  account. If the app cannot save its data, it asks you to free up space. If
  Android has lost the key that protects it, the app asks you to sign in
  again, instead of closing the account without a word.
- Purchases: the app no longer announces "Subscriptions coming soon" when a
  purchase is not possible. It says why (address to confirm, pending payment,
  suspended subscription) or, if the server does not specify it, what to
  check. A subscription paid on the website is shown as managed on the
  website. On Android 8 and 9, the first visit no longer wrongly says that
  Google Play is missing.
- Diagnostics: without an account, the app prepares the report, lets you save
  it and says that you must sign in to send it. It used to offer to send it,
  which was always refused.
- Translations: 765 texts corrected in 64 languages.

In addition to automated tests, a separate test build carried traffic in all
five modes on an ARM64 phone running Android 13. In Stealth mode, traffic
resumed through the VPN after a 40-second mobile data outage. This phone
uses 4 KiB pages.

On an Android 15 emulator with 16 KiB pages, the app crashed once after a
reinstall while WireGuard was connected. The app was opened several times
during the reinstall. The cause remains unknown.

VPN recovery after an app update and the Quick Settings tile were tested
only on emulators. Switching networks, real Google Play purchases, screen
reader use and remote control use still need testing on physical devices.
Native speakers have not reviewed the translations into languages other than
French and English.

# Android 1.4.2+80402 — 2026-12-23

## Français

Cette version corrige des défauts et n’ajoute pas de fonction.

- VPN plus stable : un tunnel connecté n’est plus arrêté parce qu’aucun
  autre essai n’est possible, au réveil du téléphone ou quand un serveur
  OpenVPN annonce son redémarrage. L’app tente de rétablir la connexion et
  affiche « Reconnexion… » au lieu de rester sur « Connecté » quand plus
  rien ne passe, par exemple après la perte du Wi-Fi.
- App arrêtée par Android ou par un plantage pendant une connexion : sur
  Android 11 et plus (et le plus souvent sur Android 10), le VPN se rétablit
  de lui-même, même sans « VPN permanent ». La notification restait sur
  « Connexion active » sans aucun VPN. Android 8 et 9 ne sont
  pas concernés par cette correction.
- Automatique : un échec de tous les essais ne fait plus écarter WireGuard
  et AmneziaWG pendant 24 h. Quand le réseau bloque un tunnel WireGuard
  déjà établi, l’app essaie Furtif d’elle-même, et inversement. Un tunnel
  déjà établi ne passe pas seul à AmneziaWG, ni d’AmneziaWG à un autre
  protocole : si « Reconnexion… » dure, touchez « Annuler », puis « Se
  connecter ».
- OpenVPN : un certificat qui expire pendant une longue connexion est
  renouvelé. Un serveur qui ne répond pas est signalé comme tel.
- Annuler et se déconnecter gagnent toujours sur les demandes en cours : une
  réponse tardive ne relance plus rien. « Se déconnecter » arrête le VPN même
  quand le téléphone n’a plus de place pour l’enregistrer.
- Emplacements et apps hors VPN : l’app vérifie ce qu’elle sait déjà avant
  d’arrêter le tunnel en place. « Reconnecter » garde le protocole en cours
  (en Automatique, l’app peut en essayer un autre) et prévient que du trafic
  peut sortir un instant avec votre adresse IP réelle.
- Appareil retiré du compte depuis ailleurs : l’app le dit et explique
  comment l’inscrire à nouveau. Un changement d’emplacement interrompu ne
  laisse plus un profil inutilisable.
- Au démarrage, un VPN déjà actif se voit et s’arrête sans attendre la
  réponse du service. La connexion au serveur préparé reste proposée si le
  service est injoignable, même après plusieurs heures.
- Tuile des réglages rapides : elle ne propose plus un emplacement que
  l’app a quitté, ni « Prêt » quand l’appui ne peut pas aboutir. Après une
  extinction ou un redémarrage normal du téléphone, elle n’affiche plus
  « Connecté » sans VPN et ne se fige plus sur un ancien état ; avec le VPN
  permanent, elle se met à jour au bout d’une minute et demie environ. Si le
  téléphone est éteint moins de deux minutes après son démarrage, elle peut
  encore montrer l’ancien état au démarrage suivant, en général pendant une
  minute et demie au plus.
- Achats : un paiement en attente est repris au retour dans l’app. Un achat
  annulé, suspendu ou refusé est annoncé comme tel. Un compte invité créé
  par un paiement abandonné n’empêche plus de restaurer un abonnement.
- SmartDNS : au retour dans l’app, la page montre l’adresse du réseau en
  cours. Elle signale un réseau qui change pendant l’autorisation ou qui n’a
  pas d’adresse IPv4, ainsi que le VPN d’une autre app, et donne la date du
  prochain changement possible.
- Bloqueur de publicité : l’app signale que le « DNS privé » choisi dans
  Android peut empêcher ce blocage.
- Android TV et accessibilité : un second appui sur OK n’agit plus sur un
  autre bouton quand le premier se grise, focus visible en thème clair,
  textes et codes QR lisibles à 200 %, adresse affichée pour gérer
  l’abonnement, copie annoncée au lecteur d’écran.

Ces corrections sont couvertes par des tests automatisés. Restent à vérifier
sur un appareil physique : le retour du VPN après l’arrêt de l’app et la
tuile après un redémarrage, essayés seulement sur des appareils émulés,
ainsi que les bascules entre réseaux, les achats Google Play réels, le
lecteur d’écran et la télécommande. Les textes autres que le français et
l’anglais n’ont pas été relus par des locuteurs natifs.

## English

This version fixes defects and adds no feature.

- Steadier VPN: a connected tunnel is no longer stopped because no other
  attempt is possible, when the phone wakes up, or when an OpenVPN server
  announces its restart. The app tries to restore the connection and shows
  "Reconnecting…" instead of staying on "Connected" when nothing goes
  through any more, for example after losing Wi-Fi.
- App ended by Android or by a crash while connected: on Android 11 and later
  (and most of the time on Android 10), the VPN comes back by itself, even
  without "Always-on VPN". The notification used to keep saying that the
  connection was active, with no VPN at all. This fix does not apply
  to Android 8 and 9.
- Automatic: a failure of every attempt no longer sets WireGuard and
  AmneziaWG aside for 24 hours. When the network blocks a WireGuard tunnel
  that is already up, the app tries Stealth by itself, and the other way
  round. A tunnel that is already up does not move to AmneziaWG by itself,
  nor from AmneziaWG to another protocol: if "Reconnecting…" lasts, tap
  Cancel, then Connect.
- OpenVPN: a certificate that expires during a long connection is renewed.
  A server that does not respond is reported as such.
- Cancel and Disconnect always win over the requests under way: a late
  answer no longer starts anything again. Disconnect stops the VPN even when
  the phone has no room left to record it.
- Locations and apps outside the VPN: the app checks what it already knows
  before it stops the current tunnel. "Reconnect" keeps the protocol in use
  (in Automatic, the app may try another one) and warns that traffic may
  briefly leave with your real IP address.
- Device removed from the account elsewhere: the app says so and explains
  how to register it again. An interrupted change of location no longer
  leaves an unusable profile behind.
- At startup, a VPN that is already on can be seen and stopped without
  waiting for the service to answer. Connecting to the prepared server is
  still offered when the service is unreachable, even after several hours.
- Quick Settings tile: it no longer offers a location the app has left, nor
  "Ready" when its tap cannot succeed.
  After the phone is turned off or restarted normally, it no longer says
  "Connected" without a VPN, nor freezes on an old state; with "Always-on
  VPN", it updates after about a minute and a half. If the phone is turned
  off less than two minutes after it started, the tile may still show the old
  state at the next start, usually for a minute and a half at most.
- Purchases: a pending payment is picked up when you return to the app. A
  cancelled, suspended or refused purchase is reported as such. A guest
  account created by an abandoned payment no longer prevents restoring a
  subscription.
- SmartDNS: when you return to the app, the page shows the address of the
  network in use. It reports a network that changes during the authorization
  or that has no IPv4 address, points out the VPN of another app and gives
  the date of the next possible change.
- Ad blocker: the app points out that the Private DNS set in Android may
  stop ads from being blocked.
- Android TV and accessibility: a second press on OK no longer acts on
  another button when the first one goes grey, visible focus in the light
  theme, texts and QR codes readable at 200%, address shown to manage the
  subscription, copy announced to the screen reader.

These fixes are covered by automated tests. Still to verify on a physical
device: the return of the VPN after the app is ended and the tile after a
restart, both tried on emulated devices only, as well as switching between
networks, real Google Play purchases, the screen reader and the remote. The
texts in languages other than French and English have not been reviewed by
native speakers.

# Android 1.4.0+80400 — 2026-12-19

## Français

- SmartDNS : dans Compte > Protection, sous le bloqueur de publicité, une
  page sert aux appareils du domicile qui ne peuvent pas utiliser de VPN
  (TV, console, routeur). Elle montre l’adresse que le compte a autorisée
  et celle du réseau en cours, autorise ou remplace cette adresse, la
  retire après confirmation, donne les adresses DNS à saisir sur ces
  appareils, laisse choisir le serveur et liste les services compatibles.
- L’adresse s’autorise sur le Wi-Fi du domicile, VPN déconnecté. Tant
  qu’un tunnel est actif, la page le dit et ne propose rien à autoriser.
  Elle indique aussi pourquoi une adresse est refusée : pas d’IPv4, adresse
  non publique, adresse déjà autorisée par un autre compte, limite de
  changements atteinte.
- SmartDNS n’est pas proposé aux comptes invités. Sur Android TV, la page
  se pilote à la télécommande. Les textes existent dans les soixante-dix
  langues.

Vérifié avec le service réel sur un téléphone Android 14 et sur Android
TV 16 émulés : autorisation de l’adresse, retrait confirmé, échec hors
ligne sans changement, rien à autoriser VPN connecté, télécommande. Restent
à vérifier : le remplacement d’une adresse autorisée par une autre, les
refus que seul le service provoque (pas d’IPv4, adresse non publique,
adresse déjà autorisée par un autre compte, limite de changements
atteinte), couverts par les tests automatisés seulement, et un appareil
physique. Les textes autres que le français et l’anglais n’ont pas été
relus par des locuteurs natifs.

- Tuile des réglages rapides : après une session Furtif, la tuile au
  repos affiche « Prêt · Furtif · … », le mode que son appui relance, et
  non plus « Prêt · WireGuard · … ». Un profil Automatique reste annoncé
  « WireGuard ».

## English

- SmartDNS: in Account > Protection, under the ad blocker, a page serves
  the home devices that cannot run a VPN (TV, console, router). It shows
  the address the account has authorized and the one of the network in
  use, authorizes or replaces that address, removes it after confirmation,
  gives the DNS addresses to enter on those devices, lets you choose the
  server and lists the supported services.
- The address is authorized on the home Wi-Fi with the VPN disconnected.
  While a tunnel is up, the page says so and offers nothing to authorize.
  It also says why an address is refused: no IPv4, an address that is not
  public, an address another account has authorized, or the limit of
  changes reached.
- SmartDNS is not offered to guest accounts. On Android TV, the page is
  driven with the remote. The texts exist in all seventy languages.

Verified against the real service on an emulated Android 14 phone and
Android TV 16: authorizing the address, removing it after confirmation, an
offline failure that changes nothing, nothing to authorize with the VPN
connected, the remote. Still to verify: replacing an authorized address
with another one, the refusals only the service produces (no IPv4, an
address that is not public, an address another account has authorized,
the limit of changes reached), covered by automated tests only, and a
physical device. The texts in languages other than French and English
have not been reviewed by native speakers.

- Quick settings tile: after a Stealth session, the idle tile shows
  "Ready · Stealth · …", the mode its tap starts again, instead of
  "Ready · WireGuard · …". An Automatic profile is still shown as
  "WireGuard".

# Android 1.3.1+80301 — 2026-12-15

## Français

- **Automatique**, le choix par défaut, essaie WireGuard direct, AmneziaWG
  3.1 puis Furtif au même emplacement. Si une étape directe échoue, l’app
  peut la sauter sur le même réseau pendant 24 h au maximum. Un changement
  de réseau rétablit l’ordre initial.
- Dans Connexion > Options avancées > Protocole, les cinq choix sont
  toujours listés dans le même ordre, chacun avec ce qu’il apporte :
  Automatique, WireGuard, OpenVPN, AmneziaWG, Furtif. Un choix que
  l’emplacement ou le compte n’offre pas est indiqué « indisponible ».
  OpenVPN reste manuel. Furtif essaie toujours le nœud avant le relais, avec
  REALITY puis XHTTP pour chaque entrée disponible.
- L’app prépare et chiffre les profils WireGuard et AmneziaWG disponibles
  et les accès furtifs dès que le service est joignable. Les deux profils
  utilisent des clés distinctes sur le même appareil, y compris pour un
  invité. Ils occupent une seule place dans le quota.
- Changer de protocole conserve le profil et son emplacement. Quand vous
  choisissez un autre emplacement, l’app retire elle-même le profil
  AmneziaWG, lié à son emplacement, et en prépare un nouveau à l’arrivée.
  Les autres profils sont conservés.
- Le certificat OpenVPN se renouvelle seul à la connexion : les options
  n’affichent plus son échéance ni de bouton « Renouveler ».
- Sur Android 12 et plus, la notification du VPN apparaît dès le démarrage
  du tunnel. Sur Android TV, la touche OK de la télécommande agit dès le
  premier appui.
- Pendant que l’app change d’emplacement ou de protocole, la tuile des
  réglages rapides indique « Opération VPN en cours… » au lieu de proposer
  l’ancien profil.
- Un changement d’emplacement en AmneziaWG ne s’arrête plus sur une erreur
  de réseau au moment où Android rend la main au Wi-Fi ou au réseau mobile.

Les délais de connexion et de détection d’un gel restent à calibrer sur
appareil. L’IP de sortie reste à vérifier sur un nœud réel.

## English

- **Automatic**, the default, tries direct WireGuard, AmneziaWG 3.1 and
  then Stealth at the same location. The app can skip blocked direct
  protocols on the same network for up to 24 hours. A network change
  restores the original order.
- In Connection > Advanced options > Protocol, the five choices are always
  listed in the same order, each with what it brings: Automatic, WireGuard,
  OpenVPN, AmneziaWG, Stealth. A choice the location or the account does
  not offer is marked “unavailable”. OpenVPN remains manual. Stealth
  always tries the node before the relay, using REALITY then XHTTP for
  each available entry.
- As soon as the service is reachable, the app prepares and encrypts the
  available WireGuard and AmneziaWG profiles and Stealth entries. Both
  profiles use separate keys and share a single device slot, including
  for guests.
- Switching protocols keeps the profile and its location. When you choose
  another location, the app removes the AmneziaWG profile itself, as it is
  tied to its location, and prepares a new one on arrival. Other profiles
  stay in place.
- The OpenVPN certificate renews itself when connecting: the options no
  longer show its expiry date or a “Renew” button.
- On Android 12 and later, the VPN notification appears as soon as the
  tunnel starts. On Android TV, the remote's OK button acts on the first
  press.
- While the app changes location or protocol, the Quick Settings tile says
  that a VPN operation is under way instead of offering the previous
  profile.
- A change of location in AmneziaWG no longer stops on a network error at
  the moment Android hands the connection back to Wi-Fi or mobile data.

Connection and stall detection timeouts still need testing on devices.
Exit IP verification on a live node is pending.

---

# Android 1.2.2+80202 — 2026-12-12

## Français

- « Apps hors VPN » distingue les exclusions du tunnel en cours des choix
  enregistrés pour la prochaine connexion. Une app sans icône reste comptée
  si elle passe encore hors du VPN. Si la reconnexion échoue, l'écran affiche
  l'état du VPN et la cause de l'échec.
- Vous pouvez annuler une connexion dès le renouvellement des accès, même
  après deux appuis sur le bouton. Une demande en cours ne reprend pas sous
  un autre compte.
- Quand le VPN permanent attend le réseau ou le déverrouillage, FuzeVPN cède
  la place si Android lui signale qu'un autre VPN a pris le relais.
- OpenVPN vérifie l'emplacement de l'appareil avant de renouveler son profil.
  Pendant une reconnexion, l'écran indique que le trafic est bloqué seulement
  si l'app confirme que l'interface VPN est toujours en place.
- Un échec de Stealth sur un serveur ne bloque plus les essais sur les autres.
  Si vous choisissez Automatique quand Stealth est indisponible, ce choix
  reste enregistré. Le bouton « Mettre à jour » ouvre Google Play pour une
  installation Play confirmée et le guide des APK dans les autres cas.
- Au redémarrage, l'app vérifie si un changement d'emplacement s'est terminé
  et rend alors les sélecteurs d'emplacement et de protocole disponibles.
- La restauration des achats Google Play tient compte des achats reçus en
  cours de vérification. Pour les invités, le message d'attente disparaît
  après confirmation de l'achat. Une réponse tardive du serveur ne rétablit
  plus le profil invité après le rattachement du compte.
- L'envoi automatique des diagnostics est lié au compte. Si votre ancien
  accord ne précisait pas le compte, réactivez « Envoyer les erreurs
  importantes » dans « Diagnostic de l’application » si vous le souhaitez.
- Sur TV, la navigation reste accessible pendant la recherche d'un
  emplacement. Sur Fire TV, l'app masque les commandes Google Play.

La bibliothèque WireGuard a été reconstruite pour les quatre architectures.
Elle libère les connexions XHTTP de Stealth à l'arrêt et limite les journaux
WireGuard aux codes d'erreur. Les contrôles locaux couvrent le code et les
moteurs. Ils ne constituent pas un essai sur appareil ou sur émulateur.

## English

- “Apps outside the VPN” distinguishes the apps excluded from the current
  tunnel from the choices saved for the next connection. An app still counts
  if it loses its launcher icon but continues to bypass the VPN. If
  reconnection fails, the screen shows the VPN status and the error.
- You can cancel a connection while the app renews your access, even if you
  tapped Connect twice. A pending connection cannot resume under another
  account.
- When always-on VPN is waiting for a network or for you to unlock the
  device, FuzeVPN steps aside if Android reports another active VPN.
- OpenVPN checks the device's location before renewing its profile. During
  reconnection, the screen says traffic is blocked only if the app confirms
  that the VPN interface is still in place.
- A failed Stealth connection to one server no longer prevents you from
  trying another. If you choose Automatic while Stealth is unavailable,
  the app remembers that choice. The Update button opens Google Play for
  confirmed Play installations and the APK guide otherwise.
- On startup, the app checks whether a pending location change has completed.
  Once confirmed, you can choose a location and protocol again.
- Restoring Google Play purchases now accounts for purchases that arrive
  during verification. For guests, the pending message clears after purchase
  confirmation. A late server response no longer restores the guest profile
  after you link your account.
- Automatic diagnostic reports are tied to your account. If your previous
  consent was not tied to an account, you can turn “Send important errors”
  back on under “App diagnostics”.
- On TVs, navigation stays accessible during location searches. On Fire TV,
  the app hides Google Play controls.

The WireGuard library was rebuilt for all four architectures. It releases
Stealth's XHTTP connections on shutdown and limits WireGuard logs to error
codes. Local checks cover the code and engines. They do not establish how
this build performs on devices or emulators.

---

# Android 1.2.1+80201 — 2026-12-06

## Français

- Protocole : Connexion > Options avancées > Protocole propose quatre choix,
  chacun avec une courte description : Automatique (par défaut), WireGuard,
  OpenVPN et Stealth. Un choix WireGuard ou OpenVPN déjà fait est conservé.
- Stealth : pour les réseaux et les pays qui bloquent les VPN, la connexion
  WireGuard passe pour du trafic Web ordinaire (VLESS + REALITY, par Xray-core
  intégré à l'app). Plus lent, il sert de secours. La notification et la tuile
  indiquent « Stealth » quand il est utilisé. Il n'est proposé que lorsque le
  service FuzeVPN l'active pour le compte.
- Automatique : l'app se connecte en WireGuard et, si WireGuard est bloqué,
  essaie Stealth dans le même tunnel, sans couper la protection. Les accès
  Stealth sont essayés dans l'ordre remis par le service : les serveurs avant
  les relais.
- Stealth choisi : tant que l'écran affiche Stealth, l'app ne se connecte
  jamais en WireGuard direct à sa place. Sans accès Stealth utilisable pour
  l'emplacement, la connexion échoue avec « Stealth n'est pas prêt » :
  réessayez, ou choisissez Automatique. Après un refus du service (Stealth
  retiré au compte ou à l'appareil, version de l'app trop ancienne), la
  connexion échoue aussi, l'écran passe à Automatique et l'avis l'annonce : la
  connexion suivante se fait en Automatique si Stealth reste refusé. Quand
  Stealth est enregistré mais n'est proposé à aucun moment de la tentative,
  l'écran affiche Automatique et l'app se connecte en Automatique, avec un
  avis.
- Stealth, reconnexion : si les accès Stealth ne sont plus valables pendant
  une reconnexion, l'app garde le tunnel et le trafic reste bloqué au lieu de
  couper le VPN. L'écran reste sur « Reconnexion… » et affiche « Stealth n'est
  pas prêt » ; la notification renvoie à l'app. Pour repartir, annulez puis
  reconnectez-vous quand FuzeVPN est joignable : ouvrir l'app ne suffit pas.
- Hors ligne ou service injoignable : l'app distingue un téléphone sans
  Internet, un portail captif (Wi-Fi d'hôtel ou de gare), un réseau sans accès
  validé et un service FuzeVPN injoignable, au lieu d'afficher une erreur
  d'API. Cela vaut pour la connexion au compte, Google, l'abonnement et la
  restauration des achats ; pour les invités, un réseau sans accès validé est
  traité comme un service injoignable.
- VPN permanent : au démarrage sans réseau, un redémarrage ou une extinction
  pendant l'attente ne bloque plus la reprise. Limite : une reprise déjà
  tentée (serveur injoignable, réseau perdu ensuite) reste bloquée si
  l'appareil s'éteint pendant ses essais ; une reprise déjà bloquée demande
  une connexion depuis l'app ou la tuile.
- Service injoignable : le conseil de choisir Automatique ou Stealth n'est
  plus donné qu'avec WireGuard choisi et des accès Stealth encore valables
  sur cet appareil pour l'emplacement choisi ; jamais avec OpenVPN. Limite :
  le conseil peut encore mener à un échec si la dernière connexion réussie
  n'a pas été faite à cet emplacement en WireGuard, Automatique ou Stealth.
- Changement d'emplacement en attente : à l'ouverture de l'app ou au
  renouvellement d'une session invité, un VPN lancé entre-temps par la tuile
  des réglages rapides n'est plus coupé. La carte « Changement
  d'emplacement » reste affichée ; « Reprendre le changement » arrête le VPN
  pour terminer le changement. Dès que ce VPN s'arrête (échec, « Se
  déconnecter », « Annuler »), le changement se termine de lui-même.
- Page d'accueil : après une déconnexion du compte, « Se déconnecter »,
  proposé quand le service VPN de l'app tourne sans tunnel, agit de nouveau
  sans devoir quitter l'app.
- VPN permanent : une connexion refusée avant d'arrêter le tunnel en place
  ne retire plus à ce tunnel sa restauration si Android arrête l'app.
  Limite : en OpenVPN, ce tunnel perd encore sa reconnexion automatique ;
  coupé ensuite, il s'arrête avec une erreur.
- Mention VPN : quand l'accord à la mention manque (installation ancienne,
  enregistrement illisible) alors qu'Android avait déjà autorisé FuzeVPN,
  l'app n'interroge plus Android avant l'acceptation de la mention : elle
  pouvait ainsi couper le VPN d'une autre app avant même d'afficher la mention.
- Gestionnaire de mots de passe : fermer la connexion ou « Créer mon compte »
  ne propose plus à Android d'enregistrer un mot de passe refusé ou jamais
  envoyé. Des identifiants acceptés sont proposés dès leur acceptation, y
  compris lors de la connexion à un autre compte depuis un compte invité.
- Android TV, Google TV et Fire TV : quand le trafic n'est pas protégé,
  l'écran de connexion ne propose plus le guide de la protection Android,
  écrit pour un téléphone et qui menait aux réglages VPN d'Android, et la page
  d'un arrêt de session bloqué ne propose plus « Ouvrir les réglages Android ».
  Le message qui dit que le trafic n'est pas protégé reste affiché.
- VPN permanent : pendant une reprise par Android qui attend un réseau,
  l'écran de connexion affiche « En attente de réseau », comme la notification
  et la tuile, au lieu de « Reconnexion… ». Sans blocage par Android, il dit
  toujours que le trafic n'est pas protégé.
- OpenVPN : un téléphone dont l'horloge retarde n'affiche plus « Identité
  OpenVPN incohérente » pour un certificat tout juste émis, renouvellement
  compris : l'app ne juge plus le début de sa validité, que le serveur
  vérifie avec sa propre horloge. Un certificat expiré reste refusé.
- Automatique et Stealth : quand une autre app occupe tous les ports locaux
  dont Stealth a besoin, Automatique se connecte en WireGuard direct au lieu
  d'échouer avec « Démarrage WireGuard refusé », et Stealth échoue avec
  « Stealth indisponible ».
- Appareils sans réglages VPN d'Android (téléviseurs Android 8 et 9
  notamment) : quand ces réglages ne s'ouvrent pas, « Se déconnecter » arrête
  le VPN dans l'app au lieu de ne rien faire en le laissant actif.

Limite : les traductions autres que le français et l'anglais n'ont pas toutes
été relues par un locuteur natif.

Limite : la tuile des réglages rapides et le VPN permanent ne suivent pas le
protocole affiché. Ils rejouent le transport de la dernière connexion réussie
(WireGuard direct, Automatique ou Stealth), même si Stealth a été choisi
depuis.

## English

- Protocol: Connection > Advanced options > Protocol offers four choices, each
  with a short description: Automatic (the default), WireGuard, OpenVPN and
  Stealth. A WireGuard or OpenVPN choice already made is kept.
- Stealth: for networks and countries that block VPNs, the WireGuard
  connection looks like ordinary web traffic (VLESS + REALITY, through
  Xray-core built into the app). Slower, it is meant as a fallback. The
  notification and the tile show "Stealth" while it is in use. It is offered
  only once the FuzeVPN service enables it for the account.
- Automatic: the app connects with WireGuard and, if WireGuard is blocked,
  tries Stealth in the same tunnel, without dropping the protection. Stealth
  entries are tried in the order the service gives: servers before relays.
- Stealth chosen: while the screen shows Stealth, the app never connects with
  direct WireGuard in its place. Without a usable Stealth entry for the
  location, the connection fails with "Stealth not ready": try again, or
  choose Automatic. After a refusal by the service (Stealth withdrawn from the
  account or the device, an app version too old), the connection fails too,
  the screen switches to Automatic and the notice says so: the next connection
  is an Automatic one if Stealth is still refused. When Stealth is saved but
  not offered at any point of the attempt, the screen shows Automatic and the
  app connects with Automatic, with a notice.
- Stealth, reconnection: if the Stealth entries are no longer valid during a
  reconnection, the app keeps the tunnel and traffic stays blocked instead of
  dropping the VPN. The screen stays on "Reconnecting…" and shows "Stealth not
  ready"; the notification points to the app. To get going again, cancel, then
  connect again once FuzeVPN is reachable: opening the app is not enough.
- Offline or service unreachable: the app tells apart a phone without
  Internet, a captive portal (hotel or station Wi-Fi), a network without
  validated access and an unreachable FuzeVPN service, instead of showing an
  API error. This applies to account sign-in, Google, the subscription and
  purchase restore; for guests, a network without validated access is treated
  as an unreachable service.
- Always-on VPN: when it starts without a network, a restart or a shutdown
  during the wait no longer blocks the restore. Limit: a restore already
  attempted (server unreachable, network lost afterwards) stays blocked if the
  device shuts down during its attempts; a restore already blocked needs a
  connection from the app or the tile.
- Unreachable service: the advice to choose Automatic or Stealth is now given
  only with WireGuard chosen and Stealth entries still valid on this device
  for the chosen location; never with OpenVPN. Limit: the advice can still
  lead to a failure if the last successful connection was not made to that
  location with WireGuard, Automatic or Stealth.
- Pending location change: when the app opens or a guest session is renewed,
  a VPN started meanwhile from the quick settings tile is no longer stopped.
  The "Location change" card stays; "Resume location change" stops the VPN to
  finish the change. As soon as that VPN stops (failure, "Disconnect",
  "Cancel"), the change finishes by itself.
- Welcome page: after signing out of the account, "Disconnect", offered when
  the app's VPN service runs without a tunnel, works again without leaving
  the app.
- Always-on VPN: a connection refused before it stops the tunnel in place
  no longer takes away that tunnel's restore if Android stops the app.
  Limit: with OpenVPN, that tunnel still loses its automatic reconnection;
  cut afterwards, it stops with an error.
- VPN disclosure: when the agreement to the disclosure is missing (older
  installation, unreadable record) while Android had already allowed
  FuzeVPN, the app no longer asks Android before the disclosure is accepted:
  it could thereby stop another app's VPN before even showing the disclosure.
- Password manager: closing the sign-in or "Create my account" no longer hands
  Android a refused or never-sent password to save. Accepted credentials are
  offered as soon as they are accepted, including when signing in to another
  account from a guest account.
- Android TV, Google TV and Fire TV: when traffic is not protected, the
  connection screen no longer offers the Android protection guide, written
  for a phone and leading to Android's VPN settings, and the page of a blocked
  session end no longer offers "Open Android settings". The message saying
  traffic is not protected stays.
- Always-on VPN: while a restore by Android waits for a network, the
  connection screen shows "Waiting for network", like the notification and
  the tile, instead of "Reconnecting…". Without Android's blocking, it still
  says traffic is not protected.
- OpenVPN: a phone whose clock is behind no longer shows "Inconsistent
  OpenVPN identity" for a certificate just issued, renewals included: the app
  no longer judges the start of its validity, which the server checks against
  its own clock. An expired certificate is still refused.
- Automatic and Stealth: when another app holds every local port Stealth
  needs, Automatic connects with direct WireGuard instead of failing with
  "WireGuard start rejected", and Stealth fails with "Stealth unavailable".
- Devices without Android's VPN settings (Android 8 and 9 TVs in
  particular): when those settings cannot open, "Disconnect" stops the VPN in
  the app instead of doing nothing and leaving it up.

Limit: translations other than French and English have not all been reviewed
by a native speaker.

Limit: the quick settings tile and the always-on VPN do not follow the
protocol shown. They replay the transport of the last successful connection
(direct WireGuard, Automatic or Stealth), even if Stealth was chosen since.

## Qualification / Validation

Local validation: 24 steps passed (4,365 Flutter, 691 JVM, 299 Python and 408
bridge-host tests; lint without errors or warnings). The WireGuard native
library is rebuilt with Go 1.27.4 and Xray-core 26.11.9, so it also changes the
direct WireGuard path. On x86_64 emulators, the build of the tagged commit
passed connection, location change and disconnection with WireGuard, OpenVPN
and Automatic on Android 14, the pending location change after a forced stop
and the quick settings tile on Android 14, and disconnection without Android's
VPN settings on Android 9 and on a Google TV (Android 16). On 12 December, the
release build passed the same WireGuard, OpenVPN and Automatic checks and the
forced-stop case on Android 14, and WireGuard and "Disconnect" on the Google TV
emulator: the universal APK derived from the Play bundle, re-signed with the
debug key, whose code, assets and native libraries are identical to the
bundle's. Not tried: a real Stealth entry, the arm64-v8a and armeabi-v7a builds
on a device, and two cases the emulators could not produce (opening the app
during a tile attempt, and a tile tunnel connected with a pending location
change).

---

# Android 1.1.0+80100 — 2026-12-03

## Français

- Android TV, Google TV et Fire TV : l'app s'installe sur les téléviseurs et
  se pilote à la télécommande. Le focus est toujours visible, le clavier de la
  TV ne cache plus le champ, et les liens s'affichent avec un QR code à scanner
  depuis un téléphone. Les apps propres à la TV peuvent passer hors du VPN.
  Sur Fire TV, aucun abonnement ne s'achète dans l'app : on se connecte avec un
  compte déjà abonné.
- Bloqueur de publicité : dans Compte > Protection, un interrupteur fait
  bloquer par les serveurs FuzeVPN les domaines de publicité et de pistage
  connus, en WireGuard comme en OpenVPN, sans reconnexion.
- OpenVPN : le certificat du serveur est de nouveau contrôlé
  (remote-cert-tls server), et les clés, signatures et chiffrements faibles
  sont refusés.
- OpenVPN : après une coupure, le trafic reste bloqué jusqu'au retour d'un
  réseau utilisable, puis le tunnel reprend.
- VPN permanent : quand Android arrête l'app, le tunnel attend le réseau puis
  revient seul ; la notification et la tuile affichent « En attente de
  réseau ». « Se déconnecter » est proposé si le service VPN de l'app tourne
  sans tunnel.
- Déconnexion du compte : elle est confirmée auprès du serveur, même si le
  téléphone était hors ligne au moment du geste.
- Les réglages VPN d'Android sont cités sous le libellé exact qu'Android
  affiche, dans 44 langues de plus.
- Divers : les apps désinstallées quittent la liste des apps hors VPN, et les
  champs de mot de passe n'ont plus de correction automatique.

Limite : les traductions autres que le français et l'anglais n'ont pas toutes
été relues par un locuteur natif.

## English

- Android TV, Google TV and Fire TV: the app installs on TVs and is driven
  with the remote. The focus is always visible, the TV keyboard no longer hides
  the field, and links appear with a QR code to scan from a phone. TV-only apps
  can be kept outside the VPN. On Fire TV, no subscription is sold in the app:
  sign in with an account that is already subscribed.
- Ad blocker: in Account > Protection, a switch makes the FuzeVPN servers
  block known advertising and tracking domains, with WireGuard and OpenVPN
  alike, without reconnecting.
- OpenVPN: the server certificate is checked again (remote-cert-tls server),
  and weak keys, signatures and ciphers are refused.
- OpenVPN: after a drop, traffic stays blocked until a usable network is back,
  then the tunnel resumes.
- Always-on VPN: when Android stops the app, the tunnel waits for the network
  and comes back by itself; the notification and the tile show "Waiting for
  network". Disconnect is offered when the app's VPN service runs without a
  tunnel.
- Signing out: it is confirmed with the server, even when the phone was
  offline at the time.
- The Android VPN settings are named with the exact label Android shows, in
  44 more languages.
- Also: uninstalled apps leave the list of apps outside the VPN, and password
  fields no longer use autocorrection.

Limit: translations other than French and English have not all been reviewed
by a native speaker.

## Qualification / Validation

Local validation: 24 steps passed (4,141 Flutter, 616 JVM, 275 Python and 352
bridge-host tests; lint without errors or warnings). The audit fixes were
checked on Android 8.0 to 17 emulators (x86_64) with internal builds (26 and
28 November, 1 December). On 2 December, a Google TV emulator (Android 16,
x86_64) driven by a virtual remote passed WireGuard and OpenVPN connection,
location change and disconnection, checked by the exit address, plus remote
navigation, the TV keyboard, links and apps outside the VPN. Not tried: a Fire
TV, a real TV, the TV home screen banner (the emulator's launcher needs a
Google account) and the arm64-v8a and armeabi-v7a builds on a device. On 4
December, the 1.1.0 release build passed the same WireGuard and OpenVPN checks
on the Google TV emulator: the universal APK derived from the Play bundle,
re-signed with the debug key, whose code, assets and native libraries are
identical to the bundle's.

---

# Android 1.0.0+80000 — 2026-11-25

## Français

- Apps hors VPN (split tunneling) : dans « Options avancées », les apps cochées
  passent par le réseau habituel, en WireGuard comme en OpenVPN. FuzeVPN reste
  toujours dans le VPN. Une liste changée pendant une connexion s'applique à la
  suivante, et l'écran propose « Reconnecter ».
- Emplacements : la puce « P2P » ne garde que les serveurs qui autorisent le
  P2P, et un badge doré les signale dans la liste.
- OpenVPN : le certificat se renouvelle seul, y compris pendant une reprise
  (changement de réseau, tuile, VPN permanent), sans ouvrir l'app. Son
  échéance et un bouton « Renouveler » sont dans les options de connexion.
  Après trop de demandes, l'app indique dans combien de temps réessayer.
- OpenVPN : un tunnel resté « Connecté » sans trafic, moteur bloqué, est
  détecté et repris, et son arrêt n'attend plus sans fin.
- Comptes personnels : la session se renouvelle seule, y compris en
  arrière-plan (tuile, VPN permanent).
- Quand un autre VPN prend la place, « Connexion indisponible » en donne la
  cause et, si besoin, ouvre les réglages Android.
- Android 8 et 9 : un arrêt fait dans les réglages VPN d'Android se termine sur
  « Déconnecté », et non plus sur « Connexion indisponible ».
- Après une connexion par e-mail, une adresse non confirmée affiche l'encadré
  de confirmation et son bouton « Renvoyer l'e-mail ».
- 70 langues, dont 40 nouvelles.
- Après une déconnexion, l'app peut demander un avis Google Play, trois fois
  au plus ; Google Play décide d'afficher ou non sa fenêtre.
- Fiabilité : les états de l'app et du pont VPN sont désormais explicites, ce
  qui corrige plusieurs blocages rares (demande d'autorisation VPN perdue, page
  de fin de session restée affichée, etc.).

Limite : les traductions autres que le français et l'anglais n'ont pas toutes
été relues par un locuteur natif, en particulier les 40 nouvelles langues.

## English

- Apps outside the VPN (split tunneling): in Advanced options, the checked apps
  use the usual network, with WireGuard and OpenVPN alike. FuzeVPN itself
  always stays in the VPN. A list changed while connected applies to the next
  connection, and the screen offers Reconnect.
- Locations: the P2P chip keeps only the servers that allow P2P, and a gold
  badge marks them in the list.
- OpenVPN: the certificate renews itself, including during a recovery (network
  change, tile, always-on VPN), without opening the app. Its expiry and a Renew
  button are in the connection options. After too many requests, the app says
  how long to wait.
- OpenVPN: a tunnel left "Connected" without traffic, its engine stuck, is
  detected and recovered, and stopping it no longer waits forever.
- Personal accounts: the session renews itself, including in the background
  (tile, always-on VPN).
- When another VPN takes over, "Connection unavailable" gives the cause and,
  when needed, opens the Android settings.
- Android 8 and 9: a stop made in the Android VPN settings now ends on
  "Disconnected" instead of "Connection unavailable".
- After an email sign-in, an unconfirmed address shows the confirmation box and
  its Resend email button.
- 70 languages, 40 of them new.
- After a disconnection, the app may ask for a Google Play review, three times
  at most; Google Play decides whether to show its window.
- Reliability: the states of the app and of the VPN bridge are now explicit,
  which fixes several rare hangs (lost VPN permission request, session-end page
  left on screen, and so on).

Limit: translations other than French and English have not all been reviewed
by a native speaker, especially the 40 new languages.

## Qualification / Validation

Local validation: 26 steps passed (4,003 Flutter, 538 JVM, 238 Python and 147
bridge-host tests; lint without errors or warnings). The changes were checked
on Android emulators (x86_64) with internal builds as they were made: a
pre-release campaign on Android 8 to 17 (15 November), then targeted runs for
the API limits, P2P, the review request, another VPN and split tunneling
(Android 11, 14 and 17). On 25 November, the published x86_64 build, re-signed
with the emulators' key and otherwise identical, passed a full campaign on
Android 8.0 to 17 phone emulators, a 16 KB page-size emulator and an Android 14
tablet emulator: WireGuard and OpenVPN traffic checked by the exit address,
network changes, always-on VPN, tile, certificate renewal, apps outside the
VPN, P2P filter, another VPN, review request and 200 % text. The arm64-v8a and
armeabi-v7a builds come from the same sources but were not tried on a device.
The email confirmation box was not tried on a device: no test account has an
unconfirmed address.

---

# Android 0.2.11+74018 — 2026-11-05

## Français

- La carte de connexion indique « Préparation » dès le tap sur « Se connecter »,
  au lieu de rester sur « Déconnecté » jusqu'à la réponse du tunnel. Chaque
  changement d'emplacement OpenVPN affiche sa progression : préparation,
  activation du nouveau serveur, emplacement mis à jour.
- VPN permanent : depuis Android 11, le tunnel revient seul après un arrêt de
  l'app par un plantage ou par Android, même quand la tuile des réglages
  rapides ou un autre composant relance l'app en premier. Jamais après un arrêt
  forcé, un arrêt par l'utilisateur ou une mise à jour.
- OpenVPN : une reprise automatique réutilise l'interface du tunnel, et les
  transferts ne sont plus coupés au retour du Wi-Fi (Android 11 à 16).
- Android 11 : plus de plantage au démarrage. Android 8 à 11 : plus de
  plantage quand le service VPN est arrêté juste après son démarrage.
- Texte agrandi à 200 % : les dialogues de confirmation ne coupent plus les
  mots. La page des
  licences s'intitule « Licences des composants ».
- Moins de travail pendant la connexion : les compteurs ne redessinent plus
  toute l'application, et le relevé WireGuard s'arrête quand l'app est cachée.
  L'onglet Compte ne relit plus l'abonnement à chaque visite.

Limite : Android 10 n'a pas été testé. Si la tuile ou un autre composant de
l'app (une tâche planifiée, par exemple) relance l'app avant le service de
reprise, le VPN permanent peut ne pas être rétabli : Android 10 n'indique pas
la cause de l'arrêt.

## English

- The connection card says "Preparing" as soon as Connect is tapped, instead of
  "Disconnected" until the tunnel answers. Every OpenVPN location change shows
  its progress: preparing, activating the new server, location updated.
- Always-on VPN: from Android 11, the tunnel comes back on its own after the
  app is stopped by a crash or by Android, even when the quick settings tile or
  another component restarts the app first. Never after a force stop, a user
  stop or an update.
- OpenVPN: an automatic recovery reuses the tunnel interface, so transfers are
  no longer cut when Wi-Fi comes back (Android 11 to 16).
- Android 11: no more crash at startup. Android 8 to 11: no more crash when the
  VPN service is stopped right after it starts.
- 200 % text: confirmation dialogs no longer cut words. The licenses page is
  titled
  "Component licenses".
- Less work while connected: counters no longer redraw the whole app, and the
  WireGuard sample stops while the app is hidden. The Account tab no longer
  rereads the subscription on every visit.

Limit: Android 10 was not tested. There, if the quick settings tile or another
app component (for example a scheduled job) restarts the app before the
recovery service, always-on VPN may not be restored: Android 10 does not
report why the app stopped.

## Qualification / Validation

Local validation: 24 steps passed (2,894 Flutter, 464 JVM, 237 Python and 94
bridge-host tests; lint without errors). The always-on and OpenVPN fixes were
verified on Android 11 to 17 emulators (x86_64) with the previous internal
build, which has the same recovery code. The published build ran on an Android
14 emulator (x86_64) and on a phone (arm64-v8a). The armeabi-v7a build comes
from the same sources but was not tried on a device.

---

# Android 0.2.10+74016 — 2026-10-14

Audit de qualification du 14 octobre 2026 : [Q003](VALIDATION.md#q003), [Q008](VALIDATION.md#q008), [Q009](VALIDATION.md#q009), [Q010](VALIDATION.md#q010), [Q011](VALIDATION.md#q011), [Q018](VALIDATION.md#q018), [Q020](VALIDATION.md#q020), [Q022](VALIDATION.md#q022), [Q023](VALIDATION.md#q023), [Q024](VALIDATION.md#q024), [Q025](VALIDATION.md#q025), [Q032](VALIDATION.md#q032).


## Français

- Le statut de connexion ajuste sa taille de base à la largeur des mots :
  Déconnecté reste entier sur les téléphones à texte 200 %, notamment avec
  les scaleurs linéaires Android 12/13. Les autres statuts suivent cette règle.
- L’agrandissement demandé et les libellés restent complets ; les statuts qui
  tiennent déjà gardent leur taille, y compris avec le scaleur non linéaire
  Android 14 et suivants. La région live et les boutons sont conservés.

## English

- Connection status labels fit whole words on narrow phones with 200% text,
  including Android 12/13 linear scaling. Labels keep the full accessibility
  scaler and their original size whenever they already fit. Live semantics
  and connection/stop actions are retained.

## Qualification / Validation

The **74016** client retest completed on eight VM profiles: 252/256 checks
passed, eight visual reviews and 110 display changes passed. The status word
fix is observed on Android 12/13 phones at 320/360 dp and 200% text.
Real OpenVPN passes on all eight profiles; real WireGuard/recovery passes on
Android 14–17 phones. Four Android 12/13 WireGuard translation crashes remain
reproduced. See [Q008–Q011](VALIDATION.md#q008) for exact scope.
The 14 October audit also records failed byte reproduction, isolated VM tests
and the memory-blocked 16KiB run; these do not alter the delivered APK.
One universal signed ARM APK; no AAB, Play publication or backend change.

---

# Android 0.2.9+74015 — 2026-10-14

## Français

- WireGuard charge son moteur natif au premier démarrage du tunnel, sur son
  worker. L’interface, les lectures d’état au repos et OpenVPN ne chargent
  plus ce moteur au démarrage. Cela isole ces parcours du SIGILL du runtime
  Go ARM64 traduit dans les VM Android 13.
- Les moteurs natifs et les corrections réseau/interface/favoris de 74014
  restent inchangés. La connexion WireGuard dans les VM Android 12/13 garde
  une limite de traduction ARM ; elle doit être qualifiée sur matériel ARM.

## English

- WireGuard loads its native engine on its worker when first starting a tunnel.
  Startup, idle state reads and OpenVPN no longer load that engine, isolating
  those paths from the translated ARM64 Go runtime SIGILL on Android 13 VMs.
- Native engines and the 74014 network/UI/favorites corrections are unchanged.
  WireGuard on the Android 12/13 VMs still requires native ARM qualification.

## Qualification / Validation

The user retest validates 74014 real WireGuard/OpenVPN tunnels and network recovery
on Android 14/17. This release fixes eager loading of the unused WireGuard engine;
isolated ARM tests cover initialization, idle operations and deferred worker use.
They do not establish real ARM hardware or live VPN compatibility on Android 12/13.
One universal signed ARM release APK; no AAB, Play publication or backend changes.

---

# Android 0.2.8+74014 — 2026-10-13

## Français

- L’observation des réseaux physiques WireGuard inclut les réseaux des autres
  UID sur Android 12 et suivants. Le cache des événements est recoupé chaque
  seconde avec l’inventaire local tant que le tunnel reste actif, y compris
  sans Flutter. Une entrée périmée ne peut plus maintenir « Connecté » après
  une coupure complète ; une commande de préparation ne suspend plus cette
  observation.
- Le retour du réseau exige toujours une nouvelle preuve du pair avant
  « Connecté ». Les moteurs natifs, les traductions et les corrections
  d’interface/favoris de 74013 sont conservés.

## English

- WireGuard physical network observation includes other UID networks on
  Android 12 and later. While a tunnel remains active, the event cache is
  reconciled with Android’s local inventory every second, including without
  Flutter. Stale entries cannot retain Connected after a complete outage;
  preparation commands no longer suspend observation.
- Network return still requires fresh peer evidence before Connected. Native
  engines, translations and the 74013 interface/favorites corrections are retained.

## Qualification / Validation

Le retest utilisateur de 74013 confirme les corrections du formulaire, des titres
et des favoris, ainsi que la coupure WireGuard sur Android 15/16 ; il constate
encore « Connecté » hors réseau sur Android 14/17. Les régressions 74014 portent
sur l’observation native. Les tests isolés injectent un tunnel synthétique sans
compte ni backend ; ils ne qualifient pas une connexion VPN réelle du nouvel APK.
Les crashes de traduction ARM Android 12/13 restent ouverts. Un APK universel
ARM32/ARM64 est construit et signé localement ; aucun AAB ni publication.

---

# Android 0.2.7+74013 — 2026-10-13

## Français

- WireGuard affiche l'attente de réseau après une coupure complète et confirme
  la reprise avec une nouvelle preuve du pair, en conservant le tunnel local.
  La notification et la tuile Android suivent l'état ; l'arrêt reste accessible.
- Les champs de connexion restent renseignés après une erreur et sa fermeture,
  y compris dans la fenêtre de connexion depuis les réglages invités.
- Les titres s'adaptent aux mots sur les écrans étroits avec du texte agrandi,
  sans limiter l'agrandissement d'accessibilité ni tronquer les libellés.
- Le chargement lent ou échoué des favoris possède un état distinct de la
  sauvegarde. Une lecture tardive peut aboutir et une erreur peut être retentée
  sans écraser les favoris enregistrés avant leur chargement.

## English

- WireGuard shows network waiting after complete network loss and requires
  fresh peer evidence before reporting recovery, retaining the local tunnel.
  Android notifications and the quick tile follow the state; stopping stays available.
- Login fields survive an error and its dismissal, including guest settings login.
- Headings fit whole words on narrow screens with enlarged text while retaining
  the user's accessibility scale and complete labels.
- Slow or failed favorites loading is separate from saving. Late reads can
  complete, and retry never overwrites saved favorites before they are loaded.

## Qualification / Validation

Local source corrections and regression checks; one signed ARM32/ARM64 release
APK is prepared separately. No App Bundle, Play publication, backend change or
new real VPN campaign is part of this update. Test counts and binary fingerprints
belong to the local delivery report. Android 12/13 ARM translation failures in
x86_64 emulators remain a qualification limitation for physical ARM devices.

---

# Android 0.2.6+74012 — 2026-10-11

## Français

- L’écran Fuze Premium présente les avantages, les formules et les conditions
  de renouvellement dans une nouvelle composition adaptée aux différentes tailles
  d’écran, aux thèmes et au texte agrandi.
- L’offre Google Play `freetest` est prise en charge sur `monthly` et `yearly`.
  L’essai de deux semaines apparaît seulement lorsque Google le propose au compte
  Play éligible. Le forfait normal reste disponible sinon.
- Le tarif récurrent exact reste affiché avec sa périodicité ; il n’est pas remplacé
  par le prix nul de l’essai. La date du premier débit est une prévision si l’essai
  commence aujourd’hui, avec confirmation finale dans Google Play.
- Une offre modifiée avant validation bloque le lancement avec les anciennes
  conditions et demande une nouvelle sélection. Aucun forfait n’est présélectionné.
- Les nouveaux textes sont disponibles dans les trente langues. Les reçus et
  droits restent vérifiés par le serveur, y compris pendant l’essai.

## English

- The Fuze Premium screen presents benefits, plans and renewal terms in a new
  layout that adapts to screen size, themes and large text.
- The Google Play `freetest` offer is supported on `monthly` and `yearly`.
  The two-week trial is shown only when Google returns it for the eligible
  Play account. Otherwise the regular base plan remains available.
- The exact recurring price and period remain visible alongside the free trial.
  The first charge date is estimated for a trial starting today and the final
  terms are confirmed by Google Play.
- Changed offer terms invalidate the old selection instead of silently replacing
  it. No plan is preselected.
- New copy is available in all thirty languages. Receipt and access verification
  remain server-controlled, including during the trial.

## Qualification / Validation

See [free trial integration](FREE_TRIAL.md) for Google configuration, client
behavior and backend requirements. The source changes and automated regression
checks do not establish that the live backend grants trial access correctly,
that Play Console offers are active in every region, or that a new real purchase
has been completed. No live backend inspection or change was performed for this
integration. APKs, bundles and signing credentials remain outside this repository.

---

# Android 0.2.5+74011 — 2026-10-11

## Français

- Une mention VPN dédiée explique le tunnel et les données nécessaires à la
  connexion, avec un accord explicite avant la permission Android et une
  possibilité de refuser. Elle est disponible dans les trente langues.
- Un paiement Google Play annulé puis un retour ramènent l’invité non activé à
  l’accueil. **Démarrer** conserve son libellé après l’ouverture de la connexion
  ou des formules. La session invitée reste disponible pour reprendre l’achat.
- L’affichage de bord à bord gère les barres système, le clavier et les fenêtres
  d’identification, notamment sous Android 15 et versions ultérieures.
- Une indisponibilité `node_unavailable` affiche le message traduit de serveur
  indisponible (`target_unavailable`) et propose d’actualiser les emplacements ou
  d’en choisir un autre. La reprise reste manuelle, sans recréer l’appareil.
- La référence de diagnostic d’une erreur peut être sélectionnée ou copiée.
- La navigation s’adapte mieux au texte agrandi ; les traductions de la limite
  d’appareils sont corrigées.

## English

- A dedicated VPN disclosure explains the tunnel and the data needed for the
  connection, with explicit consent before Android permission and an option
  to decline. It is available in all thirty languages.
- Cancelling Google Play checkout and going back returns a guest without a
  confirmed activation to the welcome screen. **Get started** keeps its label
  after opening sign-in or plans. The guest session is retained for a retry.
- Edge-to-edge layouts handle system bars, the keyboard and sign-in dialogs,
  including on Android 15 and later.
- A `node_unavailable` error shows the translated server-unavailable message
  (`target_unavailable`) and offers location refresh or selection of another
  location. Recovery remains manual and does not recreate the device.
- Error diagnostic references can be selected or copied.
- Navigation better accommodates large text; device-limit translations are
  corrected.

## Qualification / Validation

This is a source update and a new local Android delivery. It does not establish
which version is distributed by Google Play. APKs, App Bundles and signing
credentials are kept outside the public repository.

Regression coverage is maintained in the repository, including
[onboarding returns](../test/widget/onboarding_return_test.dart),
[edge-to-edge layouts](../test/widget/edge_to_edge_layout_test.dart),
[UI errors and diagnostics](../test/widget/app_ui_test.dart), and
[account-scoped onboarding storage](../test/native_guest_onboarding_storage_test.dart).
No current test counts or live service qualification are asserted here.

The real Google Play test purchases and VPN checks recorded for **74008** on
2026-10-04 are historical evidence for that version. They do not qualify this
new delivery. Real native Google sign-in, a real pending payment, guest purchase
restoration on another device, account creation while OpenVPN is already
connected, and complete revocation remain unconfirmed for **74011**.
