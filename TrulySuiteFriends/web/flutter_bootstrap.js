{{flutter_js}}
{{flutter_build_config}}

// Flutter's own service worker is not loaded (the user asked, 2026-10-28):
// it only unregisters itself now, and would take the place of truly_sw.js,
// which truly_web.js registers for Android's Share menu.

// AN EXPERIMENT (the user said "try it", 2026-12-01): the CanvasKit renderer
// (the build's JavaScript half) in place of the WebAssembly one (skwasm),
// to find out whether skwasm is what drops single letters from the grey
// text in empty boxes ("Your n me", "Messag") in the user's Chrome. Letters
// still broken with this: not skwasm, put the line back. Fixed: skwasm is
// the cause, and this stays until Flutter mends it. To go back:
//   _flutter.loader.load();
_flutter.loader.load({config: {renderer: "canvaskit"}});
