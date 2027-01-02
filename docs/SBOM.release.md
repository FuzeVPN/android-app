# Inventaires release : résolution et contenu observé

Documents produits depuis le **19 octobre 2026** avec
`tools/generate_release_sbom.py`, sans réseau, compilation, extraction sur
disque ni exécution d'un binaire. Les quatre plus récents sont ceux de la
**1.4.4**, de la **1.4.3**, de la **1.4.2** et de la **1.4.0** ; les quatre autres décrivent la 0.2.10, avant Xray-core, AmneziaWG et la demande
d'avis Google Play.

Le [SBOM de sources limité](SBOM.spdx.json) conserve son périmètre et ses
constats historiques du 14 octobre. Huit documents SPDX 2.3 séparent les
snapshots de préparation, les entrées finales et les octets d'AAB observés.
Ils ne constituent pas une attestation de reconstruction ou une qualification
complète des composants internes Flutter, des licences ou des vulnérabilités.

| Document | Sujet et preuve |
| --- | --- |
| [SBOM.release.1.4.4.spdx.json](SBOM.release.1.4.4.spdx.json) | Entrées de la version **1.4.4+80404** lues le 02/01/2027 à 08:50:15 UTC dans l'arbre de travail, avant son commit, **et** AAB local non signé de cette version, compilé le 02/01, label `1.4.4-80404-unsigned-local-aab`, scope `unsigned-worktree`, SHA-256 `46417b0951407fe4bfa74c4ebb1c3c72909158a3ae6cfc3699e2aa1cc92dc538` ; 174 paquets, 732 fichiers ; SHA-256 du document `57b458296ccc65b711c99a5aa295d6c2e41412081ab6541a0d45f2358d052cc4`. L'AAB signé et les APK publiés sont d'autres fichiers, non inspectés ici. |
| [SBOM.release.1.4.3.spdx.json](SBOM.release.1.4.3.spdx.json) | Entrées de la version **1.4.3+80403** lues le 28/12/2026 à 13:46:15 UTC dans l'arbre de travail, avant son commit, **et** AAB local non signé de cette version, compilé le 28/12, label `1.4.3-80403-unsigned-local-aab`, scope `unsigned-worktree`, SHA-256 `414fdcb2451f48ea4be59a6847854826fe2718fa6f2f2c301d868b3d1046bcdb` ; 174 paquets, 732 fichiers ; SHA-256 du document `fb07dc778797b73892352abde0dfe5eb589b00ff9513ad70c6f8f81c24504ca6`. L'AAB signé et les APK publiés sont d'autres fichiers, non inspectés ici. |
| [SBOM.release.1.4.2.spdx.json](SBOM.release.1.4.2.spdx.json) | Entrées de la version **1.4.2+80402** lues le 23/12/2026 à 14:25:16 UTC dans l'arbre de travail, avant son commit, **et** AAB local non signé de cette version, compilé le 23/12, label `1.4.2-80402-unsigned-local-aab`, scope `unsigned-worktree`, SHA-256 `af8b00c3c1721b47ac0d648967a92b22bbcc4ad19e907ba3542e9cd785ed0feb` ; 174 paquets, 732 fichiers ; SHA-256 du document `97f82f16069919374a39d96b651c655846b771b74ef5ccd93f341b706cb19b8f`. L'AAB signé et les APK publiés sont d'autres fichiers, non inspectés ici. |
| [SBOM.release.1.4.0.spdx.json](SBOM.release.1.4.0.spdx.json) | Entrées de la version **1.4.0+80400** lues le 22/12/2026 à 10:33:55 UTC, identiques à celles du commit `3c3b7be` (tag `v1.4.0`), **et** AAB local non signé de cette version, compilé le 19/12, label `1.4.0-80400-unsigned-local-aab`, scope `unsigned-worktree`, SHA-256 `f3b456c641a7fa4feeef7011bc4d49023072c5cb37682909b67ce531f72fee21` ; 174 paquets, 730 fichiers ; SHA-256 du document `69553388da07aaf2346d03b68d4eb309549d9c0c6a585a6bf926265a7ab9a542`. L'AAB signé et les APK publiés sont d'autres fichiers, non inspectés ici. |
| [SBOM.release.sources.spdx.json](SBOM.release.sources.spdx.json) | **Snapshot préparatoire du 19/10 à 01:38:29 UTC, entrées exactes archivées** : classpaths release, résolution Pub, AAR WireGuard et informations Go lues dans ses ELF. Conservé inchangé ; la métadonnée AAR a été finalisée ensuite. Aucun AAB n'est déclaré produit par ce snapshot. |
| [SBOM.release.74016.spdx.json](SBOM.release.74016.spdx.json) | Même snapshot préparatoire archivé **et**, comme sujet indépendant, l'AAB local historique `0.2.10+74016`. Conservé inchangé et reproductible avec ses entrées et son générateur archivés. Aucune relation affirmant qu'il a été construit avec les entrées corrigées n'est ajoutée. |
| [SBOM.release.audit-corrected.spdx.json](SBOM.release.audit-corrected.spdx.json) | Entrées finales lues le 19/10 à 02:19:26 UTC **et** AAB local `workingtree-fix20261019`, scope `unsigned-worktree`, SHA-256 attendu vérifié. Le document observe un binaire construit dans l'arbre de travail ; il n'atteste ni commit propre, ni livraison, ni recette VPN. |
| [SBOM.release.corrections-20261028.spdx.json](SBOM.release.corrections-20261028.spdx.json) | Entrées lues le 28/10 à 01:49:25 UTC **et** AAB local `workingtree-fix20261028`, scope `unsigned-worktree`, SHA-256 `7b19aff4443c689cf657b64659690b09552f7a3e8148106e0a1cd607919136c5` ; 137 paquets, 693 fichiers ; SHA-256 du document `e1c5e441729c203c6fe67d1aa468b89999ee4b18101d4b3748d40f84e013ea8c`. Produit avant la correction A17-supply-chain-04 (voir ci-dessous). |

## Versions et périmètres

`android/gradle/dependency-locks/app-patched.lockfile` sélectionne **76
coordonnées Maven dans `releaseRuntimeClasspath`**. Les snapshots du 19 et du 28
octobre en comptaient 74. Depuis le 19 novembre 2026 s'y ajoutent
`com.google.android.play:review:2.0.2` et `com.google.android.play:core-common:2.0.4`,
pour la demande d'avis Google Play. Seuls les documents de la 1.4.0, de la
1.4.2, de la 1.4.3 et de la 1.4.4 les contiennent ; les quatre documents d'octobre ne sont pas régénérés.

L'union avec `releaseCompileClasspath` contient 85 coordonnées (83 en octobre),
chacune avec une identité comprenant sa version et la liste exacte de ses
configurations. Les configurations de tests, debug, lint et outils ne sont pas
assimilées au runtime release. Le verrou utilisé et son empreinte figurent dans
le snapshot.

La comparaison avec l'ancien inventaire distingue **50 modules absents** (48 en
octobre) et **deux modules présents à une autre version** : cela fait 52 PURL de
version exacte absents, et non 52 nouveaux modules. Les deux versions de
compilation et de runtime sont conservées séparément :

| Module | Compilation release | Runtime release |
| --- | --- | --- |
| `androidx.core:core-ktx` | `1.16.0` | `1.17.0` |
| `androidx.annotation:annotation` | `1.9.1` | `1.10.0` |

La relation SPDX `DEPENDS_ON` du snapshot vers une coordonnée runtime signifie
« sélectionné par ce verrou pour ce classpath ». Elle **ne prouve pas que R8 a
conservé le code de cette bibliothèque**. L'annotation
`binaryPresenceAfterR8: not-established` l'indique pour chaque coordonnée. Les
métadonnées de dépendances de l'AAB et son mapping R8 sont inventoriés comme
fichiers, sans être promus en preuve d'inclusion individuelle. Le verrou ne
permet pas de reconstruire toutes les arêtes transitives du graphe ; il donne
l'ensemble exact de ses coordonnées sélectionnées.

Pub reste un inventaire de résolution comprenant les dépendances de
développement et les plugins d'autres plateformes. Le rôle déclaré et le hash
d'archive du lockfile sont conservés. Leur présence après compilation AOT
Android n'est pas inférée. La version Flutter sélectionnée ne devient pas une
preuve de la version de chacun des composants internes de `libflutter.so`.

## Composants natifs déclarés et moteur Flutter (générateur du 29 octobre 2026)

Depuis la correction A17-supply-chain-04, chaque document produit par le
générateur contient aussi :

- **Asio, fmt et lz4** (`DEPENDENCIES-METADATA.json` du préfixe natif) : un
  paquet par source, à sa référence et à son commit, PURL `pkg:github/…@<commit>`,
  licence déclarée relue dans les métadonnées (BSL-1.0, MIT, BSD-2-Clause), les
  six patches Asio maintenus par OpenVPN en annotation. Ils sont compilés dans
  `libfuzevpn_openvpn.so` avec OpenVPN 3 Core et OpenSSL ;
- **wireguard-tools** au commit du sous-module revu
  (`tools/import_wireguard_android.ps1`), licence déclarée `GPL-2.0-only`
  (alternatives MIT et netlink LGPL-2.1-or-later en annotation). Les
  `jni/*/libwg.so` et `libwg-quick.so` de l'AAR approuvé lui sont reliés par
  `GENERATED_FROM` ;
- **le moteur Flutter** : les artefacts `io.flutter:*_release` épinglés par
  `android/gradle/verification-metadata.xml` (ils sont exclus des verrous
  Gradle par `android/build.gradle.kts`), avec leur PURL Maven
  `pkg:maven/io.flutter/<artefact>@1.0.0-<révision>` et leurs empreintes.

Lorsqu'un AAB est inspecté, chaque `libflutter.so` est lu : la bannière de
version Dart devient un paquet `Dart SDK runtime` (PURL
`pkg:github/dart-lang/sdk@<version>`) relié par `STATIC_LINK`, et la révision
du moteur trouvée dans le binaire le relie par `GENERATED_FROM` à l'artefact
épinglé de même ABI. Un `libwg.so`/`libwg-quick.so` de l'AAB n'est relié à
wireguard-tools que s'il est identique à l'octet près à l'entrée de l'AAR
approuvé. Depuis leur exclusion (`packaging.jniLibs.excludes`,
A17-supply-chain-05), un AAB n'en contient plus : `wireguardToolsLibraries`
est vide et wireguard-tools reste seulement relié aux entrées de l'AAR. Le
générateur refuse tout AAB qui en contient encore, quel que soit son périmètre,
sauf les trois AAB inspectés avant l'exclusion (`PRE_EXCLUSION_AABS` :
`f39d06bb…`, `f6ca8698…` et `7b19aff4…`, ceux des documents d'octobre), décrits
tels qu'ils sont. En amont, le contrôle `native-libraries-approved` de
`tools/test_wireguard_release_gate.ps1` refuse déjà une fusion qui les contient. Pour `libfuzevpn_openvpn.so`, les composants statiques sont listés
dans l'annotation `observedBinary.openVpnLibraries` comme déclarés par la
provenance native, sans relation : leurs versions internes ne sont pas lues
dans le binaire.

Contrôle du 29 octobre sur l'AAB du 28/10 (`7b19aff4…`, scope
`unsigned-worktree`) : 146 paquets au lieu de 137, Dart **3.12.2** et la
révision moteur `69c8c617…` relevés dans les deux `libflutter.so`, les quatre
bibliothèques wireguard-tools identiques à celles de l'AAR. Les quatre documents
SPDX d'octobre ont été produits avant cette correction et ne contiennent pas ces
paquets ; ceux de la 1.4.0, de la 1.4.2, de la 1.4.3 et de la 1.4.4 les contiennent (Dart **3.13.7** et la révision moteur
`cf636b1d…` relevés dans les trois `libflutter.so`).

L'outil de livraison ne produit pas d'inventaire SPDX et n'en ajoute pas aux
fichiers publiés : celui de la dernière version se trouve dans ce dossier. À
chaque changement du moteur WireGuard, de Go ou d'une coordonnée Maven du
runtime release, en générer un nouveau et mettre à jour le tableau ci-dessus et
les deux README. `tools/tests/test_supply_chain_docs.py` échoue tant que
l'inventaire lié par les README ne contient pas ces composants à leur version
actuelle. Il ne compare pas l'empreinte de l'AAR : un AAR recompilé aux mêmes
versions avec d'autres sources ne le fait pas échouer, et demande lui aussi un
nouvel inventaire à la version suivante.

## Go : outil de compilation et runtime statique

L'AAR courant porte le SHA-256
`0d563df342537d27aa4f9a07f257475676205d02c744d3a323b521d77275961b` (avec le
moteur AmneziaWG et Xray-core, assemblé à partir de l’AAR officiel, voir NATIVE_DEPENDENCIES.md).
Le générateur vérifie son empreinte, celles des ABI et des entrées de sources Go
énumérées par sa provenance. Les informations de chaque `libwg-go.so` sont
décodées depuis l'enregistrement ELF Go build-info : une simple chaîne de
version trouvée dans un fichier n'est pas acceptée.

- Le compilateur courant est représenté comme dépendance de construction
  **Go 1.27.4**.
- Le runtime et la bibliothèque standard **Go 1.27.4** sont un paquet distinct,
  relié par `STATIC_LINK` aux bibliothèques de l'AAR qui l'incorporent.
- Les enregistrements de modules incorporés indiquent WireGuard
  `v0.0.0-20261024220952-b3bc704ef0ee`, Xray-core
  `v1.260327.1-0.20261109052709-676eaf66f8f0`, AmneziaWG Go `v3.1.20260814`
  et 25 autres modules (28 en tout).
  Ils ne prouvent pas la présence de tous les paquets ou symboles d'un module,
  notamment d'un symbole visé par une CVE.
- `libwg-go.so` est compilé en `-mod=vendor` : ses enregistrements de modules ne
  portent pas d'empreinte `h1:`. Celle du `go.sum` de la provenance (lui-même
  vérifié contre `nativeBuild.sourceHashes`) est alors reportée dans l'annotation
  du module, avec `goSumSource: go.sum of the AAR provenance` ; une empreinte
  lue dans l'ELF reste marquée `build-info`.

### Fichiers modifiés de Xray-core (générateur du 12 décembre 2026)

Le build natif compile `app/proxyman/inbound/worker.go`,
`transport/internet/splithttp/dialer.go` et
`transport/internet/reality/reality.go` d'Xray-core avec le
correctif revu `xray-udp-queue.patch`, par un overlay qui ne laisse aucune trace
dans les informations de build Go. Le générateur lit donc `xrayCore` dans les
métadonnées de l'AAR : le correctif et son manifeste `xray-udp-queue.json`
doivent figurer parmi les entrées hachées de `nativeBuild.sourceHashes` et avoir
les empreintes enregistrées, avec le même module, la même version, le même
commit et la même licence. Chaque fichier indiqué dans `xrayCore.patch.files`
est lu sous `android/source-distribution/modified/github.com/xtls/xray-core@<version>/`.
Le générateur reconstitue le fichier amont en inversant les substitutions et vérifie
les deux empreintes. L'inventaire couvre les éléments suivants.

- chaque fichier amont et sa version modifiée, avec leurs SHA-256 et SHA-1, reliés
  par `FILE_MODIFIED` (fichier modifié vers fichier amont) et annotés du
  module, du commit et de la licence déclarée **MPL-2.0** ;
- le correctif, relié à chaque fichier amont par `PATCH_APPLIED`
- chaque `libwg-go.so` de l'AAR relié à chaque fichier modifié par `GENERATED_FROM`
- le paquet du module Xray-core avec `licenseDeclared: MPL-2.0` et son
  emplacement `git+https://github.com/xtls/xray-core@<commit>` ;
- l'entrée `coverage.modifiedUpstreamFiles` de l'annotation du document.

Un module Xray-core lié sans `xrayCore` dans les métadonnées, une autre version,
un autre correctif, un correctif absent des entrées hachées ou un fichier publié
différent sont refusés. Le contrôle historique du 5 décembre 2026 relevait
170 paquets et 19 fichiers. Il concernait uniquement le correctif UDP.
Le contrôle du 12 décembre 2026 sur les entrées du dépôt et l’AAR reconstruit
relève 170 paquets et 21 fichiers. Le correctif XHTTP ajoute le fichier amont
et le fichier modifié du cache.
Le contrôle du 22 décembre 2026 relève 172 paquets et 23 fichiers. Le correctif
REALITY ajoute le fichier amont et le fichier modifié de la négociation.
- L'AAB historique conserve son runtime **Go 1.24.3** et sa version WireGuard
  `v0.0.0-20250521234502-f333402bd9cb`, lus directement dans les deux ABI livrées.
  Ils ne sont pas remplacés dans l'inventaire par les versions nouvellement
  construites dans l'AAR.

La composition binaire des autres bibliothèques est attestée au niveau des
fichiers et empreintes observés. Les versions internes OpenSSL/OpenVPN et les
internes du moteur Flutter ne sont pas déduits du seul nom d'une bibliothèque.
Les pins de sources natifs figurent dans le snapshot de construction avec cette
limite explicite.

## AAB local de corrections, distinct de l'historique

Le troisième document observe la copie construite par l'axe 19 :

- Origine :
  `corrections-20261019/checks/a19/builds/normal-20261019-021212-231/app-release-74016-worktree.aab`.
- Label : `workingtree-fix20261019` ; scope explicite : `unsigned-worktree`.
- SHA-256 :
  `f6ca8698ad34420c03ea2923e9aaee4d7aef1f45efaa14303c15e6ca4c58953d` ;
  taille : 65 869 893 octets.
- 677 entrées AAB, dont les bibliothèques Go ARM64 et ARM32 ; les deux
  enregistrements ELF confirment Go **1.26.9** et WireGuard
  **v0.0.0-20261006164505-2631ce99a06f**. Aucun fichier de signature JAR n'est
  présent. La validation bundletool est passée sur l'axe 19.
- 137 paquets et 693 fichiers dans le document combiné : les 677 entrées AAB
  et les 16 entrées de l'AAR sont des observations d'archives séparées.

Les hashes des ELF après le traitement de packaging Android peuvent différer
de ceux de l'AAR. Les enregistrements Go ci-dessus sont lus directement dans
l'AAB ; la seule égalité d'une version n'est pas présentée comme preuve
d'identité de tous ses octets. Les preuves de transformation du packaging et
le relevé des fichiers de l'arbre de travail appartiennent à l'axe 19/racine.
Le SBOM ne crée pas de relation de provenance entre son snapshot partiel
d'entrées et ce binaire. Il ne qualifie pas une recette VPN, une distribution
Play ou une version livrée.

## Identité de l'AAB historique

- Origine locale observée : `build/app/outputs/bundle/release/app-release.aab`,
  étiqueté explicitement « historical-0.2.10+74016-local-aab ».
- SHA-256 :
  `f39d06bb0699f5f08f03726bbaf20e3bd6ec8185a5eae2f1e5cf9926322b1651`.
- 677 entrées de l'AAB observées ; 16 entrées de l'AAR courant observées
  séparément. Le document combiné inventorie donc 693 fichiers, sans assimiler
  ces deux archives à une seule livraison.
- Ce hash désigne l'AAB local, pas l'APK historique identifié par d'autres
  preuves, ni une signature/distribution Google Play, ni un futur binaire
  contenant les corrections du 19 octobre.

## AAB local de la 1.4.4

- Origine : `build/app/outputs/bundle/release/app-release.aab`, compilé le
  02/01/2027 dans une copie de l'arbre de travail. Le manifeste porte 1.4.4 et
  80404, et aucun fichier de signature JAR n'est présent.
- 709 entrées de l'AAB, avec `libwg-go.so` et `libflutter.so` pour les trois ABI
  (ARM64, ARMv7 et x86_64). Les trois `libwg-go.so` sont ceux de l'AAR WireGuard
  de la 1.4.3 (`0d563df3`), repris sans changement : après retrait des symboles
  (`llvm-strip --strip-unneeded` du NDK 28.2.13676358, comme le fait Gradle),
  leurs octets sont identiques.
- OpenVPN 3 Core est le seul composant natif tiers modifié depuis la 1.4.3 : ses
  entrées déclarent un quatrième patch, repris de `release/3.11.9`.
- Le document ne relie pas cet AAB aux entrées par une relation de provenance,
  comme pour les précédents.

## AAB local de la 1.4.3

- Origine : `build/app/outputs/bundle/release/app-release.aab`, compilé le
  28/12/2026 dans l'arbre de travail. Le manifeste porte 1.4.3 et 80403, et aucun
  fichier de signature JAR n'est présent.
- 709 entrées de l'AAB, avec `libwg-go.so` et `libflutter.so` pour les trois ABI
  (ARM64, ARMv7 et x86_64). Les trois `libwg-go.so` sont ceux de l'AAR WireGuard
  dont l'empreinte commence par `0d563df3`, refabriqué pour cette version : après
  retrait des symboles (`llvm-strip --strip-unneeded` du NDK 28.2.13676358, comme
  le fait Gradle), leurs octets sont identiques.
- Les autres fichiers du document sont les entrées de l'AAR WireGuard et, pour
  Xray-core, les fichiers amont, leurs versions modifiées et le correctif.
- Le document ne relie pas cet AAB aux entrées par une relation de provenance,
  comme pour les précédents.

## AAB local de la 1.4.2

- Origine : `build/app/outputs/bundle/release/app-release.aab`, compilé le
  23/12/2026 dans l'arbre de travail. Le manifeste porte 1.4.2 et 80402, et aucun
  fichier de signature JAR n'est présent.
- 709 entrées de l'AAB, avec `libwg-go.so` et `libflutter.so` pour les trois ABI
  (ARM64, ARMv7 et x86_64). Les trois `libwg-go.so` sont ceux de l'AAR WireGuard
  dont l'empreinte commence par `35c3e293`, refabriqué pour cette version : après
  retrait des symboles (`llvm-strip --strip-unneeded` du NDK 28.2.13676358, comme
  le fait Gradle), leurs octets sont identiques.
- Les autres fichiers du document sont les entrées de l'AAR WireGuard et, pour
  Xray-core, les fichiers amont, leurs versions modifiées et le correctif.
- Le document ne relie pas cet AAB aux entrées par une relation de provenance,
  comme pour les précédents.

## AAB local de la 1.4.0

- Origine : `build/app/outputs/bundle/release/app-release.aab`, conservé du
  dossier de compilation du 19 décembre 2026. Le manifeste porte 1.4.0 et 80400,
  et aucun fichier de signature JAR n'est présent.
- 709 entrées de l'AAB, avec `libwg-go.so` et `libflutter.so` pour les trois ABI
  (ARM64, ARMv7 et x86_64). Les trois `libwg-go.so` portent Go **1.27.4**,
  WireGuard, Xray-core et AmneziaWG Go aux versions de l'AAR ; aucun
  `libwg.so` ni `libwg-quick.so`.
- Les 21 autres fichiers du document sont les 16 entrées de l'AAR WireGuard et,
  pour Xray-core, les deux fichiers amont, leurs versions modifiées et le correctif.
- Le document ne relie pas cet AAB aux entrées par une relation de provenance,
  comme pour les précédents.

## Régénération déterministe

Python 3.10 ou plus récent et sa bibliothèque standard suffisent. Le dossier
racine est déduit du script ; `--root` permet de sélectionner explicitement un
autre arbre. La date est explicite, pour que les mêmes entrées, le même
générateur et les mêmes paramètres produisent exactement les mêmes octets.

Depuis la racine du dépôt :

```powershell
python tools/generate_release_sbom.py --created 2026-10-19T02:19:26Z --output new-sources.spdx.json
```

Cette commande crée un **nouveau** snapshot des entrées présentes. Les deux
documents préparatoires restent inchangés. Leurs 17 entrées exactes, leur
générateur initial et les documents sont figés dans le dossier local
`corrections-20261019/checks/a07/historical/` : manifest de 20 fichiers vérifiés,
aucune entrée manquante. L'ancien AAB y a été copié exclusivement avant
écrasement du chemin de build, puis passé en lecture seule. Les deux documents
initiaux ont été reproduits à l'octet près avec ce jeu figé.

La reproduction historique exige ce jeu archivé et le générateur correspondant.
L'empreinte attendue empêche qu'un nouveau binaire au même chemin reçoive
l'ancien label :

```powershell
python ../corrections-20261019/checks/a07/historical/source-inputs/tools/generate_release_sbom.py --root ../corrections-20261019/checks/a07/historical/source-inputs --created 2026-10-19T01:38:29Z --aab ../corrections-20261019/checks/a07/historical/app-release-74016-f39d06bb.aab --binary-label historical-0.2.10+74016-local-aab --binary-sha256 f39d06bb0699f5f08f03726bbaf20e3bd6ec8185a5eae2f1e5cf9926322b1651 --binary-origin "build/app/outputs/bundle/release/app-release.aab (historical local 74016)" --output verify-historical.spdx.json
```

Le troisième document ne se reproduit à l'octet près qu'avec le générateur et
les entrées archivés de l'axe 19, sur le modèle de la commande historique
ci-dessus : l'empreinte du générateur entre dans le namespace. Le générateur
courant accepte encore la commande suivante, puisque cet AAB est antérieur à
l'exclusion de wireguard-tools, mais il produit un autre document (contrôle du
30 octobre : autre namespace, 147 paquets au lieu de 137) :

```powershell
python tools/generate_release_sbom.py --created 2026-10-19T02:19:26Z --aab ../corrections-20261019/checks/a19/builds/normal-20261019-021212-231/app-release-74016-worktree.aab --binary-label workingtree-fix20261019 --binary-scope unsigned-worktree --binary-sha256 f6ca8698ad34420c03ea2923e9aaee4d7aef1f45efaa14303c15e6ca4c58953d --binary-origin "corrections-20261019/checks/a19/builds/normal-20261019-021212-231/app-release-74016-worktree.aab (unsigned local worktree build)" --output verify-corrected.spdx.json
```

Les identités SPDX et le namespace dérivent des empreintes des entrées, du
générateur, du binaire éventuel et de la date explicite. Une modification
d'entrée pendant la génération fait échouer le contrôle. Les versions
incompatibles entre AAR, métadonnées et ELF Go sont rejetées. Aucun chemin de
poste ni flag de linker arbitraire n'est exporté depuis Go build-info.

## Vérification et reste à qualifier

```powershell
python -m unittest discover -s tools/tests -p test_generate_release_sbom.py -v
```

Les **50 tests** couvrent notamment les 48 omissions de modules et deux écarts
de version, les deux versions de chaque configuration, le runtime Go statique,
la coexistence des anciens/nouveaux runtimes, les composants natifs
Asio/fmt/lz4, wireguard-tools et le moteur Flutter/Dart (y compris sur les
  entrées réelles du dépôt), l'attribution des fichiers modifiés de Xray-core et
ses refus, les empreintes des livrables, l'absence de
provenance inventée, la distinction historique/unsigned-worktree, la stabilité
de génération et le rejet des entrées corrompues ou remplacées.

L'inventaire corrige la lacune de résolution et de représentation du runtime Go
du constat D18-03. La qualification complète du contenu Java conservé par R8,
des internes Flutter et de la correspondance d'un AAB destiné à une livraison
avec les sources corrigées demande des preuves propres au build concerné. Ce
document ne clôt pas ces limites par déclaration.
