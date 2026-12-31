# OfficeCam – Remote CCTV

Native Android remote CCTV application built with **Kotlin**, **Jetpack Compose (Material 3)**, **CameraX**, **WebRTC (`stream-webrtc-android`)**, **Firebase Authentication (Google Sign-In)**, and **Cloud Firestore** signaling.

---

## Architecture & Module Layout

Camera and Viewer features are isolated into separate feature packages:

| Package | Responsibility |
| --- | --- |
| `com.example.core` | Shared Firestore models (`@Keep`, `@IgnoreExtraProperties`), `OfficeCamRepository`, Credential Manager Google Sign-In (`AuthHelper`), `WebRtcEngine` (CameraX `YUV_420_888` → WebRTC `JavaI420Buffer` bridge), `PairingUtils` (6-char cryptographic code & ZXing QR), `ConnectivityObserver`, `PreferencesStore`, and structured JSON error handler. |
| `com.example.camera` | **Camera Device Mode**: `CameraStreamingService` (`foregroundServiceType="camera"` Android Foreground Service with persistent notification + Stop action), `CameraDeviceViewModel`, and `CameraDeviceScreen` (explicit permission flow, live viewfinder, Start/Stop/Switch Lens controls, QR code pairing card, viewer approval/revocation, security audit log). |
| `com.example.viewer` | **Remote Viewer Mode**: `RemoteViewerViewModel` (WebRTC SDP Answer, trickle ICE exchange, auto-reconnect backoff, remote commands), `RemoteViewerScreen` (`SurfaceViewRenderer` live monitor + diagnostics), and `PairDeviceDialog` (6-char code entry + CameraX QR scanner). |
| `com.example.ui` | Modern dark obsidian CCTV Control Center: `AuthScreen`, `DashboardViewModel`, `DashboardScreen`, and `ui/theme/` (`Space Grotesk`, `Inter`, `JetBrains Mono`). |

---

## Security Model (Zero-Trust)

- **Authentication**: Every screen and Firestore query is gated behind **Google Sign-In** via Jetpack `CredentialManager` (`GetSignInWithGoogleOption`). Anonymous and unauthenticated access is strictly blocked.
- **No Public Video URLs**: Video streams peer-to-peer over **DTLS-SRTP encrypted WebRTC**. Firestore exchanges only SDP offers/answers and ICE candidates between authenticated peers.
- **Secure Device Pairing**:
  - Camera owners display a rotating 6-character pairing code (`[A-Z0-9]{6}`) and QR payload (`officecam://pair?deviceId=...&code=...` — contains no credentials or video URLs).
  - `/pairing_codes/{code}` permits exact `get` only (`list` is forbidden to prevent brute-force enumeration).
  - Viewers submit a `PENDING` pairing request validated server-side against the active code document; the **Camera Device owner must explicitly approve** before the viewer UID is added to `authorizedViewerUids`.
- **Foreground Privacy Compliance**: Camera capture always runs inside a visible Android `LifecycleService` declared with `android:foregroundServiceType="camera"` and displays a persistent notification with an immediate **Stop Streaming** action. No hidden recording or bypass of Android privacy indicators.
- **Tiered Firestore Security Rules (`firestore.rules`)**:
  - Global default-deny catch-all.
  - Camera owners have full non-immutable control; paired viewers can only increment `commandSeq` and set `pendingCommand` (`START`, `STOP`, `SWITCH_CAMERA`).
  - Terminal session locking (`status == 'CLOSED'` prevents further updates).

---

## Android Permissions & Services

Declared in `app/src/main/AndroidManifest.xml`:
- `CAMERA` — requested explicitly at runtime for Camera Device Mode and QR scanning.
- `INTERNET` & `ACCESS_NETWORK_STATE` — WebRTC peer transport, Firestore signaling, and offline recovery.
- `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_CAMERA` — Android 14+ compliant camera foreground broadcasting.
- `POST_NOTIFICATIONS` — persistent streaming indicator notification on Android 13+.
- `WAKE_LOCK` — prevents premature CPU sleep during active camera streaming.

---

## Firebase Setup Instructions

### 1. Already Provisioned in This Project
- Firebase Project ID: `gen-lang-client-0648066171`
- Named Firestore Database: `ai-studio-android-officeca-2bb2bb42-b1c2-493d-96d3-4e25f55ff517` (configured in `app/src/main/res/values/firebase_applet_config.xml`)
- Google Sign-In OAuth client & debug SHA-1 fingerprint registered in `app/google-services.json`.

### 2. Using Your Own Firebase Project (Optional)
1. Create a project in the [Firebase Console](https://console.firebase.google.com/).
2. Register an Android app with package name **`com.aistudio.officecam.qvrxkp`**.
3. Add your signing keystore **SHA-1** and **SHA-256** fingerprints (get debug keys via `keytool -list -v -keystore debug.keystore -alias androiddebugkey -storepass android -keypass android`).
4. Enable **Authentication → Sign-in method → Google**.
5. Create a **Cloud Firestore** database and update `firestore_database_id` in `app/src/main/res/values/firebase_applet_config.xml`.
6. Download `google-services.json` and place it in `app/google-services.json`.
7. Deploy security rules:
   ```bash
   firebase deploy --only firestore:rules
   ```

### 3. Enabling Firebase Cloud Messaging (FCM Push Alerts — Manual Console Step)
FCM server credentials are not auto-provisioned in this environment. To enable background push alerts (e.g., camera disconnect or pairing request notifications):
1. In the **Firebase Console**, open **Project Settings → Cloud Messaging** and verify the **Firebase Cloud Messaging API (V1)** is enabled.
2. Add `implementation(libs.firebase.messaging)` (managed by `firebase-bom`) to `app/build.gradle.kts`.
3. Create a `FirebaseMessagingService` subclass declared in `AndroidManifest.xml` with `com.google.firebase.MESSAGING_EVENT`.
4. Store device FCM tokens in a private owner-only subcollection (`/users/{userId}/fcm_tokens/{tokenId}`) and trigger pushes from a trusted backend (Cloud Functions).

### 4. Production TURN Relay (Recommended for Strict NATs)
The MVP uses Google's public STUN servers (`stun:stun.l.google.com:19302` / `stun1`). For cellular/corporate symmetric NAT traversal, configure a dedicated TURN server (e.g., `coturn` or metered TURN) inside `WebRtcEngine.createPeerConnection()`.

---

## Testing & Building the Debug APK

### Security Rules Unit Tests
```bash
firebase emulators:start --only firestore --project demo-no-project
FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js
```

### Android Unit Tests
```bash
./gradlew :app:testDebugUnitTest
```

### Build Debug APK
```bash
./gradlew :app:assembleDebug
```
**Exact Debug APK output location:**
```text
app/build/outputs/apk/debug/app-debug.apk
```
*(In AI Studio, you can also download the APK/AAB directly from the settings menu or test live via the streaming Android emulator preview.)*
