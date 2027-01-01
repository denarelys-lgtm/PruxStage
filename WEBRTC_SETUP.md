# PRUX WebRTC (experimental)

## Current architecture

- Android is the WebRTC answerer; the browser creates the offer.
- The browser exchanges SDP through the authenticated `/api/webrtc/offer` endpoint.
- ICE configuration is read from the authenticated `/api/webrtc/ice-config` endpoint.
- Android reuses the active `ScreenCaptureController` / `MediaProjection` / `VirtualDisplay`. No second projection is created.
- MJPEG remains available as a fallback.

## STUN and TURN

A public STUN server is included as a connectivity aid. STUN alone does not guarantee connectivity through symmetric NATs, carrier-grade NAT, or restrictive firewalls.

Optional TURN values are read from the app-private Android preferences file named `prux_webrtc`:

| Key | Value |
| --- | --- |
| `turn_urls` | Comma-separated TURN URLs, e.g. `turn:turn.example.net:3478?transport=udp,turns:turn.example.net:5349?transport=tcp` |
| `turn_username` | TURN username |
| `turn_credential` | TURN password/credential |

The same TURN server credentials are supplied to both Android and the browser by the authenticated ICE configuration endpoint. The endpoint is protected by the existing PRUX session filter and sends `Cache-Control: no-store`. Use short-lived TURN REST credentials in production; do not embed permanent TURN secrets in a public APK or source repository.

Cloudflare Quick Tunnel carries the HTTP signaling and panel traffic; it does not itself provide a TURN relay.

## Current limitations

- This is an experimental first end-to-end signaling path, not a hardware-validated release.
- Browser playback and ICE behavior still require testing on real browsers and the target Xiaomi device.
- TURN must be configured in app-private preferences before relying on it for restrictive networks.
- Reconnection, app/process death, Android user-space switching, simultaneous camera/audio load, and thermal behavior require device validation.
- If WebRTC fails, use the panel's **Volver a MJPEG** control.

Do not merge this branch into `main` until CI passes and the real-device test matrix is completed.
