# Panel Moto

App sencilla para usar un móvil viejo como panel en la moto. Muestra la velocidad por GPS, la hora, un cronómetro de viaje, destino rápido con lugares guardados, y abre Mapas, Waze, Spotify, YouTube Music, Podcasts, WhatsApp y el teléfono con un toque. Mantiene la pantalla encendida.

Este proyecto no se pudo compilar ni probar donde se generó (no había Android SDK). Puede necesitar algún ajuste al primer intento.

## Opción A: compilar con Android Studio

1. Instala Android Studio (gratis) en tu PC.
2. File > Open y elige esta carpeta (`PanelMoto`). Espera a que termine la sincronización de Gradle; descargará lo necesario.
3. Menú Build > Build Bundle(s) / APK(s) > Build APK(s).
4. Cuando termine, pulsa "locate". El archivo es `app/build/outputs/apk/debug/app-debug.apk`.
5. Pásalo al Redmi (cable, Drive, WhatsApp), ábrelo y permite "instalar apps de origen desconocido" cuando lo pida.

## Opción B: compilar en la nube con GitHub (sin instalar nada)

1. Crea una cuenta en github.com y un repositorio nuevo, por ejemplo `panel-moto`.
2. Sube todo el contenido de esta carpeta, incluida la carpeta oculta `.github`.
3. Entra en la pestaña Actions, elige "Compilar APK" y pulsa Run workflow (o espera a que corra solo al subir los archivos).
4. Al terminar, abre la ejecución y descarga `PanelMoto-apk` en la sección Artifacts. Es un zip que contiene `app-debug.apk`.

## Primer uso

- Concede el permiso de ubicación cuando lo pida y deja el GPS activado. La velocidad aparece cuando hay señal.
- Si quieres usarla como pantalla de inicio: Ajustes > Apps > Apps predeterminadas > Aplicación de inicio > Panel Moto.
- Para Waze, Spotify y WhatsApp, instala esas apps en el Redmi. Si falta una, el botón abre su página web.

## Seguridad

Configura el destino con la moto detenida. No manipules la pantalla en marcha: usa el Asistente de Google por voz con el casco.
