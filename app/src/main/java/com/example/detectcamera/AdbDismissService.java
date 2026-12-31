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
    private static final long ACTION_DEBOUNCE_MS = 2_000L;
    private static final long SNOOZE_MENU_TIMEOUT_MS = 8_000L;
    private static final long MISSING_BUTTON_LOG_INTERVAL_MS = 15_000L;

    private static final String[] TARGET_TEXT = {
            "Se conectó la depuración inalámbrica",
            "Se conecto la depuracion inalambrica",
            "Depuración inalámbrica",
            "Depuracion inalambrica",
            "Wireless debugging"
    };

    private long lastActionTime;
    private long lastMissingButtonLog;
    private long pendingSnoozeUntil;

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
            // Después de pulsar Posponer, el menú puede sustituir temporalmente
            // el contenido de la notificación. Solo se acepta la opción durante
            // una ventana corta y dentro de SystemUI.
            if (pendingSnoozeUntil > now) {
                if (now - lastActionTime >= 700L
                        && (clickText(root, "2 horas") || clickText(root, "120 min"))) {
                    lastActionTime = now;
                    pendingSnoozeUntil = 0L;
                    Log.i(TAG, "Notificación de depuración pospuesta durante 2 horas.");
                }
                return;
            }
            pendingSnoozeUntil = 0L;

            if (!containsTargetNotification(root)) return;
            if (now - lastActionTime < ACTION_DEBOUNCE_MS) return;

            if (clickText(root, "Posponer") || clickText(root, "Snooze")) {
                lastActionTime = now;
                pendingSnoozeUntil = now + SNOOZE_MENU_TIMEOUT_MS;
                Log.i(TAG, "Acción Posponer abierta; esperando opciones de duración.");
            } else if (now - lastMissingButtonLog >= MISSING_BUTTON_LOG_INTERVAL_MS) {
                lastMissingButtonLog = now;
                Log.w(TAG, "Notificación detectada, pero SystemUI no expuso un botón Posponer accesible.");
            }
        } catch (Throwable error) {
            Log.e(TAG, "Error procesando notificación de depuración", error);
        } finally {
            try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    private boolean containsTargetNotification(AccessibilityNodeInfo root) {
        for (String target : TARGET_TEXT) {
            List<AccessibilityNodeInfo> nodes = null;
            try {
                nodes = root.findAccessibilityNodeInfosByText(target);
                if (nodes != null && !nodes.isEmpty()) return true;
            } catch (Throwable ignored) {
            } finally {
                recycleAll(nodes);
            }
        }
        return false;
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

    @Override
    public void onInterrupt() {
        pendingSnoozeUntil = 0L;
        Log.w(TAG, "AdbDismissService interrumpido");
    }
}