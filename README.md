# Huawei Watch GT 6 Pro en tiempo real en la web

Ver en vivo, en una página web, la frecuencia cardíaca del Huawei Watch GT 6
Pro mientras entrenas: el reloj transmite por Bluetooth LE estándar
(*HR Data Broadcasts*, servicio `0x180D`), un puente en Chrome lo lee y lo
sube por WebSocket a un servidor ligero, y el dashboard lo muestra en grande
con gráfica y zonas, desde cualquier pantalla.

![Dashboard de FC en vivo](docs/dashboard.png)

> ✅ **Fase 0 validada (24 dic 2026):** el GT 6 Pro de Bruney sí tiene
> *Transmisiones de datos de frecuencia cardíaca*. Al activarla se anuncia
> como `HUAWEI WATCH HR-C1C` y expone el servicio estándar Heart Rate
> (`0x180D`) con `0x2A37` en NOTIFY, confirmado con nRF Connect (64 bpm en
> reposo, contacto detectado, sin intervalos RR en el valor). Detalle en
> [`docs/fase-0-validacion.md`](docs/fase-0-validacion.md). El MVP también se
> puede probar completo sin reloj, con el simulador incluido.

## Código MVP

```
server/            Servidor Node (única dependencia: ws)
  server.js        Estáticos + relay WebSocket + GET /health
  package.json     npm start · npm run simulate
public/
  dashboard.html   Dashboard neón pantalla completa: BPM animado con latido,
                   gráfica con glow y degradado por zonas, gauge %FCmáx,
                   sparkline, tendencia y tarjetas de métricas calculadas
  bridge.html      Puente Web Bluetooth: reloj (0x180D/0x2A37) -> WebSocket
android-bridge/    App Android puente: mismo BLE->WebSocket con la pantalla
                   apagada (servicio en primer plano); APK por GitHub Actions
tools/
  simulator.js     Entrenamiento simulado para probar sin reloj
docs/
  fase-0-validacion.md   Cómo validar el broadcast en tu GT 6 Pro
research.md        Investigación técnica completa (rutas, límites, fases)
```

### Correrlo en local

Requiere Node.js 18+.

```bash
cd server
npm install
npm start
```

- Dashboard: <http://localhost:8080/>
- Puente del reloj: <http://localhost:8080/bridge> (Chrome, HTTPS o localhost)

Para conectar la app Android sin teclear la IP, escanea el **código QR** que
muestra el dashboard en la esquina inferior derecha: trae la URL del servidor
en tu red (`ws://IP:puerto`) y la app queda configurada. El botón «▦ QR app»
del encabezado lo muestra u oculta.

Sin reloj, en otra terminal:

```bash
cd server
npm run simulate                 # o: npm run simulate -- --speed 10
```

### Protocolo

JSON por WebSocket, mismo puerto que HTTP:

| Dirección | Mensaje |
|---|---|
| Puente/simulador → servidor | `{type:"hr", bpm, ts, source, rr?}` |
| Servidor → dashboards | el mismo mensaje, en relay |
| Servidor → cliente nuevo | `{type:"history", samples:[...]}` (buffer de la sesión) |

El buffer vive en memoria (últimas ~2 h a 1 muestra/s); no hay base de datos
en el MVP. Para usarlo entrenando, despliega `server/` en cualquier host Node
con HTTPS (Render, Railway, VPS…; escucha en `process.env.PORT`), abre
`/bridge` en Chrome Android junto al reloj y el dashboard donde quieras verlo.

### Métricas calculadas

Del stream de BPM (~1 muestra/s) el dashboard y la app Android calculan lo
mismo, con el mismo motor (`MetricsEngine` en `public/dashboard.html`,
`Metrics.kt` en la app). La sesión arranca con la primera muestra (en la
app, al pulsar Iniciar; en el dashboard incluye el historial recibido).
Los intervalos entre muestras se integran con tope de 10 s: un hueco de
señal no cuenta como esfuerzo. Edad, peso, sexo, FC en reposo y FC máxima
se configuran en cada superficie (localStorage / SharedPreferences, con
defaults 35 años, 75 kg, hombre, 60 y 190 bpm); si falta un dato, las
métricas que lo necesitan muestran «—».

| Métrica | Cómo se calcula |
|---|---|
| Duración, promedio, mín, máx | Directo de las muestras de la sesión |
| % FCmáx y zona actual | BPM / FCmáx; zonas Z1–Z5 desde 0/60/70/80/90 % de FCmáx, con tiempo en cada zona |
| % reserva cardíaca | Karvonen: (FC − reposo) / (máxima − reposo) |
| TRIMP Edwards | Σ minutos en zona × peso de zona (1–5) |
| TRIMP Banister | Σ por muestra: minutos × %reserva × 0.64·e^(1.92·%reserva) en hombres, 0.86·e^(1.67·%reserva) en mujeres (%reserva recortado a 0–1) |
| Calorías (Keytel et al.) | kJ/min = −55.0969 + 0.6309·FC + 0.1988·peso + 0.2017·edad (hombres); −20.4022 + 0.4472·FC − 0.1263·peso + 0.074·edad (mujeres); ÷ 4.184 → kcal/min, integrado por muestra y nunca negativo |
| Deriva cardíaca | FC promedio de la segunda mitad vs la primera, en %; solo con sesiones > 10 min, antes «—» |
| Recuperación 60 s (HRR60) | Automática: pico sostenido ≥ 10 s (y ≥ reposo + 40) seguido de una caída ≥ 15 bpm; se registra pico − FC a los 60 s del fin de la meseta, con su hora. Si la FC vuelve a subir antes, se cancela (intervalos no cuentan) |
| FC reposo de sesión | Percentil 5 de las muestras; informativo, no sustituye medirla al despertar |

Límites honestos: son estimaciones de fórmulas poblacionales, no mediciones.
Keytel funciona razonablemente en cardio constante y peor en fuerza/CrossFit;
la deriva solo significa algo a esfuerzo constante (sin pace/potencia no se
puede separar fatiga de simplemente ir más rápido); el HRR60 depende de que
la caída sea real y sin seguir moviéndote fuerte. Sin intervalos RR no hay
HRV, y SpO2/pace/distancia no salen por BLE (ver investigación).

### Limitaciones conocidas

- Por BLE solo sale **BPM** (y RR si el reloj los emite): sin pace, distancia
  ni SpO2; las calorías mostradas son estimación calculada (Keytel), no dato
  del reloj. Pace/distancia/SpO2 sería la fase Health Kit Extended — ver la
  investigación.
- Web Bluetooth: solo Chrome/Edge en Android/escritorio, con HTTPS o
  localhost y la pestaña del puente viva. Nada en iOS. Para entrenar con el
  celular en la bolsa está la app de [`android-bridge/`](android-bridge/),
  que hace de puente con la pantalla apagada.
- Sin autenticación: cualquiera con la URL puede ver el dashboard y publicar
  muestras. Para uso personal está bien; si se expone en serio, toca agregar
  un token al puente.

## Investigación

La investigación técnica completa — qué permite el GT 6 Pro (Lite Wearable,
HarmonyOS 6), broadcast BLE, Health Kit y Health Kit Extended, Gadgetbridge,
arquitectura recomendada, plan por fases y riesgos — está en
[`research.md`](research.md).
