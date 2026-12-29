---
name: camnam-vault-camera
description: Implement CamNam's headless Camera2 + MediaRecorder stealth recording pipeline, atomic MP4 moov flush, Android Keystore AES-256-GCM .cnv chunked vault encryption, Media3 VaultDataSource zero-copy playback, and cryptographic RemoteWipe. Use whenever editing recording, camera, crypto, vault, or thumbnail code.
---

# CamNam Stealth Recording & Encrypted Vault Skill

Follow these exact invariants from `docs/ARCHITECTURE.md` (§2.3, §2.4, §5) and `docs/STATE_AND_INTERACTIONS.md` when touching camera, recording, or cryptography code.

## 1. Zero-Tolerance Crypto & Storage Rules

- **NEVER** import or add `androidx.security:security-crypto` (`EncryptedFile` / `EncryptedSharedPreferences`).
- **Media Storage:** Store ALL vault media, thumbnails, intruder photos, and staging chunks exclusively under `context.filesDir/vault/` with a `.nomedia` marker file. NEVER write plaintext media to shared storage or `MediaStore`. Export ONLY via explicit authenticated SAF (`ACTION_CREATE_DOCUMENT`).
- **Keystore KEK (`camnam_vault_kek_v1`):**
  - `AES/GCM/NoPadding`, 256-bit.
  - Prefer StrongBox (`setIsStrongBoxBacked(true)`), catching `StrongBoxUnavailableException` and falling back cleanly to TEE.
  - Set `setInvalidatedByBiometricEnrollment(false)` so enrolling a new fingerprint never permanently bricks existing vault videos.
- **DataStore Preferences:** Encrypt via Google Tink AEAD (`AndroidKeysetManager`, `AES256_GCM`, master key `android-keystore://camnam_datastore_kek_v1`).
- **Vault Auth Gate:** `BiometricPrompt` (`BIOMETRIC_STRONG or BIOMETRIC_WEAK`) + 6-digit PIN (`PBKDF2WithHmacSHA256`, `210_000` iterations, 16-byte random salt, constant-time `MessageDigest.isEqual`). Auto-lock on `ProcessLifecycleOwner` `ON_STOP` OR `2 minutes` of inactivity.

## 2. Framed `.cnv` Streaming Format (`CNV001`)

- Per-file random 256-bit DEK wrapped by `camnam_vault_kek_v1`.
- Fixed 64 KB plaintext chunk framing (`65_536` bytes per chunk).
- Deterministic 12-byte chunk nonce: `streamSalt (8 bytes) || chunkIndex (4 bytes big-endian)` — NEVER reuse `(DEK, nonce)`.
- Per-chunk AAD: `CNV001 || chunkIndex || isFinalChunk` (prevents chunk reordering, truncation, or replay).
- **Zero-Copy Media3 Playback (`VaultDataSource`):** Extend Media3 `BaseDataSource`, mapping byte position `pos` directly to `chunkIndex = pos / 65_536` and `offsetInChunk = pos % 65_536` in RAM so MP4 `moov` seeking at EOF works instantaneously without ever creating a decrypted temp file.

## 3. Headless Camera2 + `MediaRecorder` Lifecycle

- **Ownership:** `RecordingService` (never an Activity) owns `CameraDevice`, `CameraCaptureSession`, and `MediaRecorder` so recording survives screen-off and Doze.
- **Single Hardware Authority:** Only `SafetyCoordinator` may start or stop recording (P4 priority). Close Camera2 completely (waiting for `CameraDevice.onClosed()` up to `1_000ms`) BEFORE releasing the camera lease or calling `CameraManager.setTorchMode()` for standalone strobe.
- **Flashlight During Recording:** Toggle torch inside `StealthRecord` strictly via `CaptureRequest.FLASH_MODE_TORCH` on the active repeating capture session—never via `CameraManager.setTorchMode()`.
- **Segmentation:** Roll staging files (`vault/staging/<sessionId>_<seq>.mp4.tmp`) every 2–5 minutes via `MediaRecorder.setNextOutputFile()`, generating an encrypted thumbnail (`VideoThumbnailGenerator` → `vault/thumbs/<uuid>.thumb.cnv`) and streaming-encrypting each completed chunk immediately before deleting the `.mp4.tmp`.
- **Notification:** Use a single ongoing notification with `.setUsesChronometer(true).setWhen(startMs).setOnlyAlertOnce(true)`. NEVER run 1-second `notify()` or `file.length()` polling loops.

## 4. Atomic `moov` Flush, Dynamic Recents & `RemoteWipe`

- **Atomic Finalization (`stopAndFinalizeAtomic()`):**
  - Run inside `withContext(NonCancellable + Dispatchers.IO)`.
  - Acquire `camnam:recording_flush` `PARTIAL_WAKE_LOCK` (`60_000ms` timeout cap) and ALWAYS release in `finally`.
  - Sequence: `session.stopRepeating()` → `session.abortCaptures()` → `mediaRecorder.stop()` → `mediaRecorder.release()` → close `CameraDevice` → encrypt staging chunk (unless `discardStaging == true`) → delete `.mp4.tmp` → dispatch `MediaFlushCompleted(sessionId)` to `SafetyCoordinator`.
- **Emergency Cutoffs:** Stop and flush immediately when free storage `< 250 MB` (`StatFs`) OR battery `<= 3%`.
- **Dynamic Recents Hiding:** Hide all app tasks (`appTasks.forEach { it.setExcludeFromRecents(true) }`) on `StealthRecord` / `SosActive` entry; restore `false` on `Idle` and on cold process start.
- **P1 `RemoteWipe`:** Preempt with `discardStaging = true` → if Safe Simulation Mode is ON, log simulated wipe and skip erasure; otherwise delete `camnam_vault_kek_v1` from Keystore (instant cryptographic erasure) → recursively delete `vault/media`, `vault/thumbs`, `vault/staging`, `vault/index` → recreate empty directories with `.nomedia`.
