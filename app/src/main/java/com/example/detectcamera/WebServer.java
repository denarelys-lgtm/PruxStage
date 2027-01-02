
package com.example.detectcamera;

import android.media.projection.MediaProjection;

import fi.iki.elonen.NanoHTTPD;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

public class WebServer extends NanoHTTPD {

    private byte[] ultimoFramePantalla = null;
    private byte[] ultimoFrameCamara = null;

    private long secuenciaPantalla = 0;
    private long secuenciaCamara = 0;

    private final Object frameLock = new Object();


    private CameraService cameraService;

    private final AudioStreamManager audioStreamManager =
            new AudioStreamManager();

    private int modoCapturaPantalla = 0;
    private Thread threadCapturaShell = null;

    public WebServer(int port) {
        super(port);
    }

    public synchronized void setCameraService(CameraService service) {
        this.cameraService = service;
    }

    public synchronized void clearCameraService(CameraService service) {
        if (this.cameraService == service) {
            this.cameraService = null;
        }
    }

    /** Compatibilidad con llamadas antiguas: HTTP Basic fue eliminado por completo. */
    @Deprecated
    public void setCredenciales(String user, String pass) {
        // Intencionalmente vacío: el servidor ya no almacena ni valida contraseñas.
    }

    public void actualizarFramePantalla(byte[] frame) {
        synchronized (frameLock) {
            this.ultimoFramePantalla = frame;
            secuenciaPantalla++;
            frameLock.notifyAll();
        }
    }

    public void actualizarFrameCamara(byte[] frame) {
        synchronized (frameLock) {
            this.ultimoFrameCamara = frame;
            secuenciaCamara++;
            frameLock.notifyAll();
        }
    }

    public void detenerAudio() {
        audioStreamManager.detenerCaptura();
    }

    public synchronized void cambiarModoPantalla(int nuevoModo) {
        this.modoCapturaPantalla = nuevoModo;

        if (nuevoModo == 2) {
            if (cameraService != null) {
                cameraService.detenerProyeccionPantalla();
            }
            iniciarHiloShell();

        } else if (nuevoModo == 1) {
            detenerHiloShell();

            if (cameraService != null) {
                cameraService.activarCapturaPantalla();
            }

        } else {
            detenerHiloShell();

            if (cameraService != null) {
                cameraService.detenerProyeccionPantalla();
            }
        }
    }

    private void iniciarHiloShell() {
        if (threadCapturaShell != null && threadCapturaShell.isAlive()) {
            return;
        }

        threadCapturaShell = new Thread(() -> {
            while (modoCapturaPantalla == 2
                    && !Thread.currentThread().isInterrupted()) {

                byte[] frameJpeg = ShellScreenCapture.capturarFramePng();

                if (frameJpeg != null) {
                    actualizarFramePantalla(frameJpeg);
                }

                try {
                    // El modo legacy actualmente no entrega frames; no sondear a 10 Hz.
                    Thread.sleep(frameJpeg == null ? 1000L : 100L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "ShellCaptureThread");

        threadCapturaShell.start();
    }

    private void detenerHiloShell() {
        if (threadCapturaShell != null) {
            threadCapturaShell.interrupt();
            threadCapturaShell = null;
        }
    }

    /**
     * En la LAN el panel se abre directamente, sin usuario ni contraseña.
     * En el dominio público Quick Tunnel solo se acepta una sesión emitida
     * después de que PRUX Central autorice un ticket temporal.
     */
    private boolean esHostTunnel(String host) {
        if (host == null) return false;
        String normalized = host.trim().toLowerCase(java.util.Locale.US);
        int colon = normalized.indexOf(':');
        if (colon >= 0) normalized = normalized.substring(0, colon);
        return normalized.endsWith(".trycloudflare.com");
    }

    private boolean tieneCookieValida(IHTTPSession session) {
        String cookieHeader = session.getHeaders().get("cookie");
        if (cookieHeader == null) return false;

        for (String item : cookieHeader.split(";")) {
            String cookie = item.trim();
            if (cookie.startsWith("PRUXSESSION=")) {
                String value = cookie.substring("PRUXSESSION=".length());
                if (DeviceSessionManager.isSessionValid(value)) return true;
            }
        }
        return false;
    }

    private boolean estaAutenticado(IHTTPSession session) {
        String host = session.getHeaders().get("host");

        // Acceso local: abierto, sin HTTP Basic y sin contraseña.
        if (!esHostTunnel(host)) return true;

        // Acceso remoto: obligatorio haber pasado por la autorización de PRUX Central.
        return tieneCookieValida(session);
    }

    private boolean esOrigenMismoHost(IHTTPSession session) {
        String host = session.getHeaders().get("host");
        String origin = session.getHeaders().get("origin");
        if (host == null || origin == null) return false;
        String expectedHttp = "http://" + host;
        String expectedHttps = "https://" + host;
        return expectedHttp.equalsIgnoreCase(origin) || expectedHttps.equalsIgnoreCase(origin);
    }

    /**
     * Canjea un ticket temporal por una cookie persistente.
     * Esta es la única ruta pública del servidor.
     */
    private Response intercambiarTicket(IHTTPSession session) {

        if (session.getMethod() != Method.POST) {
            return newFixedLengthResponse(
                    Response.Status.METHOD_NOT_ALLOWED,
                    "text/plain; charset=utf-8",
                    "Solo se permite POST."
            );
        }

        String origin = session.getHeaders().get("origin");
        String requestHost = session.getHeaders().get("host");
        boolean panelOrigin = "https://detectcameracentral.web.app".equals(origin)
                || "https://detectcameracentral.firebaseapp.com".equals(origin);

        if (!esHostTunnel(requestHost) || !panelOrigin) {
            return newFixedLengthResponse(
                    Response.Status.FORBIDDEN,
                    "text/plain; charset=utf-8",
                    "Origen no autorizado."
            );
        }

        String contentType = session.getHeaders().get("content-type");

        if (contentType == null
                || !contentType.toLowerCase(java.util.Locale.US)
                .startsWith("application/x-www-form-urlencoded")) {

            return newFixedLengthResponse(
                    Response.Status.BAD_REQUEST,
                    "text/plain; charset=utf-8",
                    "Formato de solicitud no válido."
            );
        }

        try {
            Map<String, String> files = new HashMap<>();

            session.parseBody(files);

            String ticket = session.getParms().get("ticket");

            if (ticket == null || ticket.trim().isEmpty()) {
                return newFixedLengthResponse(
                        Response.Status.BAD_REQUEST,
                        "text/plain; charset=utf-8",
                        "Falta el ticket de acceso."
                );
            }

            String cookie = DeviceSessionManager.exchangeTicket(ticket);

            if (cookie == null) {
                return newFixedLengthResponse(
                        Response.Status.UNAUTHORIZED,
                        "text/plain; charset=utf-8",
                        "Ticket inválido, expirado o ya utilizado."
                );
            }

            String html =
                    "<!doctype html><html lang='es'><head>"
                    + "<meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<title>PRUX conectado</title>"
                    + "</head><body>"
                    + "<p>Acceso autorizado. Abriendo panel PRUX...</p>"
                    + "<script>location.replace('/');</script>"
                    + "</body></html>";

            Response response = newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    html
            );

            response.addHeader(
                    "Set-Cookie",
                    "PRUXSESSION=" + cookie
                            + "; Path=/"
                            + "; Max-Age=315360000"
                            + "; Secure"
                            + "; HttpOnly"
                            + "; SameSite=Lax"
            );

            response.addHeader(
                    "Cache-Control",
                    "no-store, no-cache, must-revalidate"
            );

            response.addHeader("Pragma", "no-cache");
            response.addHeader("Referrer-Policy", "no-referrer");
            response.addHeader("X-Content-Type-Options", "nosniff");

            return response;

        } catch (Exception error) {
            android.util.Log.e(
                    "WebServer",
                    "Error intercambiando ticket.",
                    error
            );

            return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "text/plain; charset=utf-8",
                    "No se pudo completar la autenticación."
            );
        }
    }

    private InputStream crearMJPEGStream(final boolean esCamara) {

        return new InputStream() {
            private byte[] currentFrame;
            private byte[] currentHeader;
            private int headerOffset;
            private int frameOffset;
            private int trailerOffset;
            private long ultimaSecuencia = -1L;
            private volatile boolean cerrado;
            private final byte[] singleByte = new byte[1];

            @Override
            public int read() throws IOException {
                int count = read(singleByte, 0, 1);
                return count < 0 ? -1 : singleByte[0] & 0xff;
            }

            @Override
            public int read(byte[] out, int off, int len) throws IOException {
                if (cerrado) return -1;
                if (out == null) throw new NullPointerException("out");
                if (off < 0 || len < 0 || len > out.length - off) {
                    throw new IndexOutOfBoundsException();
                }
                if (len == 0) return 0;

                if (currentFrame == null || trailerOffset >= 2) {
                    if (!loadNextFrame()) return -1;
                }

                int written = 0;
                while (written < len) {
                    if (headerOffset < currentHeader.length) {
                        int n = Math.min(len - written, currentHeader.length - headerOffset);
                        System.arraycopy(currentHeader, headerOffset, out, off + written, n);
                        headerOffset += n;
                        written += n;
                    } else if (frameOffset < currentFrame.length) {
                        int n = Math.min(len - written, currentFrame.length - frameOffset);
                        System.arraycopy(currentFrame, frameOffset, out, off + written, n);
                        frameOffset += n;
                        written += n;
                    } else if (trailerOffset < 2) {
                        out[off + written++] = trailerOffset++ == 0 ? (byte) '\r' : (byte) '\n';
                    } else {
                        break;
                    }
                }
                return written == 0 ? -1 : written;
            }

            private boolean loadNextFrame() {
                synchronized (frameLock) {
                    while (!cerrado) {
                        byte[] latest = esCamara ? ultimoFrameCamara : ultimoFramePantalla;
                        long sequence = esCamara ? secuenciaCamara : secuenciaPantalla;

                        if (latest != null && latest.length > 0 && sequence != ultimaSecuencia) {
                            // El productor sustituye la referencia completa; los bytes de un
                            // frame publicado nunca se modifican. El lector puede usarla sin clonarla.
                            currentFrame = latest;
                            ultimaSecuencia = sequence;
                            String header = "--frame\r\n"
                                    + "Content-Type: image/jpeg\r\n"
                                    + "Content-Length: " + latest.length + "\r\n"
                                    + "Cache-Control: no-cache, no-store\r\n\r\n";
                            currentHeader = header.getBytes(StandardCharsets.US_ASCII);
                            headerOffset = 0;
                            frameOffset = 0;
                            trailerOffset = 0;
                            return true;
                        }

                        try {
                            frameLock.wait(2000L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    return false;
                }
            }

            @Override
            public void close() throws IOException {
                cerrado = true;
                currentFrame = null;
                currentHeader = null;
                synchronized (frameLock) {
                    frameLock.notifyAll();
                }
                super.close();
            }
        };
    }

    @Override
    public Response serve(IHTTPSession session) {

        String uri = session.getUri();

        // Única excepción al filtro global: canje de ticket temporal.
        if ("/auth/exchange".equals(uri)) {
            return intercambiarTicket(session);
        }

        // Todas las demás rutas siguen protegidas.
        if (!estaAutenticado(session)) {

            Response response = newFixedLengthResponse(
                    Response.Status.UNAUTHORIZED,
                    "text/plain; charset=utf-8",
                    "Acceso remoto no autorizado. Abre este dispositivo desde PRUX Central."
            );
            response.addHeader("Cache-Control", "no-store");
            response.addHeader("Referrer-Policy", "no-referrer");
            return response;
        }



        if ("/api/webrtc/ice-config".equals(uri)) {
            CameraService service = cameraService;
            if (service == null) {
                return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE,
                        "application/json; charset=utf-8", "{}");
            }
            try {
                android.content.SharedPreferences prefs =
                        service.getSharedPreferences("prux_webrtc", android.content.Context.MODE_PRIVATE);
                org.json.JSONArray servers = new org.json.JSONArray();
                org.json.JSONObject stun = new org.json.JSONObject();
                stun.put("urls", "stun:stun.l.google.com:19302");
                servers.put(stun);
                String urls = prefs.getString("turn_urls", "");
                String username = prefs.getString("turn_username", "");
                String credential = prefs.getString("turn_credential", "");
                if (urls != null && !urls.trim().isEmpty()
                        && username != null && !username.trim().isEmpty()
                        && credential != null && !credential.trim().isEmpty()) {
                    for (String raw : urls.split(",")) {
                        String url = raw.trim();
                        if (url.isEmpty()) continue;
                        org.json.JSONObject turn = new org.json.JSONObject();
                        turn.put("urls", url);
                        turn.put("username", username);
                        turn.put("credential", credential);
                        servers.put(turn);
                    }
                }
                org.json.JSONObject result = new org.json.JSONObject();
                result.put("iceServers", servers);
                Response response = newFixedLengthResponse(Response.Status.OK,
                        "application/json; charset=utf-8", result.toString());
                response.addHeader("Cache-Control", "no-store");
                return response;
            } catch (Exception error) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                        "application/json; charset=utf-8", "{}");
            }
        }

        if ("/api/webrtc/status".equals(uri)) {
            CameraService service = cameraService;
            boolean ready = service != null && service.isScreenCaptureRunning();
            JSONObject status = new JSONObject();
            try {
                status.put("captureReady", ready);
                status.put("serviceAvailable", service != null);
            } catch (Exception ignored) {}
            Response response = newFixedLengthResponse(Response.Status.OK,
                    "application/json; charset=utf-8", status.toString());
            response.addHeader("Cache-Control", "no-store");
            return response;
        }

        if ("/api/webrtc/offer".equals(uri)) {
            if (session.getMethod() != Method.POST) {
                return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED,
                        "application/json; charset=utf-8", "{\"error\":\"Se requiere POST\"}");
            }
            try {
                if (!esOrigenMismoHost(session)) {
                    return newFixedLengthResponse(Response.Status.FORBIDDEN,
                            "application/json; charset=utf-8", "{\"error\":\"Origen no autorizado\"}");
                }
                String contentLength = session.getHeaders().get("content-length");
                if (contentLength != null) {
                    try {
                        if (Long.parseLong(contentLength) > 2_000_000L) {
                            return newFixedLengthResponse(Response.Status.BAD_REQUEST,
                                    "application/json; charset=utf-8",
                                    "{\"error\":\"Oferta demasiado grande\"}");
                        }
                    } catch (NumberFormatException invalidLength) {
                        return newFixedLengthResponse(Response.Status.BAD_REQUEST,
                                "application/json; charset=utf-8",
                                "{\"error\":\"Content-Length inválido\"}");
                    }
                }
                Map<String, String> files = new HashMap<>();
                session.parseBody(files);
                String body = files.get("postData");
                if (body == null || body.length() > 2_000_000) {
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST,
                            "application/json; charset=utf-8",
                            "{\"error\":\"Oferta vacía o demasiado grande\"}");
                }
                JSONObject request = new JSONObject(body);
                String offer = request.optString("sdp", "");
                CameraService service = cameraService;
                if (service == null) throw new IllegalStateException("Servicio de cámara no disponible");
                String answer = service.responderOfertaWebRtc(offer);
                JSONObject result = new JSONObject();
                result.put("type", "answer");
                result.put("sdp", answer);
                Response response = newFixedLengthResponse(Response.Status.OK,
                        "application/json; charset=utf-8", result.toString());
                response.addHeader("Cache-Control", "no-store");
                response.addHeader("X-Content-Type-Options", "nosniff");
                return response;
            } catch (Exception error) {
                android.util.Log.w("WebServer", "No se pudo establecer la sesión WebRTC: "
                        + error.getClass().getSimpleName());
                try {
                    JSONObject result = new JSONObject();
                    result.put("error", error.getMessage() == null
                            ? "No se pudo establecer WebRTC" : error.getMessage());
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST,
                            "application/json; charset=utf-8", result.toString());
                } catch (Exception ignored) {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                            "text/plain; charset=utf-8", "Error WebRTC");
                }
            }
        }

        if ("/api/webrtc/stop".equals(uri)) {
            if (session.getMethod() != Method.POST || !esOrigenMismoHost(session)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN,
                        "application/json; charset=utf-8", "{\"error\":\"Solicitud no autorizada\"}");
            }
            CameraService service = cameraService;
            if (service != null) service.detenerSesionWebRtc();
            return newFixedLengthResponse(Response.Status.OK,
                    "application/json; charset=utf-8", "{\"status\":\"stopped\"}");
        }

        if ("/screen_stream".equals(uri)) {

            Response response = newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    crearMJPEGStream(false)
            );

            response.addHeader(
                    "Cache-Control",
                    "no-cache, no-store, must-revalidate"
            );

            response.addHeader("Connection", "keep-alive");

            return response;
        }

        if ("/camera_stream".equals(uri)) {

            Response response = newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    crearMJPEGStream(true)
            );

            response.addHeader(
                    "Cache-Control",
                    "no-cache, no-store, must-revalidate"
            );

            response.addHeader("Connection", "keep-alive");

            return response;
        }

        if ("/audio.wav".equals(uri)) {

            String modeParam = session.getParms().get("mode");

            int modo = 1;

            if ("2".equals(modeParam)) {
                modo = 2;
            }

            CameraService service = cameraService;
            if (service == null) {
                return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE,
                        "text/plain; charset=utf-8", "El servicio PRUX no está disponible.");
            }

            if (modo == 1 && android.os.Build.VERSION.SDK_INT >= 23
                    && service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN,
                        "text/plain; charset=utf-8",
                        "Permiso de micrófono denegado. Abre PRUX y concede el permiso.");
            }

            MediaProjection projection = service.getMediaProjection();
            if (modo == 2 && (android.os.Build.VERSION.SDK_INT < 29 || projection == null)) {
                return newFixedLengthResponse(Response.Status.CONFLICT,
                        "text/plain; charset=utf-8",
                        "El audio interno requiere Android 10+ y la captura de pantalla activa.");
            }

            InputStream audioStream =
                    audioStreamManager.iniciarCaptura(modo, projection);

            if (audioStream != null) {
                return newChunkedResponse(
                        Response.Status.OK,
                        "audio/wav",
                        audioStream
                );
            }

            return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "text/plain",
                    "Error de audio"
            );
        }

        if ("/api/camera".equals(uri)) {

            String action = session.getParms().get("action");

            if (cameraService != null) {
                if ("on".equals(action)) {
                    cameraService.iniciarCamara();

                } else if ("off".equals(action)) {
                    cameraService.detenerCamara();

                } else if ("toggle".equals(action)) {
                    cameraService.alternarCamara();
                }
            }

            return newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    "{\"status\":\"ok\"}"
            );
        }

        if ("/api/screen".equals(uri)) {

            String action = session.getParms().get("action");

            if ("start".equals(action)) {
                cambiarModoPantalla(1);

            } else if ("bypass".equals(action)) {
                cambiarModoPantalla(2);

            } else if ("stop".equals(action)) {
                cambiarModoPantalla(0);
            }

            return newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    "{\"status\":\"ok\", \"modo\":"
                            + modoCapturaPantalla + "}"
            );
        }

        String html = "<!DOCTYPE html>"
                + "<html>"
                + "<head>"
                + "<title>Panel de Monitoreo</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1.0'>"
                + "<style>"
                + "body { background-color: #121212; color: #ffffff; font-family: Arial, sans-serif; text-align: center; margin: 0; padding: 15px; }"
                + "h1 { color: #00E676; margin-bottom: 15px; font-size: 22px; }"
                + ".container { display: flex; flex-wrap: wrap; justify-content: center; gap: 15px; }"
                + ".card { background: #1e1e1e; padding: 12px; border-radius: 10px; border: 1px solid #333; "
                + "        resize: both; overflow: auto; min-width: 280px; min-height: 250px; width: 440px; height: 350px; "
                + "        display: flex; flex-direction: column; justify-content: space-between; box-shadow: 0 4px 10px rgba(0,0,0,0.5); }"
                + ".card-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }"
                + ".card-header h3 { margin: 0; font-size: 15px; color: #00E676; }"
                + ".video-wrapper { flex: 1; display: flex; align-items: center; justify-content: center; background: #000; "
                + "                 overflow: hidden; border-radius: 6px; position: relative; width: 100%; height: 100%; }"
                + ".stream { display: block; max-width: 100%; max-height: 100%; width: auto; height: auto; object-fit: contain; transform-origin: center center; transition: transform 0.2s ease; }"
                + ".card.fullscreen-fallback { position: fixed !important; inset: 0 !important; z-index: 99999 !important; width: 100vw !important; height: 100dvh !important; max-width: none !important; max-height: none !important; min-width: 0 !important; min-height: 0 !important; margin: 0 !important; border-radius: 0 !important; box-sizing: border-box !important; }"
                + "body.fullscreen-fallback-active { overflow: hidden; }"
                + "button { padding: 8px 10px; margin: 2px; border: none; border-radius: 5px; font-weight: bold; cursor: pointer; color: white; font-size: 12px; }"
                + ".btn-on { background-color: #00E676; color: #000; }"
                + ".btn-bypass { background-color: #FF9100; color: #000; }"
                + ".btn-off { background-color: #FF1744; }"
                + ".btn-toggle { background-color: #29B6F6; color: #000; }"
                + ".btn-tool { background-color: #424242; color: #fff; }"
                + ".btn-audio { background-color: #AA00FF; color: #fff; width: 100%; padding: 10px; font-size: 13px; font-weight: bold; cursor: pointer; border: none; border-radius: 5px; }"
                + "</style>"
                + "</head>"
                + "<body>"
                + "<h1>Panel de Control de Monitoreo</h1>"
                + "<div class='container'>"

                // PANTALLA
                + "<div class='card' id='cardScreen'>"
                + "  <div class='card-header'>"
                + "    <h3>Transmisión de Pantalla</h3>"
                + "    <div>"
                + "      <button class='btn-tool' onclick=\"rotarImagen('screenImg')\">🔄 90°</button>"
                + "      <button class='btn-tool' onclick=\"pantallaCompleta('cardScreen')\">⛶ Max</button>"
                + "    </div>"
                + "  </div>"
                + "  <div class='video-wrapper'>"
                + "    <img id='screenImg' class='stream' src='/screen_stream' alt='Esperando...'>"
                + "    <video id='screenVideo' class='stream' autoplay playsinline muted style='display:none;'></video>"
                + "  </div>"
                + "  <div style='margin-top: 8px; display: flex; justify-content: center; gap: 4px;'>"
                + "    <button class='btn-on' onclick=\"fetch('/api/screen?action=start')\">Modo Normal</button>"
                + "    <button class='btn-bypass' onclick=\"fetch('/api/screen?action=bypass')\">⚡ Bypass Secure</button>"
                + "    <button class='btn-off' onclick=\"fetch('/api/screen?action=stop')\">Detener</button>"
                + "    <button id='btnWebRtc' class='btn-toggle' onclick='iniciarWebRTC()'>WebRTC fluido</button>"
                + "    <button class='btn-tool' onclick='detenerWebRTC()'>Volver a MJPEG</button>"
                + "  </div>"
                + "</div>"

                // CÁMARA
                + "<div class='card' id='cardCamera'>"
                + "  <div class='card-header'>"
                + "    <h3>Cámara en Vivo</h3>"
                + "    <div>"
                + "      <button class='btn-tool' onclick=\"rotarImagen('cameraImg')\">🔄 90°</button>"
                + "      <button class='btn-tool' onclick=\"pantallaCompleta('cardCamera')\">⛶ Max</button>"
                + "    </div>"
                + "  </div>"
                + "  <div class='video-wrapper'>"
                + "    <img id='cameraImg' class='stream' src='/camera_stream' alt='Apagada'>"
                + "  </div>"
                + "  <div style='margin-top: 8px;'>"
                + "    <button class='btn-on' onclick=\"fetch('/api/camera?action=on')\">Encender</button>"
                + "    <button class='btn-off' onclick=\"fetch('/api/camera?action=off')\">Apagar</button>"
                + "    <button class='btn-toggle' onclick=\"fetch('/api/camera?action=toggle')\">Cambiar</button>"
                + "  </div>"
                + "</div>"

                // AUDIO MULTI-FUENTE
                + "<div class='card' style='height: auto; min-height: 200px;'>"
                + "  <div class='card-header'>"
                + "    <h3>Monitoreo de Audio</h3>"
                + "  </div>"
                + "  <p style='font-size: 12px; color: #ccc; margin: 5px 0;'>Selecciona la fuente de sonido a escuchar:</p>"
                + "  <div style='display: flex; flex-direction: column; gap: 8px; margin-top: 8px;'>"
                + "    <button id='btnMic' class='btn-audio' style='background-color: #AA00FF;' onclick='toggleAudio(1)'>🎙️ Escuchar Micrófono Ambiental</button>"
                + "    <button id='btnInternal' class='btn-audio' style='background-color: #29B6F6; color: #000;' onclick='toggleAudio(2)'>🔊 Escuchar Audio Interno (Llamadas / Apps)</button>"
                + "  </div>"
                + "</div>"

                + "</div>"

                + "<script>"
                + "  var rotaciones = { 'screenImg': 0, 'cameraImg': 0 };"
                + "  var listeningMode = 0;"
                + "  var audioCtx = null;"
                + "  var controller = null;"
                + "  var peer = null;"
                + "  async function esperarICE(pc) { if (pc.iceGatheringState === 'complete') return; await new Promise((resolve, reject) => { let finished = false; const done = () => { if (finished) return; finished = true; clearTimeout(timer); pc.removeEventListener('icegatheringstatechange', check); resolve(); }; const check = () => { if (pc.iceGatheringState === 'complete') done(); }; const timer = setTimeout(() => { if (finished) return; finished = true; pc.removeEventListener('icegatheringstatechange', check); reject(new Error('La búsqueda de rutas ICE agotó el tiempo. En conexiones remotas puede hacer falta TURN.')); }, 15000); pc.addEventListener('icegatheringstatechange', check); check(); }); }"
                + "  async function esperarCapturaPantalla() {"
                + "    let statusResponse = await fetch('/api/webrtc/status', { cache: 'no-store' });"
                + "    if (!statusResponse.ok) throw new Error('PRUX no pudo consultar el estado de la captura (HTTP ' + statusResponse.status + ').');"
                + "    let status = await statusResponse.json();"
                + "    if (status.captureReady) return;"
                + "    if (!status.serviceAvailable) throw new Error('El servicio de cámara de PRUX no está disponible.');"
                + "    const startResponse = await fetch('/api/screen?action=start', { cache: 'no-store' });"
                + "    if (!startResponse.ok) throw new Error('No se pudo solicitar la captura de pantalla (HTTP ' + startResponse.status + ').');"
                + "    const notice = document.getElementById('btnWebRtc'); if (notice) notice.innerText = 'Autoriza la captura en el teléfono…';"
                + "    const deadline = Date.now() + 25000;"
                + "    while (Date.now() < deadline) {"
                + "      await new Promise(resolve => setTimeout(resolve, 500));"
                + "      statusResponse = await fetch('/api/webrtc/status', { cache: 'no-store' });"
                + "      if (statusResponse.ok) { status = await statusResponse.json(); if (status.captureReady) return; }"
                + "    }"
                + "    throw new Error('La captura todavía no está autorizada. Acepta el permiso de pantalla en el teléfono y vuelve a intentarlo.');"
                + "  }"
                + "  async function iniciarWebRTC() {"
                + "    const button = document.getElementById('btnWebRtc');"
                + "    if (button) { button.disabled = true; button.innerText = 'Conectando…'; }"
                + "    try {"
                + "      if (peer) await detenerWebRTC();"
                + "      await esperarCapturaPantalla();"
                + "      const iceResponse = await fetch('/api/webrtc/ice-config', { cache: 'no-store' }); if (!iceResponse.ok) throw new Error('No se pudo cargar ICE'); const iceConfig = await iceResponse.json();"
                + "      const pc = new RTCPeerConnection({ iceServers: iceConfig.iceServers }); peer = pc;"
                + "      pc.addTransceiver('video', { direction: 'recvonly' });"
                + "      pc.ontrack = (event) => { const video = document.getElementById('screenVideo'); video.srcObject = event.streams[0]; video.style.display = 'block'; document.getElementById('screenImg').style.display = 'none'; aplicarRotacion('screenImg'); video.play().catch(error => console.warn('Reproducción WebRTC:', error)); };"
                + "      pc.onconnectionstatechange = () => { const b = document.getElementById('btnWebRtc'); if (b && pc.connectionState === 'connected') b.innerText = 'WebRTC conectado'; if (pc.connectionState === 'failed' || pc.connectionState === 'closed') { if (b && pc.connectionState === 'failed') b.innerText = 'WebRTC: conexión fallida'; if (pc.connectionState === 'failed') detenerWebRTC(); } }"
                + "      const offer = await pc.createOffer(); await pc.setLocalDescription(offer); await esperarICE(pc);"
                + "      const response = await fetch('/api/webrtc/offer', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ sdp: pc.localDescription.sdp }) });"
                + "      const data = await response.json(); if (!response.ok) throw new Error(data.error || 'Señalización rechazada');"
                + "      await pc.setRemoteDescription({ type: data.type, sdp: data.sdp });"
                + "    } catch (error) { console.error('WebRTC:', error); alert('No se pudo iniciar WebRTC: ' + error.message); await detenerWebRTC(); }"
                + "    finally { if (button) { button.disabled = false; if (!peer || peer.connectionState !== 'connected') button.innerText = 'WebRTC fluido'; } }"
                + "  }"
                + "  async function detenerWebRTC() { if (peer) { const oldPeer = peer; peer = null; try { await fetch('/api/webrtc/stop', { method: 'POST' }); } catch (e) {} oldPeer.close(); } const video = document.getElementById('screenVideo'); video.pause(); video.srcObject = null; video.style.display = 'none'; document.getElementById('screenImg').style.display = 'block'; }"


                + "  function aplicarRotacion(id) {"
                + "    const angle = rotaciones[id] || 0;"
                + "    const targets = id === 'screenImg' ? [document.getElementById('screenImg'), document.getElementById('screenVideo')] : [document.getElementById(id)];"
                + "    targets.forEach(media => { if (!media) return; media.style.transformOrigin = 'center center'; media.style.transform = 'rotate(' + angle + 'deg)'; });"
                + "  }"
                + "  function rotarImagen(id) { rotaciones[id] = ((rotaciones[id] || 0) + 90) % 360; aplicarRotacion(id); }"
                + ""
                + ""
                + "  function pantallaCompleta(cardId) {"
                + "    const elem = document.getElementById(cardId); if (!elem) return;"
                + "    if (elem.classList.contains('fullscreen-fallback')) { elem.classList.remove('fullscreen-fallback'); document.body.classList.remove('fullscreen-fallback-active'); return; }"
                + "    if (document.fullscreenElement) { if (document.exitFullscreen) document.exitFullscreen().catch(() => {}); return; }"
                + "    if (elem.requestFullscreen) { try { const request = elem.requestFullscreen(); if (request && request.catch) request.catch(() => { elem.classList.add('fullscreen-fallback'); document.body.classList.add('fullscreen-fallback-active'); }); return; } catch (e) {} }"
                + "    elem.classList.add('fullscreen-fallback'); document.body.classList.add('fullscreen-fallback-active');"
                + "  }"
                + "  document.addEventListener('fullscreenchange', () => { if (!document.fullscreenElement) { document.querySelectorAll('.card.fullscreen-fallback').forEach(card => card.classList.remove('fullscreen-fallback')); document.body.classList.remove('fullscreen-fallback-active'); } });"

                + "  async function toggleAudio(modoDeseado) {"
                + "    if (listeningMode === modoDeseado) { detenerAudioWeb(); return; }"
                + "    detenerAudioWeb();" 
                + "    listeningMode = modoDeseado;"
                + "    const thisMode = modoDeseado;"
                + "    audioCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 44100 });"
                + "    controller = new AbortController();" 
                + "    const btnMic = document.getElementById('btnMic');"
                + "    const btnInternal = document.getElementById('btnInternal');"
                + "    const activeButton = modoDeseado === 1 ? btnMic : btnInternal;"
                + "    activeButton.innerText = modoDeseado === 1 ? '⏹ Deteniendo micrófono…' : '⏹ Deteniendo audio interno…';"
                + "    activeButton.style.backgroundColor = '#FF1744'; activeButton.style.color = '#fff';"
                + "    try {"
                + "      await audioCtx.resume();" 
                + "      const response = await fetch('/audio.wav?mode=' + modoDeseado + '&t=' + Date.now(), { signal: controller.signal, cache: 'no-store' });"
                + "      if (!response.ok || !response.body) throw new Error('Android rechazó la captura de audio (HTTP ' + response.status + '). Comprueba el permiso de micrófono y que PRUX siga activa.');"
                + "      const reader = response.body.getReader();" 
                + "      let headerBytes = new Uint8Array(0);"
                + "      let headerSkipped = false;"
                + "      let pendingByte = -1;"
                + "      let nextTime = audioCtx.currentTime + 0.05;"
                + "      while (listeningMode === thisMode) {"
                + "        const packet = await reader.read();" 
                + "        if (packet.done) break;"
                + "        let raw = packet.value;"
                + "        if (!headerSkipped) {"
                + "          const joined = new Uint8Array(headerBytes.length + raw.length); joined.set(headerBytes); joined.set(raw, headerBytes.length);"
                + "          if (joined.length < 44) { headerBytes = joined; continue; }"
                + "          raw = joined.slice(44); headerBytes = new Uint8Array(0); headerSkipped = true;"
                + "        }"
                + "        if (pendingByte >= 0) { const joined = new Uint8Array(raw.length + 1); joined[0] = pendingByte; joined.set(raw, 1); raw = joined; pendingByte = -1; }"
                + "        if (raw.length % 2) { pendingByte = raw[raw.length - 1]; raw = raw.slice(0, raw.length - 1); }"
                + "        if (!raw.length) continue;"
                + "        const sampleCount = raw.byteLength / 2;"
                + "        const audioBuffer = audioCtx.createBuffer(1, sampleCount, 44100);"
                + "        const samples = audioBuffer.getChannelData(0);"
                + "        const view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);"
                + "        for (let i = 0; i < sampleCount; i++) samples[i] = view.getInt16(i * 2, true) / 32768;"
                + "        const source = audioCtx.createBufferSource(); source.buffer = audioBuffer; source.connect(audioCtx.destination);"
                + "        const now = audioCtx.currentTime; if (nextTime < now) nextTime = now + 0.02; source.start(nextTime); nextTime += audioBuffer.duration;"
                + "      }"
                + "      if (listeningMode === thisMode) throw new Error('El flujo de audio terminó inesperadamente.');"
                + "    } catch (err) {"
                + "      if (err.name !== 'AbortError') { console.error('Audio error:', err); alert(err.message || 'No se pudo iniciar el audio.'); }"
                + "    } finally {"
                + "      if (listeningMode === thisMode) detenerAudioWeb();" 
                + "    }"
                + "  }"
                + ""
                + "  function detenerAudioWeb() {"
                + "    listeningMode = 0;"
                + "    if (controller) { controller.abort(); controller = null; }"
                + "    if (audioCtx) { const oldCtx = audioCtx; audioCtx = null; oldCtx.close().catch(() => {}); }"
                + "    const btnMic = document.getElementById('btnMic');"
                + "    const btnInternal = document.getElementById('btnInternal');"
                + "    btnMic.innerText = '🎙️ Escuchar Micrófono Ambiental'; btnMic.style.backgroundColor = '#AA00FF'; btnMic.style.color = '#fff';"
                + "    btnInternal.innerText = '🔊 Escuchar Audio Interno (Llamadas / Apps)'; btnInternal.style.backgroundColor = '#29B6F6'; btnInternal.style.color = '#000';"
                + "  }"
                + ""
                + "</script>"
                + "</body>"
                + "</html>";

        return newFixedLengthResponse(
                Response.Status.OK,
                "text/html",
                html
        );
    }
}
