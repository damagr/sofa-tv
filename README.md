# Sofá TV

Reproductor IPTV (Xtream Codes o lista M3U) para Fire TV y Android TV, manejable desde el móvil con un QR.
Admite una cuenta principal y varias listas M3U añadidas.

    ./gradlew testDebugUnitTest assembleRelease    # APK en app/build/outputs/apk/release/
    adb connect IP_DEL_FIRE_STICK:5555 && adb install -r app/build/outputs/apk/release/app-release.apk

`python3 tools/mock_server.py` levanta un proveedor simulado (usuario y contraseña: `demo`).
Al subir a `master` un `versionName` nuevo, GitHub compila el APK y lo publica en Releases (firma con el secreto `KEYSTORE_B64`).

Requiere Fire OS 6 o posterior. La clave de firma es la de depuración de este equipo: si se pierde, hay que desinstalar para actualizar.
