# Sofá TV

Reproductor IPTV para Fire TV, Android TV y móviles Android. En la tele se maneja también desde el móvil: escaneas un QR y lo usas como mando, teclado y buscador.

**La app no incluye canales, películas ni listas.** Cada persona añade las suyas y es responsable de tener derecho a verlas.

## Qué hace

- Se conecta con una cuenta Xtream Codes o un enlace M3U, y admite más listas M3U a la vez.
- Filtra por idioma TV, películas y series, cada una por separado.
- Ordena películas y series por género si el proveedor lo indica.
- Tiene buscador en cada sección, favoritos, «Seguir viendo» y últimos canales.
- Prueba otra dirección si un servidor o un canal falla.
- Añade con un botón la TDT en abierto de [TDTChannels](https://www.tdtchannels.com/), un proyecto ajeno a este.
- Avisa cuando hay una versión nueva.

## Instalación

Requiere Fire OS 6 (Android 7.1) o posterior. En un móvil basta con abrir el APK y permitir la instalación; para el Fire TV:

1. Activa la depuración ADB en las opciones de desarrollador del Fire TV.
2. Descarga el APK de [Releases](https://github.com/damagr/sofa-tv/releases/latest).
3. Instálalo desde un ordenador de la misma red:

       adb connect IP_DEL_FIRE_TV:5555
       adb install -r SofaTV-X.Y.Z.apk

Después, la app avisa de las versiones nuevas al abrirse. El sistema pide confirmar cada instalación y, la primera vez, permitir que Sofá TV instale aplicaciones.

## Privacidad

- La cuenta y las listas se guardan solo en el aparato.
- La página del móvil la sirve la propia tele en la red local y exige la clave del QR. Va por HTTP sin cifrar: úsala solo en una red de confianza.
- La app se conecta con tu proveedor, con las listas e imágenes que estas indiquen y, para buscar actualizaciones, con GitHub.
- El botón «Ver mi IP y conexión» de Ajustes consulta `ipinfo.io` (o `api.ipify.org` si falla) solo al pulsarlo; no envía credenciales.

## Desarrollo

    ./gradlew testDebugUnitTest assembleRelease    # APK en app/build/outputs/apk/release/
    python3 tools/mock_server.py                   # proveedor simulado, usuario y contraseña: demo

Al subir a `master` un `versionName` nuevo (con su `versionCode`), GitHub compila el APK y lo publica en Releases. Lo firma con el secreto `KEYSTORE_B64`, un almacén de claves de depuración en base64. Un APK con otra firma no puede actualizar una instalación existente.

## Licencia

[MIT](LICENSE). Incluye FFmpeg 6.0 (LGPL) compilado para decodificar audio MP1/2/3, AC3, EAC3, DTS, AAC, FLAC, Opus, Vorbis, ALAC, TrueHD/MLP, PCM y AMR.
