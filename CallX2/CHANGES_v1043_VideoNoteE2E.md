# v1043 - Video note: compress policy + FULL E2E

Sender (ChatMediaController): note video -> passthrough (recorder already 480p @ 0.9 Mbps) or LOW transcode if > 8.5 MB;
file encrypted (AES-GCM chunks, PURPOSE_FULL subkey) + SHA-256, envelope (key + tiny poster + "fd" digest) via Double Ratchet
in mediaKeyEnc, ciphertext uploaded as Cloudinary raw (VideoUploader.uploadEncryptedRaw). Any failure -> old thumb-only path.
Receiver: VideoNotePlayerOverlay decrypts envelope, MediaCache.get(url, key, digest) -> plays decrypted file; envelope without "fd" = legacy note, streams as before.
Adapter pre-decrypts received notes per auto-download policy. Forward of E2E notes is blocked.
Rules: firebase_rules_FINAL_v807.json (mediaUrl <= 2048, fileName <= 512, note duration <= 65 s).
