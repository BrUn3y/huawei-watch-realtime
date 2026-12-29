# Puente Android — FC del GT 6 Pro con la pantalla apagada

App Android mínima que reemplaza al puente de Chrome
([`../public/bridge.html`](../public/bridge.html)): lee la frecuencia
cardíaca del Huawei Watch GT 6 Pro por Bluetooth LE estándar y la sube por
WebSocket al servidor del repo, **con la pantalla apagada y el celular en la
bolsa** mientras entrenas.

Validado en hardware real el 24 dic 2026: al activar en el reloj
*Transmisiones de datos de frecuencia cardíaca*, el GT 6 Pro se anuncia como
`HUAWEI WATCH HR-C1C` y expone el servicio Heart Rate (`0x180D`) con
notificaciones en `0x2A37`. Esta app escanea filtrando por `0x180D`, prefiere
el nombre `HUAWEI WATCH HR…`, se suscribe a `0x2A37` y publica cada muestra
con el mismo protocolo del resto del proyecto:

```json
{"type":"hr","bpm":64,"ts":1766000000000,"source":"watch"}
```

(si el reloj emitiera intervalos RR, van como `"rr":[ms,...]`; el GT 6 Pro
validado no los emite).

## Cómo obtener el APK (sin Android Studio)

Cada push que toca `android-bridge/` compila el APK debug en GitHub Actions
([`.github/workflows/build-apk.yml`](../.github/workflows/build-apk.yml)):

1. En GitHub, pestaña **Actions** → corrida **Build APK (puente Android)**.
2. Al final de la corrida, descarga el artifact **`hr-bridge-debug-apk`**
   (es un zip con `app-debug.apk` adentro).
3. Pasa el APK al celular e instálalo. Android pedirá permitir la
   instalación desde esa fuente (es un APK debug sin firmar para tienda;
   normal en un proyecto personal).

## Cómo compilar en local

Requiere JDK 17 y Android SDK (platform 34, build-tools 34.0.0).

- **Android Studio:** abre la carpeta `android-bridge/` y corre la app. Si
  Studio pide generar el wrapper de Gradle, acepta (el repo trae
  `gradle/wrapper/gradle-wrapper.properties` fijando Gradle 8.7, pero no el
  `gradle-wrapper.jar` binario).
- **Terminal:** con Gradle 8.7 instalado,
  `cd android-bridge && gradle assembleDebug` deja el APK en
  `app/build/outputs/apk/debug/app-debug.apk`.

Versiones fijadas y compatibles: Gradle 8.7, AGP 8.5.2, Kotlin 2.0.20,
compile/target SDK 34, minSdk 26. Única dependencia externa: OkHttp
(WebSocket), más AndroidX core/appcompat mínimos. UI con Views/XML, sin
Compose.

## Cómo usarla

1. Despliega el servidor del repo ([`../server/`](../server/)) en un host con
   HTTPS (Render, Railway, VPS…) o córrelo en tu red local para probar.
2. En el reloj activa **Transmisiones de datos de frecuencia cardíaca** y
   deja esa pantalla activa (o inicia el ejercicio desde ahí).
3. En la app escribe la URL del servidor y pulsa **Iniciar** (o pulsa
   **Escanear QR** y apunta al código QR que muestra el dashboard: la URL
   se rellena y se guarda sola, sin teclear la IP):
   - En internet: `wss://tu-servidor` (también acepta `https://…` o solo el
     host, y lo convierte).
   - En tu red local: `ws://192.168.1.10:8080` (el tráfico sin cifrar está
     permitido solo para este caso; en internet usa siempre `wss://`).
4. La app busca el reloj, se conecta y empieza a transmitir. Bloquea el
   celular: el servicio en primer plano sigue trabajando y la notificación
   persistente muestra tu BPM y el estado.
5. El dashboard (`/` del servidor) se ve desde cualquier pantalla.

La URL queda guardada. Si el reloj se aleja o el servidor se cae, ambos lados
reconectan solos con espera creciente (1 s → 30 s). El contador de la UI dice
cuántas muestras se han enviado en la sesión.

La pantalla sigue el estilo del dashboard web: fondo negro, BPM gigante
que late con el color de la zona, gráfica neón en vivo de los últimos
10 minutos y tarjetas oscuras. **Al girar el celular a horizontal** se ve
como el dashboard: gráfica protagonista a pantalla completa, BPM gigante
encimado arriba a la izquierda, gauge circular de %FCmáx arriba a la
derecha, tendencia vs hace 60 s y las métricas en una franja compacta
abajo (URL, QR e Iniciar/Detener quedan en una fila discreta; los ajustes
personales y las barras de zona se editan en vertical). Girar no reinicia
la sesión: el servicio sigue corriendo y la gráfica conserva su historial. Muestra las **métricas de la sesión** calculadas del
stream de BPM (duración, % FCmáx y % reserva, zona y tiempo por zona,
promedio/mín/máx, TRIMP Edwards y Banister, calorías Keytel y kcal/min,
deriva cardíaca, recuperación a 60 s y FC reposo de sesión), idénticas a
las del dashboard. Abajo están los **ajustes personales** (edad, peso,
sexo, FC reposo y máxima; defaults 35 años, 75 kg, hombre, 60 y 190 bpm)
que alimentan calorías, TRIMP y % de reserva: quedan guardados, y si
editas algo con el puente corriendo, las métricas se recalculan al
momento. Fórmulas y límites en el
[README raíz](../README.md#métricas-calculadas).

## Permisos y por qué

| Permiso | Para qué |
|---|---|
| `BLUETOOTH_SCAN` (Android 12+, con `neverForLocation`) | Encontrar el reloj por BLE. No se usa para ubicarte. |
| `BLUETOOTH_CONNECT` (Android 12+) | Conectarse al reloj y leer `0x2A37`. También es el permiso que habilita el servicio en primer plano tipo `connectedDevice`. |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | En Android ≤ 11, escanear BLE exige ubicación. En 12+ solo se pide si activas «Compartir ubicación» (GPS + altitud para el mapa del dashboard/live). |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Seguir corriendo con la pantalla apagada. |
| `FOREGROUND_SERVICE_LOCATION` | Tipo de servicio adicional solo mientras «Compartir ubicación» está activo con permiso concedido. |
| `POST_NOTIFICATIONS` (Android 13+) | La notificación persistente con tu BPM/estado. Si lo niegas, el puente igual funciona. |
| `INTERNET` / `ACCESS_NETWORK_STATE` | El WebSocket al servidor. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Botón opcional para salir de la optimización de batería (ver limitaciones). |

No se usa WakeLock: el servicio en primer plano basta para recibir los
callbacks BLE y mantener el socket con la pantalla apagada.

## Compartir ubicación y temperatura (opcional)

El interruptor **Compartir ubicación y temperatura** viene **apagado**.
Si lo activas (Android pedirá el permiso de ubicación en ese momento; si
lo niegas, el interruptor vuelve a apagado), la app envía al servidor tu
GPS con altitud y velocidad cada ~2 s, y la temperatura ambiente del
sensor del celular **si tiene uno** — la mayoría de celulares no trae
sensor de temperatura ambiente, y en ese caso la app lo dice en pantalla
y no envía ninguna temperatura inventada. El dashboard y la vista
vertical `/live` muestran entonces un mapa (Leaflet + OpenStreetMap) con
un punto brillante en tu posición, altitud, temperatura, velocidad y
ritmo. Al apagar el interruptor, la app avisa al servidor y el mapa se
oculta al instante; también se oculta solo si los datos dejan de llegar
por 30 s. Puedes encenderlo/apagarlo con el puente corriendo, sin
reiniciar la sesión. Ojo: el servidor no tiene autenticación, así que
comparte ubicación solo en un servidor tuyo.

## Limitaciones honestas

- **La transmisión del reloj debe estar activa.** Si sales de esa pantalla o
  terminas el ejercicio, el reloj deja de anunciar `0x180D` y la app se queda
  en «Buscando reloj…» hasta que la reactives.
- **Solo BPM.** Por BLE no salen pace, distancia ni SpO2 (ver
  [`../research.md`](../research.md)); eso sería la fase Health Kit
  Extended. Las calorías que muestra la app son una estimación calculada
  del BPM (Keytel), no un dato del reloj.
- **El fabricante puede matar el servicio** en sesiones largas (ahorro de
  batería agresivo, sobre todo en algunos Android chinos). Mitigación: pulsa
  **Permitir ejecución en segundo plano** en la app y, si tu celular tiene
  ajuste propio de «inicio automático»/«actividad en segundo plano» para la
  app, actívalo también.
- **Sin autenticación**, igual que el resto del MVP: quien tenga la URL del
  servidor puede ver el dashboard y publicar muestras.
- **APK debug**: sin firma de release ni Play Store; se instala a mano y
  Android lo trata como app de origen desconocido.
- Huawei Health y esta app pueden pelearse la conexión BLE con el reloj
  mientras transmite; si la app no lo encuentra, cierra Huawei Health o
  apaga/enciende el Bluetooth del celular.
