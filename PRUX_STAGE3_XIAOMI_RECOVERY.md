# PRUX Stage 3 — recuperación ante cambio de espacio Xiaomi

## Qué cambia
- Añade `PruxRecoveryScheduler` + `PruxRecoveryReceiver`: un PendingIntent de AlarmManager puede volver a crear el proceso después de una muerte normal, sin depender del watchdog que vivía dentro del proceso muerto.
- Programa un pulso de recuperación cada 10 minutos; usa alarma exacta si Android ya permite programarla y fallback `setAndAllowWhileIdle` si no.
- En la reentrada reconstruye primero ServerService y, solo si cámara/captura estaban solicitadas, CameraService.
- Si la captura de pantalla estaba solicitada y se detectó muerte completa del proceso, reconecta ADB, aplica exenciones, prepara `PROJECT_MEDIA` en secuencia y relanza el ProjectionActivity original de PRUX/Xiaomi.
- No reutiliza un token MediaProjection invalidado; solicita una sesión nueva por el mismo flujo original probado en el Xiaomi del usuario.
- Conserva optimizaciones MJPEG y persistencia de Stage 2.

## Límites reales
- No puede recuperarse después de **Forzar detención**, desinstalación, borrado de datos o si Xiaomi bloquea alarmas/arranque automático para la app. Android cancela alarmas al forzar detención.
- `SCHEDULE_EXACT_ALARM` puede requerir habilitación manual en Ajustes especiales. Si no está habilitado se usa alarma inexacta, sujeta a Doze y a las políticas OEM.
- ADB inalámbrico puede necesitar que la depuración inalámbrica siga habilitada y que el emparejamiento siga vigente. Si Xiaomi revoca esa autorización, no se inventa una sesión.
- MediaProjection sigue sujeto al comportamiento de la versión MIUI/HyperOS y Android. La preparación ADB se ejecuta secuencialmente, pero no garantiza que todas las versiones acepten el flujo silencioso.

## Ajustes recomendados en Xiaomi
1. Permitir Inicio automático para DetectCamera/PRUX.
2. En batería, seleccionar Sin restricciones.
3. Permitir actividad en segundo plano y mantener la notificación persistente.
4. Si aparece la opción, permitir alarmas y recordatorios / alarmas exactas.
5. No usar Forzar detención cuando se quiera recuperación automática.

## Validación
La integración se revisó estáticamente. No se dispone de un dispositivo Xiaomi físico ni de un Android SDK/Gradle wrapper completo en este entorno, por lo que no se afirma que se haya compilado o probado en el teléfono. Probar especialmente: iniciar cámara y proyección, cambiar al segundo espacio, volver al principal, esperar el pulso de recuperación y revisar `PruxRecoveryReceiver`, `ServerService` y `ProjectionActivity` en Logcat.
