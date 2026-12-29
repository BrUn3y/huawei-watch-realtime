# Plan de desarrollo de Instagram Live en Android

## Objetivo

Transmitir desde WristWave a Instagram por RTMPS, sin depender del dashboard, del servidor del proyecto ni de una computadora para enviar el video. La APK compone una vista vertical con la cámara del teléfono, los BPM del Huawei Watch, la zona y la gráfica. El video se genera dentro de la app y sigue siendo el mismo al cambiar a Chrome.

La APK enviará la señal. En Instagram Live Producer se obtiene la URL y la clave, se revisa la vista previa y se inicia o termina el directo. La prueba inicial determinará si esos pasos también pueden hacerse en el mismo Android. [Ayuda de Instagram Live Producer](https://srt.facebook.com/help/instagram/292478487812558/)

## 1. Validar el flujo en un solo teléfono

- Abrir Instagram Live Producer en Chrome para Android en modo escritorio y crear una sesión de práctica. Comprobar que la cuenta puede obtener la URL y la clave desde el teléfono.
- Hacer una prueba técnica con un emisor Android y confirmar que Instagram muestra la señal mientras Chrome está en primer plano. Probar **Iniciar directo** y **Finalizar directo** desde ese mismo teléfono.
- Registrar el resultado antes de dar por resuelto el flujo de un solo dispositivo. Si Live Producer exige otro equipo para esos controles, la APK seguirá encargándose de enviar el video y habrá que operar Live Producer por separado.

## 2. Capturar y enviar el directo desde la APK

- Añadir el modo **Instagram Live**. Reutilizar la lectura Bluetooth, las métricas y el historial de `BridgeService` y `BridgeState`. Permitir que la sesión del reloj arranque sin configurar una URL de WebSocket.
- Usar una sola captura de cámara para la vista previa y la transmisión. Coordinar el acceso con `VideoStreamer` para evitar que el modo Instagram y el modo WebRTC abran la cámara al mismo tiempo.
- Componer cámara, BPM, zona y gráfica en 9:16. Mostrar el estado de pérdida de señal si el reloj se desconecta. Usar como configuración inicial 720 × 1280 a 30 fps, H.264 y una pista AAC silenciosa. Validar que Instagram acepte ese perfil. [RootEncoder para Android](https://github.com/pedroSG94/RootEncoder#rtmp)
- Mantener la captura en el servicio en primer plano cuando el usuario cambie a Chrome. Dar acceso a **Detener envío** desde la app y la notificación. Liberar cámara y codificador al detener el envío.

## 3. Guardar y reutilizar claves de Instagram

La opción **Guardar credenciales en este teléfono** permite conservar pares de URL y clave con un nombre, como «Cuenta principal». El usuario puede iniciar con los datos introducidos para esa sesión o seleccionar un perfil guardado. La app conserva los perfiles tras cerrarse, mantiene la clave enmascarada y permite reemplazar el par URL y clave o eliminarlo.

La clave queda guardada en el teléfono hasta que se reemplace o se elimine. Su vigencia depende de Instagram. Meta indica que Live Producer renueva la clave cada vez que se usa, así que la APK debe permitir pegar y guardar rápidamente la nueva URL y la nueva clave cuando cambien. [Vigencia de la clave de Live Producer](https://srt.facebook.com/help/instagram/292478487812558/)

- Guardar los pares cifrados en almacenamiento privado excluido de copias de seguridad. Usar AES-GCM con una clave administrada por Android Keystore. Mantener la URL completa y la clave fuera de logs, notificaciones y reportes de errores. [Android Keystore](https://developer.android.com/privacy-and-security/keystore) · [Directorios excluidos de Auto Backup](https://developer.android.com/identity/data/autobackup#Files)
- Validar que la URL sea RTMPS. Cargar el perfil elegido al tocar **Enviar señal**. Editar un perfil guardado reemplaza ambos valores juntos y el cambio se aplica al siguiente envío.
- Si el destino rechaza explícitamente las credenciales, mostrar **Actualizar URL y clave** y detener los reintentos. Para una caída de red, mostrar **Reconectando** e intentar recuperar el envío con los datos de la sesión activa. Si el error es ambiguo, indicar que la conexión falló y permitir revisar el perfil.

## 4. Controles y entrega

- Mostrar **Conectando**, **Enviando señal**, **Reconectando** o el error correspondiente. Al llegar la señal, indicar que falta pulsar **Iniciar directo** en Live Producer para hacerla pública. Al terminar, guiar al usuario a finalizar primero en Instagram y luego detener el envío en la APK.
- Añadir al README de Android los pasos de Live Producer, el uso de perfiles guardados y el reemplazo de credenciales. Compilar el APK con el workflow existente de GitHub Actions.

## Criterios de aceptación

- En un Android real, el Huawei Watch aporta BPM y el modo de práctica en Instagram muestra cámara, zona y gráfica durante 30 minutos con el servidor del proyecto apagado.
- Cambiar entre la app y Chrome mantiene la salida de video y las lecturas. Al perder Bluetooth, la interfaz indica que el dato está desactualizado y vuelve a mostrar el pulso cuando se recupera.
- Guardar, seleccionar, reemplazar y eliminar perfiles funciona después de cerrar y reabrir la app. Un reinicio del teléfono conserva los perfiles guardados. Una credencial usada sin guardar desaparece al cerrar la sesión.
- Con una caída de red se recupera el envío si Instagram mantiene abierta la sesión activa. Con credenciales rechazadas se pueden reemplazar desde la app y enviar de nuevo. La APK pasa la compilación y el modo WebRTC actual supera una prueba de regresión.

La primera versión incluye cámara, BPM, zona y gráfica. El mapa y el filtro de silueta quedan propuestos para una etapa posterior.
