# Nákup28

Porovnávač cien potravín na Slovensku. Údaje: verejné API Ministerstva financií SR (cenyslovensko.sk). Appka od [dvaosem](https://dvaosem.com).

Živá verzia: https://dvaosem.com/nakup28/

## Štruktúra
- `web/index.html` – celá appka (jeden súbor, HTML + CSS + JS)
- `app/`, `build.gradle`, `.github/workflows/build-apk.yml` – Android obálka (WebView, Kotlin), CI zostaví APK a publikuje release `build-N`
- `web/api.php` – PHP proxy s cache (`_cache/`) a históriou cien (`_hist/hist.json`); bez tajomstiev
- Nasadenie: súbory z `web/` do `nakup28/` na hostingu. Priečinky `_cache/` a `_hist/` vznikajú za behu a nepatria do gitu (`_hist` je chránený cez `.htaccess`).

## Hotové
Hľadanie, kategórie, ponuky, letáky, hotové koše, plán nákupu po obchodoch, odporúčanie jeden vs. viac obchodov, história cien, tlač, export JPG/text, pripomienky (.ics).

## Plán
- cron na dennú históriu cien
- kroky množstva v košíku po baleniach
- poloha / obchody pri mne

## APK
Stiahnutie: https://github.com/dvaosem/nakupy/releases/latest/download/nakupy.apk
Prvá inštalácia ručne (povoliť inštaláciu z neznámych zdrojov), ďalšie aktualizácie ponúkne appka sama. Zmeny vo `web/` sa do APK nedostávajú cez build, appka načíta živú stránku z dvaosem.com. Build sa spúšťa len pri zmene obálky.
