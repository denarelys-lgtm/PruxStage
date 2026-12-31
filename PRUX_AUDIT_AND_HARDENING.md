# PRUX — auditoría técnica y endurecimiento conservador

## Alcance revisado
Revisión estática del código Java, manifiesto Android, configuración Gradle, reglas de Realtime Database,
Cloud Functions, panel web y workflows incluidos en el ZIP recibido.

## Cambios aplicados en esta pasada

1. **Protección contra apropiación de registros Firebase:** una sesión autenticada solo puede crear
   un registro de dispositivo si el identificador coincide con su `firebaseUid`; una vez creado,
   solo el UID que ya figura como propietario puede modificarlo. Antes, cualquier usuario anónimo
   autenticado podía intentar sobrescribir `firebaseUid` con su propio UID.
2. **Core — identificadores de tareas:** `PruxCore.execute()` ahora devuelve un ID real y único
   para cada tarea aceptada; devuelve `-1` si la tarea es inválida o el ejecutor la rechaza.
   Antes siempre devolvía `0`.
3. **Core — snapshot de estado:** `getStateSnapshot()` ahora entrega una copia no modificable,
   de acuerdo con el contrato descrito por el propio proyecto.
4. **Core — diagnóstico:** `diagnostics()` ahora reutiliza `PruxDiagnostics.snapshot()` e incluye
   memoria disponible, presión de memoria y heap Java/nativo cuando Android puede obtenerlos.
5. **Core — ciclo de supervisión:** se eliminó una pausa de 500 ms dentro del hilo programado
   de diagnóstico; no aportaba recuperación y retrasaba el siguiente trabajo del ejecutor.
6. **Build:** se añadió `app/proguard-rules.pro`, referenciado por la configuración de release
   pero ausente en el ZIP original.

## Hallazgos que requieren atención

### Seguridad
- `WebServer.estaAutenticado()` permite acceso LAN sin autenticación. Esto facilita el uso local,
  pero cualquier dispositivo con acceso a esa red puede intentar controlar cámara, audio y captura.
  No se cambió en esta pasada para no romper el flujo LAN existente; debe considerarse un riesgo alto.
- `android:usesCleartextTraffic="true"` es necesario para el HTTP local actual y el origen local
  usado por Cloudflare Tunnel, pero amplía el tráfico HTTP permitido por la app. Conviene migrar
  a una configuración de seguridad de red más específica cuando se haya probado el túnel.
- Los endpoints de control `/api/camera` y `/api/screen` aceptan acciones mediante GET. Esto
  incrementa el riesgo de solicitudes involuntarias/CSRF desde navegadores en la misma red.
  Se conserva por compatibilidad con la interfaz web y posibles clientes existentes.
- Las credenciales de Firebase incluidas en `google-services.json` y `web/index.html` son
  configuración de cliente, no claves privadas de cuenta de servicio. La seguridad debe residir
  en Authentication, reglas RTDB y validación de Cloud Functions. No se encontró una clave JSON
  de cuenta de servicio dentro del árbol del proyecto.
- Revisar que las reglas desplegadas en Firebase coincidan con `database.rules.json`; editar el
  archivo local no modifica el proyecto remoto por sí solo.

### Persistencia y límites Android
- `START_STICKY`, `BOOT_COMPLETED`, watchdog y alarmas mejoran recuperación, pero no garantizan
  ejecución permanente. Android puede impedir iniciar cámara/micrófono/MediaProjection desde
  segundo plano; Force stop y políticas del fabricante también prevalecen.
- La recuperación de `CameraService` desde `ServerService` puede ser rechazada por Android.
  El código ya captura el error, pero la reactivación real puede requerir abrir la app y conceder
  otra vez el consentimiento oficial de MediaProjection.
- La lista blanca de Doze y los comandos ADB no sustituyen los controles de autoinicio y batería
  específicos del fabricante.

### Rendimiento y robustez
- El proyecto mantiene hilos de trabajo dedicados para ADB, Cloudflare, captura shell, audio y
  cámara. Hay que medirlos en el teléfono real con pantalla apagada, red cambiante y sesiones largas.
- La captura shell usa un ciclo de 100 ms. El rendimiento dependerá del coste de
  `ShellScreenCapture.capturarFramePng()` y de la resolución/compresión de cada frame.
- El servidor transmite MJPEG/audio; múltiples clientes pueden elevar memoria, CPU y ancho de banda.
  Se recomienda probar desconexiones abruptas y varios clientes simultáneos.
- `CloudflareTunnelManager` depende del binario nativo ARM64 incluido. El ZIP no contiene una
  variante para otras ABI.

## Validación realizada
- Inspección del contenido del ZIP y de los archivos de configuración relevantes.
- Validación sintáctica JSON de `database.rules.json`.
- Validación estructural XML del manifiesto Android.
- La compilación Android no se pudo ejecutar en este entorno: el ZIP no incluye `gradlew`,
  el JAR del Gradle Wrapper ni hay una instalación local de Gradle disponible.
- No se puede certificar el comportamiento de cámara, ADB, Firebase, Cloudflare ni persistencia
  sin ejecutar la app en el dispositivo y contrastar con el proyecto Firebase desplegado.

## Siguiente fase recomendada
Probar primero el APK debug en el teléfono sin reemplazar la instalación anterior. Después se puede
endurecer el acceso LAN con autenticación compatible, migrar los endpoints de control a POST con
validación de origen, y perfilar captura/streaming con métricas reales.
