// Bundles main.js (three.js and its loaders) into one script and copies the page and the Draco decoder next to it.
// Run from this folder:  npm install && npm run build
import { build } from 'esbuild';
import { copyFileSync, mkdirSync } from 'node:fs';
const out = new URL('../../app/src/main/assets/viewer3d/', import.meta.url).pathname;
mkdirSync(out + 'draco', { recursive: true });
await build({
  entryPoints: ['main.js'], bundle: true, minify: true, format: 'iife', target: ['chrome80'],
  outfile: out + 'viewer3d.js', legalComments: 'none', logLevel: 'info',
  // three's glTF loader builds default decoder addresses from import.meta.url when it loads; a bundle has none, so give it a harmless base.
  define: { 'import.meta.url': JSON.stringify('https://viewer.invalid/viewer3d.js') }
});
copyFileSync('index.html', out + 'index.html');
for (const f of ['draco_wasm_wrapper.js', 'draco_decoder.wasm']) copyFileSync('node_modules/three/examples/jsm/libs/draco/gltf/' + f, out + 'draco/' + f);
