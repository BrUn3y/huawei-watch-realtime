# Huawei Watch GT 6 Pro en tiempo real en la web

Ver en vivo, en una página web, la frecuencia cardíaca del Huawei Watch GT 6
Pro mientras entrenas: el reloj transmite por Bluetooth LE estándar
(*HR Data Broadcasts*, servicio `0x180D`), un puente en Chrome lo lee y lo
sube por WebSocket a un servidor ligero, y el dashboard lo muestra en grande
con gráfica y zonas, desde cualquier pantalla.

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
  dashboard.html   BPM en vivo, gráfica de sesión, zonas, min/máx/promedio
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

### Limitaciones conocidas

- Por BLE solo sale **BPM** (y RR si el reloj los emite): sin pace, distancia,
  calorías ni SpO2. Eso sería la fase Health Kit Extended — ver la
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
