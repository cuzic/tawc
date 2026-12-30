// Saya: a site's Cast button. Kiosk Chrome shows no Cast dialog, so start() asks the app instead (SayaCast.kt):
// the app shows its list of receivers, then calls window[R](id, true) with a user gesture to start for real.
// SAYA_B is the CDP binding to the app, SAYA_R the way back; both names are random per app start.
(() => {
  const B = 'SAYA_B', R = 'SAYA_R';
  if (window[R]) return;
  // The app (re)installs the binding after this runs, on each navigation: take it, so the page never sees it
  let app = typeof window[B] === 'function' ? window[B] : null;
  delete window[B];
  Object.defineProperty(window, B, { set(f) { app = f; }, configurable: true });
  const waiting = new Map(), urls = new WeakMap();
  let n = 0;
  Object.defineProperty(window, R, { value: (id, ok) => { const w = waiting.get(id); waiting.delete(id); if (w) w(ok); } });
  const PR = window.PresentationRequest;
  if (PR) {
    // PresentationRequest does not tell its URLs: keep them from the constructor
    window.PresentationRequest = new Proxy(PR, {
      construct(t, args, nt) {
        const r = Reflect.construct(t, args, nt);
        const u = args[0];
        urls.set(r, (Array.isArray(u) ? u : [u]).map(x => new URL(String(x), document.baseURI).href));
        return r;
      },
    });
    const start = PR.prototype.start;
    PR.prototype.start = function () {
      // without a user gesture, let Chrome reject it as it always does
      if (!app || !urls.has(this) || !navigator.userActivation.isActive) return start.call(this);
      return new Promise((resolve, reject) => {
        const id = ++n;
        waiting.set(id, ok => ok ? start.call(this).then(resolve, reject) : reject(new DOMException('Dialog closed.', 'NotAllowedError')));
        app(JSON.stringify({ id, urls: urls.get(this) }));
      });
    };
  }
  // Remote Playback goes the same way in Chrome, but its URL cannot be known beforehand, and starting
  // on a receiver whose fit with the URL Chrome has not looked up yet can crash the browser
  const RP = window.RemotePlayback;
  if (RP) RP.prototype.prompt = function () { return Promise.reject(new DOMException('Remote playback is not available in Saya.', 'NotSupportedError')); };
})();
