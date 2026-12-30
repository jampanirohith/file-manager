# 3D viewer page

`main.js` is the page behind Personal Server's 3D model viewer: three.js (MIT) with its glTF/GLB, OBJ(+MTL), STL, PLY, Collada, 3MF and FBX
loaders, orbit controls, and a few functions the app calls (`window.fm3d`). `build.mjs` bundles it into
`app/src/main/assets/viewer3d/` (the built files are committed, so building the app needs no Node).

Rebuild after changing `main.js`: `npm install && npm run build`.

The page has no network access and no JavaScript bridge: the app serves it, the model (`/model`) and companion files (`/res/...`) from a
private origin and reads the page's console lines that start with `FM3D|`.
