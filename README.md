# GSMGW Gateway 0.8 — no root, no Shizuku

Groundwire (iPhone) <-> this app (Android phone with the SIM) <-> mobile network. Calls and SMS both ways.

## Parts
- `Bootstrap`      gets a shell-user session through the app's own ADB client (Wireless debugging)
- `EngineLauncher` self-tests, then starts the engine detached (setsid / nohup / plain), or returns a report
- `ShellMain`      the engine process: `GatewayEngine` = `SipServer` + `RtpBridge` + `AudioEngine` + `SmsBridge`
- `ctl/*`          token-authenticated control channel app <-> engine on 127.0.0.1:47801
- `AutoStart`      after a reboot, starts the engine as soon as the phone joins Wi-Fi

## Android rules that cannot be bypassed without root
- The first start after every reboot needs the phone to be a Wi-Fi CLIENT (its own hotspot does not count).
  Once the engine runs, Wi-Fi may be left and the phone's own hotspot used.
- Android asks once per Wi-Fi network: "Allow wireless debugging on this network?" -> Always allow.
- The pairing code is typed once; leaving the Settings screen cancels it, so it is entered in the notification.
- USB debugging must stay on, otherwise Android stops the engine when Wi-Fi goes away.

## Groundwire
Domain = address shown in the app, user 100, UDP 5060, Incoming Calls = Local Push (also in the account),
Local Push SSID = name of the Wi-Fi the iPhone is on, SRTP/STUN off, SIMPLE messaging on, iOS Local Network permission on.

Only devices on the same local network are accepted; there is no SIP password, so use a hotspot/Wi-Fi you trust.
