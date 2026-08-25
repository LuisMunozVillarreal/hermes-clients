# Call Log Companion

App Android privada que resume localmente el historial de llamadas por contacto.
Primer MVP funcional (corte vertical): Kotlin + Gradle, TDD en la lógica de dominio,
adapter real sobre `CallLog.Calls` y una UI mínima en español. **Toda la información
permanece en el dispositivo.**

## Qué hace

1. Pide el permiso `READ_CALL_LOG` (solo lectura, con explicación previa).
2. Lee el historial de llamadas del sistema.
3. Excluye las llamadas sin contacto y agrupa el resto por contacto (sin distinguir
   mayúsculas/minúsculas).
4. Por cada contacto muestra: nombre representativo, fecha y dirección de la última
   llamada, número total de llamadas y duración total.
5. Ordena el resumen de más reciente a más antigua.

## Privacidad

- **Sin conexión a internet.** El `AndroidManifest.xml` no declara `INTERNET`, por lo que
  la app no puede enviar nada a la red.
- **Sin subida, sin telemetría, sin publicidad, sin datos ficticios.** No se inyectan
  registros de ejemplo: si el sistema no tiene datos, la lista queda vacía.
- **Cálculo local.** El resumen se computa y se muestra solo en el dispositivo; no se
  persiste nada fuera del propio `CallLog` del sistema.
- **Sin copia de seguridad.** `android:allowBackup="false"` impide que los datos de la app
  se incluyan en copias de seguridad en la nube o transferencias de dispositivo.
- El permiso se solicita con una explicación de privacidad visible antes y junto a la
  petición, y se muestra un estado claro cuando se deniega.

## Instalación por adb

Requisitos: JDK 17 completo y Android SDK (con `platforms;android-36` y
`build-tools;35.0.0`). El wrapper usa Gradle 8.11.1, AGP 8.9.1 y Kotlin 2.0.21.

```bash
export JAVA_HOME=/ruta/a/un/jdk17   # p. ej. ~/.local/jdks/jdk-17.0.20.1+1
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME=/ruta/al/sdk     # p. ej. ~/Android/Sdk

./gradlew test          # tests JVM de la lógica de dominio
./gradlew lintDebug     # análisis estático
./gradlew assembleDebug # genera el APK de debug

adb install -r app/build/outputs/apk/debug/app-debug.apk
```

O con `make` (usa por defecto los paths del entorno de desarrollo; se pueden sobrescribir
con `JAVA_HOME` / `ANDROID_HOME`):

```bash
make build       # assembleDebug
make test        # ./gradlew test
make install     # build + adb install
```

## Limitaciones del MVP

- **Solo llamadas del registro del sistema.** Se lee `CallLog.Calls`; las llamadas que no
  aparezcan en ese proveedor (por ejemplo, muchas de WhatsApp) no se ven.
- **Nombre = `CACHED_NAME`.** Se usa el nombre que el sistema guarda junto a cada llamada,
  no la agenda de contactos. Si el sistema no conservó ese nombre, la llamada se muestra
  como "sin contacto" y queda excluida del resumen. Leer la agenda requeriría el permiso
  `READ_CONTACTS`, que se deja deliberadamente fuera de este MVP.
- **Sin persistencia propia.** La app no guarda historial entre sesiones; cada «Actualizar»
  vuelve a leer el proveedor.

## Estructura

```
app/src/main/kotlin/com/lm3labs/calllogcompanion/
  MainActivity.kt                      # UI: privacidad, permiso, actualizar, resumen
  data/CallLogRepository.kt            # adapter delgado sobre CallLog.Calls
  domain/CallLogModel.kt               # Call, CallDirection, ContactSummary, CallLogAggregator
  domain/CallDirectionMapper.kt        # TYPE de CallLog -> CallDirection (puro)
  domain/CallSummaryFormatter.kt       # formato de duración/lista (puro, sin Android)
app/src/test/kotlin/...                # tests JVM (TDD) del dominio
```

`namespace`/`applicationId`: `com.lm3labs.calllogcompanion` · compile/target SDK 36 ·
minSdk 28 · build-tools 35.0.0.
