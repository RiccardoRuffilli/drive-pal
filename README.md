# Drive Pal

App Android da tenere sul telefono mentre Android Auto mostra la mappa.
Mostra: velocità attuale (rossa se supera il limite), limite di velocità,
strada, città, data, ora e temperatura esterna. Sfondo nero, schermo sempre acceso.

## Come ottenere l'app
A ogni modifica caricata su `main`, GitHub compila l'app da solo.
Il file `DrivePal.apk` si trova nella sezione **Releases** del repository.

## Da dove arrivano i dati
- Posizione e velocità: GPS del telefono
- Strade e limiti: OpenStreetMap (servizio Overpass)
- Città: OpenStreetMap (servizio Nominatim)
- Temperatura: Open-Meteo

## Dove mettere le mani
- `app/src/main/java/app/drivepal/MainActivity.kt` — tutta la logica
- `app/src/main/res/layout/main.xml` — schermata in verticale
- `app/src/main/res/layout-land/main.xml` — schermata in orizzontale
- `app/src/main/res/values/colors.xml` — colori
