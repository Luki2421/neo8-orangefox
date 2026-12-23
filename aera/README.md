# AERA dla realme Neo8 — eksperyment kompilacji

## Stan aktualny (23.12.2026)

- Gałąź `aera-neo8-sync`, workflow `.github/workflows/aera-build.yml` (ręcznie lub
  automatycznie po pushu zmian w `aera/**`). Obraz: artefakt
  `aera-development-image-unreviewed`, przechowywany 7 dni.
- Potwierdzone na telefonie (obraz z 327f379, 12.12.2026): start, dotyk, odszyfrowanie
  z kolejnym startem HAL-i szyfrowania, Wi-Fi, hook restartu (logi z 45 s i 147 s);
  dźwięk z głośnika działa, ale to eksperyment.
- Potwierdzone 15.12.2026: odszyfrowanie z wartościami KeyMint tylko ze stocka (obrazy
  680e2c1 i 4c02e4d).
- Do potwierdzenia na telefonie: krótszy start Wi-Fi (`neo8-wlan-mac`), Format Data po
  ZIP-ie, który przepisuje Super (łatka 0013), i przy zajętym /data (łatka 0015),
  instalacja ZIP-a po Format Data bez restartu (łatka 0014), zachowanie AERA po
  instalacji ROM-u, ADB sideload, oczekiwanie hooka na start sterownika Wi-Fi, restart
  po instalacji ZIP, backup i przywracanie partycji Super (łatka 0012).
- Domyślnie Wi-Fi startuje dopiero na żądanie (rozgrzewanie: plik `AERA/wifi-prewarm`).
  persist: do zapisu w vold (Weaver/TEE), tylko do odczytu w chroocie audio.
- Logi: `AERA/logs/neo8-before-reboot.log` (+ `.prev.log`), `AERA/logs/lastrecoverylog.log`,
  w recovery `/tmp/neo8-crypto-hal.log` i `/tmp/neo8-wifi-service.log`.
- Niżej: dziennik zmian, od najstarszych.

Bazą sprzętową jest **TWRP 1.1**, commit
`2b2981897893068276cef8040dca9171f53e9c9a`, oraz działający obraz
`TWRP_Neo8_1.1_nullguard_TEST.img` dostarczony przez użytkownika.
Rdzeń recovery i interfejs pochodzą z AERA Android 16.
Nazwa repozytorium nie oznacza użycia rdzenia OrangeFox w tej kompilacji.

**Kompilacja neo8-ci-9 została sprawdzona na telefonie:** uruchamianie, dotyk,
odszyfrowanie wzorem, dostęp do plików, restart do systemu i kopia DTBO B.
Przywracanie kopii nie zostało potwierdzone. Kolejna zmiana Wi-Fi jest
eksperymentalna i wymaga osobnego sprawdzenia na urządzeniu.

## Baza i poprawka uruchamiania

Workflow pobiera publiczne wydanie TWRP 1.1, sprawdza SHA-256 i odtwarza
poprawkę skryptem dostarczonym z działającym obrazem. Wynik musi mieć SHA-256:

`80b0cbb97a969b4df1ec4c9e51056c4a6433e3536364e987666186f3c5fd7573`

Lokalnie odtworzono ten obraz z identycznym hashem. Poprawka zmienia tylko
`system/bin/recovery`. Ten plik służy do identyfikacji wzorca — AERA kompiluje
własny plik wykonywalny. Nie stosujemy offsetów instrukcji TWRP do AERA.
W przypiętej wersji AERA nie ma podatnej funkcji `TWFunc::Init_Recovery`.
Nie stanowi to gwarancji braku innych błędów startu.

## Integracja

- Zachowane parametry partycji, obraz v4 bez kernela i limit 100 MiB z Neo8.
- Konfiguracja AERA dla realme GT8 Pro (`lafa`) pomaga w doborze flag AERA;
  nie kopiujemy z niej sterowników, rozmiarów partycji ani konfiguracji ekranu.
  Jedyny przeniesiony kod to ochrona termiczna (sekcja z 12.12.2026).
- `prepare.py` porównuje rzeczywiste miejsca docelowe plików urządzenia z
  działającym ramdiskiem i odtwarza różniące się pliki obecne w obu bazach.
  Lokalnie odtworzył 107 plików, a także pobrał fstab z wzorca.
  Pliki drzewa nieobecne we wzorcu są raportowane i pozostają w drzewie,
  z wyjątkiem aktywnych manifestów VINTF opisanych poniżej;
  wynik nie jest wierną kopią całego ramdisku TWRP.
- Decrypt.cpp, KeyStorage.cpp i Weaver1.cpp pochodzą z bazy Neo8.
  Dodano brakujące API kopii SQLite do AERA oraz kontrolę zatrzymania usług.
- Kopia bazy keystore jest tworzona w `/tmp`, z uwzględnieniem WAL.
  Wyłączono `ro.crypto.metadata_init_delete_all_keys.enabled` w konfiguracji.
- Zachowano krótki czas oczekiwania na DRM przed startem recovery.

Główne rewizje są zapisane w `sources.lock.json`. Pozostałe zależności AERA
są pobierane zgodnie z manifestem; pełny zestaw rzeczywistych rewizji jest
zapisywany przez workflow w `resolved-manifest.xml`.

## Weryfikacja i kompilacja

Lokalnie sprawdzono odtworzenie obrazu wzorcowego, nakładanie patchy na
przypięte źródła AERA, zatrzymanie i ponowny start usług przy błędach oraz
kopiowanie SQLite z WAL bez zmiany wejściowej bazy i jej plików pomocniczych.
Test usług używa atrapy Androida i nie testuje odszyfrowania telefonu.

Workflow `.github/workflows/aera-build.yml` uruchamia pełną kompilację na
gałęzi `aera-neo8-experimental`. Logi i manifest pozostają jako artefakty.
Jeśli kompilacja oraz inspekcja obrazu się powiodą, osobny artefakt zawiera
`AERA-Neo8-experimental.img`. Nie ma automatycznego flashowania ani publikacji
wydania oznaczonego jako działające.

Do sprawdzenia na dalszych etapach: zgodność API całego Androida podczas
kompilacji, kolejność inicjalizacji AERA i KeyMint, dostępność właściwości
zainstalowanego systemu, wszystkie zależności HAL oraz dotyk i PIN na Neo8.

## Stan prób z 14 października 2026

Pierwsza próba zakończyła się sygnałem wyłączenia runnera i kodem 143.
Druga przeszła przygotowanie źródeł i testy, ale etap kompilacji zakończył
się niepowodzeniem o 15:14 UTC. Zadanie utknęło w `Complete job`, a GitHub
nie udostępnił końcowego logu podczas sprawdzania o 15:36 UTC. Nie ustalono
przyczyny tej drugiej awarii; nie ma zweryfikowanego obrazu AERA.

Kolejna konfiguracja zapisuje diagnostykę źródeł przed kompilacją oraz
próbkuje RAM i miejsce na dysku w logu na żywo. Używa jednego zadania
kompilatora i ogranicza cel pamięci GC Go do 10 GiB (to nie twardy limit RAM).
Zmiany mają zmniejszyć obciążenie i zapewnić dane do diagnozy; nie dowodzą,
że wcześniejszą przyczyną był brak pamięci. Nowe uruchomienie zastępuje
poprzednią aktywną próbę na tej samej gałęzi.

Źródła:

- https://github.com/MissMyTime/twrp_device_sm8850/releases/tag/1.1
- https://github.com/AERA-Recovery/android_bootable_recovery
- https://github.com/AERA-Recovery/android_device_realme_lafa-AERA

## Poprawki po próbie na telefonie z 15 października 2026

Kompilacja 38605341457 zakończyła się powodzeniem, ale na telefonie recovery
pozostawało na ekranie startowym, a restart z menu nie kończył się restartem.
Dotyk i ADB działały. Logi i spakowany obraz potwierdziły następujące problemy:

- Konflikty aktywnych manifestów VINTF (m.in. Gatekeeper) i deklaracja urządzenia
  w przestrzeni framework. Przygotowanie przywraca manifesty z obrazu TWRP 1.1
  nullguard o sprawdzonym SHA, usuwa dodatkowe aktywne fragmenty i przenosi
  deklarację fastboot do vendor. AERA nadal generuje własny fragment keystore2.
- Brak plików task_profiles wymaganych przez logd. Konfiguracja cgroups i profili
  jest teraz odtwarzana z tego samego obrazu wzorcowego.
- Kod APEX odczytywał rozmiar po zamknięciu deskryptora, co skutkowało błędem
  przepełnienia. Patch pobiera rozmiar przez fstat przed zamknięciem, używa
  przydzielonego numeru loop i sprząta deskryptory oraz loop po błędach.

Dodano logi początku i końca konfiguracji partycji oraz wywołania Decrypt_Data.
Nie dowiedziono jeszcze, że te poprawki usuwają całe zatrzymanie inicjalizacji.
Odszyfrowanie, restart i pozostałe błędy usług wymagają ponownej próby na Neo8.

Lokalnie przeszły przygotowanie przypiętych źródeł, testy konfiguracji (także
celowo błędnych danych), 10 scenariuszy kodu APEX z atrapami wywołań systemowych
oraz test zatrzymywania usług. Ponowne lokalne uruchomienie testu kopii SQLite
było zablokowane brakiem nagłówka sqlite3.h; workflow instaluje libsqlite3-dev
i nadal wymaga przejścia tego testu. Testy hosta nie zastępują kompilacji Androida
ani próby na telefonie.

Przed udostępnieniem obrazu workflow sprawdza również konfigurację w gotowym
ramdisku i zapisuje runtime-validation.json. Walidator wykrywa brak profili,
konflikty instancji HAL i niewłaściwe przestrzenie manifestów; nie zastępuje
pełnej walidacji zgodności libvintf ani testu uruchomienia usług.

## Korekta po kompilacji 38777203358

Pełna kompilacja i wszystkie testy źródeł (w tym SQLite/WAL) przeszły.
Kontrola ramdisku zatrzymała publikację obrazu: moduł fastboot AERA dodawał
ponownie swój fragment VINTF do system/etc, mimo przeniesienia kopii urządzenia
do vendor/etc. Patch 0005 usuwa wyłącznie automatyczne dołączanie tego fragmentu;
deklaracja urządzenia pozostaje w vendor, a binarium usługi i init_rc pozostają
włączone. Przypięto rewizję hardware/interfaces, na której wystąpił błąd.
Walidator gotowego obrazu pozostaje obowiązkowy.

## Ponowny przegląd inicjalizacji i restartu

Kod gui_init uruchamia StartAeraUiEarly w osobnym wątku przed synchronicznym
Setup_Fstab_Partitions i Decrypt_Data. Konstruktor Keystore czeka bez limitu
na usługę keystore2. Wynik wyboru restartu z wczesnego UI jest odbierany później
przez główny wątek. Wyjaśnia to możliwość działającego dotyku i ekranu restartu
przy zablokowanej inicjalizacji. Bez stosu wątków z telefonu nie potwierdzono
dokładnego wywołania, na którym zatrzymał się stary obraz.

Log kernela zawiera także odmowy binder z hal_fastboot_default do recovery
przy permissive=0. Serwis fastboot z hardware/interfaces używał tej pierwszej
domeny, a servicemanager i pozostałe HAL recovery używają recovery. Patch 0006
dopasowuje seclabel wyłącznie tego serwisu recovery; nie zmienia globalnego
trybu SELinux, UID, grup ani pliku wykonywalnego. Poprawka manifestu sama nie
usuwała tej odmowy. Działanie fastbootd wymaga ponownego testu na telefonie.

Nie zmieniono nieograniczonych oczekiwań Binder ani ścieżki restartu w ciemno.
Nowe logi startu mają rozróżnić powrót z odszyfrowania od dalszej blokady.
Sukces kompilacji i kontroli ramdisku nadal nie potwierdza odszyfrowania PIN-em.

## Zawieszenie po podaniu blokady w neo8-ci-8

Nowe logi z telefonu potwierdzają powodzenie odszyfrowania metadanych i powrót
z początkowego Decrypt_Data. Recovery działa po pominięciu blokady. Przy próbie
odszyfrowania użytkownika Weaver zgłasza błąd getConfig, OMAPI czeka na
android.hardware.secure_element.ISecureElement/eSE1, a transport nie ma usługi
OMAPI. NFC dodatkowo kończy się błędem brakującego android.hardware.nfc-V1-ndk.so.

Przygotowanie kopiowało z obrazu wzorcowego tylko pliki o nazwach obecnych już
w drzewie dawcy. W efekcie odtwarzało init rc wskazujący na
neo8-secure-element-launcher.sh, lecz pomijało sam skrypt, prywatny zestaw ABI,
część bibliotek transportu i zestaw TA pod system/etc/neo8-firmware.
secure_element_bundle.py dodaje teraz jawnie wybrane 61 plików z obrazu
nullguard o sprawdzonym SHA: skrypt i rc, 11 prywatnych bibliotek, 7 bibliotek
transportu, konfigurację TA i 40 fragmentów firmware czterech TA.
Nie kopiuje ogólnych bibliotek systemowych ani binarium recovery z TWRP.

Test odrzuca brak każdego składnika, złą zawartość biblioteki oraz błędny typ
lub tryb pliku skryptu. Kontrola gotowego ramdisku porównuje ten sam zestaw
z obrazem wzorcowym przed zachowaniem artefaktu. Nie jest to test działania
linkera Androida, komunikacji z eSE ani poprawności odszyfrowania na telefonie.

Oczekiwanie getConfig w kodzie dawcy ma 80 prób; na telefonie pojedyncza próba
HAL wykonuje 12 ponowień po około sekundzie. Awaria transportu może więc
wyglądać jak zawieszenie trwające około 16 minut. Ta poprawka uzupełnia brakujące
pliki; nie zmienia algorytmu odszyfrowania ani liczby prób uwierzytelnienia.
Log klasyfikuje blokadę jako pattern (typ 1); typ blokady należy potwierdzić
przy kolejnej próbie, jeżeli użytkownik rzeczywiście korzysta z PIN-u liczbowego.


## Wi-Fi po sprawdzeniu neo8-ci-9

W gotowym obrazie brakowało skompilowanego backendu WLAN, usługi init oraz
programów wpa_supplicant/wpa_cli/dhcptool w ścieżkach AERA. Z telefonu otrzymano
listę montowań bez vendor/odm/vendor_dlkm/system_dlkm oraz listę modułów bez
cnss_plat_ipc_qmi_svc, icnss2 i qca_cld3_wcn7750. Sam komunikat „unavailable”
wynikał z wyłączonej flagi kompilacji; brak modułów nie dowodzi awarii sprzętu.

Zmiana włącza AERA_ENABLE_WLAN i backend nl80211. Usługa uruchamia się dopiero
po żądaniu z UI; korzysta z loadera i klienta HAL z obrazu referencyjnego.
Partycje zainstalowanego systemu montuje tylko do odczytu pod /tmp/aera-wifi.
Nie zasłania całych /vendor ani /odm. Wyłącznie podkatalogi etc/wifi otrzymują
powiązania z konfiguracją stock, a biblioteki stock są wskazywane przez
LD_LIBRARY_PATH tylko procesom Wi-Fi. Istniejące montowanie persist pozostaje;
przy jego braku skrypt próbuje montowania nazwanego persist tylko do odczytu.
Nie ma zapisu obrazu partycji, formatowania ani kopiowania bazy sieci Androida.

wpa_supplicant korzysta z konfiguracji i gniazd w /tmp/recovery. Cały loader
ma limit 100 s (+5 s do wymuszenia zakończenia), a UI oczekuje do 120 s na
odpowiedź gniazda. Przedwczesne zakończenie usługi kończy oczekiwanie błędem.
Init zarządza grupą procesów usługi, w tym potomnymi HAL i CNSS. Firmware jest
wyszukiwany dodatkowo w osobnych montowaniach; katalogi kryptograficzne i
pakiet Secure Element z kompilacji 9 pozostają bez zmian.

Testy hosta obejmują rzeczywiste funkcje powłoki z atrapą insmod: kolejność
zależności, wpisy modules.dep z i bez ścieżek, brak zależności, błąd insmod,
cykl, współdzielone zależności, zagnieżdżone pliki i nazwę modułu wlan przy ponownym włączeniu. Walidator gotowego obrazu sprawdza obecność
backendu WLAN, wykonywalnych programów, dokładną konfigurację, helper HAL,
ścieżki firmware oraz pojedynczą usługę supplicant. Te kontrole nie sprawdzają
ABI bibliotek zainstalowanego systemu ani działania radia. Skanowanie,
połączenie, DHCP i ponowne włączenie wymagają próby na Neo8.

Logi nowej próby: /tmp/neo8-wifi-service.log, /tmp/neo8-wifi-loader.log,
/tmp/dhcptool.log oraz /tmp/recovery.log (wyjście supplicanta jest w
/tmp/neo8-wifi-service.log).

## Wi-Fi: poprawka po teście kompilacji 11

Logcat potwierdza start HAL bez poprzedniej awarii Bindera, ale pierwsze
`IWifi.start()` kończy się błędem po około 20 sekundach. W osobnej sesji
`wifi11-kernel.txt` pokazuje `Driver Loading Timed-out!!` w 84,958 s,
rozłączenie CNSS w 84,965 s i dopiero `FW ready event received` w 90,621 s.
Inicjalizacja sterownika postępuje jeszcze po zakończeniu loadera. Wcześniej
widać oczekiwanie na DMS QMI, a następnie przejście na domyślny MAC.

Loader ponawia wyłącznie błąd `IWifi.start` (kod 3 przypiętego helpera),
maksymalnie do trzech prób z odstępem 8 sekund. Pozostaje przy życiu między
próbami, dzięki czemu init nie kończy przedwcześnie jego procesów HAL/CNSS.
Inne błędy nadal przerywają uruchamianie. Całość nadal ogranicza istniejący
timeout 100 sekund. Testy hosta obejmują opóźniony sukces, wyczerpanie prób
i błędy, których nie należy ponawiać. Skuteczność na telefonie wymaga testu;
sam komunikat gotowości firmware nie potwierdza jeszcze połączenia Wi-Fi.

## Wi-Fi: poprawka po teście kompilacji 10

Logcat z telefonu z 2026-10-17 pokazał, że HAL i klient otwierają
`/dev/vndbinder`, a HAL kończy się `SIGABRT` przy rejestracji
(`Failed to register wifi HAL`, `result=-129`). Loader nadawał obu procesom
taką samą kolejność bibliotek jak CNSS: stock vendor przed systemem recovery.

HAL AIDL i klient otrzymują teraz osobną ścieżkę z `/system/lib64` oraz
`/system_ext/lib64` przed bibliotekami stock vendor/odm, zgodnie z kolejnością
w skrypcie referencyjnym. CNSS zachowuje vendor jako pierwsze źródło bibliotek.
Ścieżki są ustawiane tylko dla tych procesów. Test hostowy uruchamia funkcje
wygenerowanego loadera z atrapami programów i sprawdza ich środowiska.
Naprawa rejestracji HAL oraz działanie radia wymagają ponownego testu na telefonie.

## USB i StrongBox: wspólna poprawka po logach kompilacji 11

W `wifi11-kernel.txt` akcję ADB uruchamiają kolejno ogólny init AERA
(16,657 s) oraz init urządzenia (16,680 s). Druga próba zgłasza istniejący
symlink i zajęty UDC. Konfiguracja urządzenia przejmuje wszystkie przełączenia
configfs i montowania FunctionFS. Ogólny init zachowuje tworzenie gadżetu,
usługi adbd/fastbootd oraz uruchamianie tych usług. Przed zmianą deskryptorów
i dowiązań UDC jest odłączany. Tryb `none` zatrzymuje obie usługi i czyści
sygnały gotowości. MTP i MTP+ADB czekają na `sys.usb.ffs.mtp.ready=1`, które
przypięty MtpDescriptors.cpp ustawia po zapisaniu deskryptorów i ciągów znaków.
Sam sygnał gotowości ADB nie wystarcza do podłączenia obu funkcji.

W tej sesji jądra StrongBox kończy się kodem 1 i jest ponownie uruchamiany.
Wpis entrypoint wskazuje program z `/odm` na dm-11. Osobna sesja logcat
pokazuje natomiast udane `sendRootOfTrust` oraz dostępność STRONGBOX;
nie jest to podstawa do wyłączania tej usługi ani uznania jej za zbędną.
Nie mamy komunikatu wyjaśniającego kod 1 z nieudanej sesji.

Nowy launcher uruchamia kopię programu z referencyjnego obrazu w
`/system/bin/neo8-strongbox-service`, z bibliotekami vendor w osobnym
`/system/lib64/neo8_strongbox`. Wybór tego programu i jego zależności
DT_NEEDED nie zależy już od zasłonięcia `/odm` partycją stock. Biblioteki
systemowe AERA zachowują pierwszeństwo, w tym Binder. Stderr jest zapisywany
w `/tmp/neo8-strongbox.log` z uprawnieniami 0600. Klasa, użytkownik, grupy,
capabilities, etykieta SELinux i moment startu usługi pozostają jak w referencji.
To korekta źródła plików i diagnostyki, a nie potwierdzenie usunięcia każdej
możliwej przyczyny kodu 1. Biblioteki ładowane dynamicznie, komunikacja z SE
oraz zgodność ABI wymagają próby na telefonie.

Testy hosta sprawdzają 12 przejść trybów USB, obie kolejności gotowości
MTP/ADB, przejście bezpośrednie, brak podwójnych montowań, zależności ELF,
brakujące pliki i środowisko launchera. Po kompilacji osobna bramka sprawdza
zależności StrongBox w rzeczywistym gotowym obrazie. Pakiet Secure Element
z działającej kompilacji 9 pozostaje bez zmian. Zmiany nie modyfikują danych,
kluczy użytkownika, manifestów kryptograficznych ani fstab. Nowy obraz wymaga
sprawdzenia odszyfrowania wzorem, ADB/MTP, fastbootd oraz Wi-Fi na Neo8.

## busybox

Menedżer wtyczek AERA pobiera katalog przez `busybox wget`, a test sieci używa `busybox ping`; obraz nie miał busyboxa. `aera/wifi/busybox-arm64` to statyczny BusyBox v1.36.1 (osm0sis, NDK, GPL-2.0) z https://github.com/Magisk-Modules-Repo/busybox-ndk, commit ad6700620120e3c475df05b0f8bfa7a40e741ee0, sha256 c629fce4b0dd3ba9775f851d0941e74582115f423258d3a79800f2bd11d30f5c. Trafia do obrazu jako `/system/bin/busybox`.

## APEX i ponowne podłączenie MTP

Patch `0009` rozpoznaje ext4 lub EROFS po sygnaturze superbloku wypakowanego
APEX i montuje obraz tylko do odczytu. Nieznany format lub niepełny odczyt
kończy się jawnym błędem przed podłączeniem pliku do urządzenia loop.
To usuwa założenie, że każdy APEX jest ext4; rzeczywisty format `tzdata`
na telefonie musi jeszcze zostać potwierdzony w nowym logu.

Od 12.12.2026 obraz jest budowany bez APEX (`TW_EXCLUDE_APEX`), więc kod
łatek `0003` i `0009` nie jest kompilowany. Łatki i ich testy zostają na wypadek
powrotu APEX.

Patch `0008` zeruje `sys.usb.ffs.mtp.ready` przed zamknięciem endpointów
lub uchwytu kontrolnego oraz przed zapisaniem nowych deskryptorów.
Gotowość wraca dopiero po udanym zapisie deskryptorów i ciągów znaków.
Usuwa to nieaktualny stan gotowości w 800-milisekundowej przerwie restartu
MTP, podczas której ADB może już być gotowe. Poprawia również `bcdVersion`
deskryptora Microsoft OS z 0x0001 na 0x0100.

Testy hosta wykonują zmienione funkcje C++: 28 scenariuszy APEX oraz
8 scenariuszy zapisu deskryptorów MTP, zamykanie endpointów i ponowne
połączenie. Nie emulują sterownika USB ani montowania na Neo8. Próba na
telefonie powinna objąć start bez kabla i z kablem, kilkukrotne odpięcie
i podpięcie przy włączonym MTP/ADB oraz przesłanie pliku w obie strony.

## Aktualizacja źródeł AERA — 19.10.2026

Rdzeń recovery został zaktualizowany z `f2ce8f70` do `a0d165f1`
(42 commity, najnowszy z 18.10.2026), a manifest z `250b38ee` do `4b0611ad`.
Nowy manifest pobiera również biblioteki `external/libsmb2` i `external/libssh2`
wymagane przez nową obsługę SMB/SFTP. Rewizje vold, hardware/interfaces
i vendor/recovery sprawdzono na gałęzi `aera-16.0`; nie uległy zmianie.

Zachowano dotychczasowe poprawki Neo8, w tym Wi-Fi, BusyBox, certyfikaty,
KGSL, USB/MTP, APEX i StrongBox. Patch `0004` dopasowano do nowego kontekstu
w `Setup_Fstab_Partitions`; dodaje te same komunikaty diagnostyczne i zachowuje
nową logikę upstream dla urządzeń bez szyfrowania. Pozostałe łatki recovery
stosują się bez zmian. Workflow i `sources.lock.json` wskazują te same nowe
rewizje. Pełna kompilacja i weryfikacja obrazu są wykonywane przez Actions;
działanie nowej bazy nadal wymaga testu na Neo8.

## Instalacja OTA i odmontowanie vendor — 21.10.2026

Patch `0010` usuwa blokadę `Failed to unmount Vendor` przed uruchomieniem
instalatora payload A/B. Typ ZIP jest wybierany raz, po otwarciu i opcjonalnej
weryfikacji podpisu. Zarówno warunek odmontowania, jak i właściwy instalator
korzystają z tego samego wyboru. ZIP zawierający `update-binary` zachowuje
pierwszeństwo przed payloadem i dotychczasowy wymóg odmontowania.
Nie zmieniamy ustawienia użytkownika `TW_UNMOUNT_VENDOR` globalnie.

Dla payload A/B pozostaje montowanie aktywnego vendor na potrzeby backuptool,
tak jak w działającym TWRP 1.1; zapis aktualizacji obsługuje istniejący updater.
Poprawka nie zmienia wyboru slotu, kontroli zgodności, weryfikacji podpisu,
mechanizmu Virtual A/B ani ochrony recovery/ABL.

Gdy odmontowanie `/vendor` lub `/odm` jest rzeczywiście wywołane, najpierw
usuwane są montowania pod nimi, od najgłębszych. Adaptacja rozwiązania TWRP
celowo używa tylko zwykłego `umount2`: zajęty punkt powoduje błąd, a nie
pozorny sukces przez lazy/force unmount. Log zawiera listę punktów i zachowany
kod errno. Nie zatrzymujemy automatycznie usług kryptograficznych ani Wi-Fi;
proces nadal używający partycji może więc zablokować instalację legacy.
Montowania Wi-Fi pod `/tmp/aera-wifi` nie są usuwane przez tę funkcję.

Test hosta `test_install_mounts.py` wykonuje funkcje C++ z nałożonej łatki:
56 kombinacji typów ZIP, ustawienia i stanu vendor oraz scenariusze montowań
zagnieżdżonych, EBUSY, znikającego punktu, błędu odczytu tabeli i zachowania
errno. Kontroluje też, że `/vendor_dlkm`, `/data` i chroniony `/system` nie
zostają objęte nowym sprzątaniem. Test jest bramką workflow przed kompilacją.
To nie zastępuje próby instalacji konkretnego ROM-u na Neo8; zgłoszony ZIP
nie został udostępniony do sprawdzenia jego zawartości.

## update_engine_sideload — 21.10.2026

Instalacja OTA z recovery kończyła się na `CANNOT LINK EXECUTABLE
"/system/bin/update_engine_sideload": cannot locate symbol
...MetadataBuilder26GrowBlockDevicesToLiveSize...`. Obraz zawiera `liblp.so` z
referencyjnego TWRP 1.1, a AERA budowało własny `update_engine_sideload` z nowszych
źródeł, który wymaga nowszego `liblp`. Teraz do drzewa urządzenia trafia
`update_engine_sideload` z referencji (ta sama para co `liblp.so`; obsługuje
`--payload`, `--offset`, `--headers`, `--status_fd`, czyli to, czego używa AERA).

`ota_sideload.py` sprawdza spakowany obraz: plik musi być bajt w bajt binarką
referencyjną (gdyby build AERA wygrał kopiowanie, build kończy się błędem), a
wszystkie biblioteki `DT_NEEDED` oraz wszystkie silne symbole niezdefiniowane muszą
rozwiązywać się w bibliotekach obrazu. `test_ota_sideload.py` sprawdza ten checker
na obrazie referencyjnym i na zepsutych wariantach. Zapis OTA na telefonie nadal
wymaga próby na Neo8.

## regulatory.db — 21.10.2026

Log jądra: `platform regulatory.0: Direct firmware load for regulatory.db failed` i
`cfg80211: failed to load regulatory.db`. Bez bazy sterownik WCN7750 pracuje w świecie
domeny regulacyjnej `00`. Obraz dostaje teraz `regulatory.db` i `regulatory.db.p7s`
z pakietu `wireless-regdb` runnera w `/etc/firmware/` (ten katalog jest już w
`firmware_directories` ueventd). `regdb.py` sprawdza nagłówek `RGDB` i podpis DER;
`verify_runtime_image.py` sprawdza oba pliki w spakowanym obrazie. Czy jądro przyjmie
podpis, widać dopiero w `dmesg` na telefonie (brak linii `failed to load regulatory.db`).

## Wygaszanie ekranu i blokada — 24.10.2026

Donorowy `BoardConfig.mk` z TWRP ustawia `TW_NO_SCREEN_TIMEOUT := true`. W AERA ta flaga
zamienia `AeraScreenTimer` (`Blank`, `Wake`, `CheckTimeout`) w puste funkcje i ukrywa
ustawienie czasu wygaszania. Krótkie naciśnięcie zasilania przełączało więc UI na ekran
blokady, ale podświetlenie nigdy nie gasło. `prepare.py` usuwa tę flagę
(`screen_config.py`). `TW_NO_SCREEN_BLANK := true` zostaje: ekran gaśnie przez jasność 0
na `TW_BRIGHTNESS_PATH`, bez blankowania framebuffera. Po zmianie obowiązuje domyślny
czas wygaszania AERA (60 s), a jego zachowanie na panelu Neo8 wymaga próby na telefonie.

## Synchronizacja źródeł AERA — 24.10.2026

Recovery: `a0d165f` → `3cf9c3d` (2026-10-24, 33 commity), manifest: `4b0611ad` → `aabd43b`
(nowe projekty `aera_qrtr`, `aera_rmtfs`, `aera_tqftpserv` dla opcjonalnego internetu
komórkowego; flaga `AERA_ENABLE_MOBILE_DATA` nie jest ustawiona), vendor/recovery:
`7b4e413` → `6eb0b57`. `system/vold` i `hardware/interfaces` bez zmian.

Wszystkie łatki (0002–0004, 0007–0010) nakładają się bez zmian na nowy recovery,
`prepare.py` przechodzi na pełnym drzewie, a testy hosta przeszły: SQLite WAL, service
stop, runtime config, Secure Element, Wi-Fi, USB/StrongBox, sideload, ekran, APEX (28),
MTP (8) i instalator (56). Kompilacja Androida i próba na telefonie wciąż konieczne;
zmiany Wi-Fi z upstreamu (statyczne IP, DHCP, trasy) nie były testowane z naszym
uruchamianiem supplicanta na żądanie.

## Synchronizacja źródeł AERA — 11.11.2026

Recovery: `3cf9c3d` → `42ed6b6` (2026-11-07, 50 commitów: m.in. ukryte i ręczne sieci
Wi-Fi, naprawy ADB sideload i payload OTA, zwalnianie montowań przed flashowaniem ZIP,
opcjonalny odcisk palca i blokada ekranu, KernelSU 3.3.1), vendor/recovery:
`6eb0b57` → `1f4b6e1` (5 commitów). Manifest, `system/vold` i `hardware/interfaces`
bez zmian w upstreamie.

Wszystkie łatki nakładają się bez zmian na nowy recovery, `prepare.py` przechodzi
(107 plików z referencji), a testy hosta przeszły: SQLite WAL, service stop, runtime
config, Secure Element, Wi-Fi, USB/StrongBox, sideload, ekran, APEX (28), MTP (8)
i instalator (56). Lokalnie użyto zastępczego `regulatory.db`; CI bierze prawdziwy
z `wireless-regdb`. Nowe funkcje upstreamu typu opt-in (odcisk palca, EFISP, zależności
w RAM, kompresja) nie są włączone. Kompilacja Androida i próba na telefonie wciąż
konieczne; zmiany Wi-Fi i instalatora ZIP z upstreamu nie były testowane na Neo8.

## Wi-Fi: rozgrzewanie po odszyfrowaniu — 15.11.2026

Zgłoszenie: Wi-Fi włącza się około minuty. Log loadera z kompilacji 30 (bez
znaczników czasu) pokazuje poprawne moduły i `cnss-daemon`, nieudane pierwsze
`IWifi.start` (`Status(-8)`, firmware jeszcze niegotowy), 8 s przerwy i udaną
drugą próbę z `wlan0 ready after 1s`. Czas zajmuje zimny start firmware'u, którego
recovery nie skróci; zmiana samych prób dałaby kilka sekund.

`init.neo8-wifi.rc` po `twrp.decrypt.done=true` uruchamia jednorazowo
`neo8-wifi-prewarm.sh`. Skrypt wysyła to samo żądanie co UI
(`sys.aera.wlan.up=1`), więc uruchomienie przebiega dotychczasową usługą, a UI
zastaje ją aktywną i czeka tylko na gniazdo supplicanta. Loader nadal nie startuje
przy uruchomieniu recovery ani przed odszyfrowaniem; bez odszyfrowania pozostaje
start na żądanie. Od 14.12.2026 to opt-in (plik `AERA/wifi-prewarm`, sekcja niżej). Dawniej wyłączenie: pusty plik `AERA/no-wifi-prewarm` w pamięci
wewnętrznej. Logi usługi i prób HAL mają teraz czas `uptime`.

Skutek uboczny: po odszyfrowaniu partycje systemu są zamontowane tylko do odczytu
pod `/tmp/aera-wifi`, moduły WLAN i KGSL załadowane, radio włączone — także gdy
Wi-Fi nie jest używane. To ten sam stan co po ręcznym włączeniu Wi-Fi.

Testy hosta: 7 scenariuszy prawdziwego skryptu (znacznik wyłączenia, usługa już
aktywna, brak pamięci) oraz kontrola, że jedynymi wyzwalaczami są żądanie UI i
zakończone odszyfrowanie. Nie sprawdzono na telefonie: czasu do gotowości,
wpływu na odszyfrowanie, instalacji OTA/ZIP z aktywnym Wi-Fi ani zużycia energii.

## Neo8 speaker audio (experimental)

AERA's media features (browser, media player, streams, games) send 48 kHz stereo PCM to
`/system/bin/aera-audio-bridge`. The Neo8 build ships one (`aera/audio`):

- Nothing runs at boot. The first media session starts the bridge, which runs
  `neo8-audio-player.sh`: stock `vendor`, `vendor_dlkm`, `system_dlkm`, `odm`, `dsp` and
  `modem` are mounted **read-only** under `/tmp/aera-wifi`, the audio kernel modules are
  loaded, the ADSP is started and the stock `pd-mapper`, `audioadsprpcd` and `adsprpcd`
  run in a chroot under `/tmp`. The stock `agmplay` then plays the stream from a FIFO.
- The first start takes about 15–20 s; until then PCM is discarded. Later sessions
  reuse the running DSP and start in about 5 s.
- Volume follows AERA's volume keys (`/tmp/aera-audio-volume`, default 30 %), applied
  with a short ramp. It scales a ceiling of 80 % of full scale (no speaker calibration
  in recovery); put a number 1–100 into `/sdcard/AERA/audio-volume` to change the ceiling.
- A jitter buffer (60 ms start, drops only beyond 500 ms ahead) absorbs decoders that
  send in bursts; each session logs its underruns and dropped audio.
- Stereo follows AERA's rotation (`/tmp/aera-audio-rotation`): left channel = speaker
  at 0x34 (bottom), right = 0x35 (top); at rotation 90 the channels are swapped.
  `/sdcard/AERA/audio-channels` = `auto` (default), `normal` or `swap`.
  `sh /system/bin/neo8-audio-lr-test.sh` plays three beeps left, then three right.
- Log: `/tmp/neo8-audio-bridge.log`. If anything fails the bridge keeps accepting audio
  silently, like AERA's null bridge.
- Rebuild the helpers with `aera/audio/src/build.sh`; `aera/test_audio.py` checks the
  assets and the socket protocol.

## Synchronizacja źródeł AERA — 19.11.2026

Recovery: `42ed6b6` → `1cabc50` (20 commitów, tylko `aeraui`: kąt obrotu dla mostka
audio w `/tmp/aera-audio-rotation`, `AERA_SCREEN_W` z domyślnym 1080 jak dotąd, układy
poziome, terminal, wzór blokady, błędy startu przeglądarki, własność bufora przy
skalowaniu), `system/vold`: `36bb8ce` → `991a8f9` (opcjonalny
`ro.aera.crypto.legacy_layout`, domyślnie wyłączony — Neo8 go nie ustawia),
`vendor/recovery`: `1f4b6e1` → `0a060cf` (eksport `AERA_SCREEN_W`). Żaden z plików,
które łatamy, nie zmienił się w upstreamie; wszystkie łatki nakładają się, `prepare.py`
przechodzi (107 plików z referencji) i wszystkie testy hosta przechodzą.

Łatka 0010: log z telefonu pokazał `Cannot unmount child '/vendor/odm/etc/wifi':
Too many symbolic links (errno=40); leaving '/vendor' mounted`. Wiązania konfiguracji
Wi-Fi powstają pod ramdiskowym `/vendor`, a recovery montuje potem stockowy vendor na
nich; ścieżka przez jego dowiązanie `odm` zapętla się. Odmontowanie czyta teraz
`/proc/self/mountinfo` i zdejmuje tylko montowania leżące na aktywnym `/vendor`;
przykryte wiązania zostają (po zdjęciu vendora znów działają). Sprawdzone na prawdziwych
montowaniach w przestrzeni nazw (stary sposób: ELOOP, nowy: vendor odmontowany,
wiązania czytelne) i w `test_install_mounts.py`.

Wolne Wi-Fi (~30 s po odszyfrowaniu): `icnss2` czeka 2 × 10 s na adres MAC z usługi DMS
modemu, który w recovery jest wyłączony (`Unable to get MAC from DMS after retries`),
a HAL kończy pierwszą próbę po 20 s (`Driver Loading Timed-out`). Wymusza to drzewo
urządzenia (`use-nv-mac`); plik MAC tego nie omija. Sprostowanie z 23.12.2026: czekanie
da się pominąć bez modemu i bez zmiany jądra, zob. ostatnią sekcję.

## Z drzewa AERA dla GT8 Pro (lafa) — 12.12.2026

Porównanie z oficjalnym drzewem `AERA-Recovery/android_device_realme_lafa-AERA`
(`d4d1645`): ta sama platforma canoe, ale SM8850 zamiast SM8845, inny moduł KGSL
(jądro 6.12.23, Neo8 ma 6.12.69), inne Wi-Fi (PCIe, bez HAL), eSE NXP zamiast TMS.
Przeniesione są tylko dwie rzeczy niezależne od plików binarnych (`lafa_ports.py`):

- **Ochrona termiczna.** `aera/thermal/ThermalGuard.cpp` to bajt w bajt
  `thermalguard/ThermalGuard.cpp` z drzew lafa i infiniti (identyczne, SHA-256
  `2d81bf70…`). Budowana jako `neo8_thermal_guard`, bo manifest AERA synchronizuje
  też infiniti z modułem `aera_thermal_guard`. Co 3 s czyta strefy `cpu-*`, `cpullc-*`
  i `qmx-*`, a przy 78/83/90/97 °C obniża `scaling_max_freq` do 80/70/55/35 %
  (powrót poniżej 72/77/84/90 °C po 30 s) i przywraca tylko limity, które sama
  ustawiła. Usługa `neo8-thermal-guard` startuje po odszyfrowaniu, jak w lafa, ale jest
  `oneshot`: bez pasujących stref kończy się raz, zamiast restartować co 5 s.
  Na telefonie: `dmesg | grep aera-thermal-guard` i `getprop | grep aera.thermal`.
- **Bez APEX** (`TW_EXCLUDE_APEX := true`), jak w lafa. Na ROM-ie Neo8 AERA znajdowała
  tylko pakiet CTS shim; tzdata, ART i swcodec nie są tam w formie, którą umie
  załadować. W recovery.log powinno być `Apex is disabled in this build`.

`test_lafa_ports.py` sprawdza konfigurację drzewa i obrazu oraz kompiluje
`ThermalGuard.cpp` z `-Werror`; `verify_runtime_image.py` sprawdza gotowy obraz.

## Restart po instalacji i zawieszenia — 12.12.2026

Przy każdej instalacji ZIP AERA zatrzymuje usługi korzystające z partycji Super,
a potem uruchamia je ponownie (`partitionmanager.cpp`, ścieżka ZIP). Na Neo8 oznaczało
to także całe Wi-Fi: WPSS, sterownik i stockowy HAL (do minuty, HAL bywał w stanie D).
Restart w tym czasie mógł utknąć w wyłączaniu sterownika WLAN w jądrze: ekran z
ostatnim obrazem, martwy dotyk, pomaga tylko przytrzymanie przycisków. Zmiany:

- **Łatka 0012, rozmiary partycji.** AERA liczy rozmiary partycji Super przez prywatny,
  tymczasowy montaż tylko do odczytu (`aera::ReadOnlyPartitionStats`), a nie przez
  montowanie stockowego `/vendor` czy `/odm` na drzewach recovery. Upstream robi to tylko
  z opcją RAM runtime (`aera-runtime-stage`). Bez tego HAL-e z `/odm/bin/hw` (linki do
  `/vendor/odm` w ramdysku) uruchamiane w tym czasie brały pliki ze stockowej partycji.
  Przypadek z logu 19.11 (zablokowane odmontowanie przez bindy Wi-Fi) naprawił już
  `f575cf0`; teraz skan w ogóle nie zasłania tych katalogów.
- **Łatka 0012, Wi-Fi po instalacji.** `RestartDynamicServices` nie uruchamia ponownie
  `wpa_supplicant` (całego Wi-Fi) po instalacji, flashowaniu obrazu ani powrocie z
  fastbootd. Recovery pokazuje komunikat; Wi-Fi włącza się z ekranu Wi-Fi.
- **`/system/bin/beforereboot.sh`** (AERA uruchamia go w `Run_Before_Reboot`, przed
  odmontowaniem /data). Zatrzymuje przeglądarkę i gry (klienci GPU), dźwięk (strumień,
  potem demony DSP w chroocie), Wi-Fi (`ctl.stop`, potem cnss-daemon i HAL), wyłącza
  `wlan0` i odłącza własne montowania tylko do odczytu. Nic nie blokuje restartu: co
  może utknąć w jądrze, działa w tle z limitem czasu (razem maks. ok. 10 s). Zadania,
  które przeżyją SIGKILL, trafiają do logu ze stanem, `wchan` i stosem jądra. Log:
  `AERA/logs/neo8-before-reboot.log` (poprzedni: `.prev.log`).
- **Restart w trakcie startu sterownika Wi-Fi** (log z telefonu 12.12). Po odszyfrowaniu
  Wi-Fi startuje w tle; pierwsza próba (ok. 30 s) czeka ok. 20 s w sterowniku na adres
  MAC z modemu (usługa DMS, w recovery jej nie ma: `DMS QMI connection not established`),
  kończy się `Driver Loading Timed-out`, a sterownik dochodzi do końca w tle; druga próba
  (ok. 60 s) działa. HAL Wi-Fi siedzi wtedy w stanie D w
  `wlan_hdd_state_ctrl_param_write`. Hook rozpoznaje taki proces (stan D, `wchan` lub stos
  z qca_cld3/icnss/cnss) i zamiast 2 s czeka na niego do 25 s, potem do 8 s na `wlan0`
  (koniec startu sterownika) i wyłącza `wlan0`, żeby wyłączanie jądra nie trafiło na
  sterownik w połowie startu. Restart w tym oknie (ok. 30–55 s po wejściu do recovery)
  trwa wtedy do ok. 45 s. Komunikaty AERA `cannot enable MAC file … WCNSS_qcom_cfg.ini`
  nie mają tu znaczenia: sterownik czyta `/mnt/vendor/persist/wlan/WCNSS_qcom_cfg.ini`,
  a na DMS czeka w icnss2, zanim w ogóle wczyta konfigurację.
- **Kolejny start HAL-i szyfrowania**, adaptacja `vendor.crypto-hal-delay` z lafa.
  `zz-neo8-crypto-order.rc` (generowany z ostatecznych definicji, dodaje tylko
  `disabled` i `override`) zabiera NFC, Secure Element i Weaver z `class hal`;
  `neo8-crypto-hal-order.sh` startuje je `on boot` co 1 s: NFC, SE, Weaver. Najpierw
  czeka maks. 5 s, aż zniknie przejściowy montaż stockowego `/vendor` lub `/odm`, ale w
  odróżnieniu od lafa niczego nie odmontowuje na siłę (vold i prepdecrypt mogą wtedy
  czytać te partycje). StrongBox zostaje bez zmian: działa z /system, a keystore2 czeka
  na niego tylko 5 s. vold czeka na Weaver bez limitu, więc start później o 1–2 s tylko
  opóźnia odszyfrowanie. Log: `/tmp/neo8-crypto-hal.log`.

`test_reboot_safety.py` sprawdza skrypty (w tym przebieg hooka z zadaniem ignorującym
SIGTERM i jego limit czasu), kolejność startu, generowanie rc i kompiluje
`RestartDynamicServices` z łatki; `verify_runtime_image.py` sprawdza gotowy obraz.

## Poprawki z przeglądu — 14.12.2026

- **Kasowanie kluczy KeyMint.** `key_guard.py` przełącza
  `ro.crypto.metadata_init_delete_all_keys.enabled` na `false` tylko wtedy, gdy w
  `system.prop` dawcy jest dokładnie jedno `=true`; inaczej przerywa build.
  `verify_runtime_image.py` odrzuca obraz, w którym któryś plik właściwości ma inną
  wartość albo jej brak.
- **Wartości KeyMint tylko ze stocka (łatka 0001).** Wersja i poziomy poprawek
  pochodzą z podpowiedzi `twrp.keymint.osver/ospatch/venpatch` albo z prywatnego
  montażu tylko do odczytu partycji `system`/`vendor` aktywnego slotu
  (`/tmp/neo8-stock-*`, erofs lub ext4 z `noload`), nigdy z `/system`, `/vendor` ani
  właściwości samego recovery. Walidacja jak w `neo8-stock-properties.patch` z main:
  wersja 14–30 (dwie cyfry, opcjonalnie `.x`), poziomy `RRRR-MM-DD` z prawdziwą datą,
  rok 2000–2098. Bez poprawnych wartości przełączenie jest odrzucane, zanim cokolwiek
  zostanie zatrzymane, więc do `resetprop` trafiają tylko cyfry, kropki i myślniki.
  `test_service_stop.py` kompiluje prawdziwe funkcje i sprawdza m.in. odrzucenie
  99.87.36, 2099-12-31, 2026-02-30 i wstrzyknięcia `;reboot`.
- **Znacznik startu Wi-Fi.** `hal-retry.sh` zapisuje w `/tmp/neo8-wifi-start` czas
  ostatniej próby IWifi.start; sukces albo błąd krytyczny go usuwa, przekroczenie
  czasu (status 3) zostawia. Hook przed restartem, gdy znacznik ma mniej niż 60 s, a
  `wlan0` jeszcze nie ma, czeka na `wlan0` do 25 s — także w 8-sekundowej przerwie
  między próbami, gdy żaden proces nie wisi w sterowniku.
- **persist w chroocie audio tylko do odczytu** (`bind … ro`: bind i remount `ro`;
  jeśli remount się nie uda, bind jest zdejmowany). Montaż persist w łatce 0001 zostaje
  do zapisu do czasu testu, bo zapisywać może tam moduł TEE.
- **Rozgrzewanie Wi-Fi jako opt-in.** Bez pliku `AERA/wifi-prewarm` w pamięci
  wewnętrznej Wi-Fi (i moduł GPU) startuje dopiero po włączeniu Wi-Fi.

## Poprawki z drugiego przeglądu — 15.12.2026

- **Błąd `resetprop` przy przełączaniu KeyMint (łatka 0001).** Przed zmianą funkcja
  zapamiętuje cztery wartości; gdy któreś `resetprop` się nie uda, przywraca już
  zmienione (tylko zwykłe wartości: litery, cyfry, `.-_`), uruchamia ponownie
  `vendor.keymint` i `keystore2` i zwraca błąd. Gdy KeyMint nie wstanie, `keystore2`
  też jest uruchamiany: vold czeka na niego bez limitu. `neo8-keystore-stop.patch`
  przeniesiony na nowy kontekst. `test_service_stop.py` sprawdza błąd każdego z
  czterech wywołań, przywrócone wartości i stan usług.
- **Wspólny budżet hooka.** Wszystkie oczekiwania w `beforereboot.sh` mieszczą się w
  55 s; potem tylko kopia logu (jeden krok w tle, 3 s, także `mkdir`/`mv` na /data) i
  `sync` (1,5 s). Test: sterownik WLAN, który nigdy nie wraca, i zawieszony `mkdir`
  naraz — hook kończy się po ok. 6 s przy budżecie 3 s.
- **Gotowość HAL-i szyfrowania.** Po każdym starcie skrypt czeka do 3 s na stan
  `running` w init i po 1 s sprawdza go ponownie; `vendor.crypto_hal.ready=1` tylko
  gdy działają wszystkie trzy, inaczej `0` i nazwa usługi w logu. Rejestracji w
  Binderze nie da się tu sprawdzić (brak narzędzia `service`); czeka na nią vold.
  Start mimo zamontowanego stockowego `/vendor` po 5 s zostaje: bez Weavera vold
  czekałby bez końca.
- Workflow startuje sam także po pushu na `aera-neo8-sync`.

## Format Data po ZIP-ie, który przepisuje Super — 15.12.2026

Zdjęcia z telefonu: ZIP z pełnym oprogramowaniem (51 partycji × 2 sloty + Super)
zakończył się poprawnie, ale Format Data (zalecany przez ten ZIP) przerwał się z
`E:Unable to unmap dynamic partitions.` Na urządzeniach Virtual A/B Format Data wywołuje
`Check_Pending_Merges` → `Unmap_Super_Devices`. ZIP sam usunął stare mapowania
(`isolated size probe … /dev/block/dm-10: No such file or directory` dla wszystkich
partycji Super), a `DestroyLogicalPartition` (libdm `DM_DEV_REMOVE`) zwraca błąd dla
nazwy, której już nie ma. Upstream w tej sytuacji zaleca restart recovery.

Łatka 0013: mapowanie, którego już nie ma (`GetDmDevicePathByName` zwraca false), jest
traktowane jak usunięte; istniejące, którego nie da się usunąć, nadal przerywa operację.
`test_super_unmap.py` kompiluje prawdziwą funkcję z podstawionym libdm: z niepoprawioną
funkcją pierwszy przypadek (Super przepisany przez ZIP) kończy się dokładnie tym błędem.
Obejście bez nowego obrazu: po takim ZIP-ie restart do recovery, potem Format Data.

Łatka 0014 (ta sama ścieżka, znalezione w kodzie): przed odmapowaniem Super Format Data
zatrzymuje usługi, które używają stockowych montowań z Super (np. włączone Wi-Fi), i
zapisuje je na liście wstrzymanych. Nic ich potem nie uruchamia (mapowań nie ma do
restartu recovery) ani nie czyści listy, a `Run_Zip_Install` odmawia, gdy lista nie jest
pusta: każda instalacja ZIP-a w tej sesji kończyła się `Another partition operation is
still active; refusing ZIP install`. Teraz `Check_Pending_Merges` czyści listę po
odmapowaniu (także nieudanym) i pokazuje `Stopped for Format Data until recovery
restarts: Wi-Fi`. `test_super_unmap.py` kompiluje też prawdziwe `Check_Pending_Merges`;
bez łatki pierwszy przypadek (Wi-Fi włączone, potem ZIP) kończy się błędem.
Obejście bez nowego obrazu: po Format Data restart do recovery, potem ZIP.

## Wi-Fi, zajęte /data, zachowanie AERA i sideload — 23.12.2026

Porównanie z oficjalnymi drzewami AERA dla macan (OnePlus 15R, ten sam SM8845), lafa,
infiniti i dodge. Upstream nie ma nowszych zmian niż przypięte rewizje.

- **Wi-Fi bez czekania na modem.** `icnss2` pyta usługę DMS modemu o adres MAC i dwa razy
  czeka na nią 200 × 50 ms; w recovery modem nie działa. `aera/wifi/mac/` to adaptacja
  pomocnika z drzewa infiniti (`f7fca59`): `neo8-wlan-mac` rejestruje lokalnie usługę DMS
  (QRTR/QMI) i odpowiada na to jedno pytanie. Różnica: nie podaje adresu, tylko błąd
  „MAC not provisioned” (16), dla którego sterownik ma osobną gałąź, więc używa tego
  samego adresu co dotąd po czekaniu. Omija to też odwróconą kolejność bajtów, którą
  AERA znalazła w stockowym module OnePlusa 15. Usługa prawdziwego modemu ma
  pierwszeństwo, a bez pomocnika sterownik po prostu czeka jak dawniej. Startuje go
  `neo8-wifi-service.sh` przed ładowaniem modułów i kończy się razem z tą usługą.
  Prawdziwe funkcje sterownika Neo8 (`icnss_qmi_get_dms_mac`, `icnss_setup_dms_mac`,
  skompilowane jednorazowo na hoście) czekały 20 s bez pomocnika i 0 s z nim. W maszynie
  wirtualnej z QRTR jądra 6.11 odpowiedź przychodzi po kilku ms, także gdy sterownik
  zapyta przed startem pomocnika. Z logu z 19.11 wynika start ok. 12 s zamiast ok. 33 s;
  na telefonie niesprawdzone. Log: `Neo8 WLAN MAC` w `/tmp/neo8-wifi-service.log`.
  `qrtr/` to niezmienione pliki linux-msm/qrtr `29e36ae` (BSD-3-Clause, sumy w
  `wifi_config.py`).
- **Format Data, gdy coś używa /data (łatka 0015).** Znalezione w kodzie i odtworzone w
  maszynie wirtualnej; z telefonu nikt tego dotąd nie zgłosił. Terminal otwarty w /data
  albo przeglądarka i inne aplikacje w piaskownicy (montują katalogi z /data we własnej
  przestrzeni nazw) trzymają stary system plików i mapowanie `userdata`: `dmctl delete`
  się nie udaje, a `make_f2fs` kończy się `In use by the system!`. Oficjalne drzewa używają
  `dmsetup remove -f` (podmiana tablicy na `error`), ale jądro odrzuca ją dla mapowania z
  szyfrowaniem sprzętowym (`dm_table_construct_crypto_profile`: „more restrictive than
  the old table's”), więc na tej platformie nic to nie daje. Łatka odłącza pozostałe
  montowania starego /data, przez 2 s ponawia usunięcie, a potem zatrzymuje stary F2FS
  (`F2FS_IOC_SHUTDOWN`: zapisuje, co ma, i nic więcej nie pisze) i uruchamia `make_f2fs`
  przez drugie, tymczasowe mapowanie tej samej partycji; device mapper na to pozwala.
  Gdy starego systemu plików nie da się zatrzymać, formatowanie się nie zaczyna, a dane
  zostają. Kto trzyma /data, zapisuje recovery.log (`Neo8: the old /data is still open`).
  Po takim formatowaniu trzeba uruchomić recovery ponownie, zanim użyje się /data.
  Sprawdzone w maszynie wirtualnej (jądro 6.11, F2FS, udawane szyfrowanie sprzętowe, 10
  scenariuszy, także z programem piszącym cały czas): dotychczasowy sposób i
  `dmsetup remove -f` kończą się tym błędem, nowy formatuje, a `fsck` nie znajduje błędów.
  `test_userdata_format.py` kompiluje prawdziwe `Wipe_F2FS` z modelem tych reguł jądra.
- **Zachowanie AERA po instalacji ZIP-a.** `AERA_AB_DEVICE_WITH_RECOVERY_PARTITION := 1`,
  jak w czterech oficjalnych drzewach. AERA kopiuje działające recovery do /tmp i po
  ZIP-ie, który je zmienił, przywraca je w obu slotach (z SHA-256). Przełącznik
  „Zachowaj zainstalowane AERA” w ustawieniach jest domyślnie włączony, ale zapisane
  ustawienia ze starszego obrazu mogą zawierać 0. Przed ZIP-em, który ma wgrać inne
  recovery, trzeba go wyłączyć. `test_build_flags.py` sprawdza, że ustawienia drzewa
  docierają do flag kompilatora.
- **ADB sideload.** Reguła `sys.usb.config=sideload` nie uruchamia już `adbd`: ten sam
  punkt końcowy FunctionFS obsługuje wtedy `minadbd`. Tak samo w oficjalnych drzewach.
