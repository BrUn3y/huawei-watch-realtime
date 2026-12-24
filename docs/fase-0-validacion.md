# Fase 0 — Validación: ¿tu GT 6 Pro transmite la FC por Bluetooth?

> ✅ **Resultado (24 de diciembre de 2026): SÍ.** En el GT 6 Pro de Bruney el
> menú existe (se encontró recorriendo Ajustes; la opción vive en el reloj,
> no en la app Huawei Health del celular). Al habilitarla, el reloj muestra
> la FC en vivo (70 bpm) con un botón "Hacer ejercicio" y se anuncia por BLE
> como **`HUAWEI WATCH HR-C1C`**. Con nRF Connect se confirmó el servicio
> **Heart Rate (`0x180D`)** con **Heart Rate Measurement (`0x2A37`, NOTIFY)**
> entregando valores (64 bpm en reposo, "Contact is Detected") y **Body
> Sensor Location (`0x2A38`) = Wrist**. El valor no incluyó intervalos RR.
> Servicios adicionales vistos: Battery (`0x180F`) y tres desconocidos
> (`0x3802`, `0xFE86`, `cc353442-be58-4ea2-876e-11d8d6976366`).
> El MVP por BLE es viable tal cual. La guía original queda abajo como
> referencia para repetir la comprobación.

Todo el MVP depende de una sola cosa: que tu Huawei Watch GT 6 Pro tenga
**HR Data Broadcasts** (transmisión de frecuencia cardíaca por Bluetooth LE
estándar, servicio `0x180D`). Huawei lo anuncia para ciclocomputador y está
confirmado en GT 3 y GT 5, pero **no hay confirmación pública de conexión real
con un GT 6 Pro**. Esta guía lo comprueba en una tarde. Detalle y fuentes en
[`../research.md`](../research.md), sección 8.

## 1. Buscar el menú en el reloj

1. En el reloj, abre **Ajustes** (engrane).
2. Busca **Transmisiones de datos de frecuencia cardíaca**
   (en inglés: *HR Data Broadcasts*). En modelos GT suele estar dentro de
   Ajustes, a veces bajo un submenú de salud/deporte; si no aparece a la
   primera, revisa también la app de **Ejercicio** y los ajustes de
   **Salud > Monitorización de frecuencia cardíaca**.
3. Si existe, actívalo. El reloj debería mostrar una pantalla de
   "transmitiendo" con tu FC en vivo y quedarse emitiendo mientras esa
   pantalla esté activa.

**Si el menú no existe** en tu unidad/firmware: el MVP por BLE no es viable y
las rutas quedan en Health Kit Extended (Android, con aprobación de Huawei) o
app lite en el reloj — ver research.md, rutas C y D. Anota la versión de
HarmonyOS/firmware (Ajustes > Acerca de) por si una actualización lo agrega.

## 2. Confirmar la emisión con un escáner BLE

Con la transmisión activa en el reloj:

1. Instala **nRF Connect** (Android) o **LightBlue** (Android/iOS).
2. Escanea dispositivos cercanos. Busca el reloj (suele anunciarse con su
   nombre o algo tipo *HUAWEI WATCH GT 6 Pro*).
3. Conéctate y revisa sus servicios: debe aparecer **Heart Rate (`0x180D`)**
   con la característica **Heart Rate Measurement (`0x2A37`)**.
4. Activa las notificaciones de `0x2A37`: deberías ver valores llegando cada
   ~1 s, con el primer byte (flags) y tu FC cambiando. Si los flags traen el
   bit 4 activo, también vienen intervalos RR (bonus: HRV).

Qué anotar de esta prueba:

- [ ] ¿Existe el menú de transmisiones? ¿En qué ruta exacta?
- [ ] Nombre anunciado y si emite `0x180D` / `0x2A37`
- [ ] ¿Vienen intervalos RR o solo BPM?
- [ ] ¿Huawei Health se desconecta mientras transmite? (notificaciones pausadas)
- [ ] ¿Puedes iniciar un entrenamiento nativo desde esa pantalla y que siga
      transmitiendo **y** registrando en el reloj?
- [ ] ¿Qué pasa si sales de la pantalla o se apaga la pantalla del reloj?
- [ ] Versiones: HarmonyOS/firmware del reloj y de Huawei Health

## 3. Probar el MVP en local (sin reloj primero)

Requisitos: Node.js 18+.

```bash
cd server
npm install
npm start
```

- Dashboard: <http://localhost:8080/> (también `/dashboard`)
- Puente del reloj: <http://localhost:8080/bridge>
- Salud: <http://localhost:8080/health>

Sin reloj, alimenta el dashboard con el simulador (en otra terminal):

```bash
cd server
npm run simulate            # entrenamiento simulado en tiempo real
npm run simulate -- --speed 10   # 10x, para ver la gráfica llenarse rápido
```

El dashboard debe mostrar el BPM en grande, la gráfica por zonas y la
etiqueta **SIMULADO**.

## 4. Probar con el reloj de verdad

Web Bluetooth exige **Chrome** (Android o escritorio) y **HTTPS o localhost**:

- **En la misma computadora:** abre <http://localhost:8080/bridge> en Chrome,
  activa la transmisión en el reloj, pulsa **Conectar reloj** y elige el
  reloj en el selector. El dashboard en otra pestaña (o en el celular, misma
  red: `http://IP-DE-TU-PC:8080/`) debe moverse en vivo.
- **Con el celular como puente** (el escenario real entrenando): el servidor
  tiene que estar en un host con HTTPS (Render, Railway, un VPS con dominio,
  etc.; escucha en `process.env.PORT`). Abres `https://tu-host/bridge` en
  Chrome Android, conectas el reloj, y el dashboard se ve desde cualquier
  pantalla en `https://tu-host/`.

Si el selector de Chrome no muestra el reloj: confirma que la pantalla de
transmisión sigue activa en el reloj, que el Bluetooth del teléfono está
encendido y que ninguna otra app (Huawei Health, nRF Connect) tiene la
conexión tomada en ese momento.

## 5. Si algo falla

| Síntoma | Revisa |
|---|---|
| No existe el menú en el reloj | Firmware actualizado; si no, ruta Health Kit Extended / app lite (research.md) |
| nRF Connect no ve `0x180D` | Transmisión activa en pantalla; acerca el reloj; reinicia el Bluetooth del teléfono |
| Chrome no lista el reloj | ¿HTTPS o localhost? ¿Chrome (no otro navegador)? ¿Otra app con la conexión BLE tomada? |
| Dashboard en "sin señal" | El puente sigue abierto y transmitiendo; mira el contador de muestras en `/bridge` y `/health` |
| BPM clavado o errático | Correa más ajustada, reloj sobre el hueso de la muñeca; el sensor óptico tiene lag vs banda de pecho |
