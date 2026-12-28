# Sources supplémentaires de la distribution Android

Ce dossier complète les arbres OpenVPN 3 et WireGuard Android déjà présents
dans le dépôt. Il contient les archives amont complètes d’Asio, fmt, lz4, de Go
1.27.4 et de chaque module Go de `tunnel/tools/libwg-go/go.sum` qui y a une
empreinte de ZIP. Cela inclut WireGuard Go, AmneziaWG Go, Xray-core et leurs
dépendances. Le compilateur et les outils binaires du poste de préparation ne
sont pas copiés.

`completeness.manifest.json` indique pour chaque archive la version, le
commit, l’origine, le SHA-256, les licences et l’inventaire de son contenu.
Les sommes `h1` des modules et de leurs `go.mod` ont été recalculées à partir
des archives et comparées au `go.sum` de `tunnel/tools/libwg-go`.
Les fichiers `.mod` et `.info` de `module-metadata/` contiennent uniquement
les métadonnées publiques nécessaires à un proxy de modules hors ligne : le
`.info` de chaque module y est la réponse du proxy officiel (version, date et
origine), sauf pour Wintun, btree, time et gVisor, conservés plus tôt, dont il
ne garde que la version et la date. `go_mod_only` liste les cinq `go.mod` que le
graphe de modules élagué lit sans leurs sources (`chzyer/logex`,
`chzyer/readline`, `chzyer/test`, un ancien `gopher-lua` et un ancien
`golang.org/x/sys`) : `go mod download` et `go mod verify` les exigent.

| Source | Révision conservée | Licence principale |
| --- | --- | --- |
| Asio | `asio-1-36-0`, `231cb29bab30f82712fcd54faaea42424cc6e710` | BSL-1.0 |
| fmt | `12.1.0`, `407c905e45ad75fc29bf0f9bb7c5c2fd3475976f` | MIT |
| lz4 | `v1.10.0`, `ebb370ca83af193212df4dcbadcc5d87bc0de2f0` | BSD-2-Clause pour la bibliothèque |
| Go, runtime et bibliothèque standard | `1.27.4` | BSD-3-Clause |
| WireGuard Go | `v0.0.0-20261024220952-b3bc704ef0ee` | MIT |
| AmneziaWG Go (`github.com/amnezia-vpn/amneziawg-go/v3`) | `v3.1.20260814`, `1b86b2ae0e493e7ea93f8c1a0f0cb6735b1551f1` | MIT |
| Xray-core | `v1.260327.1-0.20261109052709-676eaf66f8f0` (commit `676eaf66f8f05d4d558ee7a74b4736623d3feeb9`, `core.Version()` 26.11.9) | MPL-2.0, trois fichiers modifiés, voir plus bas |
| REALITY (`github.com/xtls/reality`) | `v0.0.0-20261108101329-4bb46b2afd8b` | MPL-2.0, code dérivé de Go sous BSD-3-Clause (`LICENSE-Go`) |
| uTLS (`github.com/refraction-networking/utls`) | `v1.8.3-0.20261108164504-a13c59ffe98b` | BSD-3-Clause |
| quic-go (`github.com/apernet/quic-go`) / qpack | `v0.61.1-0.20260806010916-184d081eef3e` / `v0.6.0` | MIT ; les logos de `assets/` sont exclus de la licence de quic-go |
| gRPC-Go / Protocol Buffers Go | `v1.85.0` / `v1.36.12` | Apache-2.0 (avec `NOTICE.txt`) / BSD-3-Clause |
| `github.com/klauspost/compress` / `cpuid/v2` | `v1.20.1` / `v2.4.2` | BSD-3-Clause, Apache-2.0 (`gzhttp`) et MIT selon les paquets / MIT |
| `github.com/juju/ratelimit` | `v1.0.2` | LGPL-3.0 avec exception de liaison statique ou dynamique |
| `github.com/miekg/dns` | `v1.1.73` | BSD-3-Clause |
| `github.com/google/uuid` / `github.com/gorilla/websocket` | `v1.6.0` / `v1.5.3` | BSD-3-Clause / BSD-2-Clause |
| `github.com/pires/go-proxyproto` | `v0.16.0` | Apache-2.0 |
| gopher-lua / gopher-luar | `v1.1.2` / `v1.0.11` | MIT / MPL-2.0 |
| go-brrr / blake3 / netipx | `v1.2.0` / `v1.4.1` / `v0.0.0-20231129151722-fdeea329fbba` | MIT / MIT / BSD-3-Clause |
| Go crypto / net / sys / text / sync | `v0.58.0` / `v0.62.0` / `v0.49.0` / `v0.43.0` / `v0.24.0` | BSD-3-Clause |
| Go exp / x509roots/fallback | `v0.0.0-20240506185415-9bf2ced13842` / `v0.0.0-20261020153306-9f2b28d4331a` | BSD-3-Clause |
| Wintun | `v0.0.0-20230126152724-0fa3db229ce2` | MIT |
| google/btree | `v1.1.2` | Apache-2.0 |
| Go time | `v0.7.0` | BSD-3-Clause |
| gVisor | `v0.0.0-20250503011706-39ed1f5ac29c` | Apache-2.0 |

Les notices individuelles et les éventuelles licences de fichiers auxiliaires
restent dans les archives ; le manifeste liste, pour chaque archive, ses
fichiers `LICENSE`, `COPYING`, `COPYRIGHT` et `NOTICE` avec leurs empreintes.
Les archives amont comprennent leurs données de tests publiques (l’archive de
`klauspost/compress`, 40 Mio, en est surtout faite). Les 28 modules marqués
`android_runtime_dependency` sont ceux que les informations de build Go de
chaque `libwg-go.so` enregistrent ; Wintun (Windows seulement, exigé par
`go mod vendor`) n’est pas compilé pour Android. btree, time et gVisor ne sont
plus dans `go.sum` : ils restent pour accompagner le module WireGuard complet.

## Reconstruction des dépendances C++

Les options exactes sont dans
`android/app/src/main/cpp/tools/prepare_openvpn3_deps.ps1`. Les archives
supplémentaires ne contiennent pas l’historique Git ; ce script d’import
strict attend des checkouts aux commits indiqués. Pour reconstruire directement
depuis les archives, les décompresser dans de nouveaux répertoires et reprendre
ses commandes CMake, avec NDK `28.2.13676358`, API `26`, mode `Release`,
`BUILD_SHARED_LIBS=OFF`, pour `arm64-v8a`, `armeabi-v7a` et `x86_64` :

- lz4 : source `build/cmake`, option `LZ4_BUILD_CLI=OFF` ;
- fmt : source racine, options `FMT_TEST=OFF`, `FMT_DOC=OFF`, `FMT_INSTALL=OFF` ;
- Asio : appliquer dans l’ordre les six patches du Core sous
  `deps/vcpkg-ports/asio`, puis copier `asio/include`.

Les archives utilisent des fins de ligne LF ; les patches importés du Core
peuvent être en CRLF. Normaliser une copie de travail des patches en LF avant
`git apply --check` et `git apply`. Les patches conservés et leurs empreintes
restent intacts. Après ces six patches, les 629 fichiers de l’en-tête Asio
correspondent au préfixe importé ; les 14 en-têtes fmt et les 6 en-têtes lz4
correspondent également, après normalisation des fins de ligne.

Une reconstruction peut produire des octets différents selon les chemins et
outils. L’import du runtime exige toujours la revue coordonnée du nouveau
préfixe et du verrou indépendant décrit dans
`android/native-provenance/README.md`.

## Reconstruction WireGuard hors ligne

`prepare_go_proxy.py` contrôle les SHA-256 du manifeste puis copie uniquement
les archives de modules de `go.sum`, leurs `.mod` et `.info`, et les `.mod`
seuls de `go_mod_only`, dans un nouveau proxy local (chemins et versions
encodés selon le protocole des proxys Go : une majuscule devient `!` suivi de
la minuscule). Il ne modifie aucun cache Go existant. Depuis la racine du
projet :

```powershell
$env:GOPROXY = python android/source-distribution/prepare_go_proxy.py C:/review/go-proxy
$env:GOMODCACHE = 'C:/review/go-module-cache'
./tools/build_wireguard_native.ps1 -GoToolchain 'C:/toolchains/go1.27.4-wireguard'
```

Ce proxy suffit à `go mod download`, `go mod verify`, `go list -deps` pour les
quatre ABI Android et `go mod vendor` de `libwg-go`, sans réseau ni autre cache.
Le fichier `go.sum` conservé contrôle les sommes
des modules. Le compilateur Go 1.27.4 et le NDK épinglé doivent être préparés
dans l’environnement de reconstruction ; l’archive `go1.27.4.src.tar.gz` fournit
les sources du runtime et de la bibliothèque standard Go, sans exécutable de
compilateur. Son SHA-256 officiel est
`73cfb8571aec0c01177687db87163d46aa20e9779672772891aa17654d9a6099`, provenant
des métadonnées de `https://go.dev/dl/?mode=json&include=all`
(`go-source-official.json`).

Le patch amont historique `goruntime-boottime-over-monotonic.diff` reste conservé.
L’adaptation exacte à Go 1.27.4 est `goruntime-go1.27.4-boottime.diff`, avec
son manifeste JSON d’empreintes originales/après patch. Elle reprend les huit
fichiers et les douze substitutions amont, et ajoute `time_linux_amd64.s`
(deux substitutions) : sur linux/amd64, `time.now` est écrit en assembleur et
lisait encore CLOCK_MONOTONIC, alors que les autres ABI Android le dérivent du
`nanotime1` corrigé. Les substitutions sont celles de l’adaptation à Go 1.26.9 ;
seuls `sys_linux_amd64.s` et `sys_linux_ppc64x.s` ont changé dans Go 1.27.4,
hors des lignes substituées, d’où leurs nouvelles empreintes. Le script vérifie
les neuf fichiers et les quatorze substitutions CLOCK_BOOTTIME, ainsi que
la détection des pages mémoire dans `os_linux.go`, à chaque invocation,
y compris après préparation ; un marqueur existant ne dispense jamais de ces
contrôles. Le Makefile Linux/macOS déclare la même adaptation et les archives
officielles de Go 1.27.4 avec leurs SHA-256, mais refuse de compiler
`libwg-go.so` (voir « Fichiers modifiés de Xray-core »).

Le rapprochement du compilateur Go 1.27.4 préparé par ce script avec l’archive
officielle a trouvé 12 017 fichiers source identiques, exactement les neuf
fichiers d’assembleur prévus modifiés et aucun fichier source manquant. Les
preuves sont `go1.27.4-source-correspondence-validation.json` et
`go1.27.4-runtime-patch-validation.json`, référencées par le composant `go` du
manifeste. Les options de compilation, quatre ABI, contrôles JNI, module en
lecture seule, construction vendue avec le correctif d’Xray-core et alignement
de 16 Kio sont dans `tools/build_wireguard_native.ps1`.

Le troisième patch de la série WireGuard Android,
`0003-go-runtime-and-handshake-update.patch`, conserve la recette Go et la pin
du module WireGuard `b3bc704ef0ee`. Celui-ci inclut le correctif amont du 25 octobre
2026 qui calcule sur 32 bits la longueur IPv6 reçue (débordement `uint16` dans
`device/receive.go`), le correctif du 6 octobre 2026 revalidant l’état et la clé
éphémère avant consommation d’une réponse de handshake, ainsi que le correctif
GRO du 22 mai 2026. Le quatrième, `0004-stealth-engine-xray-core.patch`, ajoute
Xray-core à `go.mod`/`go.sum`, sa glue Go et JNI et le correctif d’Xray-core
décrit ci-dessous.

Le cinquième patch, `0005-amneziawg.patch`, intègre AmneziaWG 3.1 dans
`libwg-go.so`. Il adapte le backend Android en espace utilisateur du projet
`amneziawg-android` (commit `5c16489e2cd9ed3a0a7a27c7445bba5238132f86`,
Apache-2.0) et relie `GoBackend.java` au moteur Go par JNI. La liaison Go
se trouve dans `tunnel/tools/libwg-go/amnezia-android.go`. Le moteur
AmneziaWG Go sous licence MIT est fourni dans son ZIP amont intact. Les
versions et sommes du module figurent dans `go.mod` et `go.sum`. Le patch corrige
aussi `api-android.go`, dont les deux moteurs partagent l’ouverture du TUN : un
démarrage qui échoue ne ferme plus deux fois le descripteur de l’interface.

Archives historiques : Go 1.24.3 et 1.26.9, WireGuard `f333402bd9cb` et
`2631ce99a06f`, `golang.org/x/crypto` v0.38.0, `x/net` v0.40.0 et `x/sys`
v0.33.0, leurs inventaires et métadonnées, et les preuves anciennes
(`go-runtime-patch-validation.json`, `source-correspondence-validation.json`,
`go1.26.9-*.json`) restent conservés pour identifier les anciennes livraisons ;
l’AAR de la 1.1.0 a été compilé avec Go 1.26.9 et l’adaptation
`goruntime-go1.26.9-boottime.diff`, gardée dans `tunnel/tools/libwg-go`. Ils ne
sont plus des composants du manifeste. Ne pas les substituer au runtime courant
ni attribuer le nouveau moteur à un ancien APK/AAB.

## Fichiers modifiés de Xray-core

Le correctif `xray-udp-queue.patch` et son manifeste `xray-udp-queue.json`
figurent dans `tunnel/tools/libwg-go`. Le script de construction
`tools/build_wireguard_native.ps1` applique les modifications par un overlay Go
et enregistre leurs empreintes dans `xrayCore.patch.files` de l’AAR. La cible
`libwg-go.so` du `Makefile` amont renvoie à ce script pour éviter de compiler
le module sans le correctif. Les trois fichiers compilés, sous MPL-2.0,
sont publiés sous
`modified/github.com/xtls/xray-core@v1.260327.1-0.20261109052709-676eaf66f8f0/`.

| Fichier et modification | SHA-256 dans l’archive du module | SHA-256 après correctif |
|---|---|---|
| `app/proxyman/inbound/worker.go`, file UDP de 16 Kio à 1 Mio, capacité du hub de 256 à 2048 et fin d’une session qui ne retire que sa propre connexion | `670e88f15842e56b9b6cfd681618d2c737c34c4f9debf850935fb52fb6e196e6` | `0675857770b882ea636f3fb27b0217aa86f06d22e41fa37fb1bc598f2f1cf989` |
| `transport/internet/splithttp/dialer.go`, cache XHTTP propre à chaque sortie | `ed4ec0d02b7f4bed517f1326c534186e7648af81fe0c974f601a1e933666d0cd` | `3a7e02b5664e8662b0996772d6021fb94a096bfad5e367e9645297fe56c838fc` |
| `transport/internet/reality/reality.go`, fermeture de la connexion TCP dont la négociation REALITY échoue | `57f294441278261976787f05a03aa3864691c1a076326909beb6c396ea3ce700` | `f02b86bc379e427d95a6d46605d4efb83f39316ec6a5f5546e159a743a747955` |

`modified_files` du manifeste les associe au module, au
correctif et à son manifeste. `tools/package_android_sources.py` refuse un
fichier publié qui n’est pas le fichier de l’archive du module avec les
substitutions du manifeste appliquées, un correctif autre que celui de l’AAR
approuvé, un fichier modifié absent et un fichier de `modified/` non
enregistré. Le reste du module est publié sans modification dans son archive.

## Ensemble à remettre

L’exporteur `tools/package_android_sources.py` rassemble ce dossier avec les
sources de l’application, Core, WireGuard Android, patches, archive OpenSSL
signée, notices, SBOM, verrous et outils de reconstruction. Ce dossier seul
n’est pas le paquet complet de l’application. Le manifeste ne déclare aucune
source native manquante.
