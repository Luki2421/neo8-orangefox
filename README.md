# Franken Flasher 2.9.56

Aplikacja na Androida do pracy z firmware. Telefon z aplikacją steruje drugim telefonem przez USB OTG. Aplikacja potrafi rozpakować OTA, zbudować miks Franken, przygotować obraz super oraz paczkę Hybrid ZIP.

## Zanim rozpoczniesz

Pracuj na urządzeniu testowym z kopią danych i możliwością powrotu do fabrycznego firmware. Potwierdź zgodność pakietu z modelem i wariantem urządzenia. Plan weryfikuje tożsamość podłączonego telefonu, rozmiary i dostępne sumy. Nie sprawdza wszystkich zależności między wersjami firmware. Zapis jest wieloetapowy i po błędzie może pozostawić telefon bez działającego systemu.

| Tryb | Cel i zakres | Usuwanie i recovery |
|---|---|---|
| Sprawdź bez zapisu | Odczyt zmiennych fastbootd i plików wybranych do pełnego flashowania | Bez transferu obrazu, restartu, zmian OTA, slotów i danych |
| OTG z przełączeniem slotu | Partycje ze slotami trafiają na slot przeciwny. Wspólne mogą zostać nadpisane | Plan wymienia usuwane partycje. Zwolnienie miejsca kosztem starego systemu wymaga włączonej opcji. OTG obejmuje wybrany obraz recovery |
| OTG bez przełączenia | Zwykle bieżący slot. Przy opcji obu slotów fizyczne trafiają najpierw na slot nieaktywny, potem na aktywny, logiczne na A, a po sukcesie aktywowany jest A | Opcja usunięcia drugiego slotu dotyczy slotu przeciwnego do celu. Użycie super_empty.img kasuje układ super |
| OTG z super.img | Pełny obraz zastępuje partycję super. Na A/B docelowy jest A. Opcja obu slotów dotyczy partycji fizycznych | Tracisz stary układ super. Opcja zachowania recovery dotyczy skryptów i ZIP |
| Hybrid ZIP i flash_all | System na A, partycje fizyczne ze slotami na oba sloty, zawsze najpierw nieaktywny. Wariant PC wymaga fastboot i czytelnego stanu OTA | Nadpisanie super. Opcja zachowania recovery domyślnie pomija recovery.img. Skrypty PC pytają o wyczyszczenie danych |
| Pojedynczy obraz | Jedna wskazana partycja. Nazwa bez sufiksu na urządzeniu ze slotami wskazuje bieżący slot, jeśli partycja obsługuje sloty | Bez automatycznego usuwania innych partycji, zmiany slotu i restartu. Zapis nadpisuje wskazany cel |

## Łańcuch startowy

Łańcuch startowy to firmware, z którego startuje sam bootloader: `xbl`, `tz`, `hyp`, `aop`, `abl` i podobne partycje. Zły obraz albo indeks ARB niższy niż w telefonie kończy się trybem 9008, bez dostępu do fastboot.

Od wersji 2.9.56 żaden instalator nie wgrywa go domyślnie: ani OTG, ani Hybrid ZIP, ani `flash_all`. Zostaje ten z telefonu, dlatego telefon powinien mieć już firmware tej samej wersji co baza. Dotyczy to też zwykłego folderu firmware, nie tylko miksu. Hybrid ZIP porównuje łańcuch telefonu z bazą i wypisuje różnice w recovery.

Opcja w **Firmware → Opcje** włącza jego wgrywanie z tymi ograniczeniami:

- tylko komplet: bez obrazów odłożonych przy rozpakowaniu pakietu EDL i z odczytanym ARB głównych obrazów,
- Hybrid ZIP sprawdza w recovery ARB każdego podpisanego obrazu i przerywa przed zapisem, gdy telefon ma wyższy albo nie da się go odczytać,
- OTG i `flash_all` pokazują ARB pakietu i proszą o zgodę, bo fastboot nie podaje ARB telefonu,
- na czas zapisu aktywnego slotu telefon wskazuje na slot już zapisany,
- łańcuch MediaTek nie jest obsługiwany, bo aplikacja nie odczytuje jego ARB.

## Co sprawdzają instalatory

| Kontrola przed zapisem | Hybrid ZIP w recovery | flash_all na PC | OTG |
|---|---|---|---|
| Model telefonu | tak | tak, przy innej nazwie pyta | nazwa i numer seryjny w planie |
| Rozmiar super | tak | tak | tak |
| Każda partycja istnieje i mieści obraz | tak | tak | tak |
| SHA-256 obrazów | tak | nie | gdy pakiet ma sumy |
| Odczyt z nośnika po zapisie | tak | nie, fastboot tego nie umie | nie |

Błąd w slocie nieaktywnym zostawia aktywny slot i system bez zmian.

## Pełny flash przez OTG

1. Wybierz folder zawierający grupy obrazów, np. BOOTLOADER, SYSTEM, MODEM lub SUPER. Potrzebny jest pełny super.img albo co najmniej SYSTEM/system.img wraz z wymaganymi partycjami. Przy pakietach bez manifestu kompletność można sprawdzić tylko częściowo.
2. Podłącz jeden telefon w fastbootd. Użyj **Sprawdź bez zapisu**. Kontrola odczytuje całe wybrane pliki. Dla pełnego super.img sprawdza też rozmiar, sumy metadanych LP i obecność docelowej partycji system. Brak danych urządzenia, niepełny manifest lub błąd sumy blokuje zapis. W trybie bootloadera przejście do fastbootd wymaga osobnego potwierdzenia w ścieżce flashowania.
3. Sprawdź nazwę produktu, końcówkę numeru seryjnego, slot, wszystkie cele i usunięcia. Przy aktywnej OTA aplikacja może zaproponować oddzielne anulowanie aktualizacji. Po nim otwórz nowy plan.
4. Po potwierdzeniu trzymaj aplikację na ekranie i zachowaj zasilanie oraz połączenie. Czyszczenie metadata i userdata jest domyślnie wyłączone. Czyszczenie, aktywacja i restart wymagają powodzenia wcześniejszych kroków.
5. Po przerwaniu sprawdź w logu ostatnie potwierdzone operacje i stan urządzenia. Przed następną próbą odczytaj nowy plan. Sesja USB pozostaje powiązana z ekranem aplikacji.

Rozpakowanie OTA tworzy plik `franken-sha256.txt`. Wiersze zawierają nazwę partycji i SHA-256 albo znak `-` przy braku sumy w OTA. Dopiero końcowy wiersz `COMPLETE` zezwala na użycie takiego folderu. Plik pomaga wykryć zmiany danych. Sam nie uwierzytelnia źródła pakietu.

## Testy i kompilacja

Do testów JVM potrzebujesz JDK 17 i dystrybucji Kotlin 2.0.21 z poleceniami `kotlinc` i `kotlin` w PATH. Z katalogu projektu uruchom `sh tests/jvm/check.sh`. Testy używają symulatora USB i obrazów syntetycznych. Jeśli jest Python 3 i kompilator C, zestaw uruchamia też skrypt recovery i `flash_all` z gotowych paczek na atrapie telefonu (`tests/installers`), w powłokach mksh, busybox i dash. `flash_all.bat` jest sprawdzany, gdy są wine i mingw-w64. Zestaw nie zastępuje prób na sprzęcie.

Do budowy użyj Linuksa, JDK 17, Android SDK 35 z Build Tools 35, NDK z kompilatorem LLVM dla arm64-v8a, CMake, autoconf, automake, libtool, pkg-config i flex. Ustaw ANDROID_HOME oraz ANDROID_NDK_HOME. Skrypty zbudowano z NDK 30.0.16248370. W CI używany jest NDK z obrazu ubuntu-latest, a jego dokładna wersja trafia do logu. Gradle Wrapper pobiera Gradle 8.11.1 i sprawdza SHA-256 archiwum.

```sh
export GITHUB_WORKSPACE="$PWD"
bash .github/scripts/build-erofs.sh
bash .github/scripts/build-secilc.sh
bash .github/scripts/build-xzjni.sh
bash .github/scripts/build-release.sh
```

Do testów wydajności używaj wariantu **release**. Skrypt buduje go z wyłączonym debugowaniem i uruchamia Android Lint. Wynik znajdziesz w `app/build/outputs/apk/release/`. GitHub Actions sprawdza flagę debugowania w gotowym APK, obecność natywnego dekodera XZ dla arm64 oraz zgodność podpisów APK i nakładki RRO ze stałym certyfikatem.

Aby porównać prędkość rozpakowywania ROM-u, użyj tego samego telefonu, pliku OTA, liczby wątków i miejsca zapisu. Porównaj w logach prędkość w MB/s i wiersz `Pomiar` z informacją o użytym dekoderze XZ.

## Podpis

APK i nakładka RRO są podpisane stałym kluczem `app/franken.p12` z tego repozytorium, więc kolejne wersje instalują się jako aktualizacja, także w ROM-ach z wbudowaną aplikacją. Klucz jest publiczny: podpis potwierdza zgodność aktualizacji, a nie to, kto zbudował APK. Pobieraj je z GitHub Actions tego repozytorium.

Własny klucz podasz przez `FRANKEN_KEYSTORE` (bezwzględna ścieżka do pliku PKCS12), `FRANKEN_KEY_ALIAS`, `FRANKEN_STORE_PASSWORD` i `FRANKEN_KEY_PASSWORD`. Taki APK nie zainstaluje się jako aktualizacja wersji ze stałym kluczem. Workflow sprawdza stały certyfikat, więc przy innym kluczu trzeba zmienić w nim sumę.
