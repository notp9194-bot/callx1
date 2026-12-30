# v1684 — Topic messages ab E2E encrypted
- GroupTopicChatActivity wahi group Sender Key use karta hai; topic preview me "🔒 Message".
- Encrypt fail ho to plaintext nahi jata; AlertDialog dikhta hai.
- Purane plaintext topic messages waise hi dikhte hain (Firebase me plaintext hi rahenge).
- Group ke sab members ko app update karni hogi: purani app topic me ciphertext dikhayegi.
- Server / rules me koi change nahi. Group media abhi bhi encrypted nahi.
