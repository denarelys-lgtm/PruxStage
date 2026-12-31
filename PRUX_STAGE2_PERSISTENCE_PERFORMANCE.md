# PRUX — Etapa 2: persistencia y rendimiento

## Problema 2 — Persistencia y recuperación controlada

### Cambios
- Se persiste en `SharedPreferences` la intención de mantener activa la cámara y la captura de pantalla.
- `CameraService.onDestroy()` libera recursos sin borrar la intención de cámara. Así, una recreación inesperada del servicio puede distinguirse de una orden explícita de apagar la cámara.
- Al recrearse `CameraService`, se intenta restaurar la cámara solo si el usuario la había solicitado antes.
- El watchdog de `ServerService` comprueba si la cámara realmente está activa y solo solicita recuperación si estaba marcada como deseada.
- Se añadió un estado `WAITING_USER` para los casos en que Android bloquea el acceso de cámara en segundo plano. El watchdog no repite intentos cada ciclo cuando ya se sabe que se requiere intervención.
- La notificación persistente abre `MainActivity`. Al volver a primer plano, la app vuelve a solicitar la recuperación de cámara si la intención sigue activa.
- Se persiste la intención de captura de pantalla. Si el servicio se recrea sin una sesión de MediaProjection válida, muestra una notificación para que el usuario vuelva a autorizarla.
- Cuando MediaProjection se detiene, PRUX marca la captura como `WAITING_PERMISSION` y solicita una autorización nueva, sin intentar reutilizar el token anterior.

### Límite de Android
Android invalida la sesión MediaProjection al detenerse o morir su proceso propietario. El consentimiento no es un token persistente que la app pueda guardar y reutilizar. Tampoco es posible garantizar el acceso a cámara/micrófono desde segundo plano: las restricciones de permisos *while-in-use*, los tipos de foreground service, Force stop y las políticas del fabricante siguen aplicando. PRUX ahora detecta estos casos y pide intervención en vez de fingir que se recuperó.

## Problema 3 — Rendimiento y fluidez

### Cambios
- La captura MediaProjection limita el procesamiento y la codificación JPEG a un máximo de 15 FPS.
- Se reutilizan los `Bitmap` de trabajo y el `Canvas` de recorte entre fotogramas; se evita crear y reciclar varios bitmaps en cada ciclo.
- Se reutiliza el buffer `ByteArrayOutputStream` de JPEG para evitar asignar su almacenamiento interno en cada fotograma. La copia final `toByteArray()` se conserva para publicar una matriz inmutable segura para lectores concurrentes.
- La cámara intenta negociar un rango de exposición de 15 FPS cuando el sensor lo ofrece; si no, el callback limita la publicación a 15 FPS.
- El stream MJPEG ya no concatena cabecera y JPEG en un nuevo `ByteArrayOutputStream` para cada cliente y fotograma. Cada lector envía cabecera, referencia al JPEG compartido y terminador por partes, evitando copias completas adicionales por cliente.
- Se mantiene la sincronización de publicación de fotogramas; los lectores capturan una referencia a cada `byte[]` publicado y no retienen el bloqueo durante el envío de red.
- El modo shell legacy que actualmente no genera fotogramas reduce su sondeo de 10 veces por segundo a una vez por segundo.
- Si el hilo de captura ya no acepta la tarea de limpieza, los recursos se liberan en el hilo llamador en vez de quedar retenidos.

## Archivos modificados
- `CameraService.java`
- `ServerService.java`
- `MainActivity.java`
- `ScreenCaptureController.java`
- `WebServer.java`

## Validaciones
- Se revisaron las secciones modificadas y el balance estructural de llaves/paréntesis.
- Se validará de nuevo el manifiesto y configuraciones JSON al empaquetar.
- No se pudo ejecutar una compilación Gradle/Android ni probar cámara, MediaProjection, consumo térmico o varios clientes en un teléfono en este entorno. El ZIP original no trae `gradlew`/wrapper y no hay Gradle ni Android SDK instalado aquí.

## Prueba recomendada en el dispositivo
1. Instalar la actualización sin borrar datos de la app.
2. Abrir PRUX, conceder permisos de cámara y probar `/api/camera?action=on`.
3. Dejar el servidor en ejecución, cerrar la actividad y comprobar que la cámara sigue transmitiendo.
4. Detener y volver a iniciar el proceso/servicio de forma controlada; confirmar que restaura solo si la cámara estaba solicitada.
5. Probar captura de pantalla; detener el servicio y confirmar que aparece la solicitud de nueva autorización, no una falsa recuperación silenciosa.
6. Abrir dos clientes MJPEG simultáneos y observar fluidez, temperatura y memoria.
