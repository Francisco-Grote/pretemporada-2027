// Copia la app web a www/, que es lo que Capacitor mete adentro del APK.
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const out = path.join(root, "www");
fs.rmSync(out, { recursive: true, force: true });
fs.mkdirSync(out);
for (const f of ["index.html", "manifest.webmanifest", "sw.js", "icon-192.png", "icon-512.png", "icon-maskable-512.png", "apple-touch-icon.png"]) {
  fs.copyFileSync(path.join(root, f), path.join(out, f));
}
console.log("www listo");
