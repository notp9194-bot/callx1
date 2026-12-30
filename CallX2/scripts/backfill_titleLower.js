// One-time backfill of titleLower for old musicLibrary/ and sounds/ entries.
// Setup:  npm i firebase-admin
//         export GOOGLE_APPLICATION_CREDENTIALS=serviceAccount.json
//         export DATABASE_URL=https://<project>.firebaseio.com
// Run:    node backfill_titleLower.js           (dry run, only counts)
//         node backfill_titleLower.js --write
const admin = require("firebase-admin");
admin.initializeApp({ databaseURL: process.env.DATABASE_URL });
const write = process.argv.includes("--write");

(async () => {
  for (const node of ["musicLibrary", "sounds"]) {
    const snap = await admin.database().ref(node).once("value");
    const updates = {};
    snap.forEach((s) => {
      const title = s.child("title").val();
      if (typeof title === "string" && !s.child("titleLower").exists()) {
        updates[`${s.key}/titleLower`] = title.toLowerCase();
      }
    });
    const count = Object.keys(updates).length;
    console.log(`${node}: ${count} entries to update`);
    if (write && count) await admin.database().ref(node).update(updates);
  }
  process.exit(0);
})().catch((e) => { console.error(e); process.exit(1); });
