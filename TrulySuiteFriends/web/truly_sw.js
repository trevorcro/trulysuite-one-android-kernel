'use strict';
// Truly One's service worker (the user asked, 2026-10-28): it takes what
// Android's Share menu sends to the installed web app (manifest.json's
// share_target: a POST to ./share-target with the words and files), keeps
// it in IndexedDB and opens the app at ./?share=<id>, where the app reads
// it back (truly_web.js's trulyTakeShare) and asks where it goes. Nothing
// else is touched: every other request goes to the network as it would
// with no service worker. Flutter's own flutter_service_worker.js is not
// registered (web/flutter_bootstrap.js): it only unregisters itself now,
// and would take this one's place.

var DB = 'truly-share';
var STORE = 'shares';

self.addEventListener('install', function () {
  self.skipWaiting();
});

self.addEventListener('activate', function (event) {
  event.waitUntil(self.clients.claim());
});

function openDb() {
  return new Promise(function (ok, no) {
    var r = indexedDB.open(DB, 1);
    r.onupgradeneeded = function () {
      r.result.createObjectStore(STORE);
    };
    r.onsuccess = function () {
      ok(r.result);
    };
    r.onerror = function () {
      no(r.error);
    };
  });
}

// Kept under [id]; shares older than a day that were never opened go.
function keep(id, value) {
  return openDb().then(function (db) {
    return new Promise(function (ok, no) {
      var tx = db.transaction(STORE, 'readwrite');
      var store = tx.objectStore(STORE);
      var old = Date.now() - 24 * 60 * 60 * 1000;
      var cursor = store.openCursor();
      cursor.onsuccess = function () {
        var c = cursor.result;
        if (!c) return;
        if (!c.value || !(c.value.at > old)) c.delete();
        c.continue();
      };
      store.put(value, id);
      tx.oncomplete = function () {
        db.close();
        ok();
      };
      tx.onerror = function () {
        db.close();
        no(tx.error);
      };
    });
  });
}

self.addEventListener('fetch', function (event) {
  var request = event.request;
  var url = new URL(request.url);
  if (url.origin !== self.location.origin) return;
  var scope = self.registration.scope;
  if (url.pathname !== new URL('share-target', scope).pathname) return;
  if (request.method !== 'POST') {
    // The share's address opened again (a reload): the app.
    event.respondWith(Response.redirect(scope, 303));
    return;
  }
  event.respondWith((async function () {
    var id = Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
    try {
      var form = await request.formData();
      var files = form.getAll('files').filter(function (f) {
        return f && typeof f !== 'string' && f.size > 0;
      });
      await keep(id, {
        title: String(form.get('title') || ''),
        text: String(form.get('text') || ''),
        url: String(form.get('url') || ''),
        files: files,
        at: Date.now(),
      });
    } catch (e) {
      console.warn('Truly One share:', e);
      id = 'failed';
    }
    return Response.redirect(new URL('./?share=' + id, scope).href, 303);
  })());
});
