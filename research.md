# Huawei Watch GT 6 Pro en tiempo real en la web: investigación técnica

> Objetivo de Bruney: ver en vivo, en una página web, los datos que genera su **Huawei Watch GT 6 Pro** mientras hace ejercicio (frecuencia cardíaca y, si se puede, ritmo/pace, distancia, calorías, SpO2, etc.), conectando el reloj a una computadora o celular que suba la información a la nube en tiempo real, con un dashboard web.
>
> Fecha de la investigación: 24 de diciembre de 2026. Fuentes enlazadas en cada sección.

---

## 0. Conclusión ejecutiva (TL;DR)

1. **La ruta más realista y rápida (MVP) es el broadcast BLE de frecuencia cardíaca del propio reloj** (*HR Data Broadcasts* / *Transmisiones de datos de frecuencia cardíaca*): el GT 6 Pro se comporta como una banda de pecho Bluetooth estándar (servicio Heart Rate `0x180D`, característica `0x2A37`) y cualquier receptor —una app Android, o Chrome con Web Bluetooth en Android/escritorio— puede leer los BPM en vivo y reenviarlos por WebSocket/MQTT a un backend en la nube que alimenta el dashboard.
   - **Advertencia honesta:** Huawei anuncia para el GT 6 Pro “Sync your heart rate data to the bike computer” y documenta la función genéricamente, y modelos GT anteriores la tienen confirmada con conexión real (GT 3, GT 5). Pero **no se encontró confirmación pública específica de conexión real con un GT 6 Pro** (Pulsoid, actualizado el 1-dic-2026, confirma GT 3 y GT 5; GT 6 base figura como “esperado” y el GT 6 Pro ni aparece). **La primera tarea es comprobar en el reloj si existe Ajustes > Transmisiones de datos de frecuencia cardíaca** y escanear con nRF Connect/LightBlue.
   - Esa vía da **solo BPM**. No transmite pace, distancia, calorías, SpO2, GPS, cadencia ni intervalos RR/HRV.
2. **La ruta oficial más completa en vivo es Health Kit Extended en Android**: una app Android puente recibe callbacks **cada 1 segundo** con duración, distancia, velocidad (de ahí sale el pace), frecuencia cardíaca, calorías, pasos y cadencia del entrenamiento en curso, y los reenvía a tu servidor. No incluye SpO2 en vivo. Requiere cuenta de desarrollador Huawei, solicitud de scopes y aprobación (semanas), y solo funciona en Android con HMS Core + Huawei Health.
3. **Health Kit en la nube (REST/OAuth) NO es tiempo real.** Huawei declara latencia de **minutos** para resumen/detalle de ejercicio y GPS, y de **horas** para HR general, SpO2, estrés, pasos y calorías diarias; y dice explícitamente que por batería los datos no se suben a la nube en tiempo real. Sirve para el histórico/post-entrenamiento, no para el dashboard en vivo.
4. **Sí se puede hacer una app en el reloj**, pero el GT 6 Pro es un **Lite Wearable** (HarmonyOS 6.0 de salida; hay unidades con 6.1): apps JS ligeras con DevEco Studio, instaladas vía Huawei Health → AppGallery, sin Wi-Fi ni eSIM. La API `@system.sensor.subscribeHeartRate` da BPM cada 5 segundos. Enviarlo fuera exige pasar por el teléfono (Wear Engine) o un `fetch` directo con restricciones serias por región/teléfono. Es viable como fase 2/3, no como MVP.
5. **Gadgetbridge ya soporta el GT 6 Pro** (desde 0.88.0) para sincronización posterior sin Huawei Health, pero su documentación dice que **compartir HR en tiempo real no está soportado** y que los workouts se sincronizan después. Útil para datos históricos y experimentación, no para streaming.
6. **SpO2 en vivo en web: no se encontró ninguna ruta oficial confirmada** para el GT 6 Pro. Lo mismo aplica a potencia virtual de ciclismo y running dynamics en vivo: existen en el reloj y en el detalle post-entrenamiento, no en una API en vivo para terceros.

**Recomendación:** MVP = broadcast BLE (solo HR) → puente (Web Bluetooth en Chrome o app Android mínima) → WebSocket → backend ligero (Cloudflare Workers/Durable Objects, Supabase Realtime o Firebase) → dashboard web. En paralelo, validar Health Kit Extended si se quieren pace/distancia/calorías en vivo y el celular es Android. El histórico completo se cubre después con Health Kit cloud, Strava o Gadgetbridge.

---

## 1. El Huawei Watch GT 6 Pro en concreto

| Aspecto | GT 6 Pro |
|---|---|
| Lanzamiento | 19 de septiembre de 2025 (París), 46 mm |
| Sistema | HarmonyOS 6.0 de salida (firmware 6.0.0.132 en reviews); unidades posteriores con HarmonyOS 6.1 según región/actualizaciones |
| Plataforma de desarrollo | **Lite Wearable / SportWatch** (como toda la serie GT), no smart wearable completo tipo Watch 4/5 |
| Sensores | Acelerómetro, giroscopio, magnetómetro/brújula, barómetro, luz ambiental, óptico HR/SpO2 (TruSense), temperatura, ECG (electrodo lateral, 30 s), profundidad; rigidez arterial y análisis de arritmias por onda de pulso |
| GNSS | Doble banda multisistema: GPS, GLONASS, BeiDou, Galileo, QZSS, NavIC (L1/L5 según constelación) |
| Conectividad | Bluetooth 6.0 BR+BLE, NFC. **Sin eSIM/LTE y sin Wi-Fi**: llamadas y datos dependen del teléfono |
| Batería | 867 mAh; Huawei declara hasta 21 días uso ligero, 12 días típico, 7 días con AOD, 40 h deporte al aire libre/GNSS |
| Funciones deporte nuevas | Potencia virtual de ciclismo y cadencia estimada en tiempo real sin potenciómetro; FTP con potenciómetro BLE; sensores externos BLE (banda HR, cadencia, potencia, velocidad); teléfono como ciclocomputadora vía Huawei Health; running dynamics (balance de contacto, oscilación vertical, zancada, tiempo de contacto); trail con pendiente en tiempo real y ritmo corregido por pendiente, mapas offline |

Fuentes: ficha y especificaciones oficiales https://consumer.huawei.com/my/wearables/watch-gt6-pro/ y https://consumer.huawei.com/qa/wearables/watch-gt6-pro/specs/ ; reviews https://www.notebookcheck.net/More-features-and-a-titanium-build-Huawei-Watch-GT-6-Pro-review.1120135.0.html y https://www.phonearena.com/reviews/huawei-watch-gt6-pro-review_id7671 ; página GT 6 Pro con FC a ciclocomputador https://consumer.huawei.com/ca/wearables/watch-gt6-pro/ y https://consumer.huawei.com/uk/wearables/watch-gt6-pro/

### Contexto breve: las demás familias

Huawei divide sus relojes en dos plataformas de desarrollo:

| Familia | Apps de terceros | Plataforma / SDK | Instalación | Red propia |
|---|---|---|---|---|
| Watch GT 2 / GT 2e | **No** (solo preinstaladas y esferas) | LiteOS antiguo | — | No |
| Watch GT 2 Pro, GT 3/4/5/**6** y Pro | Sí, ligeras | Lite Wearable, DevEco Studio, JS/HML/CSS, APIs `@system.*` | Huawei Health (teléfono) → AppGallery | No (GT 6 sin Wi-Fi ni celular) |
| Watch Fit 2/3/4 | Sí, ligeras | Lite Wearable, JS | Huawei Health → AppGallery | No |
| Watch Ultimate original | Sí, ligeras | Lite Wearable | Huawei Health → AppGallery | Sin eSIM |
| Watch 4/4 Pro, Watch 5, Ultimate 2 | Sí, completas | Smart Wearable, HarmonyOS completo, ArkTS/ArkUI | AppGallery en el propio reloj | eSIM + Wi-Fi (según región/operador) |

Fuentes: guía Lite Wearable oficial (series GT, Watch D y FIT) https://developer.huawei.com/consumer/en/doc/lite-wearable-guides/lite-wearable-bpta-guide?istab=1&m=1 ; instalación en GT/Fit e iPhone https://consumer.huawei.com/nz/support/content/en-us16066729/ ; instalación en Watch 4/5/Ultimate 2 https://consumer.huawei.com/uk/support/content/en-gb16007003/ ; plantillas DevEco https://developer.huawei.com/consumer/en/doc/doccenter-deveco-studio/ide-template

Ojo: que el GT 6 Pro muestre “HarmonyOS 6” **no** lo convierte en smart wearable completo. Sigue siendo lite wearable: su app se escribe en JS con APIs `@system.*`, no en ArkTS/ArkUI como un Watch 5.

---

## 2. Apps de terceros en el GT 6 Pro: qué se puede y qué no

### Instalación

Huawei incluye explícitamente el GT 6 Pro entre los productos compatibles con gestión de apps. El flujo no es AppGallery en el reloj, sino: **Huawei Health en el teléfono → ficha del reloj → AppGallery → Instalar**. Solo las apps de terceros se pueden desinstalar. Con iPhone solo ciertos modelos lo soportan; el manual del GT 6 Pro consultado era más restrictivo (no funcionaba emparejado con iPhone), así que depende de región, firmware y versión de Huawei Health. Si AppGallery no aparece en la ficha del dispositivo, no está disponible.

Fuentes: https://consumer.huawei.com/sg/support/content/en-gb16066729/ y contraste con smart watches https://consumer.huawei.com/uk/support/content/en-gb16007003/

### Desarrollo (DevEco Studio, Lite Wearable)

- IDE: **DevEco Studio**, plantilla `[Lite] Empty Ability`, tipo de dispositivo `Lite Wearable`.
- Lenguaje/UI: **JavaScript + HML + CSS**; APIs `@system.*`.
- Depuración: el reloj lite no se conecta directo a DevEco ni admite depuración Wi-Fi. Se firma el HAP manualmente, se copia al teléfono y se instala con **Huawei Health + DevEco Assistant** por Bluetooth; la guía oficial indica que ese flujo usa teléfonos Huawei anteriores a HarmonyOS 5. Es un proceso engorroso para iterar.
- Distribución pública: AppGallery (con variantes por forma de pantalla vía `distroFilter`).

Fuentes: https://developer.huawei.com/consumer/en/doc/doccenter-deveco-studio/ide-template , https://developer.huawei.com/consumer/en/doc/doccenter-deveco-studio/ide-run-device , https://developer.huawei.com/consumer/en/multidevice/wearables/lite/

### Leer sensores desde la app del reloj

Sí, frecuencia cardíaca en tiempo real desde la app instalada:

```js
import sensor from '@system.sensor';

sensor.subscribeHeartRate({
  success: (ret) => {
    console.info(ret.heartRate); // bpm
  },
  fail: (data, code) => {}
});
```

- Devuelve `heartRate` en bpm, callback **cada 5 segundos**.
- Requiere permiso `ohos.permission.READ_HEALTH_DATA`.
- Marcada para Lite Wearable API 12+.
- También hay APIs de acelerómetro, brújula, distancia, podómetro, barómetro, giroscopio, etc.
- **No hay evidencia** de que una app lite de terceros acceda, durante un entrenamiento nativo, a pace, calorías, SpO2, potencia virtual o running dynamics completos. Habría que validarlo en hardware; probablemente la app tendría que registrar su propio “entrenamiento” con los sensores que sí expone.

Fuente: https://developer.huawei.com/consumer/en/doc/doccenter-references/api/js-apis-system-sensor

En Watch 4/5 (contexto) la API es `@ohos.sensor` con `SensorId.HEART_RATE`, suscripción continua y frecuencia de reporte configurable: https://developer.huawei.com/consumer/en/doc/doccenter-references/api/js-apis-sensor

### Sacar los datos del reloj

El GT 6 Pro no tiene Wi-Fi ni eSIM, así que todo sale por Bluetooth al teléfono. Dos vías:

1. **Wear Engine P2P (la robusta):** app lite en el reloj → mensajes Bluetooth propietario → app compañera en el teléfono → HTTPS/WebSocket a tu servidor. Wear Engine es el puente oficial teléfono↔reloj (mensajes y archivos), requiere solicitar acceso al servicio y permisos; un desarrollador individual solo puede pedir permisos básicos (info del dispositivo, notificaciones). El permiso `HEALTH_SENSOR` (leer ECG/PPG/HR del wearable desde la app del teléfono) está restringido a instituciones de investigación cualificadas con confirmación previa de Huawei — no cuentes con él.
   - https://developer.huawei.com/consumer/en/doc/connectivity-Guides/service-introduction-0000000000018585?source=post_page-----c64f6d5148df---------------------------------------
   - https://developer.huawei.com/consumer/en/doc/harmonyos-guides/wearengine_apply
2. **`fetch` directo desde el reloj (con reservas serias):** existe en lite wearables, pero Huawei documenta que un Watch GT 5 o anterior emparejado con iPhone no puede iniciar `fetch`, que los sports watches en Europa no pueden iniciar `fetch`, y límites de tamaño (cabecera ~2 KB, paquete ~7 KB). Depende de región, teléfono y firmware: no debe ser la única ruta.
   - https://developer.huawei.com/consumer/en/doc/lite-wearable-guides/lite-wearable-bpta-guide?istab=1&m=1

Riesgo adicional: no hay garantía documental de ejecución prolongada en segundo plano para apps lite de terceros con la pantalla apagada; guías de la comunidad afirman que lite wearable carece de gestión de tareas en segundo plano. Hay que probarlo en el reloj real antes de diseñar encima: https://github.com/Explore-In-HMOS/hmos-user-guides/blob/HEAD/lite-wearable-technical-guide/README.md

**Veredicto apps en el reloj:** viable para HR cada 5 s + sensores básicos con puente en el teléfono, pero con fricción de desarrollo (firma manual, DevEco Assistant, permisos Wear Engine) muy superior al broadcast BLE. Es fase 2/3, no MVP.

---

## 3. Broadcast de frecuencia cardíaca por BLE (la vía del MVP)

### Qué es

**HR Data Broadcasts** convierte el reloj en un sensor de FC Bluetooth para apps y dispositivos de terceros, igual que una banda de pecho BLE. Huawei no publica el UUID en su soporte, pero las apps receptoras lo tratan como el perfil estándar **Heart Rate Service `0x180D` / Heart Rate Measurement `0x2A37`**. El reloj se anuncia con nombres tipo “HUAWEI WATCH HR” más un código corto.

Fuentes: soporte oficial ES https://consumer.huawei.com/mx/support/content/es-us15827504/ ; EN con notas de desconexión y ahorro de batería https://consumer.huawei.com/ca/support/content/en-us15827504/ ; nombre BLE anunciado https://bikeiq.app/works-with/huawei-watch-heart-rate

### Estado en el GT 6 Pro: probable, no confirmado públicamente

- A favor: Huawei anuncia en el GT 6 Pro sincronizar la FC con el ciclocomputador y convertir el teléfono en ciclocomputadora; la función está documentada genéricamente; GT 3 y GT 5 tienen conexión real confirmada por Pulsoid.
- En contra: Pulsoid (actualizado 1-dic-2026) confirma GT 3 y GT 5, pone GT 5 Pro/GT 6/GT 7 como “esperados sin conexión confirmada” y **el GT 6 Pro no aparece**. Tampoco se encontró confirmación específica con Zwift, Strava, Wahoo o ciclocomputadora para el GT 6 Pro.
- Huawei dice: si la opción no aparece en Ajustes, el modelo no la soporta. **Primera comprobación: buscar el menú en tu unidad.**

Fuentes: https://blog.pulsoid.net/post/show-your-heart-rate-on-stream-with-huawei-devices , https://consumer.huawei.com/uk/wearables/watch-gt6-pro/ , https://consumer.huawei.com/sg/wearables/watch-gt6/

Contexto de modelos confirmados con conexión real (Pulsoid): Band 6/6 Pro/7/8/9/10/11, Watch 4/4 Pro, Watch 5 (solo ahorro de batería), Watch 6 Pro, Watch Fit 2/3/mini, Watch GT 3 y GT 5. Watch 5, Ultimate 2 y Ultimate Design Royal Gold solo transmiten en modo de ahorro de batería según Huawei.

### Activación

1. En el reloj, abrir la lista de aplicaciones.
2. **Ajustes > Transmisiones de datos de frecuencia cardíaca** (*Settings > HR Data Broadcasts*).
3. Tocar **√** para empezar a transmitir: mide FC continuamente y los receptores pueden buscarlo y conectarse.
4. Opcional: tocar **Hacer ejercicio / Go workout**, elegir deporte e iniciarlo; la transmisión continúa durante el entrenamiento.
5. Para salir: en la pantalla de transmisiones, botón superior/lateral y √; si hay entrenamiento, mantener pulsado el botón superior con pantalla encendida para finalizarlo.

Matices: en modelos antiguos (GT Runner, GT 3, Fit mini) el flujo exigía iniciar entrenamiento para transmitir; en modelos actuales basta la pantalla de broadcast, pero salir de ella lo detiene. En wearables de **una sola conexión**, el reloj **se desconecta de Huawei Health** durante el broadcast y reconecta al apagarlo; no está confirmado si el GT 6 Pro es de conexión única o mantiene ambas.

Fuentes: https://consumer.huawei.com/mx/support/content/es-us15827504/ , https://blog.pulsoid.net/post/show-your-heart-rate-on-stream-with-huawei-devices , ejemplos de conexión única https://www.funfitland.com/faq

### Qué datos van y cuáles no

| Dato | ¿Por broadcast BLE? |
|---|---|
| Frecuencia cardíaca (bpm) en vivo | **Sí** |
| Intervalos RR / HRV | No (Huawei clasificado “heart rate only, no HRV”) |
| Contacto con la piel / energía gastada (flags opcionales de `0x2A37`) | Sin confirmar; asumir que no. Verificable inspeccionando el byte de flags con nRF Connect (bit 3 = energía, bit 4 = RR, bits 1–2 = contacto) |
| Pace / velocidad | No (sin campos en el perfil; si la app receptora lo muestra, lo calcula con su GPS) |
| Distancia, calorías | No |
| SpO2 | No |
| GPS, cadencia, potencia, temperatura, ECG | No |

Fuentes: https://pulse.fairstream.live/en/zarizeni.html , https://bikecompanion.app/en/broadcast-heart-rate-watch-to-phone/ , estructura de `0x2A37` https://blog.blefluttercourse.com/blog/flutter-ble-heart-rate-monitor

### Otros perfiles BLE de salida: no

No hay evidencia de que el reloj emita como servidor FTMS `0x1826`, Running Speed and Cadence `0x1814`, Cycling Speed/Cadence `0x1816`, Cycling Power `0x1818`, Battery `0x180F` ni Pulse Oximeter `0x1822`. Lo documentado es lo contrario: el reloj como **receptor** de accesorios BLE (banda HR, velocidad/cadencia, potenciómetro) en Ajustes > Más conexiones > Dispositivos de salud y fitness: https://consumer.huawei.com/ca/support/content/en-us15862676/

Tampoco es ANT+: equipos que solo acepten ANT+ o el protocolo propietario de 5 kHz de gimnasio no lo verán; el receptor debe aceptar sensor BLE de FC estándar.

### Experiencias reales con receptores

- **Pulsoid** (iOS/Android/Windows): conexión confirmada con los modelos listados; BPM para streaming. Advierte lag del sensor óptico ante cambios bruscos y recomienda banda pectoral para streaming serio; en Windows ha habido desconexiones y recomienda pasar por el teléfono.
- **BikeCompanion** (iPhone/Android): lo empareja como sensor BLE estándar y puede exportar a Strava/intervals.icu. Advierte: no emparejarlo en ajustes Bluetooth del teléfono y desconectarlo de otras apps que puedan quedarse el canal BLE.
- **Bike IQ** (iPhone): lo lee “como una banda de pecho”, reconecta solo en salidas posteriores.
- **FunFitLand** (VR/Meta Quest): funciona con GT 3, GT 4, Watch D2, Band 9; hay que quedarse en la pantalla de broadcast o iniciar entrenamiento desde ahí.
- **Strava directo como sensor:** sin prueba Huawei-específica concluyente; la vía fiable es grabar con una app que sí lo lea y sincronizar, o sincronizar el entrenamiento ya grabado desde Huawei Health (posterior, no en vivo).
- **Zwift/Wahoo:** sin confirmación sólida Huawei-específica; en teoría cualquier HRM BLE sirve en Zwift, pero hay que probarlo modelo a modelo: activar broadcast antes de buscar, buscar desde la pantalla de sensores, no desde ajustes Bluetooth.

Fuentes: https://blog.pulsoid.net/post/show-your-heart-rate-on-stream-with-huawei-devices , https://bikecompanion.app/en/broadcast-heart-rate-watch-to-phone/ , https://bikeiq.app/works-with/huawei-watch-heart-rate , https://www.funfitland.com/faq , https://mapulse.app/en/compatible-watches , https://support.zwift.com/ja/connecting-a-heart-rate-monitor-Hk0MimWlS

Limitación física: sensor óptico de muñeca = más lag y artefactos que banda de pecho, sobre todo en intervalos, pesas o correa floja. Ajustar bien la correa importa.

---

## 4. Huawei Health Kit / Health Service Kit

### 4.1 Nube (REST + OAuth 2.0): histórico, no tiempo real

- Vía recomendada por Huawei para multiplataforma (Android, iOS, web). Leer/escribir salud y fitness con autorización por tipo de dato, basada en HUAWEI ID.
- OAuth: flujo de código de autorización; access token 60 minutos; refresh token 180 días con `access_type=offline`; llamadas con `Authorization: Bearer`.
- Solo se puede consultar información generada **después** de que el usuario autorizó tu app.
- Webhooks de cambio: sí existen (suscripciones con callback HTTP firmado HMAC-SHA256, responder 204 y luego consultar la API), pero avisan de que hay datos nuevos **en la nube**, no son stream del reloj; la documentación los trata como capacidad de desarrollador empresarial.

Fuentes: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/application_description-0000001418052318 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/web-refresh-access-token-0000001050048952 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/faq-0000001476980529 , https://developer.huawei.com/consumer/en/doc/HMSCore-References/subscriber-records-0000001088575341 , https://developer.huawei.com/consumer/en/doc/HMSCore-References/subscriber-event-0000001076878214

**Latencia oficial (clases, no SLA):**

| Dato en la nube | Disponibilidad |
|---|---|
| Resumen de ejercicio | Minutos |
| Detalle de ejercicio (HR, velocidad, cadencia, altitud, potencia, forma de carrera…) | Minutos |
| GPS del ejercicio | Minutos |
| Sueño, peso/composición, ECG, temperatura, presión, glucosa, VO2max | Minutos |
| HR dinámica/reposo/HRV general | Horas |
| SpO2 | Horas |
| Estrés | Horas |
| Pasos, distancia, calorías, altitud, intensidad, horas activas (diario) | Horas |

Huawei lo dice explícitamente: por consumo de batería, los datos de Huawei Health **no se suben a la nube en tiempo real**; abrir la app y sincronizar manualmente puede forzar la actualización. La latencia real depende de Bluetooth, red del teléfono y de que Huawei Health pueda correr en segundo plano. Modelo: reloj → Huawei Health (teléfono) → nube Huawei → tu servidor, normalmente con el entrenamiento ya terminado.

Fuentes: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/data_description-0000001467889369 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/overview-0000001147638696 , sincronización https://consumer.huawei.com/au/support/content/en-gb01057432/

Tipos de datos (según modelo y monitorización activada): HR general y de ejercicio (puntos y resumen media/máx/mín), HRV, SpO2, estrés, sueño con fases, actividad diaria, más de 100 tipos de ejercicio con resumen/detalle (velocidad → pace derivado, cadencia, altitud, potencia, forma de carrera, distancia, calorías), GPS, peso/grasa/BMI, presión, glucosa, temperatura, ECG, VO2max, salud reproductiva.
Fuentes: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/heart-rate-0000001131423780 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/exercise-heart-rate-0000001274012996 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/obtain-smart-watch-data-0000001365189921

### 4.2 Android SDK, capacidades extendidas: tiempo real local (la ruta completa)

La excepción en vivo es **local, en el teléfono Android**, no en la nube:

- HR en tiempo real y datos de workout en tiempo real: latencia “en segundos”, **callback cada 1 segundo**.
- `registerSportData` / `unregisterSportData` para suscribirse; `startSport` / `stopSport` para iniciar/terminar.
- Datos en vivo: **duración, distancia, velocidad, frecuencia cardíaca, calorías, pasos, cadencia** y, según actividad, brazadas/ritmo de brazada. El pace se deriva de velocidad o distancia/tiempo. **SpO2 no está en el paquete en vivo** (en Extended figura con latencia de horas); tampoco potencia virtual ni running dynamics.
- Tipos que puede iniciar directo: caminata exterior, carrera exterior, ciclismo exterior, carrera interior. También recibe datos si el entrenamiento se inicia en Huawei Health o en equipamiento compatible.
- Solo teléfonos, no smartwatches, para esta API.
- Requisitos: EMUI 4.0+ o Android 6–13 según la página, HMS Core APK 5.1.0.300+, Huawei Health instalada; en teléfonos de terceros las restricciones de segundo plano pueden limitar las llamadas. Para capacidades básicas: HMS Core 5.0.4.300+, Huawei Health 11.0.0.512+, Android 7–16/HarmonyOS; dependencia Maven `com.huawei.hms:health:{version}`.

Fuentes: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/extended-introduction-0000001050060843 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/harmonyos-obtaining-real-time-activity-data-0000001199599590 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/dev-process-0000001050166278

Arquitectura con esto: `GT 6 Pro → Huawei Health (Android) → tu app Android (Health Kit Extended) → WebSocket/HTTPS → tu backend → dashboard`. El reenvío a tu servidor es responsabilidad tuya; Huawei no lo hace.

### 4.3 Requisitos de desarrollador, aprobación, regiones

No es registro instantáneo:

1. Registrar y verificar cuenta de desarrollador Huawei (recomiendan empresarial).
2. Solicitar HUAWEI ID (~3 días laborables según una guía).
3. Solicitar Health Service Kit y scopes concretos de lectura/escritura (ej.: `https://www.huawei.com/healthkit/heartrate.read`, `.../activity.read`, `.../location.read`, `.../activityrecord.read`).
4. Revisión manual de scopes de prueba: ~10–15 días laborables. Si aprueban: **test scopes, límite 100 usuarios**.
5. Antes de lanzamiento comercial: segunda verificación (materiales, checklist, vídeo) ~15 días laborables; luego scopes formales en ~24 h y sin límite.
6. El usuario debe autorizar scopes y habilitar Health Service Kit dentro de Huawei Health; tu app debe ofrecer revocación.

Individual vs empresa: datos en nivel básico y avanzado; **el avanzado no está abierto a desarrolladores individuales** (cuenta empresarial + aprobación). Para individuales, la app debería estar en AppGallery o los datos pueden no abrirse. Empresas fuera de Europa/Japón/China continental: capital desembolsado CNY 500.000 (básico) / CNY 5 millones (avanzado) según Huawei. Sin datos de menores. **Hay que confirmar el nivel exacto del scope de tiempo real antes de diseñar el producto.**

Fuentes: https://developer.huawei.com/consumer/en/doc/hmscore-guides/access-process-0000001624467736 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/apply-kitservice-0000001050071707 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/verification-0000001211587947 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/application-qualification-description-0000001425636570 , scopes https://developer.huawei.com/consumer/en/doc/hmscore-guides-v5/scope-list-0000001055419280-V5 , autorización https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/extended-requesting-user-authorization-0000001071733944

Regiones/teléfonos: la lista de capacidades básicas incluye **México** y gran parte de Latinoamérica/Europa. Hay enrutamiento por sitio/región (petición cruzada → 403/121001 con `Location` al dominio correcto). Android no Huawei: documentación posterior indica soporte con Android 6.0+ (Huawei Health 11.0.1.512+ en no Huawei); HMS Core, Huawei Health y permisos de segundo plano son el cuello de botella. **iPhone: sin SDK nativo equivalente**; solo REST post-sincronización (con SDK ligero de autorización que redirige a Huawei Health/HTML5, Huawei Health iOS 16.1.4.306+). El kit HarmonyOS nativo para teléfonos/tablets está solo en China continental; no confundirlo con el HMS Health Service Kit internacional.

Fuentes: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/countries_and_regions-0000001470884353 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/version-change-history-0000001057072287 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/faq-0000001477339981 , https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/cloud-free-auth-login-overview-0000002054076576 , https://developer.huawei.com/consumer/en/doc/harmonyos-guides/health-service-kit-ability

### 4.4 Puentes oficiales/terceros (histórico)

- **Strava desde Huawei Health:** sincronización nativa de entrenamientos ya registrados en países seleccionados de Europa, Latinoamérica, Asia-Pacífico y África (Me → Privacy management → Data sharing and authorization → Strava). No es streaming.
- **Apple Health / Health Connect:** la declaración de privacidad de Huawei Health (Hong Kong, sep-2026) dice que puede compartir datos de fitness y sueño con Apple HealthKit y Health Connect con autorización, desde el mismo menú; disponibilidad exacta variable por país/versión/tipo de dato, verificar en el teléfono.
- **Health Sync** (tercero, de pago): lee Huawei Health (Android/iOS) y escribe a Strava/Apple Health/Health Connect según plataforma; depende de autorización cloud y región.

Fuentes: https://www.androidauthority.com/how-to-sync-huawei-health-with-strava-3182027/ , https://privacy-dre.dbankcdn.com/agreement/scope/huawei/health/privacy-statement/hkgroup_b0_20261016_0/default/privacy-statement-en-gb.htm , https://appsforstrava.com/app/health-sync

---

## 5. Vías no oficiales

### 5.1 Gadgetbridge (Android, open source)

- Soporte Huawei/Honor amplio y **GT 6 Pro añadido en 0.88.0** (en esa versión ECG y rigidez arterial se activaban pero aún no se sincronizaban; HRV/sueño/HR reposo/emociones para Huawei en general, no todo validado en GT 6 Pro). Resumen del proyecto: “mostly supported, with some missing features and known issues”, y no requiere la app oficial.
- Sincroniza histórico: pasos, calorías, HR y HR reposo, SpO2, estrés, temperatura, HRV, VO2max de actividades, sueño (TruSleep con fases en HarmonyOS 5+ desde 0.87.0; en antiguos solo inicio/fin), workouts con HR, velocidad, cadencia, zancada, ground contact time, impacto, swing angle, natación, calorías, potencia ciclista, altitud y **track GPS**, según modelo/tipo. Además notificaciones, alarmas, batería, clima, watchfaces, música, etc.
- **Limitación clave: “Real time data” figura en “Not supported (yet)”**; la página de particularidades Huawei dice que compartir HR no está soportado, los workouts se sincronizan después (todos desde el último sincronizado), no se puede sincronizar actividad y workouts a la vez, y GPS lento (~10 min) por falta de aGPS.
- Emparejamiento: sin app oficial si el reloj nunca se vinculó o tras factory reset. Si ya estuvo en Huawei Health y quieres alternar sin resetear, necesitas el **Huawei account ID de 17 dígitos** (cookie `userId` en Huawei Cloud, `login_data.xml` con root, o `huid=` en `adb logcat`). No desemparejar en la app oficial (invalida la auth key). En HarmonyOS 6.1+ la instalación de watchfaces personalizadas puede fallar por firma por instalación desde servidor Huawei.

Fuentes: https://gadgetbridge.org/basics/topics/huawei-honor/ , https://gadgetbridge.org/blog/release-0_88_00/ , https://gadgetbridge.org/internals/topics/huawei-honor-specifics/ , https://gadgetbridge.org/basics/pairing/huawei-honor-pairing/ , https://gadgetbridge.org/faq/best-device/ , repo https://codeberg.org/Freeyourgadget/Gadgetbridge

### 5.2 Protocolo propietario y otros proyectos

- **huawei-lpv2** (Python): implementación del Huawei BLE Link Protocol v2 (cabecera `0x5A`, CRC16, TLV tipo ASN.1 DER); fue base del soporte Huawei en Gadgetbridge, hoy mucho más completo. Referencia de protocolo, no solución lista para GT 6 Pro (handshake LPv3/HiChain posterior). https://github.com/zyv/huawei-lpv2/blob/HEAD/README.md y wiki https://github-wiki-see.page/m/zyv/huawei-lpv2/wiki/Wire-protocol
- Notas LPv3/HiChain: https://gist.github.com/psolyca/68fdfee0960737c1234f8d7f7a6c143a ; análisis Watch D2 (handshake 11 pasos, HMAC-SHA256, cifrado app): https://bdteo.com/huawei-watch-d2-proprietary-protocol-vendor-lockin/
- **Huawei Band Bridge** (Android + MCP, basado en Gadgetbridge): beta, probado en Band 10 (HR latido a latido, SpO2, pasos, sueño…), Band 7 parcial; matriz estrecha, no GT 6 Pro. http://github.com/miitang16-dot/huawei-band-bridge.git
- **HuaSideload** (iOS, port Swift del protocolo Gadgetbridge): empareja lite wearables, instala watchfaces `.hwt` y apps JS firmadas, canal JSON reloj↔iPhone. Para GT 6 Pro con HarmonyOS 6.1 solo documenta watchface probada; no confirma apps propias ni streaming de workout. https://github.com/burak4arslan/huawei-watch-sideload-ios
- **OpenWatch/OpenVitals**: empareja Huawei/Honor por protocolo propietario y escribe en Health Connect; anuncia HR cada 5 s durante grabación vía OpenLink en bandas capaces, pero varias funciones sin probar en banda real. Experimental. https://hale.ngo/docs/openvitals/features/smartwatches/ y https://hale.ngo/docs/openwatch/releases/0.11.0/
- **Vitaloop**: Android local-first, RFCOMM clásico + HiChain, SQLite local, export GPX/TCX; más sincronización que stream. https://vitaloop.awen.me/
- **OpenWearables**: agregador por APIs/SDKs; sync en tiempo real con SDK de proveedor (incl. Huawei) es Enterprise. No es vía BLE para un individual. https://openwearables.io/integrations

### 5.3 Extracción desde Huawei Health (histórico)

- **Export GDPR/Privacy Centre:** pedir copia con HUAWEI ID (Privacy centre → Request your data → Health); ZIP con contraseña y JSON por periodos; el correo puede tardar días y la descarga dura 21 días. https://healthmd.app/blog/export-huawei-health-data/ , https://openvalens.com/export/huawei-health
- **Ruta de un workout:** Huawei Health permite exportar ruta y subir GPX/TCX/FIT a Strava. https://faceoff.watch/articles/link-huawei-health-with-other-fitness-apps
- Conversores: Hitrava (a TCX) https://github.com/CTHRU/Hitrava ; huawei-health-to-health-connect (ejemplo limitado) https://github.com/christianeirich/huawei-health-to-health-connect
- **Base de datos local Android:** históricamente SQLite cifrado (`hihealth_003.db`, SQLCipher); métodos con root/backup dependen mucho de versión y no asumir que funcionan hoy. https://media.ccc.de/v/eh19-186-all-your-fitness-data-belongs-to-you-reverse-engineering-the-huawei-health-android-app , https://bestmcp.it/fitness-tracking/huawei-health-panel/ , https://pkg.go.dev/github.com/tommyblue/huawei-health-to-gpx
- **API cloud no oficial de la propia app:** endpoints tipo `sportdata-dr*.things.dbankcloud.*` / `/dataQuery/*`, implementación `and7ey/huawei_health` (MIT). Depende de que Huawei Health sincronice reloj→nube; “casi en vivo” solo si la app está activa subiendo; frágil ante cambios de región/host/OAuth. https://skillmd.com/skills/amirulhazym/huawei-health-cloud-sync , https://community.home-assistant.io/t/hms-core-integration-with-ha/863898/3
- **Health Sync → Health Connect → lector propio:** arquitectura casera documentada con lectura horaria a servidor local/dashboard; Health Connect no tiene todo (sin estrés ni sleep score en ese caso). https://www.mctechsolutions.eu/huawei-watch-health-data-self-hosted/ y https://appsforstrava.com/app/health-sync

### 5.4 Web Bluetooth para leer `0x180D` (clave para el MVP sin app nativa)

- Soporte práctico: **Chrome escritorio** (Windows desde 70; Linux flag experimental), **Chrome Android** (Android 6.0+), Edge, Samsung Internet, Opera. **Firefox no. Safari macOS/iOS no** (en iPhone tampoco Chrome iOS, usa WebKit). Android WebView no.
- Requisitos: HTTPS o localhost, gesto del usuario para `requestDevice()`, selector del navegador, servicios declarados en filtros/`optionalServices`, suscripción a notificaciones.
- No va a hablar el protocolo propietario Huawei/HiChain de forma práctica; la vía es broadcast estándar.

Fuentes: https://www.openpwa.net/compatibility/web-bluetooth/ , https://tomodahinata.com/en/blog/web-bluetooth-api-javascript-typescript-ble-guide , https://tooldune.com/js-web-bluetooth-table/

Ejemplo conceptual:

```js
// Debe ejecutarse desde un click, en HTTPS o localhost, Chrome/Edge.
const device = await navigator.bluetooth.requestDevice({
  filters: [{ services: [0x180d] }] // Heart Rate Service
});
const server = await device.gatt.connect();
const service = await server.getPrimaryService(0x180d);
const hrChar = await service.getCharacteristic(0x2a37); // Heart Rate Measurement
await hrChar.startNotifications();
hrChar.addEventListener('characteristicvaluechanged', (event) => {
  const value = event.target.value; // DataView
  const flags = value.getUint8(0);
  const is16Bit = flags & 0x01;
  const bpm = is16Bit ? value.getUint16(1, true) : value.getUint8(1);
  console.log('BPM:', bpm);
  // Aquí: pintar UI y/o enviar por WebSocket al backend
});
```

Notas: si el reloj no está en HR Data Broadcasts, probablemente no anunciará `0x180D` utilizable. En iOS no hay `navigator.bluetooth`: alternativa app nativa CoreBluetooth, Pulsoid iOS, o un Android/PC puente que reenvíe por red. Manejar reconexión y `gattserverdisconnected`. También hay receptores Android/Windows de ejemplo sobre `0x180D` que citan Huawei: https://raw.githubusercontent.com/XiaochangXu/HeartRateMonitor-composeui/master/README_EN.md

---

## 6. Comparativa de rutas para el GT 6 Pro

| Ruta | Datos en vivo | Latencia | Requisitos / fricción | Riesgos |
|---|---|---|---|---|
| **A. Broadcast BLE `0x180D` → Web Bluetooth (Chrome Android/PC) → WebSocket → dashboard** | Solo HR (bpm) | ~1 s (sensor óptico con lag propio) | Comprobar menú en el reloj; Chrome; HTTPS; gesto para conectar | **No confirmado públicamente en GT 6 Pro**; posible desconexión de Huawei Health; iOS sin Web Bluetooth; pestaña debe seguir viva |
| **B. Broadcast BLE → app Android puente (BLE nativo, servicio en primer plano) → WebSocket/MQTT → dashboard** | Solo HR; la app puede añadir GPS/pace/distancia/calorías estimadas del teléfono | ~1 s | Desarrollar app Android (Kotlin/Flutter BLE); permisos Bluetooth/ubicación | Igual que A en el reloj; más trabajo que A pero robusto en segundo plano |
| **C. Health Kit Extended (Android) → app puente → WebSocket → dashboard** | HR, distancia, velocidad/pace, calorías, pasos, cadencia, duración (1 s) | Segundos | Cuenta desarrollador Huawei, scopes + aprobación (semanas, límite 100 usuarios en prueba), HMS Core + Huawei Health, Android | Nivel de scope (¿individual o empresa?) por confirmar; segundo plano en teléfonos de terceros; sin SpO2/potencia/dynamics en vivo |
| **D. App lite en el reloj (`@system.sensor`) → Wear Engine → app teléfono → servidor** | HR cada 5 s + sensores básicos (acelerómetro, podómetro, barómetro…) | 5 s + Bluetooth | DevEco, firma manual, DevEco Assistant, permisos Wear Engine | Segundo plano/pantalla apagada sin garantía; sin pace/calorías/SpO2 del workout nativo confirmados; iteración lenta |
| **E. Health Kit cloud REST + webhooks** | Nada en vivo; histórico completo post-sync | Minutos (workout/GPS) a horas (HR general/SpO2) | Cuenta + scopes + aprobación; OAuth | No sirve para dashboard en vivo; datos solo desde autorización |
| **F. Gadgetbridge** | Nada en vivo documentado; histórico local completo | Post-sincronización | Android; emparejar (posible account ID/reset) | Sin real-time; GPS lento sin aGPS; puede desplazar a Huawei Health |
| **G. Puentes Strava/Health Connect/Health Sync, export, API no oficial** | Histórico / casi-en-vivo frágil | Minutos–horas, variable | Región/cuenta; a veces pago | No es stream; fragilidad ante cambios de Huawei |

Qué se vería en vivo en cada ruta, en corto: **A/B = BPM** (+ lo que el teléfono calcule). **C = BPM + pace + distancia + calorías + cadencia + pasos + duración**. **D = BPM cada 5 s + sensores crudos**. **E/F/G = nada en vivo**, todo después.

---

## 7. Arquitectura recomendada (GT 6 Pro)

### MVP (ruta A, y B si hace falta robustez)

```text
Huawei Watch GT 6 Pro
  │  HR Data Broadcasts (BLE estándar 0x180D / 0x2A37, solo bpm)
  ▼
Puente (elige uno):
  A) Página web en Chrome Android o Chrome escritorio (Web Bluetooth)
     - botón "Conectar reloj" (gesto requerido), selector BLE
     - parsea bpm, muestra local y reenvía
  B) App Android mínima (Kotlin o Flutter + flutter_blue_plus)
     - escanea/conecta al servicio 0x180D, servicio en primer plano
     - añade GPS del teléfono → pace/distancia estimados (opcional)
  │  WebSocket (wss) con mensajes JSON {ts, bpm, source}
  │  (alternativa: MQTT sobre WebSocket si ya tienes broker)
  ▼
Backend ligero en la nube (elige uno):
  - Cloudflare Workers + Durable Objects (WebSocket fan-out, barato, edge)
  - Supabase Realtime (Broadcast/Presence) + Postgres para histórico
  - Firebase Realtime Database / Firestore (Bruney ya tiene proyecto Firebase)
  - VPS propio con Node/Fastify + ws (si quiere control total)
  │  WebSocket / suscripción realtime
  ▼
Dashboard web (página estática + JS):
  - BPM grande en vivo, gráfica de HR vs tiempo (canvas/uPlot/Chart.js)
  - zonas de FC, min/máx/media de la sesión, tiempo en zona
  - estado de conexión del reloj/puente, latencia
  - histórico de sesiones guardadas
```

Decisiones de diseño:

- **El puente es obligatorio**: el reloj no tiene Wi-Fi/eSIM y su BLE no llega a internet. El celular (o la compu junto a la caminadora/bici) hace de gateway, tal como planteó Bruney.
- **Web Bluetooth primero** porque no requiere instalar nada ni permisos de tienda: la misma página que captura puede ser el dashboard local, y otra vista (o la misma en otra pantalla) consume del backend. Limitación: Chrome Android/escritorio, pestaña viva, reconexión manual tras corte. Para entrenar en exterior con el teléfono en el bolsillo, la app Android puente (B) es más robusta (servicio en primer plano, reconexión automática, GPS propio).
- **Protocolo de mensajes simple y versionado**: `{ "v": 1, "ts": 1735..., "type": "hr", "bpm": 142 }`, más `session_start/session_stop`, `ping`. Guardar crudo en backend para gráficas e histórico.
- **Autenticación mínima**: token personal en el puente y en el dashboard si es solo para Bruney; si será público (stream), vista de solo lectura sin token y escritura solo con token.
- **Pace/distancia/calorías en el MVP**: no vienen del reloj por BLE. Opciones: GPS del teléfono puente (pace/distancia reales en exterior; calorías estimadas por fórmula con peso/edad/HR) o esperar a la ruta C. En interior (caminadora/bici), sin sensor FTMS del reloj, pace/distancia tendrían que venir de la máquina o introducirse a mano.
- **SpO2 en vivo**: fuera del MVP; no hay ruta confirmada. Quedará en el histórico post-entrenamiento.

### Ruta completa en vivo (fase posterior, si Android y aprobación Huawei)

```text
GT 6 Pro → Huawei Health (Android) → app Android con Health Kit Extended
  (callback 1 s: HR, distancia, velocidad, calorías, pasos, cadencia, duración)
  → WebSocket → mismo backend → mismo dashboard (más métricas)
```

Reutiliza backend y dashboard del MVP; solo cambia la fuente y se añaden tarjetas de pace/distancia/calorías/cadencia. Antes de construirla: confirmar nivel del scope en tiempo real para desarrollador individual en México y tiempos de aprobación.

### Histórico y post-entrenamiento

- Health Kit cloud REST + webhooks para importar workouts completos (con GPS, detalle HR/velocidad/cadencia/potencia/forma de carrera) minutos después de terminar, y HR/SpO2/sueño con latencia de horas.
- O sincronización a Strava desde Huawei Health si la región lo permite, y leer de Strava.
- O Gadgetbridge si se quiere independencia de Huawei Health y datos locales (aceptando sus limitaciones).

Esto permite cerrar el círculo en el dashboard: en vivo ves BPM (y pace si ruta C); al terminar, la sesión se completa con el track y métricas oficiales.

---

## 8. Plan de implementación por fases

### Fase 0 — Validación en hardware (1 tarde, bloqueante)

1. En el GT 6 Pro: buscar **Ajustes > Transmisiones de datos de frecuencia cardíaca**. Si no existe, el MVP BLE no es viable en esa unidad/firmware y se pasa directo a evaluar ruta C/D.
2. Activarlo y escanear con **nRF Connect** (Android) o LightBlue: confirmar servicio `0x180D`, característica `0x2A37`, notificaciones con bpm cambiando, byte de flags (¿RR? ¿contacto? ¿energía?), nombre anunciado.
3. Probar: ¿Huawei Health se desconecta durante el broadcast? ¿Se puede iniciar un entrenamiento nativo desde la pantalla de broadcast y mantener emisión + registro en el reloj? ¿Qué pasa al salir de la pantalla / apagar pantalla?
4. Prueba rápida con una app receptora conocida (Pulsoid o BikeCompanion) y con una página Web Bluetooth de prueba en Chrome Android.
5. Anotar: modelo exacto, versión HarmonyOS/firmware, teléfono y versión de Huawei Health. Todo lo demás depende de esto.

### Fase 1 — MVP HR en vivo (días)

1. Página puente+dashboard local con Web Bluetooth: conectar, BPM grande, gráfica en vivo, zonas. Sin backend todavía (misma pestaña).
2. Backend realtime: elegir Cloudflare/Supabase/Firebase; endpoint WebSocket con token; guardar muestras de sesión.
3. Puente reenvía `{ts, bpm}`; dashboard remoto (otra pantalla/dispositivo) consume y grafica. Indicador de conexión/latencia y reconexión.
4. Sesiones: inicio/fin manual, resumen (media/máx, tiempo en zona), histórico simple.
5. Despliegue HTTPS (requisito Web Bluetooth) — GitHub Pages sirve para el front estático; el WebSocket va al backend elegido.

Entregable: ver tu FC en vivo en una web desde cualquier pantalla mientras entrenas con el teléfono cerca.

### Fase 2 — Puente Android robusto + métricas del teléfono (1–2 semanas)

1. App Android mínima (Kotlin o Flutter): conexión BLE `0x180D`, servicio en primer plano, reconexión automática, cola offline y reenvío WebSocket/MQTT.
2. GPS del teléfono: pace/distancia en exterior; calorías estimadas; cadencia por acelerómetro del teléfono si aplica.
3. Dashboard: tarjetas pace/distancia/calorías estimadas, mapa en vivo opcional, marcadores de vueltas.
4. Solo si el celular es iPhone: app iOS CoreBluetooth equivalente (Web Bluetooth no existe en iOS).

### Fase 3 — Health Kit Extended (si se quiere lo oficial completo; semanas por aprobación)

1. Cuenta de desarrollador Huawei, solicitar HUAWEI ID + Health Service Kit y scopes; confirmar nivel individual/empresa del scope en tiempo real en México.
2. Integrar SDK Android (`com.huawei.hms:health`), autorización del usuario, `registerSportData`, mapear callback de 1 s al mismo protocolo de mensajes.
3. Dashboard con pace/distancia/calorías/cadencia oficiales del reloj; comparar contra GPS del teléfono.
4. Riesgos: aprobación lenta o denegada para individual, segundo plano en teléfono no Huawei, cambios de HMS/Huawei Health.

### Fase 4 — Histórico completo y cierre de sesión

1. Health Kit cloud REST + webhook de cambio para importar el workout terminado (GPS, detalle, SpO2, etc.) y enlazarlo con la sesión en vivo; o Strava/Gadgetbridge según preferencia.
2. Dashboard: sesiones pasadas con track en mapa, gráficas HR/pace/altitud, SpO2 y sueño del día (con su latencia de horas, etiquetado como tal).

### Fase 5 (opcional/experimental) — App lite en el reloj

1. DevEco Studio, app JS lite con `@system.sensor.subscribeHeartRate` (5 s) y sensores básicos; despliegue vía Huawei Health + DevEco Assistant.
2. Wear Engine P2P a la app puente; validar segundo plano con pantalla apagada y durante entrenamiento nativo.
3. Solo tiene sentido si aporta algo que el broadcast no da (p. ej. acelerómetro/podómetro crudos o UI propia en el reloj); si no, es fricción sin beneficio.

### Riesgos y limitaciones honestas

- **El broadcast BLE del GT 6 Pro no está confirmado públicamente**: si el menú no existe o no emite `0x180D`, el MVP se cae y quedan rutas C (aprobación Huawei) o D (app lite). Por eso la Fase 0 va primero.
- **Solo HR por BLE**: pace/distancia/calorías/SpO2 en vivo no salen del reloj por esa vía; pace/distancia pueden venir del GPS del teléfono, SpO2 en vivo no tiene ruta confirmada.
- **Posible desconexión de Huawei Health** durante el broadcast (modelos de conexión única): notificaciones/sincronización pausadas mientras transmites; el entrenamiento iniciado desde la pantalla de broadcast debería seguir registrándose en el reloj, verificar en Fase 0.
- **Sensor óptico**: lag y artefactos vs banda de pecho; correa ajustada.
- **Web Bluetooth**: solo Chrome/Edge (Android/escritorio), HTTPS, gesto de conexión, pestaña viva; nada en iOS.
- **Health Kit**: aprobación de scopes lenta, posible exigencia de empresa para datos avanzados, límite 100 usuarios en prueba, latencia cloud minutos/horas, datos solo desde autorización, enrutamiento por región.
- **App lite**: firma/despliegue engorroso, `fetch` restringido por región/teléfono, segundo plano sin garantía, HR cada 5 s.
- **Gadgetbridge**: sin tiempo real, GPS lento sin aGPS, posible conflicto con Huawei Health y watchfaces en HarmonyOS 6.1+.
- **Cambios de firmware/región** pueden mover cualquiera de estas piezas; documentar versiones en cada prueba.

---

## 9. Fuentes principales

**Huawei oficial**
- GT 6 Pro (producto/specs): https://consumer.huawei.com/my/wearables/watch-gt6-pro/ · https://consumer.huawei.com/qa/wearables/watch-gt6-pro/specs/ · https://consumer.huawei.com/uk/wearables/watch-gt6-pro/
- Transmisiones de FC: https://consumer.huawei.com/mx/support/content/es-us15827504/ · https://consumer.huawei.com/ca/support/content/en-us15827504/
- Accesorios BLE de entrada al reloj: https://consumer.huawei.com/ca/support/content/en-us15862676/
- Gestión de apps GT/Fit: https://consumer.huawei.com/nz/support/content/en-us16066729/ · smart watches: https://consumer.huawei.com/uk/support/content/en-gb16007003/
- Lite Wearable (DevEco, fetch, despliegue): https://developer.huawei.com/consumer/en/doc/lite-wearable-guides/lite-wearable-bpta-guide?istab=1&m=1
- Sensor HR lite: https://developer.huawei.com/consumer/en/doc/doccenter-references/api/js-apis-system-sensor · smart: https://developer.huawei.com/consumer/en/doc/doccenter-references/api/js-apis-sensor
- Wear Engine: https://developer.huawei.com/consumer/en/doc/harmonyos-guides/wearengine_apply
- Health Kit overview/latencia: https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/overview-0000001147638696 · https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/data_description-0000001467889369
- Health Kit Extended (tiempo real Android): https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/extended-introduction-0000001050060843 · https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/harmonyos-obtaining-real-time-activity-data-0000001199599590
- Health Kit acceso/scopes/regiones: https://developer.huawei.com/consumer/en/doc/hmscore-guides/access-process-0000001624467736 · https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/application-qualification-description-0000001425636570 · https://developer.huawei.com/consumer/en/doc/HMSCore-Guides/countries_and_regions-0000001470884353

**Terceros / open source**
- Pulsoid, modelos Huawei confirmados: https://blog.pulsoid.net/post/show-your-heart-rate-on-stream-with-huawei-devices
- BikeCompanion (solo BPM): https://bikecompanion.app/en/broadcast-heart-rate-watch-to-phone/
- FairStream Pulse (sin HRV): https://pulse.fairstream.live/en/zarizeni.html
- Gadgetbridge Huawei: https://gadgetbridge.org/basics/topics/huawei-honor/ · GT 6 Pro en 0.88.0: https://gadgetbridge.org/blog/release-0_88_00/ · particularidades: https://gadgetbridge.org/internals/topics/huawei-honor-specifics/ · emparejamiento: https://gadgetbridge.org/basics/pairing/huawei-honor-pairing/
- Web Bluetooth compatibilidad: https://www.openpwa.net/compatibility/web-bluetooth/ · guía: https://tomodahinata.com/en/blog/web-bluetooth-api-javascript-typescript-ble-guide
- HuaSideload: https://github.com/burak4arslan/huawei-watch-sideload-ios · huawei-lpv2: https://github.com/zyv/huawei-lpv2/blob/HEAD/README.md

---

## 10. Preguntas para Bruney

1. **Celular: ¿Android o iPhone?** ¿Marca/modelo y versión? Esto decide casi todo: Web Bluetooth y Health Kit Extended solo en Android; en iPhone haría falta app nativa CoreBluetooth para el puente y no hay Health Kit en vivo.
2. **¿El dashboard es solo para ti o público** (p. ej. compartir enlace/stream)? Define autenticación, privacidad de ubicación/HR y si la vista pública debe ocultar GPS.
3. **¿Qué ejercicio y dónde?** Carrera/ciclismo exterior (GPS del teléfono da pace/distancia), o interior —caminadora, bici fija, pesas, CrossFit— donde pace/distancia no salen ni del reloj por BLE ni del GPS.
4. **¿Te basta HR en vivo para el MVP**, o pace/distancia/calorías en vivo son requisito desde el día uno? Si son requisito, hay que ir por Health Kit Extended (Android + aprobación Huawei) o GPS del teléfono.
5. **¿Aceptas que Huawei Health se desconecte durante el broadcast** si tu unidad es de conexión única (sin notificaciones/sincronización mientras transmites)?
6. **¿Tienes cuenta de desarrollador Huawei** o estarías dispuesto a crearla y esperar la aprobación de scopes para Health Kit? ¿Como individual o empresa?
7. **Backend preferido**: ¿Firebase (ya tienes proyecto), Supabase, Cloudflare o VPS propio? ¿Quieres guardar histórico de sesiones o solo ver en vivo?
8. **¿La compu puede ser el puente** en tus entrenamientos de interior (Chrome escritorio junto a la máquina), o siempre será el celular en el bolsillo?
9. Versión exacta de **HarmonyOS/firmware del GT 6 Pro** y de **Huawei Health**, y resultado de la Fase 0: ¿aparece Ajustes > Transmisiones de datos de frecuencia cardíaca?
