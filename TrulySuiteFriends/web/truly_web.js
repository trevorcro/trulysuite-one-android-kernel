// Truly One in the browser (the user asked, 2026-10-28), read by the app
// through truly_media's TrulyWeb:
//  - trulyTakeShare(id): what Android's Share menu sent to the installed
//    app, kept by truly_sw.js; taken out as it is read.
//  - Install: the browser's install offer (beforeinstallprompt) kept, so
//    the app shows its own "Install Truly One" button (trulyInstallReady,
//    trulyInstall; the "trulyinstallable" event when that changes).
//  - trulyIsStandalone, trulyIsIos, trulyCanShare: what the app may offer.
//  - truly_sw.js registered, for the Share menu.
(function () {
  var DB = 'truly-share';
  var STORE = 'shares';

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

  window.trulyTakeShare = function (id) {
    return openDb().then(function (db) {
      return new Promise(function (ok, no) {
        var tx = db.transaction(STORE, 'readwrite');
        var store = tx.objectStore(STORE);
        var got = store.get(id);
        var value = null;
        got.onsuccess = function () {
          value = got.result || null;
          store.delete(id);
        };
        tx.oncomplete = function () {
          db.close();
          ok(value);
        };
        tx.onerror = function () {
          db.close();
          no(tx.error);
        };
      });
    });
  };

  var offer = null;
  function changed() {
    window.dispatchEvent(new Event('trulyinstallable'));
  }
  window.addEventListener('beforeinstallprompt', function (e) {
    // The app's own button asks instead of Chrome's small bar.
    e.preventDefault();
    offer = e;
    changed();
  });
  window.addEventListener('appinstalled', function () {
    offer = null;
    changed();
  });
  window.trulyInstallReady = function () {
    return !!offer;
  };
  window.trulyInstall = function () {
    if (!offer) return Promise.resolve('unavailable');
    var e = offer;
    offer = null;
    e.prompt();
    return e.userChoice.then(function (choice) {
      changed();
      return String((choice && choice.outcome) || 'dismissed');
    }, function () {
      changed();
      return 'dismissed';
    });
  };
  window.trulyIsStandalone = function () {
    return (window.matchMedia &&
        window.matchMedia('(display-mode: standalone)').matches) ||
        navigator.standalone === true;
  };
  window.trulyIsIos = function () {
    var ua = navigator.userAgent || '';
    return /iPhone|iPad|iPod/.test(ua) ||
        (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1);
  };
  window.trulyCanShare = function () {
    return typeof navigator.share === 'function';
  };

  if ('serviceWorker' in navigator) {
    window.addEventListener('load', function () {
      var base = document.baseURI;
      navigator.serviceWorker
          .register(new URL('truly_sw.js', base).href,
              { scope: new URL('./', base).href })
          .catch(function (e) {
            console.warn('Truly One service worker:', e);
          });
    });
  }
})();
