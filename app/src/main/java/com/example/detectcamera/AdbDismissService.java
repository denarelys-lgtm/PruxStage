package com.example.detectcamera;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Posponer únicamente la notificación de depuración inalámbrica de SystemUI.
 * Nunca pulsa acciones para desactivar ADB ni modifica Opciones de desarrollador.
 */
public class AdbDismissService extends AccessibilityService {
    private static final String TAG = "PRUX_ACCESSIBILITY";
    private static final long ACTION_DEBOUNCE_MS = 900L;
    private static final long FLOW_TIMEOUT_MS = 12_000L;
    private static final long MISSING_BUTTON_LOG_INTERVAL_MS = 15_000L;

    private static final int STATE_IDLE = 0;
    private static final int STATE_WAITING_DURATION = 1;
    private static final int STATE_WAITING_ACCEPT = 2;
    private static final int STATE_VERIFYING = 3;

    private static final String[] TARGET_TEXT = {
            "Se conectó la depuración inalámbrica",
            "Se conecto la depuracion inalambrica",
            "Depuración inalámbrica",
            "Depuracion inalambrica",
            "Wireless debugging"
    };

    private int flowState = STATE_IDLE;
    private long stateDeadline;
    private long lastActionTime;
    private long lastMissingButtonLog;
    private long lastVerifyLog;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }

        CharSequence packageName = event.getPackageName();
        if (packageName == null || !"com.android.systemui".contentEquals(packageName)) return;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        long now = System.currentTimeMillis();
        try {
            if (flowState != STATE_IDLE && now > stateDeadline) {
                Log.w(TAG, "Flujo de posposición expiró en estado " + flowState
                        + "; no se ejecutarán más acciones.");
                resetFlow();
            }

            if (now - lastActionTime < ACTION_DEBOUNCE_MS) return;

            switch (flowState) {
                case STATE_WAITING_DURATION:
                    // No basta con encontrar el texto "2 horas": verificamos
                    // que SystemUI mostró el selector de duración completo.
                    if (containsText(root, "15 minutos")
                            && containsText(root, "30 minutos")
                            && containsText(root, "1 hora")
                            && containsText(root, "2 horas")
                            && containsText(root, "Aceptar")
                            && containsText(root, "Cancelar")) {
                        if (clickText(root, "2 horas")) {
                            lastActionTime = now;
                            flowState = STATE_WAITING_ACCEPT;
                            stateDeadline = now + FLOW_TIMEOUT_MS;
                            Log.i(TAG, "Duración de 2 horas seleccionada; esperando confirmación.");
                        }
                    }
                    return;

                case STATE_WAITING_ACCEPT:
                    // Confirmar solo si el diálogo de posposición sigue abierto
                    // y muestra la duración elegida y sus botones de decisión.
                    if (containsText(root, "2 horas")
                            && containsText(root, "Aceptar")
                            && containsText(root, "Cancelar")) {
                        if (clickText(root, "Aceptar")) {
                            lastActionTime = now;
                            flowState = STATE_VERIFYING;
                            stateDeadline = now + FLOW_TIMEOUT_MS;
                            Log.i(TAG, "Se pulsó Aceptar para confirmar la posposición de 2 horas.");
                        }
                    }
                    return;

                case STATE_VERIFYING:
                    if (!containsTargetNotification(root)) {
                        Log.i(TAG, "Posposición completada: la notificación ya no está visible.");
                        resetFlow();
                    } else if (now - lastVerifyLog >= 3_000L) {
                        lastVerifyLog = now;
                        Log.d(TAG, "Esperando confirmación visual de la posposición.");
                    }
                    return;

                case STATE_IDLE:
                default:
                    break;
            }

            if (!containsTargetNotification(root)) return;

            if (clickText(root, "Posponer") || clickText(root, "Snooze")) {
                lastActionTime = now;
                flowState = STATE_WAITING_DURATION;
                stateDeadline = now + FLOW_TIMEOUT_MS;
                Log.i(TAG, "Posponer abierto; esperando selector de duración.");
            } else if (now - lastMissingButtonLog >= MISSING_BUTTON_LOG_INTERVAL_MS) {
                lastMissingButtonLog = now;
                Log.w(TAG, "Notificación detectada, pero SystemUI no expuso un botón Posponer accesible.");
            }
        } catch (Throwable error) {
            Log.e(TAG, "Error procesando notificación de depuración", error);
            resetFlow();
        } finally {
            try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    private boolean containsTargetNotification(AccessibilityNodeInfo root) {
        for (String target : TARGET_TEXT) {
            if (containsText(root, target)) return true;
        }
        return false;
    }

    private boolean containsText(AccessibilityNodeInfo root, String text) {
        List<AccessibilityNodeInfo> nodes = null;
        try {
            nodes = root.findAccessibilityNodeInfosByText(text);
            return nodes != null && !nodes.isEmpty();
        } catch (Throwable ignored) {
            return false;
        } finally {
            recycleAll(nodes);
        }
    }

    private boolean clickText(AccessibilityNodeInfo root, String text) {
        List<AccessibilityNodeInfo> nodes = null;
        try {
            nodes = root.findAccessibilityNodeInfosByText(text);
            if (nodes == null) return false;
            for (AccessibilityNodeInfo node : nodes) {
                if (node != null && clickNodeOrClickableParent(node)) return true;
            }
        } catch (Throwable error) {
            Log.d(TAG, "No se pudo activar el control '" + text + "': " + error.getMessage());
        } finally {
            recycleAll(nodes);
        }
        return false;
    }

    private boolean clickNodeOrClickableParent(AccessibilityNodeInfo source) {
        AccessibilityNodeInfo current = AccessibilityNodeInfo.obtain(source);
        try {
            // Limitar el ascenso evita tocar un contenedor ajeno a la acción.
            for (int depth = 0; current != null && depth < 6; depth++) {
                if (current.isClickable()
                        && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
                AccessibilityNodeInfo parent = current.getParent();
                current.recycle();
                current = parent;
            }
            return false;
        } finally {
            if (current != null) {
                try { current.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private void recycleAll(List<AccessibilityNodeInfo> nodes) {
        if (nodes == null) return;
        for (AccessibilityNodeInfo node : nodes) {
            if (node != null) {
                try { node.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private void resetFlow() {
        flowState = STATE_IDLE;
        stateDeadline = 0L;
    }

    @Override
    public void onInterrupt() {
        resetFlow();
        Log.w(TAG, "AdbDismissService interrumpido");
    }
}