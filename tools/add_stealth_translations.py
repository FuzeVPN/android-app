"""Locally authored copy for the stealth mode, its protocol options and the offline / unreachable API notices."""
from pathlib import Path
import json
import re

ROOT = Path(__file__).resolve().parents[1]
# One text per line, in this order (WireGuard, OpenVPN and Stealth stay as they are; Automatic is translated).
FIELDS = (
    'network_offline title', 'network_offline message',
    'network_captive_portal title', 'network_captive_portal message',
    'network_unvalidated title', 'network_unvalidated message',
    'api_unreachable title', 'api_unreachable message', 'api_unreachable message with the Stealth advice',
    'stealth_entries_unavailable title', 'stealth_entries_unavailable message',
    'stealth_engine_unavailable title (also stealth_preference_unavailable)', 'stealth_engine_unavailable message',
    'stealth_handshake_timeout title', 'stealth_handshake_timeout message',
    'cached_profile_unavailable title', 'cached_profile_unavailable message',
    'stealth_preference_unavailable message',
    'stealth_update_required title', 'stealth_update_required message',
    'guest offline message',
)
# Select cases added before other{...}: (message, ((case, field index), ...)).
SELECTS = (
    ('notice_api_title', (('network_offline', 0), ('network_captive_portal', 2), ('network_unvalidated', 4),
                          ('api_unreachable', 6))),
    ('notice_api_message', (('network_offline', 1), ('network_captive_portal', 3), ('network_unvalidated', 5),
                            ('api_unreachable', 7))),
    ('notice_native_title', (('stealth_entries_unavailable', 9), ('stealth_engine_unavailable', 11),
                             ('stealth_handshake_timeout', 13), ('cached_profile_unavailable', 15))),
    ('notice_native_message', (('stealth_entries_unavailable', 10), ('stealth_engine_unavailable', 12),
                               ('stealth_handshake_timeout', 14), ('cached_profile_unavailable', 16))),
    ('notice_controller_title', (('stealth_preference_unavailable', 11), ('stealth_update_required', 18))),
    ('notice_controller_message', (('stealth_preference_unavailable', 17), ('stealth_update_required', 19))),
)
# Plain messages, each after its anchor: (key, anchor, field index).
KEYS = (
    ('notice_apiUnreachable_stealth', 'notice_api_message', 8),
    ('guest_networkOffline', 'guest_serviceUnavailable', 20),
    ('guest_apiUnreachable', 'guest_networkOffline', 7),
)

TEXTS = {
'en': '''No Internet connection
Check Wi-Fi or mobile data, then try again.
Network sign-in required
This network asks you to sign in on its web page. Sign in, then try again.
Network without Internet
This network does not seem to give access to the Internet. Try another network.
FuzeVPN not responding
FuzeVPN is not responding from this network. Try again later or use another network.
FuzeVPN is not responding from this network. Choose the Automatic or Stealth protocol to connect anyway.
Stealth not ready
This device has no valid Stealth details. Connect once while FuzeVPN is reachable, or choose Automatic.
Stealth unavailable
Stealth cannot start on this device. Choose Automatic or WireGuard.
Stealth did not respond
The tunnel did not respond through Stealth. Try again later or choose another location.
No saved connection
FuzeVPN cannot be reached and no saved connection matches this location. Try again later.
Stealth cannot be used for now. FuzeVPN connects with Automatic.
Update needed for Stealth
Stealth needs a newer version of FuzeVPN. Update the app from Google Play.
No Internet connection. Check Wi-Fi or mobile data, then try again.''',
'fr': '''Pas de connexion Internet
Vérifiez le Wi-Fi ou les données mobiles, puis réessayez.
Connexion au réseau requise
Ce réseau demande de vous connecter sur sa page Web. Connectez-vous, puis réessayez.
Réseau sans Internet
Ce réseau ne semble pas donner accès à Internet. Essayez un autre réseau.
FuzeVPN ne répond pas
FuzeVPN ne répond pas depuis ce réseau. Réessayez plus tard ou utilisez un autre réseau.
FuzeVPN ne répond pas depuis ce réseau. Choisissez le protocole Automatique ou Stealth pour vous connecter quand même.
Stealth n’est pas prêt
Cet appareil n’a pas d’accès Stealth valable. Connectez-vous une fois quand FuzeVPN est joignable, ou choisissez Automatique.
Stealth indisponible
Stealth ne peut pas démarrer sur cet appareil. Choisissez Automatique ou WireGuard.
Stealth n’a pas répondu
Le tunnel n’a pas répondu en passant par Stealth. Réessayez plus tard ou choisissez un autre emplacement.
Aucune connexion enregistrée
FuzeVPN est injoignable et aucune connexion enregistrée ne correspond à cet emplacement. Réessayez plus tard.
Stealth ne peut pas être utilisé pour le moment. FuzeVPN se connecte en Automatique.
Mise à jour nécessaire pour Stealth
Stealth a besoin d’une version plus récente de FuzeVPN. Mettez l’app à jour depuis Google Play.
Pas de connexion Internet. Vérifiez le Wi-Fi ou les données mobiles, puis réessayez.''',
'es': '''Sin conexión a Internet
Comprueba el Wi-Fi o los datos móviles e inténtalo de nuevo.
Inicio de sesión en la red necesario
Esta red te pide iniciar sesión en su página web. Inicia sesión e inténtalo de nuevo.
Red sin Internet
Esta red no parece dar acceso a Internet. Prueba otra red.
FuzeVPN no responde
FuzeVPN no responde desde esta red. Inténtalo más tarde o usa otra red.
FuzeVPN no responde desde esta red. Elige el protocolo Automático o Stealth para conectarte de todos modos.
Stealth no está listo
Este dispositivo no tiene datos de Stealth válidos. Conéctate una vez cuando FuzeVPN esté accesible o elige Automático.
Stealth no disponible
Stealth no puede iniciarse en este dispositivo. Elige Automático o WireGuard.
Stealth no respondió
El túnel no respondió a través de Stealth. Inténtalo más tarde o elige otra ubicación.
Ninguna conexión guardada
No se puede contactar con FuzeVPN y ninguna conexión guardada corresponde a esta ubicación. Inténtalo más tarde.
Stealth no se puede usar por ahora. FuzeVPN se conecta en Automático.
Actualización necesaria para Stealth
Stealth necesita una versión más reciente de FuzeVPN. Actualiza la app desde Google Play.
Sin conexión a Internet. Comprueba el Wi-Fi o los datos móviles e inténtalo de nuevo.''',
'pt': '''Sem conexão com a internet
Verifique o Wi-Fi ou os dados móveis e tente novamente.
Login na rede necessário
Esta rede pede que você faça login na página dela. Faça login e tente novamente.
Rede sem internet
Esta rede parece não dar acesso à internet. Tente outra rede.
O FuzeVPN não responde
O FuzeVPN não responde nesta rede. Tente mais tarde ou use outra rede.
O FuzeVPN não responde nesta rede. Escolha o protocolo Automático ou Stealth para se conectar mesmo assim.
O Stealth não está pronto
Este dispositivo não tem dados válidos do Stealth. Conecte-se uma vez quando o FuzeVPN estiver acessível ou escolha Automático.
Stealth indisponível
O Stealth não pode iniciar neste dispositivo. Escolha Automático ou WireGuard.
O Stealth não respondeu
O túnel não respondeu pelo Stealth. Tente mais tarde ou escolha outro local.
Nenhuma conexão salva
Não é possível acessar o FuzeVPN e nenhuma conexão salva corresponde a este local. Tente mais tarde.
O Stealth não pode ser usado no momento. O FuzeVPN se conecta no modo Automático.
Atualização necessária para o Stealth
O Stealth precisa de uma versão mais recente do FuzeVPN. Atualize o app pelo Google Play.
Sem conexão com a internet. Verifique o Wi-Fi ou os dados móveis e tente novamente.''',
'de': '''Keine Internetverbindung
Prüfen Sie WLAN oder mobile Daten und versuchen Sie es erneut.
Anmeldung im Netzwerk erforderlich
Dieses Netzwerk verlangt eine Anmeldung auf seiner Webseite. Melden Sie sich an und versuchen Sie es erneut.
Netzwerk ohne Internet
Dieses Netzwerk scheint keinen Internetzugang zu bieten. Versuchen Sie ein anderes Netzwerk.
FuzeVPN antwortet nicht
FuzeVPN antwortet in diesem Netzwerk nicht. Versuchen Sie es später erneut oder nutzen Sie ein anderes Netzwerk.
FuzeVPN antwortet in diesem Netzwerk nicht. Wählen Sie das Protokoll Automatisch oder Stealth, um sich trotzdem zu verbinden.
Stealth nicht bereit
Dieses Gerät hat keine gültigen Stealth-Zugangsdaten. Verbinden Sie sich einmal, während FuzeVPN erreichbar ist, oder wählen Sie Automatisch.
Stealth nicht verfügbar
Stealth kann auf diesem Gerät nicht starten. Wählen Sie Automatisch oder WireGuard.
Stealth hat nicht geantwortet
Der Tunnel hat über Stealth nicht geantwortet. Versuchen Sie es später erneut oder wählen Sie einen anderen Standort.
Keine gespeicherte Verbindung
FuzeVPN ist nicht erreichbar und keine gespeicherte Verbindung passt zu diesem Standort. Versuchen Sie es später erneut.
Stealth kann derzeit nicht verwendet werden. FuzeVPN verbindet sich mit Automatisch.
Update für Stealth erforderlich
Stealth benötigt eine neuere Version von FuzeVPN. Aktualisieren Sie die App über Google Play.
Keine Internetverbindung. Prüfen Sie WLAN oder mobile Daten und versuchen Sie es erneut.''',
'it': '''Nessuna connessione Internet
Controlla il Wi-Fi o i dati mobili e riprova.
Accesso alla rete richiesto
Questa rete chiede di accedere dalla sua pagina web. Accedi e riprova.
Rete senza Internet
Questa rete non sembra dare accesso a Internet. Prova un’altra rete.
FuzeVPN non risponde
FuzeVPN non risponde da questa rete. Riprova più tardi o usa un’altra rete.
FuzeVPN non risponde da questa rete. Scegli il protocollo Automatico o Stealth per connetterti comunque.
Stealth non pronto
Questo dispositivo non ha dati Stealth validi. Connettiti una volta quando FuzeVPN è raggiungibile, oppure scegli Automatico.
Stealth non disponibile
Stealth non può avviarsi su questo dispositivo. Scegli Automatico o WireGuard.
Stealth non ha risposto
Il tunnel non ha risposto tramite Stealth. Riprova più tardi o scegli un’altra località.
Nessuna connessione salvata
FuzeVPN non è raggiungibile e nessuna connessione salvata corrisponde a questa località. Riprova più tardi.
Stealth non può essere usato per ora. FuzeVPN si connette in Automatico.
Aggiornamento necessario per Stealth
Stealth richiede una versione più recente di FuzeVPN. Aggiorna l’app da Google Play.
Nessuna connessione Internet. Controlla il Wi-Fi o i dati mobili e riprova.''',
'nl': '''Geen internetverbinding
Controleer wifi of mobiele data en probeer het opnieuw.
Aanmelden bij netwerk vereist
Dit netwerk vraagt je om je aan te melden op de webpagina. Meld je aan en probeer het opnieuw.
Netwerk zonder internet
Dit netwerk lijkt geen toegang tot internet te geven. Probeer een ander netwerk.
FuzeVPN reageert niet
FuzeVPN reageert niet vanaf dit netwerk. Probeer het later opnieuw of gebruik een ander netwerk.
FuzeVPN reageert niet vanaf dit netwerk. Kies het protocol Automatisch of Stealth om toch verbinding te maken.
Stealth niet klaar
Dit apparaat heeft geen geldige Stealth-gegevens. Maak één keer verbinding terwijl FuzeVPN bereikbaar is, of kies Automatisch.
Stealth niet beschikbaar
Stealth kan niet starten op dit apparaat. Kies Automatisch of WireGuard.
Stealth reageerde niet
De tunnel reageerde niet via Stealth. Probeer het later opnieuw of kies een andere locatie.
Geen opgeslagen verbinding
FuzeVPN is niet bereikbaar en geen opgeslagen verbinding past bij deze locatie. Probeer het later opnieuw.
Stealth kan nu niet worden gebruikt. FuzeVPN maakt verbinding met Automatisch.
Update nodig voor Stealth
Stealth heeft een nieuwere versie van FuzeVPN nodig. Werk de app bij via Google Play.
Geen internetverbinding. Controleer wifi of mobiele data en probeer het opnieuw.''',
'da': '''Ingen internetforbindelse
Kontrollér Wi-Fi eller mobildata, og prøv igen.
Login på netværket påkrævet
Dette netværk beder dig logge ind på dets webside. Log ind, og prøv igen.
Netværk uden internet
Dette netværk ser ikke ud til at give adgang til internettet. Prøv et andet netværk.
FuzeVPN svarer ikke
FuzeVPN svarer ikke fra dette netværk. Prøv igen senere, eller brug et andet netværk.
FuzeVPN svarer ikke fra dette netværk. Vælg protokollen Automatisk eller Stealth for at oprette forbindelse alligevel.
Stealth er ikke klar
Denne enhed har ingen gyldige Stealth-oplysninger. Opret forbindelse én gang, mens FuzeVPN kan nås, eller vælg Automatisk.
Stealth er ikke tilgængelig
Stealth kan ikke starte på denne enhed. Vælg Automatisk eller WireGuard.
Stealth svarede ikke
Tunnelen svarede ikke via Stealth. Prøv igen senere, eller vælg en anden placering.
Ingen gemt forbindelse
FuzeVPN kan ikke nås, og ingen gemt forbindelse passer til denne placering. Prøv igen senere.
Stealth kan ikke bruges lige nu. FuzeVPN opretter forbindelse med Automatisk.
Opdatering påkrævet for Stealth
Stealth kræver en nyere version af FuzeVPN. Opdater appen via Google Play.
Ingen internetforbindelse. Kontrollér Wi-Fi eller mobildata, og prøv igen.''',
'nb': '''Ingen internettilkobling
Sjekk Wi-Fi eller mobildata, og prøv igjen.
Pålogging på nettverket kreves
Dette nettverket ber deg logge på via nettsiden sin. Logg på, og prøv igjen.
Nettverk uten internett
Dette nettverket ser ikke ut til å gi tilgang til internett. Prøv et annet nettverk.
FuzeVPN svarer ikke
FuzeVPN svarer ikke fra dette nettverket. Prøv igjen senere, eller bruk et annet nettverk.
FuzeVPN svarer ikke fra dette nettverket. Velg protokollen Automatisk eller Stealth for å koble til likevel.
Stealth er ikke klar
Denne enheten har ingen gyldige Stealth-opplysninger. Koble til én gang mens FuzeVPN kan nås, eller velg Automatisk.
Stealth er ikke tilgjengelig
Stealth kan ikke starte på denne enheten. Velg Automatisk eller WireGuard.
Stealth svarte ikke
Tunnelen svarte ikke via Stealth. Prøv igjen senere, eller velg en annen plassering.
Ingen lagret tilkobling
FuzeVPN kan ikke nås, og ingen lagret tilkobling passer til denne plasseringen. Prøv igjen senere.
Stealth kan ikke brukes nå. FuzeVPN kobler til med Automatisk.
Oppdatering kreves for Stealth
Stealth krever en nyere versjon av FuzeVPN. Oppdater appen fra Google Play.
Ingen internettilkobling. Sjekk Wi-Fi eller mobildata, og prøv igjen.''',
'sv': '''Ingen internetanslutning
Kontrollera wifi eller mobildata och försök igen.
Inloggning i nätverket krävs
Det här nätverket ber dig logga in på dess webbsida. Logga in och försök igen.
Nätverk utan internet
Det här nätverket verkar inte ge åtkomst till internet. Prova ett annat nätverk.
FuzeVPN svarar inte
FuzeVPN svarar inte från det här nätverket. Försök igen senare eller använd ett annat nätverk.
FuzeVPN svarar inte från det här nätverket. Välj protokollet Automatiskt eller Stealth för att ansluta ändå.
Stealth är inte redo
Den här enheten har inga giltiga Stealth-uppgifter. Anslut en gång medan FuzeVPN går att nå, eller välj Automatiskt.
Stealth är inte tillgängligt
Stealth kan inte starta på den här enheten. Välj Automatiskt eller WireGuard.
Stealth svarade inte
Tunneln svarade inte via Stealth. Försök igen senare eller välj en annan plats.
Ingen sparad anslutning
FuzeVPN går inte att nå och ingen sparad anslutning matchar den här platsen. Försök igen senare.
Stealth kan inte användas just nu. FuzeVPN ansluter med Automatiskt.
Uppdatering krävs för Stealth
Stealth kräver en nyare version av FuzeVPN. Uppdatera appen via Google Play.
Ingen internetanslutning. Kontrollera wifi eller mobildata och försök igen.''',
'fi': '''Ei internetyhteyttä
Tarkista Wi-Fi tai mobiilidata ja yritä uudelleen.
Verkkoon kirjautuminen vaaditaan
Tämä verkko pyytää kirjautumaan verkkosivullaan. Kirjaudu ja yritä uudelleen.
Verkko ilman internetiä
Tämä verkko ei näytä tarjoavan internetyhteyttä. Kokeile toista verkkoa.
FuzeVPN ei vastaa
FuzeVPN ei vastaa tästä verkosta. Yritä myöhemmin uudelleen tai käytä toista verkkoa.
FuzeVPN ei vastaa tästä verkosta. Valitse protokollaksi Automaattinen tai Stealth, niin voit silti muodostaa yhteyden.
Stealth ei ole valmis
Tällä laitteella ei ole voimassa olevia Stealth-tietoja. Muodosta yhteys kerran, kun FuzeVPN on tavoitettavissa, tai valitse Automaattinen.
Stealth ei ole käytettävissä
Stealthia ei voi käynnistää tällä laitteella. Valitse Automaattinen tai WireGuard.
Stealth ei vastannut
Tunneli ei vastannut Stealthin kautta. Yritä myöhemmin uudelleen tai valitse toinen sijainti.
Ei tallennettua yhteyttä
FuzeVPN:ää ei tavoiteta, eikä mikään tallennettu yhteys vastaa tätä sijaintia. Yritä myöhemmin uudelleen.
Stealthia ei voi käyttää nyt. FuzeVPN muodostaa yhteyden Automaattisella.
Stealth vaatii päivityksen
Stealth vaatii uudemman FuzeVPN-version. Päivitä sovellus Google Playsta.
Ei internetyhteyttä. Tarkista Wi-Fi tai mobiilidata ja yritä uudelleen.''',
'pl': '''Brak połączenia z internetem
Sprawdź Wi-Fi lub dane mobilne i spróbuj ponownie.
Wymagane logowanie do sieci
Ta sieć wymaga zalogowania się na jej stronie. Zaloguj się i spróbuj ponownie.
Sieć bez internetu
Ta sieć chyba nie zapewnia dostępu do internetu. Spróbuj innej sieci.
FuzeVPN nie odpowiada
FuzeVPN nie odpowiada w tej sieci. Spróbuj później lub użyj innej sieci.
FuzeVPN nie odpowiada w tej sieci. Wybierz protokół Automatyczny lub Stealth, aby mimo to się połączyć.
Stealth nie jest gotowy
To urządzenie nie ma ważnych danych Stealth. Połącz się raz, gdy FuzeVPN jest dostępny, lub wybierz Automatyczny.
Stealth niedostępny
Stealth nie może się uruchomić na tym urządzeniu. Wybierz Automatyczny lub WireGuard.
Stealth nie odpowiedział
Tunel nie odpowiedział przez Stealth. Spróbuj później lub wybierz inną lokalizację.
Brak zapisanego połączenia
FuzeVPN jest nieosiągalny i żadne zapisane połączenie nie pasuje do tej lokalizacji. Spróbuj później.
Stealth nie może być teraz użyty. FuzeVPN łączy się w trybie Automatycznym.
Stealth wymaga aktualizacji
Stealth wymaga nowszej wersji FuzeVPN. Zaktualizuj aplikację w Google Play.
Brak połączenia z internetem. Sprawdź Wi-Fi lub dane mobilne i spróbuj ponownie.''',
'cs': '''Žádné připojení k internetu
Zkontrolujte Wi-Fi nebo mobilní data a zkuste to znovu.
Vyžadováno přihlášení do sítě
Tato síť vyžaduje přihlášení na své webové stránce. Přihlaste se a zkuste to znovu.
Síť bez internetu
Zdá se, že tato síť neposkytuje přístup k internetu. Zkuste jinou síť.
FuzeVPN neodpovídá
FuzeVPN z této sítě neodpovídá. Zkuste to později nebo použijte jinou síť.
FuzeVPN z této sítě neodpovídá. Zvolte protokol Automaticky nebo Stealth a připojte se i tak.
Stealth není připraven
Toto zařízení nemá platné údaje pro Stealth. Jednou se připojte, když je FuzeVPN dostupný, nebo zvolte Automaticky.
Stealth není dostupný
Stealth nelze na tomto zařízení spustit. Zvolte Automaticky nebo WireGuard.
Stealth neodpověděl
Tunel přes Stealth neodpověděl. Zkuste to později nebo zvolte jiné umístění.
Žádné uložené připojení
FuzeVPN je nedostupný a žádné uložené připojení neodpovídá tomuto umístění. Zkuste to později.
Stealth teď nelze použít. FuzeVPN se připojí v režimu Automaticky.
Pro Stealth je nutná aktualizace
Stealth vyžaduje novější verzi FuzeVPN. Aktualizujte aplikaci z Google Play.
Žádné připojení k internetu. Zkontrolujte Wi-Fi nebo mobilní data a zkuste to znovu.''',
'sk': '''Žiadne pripojenie k internetu
Skontrolujte Wi-Fi alebo mobilné dáta a skúste to znova.
Vyžaduje sa prihlásenie do siete
Táto sieť vyžaduje prihlásenie na svojej webovej stránke. Prihláste sa a skúste to znova.
Sieť bez internetu
Zdá sa, že táto sieť neposkytuje prístup na internet. Skúste inú sieť.
FuzeVPN neodpovedá
FuzeVPN z tejto siete neodpovedá. Skúste to neskôr alebo použite inú sieť.
FuzeVPN z tejto siete neodpovedá. Zvoľte protokol Automaticky alebo Stealth a pripojte sa aj tak.
Stealth nie je pripravený
Toto zariadenie nemá platné údaje pre Stealth. Raz sa pripojte, keď je FuzeVPN dostupný, alebo zvoľte Automaticky.
Stealth nie je dostupný
Stealth sa na tomto zariadení nedá spustiť. Zvoľte Automaticky alebo WireGuard.
Stealth neodpovedal
Tunel cez Stealth neodpovedal. Skúste to neskôr alebo zvoľte iné umiestnenie.
Žiadne uložené pripojenie
FuzeVPN je nedostupný a žiadne uložené pripojenie nezodpovedá tomuto umiestneniu. Skúste to neskôr.
Stealth teraz nemožno použiť. FuzeVPN sa pripojí v režime Automaticky.
Pre Stealth je potrebná aktualizácia
Stealth vyžaduje novšiu verziu FuzeVPN. Aktualizujte aplikáciu z Google Play.
Žiadne pripojenie k internetu. Skontrolujte Wi-Fi alebo mobilné dáta a skúste to znova.''',
'sl': '''Ni internetne povezave
Preverite Wi-Fi ali mobilne podatke in poskusite znova.
Potrebna je prijava v omrežje
To omrežje zahteva prijavo na svoji spletni strani. Prijavite se in poskusite znova.
Omrežje brez interneta
Zdi se, da to omrežje ne omogoča dostopa do interneta. Poskusite drugo omrežje.
FuzeVPN se ne odziva
FuzeVPN se v tem omrežju ne odziva. Poskusite pozneje ali uporabite drugo omrežje.
FuzeVPN se v tem omrežju ne odziva. Izberite protokol Samodejno ali Stealth, da se vseeno povežete.
Stealth ni pripravljen
Ta naprava nima veljavnih podatkov za Stealth. Enkrat se povežite, ko je FuzeVPN dosegljiv, ali izberite Samodejno.
Stealth ni na voljo
Stealtha ni mogoče zagnati v tej napravi. Izberite Samodejno ali WireGuard.
Stealth se ni odzval
Tunel se prek Stealtha ni odzval. Poskusite pozneje ali izberite drugo lokacijo.
Ni shranjene povezave
FuzeVPN ni dosegljiv in nobena shranjena povezava ne ustreza tej lokaciji. Poskusite pozneje.
Stealtha trenutno ni mogoče uporabiti. FuzeVPN se poveže z načinom Samodejno.
Za Stealth je potrebna posodobitev
Stealth potrebuje novejšo različico FuzeVPN. Posodobite aplikacijo v Google Play.
Ni internetne povezave. Preverite Wi-Fi ali mobilne podatke in poskusite znova.''',
'hr': '''Nema internetske veze
Provjerite Wi-Fi ili mobilne podatke i pokušajte ponovo.
Potrebna je prijava na mrežu
Ova mreža traži prijavu na svojoj web-stranici. Prijavite se i pokušajte ponovo.
Mreža bez interneta
Čini se da ova mreža ne daje pristup internetu. Pokušajte s drugom mrežom.
FuzeVPN ne odgovara
FuzeVPN ne odgovara s ove mreže. Pokušajte kasnije ili upotrijebite drugu mrežu.
FuzeVPN ne odgovara s ove mreže. Odaberite protokol Automatski ili Stealth da biste se ipak povezali.
Stealth nije spreman
Ovaj uređaj nema valjane podatke za Stealth. Povežite se jednom dok je FuzeVPN dostupan ili odaberite Automatski.
Stealth nije dostupan
Stealth se ne može pokrenuti na ovom uređaju. Odaberite Automatski ili WireGuard.
Stealth nije odgovorio
Tunel nije odgovorio preko Stealtha. Pokušajte kasnije ili odaberite drugu lokaciju.
Nema spremljene veze
FuzeVPN nije dostupan i nijedna spremljena veza ne odgovara ovoj lokaciji. Pokušajte kasnije.
Stealth se trenutačno ne može koristiti. FuzeVPN se povezuje u načinu Automatski.
Za Stealth je potrebno ažuriranje
Stealth treba noviju verziju FuzeVPN-a. Ažurirajte aplikaciju putem Google Playa.
Nema internetske veze. Provjerite Wi-Fi ili mobilne podatke i pokušajte ponovo.''',
'sr': '''Нема интернет везе
Проверите Wi-Fi или мобилне податке и покушајте поново.
Потребна је пријава на мрежу
Ова мрежа тражи пријаву на својој веб-страници. Пријавите се и покушајте поново.
Мрежа без интернета
Изгледа да ова мрежа не даје приступ интернету. Пробајте другу мрежу.
FuzeVPN не одговара
FuzeVPN не одговара са ове мреже. Покушајте касније или користите другу мрежу.
FuzeVPN не одговара са ове мреже. Изаберите протокол Аутоматски или Stealth да бисте се ипак повезали.
Stealth није спреман
Овај уређај нема важеће податке за Stealth. Повежите се једном док је FuzeVPN доступан или изаберите Аутоматски.
Stealth није доступан
Stealth не може да се покрене на овом уређају. Изаберите Аутоматски или WireGuard.
Stealth није одговорио
Тунел није одговорио преко Stealth-а. Покушајте касније или изаберите другу локацију.
Нема сачуване везе
FuzeVPN није доступан и ниједна сачувана веза не одговара овој локацији. Покушајте касније.
Stealth тренутно не може да се користи. FuzeVPN се повезује у режиму Аутоматски.
За Stealth је потребно ажурирање
Stealth захтева новију верзију FuzeVPN-а. Ажурирајте апликацију преко Google Play-а.
Нема интернет везе. Проверите Wi-Fi или мобилне податке и покушајте поново.''',
'bg': '''Няма интернет връзка
Проверете Wi-Fi или мобилните данни и опитайте отново.
Нужно е влизане в мрежата
Тази мрежа иска да влезете през нейната уеб страница. Влезте и опитайте отново.
Мрежа без интернет
Изглежда, че тази мрежа не дава достъп до интернет. Опитайте друга мрежа.
FuzeVPN не отговаря
FuzeVPN не отговаря от тази мрежа. Опитайте по-късно или използвайте друга мрежа.
FuzeVPN не отговаря от тази мрежа. Изберете протокол Автоматично или Stealth, за да се свържете въпреки това.
Stealth не е готов
Това устройство няма валидни данни за Stealth. Свържете се веднъж, докато FuzeVPN е достъпен, или изберете Автоматично.
Stealth не е наличен
Stealth не може да стартира на това устройство. Изберете Автоматично или WireGuard.
Stealth не отговори
Тунелът не отговори през Stealth. Опитайте по-късно или изберете друго местоположение.
Няма запазена връзка
FuzeVPN е недостъпен и никоя запазена връзка не съответства на това местоположение. Опитайте по-късно.
Stealth не може да се използва в момента. FuzeVPN се свързва в режим Автоматично.
За Stealth е нужна актуализация
Stealth изисква по-нова версия на FuzeVPN. Актуализирайте приложението от Google Play.
Няма интернет връзка. Проверете Wi-Fi или мобилните данни и опитайте отново.''',
'ru': '''Нет подключения к интернету
Проверьте Wi-Fi или мобильный интернет и повторите попытку.
Требуется вход в сеть
Эта сеть просит войти через свою веб-страницу. Войдите и повторите попытку.
Сеть без интернета
Похоже, эта сеть не даёт доступа в интернет. Попробуйте другую сеть.
FuzeVPN не отвечает
FuzeVPN не отвечает из этой сети. Повторите попытку позже или используйте другую сеть.
FuzeVPN не отвечает из этой сети. Выберите протокол «Автоматически» или Stealth, чтобы всё же подключиться.
Stealth не готов
На этом устройстве нет действующих данных Stealth. Подключитесь один раз, когда FuzeVPN доступен, или выберите «Автоматически».
Stealth недоступен
Stealth не может запуститься на этом устройстве. Выберите «Автоматически» или WireGuard.
Stealth не ответил
Туннель не ответил через Stealth. Повторите попытку позже или выберите другое расположение.
Нет сохранённого подключения
FuzeVPN недоступен, и ни одно сохранённое подключение не подходит для этого расположения. Повторите попытку позже.
Stealth сейчас нельзя использовать. FuzeVPN подключается в режиме «Автоматически».
Для Stealth нужно обновление
Для Stealth нужна более новая версия FuzeVPN. Обновите приложение в Google Play.
Нет подключения к интернету. Проверьте Wi-Fi или мобильный интернет и повторите попытку.''',
'uk': '''Немає підключення до інтернету
Перевірте Wi-Fi або мобільний інтернет і спробуйте ще раз.
Потрібно увійти в мережу
Ця мережа просить увійти через свою вебсторінку. Увійдіть і спробуйте ще раз.
Мережа без інтернету
Схоже, ця мережа не дає доступу до інтернету. Спробуйте іншу мережу.
FuzeVPN не відповідає
FuzeVPN не відповідає з цієї мережі. Спробуйте пізніше або скористайтеся іншою мережею.
FuzeVPN не відповідає з цієї мережі. Виберіть протокол «Автоматично» або Stealth, щоб усе ж підключитися.
Stealth не готовий
На цьому пристрої немає чинних даних Stealth. Підключіться один раз, коли FuzeVPN доступний, або виберіть «Автоматично».
Stealth недоступний
Stealth не може запуститися на цьому пристрої. Виберіть «Автоматично» або WireGuard.
Stealth не відповів
Тунель не відповів через Stealth. Спробуйте пізніше або виберіть інше розташування.
Немає збереженого підключення
FuzeVPN недоступний, і жодне збережене підключення не відповідає цьому розташуванню. Спробуйте пізніше.
Stealth зараз не можна використати. FuzeVPN підключається в режимі «Автоматично».
Для Stealth потрібне оновлення
Для Stealth потрібна новіша версія FuzeVPN. Оновіть застосунок у Google Play.
Немає підключення до інтернету. Перевірте Wi-Fi або мобільний інтернет і спробуйте ще раз.''',
'el': '''Δεν υπάρχει σύνδεση στο διαδίκτυο
Ελέγξτε το Wi-Fi ή τα δεδομένα κινητής και δοκιμάστε ξανά.
Απαιτείται σύνδεση στο δίκτυο
Αυτό το δίκτυο ζητά να συνδεθείτε από τη σελίδα του. Συνδεθείτε και δοκιμάστε ξανά.
Δίκτυο χωρίς διαδίκτυο
Αυτό το δίκτυο δεν φαίνεται να δίνει πρόσβαση στο διαδίκτυο. Δοκιμάστε άλλο δίκτυο.
Το FuzeVPN δεν αποκρίνεται
Το FuzeVPN δεν αποκρίνεται από αυτό το δίκτυο. Δοκιμάστε αργότερα ή χρησιμοποιήστε άλλο δίκτυο.
Το FuzeVPN δεν αποκρίνεται από αυτό το δίκτυο. Επιλέξτε το πρωτόκολλο Αυτόματο ή Stealth για να συνδεθείτε παρ’ όλα αυτά.
Το Stealth δεν είναι έτοιμο
Αυτή η συσκευή δεν έχει έγκυρα στοιχεία Stealth. Συνδεθείτε μία φορά όσο το FuzeVPN είναι προσβάσιμο ή επιλέξτε Αυτόματο.
Το Stealth δεν είναι διαθέσιμο
Το Stealth δεν μπορεί να ξεκινήσει σε αυτή τη συσκευή. Επιλέξτε Αυτόματο ή WireGuard.
Το Stealth δεν απάντησε
Η σήραγγα δεν απάντησε μέσω Stealth. Δοκιμάστε αργότερα ή επιλέξτε άλλη τοποθεσία.
Καμία αποθηκευμένη σύνδεση
Το FuzeVPN δεν είναι προσβάσιμο και καμία αποθηκευμένη σύνδεση δεν ταιριάζει σε αυτή την τοποθεσία. Δοκιμάστε αργότερα.
Το Stealth δεν μπορεί να χρησιμοποιηθεί προς το παρόν. Το FuzeVPN συνδέεται με Αυτόματο.
Απαιτείται ενημέρωση για το Stealth
Το Stealth χρειάζεται νεότερη έκδοση του FuzeVPN. Ενημερώστε την εφαρμογή από το Google Play.
Δεν υπάρχει σύνδεση στο διαδίκτυο. Ελέγξτε το Wi-Fi ή τα δεδομένα κινητής και δοκιμάστε ξανά.''',
'ro': '''Nicio conexiune la internet
Verifică Wi-Fi-ul sau datele mobile, apoi încearcă din nou.
Este necesară autentificarea în rețea
Această rețea îți cere să te autentifici pe pagina ei web. Autentifică-te, apoi încearcă din nou.
Rețea fără internet
Această rețea nu pare să ofere acces la internet. Încearcă altă rețea.
FuzeVPN nu răspunde
FuzeVPN nu răspunde din această rețea. Încearcă mai târziu sau folosește altă rețea.
FuzeVPN nu răspunde din această rețea. Alege protocolul Automat sau Stealth ca să te conectezi totuși.
Stealth nu este pregătit
Acest dispozitiv nu are date Stealth valabile. Conectează-te o dată cât FuzeVPN este accesibil sau alege Automat.
Stealth indisponibil
Stealth nu poate porni pe acest dispozitiv. Alege Automat sau WireGuard.
Stealth nu a răspuns
Tunelul nu a răspuns prin Stealth. Încearcă mai târziu sau alege altă locație.
Nicio conexiune salvată
FuzeVPN nu poate fi accesat și nicio conexiune salvată nu corespunde acestei locații. Încearcă mai târziu.
Stealth nu poate fi folosit acum. FuzeVPN se conectează în modul Automat.
Actualizare necesară pentru Stealth
Stealth are nevoie de o versiune mai nouă a FuzeVPN. Actualizează aplicația din Google Play.
Nicio conexiune la internet. Verifică Wi-Fi-ul sau datele mobile, apoi încearcă din nou.''',
'hu': '''Nincs internetkapcsolat
Ellenőrizze a Wi-Fi-t vagy a mobiladatot, majd próbálja újra.
Bejelentkezés szükséges a hálózatba
Ez a hálózat a weboldalán kéri a bejelentkezést. Jelentkezzen be, majd próbálja újra.
Internet nélküli hálózat
Úgy tűnik, ez a hálózat nem ad hozzáférést az internethez. Próbáljon másik hálózatot.
A FuzeVPN nem válaszol
A FuzeVPN nem válaszol erről a hálózatról. Próbálja újra később, vagy használjon másik hálózatot.
A FuzeVPN nem válaszol erről a hálózatról. Válassza az Automatikus vagy a Stealth protokollt, hogy mégis csatlakozzon.
A Stealth nem áll készen
Ezen az eszközön nincsenek érvényes Stealth-adatok. Csatlakozzon egyszer, amíg a FuzeVPN elérhető, vagy válassza az Automatikus lehetőséget.
A Stealth nem érhető el
A Stealth nem indítható el ezen az eszközön. Válassza az Automatikus vagy a WireGuard lehetőséget.
A Stealth nem válaszolt
Az alagút nem válaszolt a Stealthen keresztül. Próbálja újra később, vagy válasszon másik helyszínt.
Nincs mentett kapcsolat
A FuzeVPN nem érhető el, és egyik mentett kapcsolat sem felel meg ennek a helyszínnek. Próbálja újra később.
A Stealth most nem használható. A FuzeVPN Automatikus módban csatlakozik.
A Stealthhez frissítés szükséges
A Stealthhez a FuzeVPN újabb verziója kell. Frissítse az alkalmazást a Google Playen.
Nincs internetkapcsolat. Ellenőrizze a Wi-Fi-t vagy a mobiladatot, majd próbálja újra.''',
'et': '''Internetiühendus puudub
Kontrolli Wi-Fi-t või mobiilset andmesidet ja proovi uuesti.
Võrku sisselogimine on nõutud
See võrk palub sisse logida oma veebilehel. Logi sisse ja proovi uuesti.
Võrk ilma internetita
See võrk ei paista internetiühendust andvat. Proovi mõnda teist võrku.
FuzeVPN ei vasta
FuzeVPN ei vasta sellest võrgust. Proovi hiljem uuesti või kasuta teist võrku.
FuzeVPN ei vasta sellest võrgust. Vali protokoll Automaatne või Stealth, et siiski ühendus luua.
Stealth pole valmis
Selles seadmes pole kehtivaid Stealthi andmeid. Loo üks kord ühendus, kui FuzeVPN on kättesaadav, või vali Automaatne.
Stealth pole saadaval
Stealthi ei saa selles seadmes käivitada. Vali Automaatne või WireGuard.
Stealth ei vastanud
Tunnel ei vastanud Stealthi kaudu. Proovi hiljem uuesti või vali teine asukoht.
Salvestatud ühendus puudub
FuzeVPN pole kättesaadav ja ükski salvestatud ühendus ei sobi selle asukohaga. Proovi hiljem uuesti.
Stealthi ei saa praegu kasutada. FuzeVPN loob ühenduse režiimis Automaatne.
Stealth vajab värskendust
Stealth vajab FuzeVPN-i uuemat versiooni. Värskenda rakendust Google Plays.
Internetiühendus puudub. Kontrolli Wi-Fi-t või mobiilset andmesidet ja proovi uuesti.''',
'lv': '''Nav interneta savienojuma
Pārbaudiet Wi-Fi vai mobilos datus un mēģiniet vēlreiz.
Nepieciešama pieteikšanās tīklā
Šis tīkls prasa pieteikties tā tīmekļa lapā. Piesakieties un mēģiniet vēlreiz.
Tīkls bez interneta
Šķiet, ka šis tīkls nenodrošina piekļuvi internetam. Izmēģiniet citu tīklu.
FuzeVPN neatbild
FuzeVPN neatbild no šī tīkla. Mēģiniet vēlāk vai izmantojiet citu tīklu.
FuzeVPN neatbild no šī tīkla. Izvēlieties protokolu Automātiski vai Stealth, lai tomēr izveidotu savienojumu.
Stealth nav gatavs
Šajā ierīcē nav derīgu Stealth datu. Vienreiz izveidojiet savienojumu, kamēr FuzeVPN ir sasniedzams, vai izvēlieties Automātiski.
Stealth nav pieejams
Stealth nevar startēt šajā ierīcē. Izvēlieties Automātiski vai WireGuard.
Stealth neatbildēja
Tunelis neatbildēja caur Stealth. Mēģiniet vēlāk vai izvēlieties citu atrašanās vietu.
Nav saglabāta savienojuma
FuzeVPN nav sasniedzams, un neviens saglabātais savienojums neatbilst šai atrašanās vietai. Mēģiniet vēlāk.
Stealth pašlaik nevar izmantot. FuzeVPN izveido savienojumu režīmā Automātiski.
Stealth ir nepieciešams atjauninājums
Stealth nepieciešama jaunāka FuzeVPN versija. Atjauniniet lietotni pakalpojumā Google Play.
Nav interneta savienojuma. Pārbaudiet Wi-Fi vai mobilos datus un mēģiniet vēlreiz.''',
'lt': '''Nėra interneto ryšio
Patikrinkite „Wi-Fi“ arba mobiliuosius duomenis ir bandykite dar kartą.
Reikia prisijungti prie tinklo
Šis tinklas prašo prisijungti jo tinklalapyje. Prisijunkite ir bandykite dar kartą.
Tinklas be interneto
Atrodo, kad šis tinklas nesuteikia prieigos prie interneto. Išbandykite kitą tinklą.
FuzeVPN neatsako
FuzeVPN neatsako iš šio tinklo. Bandykite vėliau arba naudokite kitą tinklą.
FuzeVPN neatsako iš šio tinklo. Pasirinkite protokolą Automatinis arba Stealth, kad vis tiek prisijungtumėte.
Stealth neparuoštas
Šiame įrenginyje nėra galiojančių Stealth duomenų. Vieną kartą prisijunkite, kol FuzeVPN pasiekiamas, arba pasirinkite Automatinis.
Stealth nepasiekiamas
Stealth negali pasileisti šiame įrenginyje. Pasirinkite Automatinis arba WireGuard.
Stealth neatsakė
Tunelis neatsakė per Stealth. Bandykite vėliau arba pasirinkite kitą vietą.
Nėra išsaugoto ryšio
FuzeVPN nepasiekiamas ir joks išsaugotas ryšys neatitinka šios vietos. Bandykite vėliau.
Stealth dabar negalima naudoti. FuzeVPN jungiasi režimu Automatinis.
Stealth reikia naujinio
Stealth reikia naujesnės FuzeVPN versijos. Atnaujinkite programą per Google Play.
Nėra interneto ryšio. Patikrinkite „Wi-Fi“ arba mobiliuosius duomenis ir bandykite dar kartą.''',
'tr': '''İnternet bağlantısı yok
Wi-Fi bağlantınızı veya mobil verinizi kontrol edip tekrar deneyin.
Ağda oturum açmanız gerekiyor
Bu ağ, web sayfasında oturum açmanızı istiyor. Oturum açın ve tekrar deneyin.
İnternetsiz ağ
Bu ağ internete erişim sağlamıyor gibi görünüyor. Başka bir ağ deneyin.
FuzeVPN yanıt vermiyor
FuzeVPN bu ağdan yanıt vermiyor. Daha sonra tekrar deneyin veya başka bir ağ kullanın.
FuzeVPN bu ağdan yanıt vermiyor. Yine de bağlanmak için Otomatik veya Stealth protokolünü seçin.
Stealth hazır değil
Bu cihazda geçerli Stealth bilgisi yok. FuzeVPN erişilebilirken bir kez bağlanın veya Otomatik seçeneğini seçin.
Stealth kullanılamıyor
Stealth bu cihazda başlatılamıyor. Otomatik veya WireGuard seçeneğini seçin.
Stealth yanıt vermedi
Tünel Stealth üzerinden yanıt vermedi. Daha sonra tekrar deneyin veya başka bir konum seçin.
Kayıtlı bağlantı yok
FuzeVPN’e ulaşılamıyor ve bu konuma uyan kayıtlı bağlantı yok. Daha sonra tekrar deneyin.
Stealth şu anda kullanılamıyor. FuzeVPN Otomatik modda bağlanıyor.
Stealth için güncelleme gerekli
Stealth, FuzeVPN’in daha yeni bir sürümünü gerektiriyor. Uygulamayı Google Play’den güncelleyin.
İnternet bağlantısı yok. Wi-Fi bağlantınızı veya mobil verinizi kontrol edip tekrar deneyin.''',
'az': '''İnternet bağlantısı yoxdur
Wi-Fi və ya mobil məlumatları yoxlayın və yenidən cəhd edin.
Şəbəkəyə daxil olmaq lazımdır
Bu şəbəkə öz veb səhifəsində daxil olmağınızı istəyir. Daxil olun və yenidən cəhd edin.
İnternetsiz şəbəkə
Görünür, bu şəbəkə internetə çıxış vermir. Başqa şəbəkə sınayın.
FuzeVPN cavab vermir
FuzeVPN bu şəbəkədən cavab vermir. Sonra yenidən cəhd edin və ya başqa şəbəkədən istifadə edin.
FuzeVPN bu şəbəkədən cavab vermir. Yenə də qoşulmaq üçün Avtomatik və ya Stealth protokolunu seçin.
Stealth hazır deyil
Bu cihazda etibarlı Stealth məlumatı yoxdur. FuzeVPN əlçatan olanda bir dəfə qoşulun və ya Avtomatik seçin.
Stealth əlçatan deyil
Stealth bu cihazda işə düşə bilmir. Avtomatik və ya WireGuard seçin.
Stealth cavab vermədi
Tunel Stealth vasitəsilə cavab vermədi. Sonra yenidən cəhd edin və ya başqa məkan seçin.
Saxlanmış bağlantı yoxdur
FuzeVPN əlçatan deyil və heç bir saxlanmış bağlantı bu məkana uyğun gəlmir. Sonra yenidən cəhd edin.
Stealth hazırda istifadə edilə bilməz. FuzeVPN Avtomatik rejimdə qoşulur.
Stealth üçün yeniləmə lazımdır
Stealth üçün FuzeVPN-in daha yeni versiyası lazımdır. Tətbiqi Google Play-dən yeniləyin.
İnternet bağlantısı yoxdur. Wi-Fi və ya mobil məlumatları yoxlayın və yenidən cəhd edin.''',
'uz': '''Internet ulanishi yoʻq
Wi-Fi yoki mobil internetni tekshirib, qayta urinib koʻring.
Tarmoqqa kirish talab qilinadi
Bu tarmoq oʻz veb-sahifasida kirishingizni soʻraydi. Kiring va qayta urinib koʻring.
Internetsiz tarmoq
Bu tarmoq internetga kirish bermayotganga oʻxshaydi. Boshqa tarmoqni sinab koʻring.
FuzeVPN javob bermayapti
FuzeVPN bu tarmoqdan javob bermayapti. Keyinroq qayta urinib koʻring yoki boshqa tarmoqdan foydalaning.
FuzeVPN bu tarmoqdan javob bermayapti. Baribir ulanish uchun Avtomatik yoki Stealth protokolini tanlang.
Stealth tayyor emas
Bu qurilmada yaroqli Stealth maʼlumotlari yoʻq. FuzeVPN mavjud boʻlganda bir marta ulaning yoki Avtomatik rejimni tanlang.
Stealth mavjud emas
Stealth bu qurilmada ishga tusha olmaydi. Avtomatik yoki WireGuard protokolini tanlang.
Stealth javob bermadi
Tunnel Stealth orqali javob bermadi. Keyinroq qayta urinib koʻring yoki boshqa joylashuvni tanlang.
Saqlangan ulanish yoʻq
FuzeVPN mavjud emas va hech bir saqlangan ulanish bu joylashuvga mos kelmaydi. Keyinroq qayta urinib koʻring.
Stealth hozircha ishlatilmaydi. FuzeVPN Avtomatik rejimda ulanadi.
Stealth uchun yangilash kerak
Stealth uchun FuzeVPN ning yangiroq versiyasi kerak. Ilovani Google Play orqali yangilang.
Internet ulanishi yoʻq. Wi-Fi yoki mobil internetni tekshirib, qayta urinib koʻring.''',
'kk': '''Интернет қосылымы жоқ
Wi-Fi немесе мобильді деректерді тексеріп, қайталап көріңіз.
Желіге кіру қажет
Бұл желі өз веб-бетінде кіруді сұрайды. Кіріп, қайталап көріңіз.
Интернетсіз желі
Бұл желі интернетке қол жеткізу бермейтін сияқты. Басқа желіні қолданып көріңіз.
FuzeVPN жауап бермейді
FuzeVPN бұл желіден жауап бермейді. Кейінірек қайталаңыз немесе басқа желіні пайдаланыңыз.
FuzeVPN бұл желіден жауап бермейді. Бәрібір қосылу үшін «Автоматты» немесе Stealth протоколын таңдаңыз.
Stealth дайын емес
Бұл құрылғыда жарамды Stealth деректері жоқ. FuzeVPN қолжетімді кезде бір рет қосылыңыз немесе «Автоматты» таңдаңыз.
Stealth қолжетімсіз
Stealth бұл құрылғыда іске қосыла алмайды. «Автоматты» немесе WireGuard таңдаңыз.
Stealth жауап бермеді
Туннель Stealth арқылы жауап бермеді. Кейінірек қайталаңыз немесе басқа орынды таңдаңыз.
Сақталған қосылым жоқ
FuzeVPN қолжетімсіз және ешбір сақталған қосылым бұл орынға сәйкес келмейді. Кейінірек қайталаңыз.
Stealth қазір пайдаланылмайды. FuzeVPN «Автоматты» режимде қосылады.
Stealth үшін жаңарту қажет
Stealth үшін FuzeVPN-нің жаңарақ нұсқасы керек. Қолданбаны Google Play арқылы жаңартыңыз.
Интернет қосылымы жоқ. Wi-Fi немесе мобильді деректерді тексеріп, қайталап көріңіз.''',
'hy': '''Ինտերնետ կապ չկա
Ստուգեք Wi-Fi-ը կամ բջջային տվյալները և նորից փորձեք։
Անհրաժեշտ է մուտք գործել ցանց
Այս ցանցը խնդրում է մուտք գործել իր վեբ էջում։ Մուտք գործեք և նորից փորձեք։
Ցանց առանց ինտերնետի
Թվում է՝ այս ցանցը ինտերնետ հասանելիություն չի տալիս։ Փորձեք այլ ցանց։
FuzeVPN-ը չի պատասխանում
FuzeVPN-ը չի պատասխանում այս ցանցից։ Փորձեք ավելի ուշ կամ օգտագործեք այլ ցանց։
FuzeVPN-ը չի պատասխանում այս ցանցից։ Ընտրեք Ավտոմատ կամ Stealth արձանագրությունը՝ այնուամենայնիվ միանալու համար։
Stealth-ը պատրաստ չէ
Այս սարքը չունի վավեր Stealth տվյալներ։ Մեկ անգամ միացեք, երբ FuzeVPN-ը հասանելի է, կամ ընտրեք Ավտոմատ։
Stealth-ը հասանելի չէ
Stealth-ը չի կարող գործարկվել այս սարքում։ Ընտրեք Ավտոմատ կամ WireGuard։
Stealth-ը չպատասխանեց
Թունելը չպատասխանեց Stealth-ի միջոցով։ Փորձեք ավելի ուշ կամ ընտրեք այլ վայր։
Պահված կապ չկա
FuzeVPN-ը հասանելի չէ, և ոչ մի պահված կապ չի համապատասխանում այս վայրին։ Փորձեք ավելի ուշ։
Stealth-ը հիմա հնարավոր չէ օգտագործել։ FuzeVPN-ը միանում է Ավտոմատ ռեժիմով։
Stealth-ի համար թարմացում է պետք
Stealth-ին պետք է FuzeVPN-ի ավելի նոր տարբերակ։ Թարմացրեք հավելվածը Google Play-ից։
Ինտերնետ կապ չկա։ Ստուգեք Wi-Fi-ը կամ բջջային տվյալները և նորից փորձեք։''',
'ka': '''ინტერნეტ-კავშირი არ არის
შეამოწმეთ Wi-Fi ან მობილური ინტერნეტი და სცადეთ ხელახლა.
საჭიროა ქსელში შესვლა
ეს ქსელი ითხოვს შესვლას თავის ვებგვერდზე. შედით და სცადეთ ხელახლა.
ქსელი ინტერნეტის გარეშე
როგორც ჩანს, ეს ქსელი ინტერნეტზე წვდომას არ იძლევა. სცადეთ სხვა ქსელი.
FuzeVPN არ პასუხობს
FuzeVPN ამ ქსელიდან არ პასუხობს. სცადეთ მოგვიანებით ან გამოიყენეთ სხვა ქსელი.
FuzeVPN ამ ქსელიდან არ პასუხობს. მაინც დასაკავშირებლად აირჩიეთ პროტოკოლი „ავტომატური“ ან Stealth.
Stealth მზად არ არის
ამ მოწყობილობას Stealth-ის მოქმედი მონაცემები არ აქვს. ერთხელ დაუკავშირდით, როცა FuzeVPN ხელმისაწვდომია, ან აირჩიეთ „ავტომატური“.
Stealth მიუწვდომელია
Stealth ამ მოწყობილობაზე ვერ ეშვება. აირჩიეთ „ავტომატური“ ან WireGuard.
Stealth-მა არ უპასუხა
გვირაბმა Stealth-ით არ უპასუხა. სცადეთ მოგვიანებით ან აირჩიეთ სხვა მდებარეობა.
შენახული კავშირი არ არის
FuzeVPN მიუწვდომელია და არცერთი შენახული კავშირი ამ მდებარეობას არ შეესაბამება. სცადეთ მოგვიანებით.
Stealth ახლა ვერ გამოიყენება. FuzeVPN უკავშირდება „ავტომატური“ რეჟიმით.
Stealth-ს განახლება სჭირდება
Stealth-ს FuzeVPN-ის უფრო ახალი ვერსია სჭირდება. განაახლეთ აპი Google Play-დან.
ინტერნეტ-კავშირი არ არის. შეამოწმეთ Wi-Fi ან მობილური ინტერნეტი და სცადეთ ხელახლა.''',
'he': '''אין חיבור לאינטרנט
בדוק את ה-Wi-Fi או את נתוני הסלולר ונסה שוב.
נדרשת התחברות לרשת
הרשת הזו מבקשת להתחבר בדף האינטרנט שלה. התחבר ונסה שוב.
רשת בלי אינטרנט
נראה שהרשת הזו לא מספקת גישה לאינטרנט. נסה רשת אחרת.
FuzeVPN לא מגיב
FuzeVPN לא מגיב מהרשת הזו. נסה שוב מאוחר יותר או השתמש ברשת אחרת.
FuzeVPN לא מגיב מהרשת הזו. בחר בפרוטוקול אוטומטי או Stealth כדי להתחבר בכל זאת.
Stealth לא מוכן
אין במכשיר הזה פרטי Stealth תקפים. התחבר פעם אחת כש-FuzeVPN זמין, או בחר אוטומטי.
Stealth לא זמין
לא ניתן להפעיל את Stealth במכשיר הזה. בחר אוטומטי או WireGuard.
Stealth לא הגיב
המנהרה לא הגיבה דרך Stealth. נסה שוב מאוחר יותר או בחר מיקום אחר.
אין חיבור שמור
אין גישה ל-FuzeVPN ואף חיבור שמור לא מתאים למיקום הזה. נסה שוב מאוחר יותר.
לא ניתן להשתמש ב-Stealth כרגע. FuzeVPN מתחבר במצב אוטומטי.
נדרש עדכון עבור Stealth
Stealth דורש גרסה חדשה יותר של FuzeVPN. עדכן את האפליקציה מ-Google Play.
אין חיבור לאינטרנט. בדוק את ה-Wi-Fi או את נתוני הסלולר ונסה שוב.''',
'ar': '''لا يوجد اتصال بالإنترنت
تحقق من شبكة Wi-Fi أو بيانات الجوال ثم حاول مرة أخرى.
يلزم تسجيل الدخول إلى الشبكة
تطلب هذه الشبكة تسجيل الدخول عبر صفحتها على الويب. سجّل الدخول ثم حاول مرة أخرى.
شبكة بلا إنترنت
يبدو أن هذه الشبكة لا توفر الوصول إلى الإنترنت. جرّب شبكة أخرى.
FuzeVPN لا يستجيب
لا يستجيب FuzeVPN من هذه الشبكة. حاول لاحقًا أو استخدم شبكة أخرى.
لا يستجيب FuzeVPN من هذه الشبكة. اختر بروتوكول تلقائي أو Stealth للاتصال رغم ذلك.
Stealth غير جاهز
لا توجد على هذا الجهاز بيانات Stealth صالحة. اتصل مرة واحدة عندما يكون FuzeVPN متاحًا، أو اختر تلقائي.
Stealth غير متاح
تعذّر تشغيل Stealth على هذا الجهاز. اختر تلقائي أو WireGuard.
لم يستجب Stealth
لم يستجب النفق عبر Stealth. حاول لاحقًا أو اختر موقعًا آخر.
لا يوجد اتصال محفوظ
تعذّر الوصول إلى FuzeVPN ولا يطابق أي اتصال محفوظ هذا الموقع. حاول لاحقًا.
لا يمكن استخدام Stealth حاليًا. يتصل FuzeVPN في وضع تلقائي.
يلزم تحديث لاستخدام Stealth
يحتاج Stealth إلى إصدار أحدث من FuzeVPN. حدّث التطبيق من Google Play.
لا يوجد اتصال بالإنترنت. تحقق من شبكة Wi-Fi أو بيانات الجوال ثم حاول مرة أخرى.''',
'fa': '''اتصال اینترنت وجود ندارد
Wi-Fi یا داده تلفن همراه را بررسی و دوباره تلاش کنید.
ورود به شبکه لازم است
این شبکه از شما می‌خواهد در صفحه وب آن وارد شوید. وارد شوید و دوباره تلاش کنید.
شبکه بدون اینترنت
به نظر می‌رسد این شبکه دسترسی به اینترنت نمی‌دهد. شبکه دیگری را امتحان کنید.
FuzeVPN پاسخ نمی‌دهد
FuzeVPN از این شبکه پاسخ نمی‌دهد. بعداً دوباره تلاش کنید یا از شبکه دیگری استفاده کنید.
FuzeVPN از این شبکه پاسخ نمی‌دهد. برای اتصال در هر حال، پروتکل خودکار یا Stealth را انتخاب کنید.
Stealth آماده نیست
این دستگاه اطلاعات معتبر Stealth ندارد. یک بار وقتی FuzeVPN در دسترس است وصل شوید یا خودکار را انتخاب کنید.
Stealth در دسترس نیست
Stealth روی این دستگاه اجرا نمی‌شود. خودکار یا WireGuard را انتخاب کنید.
Stealth پاسخ نداد
تونل از طریق Stealth پاسخ نداد. بعداً دوباره تلاش کنید یا مکان دیگری را انتخاب کنید.
اتصال ذخیره‌شده‌ای وجود ندارد
FuzeVPN در دسترس نیست و هیچ اتصال ذخیره‌شده‌ای با این مکان مطابقت ندارد. بعداً دوباره تلاش کنید.
فعلاً نمی‌توان از Stealth استفاده کرد. FuzeVPN در حالت خودکار وصل می‌شود.
Stealth به به‌روزرسانی نیاز دارد
Stealth به نسخه جدیدتری از FuzeVPN نیاز دارد. برنامه را از Google Play به‌روزرسانی کنید.
اتصال اینترنت وجود ندارد. Wi-Fi یا داده تلفن همراه را بررسی و دوباره تلاش کنید.''',
'ur': '''انٹرنیٹ کنکشن نہیں ہے
Wi-Fi یا موبائل ڈیٹا چیک کریں اور دوبارہ کوشش کریں۔
نیٹ ورک میں سائن ان ضروری ہے
یہ نیٹ ورک اپنے ویب صفحے پر سائن ان کرنے کو کہتا ہے۔ سائن ان کریں اور دوبارہ کوشش کریں۔
انٹرنیٹ کے بغیر نیٹ ورک
لگتا ہے یہ نیٹ ورک انٹرنیٹ تک رسائی نہیں دیتا۔ کوئی اور نیٹ ورک آزمائیں۔
FuzeVPN جواب نہیں دے رہا
FuzeVPN اس نیٹ ورک سے جواب نہیں دے رہا۔ بعد میں دوبارہ کوشش کریں یا کوئی اور نیٹ ورک استعمال کریں۔
FuzeVPN اس نیٹ ورک سے جواب نہیں دے رہا۔ پھر بھی کنیکٹ ہونے کے لیے خودکار یا Stealth پروٹوکول منتخب کریں۔
Stealth تیار نہیں
اس ڈیوائس پر Stealth کی درست معلومات نہیں ہیں۔ جب FuzeVPN دستیاب ہو تو ایک بار کنیکٹ کریں، یا خودکار منتخب کریں۔
Stealth دستیاب نہیں
Stealth اس ڈیوائس پر شروع نہیں ہو سکتا۔ خودکار یا WireGuard منتخب کریں۔
Stealth نے جواب نہیں دیا
ٹنل نے Stealth کے ذریعے جواب نہیں دیا۔ بعد میں دوبارہ کوشش کریں یا کوئی اور مقام منتخب کریں۔
کوئی محفوظ کنکشن نہیں
FuzeVPN تک رسائی نہیں ہو رہی اور کوئی محفوظ کنکشن اس مقام سے میل نہیں کھاتا۔ بعد میں دوبارہ کوشش کریں۔
Stealth ابھی استعمال نہیں ہو سکتا۔ FuzeVPN خودکار موڈ میں کنیکٹ ہوتا ہے۔
Stealth کے لیے اپ ڈیٹ ضروری ہے
Stealth کو FuzeVPN کا نیا ورژن درکار ہے۔ ایپ کو Google Play سے اپ ڈیٹ کریں۔
انٹرنیٹ کنکشن نہیں ہے۔ Wi-Fi یا موبائل ڈیٹا چیک کریں اور دوبارہ کوشش کریں۔''',
'ps': '''انټرنېټ اتصال نشته
Wi-Fi یا ګرځنده ډېټا وګورئ او بیا هڅه وکړئ.
شبکې ته ننوتل اړین دي
دا شبکه غواړي چې د هغې په ویب پاڼه کې ننوځئ. ننوځئ او بیا هڅه وکړئ.
له انټرنېټ پرته شبکه
داسې ښکاري چې دا شبکه انټرنېټ ته لاسرسی نه ورکوي. بله شبکه وازمویئ.
FuzeVPN ځواب نه ورکوي
FuzeVPN له دې شبکې ځواب نه ورکوي. وروسته بیا هڅه وکړئ یا بله شبکه وکاروئ.
FuzeVPN له دې شبکې ځواب نه ورکوي. د دې لپاره چې بیا هم وصل شئ، اتوماتیک یا Stealth پروتوکول وټاکئ.
Stealth چمتو نه دی
په دې وسیله کې د Stealth باوري معلومات نشته. یو ځل وصل شئ کله چې FuzeVPN د لاسرسي وړ وي، یا اتوماتیک وټاکئ.
Stealth شتون نلري
Stealth په دې وسیله کې نشي پیل کېدای. اتوماتیک یا WireGuard وټاکئ.
Stealth ځواب ورنکړ
تونل د Stealth له لارې ځواب ورنکړ. وروسته بیا هڅه وکړئ یا بل ځای وټاکئ.
خوندي شوی اتصال نشته
FuzeVPN ته لاسرسی نشته او هېڅ خوندي شوی اتصال له دې ځای سره سمون نه خوري. وروسته بیا هڅه وکړئ.
Stealth اوس نشي کارېدای. FuzeVPN په اتوماتیک حالت کې وصلېږي.
Stealth ته تازه کول اړین دي
Stealth د FuzeVPN نوې نسخې ته اړتیا لري. اپ له Google Play څخه تازه کړئ.
انټرنېټ اتصال نشته. Wi-Fi یا ګرځنده ډېټا وګورئ او بیا هڅه وکړئ.''',
'hi': '''इंटरनेट कनेक्शन नहीं है
Wi-Fi या मोबाइल डेटा जांचें और फिर प्रयास करें।
नेटवर्क में साइन इन ज़रूरी है
यह नेटवर्क अपने वेब पेज पर साइन इन करने को कहता है। साइन इन करें और फिर प्रयास करें।
बिना इंटरनेट वाला नेटवर्क
लगता है यह नेटवर्क इंटरनेट की पहुंच नहीं देता। कोई दूसरा नेटवर्क आज़माएं।
FuzeVPN जवाब नहीं दे रहा
FuzeVPN इस नेटवर्क से जवाब नहीं दे रहा। बाद में फिर प्रयास करें या कोई दूसरा नेटवर्क इस्तेमाल करें।
FuzeVPN इस नेटवर्क से जवाब नहीं दे रहा। फिर भी कनेक्ट करने के लिए स्वचालित या Stealth प्रोटोकॉल चुनें।
Stealth तैयार नहीं है
इस डिवाइस में मान्य Stealth जानकारी नहीं है। FuzeVPN उपलब्ध होने पर एक बार कनेक्ट करें, या स्वचालित चुनें।
Stealth उपलब्ध नहीं है
Stealth इस डिवाइस पर शुरू नहीं हो सकता। स्वचालित या WireGuard चुनें।
Stealth ने जवाब नहीं दिया
टनल ने Stealth के ज़रिए जवाब नहीं दिया। बाद में फिर प्रयास करें या कोई दूसरा स्थान चुनें।
कोई सहेजा गया कनेक्शन नहीं
FuzeVPN तक नहीं पहुंचा जा सकता और कोई सहेजा गया कनेक्शन इस स्थान से मेल नहीं खाता। बाद में फिर प्रयास करें।
Stealth का अभी इस्तेमाल नहीं हो सकता। FuzeVPN स्वचालित मोड में कनेक्ट होता है।
Stealth के लिए अपडेट ज़रूरी है
Stealth को FuzeVPN का नया वर्शन चाहिए। ऐप को Google Play से अपडेट करें।
इंटरनेट कनेक्शन नहीं है। Wi-Fi या मोबाइल डेटा जांचें और फिर प्रयास करें।''',
'mr': '''इंटरनेट कनेक्शन नाही
Wi-Fi किंवा मोबाइल डेटा तपासा आणि पुन्हा प्रयत्न करा.
नेटवर्कमध्ये साइन इन आवश्यक आहे
हे नेटवर्क त्याच्या वेब पेजवर साइन इन करायला सांगते. साइन इन करा आणि पुन्हा प्रयत्न करा.
इंटरनेटशिवाय नेटवर्क
हे नेटवर्क इंटरनेट प्रवेश देत नाही असे दिसते. दुसरे नेटवर्क वापरून पहा.
FuzeVPN प्रतिसाद देत नाही
FuzeVPN या नेटवर्कवरून प्रतिसाद देत नाही. नंतर पुन्हा प्रयत्न करा किंवा दुसरे नेटवर्क वापरा.
FuzeVPN या नेटवर्कवरून प्रतिसाद देत नाही. तरीही कनेक्ट होण्यासाठी स्वयंचलित किंवा Stealth प्रोटोकॉल निवडा.
Stealth तयार नाही
या डिव्हाइसवर वैध Stealth माहिती नाही. FuzeVPN उपलब्ध असताना एकदा कनेक्ट करा, किंवा स्वयंचलित निवडा.
Stealth उपलब्ध नाही
Stealth या डिव्हाइसवर सुरू होऊ शकत नाही. स्वयंचलित किंवा WireGuard निवडा.
Stealth ने प्रतिसाद दिला नाही
टनेलने Stealth द्वारे प्रतिसाद दिला नाही. नंतर पुन्हा प्रयत्न करा किंवा दुसरे स्थान निवडा.
कोणतेही जतन केलेले कनेक्शन नाही
FuzeVPN पर्यंत पोहोचता येत नाही आणि कोणतेही जतन केलेले कनेक्शन या स्थानाशी जुळत नाही. नंतर पुन्हा प्रयत्न करा.
Stealth सध्या वापरता येत नाही. FuzeVPN स्वयंचलित मोडमध्ये कनेक्ट होते.
Stealth साठी अपडेट आवश्यक आहे
Stealth ला FuzeVPN ची नवीन आवृत्ती हवी आहे. ॲप Google Play वरून अपडेट करा.
इंटरनेट कनेक्शन नाही. Wi-Fi किंवा मोबाइल डेटा तपासा आणि पुन्हा प्रयत्न करा.''',
'ne': '''इन्टरनेट जडान छैन
Wi-Fi वा मोबाइल डेटा जाँच गरेर फेरि प्रयास गर्नुहोस्।
नेटवर्कमा साइन इन आवश्यक छ
यो नेटवर्कले आफ्नो वेब पेजमा साइन इन गर्न भन्छ। साइन इन गरेर फेरि प्रयास गर्नुहोस्।
इन्टरनेटविनाको नेटवर्क
यो नेटवर्कले इन्टरनेट पहुँच नदिने जस्तो देखिन्छ। अर्को नेटवर्क प्रयोग गरेर हेर्नुहोस्।
FuzeVPN ले जवाफ दिइरहेको छैन
FuzeVPN ले यो नेटवर्कबाट जवाफ दिइरहेको छैन। पछि फेरि प्रयास गर्नुहोस् वा अर्को नेटवर्क प्रयोग गर्नुहोस्।
FuzeVPN ले यो नेटवर्कबाट जवाफ दिइरहेको छैन। जसरी पनि जडान गर्न स्वचालित वा Stealth प्रोटोकल छान्नुहोस्।
Stealth तयार छैन
यो यन्त्रमा मान्य Stealth विवरण छैन। FuzeVPN उपलब्ध हुँदा एक पटक जडान गर्नुहोस्, वा स्वचालित छान्नुहोस्।
Stealth उपलब्ध छैन
Stealth यो यन्त्रमा सुरु हुन सक्दैन। स्वचालित वा WireGuard छान्नुहोस्।
Stealth ले जवाफ दिएन
टनेलले Stealth मार्फत जवाफ दिएन। पछि फेरि प्रयास गर्नुहोस् वा अर्को स्थान छान्नुहोस्।
कुनै सुरक्षित गरिएको जडान छैन
FuzeVPN मा पुग्न सकिएन र कुनै पनि सुरक्षित गरिएको जडान यो स्थानसँग मेल खाँदैन। पछि फेरि प्रयास गर्नुहोस्।
Stealth अहिले प्रयोग गर्न सकिँदैन। FuzeVPN स्वचालित मोडमा जडान हुन्छ।
Stealth का लागि अपडेट आवश्यक छ
Stealth लाई FuzeVPN को नयाँ संस्करण चाहिन्छ। एप Google Play बाट अपडेट गर्नुहोस्।
इन्टरनेट जडान छैन। Wi-Fi वा मोबाइल डेटा जाँच गरेर फेरि प्रयास गर्नुहोस्।''',
'bn': '''ইন্টারনেট সংযোগ নেই
Wi-Fi বা মোবাইল ডেটা পরীক্ষা করে আবার চেষ্টা করুন।
নেটওয়ার্কে সাইন ইন প্রয়োজন
এই নেটওয়ার্ক তার ওয়েব পেজে সাইন ইন করতে বলছে। সাইন ইন করে আবার চেষ্টা করুন।
ইন্টারনেটবিহীন নেটওয়ার্ক
মনে হচ্ছে এই নেটওয়ার্ক ইন্টারনেটে অ্যাক্সেস দেয় না। অন্য নেটওয়ার্ক চেষ্টা করুন।
FuzeVPN সাড়া দিচ্ছে না
এই নেটওয়ার্ক থেকে FuzeVPN সাড়া দিচ্ছে না। পরে আবার চেষ্টা করুন বা অন্য নেটওয়ার্ক ব্যবহার করুন।
এই নেটওয়ার্ক থেকে FuzeVPN সাড়া দিচ্ছে না। তবুও সংযোগ করতে স্বয়ংক্রিয় বা Stealth প্রোটোকল বেছে নিন।
Stealth প্রস্তুত নয়
এই ডিভাইসে বৈধ Stealth তথ্য নেই। FuzeVPN পাওয়া গেলে একবার সংযোগ করুন, অথবা স্বয়ংক্রিয় বেছে নিন।
Stealth উপলভ্য নয়
এই ডিভাইসে Stealth চালু হতে পারছে না। স্বয়ংক্রিয় বা WireGuard বেছে নিন।
Stealth সাড়া দেয়নি
টানেল Stealth-এর মাধ্যমে সাড়া দেয়নি। পরে আবার চেষ্টা করুন বা অন্য লোকেশন বেছে নিন।
কোনো সংরক্ষিত সংযোগ নেই
FuzeVPN-এ পৌঁছানো যাচ্ছে না এবং কোনো সংরক্ষিত সংযোগ এই লোকেশনের সঙ্গে মেলে না। পরে আবার চেষ্টা করুন।
Stealth এখন ব্যবহার করা যাচ্ছে না। FuzeVPN স্বয়ংক্রিয় মোডে সংযোগ করে।
Stealth-এর জন্য আপডেট প্রয়োজন
Stealth-এর জন্য FuzeVPN-এর নতুন সংস্করণ দরকার। Google Play থেকে অ্যাপটি আপডেট করুন।
ইন্টারনেট সংযোগ নেই। Wi-Fi বা মোবাইল ডেটা পরীক্ষা করে আবার চেষ্টা করুন।''',
'gu': '''ઇન્ટરનેટ કનેક્શન નથી
Wi-Fi અથવા મોબાઇલ ડેટા તપાસીને ફરી પ્રયાસ કરો.
નેટવર્કમાં સાઇન ઇન જરૂરી છે
આ નેટવર્ક તેના વેબ પેજ પર સાઇન ઇન કરવાનું કહે છે. સાઇન ઇન કરીને ફરી પ્રયાસ કરો.
ઇન્ટરનેટ વિનાનું નેટવર્ક
આ નેટવર્ક ઇન્ટરનેટ ઍક્સેસ આપતું હોય તેવું લાગતું નથી. બીજું નેટવર્ક અજમાવો.
FuzeVPN જવાબ આપતું નથી
FuzeVPN આ નેટવર્ક પરથી જવાબ આપતું નથી. પછીથી ફરી પ્રયાસ કરો અથવા બીજું નેટવર્ક વાપરો.
FuzeVPN આ નેટવર્ક પરથી જવાબ આપતું નથી. તેમ છતાં કનેક્ટ થવા માટે સ્વચાલિત અથવા Stealth પ્રોટોકોલ પસંદ કરો.
Stealth તૈયાર નથી
આ ડિવાઇસમાં માન્ય Stealth માહિતી નથી. FuzeVPN ઉપલબ્ધ હોય ત્યારે એક વાર કનેક્ટ કરો, અથવા સ્વચાલિત પસંદ કરો.
Stealth ઉપલબ્ધ નથી
Stealth આ ડિવાઇસ પર શરૂ થઈ શકતું નથી. સ્વચાલિત અથવા WireGuard પસંદ કરો.
Stealthએ જવાબ આપ્યો નહીં
ટનલે Stealth દ્વારા જવાબ આપ્યો નહીં. પછીથી ફરી પ્રયાસ કરો અથવા બીજું સ્થાન પસંદ કરો.
કોઈ સાચવેલું કનેક્શન નથી
FuzeVPN સુધી પહોંચી શકાતું નથી અને કોઈ સાચવેલું કનેક્શન આ સ્થાન સાથે મેળ ખાતું નથી. પછીથી ફરી પ્રયાસ કરો.
Stealth હમણાં વાપરી શકાતું નથી. FuzeVPN સ્વચાલિત મોડમાં કનેક્ટ થાય છે.
Stealth માટે અપડેટ જરૂરી છે
Stealthને FuzeVPNના નવા વર્ઝનની જરૂર છે. Google Play પરથી ઍપ અપડેટ કરો.
ઇન્ટરનેટ કનેક્શન નથી. Wi-Fi અથવા મોબાઇલ ડેટા તપાસીને ફરી પ્રયાસ કરો.''',
'pa': '''ਇੰਟਰਨੈੱਟ ਕਨੈਕਸ਼ਨ ਨਹੀਂ ਹੈ
Wi-Fi ਜਾਂ ਮੋਬਾਈਲ ਡਾਟਾ ਦੀ ਜਾਂਚ ਕਰੋ ਅਤੇ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ।
ਨੈੱਟਵਰਕ ਵਿੱਚ ਸਾਈਨ ਇਨ ਲੋੜੀਂਦਾ ਹੈ
ਇਹ ਨੈੱਟਵਰਕ ਆਪਣੇ ਵੈੱਬ ਪੰਨੇ ’ਤੇ ਸਾਈਨ ਇਨ ਕਰਨ ਲਈ ਕਹਿੰਦਾ ਹੈ। ਸਾਈਨ ਇਨ ਕਰੋ ਅਤੇ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ।
ਇੰਟਰਨੈੱਟ ਤੋਂ ਬਿਨਾਂ ਨੈੱਟਵਰਕ
ਲੱਗਦਾ ਹੈ ਇਹ ਨੈੱਟਵਰਕ ਇੰਟਰਨੈੱਟ ਦੀ ਪਹੁੰਚ ਨਹੀਂ ਦਿੰਦਾ। ਕੋਈ ਹੋਰ ਨੈੱਟਵਰਕ ਅਜ਼ਮਾਓ।
FuzeVPN ਜਵਾਬ ਨਹੀਂ ਦੇ ਰਿਹਾ
FuzeVPN ਇਸ ਨੈੱਟਵਰਕ ਤੋਂ ਜਵਾਬ ਨਹੀਂ ਦੇ ਰਿਹਾ। ਬਾਅਦ ਵਿੱਚ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ ਜਾਂ ਕੋਈ ਹੋਰ ਨੈੱਟਵਰਕ ਵਰਤੋ।
FuzeVPN ਇਸ ਨੈੱਟਵਰਕ ਤੋਂ ਜਵਾਬ ਨਹੀਂ ਦੇ ਰਿਹਾ। ਫਿਰ ਵੀ ਕਨੈਕਟ ਕਰਨ ਲਈ ਆਟੋਮੈਟਿਕ ਜਾਂ Stealth ਪ੍ਰੋਟੋਕੋਲ ਚੁਣੋ।
Stealth ਤਿਆਰ ਨਹੀਂ ਹੈ
ਇਸ ਡਿਵਾਈਸ ਵਿੱਚ ਵੈਧ Stealth ਜਾਣਕਾਰੀ ਨਹੀਂ ਹੈ। FuzeVPN ਉਪਲਬਧ ਹੋਣ ’ਤੇ ਇੱਕ ਵਾਰ ਕਨੈਕਟ ਕਰੋ, ਜਾਂ ਆਟੋਮੈਟਿਕ ਚੁਣੋ।
Stealth ਉਪਲਬਧ ਨਹੀਂ ਹੈ
Stealth ਇਸ ਡਿਵਾਈਸ ’ਤੇ ਸ਼ੁਰੂ ਨਹੀਂ ਹੋ ਸਕਦਾ। ਆਟੋਮੈਟਿਕ ਜਾਂ WireGuard ਚੁਣੋ।
Stealth ਨੇ ਜਵਾਬ ਨਹੀਂ ਦਿੱਤਾ
ਟਨਲ ਨੇ Stealth ਰਾਹੀਂ ਜਵਾਬ ਨਹੀਂ ਦਿੱਤਾ। ਬਾਅਦ ਵਿੱਚ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ ਜਾਂ ਕੋਈ ਹੋਰ ਟਿਕਾਣਾ ਚੁਣੋ।
ਕੋਈ ਸੰਭਾਲਿਆ ਕਨੈਕਸ਼ਨ ਨਹੀਂ
FuzeVPN ਤੱਕ ਪਹੁੰਚ ਨਹੀਂ ਹੋ ਰਹੀ ਅਤੇ ਕੋਈ ਸੰਭਾਲਿਆ ਕਨੈਕਸ਼ਨ ਇਸ ਟਿਕਾਣੇ ਨਾਲ ਮੇਲ ਨਹੀਂ ਖਾਂਦਾ। ਬਾਅਦ ਵਿੱਚ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ।
Stealth ਹੁਣ ਵਰਤਿਆ ਨਹੀਂ ਜਾ ਸਕਦਾ। FuzeVPN ਆਟੋਮੈਟਿਕ ਮੋਡ ਵਿੱਚ ਕਨੈਕਟ ਹੁੰਦਾ ਹੈ।
Stealth ਲਈ ਅੱਪਡੇਟ ਲੋੜੀਂਦਾ ਹੈ
Stealth ਨੂੰ FuzeVPN ਦਾ ਨਵਾਂ ਵਰਜਨ ਚਾਹੀਦਾ ਹੈ। ਐਪ ਨੂੰ Google Play ਤੋਂ ਅੱਪਡੇਟ ਕਰੋ।
ਇੰਟਰਨੈੱਟ ਕਨੈਕਸ਼ਨ ਨਹੀਂ ਹੈ। Wi-Fi ਜਾਂ ਮੋਬਾਈਲ ਡਾਟਾ ਦੀ ਜਾਂਚ ਕਰੋ ਅਤੇ ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ।''',
'or': '''ଇଣ୍ଟରନେଟ୍ ସଂଯୋଗ ନାହିଁ
Wi-Fi କିମ୍ବା ମୋବାଇଲ୍ ଡାଟା ଯାଞ୍ଚ କରି ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ।
ନେଟୱାର୍କରେ ସାଇନ୍ ଇନ୍ ଆବଶ୍ୟକ
ଏହି ନେଟୱାର୍କ ଏହାର ୱେବ୍ ପୃଷ୍ଠାରେ ସାଇନ୍ ଇନ୍ କରିବାକୁ କହୁଛି। ସାଇନ୍ ଇନ୍ କରି ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ।
ଇଣ୍ଟରନେଟ୍ ବିନା ନେଟୱାର୍କ
ଏହି ନେଟୱାର୍କ ଇଣ୍ଟରନେଟ୍ ଆକ୍ସେସ୍ ଦେଉନଥିବା ପରି ଲାଗୁଛି। ଅନ୍ୟ ଏକ ନେଟୱାର୍କ ଚେଷ୍ଟା କରନ୍ତୁ।
FuzeVPN ଉତ୍ତର ଦେଉନାହିଁ
ଏହି ନେଟୱାର୍କରୁ FuzeVPN ଉତ୍ତର ଦେଉନାହିଁ। ପରେ ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ କିମ୍ବା ଅନ୍ୟ ନେଟୱାର୍କ ବ୍ୟବହାର କରନ୍ତୁ।
ଏହି ନେଟୱାର୍କରୁ FuzeVPN ଉତ୍ତର ଦେଉନାହିଁ। ତଥାପି ସଂଯୋଗ କରିବାକୁ ସ୍ୱୟଂଚାଳିତ କିମ୍ବା Stealth ପ୍ରୋଟୋକଲ୍ ବାଛନ୍ତୁ।
Stealth ପ୍ରସ୍ତୁତ ନାହିଁ
ଏହି ଡିଭାଇସରେ ବୈଧ Stealth ସୂଚନା ନାହିଁ। FuzeVPN ଉପଲବ୍ଧ ଥିବାବେଳେ ଥରେ ସଂଯୋଗ କରନ୍ତୁ, କିମ୍ବା ସ୍ୱୟଂଚାଳିତ ବାଛନ୍ତୁ।
Stealth ଉପଲବ୍ଧ ନାହିଁ
ଏହି ଡିଭାଇସରେ Stealth ଆରମ୍ଭ ହୋଇପାରୁନାହିଁ। ସ୍ୱୟଂଚାଳିତ କିମ୍ବା WireGuard ବାଛନ୍ତୁ।
Stealth ଉତ୍ତର ଦେଲା ନାହିଁ
ଟନେଲ୍ Stealth ମାଧ୍ୟମରେ ଉତ୍ତର ଦେଲା ନାହିଁ। ପରେ ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ କିମ୍ବା ଅନ୍ୟ ସ୍ଥାନ ବାଛନ୍ତୁ।
କୌଣସି ସଞ୍ଚିତ ସଂଯୋଗ ନାହିଁ
FuzeVPN ପର୍ଯ୍ୟନ୍ତ ପହଞ୍ଚି ହେଉନାହିଁ ଏବଂ କୌଣସି ସଞ୍ଚିତ ସଂଯୋଗ ଏହି ସ୍ଥାନ ସହ ମେଳ ଖାଉନାହିଁ। ପରେ ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ।
Stealth ବର୍ତ୍ତମାନ ବ୍ୟବହାର କରିହେବ ନାହିଁ। FuzeVPN ସ୍ୱୟଂଚାଳିତ ମୋଡରେ ସଂଯୋଗ କରେ।
Stealth ପାଇଁ ଅପଡେଟ୍ ଆବଶ୍ୟକ
Stealth ପାଇଁ FuzeVPN ର ନୂଆ ସଂସ୍କରଣ ଦରକାର। Google Play ରୁ ଆପ୍ ଅପଡେଟ୍ କରନ୍ତୁ।
ଇଣ୍ଟରନେଟ୍ ସଂଯୋଗ ନାହିଁ। Wi-Fi କିମ୍ବା ମୋବାଇଲ୍ ଡାଟା ଯାଞ୍ଚ କରି ପୁଣି ଚେଷ୍ଟା କରନ୍ତୁ।''',
'ta': '''இணைய இணைப்பு இல்லை
Wi-Fi அல்லது மொபைல் டேட்டாவைச் சரிபார்த்து மீண்டும் முயற்சிக்கவும்.
நெட்வொர்க்கில் உள்நுழைவு தேவை
இந்த நெட்வொர்க் அதன் இணையப் பக்கத்தில் உள்நுழையச் சொல்கிறது. உள்நுழைந்து மீண்டும் முயற்சிக்கவும்.
இணையம் இல்லாத நெட்வொர்க்
இந்த நெட்வொர்க் இணைய அணுகலை வழங்கவில்லை போல் தெரிகிறது. வேறொரு நெட்வொர்க்கை முயற்சிக்கவும்.
FuzeVPN பதிலளிக்கவில்லை
இந்த நெட்வொர்க்கிலிருந்து FuzeVPN பதிலளிக்கவில்லை. பிறகு மீண்டும் முயற்சிக்கவும் அல்லது வேறொரு நெட்வொர்க்கைப் பயன்படுத்தவும்.
இந்த நெட்வொர்க்கிலிருந்து FuzeVPN பதிலளிக்கவில்லை. எப்படியும் இணைக்க, தானியங்கி அல்லது Stealth நெறிமுறையைத் தேர்ந்தெடுக்கவும்.
Stealth தயாராக இல்லை
இந்தச் சாதனத்தில் சரியான Stealth விவரங்கள் இல்லை. FuzeVPN கிடைக்கும்போது ஒருமுறை இணைக்கவும், அல்லது தானியங்கியைத் தேர்ந்தெடுக்கவும்.
Stealth கிடைக்கவில்லை
இந்தச் சாதனத்தில் Stealth தொடங்க முடியவில்லை. தானியங்கி அல்லது WireGuard-ஐத் தேர்ந்தெடுக்கவும்.
Stealth பதிலளிக்கவில்லை
Stealth வழியாக டனல் பதிலளிக்கவில்லை. பிறகு மீண்டும் முயற்சிக்கவும் அல்லது வேறொரு இருப்பிடத்தைத் தேர்ந்தெடுக்கவும்.
சேமித்த இணைப்பு இல்லை
FuzeVPN-ஐ அணுக முடியவில்லை, மேலும் சேமித்த எந்த இணைப்பும் இந்த இருப்பிடத்துடன் பொருந்தவில்லை. பிறகு மீண்டும் முயற்சிக்கவும்.
Stealth-ஐ இப்போது பயன்படுத்த முடியாது. FuzeVPN தானியங்கி முறையில் இணைக்கிறது.
Stealth-க்குப் புதுப்பிப்பு தேவை
Stealth-க்கு FuzeVPN-இன் புதிய பதிப்பு தேவை. Google Play-இல் ஆப்ஸைப் புதுப்பிக்கவும்.
இணைய இணைப்பு இல்லை. Wi-Fi அல்லது மொபைல் டேட்டாவைச் சரிபார்த்து மீண்டும் முயற்சிக்கவும்.''',
'te': '''ఇంటర్నెట్ కనెక్షన్ లేదు
Wi-Fi లేదా మొబైల్ డేటాను తనిఖీ చేసి, మళ్లీ ప్రయత్నించండి.
నెట్‌వర్క్‌కు సైన్ ఇన్ అవసరం
ఈ నెట్‌వర్క్ దాని వెబ్ పేజీలో సైన్ ఇన్ చేయమని అడుగుతోంది. సైన్ ఇన్ చేసి, మళ్లీ ప్రయత్నించండి.
ఇంటర్నెట్ లేని నెట్‌వర్క్
ఈ నెట్‌వర్క్ ఇంటర్నెట్ యాక్సెస్ ఇవ్వడం లేదనిపిస్తోంది. మరో నెట్‌వర్క్‌ను ప్రయత్నించండి.
FuzeVPN స్పందించడం లేదు
ఈ నెట్‌వర్క్ నుండి FuzeVPN స్పందించడం లేదు. తర్వాత మళ్లీ ప్రయత్నించండి లేదా మరో నెట్‌వర్క్‌ను ఉపయోగించండి.
ఈ నెట్‌వర్క్ నుండి FuzeVPN స్పందించడం లేదు. అయినా కనెక్ట్ కావడానికి స్వయంచాలక లేదా Stealth ప్రోటోకాల్‌ను ఎంచుకోండి.
Stealth సిద్ధంగా లేదు
ఈ పరికరంలో చెల్లుబాటయ్యే Stealth వివరాలు లేవు. FuzeVPN అందుబాటులో ఉన్నప్పుడు ఒకసారి కనెక్ట్ చేయండి, లేదా స్వయంచాలకను ఎంచుకోండి.
Stealth అందుబాటులో లేదు
ఈ పరికరంలో Stealth ప్రారంభం కాదు. స్వయంచాలక లేదా WireGuard ఎంచుకోండి.
Stealth స్పందించలేదు
టన్నెల్ Stealth ద్వారా స్పందించలేదు. తర్వాత మళ్లీ ప్రయత్నించండి లేదా మరో లొకేషన్ ఎంచుకోండి.
సేవ్ చేసిన కనెక్షన్ లేదు
FuzeVPN అందుబాటులో లేదు, ఈ లొకేషన్‌కు సరిపోయే సేవ్ చేసిన కనెక్షన్ ఏదీ లేదు. తర్వాత మళ్లీ ప్రయత్నించండి.
Stealthను ప్రస్తుతం ఉపయోగించలేరు. FuzeVPN స్వయంచాలక మోడ్‌లో కనెక్ట్ అవుతుంది.
Stealth కోసం అప్‌డేట్ అవసరం
Stealth కోసం FuzeVPN కొత్త వెర్షన్ అవసరం. Google Play నుండి యాప్‌ను అప్‌డేట్ చేయండి.
ఇంటర్నెట్ కనెక్షన్ లేదు. Wi-Fi లేదా మొబైల్ డేటాను తనిఖీ చేసి, మళ్లీ ప్రయత్నించండి.''',
'kn': '''ಇಂಟರ್ನೆಟ್ ಸಂಪರ್ಕವಿಲ್ಲ
Wi-Fi ಅಥವಾ ಮೊಬೈಲ್ ಡೇಟಾವನ್ನು ಪರಿಶೀಲಿಸಿ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ.
ನೆಟ್‌ವರ್ಕ್‌ಗೆ ಸೈನ್ ಇನ್ ಅಗತ್ಯವಿದೆ
ಈ ನೆಟ್‌ವರ್ಕ್ ತನ್ನ ವೆಬ್ ಪುಟದಲ್ಲಿ ಸೈನ್ ಇನ್ ಮಾಡಲು ಕೇಳುತ್ತಿದೆ. ಸೈನ್ ಇನ್ ಮಾಡಿ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ.
ಇಂಟರ್ನೆಟ್ ಇಲ್ಲದ ನೆಟ್‌ವರ್ಕ್
ಈ ನೆಟ್‌ವರ್ಕ್ ಇಂಟರ್ನೆಟ್ ಪ್ರವೇಶ ನೀಡುತ್ತಿಲ್ಲವೆಂದು ತೋರುತ್ತದೆ. ಬೇರೆ ನೆಟ್‌ವರ್ಕ್ ಪ್ರಯತ್ನಿಸಿ.
FuzeVPN ಪ್ರತಿಕ್ರಿಯಿಸುತ್ತಿಲ್ಲ
ಈ ನೆಟ್‌ವರ್ಕ್‌ನಿಂದ FuzeVPN ಪ್ರತಿಕ್ರಿಯಿಸುತ್ತಿಲ್ಲ. ನಂತರ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ ಅಥವಾ ಬೇರೆ ನೆಟ್‌ವರ್ಕ್ ಬಳಸಿ.
ಈ ನೆಟ್‌ವರ್ಕ್‌ನಿಂದ FuzeVPN ಪ್ರತಿಕ್ರಿಯಿಸುತ್ತಿಲ್ಲ. ಆದರೂ ಸಂಪರ್ಕಿಸಲು ಸ್ವಯಂಚಾಲಿತ ಅಥವಾ Stealth ಪ್ರೋಟೋಕಾಲ್ ಆಯ್ಕೆಮಾಡಿ.
Stealth ಸಿದ್ಧವಾಗಿಲ್ಲ
ಈ ಸಾಧನದಲ್ಲಿ ಮಾನ್ಯ Stealth ವಿವರಗಳಿಲ್ಲ. FuzeVPN ಲಭ್ಯವಿರುವಾಗ ಒಮ್ಮೆ ಸಂಪರ್ಕಿಸಿ, ಅಥವಾ ಸ್ವಯಂಚಾಲಿತ ಆಯ್ಕೆಮಾಡಿ.
Stealth ಲಭ್ಯವಿಲ್ಲ
ಈ ಸಾಧನದಲ್ಲಿ Stealth ಪ್ರಾರಂಭವಾಗುವುದಿಲ್ಲ. ಸ್ವಯಂಚಾಲಿತ ಅಥವಾ WireGuard ಆಯ್ಕೆಮಾಡಿ.
Stealth ಪ್ರತಿಕ್ರಿಯಿಸಲಿಲ್ಲ
ಟನಲ್ Stealth ಮೂಲಕ ಪ್ರತಿಕ್ರಿಯಿಸಲಿಲ್ಲ. ನಂತರ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ ಅಥವಾ ಬೇರೆ ಸ್ಥಳ ಆಯ್ಕೆಮಾಡಿ.
ಉಳಿಸಿದ ಸಂಪರ್ಕವಿಲ್ಲ
FuzeVPN ತಲುಪಲಾಗುತ್ತಿಲ್ಲ ಮತ್ತು ಯಾವುದೇ ಉಳಿಸಿದ ಸಂಪರ್ಕ ಈ ಸ್ಥಳಕ್ಕೆ ಹೊಂದುತ್ತಿಲ್ಲ. ನಂತರ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ.
Stealth ಅನ್ನು ಈಗ ಬಳಸಲಾಗುವುದಿಲ್ಲ. FuzeVPN ಸ್ವಯಂಚಾಲಿತ ಮೋಡ್‌ನಲ್ಲಿ ಸಂಪರ್ಕಿಸುತ್ತದೆ.
Stealth ಗೆ ಅಪ್‌ಡೇಟ್ ಅಗತ್ಯವಿದೆ
Stealth ಗೆ FuzeVPN ನ ಹೊಸ ಆವೃತ್ತಿ ಬೇಕು. Google Play ನಿಂದ ಆ್ಯಪ್ ಅಪ್‌ಡೇಟ್ ಮಾಡಿ.
ಇಂಟರ್ನೆಟ್ ಸಂಪರ್ಕವಿಲ್ಲ. Wi-Fi ಅಥವಾ ಮೊಬೈಲ್ ಡೇಟಾವನ್ನು ಪರಿಶೀಲಿಸಿ ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ.''',
'ml': '''ഇന്റർനെറ്റ് കണക്ഷനില്ല
Wi-Fi അല്ലെങ്കിൽ മൊബൈൽ ഡാറ്റ പരിശോധിച്ച് വീണ്ടും ശ്രമിക്കുക.
നെറ്റ്‌വർക്കിൽ സൈൻ ഇൻ ചെയ്യണം
ഈ നെറ്റ്‌വർക്ക് അതിന്റെ വെബ് പേജിൽ സൈൻ ഇൻ ചെയ്യാൻ ആവശ്യപ്പെടുന്നു. സൈൻ ഇൻ ചെയ്ത് വീണ്ടും ശ്രമിക്കുക.
ഇന്റർനെറ്റില്ലാത്ത നെറ്റ്‌വർക്ക്
ഈ നെറ്റ്‌വർക്ക് ഇന്റർനെറ്റ് ആക്‌സസ് നൽകുന്നില്ലെന്ന് തോന്നുന്നു. മറ്റൊരു നെറ്റ്‌വർക്ക് പരീക്ഷിക്കുക.
FuzeVPN പ്രതികരിക്കുന്നില്ല
ഈ നെറ്റ്‌വർക്കിൽ നിന്ന് FuzeVPN പ്രതികരിക്കുന്നില്ല. പിന്നീട് വീണ്ടും ശ്രമിക്കുക അല്ലെങ്കിൽ മറ്റൊരു നെറ്റ്‌വർക്ക് ഉപയോഗിക്കുക.
ഈ നെറ്റ്‌വർക്കിൽ നിന്ന് FuzeVPN പ്രതികരിക്കുന്നില്ല. എന്നിട്ടും കണക്റ്റ് ചെയ്യാൻ സ്വയമേവ അല്ലെങ്കിൽ Stealth പ്രോട്ടോക്കോൾ തിരഞ്ഞെടുക്കുക.
Stealth തയ്യാറല്ല
ഈ ഉപകരണത്തിൽ സാധുവായ Stealth വിവരങ്ങളില്ല. FuzeVPN ലഭ്യമായിരിക്കുമ്പോൾ ഒരിക്കൽ കണക്റ്റ് ചെയ്യുക, അല്ലെങ്കിൽ സ്വയമേവ തിരഞ്ഞെടുക്കുക.
Stealth ലഭ്യമല്ല
ഈ ഉപകരണത്തിൽ Stealth ആരംഭിക്കാനാകില്ല. സ്വയമേവ അല്ലെങ്കിൽ WireGuard തിരഞ്ഞെടുക്കുക.
Stealth പ്രതികരിച്ചില്ല
Stealth വഴി ടണൽ പ്രതികരിച്ചില്ല. പിന്നീട് വീണ്ടും ശ്രമിക്കുക അല്ലെങ്കിൽ മറ്റൊരു ലൊക്കേഷൻ തിരഞ്ഞെടുക്കുക.
സംരക്ഷിച്ച കണക്ഷനില്ല
FuzeVPN-ൽ എത്താനാകുന്നില്ല, ഈ ലൊക്കേഷനുമായി പൊരുത്തപ്പെടുന്ന സംരക്ഷിച്ച കണക്ഷനുമില്ല. പിന്നീട് വീണ്ടും ശ്രമിക്കുക.
Stealth ഇപ്പോൾ ഉപയോഗിക്കാനാകില്ല. FuzeVPN സ്വയമേവ മോഡിൽ കണക്റ്റ് ചെയ്യുന്നു.
Stealth-ന് അപ്ഡേറ്റ് ആവശ്യമാണ്
Stealth-ന് FuzeVPN-ന്റെ പുതിയ പതിപ്പ് വേണം. Google Play-ൽ നിന്ന് ആപ്പ് അപ്ഡേറ്റ് ചെയ്യുക.
ഇന്റർനെറ്റ് കണക്ഷനില്ല. Wi-Fi അല്ലെങ്കിൽ മൊബൈൽ ഡാറ്റ പരിശോധിച്ച് വീണ്ടും ശ്രമിക്കുക.''',
'si': '''අන්තර්ජාල සම්බන්ධතාවක් නැත
Wi-Fi හෝ ජංගම දත්ත පරීක්ෂා කර නැවත උත්සාහ කරන්න.
ජාලයට පුරනය වීම අවශ්‍යයි
මෙම ජාලය එහි වෙබ් පිටුවේ පුරනය වන ලෙස ඉල්ලයි. පුරනය වී නැවත උත්සාහ කරන්න.
අන්තර්ජාලය නැති ජාලය
මෙම ජාලය අන්තර්ජාල ප්‍රවේශය ලබා නොදෙන බව පෙනේ. වෙනත් ජාලයක් උත්සාහ කරන්න.
FuzeVPN ප්‍රතිචාර නොදක්වයි
මෙම ජාලයෙන් FuzeVPN ප්‍රතිචාර නොදක්වයි. පසුව නැවත උත්සාහ කරන්න හෝ වෙනත් ජාලයක් භාවිත කරන්න.
මෙම ජාලයෙන් FuzeVPN ප්‍රතිචාර නොදක්වයි. කෙසේ වෙතත් සම්බන්ධ වීමට ස්වයංක්‍රීය හෝ Stealth ප්‍රොටෝකෝලය තෝරන්න.
Stealth සූදානම් නැත
මෙම උපාංගයේ වලංගු Stealth විස්තර නැත. FuzeVPN ලබා ගත හැකි විට එක් වරක් සම්බන්ධ වන්න, නැතහොත් ස්වයංක්‍රීය තෝරන්න.
Stealth ලබා ගත නොහැක
මෙම උපාංගයේ Stealth ආරම්භ කළ නොහැක. ස්වයංක්‍රීය හෝ WireGuard තෝරන්න.
Stealth ප්‍රතිචාර දැක්වූයේ නැත
Stealth හරහා උමග ප්‍රතිචාර දැක්වූයේ නැත. පසුව නැවත උත්සාහ කරන්න හෝ වෙනත් ස්ථානයක් තෝරන්න.
සුරැකි සම්බන්ධතාවක් නැත
FuzeVPN වෙත ළඟා විය නොහැකි අතර කිසිදු සුරැකි සම්බන්ධතාවක් මෙම ස්ථානයට නොගැළපේ. පසුව නැවත උත්සාහ කරන්න.
Stealth දැන් භාවිත කළ නොහැක. FuzeVPN ස්වයංක්‍රීය ප්‍රකාරයෙන් සම්බන්ධ වේ.
Stealth සඳහා යාවත්කාලීනයක් අවශ්‍යයි
Stealth සඳහා FuzeVPN හි නව අනුවාදයක් අවශ්‍යයි. Google Play වෙතින් යෙදුම යාවත්කාලීන කරන්න.
අන්තර්ජාල සම්බන්ධතාවක් නැත. Wi-Fi හෝ ජංගම දත්ත පරීක්ෂා කර නැවත උත්සාහ කරන්න.''',
'th': '''ไม่มีการเชื่อมต่ออินเทอร์เน็ต
ตรวจสอบ Wi-Fi หรือข้อมูลมือถือ แล้วลองอีกครั้ง
ต้องลงชื่อเข้าใช้เครือข่าย
เครือข่ายนี้ขอให้คุณลงชื่อเข้าใช้ในหน้าเว็บของเครือข่าย ลงชื่อเข้าใช้แล้วลองอีกครั้ง
เครือข่ายที่ไม่มีอินเทอร์เน็ต
ดูเหมือนว่าเครือข่ายนี้ไม่ให้การเข้าถึงอินเทอร์เน็ต ลองใช้เครือข่ายอื่น
FuzeVPN ไม่ตอบสนอง
FuzeVPN ไม่ตอบสนองจากเครือข่ายนี้ ลองอีกครั้งภายหลังหรือใช้เครือข่ายอื่น
FuzeVPN ไม่ตอบสนองจากเครือข่ายนี้ เลือกโปรโตคอลอัตโนมัติหรือ Stealth เพื่อเชื่อมต่อต่อไป
Stealth ยังไม่พร้อม
อุปกรณ์นี้ไม่มีข้อมูล Stealth ที่ใช้ได้ เชื่อมต่อหนึ่งครั้งขณะที่เข้าถึง FuzeVPN ได้ หรือเลือกอัตโนมัติ
Stealth ไม่พร้อมใช้งาน
Stealth เริ่มทำงานบนอุปกรณ์นี้ไม่ได้ เลือกอัตโนมัติหรือ WireGuard
Stealth ไม่ตอบสนอง
อุโมงค์ไม่ตอบสนองผ่าน Stealth ลองอีกครั้งภายหลังหรือเลือกตำแหน่งอื่น
ไม่มีการเชื่อมต่อที่บันทึกไว้
เข้าถึง FuzeVPN ไม่ได้และไม่มีการเชื่อมต่อที่บันทึกไว้ที่ตรงกับตำแหน่งนี้ ลองอีกครั้งภายหลัง
ใช้ Stealth ไม่ได้ในขณะนี้ FuzeVPN จะเชื่อมต่อแบบอัตโนมัติ
ต้องอัปเดตเพื่อใช้ Stealth
Stealth ต้องใช้ FuzeVPN เวอร์ชันใหม่กว่า อัปเดตแอปจาก Google Play
ไม่มีการเชื่อมต่ออินเทอร์เน็ต ตรวจสอบ Wi-Fi หรือข้อมูลมือถือ แล้วลองอีกครั้ง''',
'lo': '''ບໍ່ມີການເຊື່ອມຕໍ່ອິນເຕີເນັດ
ກະລຸນາກວດສອບ Wi-Fi ຫຼື ຂໍ້ມູນມືຖື ແລ້ວລອງໃໝ່.
ຕ້ອງເຂົ້າສູ່ລະບົບເຄືອຂ່າຍ
ເຄືອຂ່າຍນີ້ຂໍໃຫ້ເຂົ້າສູ່ລະບົບໃນໜ້າເວັບຂອງມັນ. ເຂົ້າສູ່ລະບົບ ແລ້ວລອງໃໝ່.
ເຄືອຂ່າຍທີ່ບໍ່ມີອິນເຕີເນັດ
ເບິ່ງຄືວ່າເຄືອຂ່າຍນີ້ບໍ່ໃຫ້ການເຂົ້າເຖິງອິນເຕີເນັດ. ລອງໃຊ້ເຄືອຂ່າຍອື່ນ.
FuzeVPN ບໍ່ຕອບສະໜອງ
FuzeVPN ບໍ່ຕອບສະໜອງຈາກເຄືອຂ່າຍນີ້. ລອງໃໝ່ພາຍຫຼັງ ຫຼື ໃຊ້ເຄືອຂ່າຍອື່ນ.
FuzeVPN ບໍ່ຕອບສະໜອງຈາກເຄືອຂ່າຍນີ້. ເລືອກໂປຣໂຕຄອນອັດຕະໂນມັດ ຫຼື Stealth ເພື່ອເຊື່ອມຕໍ່ຢູ່ດີ.
Stealth ຍັງບໍ່ພ້ອມ
ອຸປະກອນນີ້ບໍ່ມີຂໍ້ມູນ Stealth ທີ່ໃຊ້ໄດ້. ເຊື່ອມຕໍ່ໜຶ່ງເທື່ອໃນຂະນະທີ່ເຂົ້າເຖິງ FuzeVPN ໄດ້ ຫຼື ເລືອກອັດຕະໂນມັດ.
Stealth ບໍ່ພ້ອມໃຊ້ງານ
Stealth ບໍ່ສາມາດເລີ່ມໃນອຸປະກອນນີ້ໄດ້. ເລືອກອັດຕະໂນມັດ ຫຼື WireGuard.
Stealth ບໍ່ຕອບສະໜອງ
ອຸໂມງບໍ່ຕອບສະໜອງຜ່ານ Stealth. ລອງໃໝ່ພາຍຫຼັງ ຫຼື ເລືອກສະຖານທີ່ອື່ນ.
ບໍ່ມີການເຊື່ອມຕໍ່ທີ່ບັນທຶກໄວ້
ເຂົ້າເຖິງ FuzeVPN ບໍ່ໄດ້ ແລະ ບໍ່ມີການເຊື່ອມຕໍ່ທີ່ບັນທຶກໄວ້ທີ່ກົງກັບສະຖານທີ່ນີ້. ລອງໃໝ່ພາຍຫຼັງ.
ໃຊ້ Stealth ບໍ່ໄດ້ໃນຕອນນີ້. FuzeVPN ເຊື່ອມຕໍ່ແບບອັດຕະໂນມັດ.
ຕ້ອງອັບເດດເພື່ອໃຊ້ Stealth
Stealth ຕ້ອງໃຊ້ FuzeVPN ເວີຊັນໃໝ່ກວ່າ. ອັບເດດແອັບຈາກ Google Play.
ບໍ່ມີການເຊື່ອມຕໍ່ອິນເຕີເນັດ. ກະລຸນາກວດສອບ Wi-Fi ຫຼື ຂໍ້ມູນມືຖື ແລ້ວລອງໃໝ່.''',
'km': '''គ្មានការតភ្ជាប់អ៊ីនធឺណិត
សូមពិនិត្យ Wi-Fi ឬទិន្នន័យទូរសព្ទ ហើយព្យាយាមម្តងទៀត។
ត្រូវចូលបណ្ដាញ
បណ្ដាញនេះស្នើឱ្យអ្នកចូលនៅលើទំព័របណ្ដាញរបស់វា។ សូមចូល ហើយព្យាយាមម្តងទៀត។
បណ្ដាញគ្មានអ៊ីនធឺណិត
បណ្ដាញនេះហាក់ដូចជាមិនផ្ដល់ការចូលប្រើអ៊ីនធឺណិតទេ។ សូមសាកល្បងបណ្ដាញផ្សេង។
FuzeVPN មិនឆ្លើយតប
FuzeVPN មិនឆ្លើយតបពីបណ្ដាញនេះទេ។ សូមព្យាយាមម្តងទៀតពេលក្រោយ ឬប្រើបណ្ដាញផ្សេង។
FuzeVPN មិនឆ្លើយតបពីបណ្ដាញនេះទេ។ សូមជ្រើសរើសប្រូតូកូលស្វ័យប្រវត្តិ ឬ Stealth ដើម្បីតភ្ជាប់ដដែល។
Stealth មិនទាន់រួចរាល់
ឧបករណ៍នេះគ្មានព័ត៌មាន Stealth ដែលមានសុពលភាពទេ។ សូមតភ្ជាប់ម្តងនៅពេល FuzeVPN អាចចូលដល់បាន ឬជ្រើសរើសស្វ័យប្រវត្តិ។
Stealth មិនអាចប្រើបាន
Stealth មិនអាចចាប់ផ្ដើមនៅលើឧបករណ៍នេះបានទេ។ សូមជ្រើសរើសស្វ័យប្រវត្តិ ឬ WireGuard។
Stealth មិនបានឆ្លើយតប
ផ្លូវរូងមិនបានឆ្លើយតបតាមរយៈ Stealth ទេ។ សូមព្យាយាមម្តងទៀតពេលក្រោយ ឬជ្រើសរើសទីតាំងផ្សេង។
គ្មានការតភ្ជាប់ដែលបានរក្សាទុក
មិនអាចចូលដល់ FuzeVPN ហើយគ្មានការតភ្ជាប់ដែលបានរក្សាទុកណាមួយត្រូវនឹងទីតាំងនេះទេ។ សូមព្យាយាមម្តងទៀតពេលក្រោយ។
មិនអាចប្រើ Stealth បានទេឥឡូវនេះ។ FuzeVPN តភ្ជាប់ក្នុងរបៀបស្វ័យប្រវត្តិ។
Stealth ត្រូវការការអាប់ដេត
Stealth ត្រូវការកំណែថ្មីជាងរបស់ FuzeVPN។ សូមអាប់ដេតកម្មវិធីពី Google Play។
គ្មានការតភ្ជាប់អ៊ីនធឺណិត។ សូមពិនិត្យ Wi-Fi ឬទិន្នន័យទូរសព្ទ ហើយព្យាយាមម្តងទៀត។''',
'my': '''အင်တာနက် ချိတ်ဆက်မှု မရှိပါ
Wi-Fi သို့မဟုတ် မိုဘိုင်းဒေတာကို စစ်ဆေးပြီး ထပ်ကြိုးစားပါ။
ကွန်ရက်သို့ ဝင်ရောက်ရန် လိုအပ်သည်
ဤကွန်ရက်က ၎င်း၏ ဝဘ်စာမျက်နှာတွင် ဝင်ရောက်ရန် တောင်းဆိုနေသည်။ ဝင်ရောက်ပြီး ထပ်ကြိုးစားပါ။
အင်တာနက်မရှိသော ကွန်ရက်
ဤကွန်ရက်သည် အင်တာနက်ကို အသုံးပြုခွင့် မပေးပုံရသည်။ အခြားကွန်ရက်ကို စမ်းကြည့်ပါ။
FuzeVPN တုံ့ပြန်မှု မရှိပါ
ဤကွန်ရက်မှ FuzeVPN တုံ့ပြန်မှု မရှိပါ။ နောက်မှ ထပ်ကြိုးစားပါ သို့မဟုတ် အခြားကွန်ရက်ကို သုံးပါ။
ဤကွန်ရက်မှ FuzeVPN တုံ့ပြန်မှု မရှိပါ။ မည်သို့ပင်ဖြစ်စေ ချိတ်ဆက်ရန် အလိုအလျောက် သို့မဟုတ် Stealth ပရိုတိုကောကို ရွေးပါ။
Stealth အဆင်သင့် မဖြစ်သေးပါ
ဤစက်တွင် တရားဝင် Stealth အချက်အလက် မရှိပါ။ FuzeVPN ရောက်ရှိနိုင်စဉ် တစ်ကြိမ် ချိတ်ဆက်ပါ သို့မဟုတ် အလိုအလျောက်ကို ရွေးပါ။
Stealth မရနိုင်ပါ
ဤစက်ပေါ်တွင် Stealth စတင်၍ မရပါ။ အလိုအလျောက် သို့မဟုတ် WireGuard ကို ရွေးပါ။
Stealth တုံ့ပြန်မှု မရှိခဲ့ပါ
Stealth မှတစ်ဆင့် ဥမင်လိုဏ်ခေါင်း တုံ့ပြန်မှု မရှိခဲ့ပါ။ နောက်မှ ထပ်ကြိုးစားပါ သို့မဟုတ် အခြားတည်နေရာကို ရွေးပါ။
သိမ်းထားသော ချိတ်ဆက်မှု မရှိပါ
FuzeVPN ကို ဆက်သွယ်၍ မရပါ၊ ဤတည်နေရာနှင့် ကိုက်ညီသော သိမ်းထားသည့် ချိတ်ဆက်မှုလည်း မရှိပါ။ နောက်မှ ထပ်ကြိုးစားပါ။
Stealth ကို ယခု အသုံးပြု၍ မရပါ။ FuzeVPN သည် အလိုအလျောက် မုဒ်ဖြင့် ချိတ်ဆက်သည်။
Stealth အတွက် အပ်ဒိတ် လိုအပ်သည်
Stealth အတွက် FuzeVPN ဗားရှင်းအသစ် လိုအပ်သည်။ Google Play မှ အက်ပ်ကို အပ်ဒိတ်လုပ်ပါ။
အင်တာနက် ချိတ်ဆက်မှု မရှိပါ။ Wi-Fi သို့မဟုတ် မိုဘိုင်းဒေတာကို စစ်ဆေးပြီး ထပ်ကြိုးစားပါ။''',
'vi': '''Không có kết nối Internet
Hãy kiểm tra Wi-Fi hoặc dữ liệu di động rồi thử lại.
Cần đăng nhập vào mạng
Mạng này yêu cầu bạn đăng nhập trên trang web của mạng. Hãy đăng nhập rồi thử lại.
Mạng không có Internet
Mạng này dường như không cho phép truy cập Internet. Hãy thử mạng khác.
FuzeVPN không phản hồi
FuzeVPN không phản hồi từ mạng này. Hãy thử lại sau hoặc dùng mạng khác.
FuzeVPN không phản hồi từ mạng này. Hãy chọn giao thức Tự động hoặc Stealth để vẫn kết nối được.
Stealth chưa sẵn sàng
Thiết bị này không có thông tin Stealth hợp lệ. Hãy kết nối một lần khi FuzeVPN truy cập được, hoặc chọn Tự động.
Stealth không khả dụng
Stealth không thể khởi động trên thiết bị này. Hãy chọn Tự động hoặc WireGuard.
Stealth không phản hồi
Đường hầm không phản hồi qua Stealth. Hãy thử lại sau hoặc chọn vị trí khác.
Không có kết nối đã lưu
Không thể truy cập FuzeVPN và không có kết nối đã lưu nào khớp với vị trí này. Hãy thử lại sau.
Hiện không thể dùng Stealth. FuzeVPN kết nối ở chế độ Tự động.
Cần cập nhật để dùng Stealth
Stealth cần phiên bản FuzeVPN mới hơn. Hãy cập nhật ứng dụng từ Google Play.
Không có kết nối Internet. Hãy kiểm tra Wi-Fi hoặc dữ liệu di động rồi thử lại.''',
'id': '''Tidak ada koneksi internet
Periksa Wi-Fi atau data seluler, lalu coba lagi.
Perlu masuk ke jaringan
Jaringan ini meminta Anda masuk di halaman webnya. Masuk, lalu coba lagi.
Jaringan tanpa internet
Jaringan ini tampaknya tidak memberi akses internet. Coba jaringan lain.
FuzeVPN tidak merespons
FuzeVPN tidak merespons dari jaringan ini. Coba lagi nanti atau gunakan jaringan lain.
FuzeVPN tidak merespons dari jaringan ini. Pilih protokol Otomatis atau Stealth agar tetap dapat terhubung.
Stealth belum siap
Perangkat ini tidak memiliki data Stealth yang valid. Hubungkan sekali saat FuzeVPN dapat dijangkau, atau pilih Otomatis.
Stealth tidak tersedia
Stealth tidak dapat dimulai di perangkat ini. Pilih Otomatis atau WireGuard.
Stealth tidak merespons
Terowongan tidak merespons melalui Stealth. Coba lagi nanti atau pilih lokasi lain.
Tidak ada koneksi tersimpan
FuzeVPN tidak dapat dijangkau dan tidak ada koneksi tersimpan yang cocok dengan lokasi ini. Coba lagi nanti.
Stealth tidak dapat digunakan untuk saat ini. FuzeVPN terhubung dengan Otomatis.
Perlu pembaruan untuk Stealth
Stealth memerlukan versi FuzeVPN yang lebih baru. Perbarui aplikasi dari Google Play.
Tidak ada koneksi internet. Periksa Wi-Fi atau data seluler, lalu coba lagi.''',
'ms': '''Tiada sambungan Internet
Semak Wi-Fi atau data mudah alih, kemudian cuba lagi.
Log masuk ke rangkaian diperlukan
Rangkaian ini meminta anda log masuk di halaman webnya. Log masuk, kemudian cuba lagi.
Rangkaian tanpa Internet
Rangkaian ini nampaknya tidak memberi akses Internet. Cuba rangkaian lain.
FuzeVPN tidak bertindak balas
FuzeVPN tidak bertindak balas dari rangkaian ini. Cuba lagi nanti atau gunakan rangkaian lain.
FuzeVPN tidak bertindak balas dari rangkaian ini. Pilih protokol Automatik atau Stealth untuk menyambung juga.
Stealth belum sedia
Peranti ini tiada butiran Stealth yang sah. Sambung sekali semasa FuzeVPN boleh dicapai, atau pilih Automatik.
Stealth tidak tersedia
Stealth tidak dapat bermula pada peranti ini. Pilih Automatik atau WireGuard.
Stealth tidak bertindak balas
Terowong tidak bertindak balas melalui Stealth. Cuba lagi nanti atau pilih lokasi lain.
Tiada sambungan disimpan
FuzeVPN tidak dapat dicapai dan tiada sambungan disimpan yang sepadan dengan lokasi ini. Cuba lagi nanti.
Stealth tidak boleh digunakan buat masa ini. FuzeVPN menyambung dengan Automatik.
Kemas kini diperlukan untuk Stealth
Stealth memerlukan versi FuzeVPN yang lebih baharu. Kemas kini apl daripada Google Play.
Tiada sambungan Internet. Semak Wi-Fi atau data mudah alih, kemudian cuba lagi.''',
'fil': '''Walang koneksyon sa internet
Suriin ang Wi-Fi o mobile data, pagkatapos ay subukan muli.
Kailangang mag-sign in sa network
Hinihiling ng network na ito na mag-sign in ka sa web page nito. Mag-sign in, pagkatapos ay subukan muli.
Network na walang internet
Mukhang hindi nagbibigay ng access sa internet ang network na ito. Sumubok ng ibang network.
Hindi tumutugon ang FuzeVPN
Hindi tumutugon ang FuzeVPN mula sa network na ito. Subukan muli mamaya o gumamit ng ibang network.
Hindi tumutugon ang FuzeVPN mula sa network na ito. Piliin ang protocol na Awtomatiko o Stealth para makakonekta pa rin.
Hindi pa handa ang Stealth
Walang wastong detalye ng Stealth ang device na ito. Kumonekta nang isang beses habang naaabot ang FuzeVPN, o piliin ang Awtomatiko.
Hindi available ang Stealth
Hindi makapagsimula ang Stealth sa device na ito. Piliin ang Awtomatiko o WireGuard.
Hindi tumugon ang Stealth
Hindi tumugon ang tunnel sa pamamagitan ng Stealth. Subukan muli mamaya o pumili ng ibang lokasyon.
Walang naka-save na koneksyon
Hindi maabot ang FuzeVPN at walang naka-save na koneksyon na tugma sa lokasyong ito. Subukan muli mamaya.
Hindi magagamit ang Stealth sa ngayon. Kumokonekta ang FuzeVPN gamit ang Awtomatiko.
Kailangan ng update para sa Stealth
Kailangan ng Stealth ang mas bagong bersyon ng FuzeVPN. I-update ang app mula sa Google Play.
Walang koneksyon sa internet. Suriin ang Wi-Fi o mobile data, pagkatapos ay subukan muli.''',
'ja': '''インターネットに接続されていません
Wi-Fi またはモバイルデータを確認して、もう一度お試しください。
ネットワークへのログインが必要です
このネットワークでは Web ページでのログインが必要です。ログインしてから、もう一度お試しください。
インターネットに接続できないネットワーク
このネットワークはインターネットに接続できないようです。別のネットワークをお試しください。
FuzeVPN が応答しません
このネットワークから FuzeVPN が応答しません。しばらくしてからもう一度お試しいただくか、別のネットワークをご利用ください。
このネットワークから FuzeVPN が応答しません。接続するには、プロトコルで「自動」または Stealth を選択してください。
Stealth の準備ができていません
このデバイスには有効な Stealth 情報がありません。FuzeVPN に接続できるときに一度接続するか、「自動」を選択してください。
Stealth は利用できません
このデバイスでは Stealth を開始できません。「自動」または WireGuard を選択してください。
Stealth が応答しませんでした
Stealth 経由でトンネルが応答しませんでした。しばらくしてからもう一度お試しいただくか、別のロケーションを選択してください。
保存された接続がありません
FuzeVPN に接続できず、このロケーションに一致する保存済みの接続もありません。しばらくしてからもう一度お試しください。
現在 Stealth は使用できません。FuzeVPN は「自動」で接続します。
Stealth にはアップデートが必要です
Stealth には新しいバージョンの FuzeVPN が必要です。Google Play からアプリをアップデートしてください。
インターネットに接続されていません。Wi-Fi またはモバイルデータを確認して、もう一度お試しください。''',
'ko': '''인터넷에 연결되어 있지 않음
Wi-Fi 또는 모바일 데이터를 확인한 후 다시 시도하세요.
네트워크 로그인 필요
이 네트워크는 웹 페이지에서 로그인하도록 요구합니다. 로그인한 후 다시 시도하세요.
인터넷이 없는 네트워크
이 네트워크는 인터넷에 연결되지 않는 것 같습니다. 다른 네트워크를 사용해 보세요.
FuzeVPN 응답 없음
이 네트워크에서 FuzeVPN이 응답하지 않습니다. 나중에 다시 시도하거나 다른 네트워크를 사용하세요.
이 네트워크에서 FuzeVPN이 응답하지 않습니다. 그래도 연결하려면 자동 또는 Stealth 프로토콜을 선택하세요.
Stealth 준비 안 됨
이 기기에 유효한 Stealth 정보가 없습니다. FuzeVPN에 연결할 수 있을 때 한 번 연결하거나 자동을 선택하세요.
Stealth 사용 불가
이 기기에서 Stealth를 시작할 수 없습니다. 자동 또는 WireGuard를 선택하세요.
Stealth 응답 없음
Stealth를 통해 터널이 응답하지 않았습니다. 나중에 다시 시도하거나 다른 위치를 선택하세요.
저장된 연결 없음
FuzeVPN에 연결할 수 없으며 이 위치와 일치하는 저장된 연결도 없습니다. 나중에 다시 시도하세요.
지금은 Stealth를 사용할 수 없습니다. FuzeVPN이 자동으로 연결합니다.
Stealth 사용을 위해 업데이트 필요
Stealth를 사용하려면 최신 버전의 FuzeVPN이 필요합니다. Google Play에서 앱을 업데이트하세요.
인터넷에 연결되어 있지 않습니다. Wi-Fi 또는 모바일 데이터를 확인한 후 다시 시도하세요.''',
'zh-Hans': '''无互联网连接
请检查 Wi-Fi 或移动数据后重试。
需要登录网络
此网络要求您在其网页上登录。请登录后重试。
网络无法访问互联网
此网络似乎无法访问互联网。请尝试其他网络。
FuzeVPN 无响应
FuzeVPN 在此网络上无响应。请稍后重试或使用其他网络。
FuzeVPN 在此网络上无响应。请选择“自动”或 Stealth 协议以继续连接。
Stealth 尚未就绪
此设备没有有效的 Stealth 信息。请在可以访问 FuzeVPN 时连接一次，或选择“自动”。
Stealth 不可用
Stealth 无法在此设备上启动。请选择“自动”或 WireGuard。
Stealth 无响应
隧道通过 Stealth 无响应。请稍后重试或选择其他位置。
没有已保存的连接
无法访问 FuzeVPN，且没有与此位置匹配的已保存连接。请稍后重试。
目前无法使用 Stealth。FuzeVPN 将以“自动”方式连接。
Stealth 需要更新
Stealth 需要更新版本的 FuzeVPN。请从 Google Play 更新应用。
无互联网连接。请检查 Wi-Fi 或移动数据后重试。''',
'zh-Hant': '''沒有網際網路連線
請檢查 Wi-Fi 或行動數據後再試一次。
需要登入網路
此網路要求您在其網頁上登入。請登入後再試一次。
網路無法連上網際網路
此網路似乎無法連上網際網路。請改用其他網路。
FuzeVPN 沒有回應
FuzeVPN 在此網路上沒有回應。請稍後再試或改用其他網路。
FuzeVPN 在此網路上沒有回應。請選擇「自動」或 Stealth 通訊協定以繼續連線。
Stealth 尚未就緒
此裝置沒有有效的 Stealth 資訊。請在可連上 FuzeVPN 時連線一次，或選擇「自動」。
無法使用 Stealth
Stealth 無法在此裝置上啟動。請選擇「自動」或 WireGuard。
Stealth 沒有回應
通道透過 Stealth 沒有回應。請稍後再試或選擇其他位置。
沒有已儲存的連線
無法連上 FuzeVPN，且沒有符合此位置的已儲存連線。請稍後再試。
目前無法使用 Stealth。FuzeVPN 將以「自動」模式連線。
Stealth 需要更新
Stealth 需要較新版本的 FuzeVPN。請從 Google Play 更新應用程式。
沒有網際網路連線。請檢查 Wi-Fi 或行動數據後再試一次。''',
'sw': '''Hakuna muunganisho wa intaneti
Angalia Wi-Fi au data ya simu, kisha ujaribu tena.
Unahitaji kuingia kwenye mtandao
Mtandao huu unakuomba uingie kwenye ukurasa wake wa wavuti. Ingia, kisha ujaribu tena.
Mtandao usio na intaneti
Inaonekana mtandao huu hautoi ufikiaji wa intaneti. Jaribu mtandao mwingine.
FuzeVPN haijibu
FuzeVPN haijibu kutoka kwenye mtandao huu. Jaribu tena baadaye au tumia mtandao mwingine.
FuzeVPN haijibu kutoka kwenye mtandao huu. Chagua itifaki ya Kiotomatiki au Stealth ili uunganishe hata hivyo.
Stealth haiko tayari
Kifaa hiki hakina maelezo halali ya Stealth. Unganisha mara moja FuzeVPN inapofikika, au chagua Kiotomatiki.
Stealth haipatikani
Stealth haiwezi kuanza kwenye kifaa hiki. Chagua Kiotomatiki au WireGuard.
Stealth haikujibu
Handaki halikujibu kupitia Stealth. Jaribu tena baadaye au chagua eneo lingine.
Hakuna muunganisho uliohifadhiwa
FuzeVPN haifikiki na hakuna muunganisho uliohifadhiwa unaolingana na eneo hili. Jaribu tena baadaye.
Stealth haiwezi kutumika kwa sasa. FuzeVPN inaunganisha kwa Kiotomatiki.
Stealth inahitaji sasisho
Stealth inahitaji toleo jipya zaidi la FuzeVPN. Sasisha programu kutoka Google Play.
Hakuna muunganisho wa intaneti. Angalia Wi-Fi au data ya simu, kisha ujaribu tena.''',
'ha': '''Babu haɗin intanet
Ku duba Wi-Fi ko bayanan wayar hannu, sannan ku sake gwadawa.
Ana buƙatar shiga cibiyar sadarwa
Wannan cibiyar sadarwa tana neman ku shiga a shafinta na yanar gizo. Ku shiga, sannan ku sake gwadawa.
Cibiyar sadarwa ba tare da intanet ba
Da alama wannan cibiyar sadarwa ba ta ba da damar shiga intanet. Ku gwada wata cibiyar sadarwa.
FuzeVPN ba ta amsawa
FuzeVPN ba ta amsawa daga wannan cibiyar sadarwa. Ku sake gwadawa daga baya ko ku yi amfani da wata cibiyar sadarwa.
FuzeVPN ba ta amsawa daga wannan cibiyar sadarwa. Ku zaɓi yarjejeniyar Atomatik ko Stealth don haɗawa duk da haka.
Stealth bai shirya ba
Wannan na’ura ba ta da ingantattun bayanan Stealth. Ku haɗa sau ɗaya lokacin da ake iya isa FuzeVPN, ko ku zaɓi Atomatik.
Stealth ba ya samuwa
Stealth ba zai iya farawa a wannan na’urar ba. Ku zaɓi Atomatik ko WireGuard.
Stealth bai amsa ba
Rami bai amsa ta hanyar Stealth ba. Ku sake gwadawa daga baya ko ku zaɓi wani wuri.
Babu haɗin da aka adana
Ba a iya isa FuzeVPN kuma babu haɗin da aka adana da ya dace da wannan wuri. Ku sake gwadawa daga baya.
Ba za a iya amfani da Stealth yanzu ba. FuzeVPN tana haɗawa da Atomatik.
Stealth na buƙatar sabuntawa
Stealth na buƙatar sabon sigar FuzeVPN. Ku sabunta manhajar daga Google Play.
Babu haɗin intanet. Ku duba Wi-Fi ko bayanan wayar hannu, sannan ku sake gwadawa.''',
'yo': '''Kò sí àsopọ̀ Íńtánẹ́ẹ̀tì
Ẹ ṣàyẹ̀wò Wi-Fi tàbí dátà alágbèéká yín, lẹ́yìn náà ẹ tún gbìyànjú.
Ẹ gbọ́dọ̀ wọlé sí nẹ́tíwọ̀ọ̀kì
Nẹ́tíwọ̀ọ̀kì yìí ń béèrè pé kí ẹ wọlé lórí ojú-ìwé wẹ́ẹ̀bù rẹ̀. Ẹ wọlé, lẹ́yìn náà ẹ tún gbìyànjú.
Nẹ́tíwọ̀ọ̀kì láìsí Íńtánẹ́ẹ̀tì
Ó dàbí pé nẹ́tíwọ̀ọ̀kì yìí kò fúnni ní ààyè sí Íńtánẹ́ẹ̀tì. Ẹ gbìyànjú nẹ́tíwọ̀ọ̀kì míì.
FuzeVPN kò dáhùn
FuzeVPN kò dáhùn láti inú nẹ́tíwọ̀ọ̀kì yìí. Ẹ tún gbìyànjú nígbà míì tàbí ẹ lo nẹ́tíwọ̀ọ̀kì míì.
FuzeVPN kò dáhùn láti inú nẹ́tíwọ̀ọ̀kì yìí. Ẹ yan ìlànà Aládàáṣe tàbí Stealth láti sopọ̀ bákan náà.
Stealth kò tíì ṣetán
Ẹ̀rọ yìí kò ní àlàyé Stealth tó wúlò. Ẹ sopọ̀ lẹ́ẹ̀kan nígbà tí FuzeVPN bá ṣeé dé, tàbí ẹ yan Aládàáṣe.
Stealth kò sí
Stealth kò lè bẹ̀rẹ̀ lórí ẹ̀rọ yìí. Ẹ yan Aládàáṣe tàbí WireGuard.
Stealth kò dáhùn
Ọ̀nà àbẹ́lẹ̀ kò dáhùn nípasẹ̀ Stealth. Ẹ tún gbìyànjú nígbà míì tàbí ẹ yan ibòmíì.
Kò sí àsopọ̀ tí a fi pamọ́
A kò lè dé FuzeVPN, kò sì sí àsopọ̀ tí a fi pamọ́ tó bá ibí yìí mu. Ẹ tún gbìyànjú nígbà míì.
A kò lè lo Stealth báyìí. FuzeVPN ń sopọ̀ pẹ̀lú Aládàáṣe.
Stealth nílò àtúnṣe
Stealth nílò ẹ̀yà FuzeVPN tuntun. Ẹ ṣe àtúnṣe áàpù láti Google Play.
Kò sí àsopọ̀ Íńtánẹ́ẹ̀tì. Ẹ ṣàyẹ̀wò Wi-Fi tàbí dátà alágbèéká yín, lẹ́yìn náà ẹ tún gbìyànjú.''',
'ig': '''Enweghị njikọ ịntanetị
Lelee Wi-Fi ma ọ bụ data ekwentị, wee nwaa ọzọ.
Ọ dị mkpa ịbanye na netwọk
Netwọk a na-arịọ gị ka ị banye na ibe weebụ ya. Banye, wee nwaa ọzọ.
Netwọk na-enweghị ịntanetị
Ọ dị ka netwọk a anaghị enye ohere ịntanetị. Nwaa netwọk ọzọ.
FuzeVPN anaghị aza
FuzeVPN anaghị aza site na netwọk a. Nwaa ọzọ ma emechaa ma ọ bụ jiri netwọk ọzọ.
FuzeVPN anaghị aza site na netwọk a. Họrọ protocol Akpaaka ma ọ bụ Stealth ka i jikọọ n’agbanyeghị.
Stealth adịbeghị njikere
Ngwaọrụ a enweghị nkọwa Stealth ziri ezi. Jikọọ otu ugboro mgbe a ga-eru FuzeVPN, ma ọ bụ họrọ Akpaaka.
Stealth adịghị
Stealth enweghị ike ịmalite na ngwaọrụ a. Họrọ Akpaaka ma ọ bụ WireGuard.
Stealth azaghị
Ọwara ahụ azaghị site na Stealth. Nwaa ọzọ ma emechaa ma ọ bụ họrọ ọnọdụ ọzọ.
Enweghị njikọ echekwara
Enweghị ike iru FuzeVPN, ọ dịghịkwa njikọ echekwara dabara na ọnọdụ a. Nwaa ọzọ ma emechaa.
Enweghị ike iji Stealth ugbu a. FuzeVPN na-ejikọ na Akpaaka.
Stealth chọrọ mmelite
Stealth chọrọ ụdị FuzeVPN ọhụrụ karị. Melite ngwa ahụ site na Google Play.
Enweghị njikọ ịntanetị. Lelee Wi-Fi ma ọ bụ data ekwentị, wee nwaa ọzọ.''',
'rw': '''Nta huza ry’interineti
Mugenzure Wi-Fi cyangwa data ya telefoni, hanyuma mwongere mugerageze.
Birasaba kwinjira mu muyoboro
Uyu muyoboro urabasaba kwinjira ku rupapuro rwawo rwa interineti. Mwinjire, hanyuma mwongere mugerageze.
Umuyoboro udafite interineti
Bigaragara ko uyu muyoboro udatanga interineti. Mugerageze undi muyoboro.
FuzeVPN ntisubiza
FuzeVPN ntisubiza kuri uyu muyoboro. Mwongere mugerageze nyuma cyangwa mukoreshe undi muyoboro.
FuzeVPN ntisubiza kuri uyu muyoboro. Muhitemo porotokole Byikora cyangwa Stealth kugira ngo mwihuze uko byagenda kose.
Stealth ntiriteguye
Iki gikoresho nta makuru ya Stealth yemewe gifite. Mwihuze rimwe igihe FuzeVPN igerwaho, cyangwa muhitemo Byikora.
Stealth ntiboneka
Stealth ntishobora gutangira kuri iki gikoresho. Muhitemo Byikora cyangwa WireGuard.
Stealth ntiyasubije
Umuyoboro w’ibanga ntiwasubije unyuze kuri Stealth. Mwongere mugerageze nyuma cyangwa muhitemo ahandi hantu.
Nta huza ryabitswe
FuzeVPN ntigerwaho kandi nta huza ryabitswe rihuye n’aha hantu. Mwongere mugerageze nyuma.
Stealth ntishobora gukoreshwa ubu. FuzeVPN irihuza ikoresheje Byikora.
Stealth ikeneye kuvugururwa
Stealth ikeneye verisiyo nshya ya FuzeVPN. Muvugurure porogaramu muri Google Play.
Nta huza ry’interineti. Mugenzure Wi-Fi cyangwa data ya telefoni, hanyuma mwongere mugerageze.''',
'so': '''Xidhiidh internet ma jiro
Hubi Wi-Fi ama xogta moobaylka, kadibna isku day mar kale.
Waa inaad gasho shabakadda
Shabakaddan waxay kaa codsanaysaa inaad ku gasho boggeeda internetka. Gal, kadibna isku day mar kale.
Shabakad aan internet lahayn
Waxay u muuqataa in shabakaddan aysan bixin gelitaanka internetka. Isku day shabakad kale.
FuzeVPN ma jawaabayso
FuzeVPN kama jawaabayso shabakaddan. Isku day mar dambe ama isticmaal shabakad kale.
FuzeVPN kama jawaabayso shabakaddan. Dooro borotokoolka Toos ah ama Stealth si aad u xidhiidho si kastaba ha ahaatee.
Stealth diyaar ma aha
Qalabkani ma laha xog Stealth oo sax ah. Hal mar ku xidh marka FuzeVPN la heli karo, ama dooro Toos ah.
Stealth lama heli karo
Stealth kuma bilaabmi karo qalabkan. Dooro Toos ah ama WireGuard.
Stealth ma jawaabin
Tunnelku kama jawaabin Stealth. Isku day mar dambe ama dooro goob kale.
Xidhiidh la keydiyay ma jiro
FuzeVPN lama gaadhi karo, mana jiro xidhiidh la keydiyay oo goobtan ku habboon. Isku day mar dambe.
Stealth hadda lama isticmaali karo. FuzeVPN wuxuu ku xidhmayaa Toos ah.
Stealth wuxuu u baahan yahay cusboonaysiin
Stealth wuxuu u baahan yahay nooc cusub oo FuzeVPN ah. Ka cusboonaysii abka Google Play.
Xidhiidh internet ma jiro. Hubi Wi-Fi ama xogta moobaylka, kadibna isku day mar kale.''',
'mg': '''Tsy misy fifandraisana Internet
Jereo ny Wi-Fi na ny angona finday, avy eo andramo indray.
Mila miditra amin’ny tambajotra
Mangataka anao hiditra amin’ny pejy web-ny ity tambajotra ity. Midira, avy eo andramo indray.
Tambajotra tsy misy Internet
Toa tsy manome fidirana amin’ny Internet ity tambajotra ity. Andramo tambajotra hafa.
Tsy mamaly ny FuzeVPN
Tsy mamaly avy amin’ity tambajotra ity ny FuzeVPN. Andramo indray any aoriana na mampiasà tambajotra hafa.
Tsy mamaly avy amin’ity tambajotra ity ny FuzeVPN. Safidio ny protokola Ho azy na Stealth mba hifandraisana ihany.
Tsy vonona ny Stealth
Tsy manana antsipiriany Stealth manan-kery ity fitaovana ity. Mifandraisa indray mandeha raha azo tratrarina ny FuzeVPN, na safidio ny Ho azy.
Tsy misy ny Stealth
Tsy afaka manomboka amin’ity fitaovana ity ny Stealth. Safidio ny Ho azy na WireGuard.
Tsy namaly ny Stealth
Tsy namaly tamin’ny alalan’ny Stealth ny tonelina. Andramo indray any aoriana na misafidiana toerana hafa.
Tsy misy fifandraisana voatahiry
Tsy azo tratrarina ny FuzeVPN ary tsy misy fifandraisana voatahiry mifanaraka amin’ity toerana ity. Andramo indray any aoriana.
Tsy azo ampiasaina aloha ny Stealth. Mifandray amin’ny Ho azy ny FuzeVPN.
Mila fanavaozana ny Stealth
Mila dikan-teny FuzeVPN vaovao kokoa ny Stealth. Havaozy avy amin’ny Google Play ny fampiharana.
Tsy misy fifandraisana Internet. Jereo ny Wi-Fi na ny angona finday, avy eo andramo indray.''',
'am': '''የኢንተርኔት ግንኙነት የለም
Wi-Fi ወይም የሞባይል ዳታን ያረጋግጡ እና እንደገና ይሞክሩ።
ወደ አውታረ መረቡ መግባት ያስፈልጋል
ይህ አውታረ መረብ በድረ ገጹ ላይ እንዲገቡ ይጠይቃል። ይግቡ እና እንደገና ይሞክሩ።
ኢንተርኔት የሌለው አውታረ መረብ
ይህ አውታረ መረብ የኢንተርኔት መዳረሻ የማይሰጥ ይመስላል። ሌላ አውታረ መረብ ይሞክሩ።
FuzeVPN ምላሽ አይሰጥም
FuzeVPN ከዚህ አውታረ መረብ ምላሽ አይሰጥም። ቆይተው እንደገና ይሞክሩ ወይም ሌላ አውታረ መረብ ይጠቀሙ።
FuzeVPN ከዚህ አውታረ መረብ ምላሽ አይሰጥም። ቢሆንም ለመገናኘት ራስ-ሰር ወይም Stealth ፕሮቶኮልን ይምረጡ።
Stealth ዝግጁ አይደለም
ይህ መሣሪያ የሚሰራ የStealth መረጃ የለውም። FuzeVPN ሲደረስ አንድ ጊዜ ይገናኙ፣ ወይም ራስ-ሰርን ይምረጡ።
Stealth አይገኝም
Stealth በዚህ መሣሪያ ላይ መጀመር አይችልም። ራስ-ሰር ወይም WireGuardን ይምረጡ።
Stealth ምላሽ አልሰጠም
ዋሻው በStealth በኩል ምላሽ አልሰጠም። ቆይተው እንደገና ይሞክሩ ወይም ሌላ አካባቢ ይምረጡ።
የተቀመጠ ግንኙነት የለም
FuzeVPN ሊደረስ አይችልም፣ ከዚህ አካባቢ ጋር የሚዛመድ የተቀመጠ ግንኙነትም የለም። ቆይተው እንደገና ይሞክሩ።
Stealth አሁን መጠቀም አይቻልም። FuzeVPN በራስ-ሰር ይገናኛል።
Stealth ዝማኔ ያስፈልገዋል
Stealth አዲስ የFuzeVPN ስሪት ያስፈልገዋል። መተግበሪያውን ከGoogle Play ያዘምኑ።
የኢንተርኔት ግንኙነት የለም። Wi-Fi ወይም የሞባይል ዳታን ያረጋግጡ እና እንደገና ይሞክሩ።''',
'sq': '''Nuk ka lidhje me internetin
Kontrolloni Wi-Fi ose të dhënat celulare dhe provoni përsëri.
Kërkohet hyrja në rrjet
Ky rrjet kërkon që të hyni në faqen e tij të internetit. Hyni dhe provoni përsëri.
Rrjet pa internet
Ky rrjet nuk duket se jep qasje në internet. Provoni një rrjet tjetër.
FuzeVPN nuk përgjigjet
FuzeVPN nuk përgjigjet nga ky rrjet. Provoni më vonë ose përdorni një rrjet tjetër.
FuzeVPN nuk përgjigjet nga ky rrjet. Zgjidhni protokollin Automatik ose Stealth për t’u lidhur gjithsesi.
Stealth nuk është gati
Kjo pajisje nuk ka të dhëna të vlefshme për Stealth. Lidhuni një herë kur FuzeVPN është i arritshëm, ose zgjidhni Automatik.
Stealth nuk disponohet
Stealth nuk mund të niset në këtë pajisje. Zgjidhni Automatik ose WireGuard.
Stealth nuk u përgjigj
Tuneli nuk u përgjigj përmes Stealth. Provoni më vonë ose zgjidhni një vendndodhje tjetër.
Nuk ka lidhje të ruajtur
FuzeVPN nuk është i arritshëm dhe asnjë lidhje e ruajtur nuk përputhet me këtë vendndodhje. Provoni më vonë.
Stealth nuk mund të përdoret tani. FuzeVPN lidhet me Automatik.
Stealth kërkon përditësim
Stealth kërkon një version më të ri të FuzeVPN. Përditësoni aplikacionin nga Google Play.
Nuk ka lidhje me internetin. Kontrolloni Wi-Fi ose të dhënat celulare dhe provoni përsëri.''',
}

# The protocol options of the home page, each after its anchor: (key, anchor). One text per line, in this order;
# the Automatic label is the word the messages above already use in each language.
INTERFACE_KEYS = (
    ('connection_protocolAutomatic', 'connection_protocol'),
    ('connection_protocolAutomaticHint', 'connection_protocolAutomatic'),
    ('connection_protocolAutomaticDirectHint', 'connection_protocolAutomaticHint'),
    ('connection_protocolWireGuardHint', 'connection_protocolAutomaticDirectHint'),
    ('connection_protocolOpenVpnHint', 'connection_protocolWireGuardHint'),
    ('connection_protocolStealthHint', 'connection_protocolOpenVpnHint'),
    ('action_update', 'action_renew'),
)

INTERFACE = {
'en': '''Automatic
Uses WireGuard and tries Stealth if WireGuard is blocked.
Uses WireGuard.
Fast and secure: the best everyday choice.
Proven and widely compatible, slower than WireGuard.
For networks and countries that block VPNs: makes your connection look like ordinary web traffic. Slower: keep it as a fallback.
Update''',
'fr': '''Automatique
Utilise WireGuard et essaie Stealth si WireGuard est bloqué.
Utilise WireGuard.
Rapide et sûr : le meilleur choix au quotidien.
Éprouvé et très compatible, plus lent que WireGuard.
Pour les réseaux et les pays qui bloquent les VPN : fait passer la connexion pour du trafic Web ordinaire. Plus lent : à garder en secours.
Mettre à jour''',
'es': '''Automático
Usa WireGuard y prueba Stealth si WireGuard está bloqueado.
Usa WireGuard.
Rápido y seguro: la mejor opción para el día a día.
Probado y muy compatible, más lento que WireGuard.
Para redes y países que bloquean las VPN: hace que tu conexión parezca tráfico web normal. Más lento: guárdalo como alternativa.
Actualizar''',
'pt': '''Automático
Usa o WireGuard e tenta o Stealth se o WireGuard estiver bloqueado.
Usa o WireGuard.
Rápido e seguro: a melhor escolha para o dia a dia.
Comprovado e muito compatível, mais lento que o WireGuard.
Para redes e países que bloqueiam VPNs: faz sua conexão parecer tráfego web comum. Mais lento: mantenha como alternativa.
Atualizar''',
'de': '''Automatisch
Nutzt WireGuard und versucht Stealth, wenn WireGuard blockiert ist.
Nutzt WireGuard.
Schnell und sicher: die beste Wahl für jeden Tag.
Bewährt und sehr kompatibel, langsamer als WireGuard.
Für Netzwerke und Länder, die VPNs blockieren: Ihre Verbindung sieht wie gewöhnlicher Webverkehr aus. Langsamer: als Ausweichlösung gedacht.
Aktualisieren''',
'it': '''Automatico
Usa WireGuard e prova Stealth se WireGuard è bloccato.
Usa WireGuard.
Veloce e sicuro: la scelta migliore per ogni giorno.
Collaudato e molto compatibile, più lento di WireGuard.
Per reti e Paesi che bloccano le VPN: fa sembrare la connessione normale traffico web. Più lento: da tenere come riserva.
Aggiorna''',
'nl': '''Automatisch
Gebruikt WireGuard en probeert Stealth als WireGuard wordt geblokkeerd.
Gebruikt WireGuard.
Snel en veilig: de beste keuze voor elke dag.
Beproefd en breed compatibel, trager dan WireGuard.
Voor netwerken en landen die VPN’s blokkeren: laat je verbinding eruitzien als gewoon webverkeer. Trager: houd het achter de hand.
Bijwerken''',
'da': '''Automatisk
Bruger WireGuard og prøver Stealth, hvis WireGuard er blokeret.
Bruger WireGuard.
Hurtig og sikker: det bedste valg til hverdag.
Gennemprøvet og bredt kompatibel, langsommere end WireGuard.
Til netværk og lande, der blokerer VPN: får din forbindelse til at ligne almindelig webtrafik. Langsommere: brug den som reserve.
Opdater''',
'nb': '''Automatisk
Bruker WireGuard og prøver Stealth hvis WireGuard er blokkert.
Bruker WireGuard.
Rask og sikker: det beste valget til hverdags.
Velprøvd og bredt kompatibel, tregere enn WireGuard.
For nettverk og land som blokkerer VPN: får tilkoblingen til å se ut som vanlig nettrafikk. Tregere: ha den som reserve.
Oppdater''',
'sv': '''Automatiskt
Använder WireGuard och provar Stealth om WireGuard blockeras.
Använder WireGuard.
Snabbt och säkert: det bästa valet till vardags.
Beprövat och brett kompatibelt, långsammare än WireGuard.
För nätverk och länder som blockerar VPN: får anslutningen att se ut som vanlig webbtrafik. Långsammare: ha det som reserv.
Uppdatera''',
'fi': '''Automaattinen
Käyttää WireGuardia ja kokeilee Stealthia, jos WireGuard on estetty.
Käyttää WireGuardia.
Nopea ja turvallinen: paras valinta arkeen.
Koeteltu ja laajasti yhteensopiva, hitaampi kuin WireGuard.
Verkkoihin ja maihin, jotka estävät VPN:t: yhteys näyttää tavalliselta verkkoliikenteeltä. Hitaampi: pidä varavaihtoehtona.
Päivitä''',
'pl': '''Automatyczny
Używa WireGuard i próbuje Stealth, gdy WireGuard jest zablokowany.
Używa WireGuard.
Szybki i bezpieczny: najlepszy wybór na co dzień.
Sprawdzony i szeroko zgodny, wolniejszy niż WireGuard.
Dla sieci i krajów, które blokują VPN: upodabnia połączenie do zwykłego ruchu w sieci. Wolniejszy: zachowaj go jako rezerwę.
Aktualizuj''',
'cs': '''Automaticky
Používá WireGuard a zkusí Stealth, pokud je WireGuard blokován.
Používá WireGuard.
Rychlý a bezpečný: nejlepší volba na každý den.
Osvědčený a široce kompatibilní, pomalejší než WireGuard.
Pro sítě a země, které blokují VPN: připojení vypadá jako běžný webový provoz. Pomalejší: mějte ho jako zálohu.
Aktualizovat''',
'sk': '''Automaticky
Používa WireGuard a skúsi Stealth, ak je WireGuard blokovaný.
Používa WireGuard.
Rýchly a bezpečný: najlepšia voľba na každý deň.
Osvedčený a široko kompatibilný, pomalší než WireGuard.
Pre siete a krajiny, ktoré blokujú VPN: pripojenie vyzerá ako bežná webová prevádzka. Pomalší: majte ho ako zálohu.
Aktualizovať''',
'sl': '''Samodejno
Uporablja WireGuard in poskusi Stealth, če je WireGuard blokiran.
Uporablja WireGuard.
Hiter in varen: najboljša izbira za vsak dan.
Preizkušen in široko združljiv, počasnejši od WireGuarda.
Za omrežja in države, ki blokirajo VPN: povezava je videti kot običajen spletni promet. Počasnejši: imejte ga za rezervo.
Posodobi''',
'hr': '''Automatski
Koristi WireGuard i pokušava Stealth ako je WireGuard blokiran.
Koristi WireGuard.
Brz i siguran: najbolji izbor za svaki dan.
Provjeren i široko kompatibilan, sporiji od WireGuarda.
Za mreže i zemlje koje blokiraju VPN: veza izgleda kao običan web-promet. Sporiji: čuvajte ga kao rezervu.
Ažuriraj''',
'sr': '''Аутоматски
Користи WireGuard и покушава Stealth ако је WireGuard блокиран.
Користи WireGuard.
Брз и безбедан: најбољи избор за сваки дан.
Проверен и широко компатибилан, спорији од WireGuard-а.
За мреже и земље које блокирају VPN: веза изгледа као обичан веб-саобраћај. Спорији: чувајте га као резерву.
Ажурирај''',
'bg': '''Автоматично
Използва WireGuard и опитва Stealth, ако WireGuard е блокиран.
Използва WireGuard.
Бърз и сигурен: най-добрият избор за всеки ден.
Изпитан и широко съвместим, по-бавен от WireGuard.
За мрежи и държави, които блокират VPN: връзката изглежда като обикновен уеб трафик. По-бавен: пазете го като резерва.
Актуализиране''',
'ru': '''Автоматически
Использует WireGuard и пробует Stealth, если WireGuard заблокирован.
Использует WireGuard.
Быстрый и надёжный: лучший выбор на каждый день.
Проверенный и широко совместимый, но медленнее WireGuard.
Для сетей и стран, где блокируют VPN: соединение выглядит как обычный веб-трафик. Медленнее: держите как запасной вариант.
Обновить''',
'uk': '''Автоматично
Використовує WireGuard і пробує Stealth, якщо WireGuard заблоковано.
Використовує WireGuard.
Швидкий і надійний: найкращий вибір на щодень.
Перевірений і широко сумісний, але повільніший за WireGuard.
Для мереж і країн, що блокують VPN: з’єднання виглядає як звичайний вебтрафік. Повільніший: тримайте як запасний варіант.
Оновити''',
'el': '''Αυτόματο
Χρησιμοποιεί WireGuard και δοκιμάζει Stealth αν το WireGuard είναι αποκλεισμένο.
Χρησιμοποιεί WireGuard.
Γρήγορο και ασφαλές: η καλύτερη επιλογή για κάθε μέρα.
Δοκιμασμένο και ευρέως συμβατό, πιο αργό από το WireGuard.
Για δίκτυα και χώρες που αποκλείουν τα VPN: κάνει τη σύνδεσή σας να μοιάζει με συνηθισμένη κίνηση ιστού. Πιο αργό: κρατήστε το ως εφεδρεία.
Ενημέρωση''',
'ro': '''Automat
Folosește WireGuard și încearcă Stealth dacă WireGuard este blocat.
Folosește WireGuard.
Rapid și sigur: cea mai bună alegere pentru fiecare zi.
Verificat și larg compatibil, mai lent decât WireGuard.
Pentru rețele și țări care blochează VPN-urile: conexiunea arată ca un trafic web obișnuit. Mai lent: păstrează-l ca rezervă.
Actualizează''',
'hu': '''Automatikus
WireGuardot használ, és megpróbálja a Stealth-et, ha a WireGuard le van tiltva.
WireGuardot használ.
Gyors és biztonságos: a legjobb választás minden napra.
Bevált és széles körben kompatibilis, lassabb a WireGuardnál.
VPN-t tiltó hálózatokhoz és országokhoz: a kapcsolat hétköznapi webes forgalomnak látszik. Lassabb: tartsa tartaléknak.
Frissítés''',
'et': '''Automaatne
Kasutab WireGuardi ja proovib Stealthi, kui WireGuard on blokeeritud.
Kasutab WireGuardi.
Kiire ja turvaline: parim valik igaks päevaks.
Järeleproovitud ja laialt ühilduv, aeglasem kui WireGuard.
Võrkudele ja riikidele, mis blokeerivad VPN-e: ühendus paistab tavalise veebiliiklusena. Aeglasem: hoia seda varuks.
Uuenda''',
'lv': '''Automātiski
Izmanto WireGuard un mēģina Stealth, ja WireGuard ir bloķēts.
Izmanto WireGuard.
Ātrs un drošs: labākā izvēle ikdienai.
Pārbaudīts un plaši saderīgs, lēnāks par WireGuard.
Tīkliem un valstīm, kas bloķē VPN: savienojums izskatās kā parasta tīmekļa datplūsma. Lēnāks: paturiet to rezervē.
Atjaunināt''',
'lt': '''Automatinis
Naudoja WireGuard ir bando Stealth, jei WireGuard užblokuotas.
Naudoja WireGuard.
Greitas ir saugus: geriausias pasirinkimas kasdien.
Patikrintas ir plačiai suderinamas, lėtesnis už WireGuard.
Tinklams ir šalims, kurios blokuoja VPN: ryšys atrodo kaip įprastas žiniatinklio srautas. Lėtesnis: laikykite jį atsargai.
Atnaujinti''',
'tr': '''Otomatik
WireGuard kullanır, WireGuard engellenirse Stealth’i dener.
WireGuard kullanır.
Hızlı ve güvenli: günlük kullanım için en iyi seçim.
Kanıtlanmış ve geniş ölçüde uyumlu, WireGuard’dan daha yavaş.
VPN’leri engelleyen ağlar ve ülkeler için: bağlantınızı sıradan web trafiği gibi gösterir. Daha yavaş: yedek olarak saklayın.
Güncelle''',
'az': '''Avtomatik
WireGuard istifadə edir, WireGuard bloklanarsa Stealth-i sınayır.
WireGuard istifadə edir.
Sürətli və təhlükəsiz: gündəlik istifadə üçün ən yaxşı seçim.
Sınanmış və geniş uyğunluqlu, WireGuard-dan yavaş.
VPN-ləri bloklayan şəbəkə və ölkələr üçün: bağlantınızı adi veb trafiki kimi göstərir. Daha yavaş: ehtiyat kimi saxlayın.
Yenilə''',
'uz': '''Avtomatik
WireGuard’dan foydalanadi, WireGuard bloklansa Stealth’ni sinab koʻradi.
WireGuard’dan foydalanadi.
Tez va xavfsiz: har kun uchun eng yaxshi tanlov.
Sinovdan oʻtgan va keng mos, WireGuard’dan sekinroq.
VPN’ni bloklaydigan tarmoq va mamlakatlar uchun: ulanishingizni oddiy veb-trafikdek koʻrsatadi. Sekinroq: zaxira sifatida saqlang.
Yangilash''',
'kk': '''Автоматты
WireGuard қолданады, WireGuard бұғатталса, Stealth-ті байқап көреді.
WireGuard қолданады.
Жылдам әрі қауіпсіз: күнделікті ең жақсы таңдау.
Сыналған және кең үйлесімді, WireGuard-тан баяуырақ.
VPN бұғаттайтын желілер мен елдерге: қосылымыңызды қарапайым веб-трафик сияқты көрсетеді. Баяуырақ: қосалқы нұсқа ретінде сақтаңыз.
Жаңарту''',
'hy': '''Ավտոմատ
Օգտագործում է WireGuard-ը և փորձում Stealth-ը, եթե WireGuard-ն արգելափակված է։
Օգտագործում է WireGuard-ը։
Արագ և անվտանգ․ ամենօրյա լավագույն ընտրությունը։
Փորձված և լայնորեն համատեղելի, WireGuard-ից դանդաղ։
VPN-ներ արգելափակող ցանցերի և երկրների համար․ ձեր կապը դարձնում է սովորական վեբ երթևեկության նման։ Ավելի դանդաղ է․ պահեք որպես պահուստ։
Թարմացնել''',
'ka': '''ავტომატური
იყენებს WireGuard-ს და ცდის Stealth-ს, თუ WireGuard დაბლოკილია.
იყენებს WireGuard-ს.
სწრაფი და უსაფრთხო: საუკეთესო არჩევანი ყოველდღიურად.
გამოცდილი და ფართოდ თავსებადი, WireGuard-ზე ნელი.
ქსელებისა და ქვეყნებისთვის, რომლებიც VPN-ს ბლოკავენ: თქვენს კავშირს ჩვეულებრივ ვებტრაფიკს ამსგავსებს. უფრო ნელია: შეინახეთ სათადარიგოდ.
განახლება''',
'he': '''אוטומטי
משתמש ב-WireGuard ומנסה Stealth אם WireGuard חסום.
משתמש ב-WireGuard.
מהיר ומאובטח: הבחירה הטובה ביותר לשימוש יומיומי.
מוכח ותואם במגוון רחב, איטי יותר מ-WireGuard.
לרשתות ולמדינות שחוסמות VPN: גורם לחיבור להיראות כמו תעבורת אינטרנט רגילה. איטי יותר: שמור אותו כגיבוי.
עדכון''',
'ar': '''تلقائي
يستخدم WireGuard ويجرّب Stealth إذا كان WireGuard محظورًا.
يستخدم WireGuard.
سريع وآمن: الخيار الأفضل للاستخدام اليومي.
موثوق ومتوافق على نطاق واسع، لكنه أبطأ من WireGuard.
للشبكات والدول التي تحظر شبكات VPN: يجعل اتصالك يبدو كحركة ويب عادية. أبطأ: احتفظ به كخيار احتياطي.
تحديث''',
'fa': '''خودکار
از WireGuard استفاده می‌کند و اگر WireGuard مسدود باشد، Stealth را امتحان می‌کند.
از WireGuard استفاده می‌کند.
سریع و امن: بهترین انتخاب برای استفادهٔ روزمره.
آزموده و سازگار با بیشتر شبکه‌ها، کندتر از WireGuard.
برای شبکه‌ها و کشورهایی که VPN را مسدود می‌کنند: اتصال شما را شبیه ترافیک عادی وب نشان می‌دهد. کندتر است: آن را برای مواقع لزوم نگه دارید.
به‌روزرسانی''',
'ur': '''خودکار
WireGuard استعمال کرتا ہے اور اگر WireGuard بلاک ہو تو Stealth آزماتا ہے۔
WireGuard استعمال کرتا ہے۔
تیز اور محفوظ: روزمرہ کے لیے بہترین انتخاب۔
آزمودہ اور وسیع پیمانے پر ہم آہنگ، WireGuard سے سست۔
ان نیٹ ورکس اور ممالک کے لیے جو VPN بلاک کرتے ہیں: آپ کے کنکشن کو عام ویب ٹریفک جیسا دکھاتا ہے۔ زیادہ سست: اسے متبادل کے طور پر رکھیں۔
اپ ڈیٹ کریں''',
'ps': '''اتوماتیک
WireGuard کاروي او که WireGuard بند وي، Stealth هڅه کوي.
WireGuard کاروي.
چټک او خوندي: د ورځني کارونې لپاره غوره انتخاب.
ازمویل شوی او په پراخه کچه سازګار، له WireGuard ورو.
د هغو شبکو او هېوادونو لپاره چې VPN بندوي: ستاسو اړیکه د عادي ویب ترافیک په څېر ښیي. ورو دی: د بدیل په توګه یې وساتئ.
تازه کول''',
'hi': '''स्वचालित
WireGuard इस्तेमाल करता है और WireGuard ब्लॉक होने पर Stealth आज़माता है।
WireGuard इस्तेमाल करता है।
तेज़ और सुरक्षित: रोज़मर्रा के लिए सबसे अच्छा विकल्प।
भरोसेमंद और व्यापक रूप से संगत, WireGuard से धीमा।
VPN ब्लॉक करने वाले नेटवर्क और देशों के लिए: आपके कनेक्शन को सामान्य वेब ट्रैफ़िक जैसा दिखाता है। धीमा: इसे बैकअप के रूप में रखें।
अपडेट करें''',
'mr': '''स्वयंचलित
WireGuard वापरते आणि WireGuard ब्लॉक असल्यास Stealth वापरून पाहते.
WireGuard वापरते.
वेगवान आणि सुरक्षित: रोजच्या वापरासाठी सर्वोत्तम पर्याय.
विश्वासार्ह आणि मोठ्या प्रमाणात सुसंगत, WireGuard पेक्षा हळू.
VPN ब्लॉक करणाऱ्या नेटवर्क आणि देशांसाठी: तुमचे कनेक्शन सामान्य वेब ट्रॅफिकसारखे दिसते. हळू: राखीव पर्याय म्हणून ठेवा.
अपडेट करा''',
'ne': '''स्वचालित
WireGuard प्रयोग गर्छ र WireGuard अवरुद्ध भए Stealth प्रयास गर्छ।
WireGuard प्रयोग गर्छ।
छिटो र सुरक्षित: दैनिक प्रयोगका लागि उत्तम विकल्प।
परीक्षण गरिएको र व्यापक रूपमा मिल्दो, WireGuard भन्दा ढिलो।
VPN अवरुद्ध गर्ने नेटवर्क र देशहरूका लागि: तपाईंको जडानलाई सामान्य वेब ट्राफिकजस्तो देखाउँछ। ढिलो: यसलाई जगेडाका रूपमा राख्नुहोस्।
अद्यावधिक गर्नुहोस्''',
'bn': '''স্বয়ংক্রিয়
WireGuard ব্যবহার করে এবং WireGuard ব্লক থাকলে Stealth চেষ্টা করে।
WireGuard ব্যবহার করে।
দ্রুত ও নিরাপদ: প্রতিদিনের জন্য সেরা পছন্দ।
পরীক্ষিত ও ব্যাপকভাবে সামঞ্জস্যপূর্ণ, WireGuard-এর চেয়ে ধীর।
যেসব নেটওয়ার্ক ও দেশ VPN ব্লক করে তাদের জন্য: আপনার সংযোগকে সাধারণ ওয়েব ট্রাফিকের মতো দেখায়। ধীর: বিকল্প হিসেবে রাখুন।
আপডেট করুন''',
'gu': '''સ્વચાલિત
WireGuard વાપરે છે અને WireGuard અવરોધિત હોય તો Stealth અજમાવે છે.
WireGuard વાપરે છે.
ઝડપી અને સુરક્ષિત: રોજિંદા ઉપયોગ માટે શ્રેષ્ઠ પસંદગી.
ચકાસાયેલ અને વ્યાપક રીતે સુસંગત, WireGuard કરતાં ધીમું.
VPN અવરોધતા નેટવર્ક અને દેશો માટે: તમારા કનેક્શનને સામાન્ય વેબ ટ્રાફિક જેવું બતાવે છે. ધીમું: તેને વિકલ્પ તરીકે રાખો.
અપડેટ કરો''',
'pa': '''ਆਟੋਮੈਟਿਕ
WireGuard ਵਰਤਦਾ ਹੈ ਅਤੇ WireGuard ਬਲੌਕ ਹੋਣ ’ਤੇ Stealth ਅਜ਼ਮਾਉਂਦਾ ਹੈ।
WireGuard ਵਰਤਦਾ ਹੈ।
ਤੇਜ਼ ਅਤੇ ਸੁਰੱਖਿਅਤ: ਰੋਜ਼ਾਨਾ ਲਈ ਸਭ ਤੋਂ ਵਧੀਆ ਚੋਣ।
ਪਰਖਿਆ ਹੋਇਆ ਅਤੇ ਵਿਆਪਕ ਤੌਰ ’ਤੇ ਅਨੁਕੂਲ, WireGuard ਨਾਲੋਂ ਹੌਲੀ।
VPN ਬਲੌਕ ਕਰਨ ਵਾਲੇ ਨੈੱਟਵਰਕਾਂ ਅਤੇ ਦੇਸ਼ਾਂ ਲਈ: ਤੁਹਾਡੇ ਕਨੈਕਸ਼ਨ ਨੂੰ ਆਮ ਵੈੱਬ ਟ੍ਰੈਫ਼ਿਕ ਵਰਗਾ ਦਿਖਾਉਂਦਾ ਹੈ। ਹੌਲੀ: ਇਸਨੂੰ ਬੈਕਅੱਪ ਵਜੋਂ ਰੱਖੋ।
ਅੱਪਡੇਟ ਕਰੋ''',
'or': '''ସ୍ୱୟଂଚାଳିତ
WireGuard ବ୍ୟବହାର କରେ ଏବଂ WireGuard ଅବରୋଧିତ ହେଲେ Stealth ଚେଷ୍ଟା କରେ।
WireGuard ବ୍ୟବହାର କରେ।
ଦ୍ରୁତ ଓ ସୁରକ୍ଷିତ: ଦୈନନ୍ଦିନ ବ୍ୟବହାର ପାଇଁ ସର୍ବୋତ୍ତମ ବିକଳ୍ପ।
ପରୀକ୍ଷିତ ଓ ବ୍ୟାପକ ଭାବେ ସୁସଙ୍ଗତ, WireGuard ଠାରୁ ଧୀର।
VPN ଅବରୋଧ କରୁଥିବା ନେଟୱାର୍କ ଓ ଦେଶ ପାଇଁ: ଆପଣଙ୍କ ସଂଯୋଗକୁ ସାଧାରଣ ୱେବ୍ ଟ୍ରାଫିକ୍ ପରି ଦେଖାଏ। ଧୀର: ଏହାକୁ ବିକଳ୍ପ ଭାବେ ରଖନ୍ତୁ।
ଅପଡେଟ୍ କରନ୍ତୁ''',
'ta': '''தானியங்கி
WireGuard-ஐப் பயன்படுத்துகிறது, WireGuard தடுக்கப்பட்டால் Stealth-ஐ முயல்கிறது.
WireGuard-ஐப் பயன்படுத்துகிறது.
வேகமானது, பாதுகாப்பானது: அன்றாடப் பயன்பாட்டுக்குச் சிறந்த தேர்வு.
நம்பகமானது, பரவலாக இணக்கமானது, WireGuard-ஐ விட மெதுவானது.
VPN-களைத் தடுக்கும் நெட்வொர்க்குகள், நாடுகளுக்கு: உங்கள் இணைப்பைச் சாதாரண இணையப் போக்குவரத்து போலக் காட்டுகிறது. மெதுவானது: மாற்று வழியாக வைத்திருங்கள்.
புதுப்பி''',
'te': '''స్వయంచాలక
WireGuardను ఉపయోగిస్తుంది, WireGuard బ్లాక్ అయితే Stealthను ప్రయత్నిస్తుంది.
WireGuardను ఉపయోగిస్తుంది.
వేగవంతం, సురక్షితం: రోజువారీ ఉపయోగానికి ఉత్తమ ఎంపిక.
పరీక్షించబడినది, విస్తృతంగా అనుకూలమైనది, WireGuard కంటే నెమ్మది.
VPNలను బ్లాక్ చేసే నెట్‌వర్క్‌లు, దేశాల కోసం: మీ కనెక్షన్‌ను సాధారణ వెబ్ ట్రాఫిక్‌లా కనిపించేలా చేస్తుంది. నెమ్మది: ప్రత్యామ్నాయంగా ఉంచుకోండి.
అప్‌డేట్ చేయండి''',
'kn': '''ಸ್ವಯಂಚಾಲಿತ
WireGuard ಬಳಸುತ್ತದೆ ಮತ್ತು WireGuard ನಿರ್ಬಂಧಿಸಿದ್ದರೆ Stealth ಪ್ರಯತ್ನಿಸುತ್ತದೆ.
WireGuard ಬಳಸುತ್ತದೆ.
ವೇಗವಾದ ಮತ್ತು ಸುರಕ್ಷಿತ: ದೈನಂದಿನ ಬಳಕೆಗೆ ಅತ್ಯುತ್ತಮ ಆಯ್ಕೆ.
ಪರೀಕ್ಷಿತ ಮತ್ತು ವ್ಯಾಪಕವಾಗಿ ಹೊಂದಿಕೊಳ್ಳುವ, WireGuard ಗಿಂತ ನಿಧಾನ.
VPN ನಿರ್ಬಂಧಿಸುವ ನೆಟ್‌ವರ್ಕ್‌ಗಳು ಮತ್ತು ದೇಶಗಳಿಗಾಗಿ: ನಿಮ್ಮ ಸಂಪರ್ಕವನ್ನು ಸಾಮಾನ್ಯ ವೆಬ್ ಟ್ರಾಫಿಕ್‌ನಂತೆ ತೋರಿಸುತ್ತದೆ. ನಿಧಾನ: ಪರ್ಯಾಯವಾಗಿ ಇಟ್ಟುಕೊಳ್ಳಿ.
ಅಪ್‌ಡೇಟ್ ಮಾಡಿ''',
'ml': '''സ്വയമേവ
WireGuard ഉപയോഗിക്കുന്നു, WireGuard തടഞ്ഞാൽ Stealth പരീക്ഷിക്കുന്നു.
WireGuard ഉപയോഗിക്കുന്നു.
വേഗമേറിയതും സുരക്ഷിതവും: ദിവസേനയുള്ള ഉപയോഗത്തിന് ഏറ്റവും മികച്ചത്.
പരീക്ഷിച്ചുറപ്പിച്ചതും വ്യാപകമായി അനുയോജ്യവും, WireGuard-നെക്കാൾ വേഗം കുറവ്.
VPN തടയുന്ന നെറ്റ്‌വർക്കുകൾക്കും രാജ്യങ്ങൾക്കും: നിങ്ങളുടെ കണക്ഷനെ സാധാരണ വെബ് ട്രാഫിക് പോലെ തോന്നിക്കുന്നു. വേഗം കുറവ്: ഒരു ബദലായി സൂക്ഷിക്കുക.
അപ്ഡേറ്റ് ചെയ്യുക''',
'si': '''ස්වයංක්‍රීය
WireGuard භාවිත කරන අතර WireGuard අවහිර නම් Stealth උත්සාහ කරයි.
WireGuard භාවිත කරයි.
වේගවත් සහ ආරක්ෂිත: දිනපතා භාවිතයට හොඳම තේරීම.
පරීක්ෂා කළ සහ පුළුල් ලෙස ගැළපෙන, WireGuard ට වඩා මන්දගාමී.
VPN අවහිර කරන ජාල සහ රටවල් සඳහා: ඔබගේ සම්බන්ධතාවය සාමාන්‍ය වෙබ් තදබදයක් ලෙස පෙන්වයි. මන්දගාමී: විකල්පයක් ලෙස තබා ගන්න.
යාවත්කාලීන කරන්න''',
'th': '''อัตโนมัติ
ใช้ WireGuard และลองใช้ Stealth หาก WireGuard ถูกบล็อก
ใช้ WireGuard
รวดเร็วและปลอดภัย: ตัวเลือกที่ดีที่สุดสำหรับทุกวัน
ผ่านการพิสูจน์แล้วและใช้งานได้กว้างขวาง แต่ช้ากว่า WireGuard
สำหรับเครือข่ายและประเทศที่บล็อก VPN: ทำให้การเชื่อมต่อของคุณดูเหมือนการใช้งานเว็บทั่วไป ช้ากว่า: เก็บไว้เป็นตัวสำรอง
อัปเดต''',
'lo': '''ອັດຕະໂນມັດ
ໃຊ້ WireGuard ແລະ ລອງໃຊ້ Stealth ຖ້າ WireGuard ຖືກບລັອກ.
ໃຊ້ WireGuard.
ໄວ ແລະ ປອດໄພ: ທາງເລືອກທີ່ດີທີ່ສຸດສຳລັບທຸກມື້.
ຜ່ານການພິສູດແລ້ວ ແລະ ເຂົ້າກັນໄດ້ຢ່າງກວ້າງຂວາງ, ຊ້າກວ່າ WireGuard.
ສຳລັບເຄືອຂ່າຍ ແລະ ປະເທດທີ່ບລັອກ VPN: ເຮັດໃຫ້ການເຊື່ອມຕໍ່ຂອງທ່ານເບິ່ງຄືການໃຊ້ເວັບທົ່ວໄປ. ຊ້າກວ່າ: ເກັບໄວ້ເປັນທາງສຳຮອງ.
ອັບເດດ''',
'km': '''ស្វ័យប្រវត្តិ
ប្រើ WireGuard ហើយសាកល្បង Stealth ប្រសិនបើ WireGuard ត្រូវបានរារាំង។
ប្រើ WireGuard។
លឿន និងសុវត្ថិភាព៖ ជម្រើសល្អបំផុតសម្រាប់ប្រើប្រចាំថ្ងៃ។
បានសាកល្បងរួច និងត្រូវគ្នាបានយ៉ាងទូលំទូលាយ ប៉ុន្តែយឺតជាង WireGuard។
សម្រាប់បណ្ដាញ និងប្រទេសដែលរារាំង VPN៖ ធ្វើឱ្យការតភ្ជាប់របស់អ្នកមើលទៅដូចចរាចរណ៍គេហទំព័រធម្មតា។ យឺតជាង៖ ទុកវាជាជម្រើសបម្រុង។
ធ្វើបច្ចុប្បន្នភាព''',
'my': '''အလိုအလျောက်
WireGuard ကို သုံးပြီး WireGuard ပိတ်ဆို့ခံရပါက Stealth ကို စမ်းသုံးသည်။
WireGuard ကို သုံးသည်။
မြန်ဆန်ပြီး လုံခြုံသည်- နေ့စဉ်အသုံးပြုရန် အကောင်းဆုံးရွေးချယ်မှု။
စမ်းသပ်ပြီးဖြစ်ကာ ကျယ်ကျယ်ပြန့်ပြန့် တွဲသုံးနိုင်သော်လည်း WireGuard ထက် နှေးသည်။
VPN ကို ပိတ်ဆို့သော ကွန်ရက်များနှင့် နိုင်ငံများအတွက်- သင့်ချိတ်ဆက်မှုကို သာမန်ဝဘ်အသွားအလာကဲ့သို့ ထင်ရစေသည်။ ပိုနှေးသည်- အရန်အဖြစ် ထားပါ။
အပ်ဒိတ်လုပ်ရန်''',
'vi': '''Tự động
Dùng WireGuard và thử Stealth nếu WireGuard bị chặn.
Dùng WireGuard.
Nhanh và an toàn: lựa chọn tốt nhất hằng ngày.
Đã được kiểm chứng và tương thích rộng, chậm hơn WireGuard.
Dành cho mạng và quốc gia chặn VPN: khiến kết nối của bạn trông như lưu lượng web thông thường. Chậm hơn: hãy giữ làm phương án dự phòng.
Cập nhật''',
'id': '''Otomatis
Menggunakan WireGuard dan mencoba Stealth jika WireGuard diblokir.
Menggunakan WireGuard.
Cepat dan aman: pilihan terbaik untuk sehari-hari.
Teruji dan kompatibel luas, lebih lambat daripada WireGuard.
Untuk jaringan dan negara yang memblokir VPN: membuat koneksi Anda tampak seperti lalu lintas web biasa. Lebih lambat: simpan sebagai cadangan.
Perbarui''',
'ms': '''Automatik
Menggunakan WireGuard dan mencuba Stealth jika WireGuard disekat.
Menggunakan WireGuard.
Pantas dan selamat: pilihan terbaik untuk kegunaan harian.
Terbukti dan serasi secara meluas, lebih perlahan daripada WireGuard.
Untuk rangkaian dan negara yang menyekat VPN: menjadikan sambungan anda kelihatan seperti trafik web biasa. Lebih perlahan: simpan sebagai sandaran.
Kemas kini''',
'fil': '''Awtomatiko
Gumagamit ng WireGuard at sinusubukan ang Stealth kapag naka-block ang WireGuard.
Gumagamit ng WireGuard.
Mabilis at ligtas: ang pinakamainam na pagpipilian sa araw-araw.
Subok na at malawak na compatible, mas mabagal kaysa WireGuard.
Para sa mga network at bansang nagba-block ng VPN: pinapamukhang karaniwang web traffic ang iyong koneksyon. Mas mabagal: itabi ito bilang alternatibo.
I-update''',
'ja': '''自動
WireGuard を使い、WireGuard がブロックされている場合は Stealth を試します。
WireGuard を使います。
高速で安全。毎日の利用に最適です。
実績があり互換性も高いものの、WireGuard より低速です。
VPN をブロックするネットワークや国向け：接続を通常の Web トラフィックのように見せます。低速なため、予備として使ってください。
更新''',
'ko': '''자동
WireGuard를 사용하고 WireGuard가 차단되면 Stealth를 시도합니다.
WireGuard를 사용합니다.
빠르고 안전합니다. 일상적으로 쓰기에 가장 좋은 선택입니다.
검증되었고 호환성이 넓지만 WireGuard보다 느립니다.
VPN을 차단하는 네트워크와 국가용: 연결을 일반 웹 트래픽처럼 보이게 합니다. 더 느리므로 대체 수단으로 두세요.
업데이트''',
'zh-Hans': '''自动
使用 WireGuard，WireGuard 被封锁时尝试 Stealth。
使用 WireGuard。
快速安全：日常使用的最佳选择。
久经考验、兼容性广，但比 WireGuard 慢。
适用于封锁 VPN 的网络和国家：让你的连接看起来像普通网页流量。速度较慢：建议作为备用。
更新''',
'zh-Hant': '''自動
使用 WireGuard，WireGuard 遭封鎖時嘗試 Stealth。
使用 WireGuard。
快速安全：日常使用的最佳選擇。
久經考驗、相容性廣，但比 WireGuard 慢。
適用於封鎖 VPN 的網路和國家：讓你的連線看起來像一般網頁流量。速度較慢：建議作為備用。
更新''',
'sw': '''Kiotomatiki
Hutumia WireGuard na hujaribu Stealth ikiwa WireGuard imezuiwa.
Hutumia WireGuard.
Haraka na salama: chaguo bora kwa kila siku.
Imethibitishwa na inaoana kwa upana, ni polepole kuliko WireGuard.
Kwa mitandao na nchi zinazozuia VPN: hufanya muunganisho wako uonekane kama trafiki ya kawaida ya wavuti. Ni polepole: iweke kama chaguo la akiba.
Sasisha''',
'ha': '''Atomatik
Yana amfani da WireGuard kuma yana gwada Stealth idan an toshe WireGuard.
Yana amfani da WireGuard.
Mai sauri kuma amintacce: zaɓi mafi kyau na yau da kullum.
An gwada shi kuma yana dacewa sosai, amma ya fi WireGuard jinkiri.
Don cibiyoyin sadarwa da ƙasashen da ke toshe VPN: yana sa haɗinku ya yi kama da zirga-zirgar yanar gizo ta yau da kullum. Ya fi jinkiri: ku ajiye shi a matsayin madadin.
Sabunta''',
'yo': '''Aládàáṣe
Ó ń lo WireGuard, ó sì ń gbìyànjú Stealth tí wọ́n bá dí WireGuard.
Ó ń lo WireGuard.
Ó yára, ó sì ní ààbò: àṣàyàn tó dára jù fún ojoojúmọ́.
A ti dán an wò, ó sì bá ọ̀pọ̀ nǹkan mu, ṣùgbọ́n ó lọ́ra ju WireGuard lọ.
Fún àwọn nẹ́tíwọ̀ọ̀kì àti orílẹ̀-èdè tó ń dí VPN: ó ń jẹ́ kí ìsopọ̀ yín dà bí ìrìn wẹ́ẹ̀bù lásán. Ó lọ́ra jù: ẹ fi í pamọ́ fún ìgbà pàjáwìrì.
Ṣe àtúnṣe''',
'ig': '''Akpaaka
Na-eji WireGuard ma na-anwale Stealth ma ọ bụrụ na egbochiri WireGuard.
Na-eji WireGuard.
Ọ dị ọsọ ma dịkwa nchebe: nhọrọ kacha mma maka ụbọchị niile.
Anwalela ya ma ọ na-adaba n’ọtụtụ ebe, mana ọ dị nwayọ karịa WireGuard.
Maka netwọk na mba ndị na-egbochi VPN: ọ na-eme ka njikọ gị yie okporo ụzọ weebụ nkịtị. Ọ dị nwayọ: debe ya ka ọ bụrụ ndabere.
Melite''',
'rw': '''Byikora
Ikoresha WireGuard kandi igerageza Stealth iyo WireGuard yahagaritswe.
Ikoresha WireGuard.
Yihuta kandi irizewe: ihitamo ryiza rya buri munsi.
Yageragejwe kandi ihuzwa n’ibintu byinshi, ariko itinda kurusha WireGuard.
Ku miyoboro n’ibihugu bihagarika VPN: ituma ihuza ryanyu risa n’urujya n’uruza rusanzwe rwa interineti. Itinda: muyibike nk’inzira y’inyunganizi.
Kuvugurura''',
'so': '''Toos ah
Wuxuu isticmaalaa WireGuard wuxuuna isku dayaa Stealth haddii WireGuard la xannibo.
Wuxuu isticmaalaa WireGuard.
Degdeg iyo ammaan: doorashada ugu fiican maalin kasta.
La tijaabiyay oo si ballaaran ula jaanqaada, ka gaabis badan WireGuard.
Shabakadaha iyo dalalka xannibaya VPN: xidhiidhkaaga wuxuu u ekaysiiyaa taraafikada caadiga ah ee websaydhka. Ka gaabis badan: u hayso kayd ahaan.
Cusboonaysii''',
'mg': '''Ho azy
Mampiasa WireGuard ary manandrana Stealth raha voasakana ny WireGuard.
Mampiasa WireGuard.
Haingana sy azo antoka: safidy tsara indrindra isan’andro.
Voazaha toetra ary mifanaraka amin’ny maro, miadana kokoa noho ny WireGuard.
Ho an’ny tambajotra sy firenena manakana VPN: mampiseho ny fifandraisanao ho toy ny fifamoivoizana tranonkala tsotra. Miadana kokoa: tehirizo ho solony.
Havaozina''',
'am': '''ራስ-ሰር
WireGuardን ይጠቀማል፣ WireGuard ከታገደ Stealthን ይሞክራል።
WireGuardን ይጠቀማል።
ፈጣን እና ደህንነቱ የተጠበቀ፦ ለዕለት ተዕለት ምርጡ ምርጫ።
የተፈተነ እና በሰፊው ተኳሃኝ፣ ከWireGuard ቀርፋፋ።
VPNን ለሚያግዱ አውታረ መረቦች እና አገሮች፦ ግንኙነትዎን እንደ መደበኛ የድር ትራፊክ ያስመስላል። ቀርፋፋ ነው፦ እንደ ተጠባባቂ ያቆዩት።
አዘምን''',
'sq': '''Automatik
Përdor WireGuard dhe provon Stealth nëse WireGuard bllokohet.
Përdor WireGuard.
I shpejtë dhe i sigurt: zgjedhja më e mirë për çdo ditë.
I provuar dhe gjerësisht i përputhshëm, më i ngadaltë se WireGuard.
Për rrjetet dhe vendet që bllokojnë VPN-të: e bën lidhjen tuaj të duket si trafik i zakonshëm uebi. Më i ngadaltë: mbajeni si rezervë.
Përditëso''',
}


def require(condition, message):
    # Explicit checks survive python -O and PYTHONOPTIMIZE; assert does not.
    if not condition:
        raise SystemExit(f'Stealth translation update refused: {message}')


def with_cases(message, cases, key):
    """The select message with [cases] (name, text) placed before other{...}, replacing earlier copies."""
    for name, _ in cases:
        message = re.sub(r'\s' + re.escape(name) + r'\{[^{}]*\}', '', message)
    position = message.rfind(' other{')
    require(position > 0 and message.endswith('}}'), f'{key}: no other case')
    added = ''.join(f' {name}{{{text}}}' for name, text in cases)
    return message[:position] + added + message[position:]


packs = sorted((ROOT / 'lib/l10n/translations').glob('*.json'))
require(len(TEXTS) == 70 and len(packs) == 70, f'{len(TEXTS)} languages for {len(packs)} packs')
require(set(INTERFACE) == set(TEXTS), 'interface texts for other languages')
updates = {}
for path in packs:
    language = path.stem
    require(language in TEXTS, f'{language}: no texts')
    texts = TEXTS[language].split('\n')
    require(len(texts) == len(FIELDS), f'{language}: {len(texts)} texts for {len(FIELDS)} fields')
    for field, text in zip(FIELDS, texts, strict=True):
        require(text.strip() == text and text and not set(text) & set("{}'#<>"), f'{language}: invalid {field}')
    interface = INTERFACE[language].split('\n')
    require(len(interface) == len(INTERFACE_KEYS), f'{language}: {len(interface)} texts for {len(INTERFACE_KEYS)} options')
    for (key, _), text in zip(INTERFACE_KEYS, interface, strict=True):
        require(text.strip() == text and text and not set(text) & set("{}'#<>"), f'{language}: invalid {key}')
    pack = json.loads(path.read_text(encoding='utf-8-sig'))
    added = {key for key, _, _ in KEYS} | {key for key, _ in INTERFACE_KEYS}
    arb = {key: value for key, value in pack['arb'].items() if key not in added}
    for key, cases in SELECTS:
        require(key in arb, f'{language}: no {key}')
        arb[key] = with_cases(arb[key], [(name, texts[index]) for name, index in cases], f'{language}.{key}')
    for key, anchor, index in KEYS:
        require(anchor in arb, f'{language}: no {anchor}')
        ordered = {}
        for existing, value in arb.items():
            ordered[existing] = value
            if existing == anchor:
                ordered[key] = texts[index]
        arb = ordered
    for (key, anchor), text in zip(INTERFACE_KEYS, interface, strict=True):
        require(anchor in arb, f'{language}: no {anchor}')
        ordered = {}
        for existing, value in arb.items():
            ordered[existing] = value
            if existing == anchor:
                ordered[key] = text
        arb = ordered
    pack['arb'] = arb
    updates[path] = json.dumps(pack, ensure_ascii=False, indent=2) + '\n'
for path, content in updates.items():
    path.write_text(content, encoding='utf-8')
print(f'Added the stealth and network messages ({len(FIELDS)} texts) and the protocol options '
      f'({len(INTERFACE_KEYS)} texts) to {len(updates)} language packs.')
