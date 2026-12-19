# Franken Flasher 2.9.55

Aplikacja na Androida do pracy z firmware. Telefon z aplikacją steruje drugim telefonem przez USB OTG. Aplikacja potrafi rozpakować OTA, zbudować miks Franken, przygotować obraz super oraz paczkę Hybrid ZIP.

## Zanim rozpoczniesz

Pracuj na urządzeniu testowym z kopią danych i możliwością powrotu do fabrycznego firmware. Potwierdź zgodność pakietu z modelem i wariantem urządzenia. Plan weryfikuje tożsamość podłączonego telefonu, rozmiary i dostępne sumy. Nie sprawdza wszystkich zależności między wersjami firmware. Zapis jest wieloetapowy i po błędzie może pozostawić telefon bez działającego systemu.

| Tryb | Cel i zakres | Usuwanie i recovery |
|---|---|---|
| Sprawdź bez zapisu | Odczyt zmiennych fastbootd i plików wybranych do pełnego flashowania | Bez transferu obrazu, restartu, zmian OTA, slotów i danych |
| OTG z przełączeniem slotu | Partycje ze slotami trafiają na slot przeciwny. Wspólne mogą zostać nadpisane | Plan wymienia usuwane partycje. Zwolnienie miejsca kosztem starego systemu wymaga włączonej opcji. OTG obejmuje wybrany obraz recovery |
| OTG bez przełączenia | Zwykle bieżący slot. Przy opcji obu slotów fizyczne trafiają na A i B, logiczne na A, a po sukcesie aktywowany jest A | Opcja usunięcia drugiego slotu dotyczy slotu przeciwnego do celu. Użycie super_empty.img kasuje układ super |
| OTG z super.img | Pełny obraz zastępuje partycję super. Na A/B docelowy jest A. Opcja obu slotów dotyczy partycji fizycznych | Tracisz stary układ super. Opcja zachowania recovery dotyczy skryptów i ZIP |
| Hybrid ZIP i flash_all | System na A, partycje fizyczne ze slotami na oba sloty. Wariant PC wymaga fastboot i czytelnego stanu OTA | Nadpisanie super. Opcja zachowania recovery domyślnie pomija recovery.img. Skrypty PC pytają o wyczyszczenie danych |
| Pojedynczy obraz | Jedna wskazana partycja. Nazwa bez sufiksu na urządzeniu ze slotami wskazuje bieżący slot, jeśli partycja obsługuje sloty | Bez automatycznego usuwania innych partycji, zmiany slotu i restartu. Zapis nadpisuje wskazany cel |

## Pełny flash przez OTG

1. Wybierz folder zawierający grupy obrazów, np. BOOTLOADER, SYSTEM, MODEM lub SUPER. Potrzebny jest pełny super.img albo co najmniej SYSTEM/system.img wraz z wymaganymi partycjami. Przy pakietach bez manifestu kompletność można sprawdzić tylko częściowo.
2. Podłącz jeden telefon w fastbootd. Użyj **Sprawdź bez zapisu**. Kontrola odczytuje całe wybrane pliki. Dla pełnego super.img sprawdza też rozmiar, sumy metadanych LP i obecność docelowej partycji system. Brak danych urządzenia, niepełny manifest lub błąd sumy blokuje zapis. W trybie bootloadera przejście do fastbootd wymaga osobnego potwierdzenia w ścieżce flashowania.
3. Sprawdź nazwę produktu, końcówkę numeru seryjnego, slot, wszystkie cele i usunięcia. Przy aktywnej OTA aplikacja może zaproponować oddzielne anulowanie aktualizacji. Po nim otwórz nowy plan.
4. Po potwierdzeniu trzymaj aplikację na ekranie i zachowaj zasilanie oraz połączenie. Czyszczenie metadata i userdata jest domyślnie wyłączone. Czyszczenie, aktywacja i restart wymagają powodzenia wcześniejszych kroków.
5. Po przerwaniu sprawdź w logu ostatnie potwierdzone operacje i stan urządzenia. Przed następną próbą odczytaj nowy plan. Sesja USB pozostaje powiązana z ekranem aplikacji.

Rozpakowanie OTA tworzy plik `franken-sha256.txt`. Wiersze zawierają nazwę partycji i SHA-256 albo znak `-` przy braku sumy w OTA. Dopiero końcowy wiersz `COMPLETE` zezwala na użycie takiego folderu. Plik pomaga wykryć zmiany danych. Sam nie uwierzytelnia źródła pakietu.

## Testy i kompilacja

Do testów JVM potrzebujesz JDK 17 i dystrybucji Kotlin 2.0.21 z poleceniami `kotlinc` i `kotlin` w PATH. Z katalogu projektu uruchom `sh tests/jvm/check.sh`. Testy używają symulatora USB i obrazów syntetycznych. Zestaw nie zastępuje prób na sprzęcie.

Do budowy użyj Linuksa, JDK 17, Android SDK 35 z Build Tools 35, NDK z kompilatorem LLVM dla arm64-v8a, CMake, autoconf, automake, libtool, pkg-config i flex. Ustaw ANDROID_HOME oraz ANDROID_NDK_HOME. Skrypty zbudowano z NDK 30.0.16248370. W CI używany jest NDK z obrazu ubuntu-latest, a jego dokładna wersja trafia do logu. Gradle Wrapper pobiera Gradle 8.11.1 i sprawdza SHA-256 archiwum.

```sh
export GITHUB_WORKSPACE="$PWD"
bash .github/scripts/build-erofs.sh
bash .github/scripts/build-secilc.sh
bash .github/scripts/build-xzjni.sh
bash .github/scripts/build-test-release.sh
```

Do testów wydajności używaj wariantu **release**. Skrypt buduje go z wyłączonym debugowaniem i uruchamia Android Lint. Wynik znajdziesz w `app/build/outputs/apk/release/`. GitHub Actions sprawdza flagę debugowania w gotowym APK, obecność natywnego dekodera XZ dla arm64 oraz zgodność podpisów APK i nakładki RRO z certyfikatem testowym.

Każde uruchomienie skryptu tworzy osobny klucz testowy poza repozytorium i usuwa go po zakończeniu. Pakiet `FrankenFlasher-release-test-build…` służy do testów. Instalacja jako aktualizacja wersji podpisanej innym kluczem może się nie powieść. Przed ewentualną deinstalacją zachowaj dane aplikacji.

Aby porównać prędkość rozpakowywania ROM-u, użyj tego samego telefonu, pliku OTA, liczby wątków i miejsca zapisu. Porównaj w logach prędkość w MB/s i wiersz `Pomiar` z informacją o użytym dekoderze XZ.

## Wydanie

Poprzedni klucz wydawniczy należy traktować jako ujawniony. Pozostaje w historii Git. Przed dystrybucją trzeba przygotować nowy klucz oraz sprawdzić migrację podpisów aplikacji, nakładki i instalacji w ROM. Zmiana certyfikatu może uniemożliwić aktualizację istniejącej instalacji.

Do `./gradlew :app:assembleRelease` wymagany jest zewnętrzny magazyn PKCS12. Przekaż zmienne przez lokalny menedżer sekretów lub chronione środowisko wydawnicze. Użyj `FRANKEN_KEYSTORE` z bezwzględną ścieżką poza repozytorium, `FRANKEN_KEY_ALIAS` z aliasem oraz `FRANKEN_STORE_PASSWORD` i `FRANKEN_KEY_PASSWORD` z hasłami. Bez tej konfiguracji zadanie wydania kończy się błędem. Nie dodawaj magazynu ani haseł do Git.
