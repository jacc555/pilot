# Pilot

Natywna aplikacja Android: pilot TV Samsung (QE55Q60RAT) + pilot dekodera Octagon SF8008.

## Budowanie na GitHub (ręcznie)
1. Wgraj całą zawartość tego folderu do **publicznego** repozytorium (gałąź `main`).
2. Wejdź w **Actions -> Build APK -> Run workflow**. Samo wgranie plików niczego nie buduje.
3. Gotowy **Piloty.apk** jest w **Releases**. Pobierz na telefon i zainstaluj.

## Aktualizacje
Po kolejnym „Run workflow” powstaje nowe wydanie. Aplikacja przy uruchomieniu sprawdza wydania w repozytorium,
pokazuje okno z propozycją, pobiera APK i instaluje go. Klucz podpisu jest stały, więc to zwykła aktualizacja.
