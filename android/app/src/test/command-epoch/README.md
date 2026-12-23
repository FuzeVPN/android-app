# Commandes système et tuile

Cette suite JVM hors ligne vérifie l'ordre entre une reprise VPN Android et les
commandes explicites. Elle extrait à chaque exécution les vrais blocs
`onSystemVpnStart`, `toggleFromQuickTile`, `cancelSystemStart` et les préfixes
d'admission WireGuard/OpenVPN depuis `AndroidVpnBridge.kt`.

Le template fournit seulement des frontières synthétiques pour Android, le
registre durable, la session et les moteurs. Il ne démarre pas de TUN et ne lit
aucun Keystore réel. Les deux connexions conservent leur vrai préfixe de garde
dans le mutex de transition du harness. Les profils y sont directs : le plan
furtif est absent et la reprise attend, comme avant, un réseau validé.

Exécution (31 tests JUnit) avec les dépendances déjà en cache :

```powershell
& android/app/src/test/command-epoch/run.ps1 -OutputDirectory C:/temp/vpn-command-epoch
```

Le dossier de sortie doit être extérieur au dépôt ou dans son dossier racine
`build/`. Les dossiers de sources sont refusés. La suite ne fait pas partie de
la découverte automatique de `testDebugUnitTest` : ce runner direct est son
point d'entrée. Il conserve les sources extraites, les journaux et le reçu JSON
(empreintes du pont, du template, des autres sources lues et du lanceur
`HostJUnit.java`, qui compte les cas).
`-JavaHome` et `-ModuleCache` permettent de passer explicitement le JDK et le
dossier `caches/modules-2/files-2.1` de Gradle. Par défaut, le runner utilise
`JAVA_HOME` (ou Java dans PATH), puis `GRADLE_USER_HOME` (ou le dossier `.gradle`
standard du profil). Aucune dépendance manquante n'est ignorée ou téléchargée.

Pour vérifier que les assertions rejettent un ancien bridge, utiliser
`-BridgeSource <copie-source-avant-correction> -ExpectFailure` avec un autre dossier
de sortie. Un succès du script signifie alors que JUnit a effectivement rejeté
l'ancien code ; son code de retour brut reste dans `execution.json`.

Cas couverts : anciennes lectures et callbacks d'erreur, connexions anciennes
réussies, deux protocoles, refus de reprise, duplicats avant déverrouillage et
pendant l'attente du réseau (avant la réservation, l'état resté READY, comme
après elle), réservation interrompue par une commande plus récente,
priorité d'un arrêt déjà en file et linéarisation des publications avec admission
et annulation système. Une préemption après libération du mutex de réservation
vérifie aussi qu'un ancien système ne peut réécrire CONNECTING après le CONNECTED
d'une nouvelle commande explicite.

Le registre de la fixture distingue READY, RESERVED, BLOCKED et la tombe. Les
cas du 29/10 font partager le même epoch de requête à la reprise système et à
une commande explicite :
- reprise refusée qui tient le mutex devant une tuile ou une connexion Flutter
  (H-E22-N01-01) ;
- reprise admise puis dépassée par une connexion Flutter antérieure, et rappel
  système pendant une connexion explicite qui échoue (A08-vpn-bridge-01) ;
- ancien clic de tuile après l'échec d'une reprise admise, y compris en file
  derrière cet échec (H-E22-N01-02) ;
- reprise annulée par une commande qui ne publie rien (A08-vpn-bridge-02) ;
- refus local de la tuile sans erreur globale (A11-03) ;
- reprise restée sans réponse qui garde la réservation et se relance, sans
  erreur, jusqu'à un arrêt explicite ; l'admission d'une commande explicite
  (l'ancien clic de tuile qu'elle laisse passer) y met fin aussitôt (26/11/2026) ;
- démarrage par Android sans réseau, qui attend avant de rien réserver ni
  admettre (audit du 9/12/2026, A3) : un doublon pendant cette attente
  n'annule ni un arrêt explicite ni la reconnexion automatique ; un ancien clic
  de tuile, que ce démarrage non réservé laisse passer, y met fin et se
  connecte ; son annulation sans publication ne laisse pas CONNECTING. Les
  mêmes cas après la réservation perdent le réseau au moment de réserver.

L'attente d'un réseau ne lit le réseau qu'à un signal du rappel réseau
(`PhysicalNetworkSignal`) : la fixture n'en émet aucun. Elle ne renouvelle aucun
certificat OpenVPN, donc ne connaît aucun `Retry-After`
(`renewalRetryAfterMillis`) : une reprise qui échoue suit la pause habituelle.

Sur un pont antérieur à la garde d'autorité explicite, le runner ajoute deux
fonctions vides (`admitExplicitCommand`, `closeTunnelHold`) pour que le contrôle
négatif compile.
