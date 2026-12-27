package com.pixelstealth.pilot.spoof

import org.json.JSONObject
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

object StealthScriptBuilder {

    fun build(
        profile: SpoofDeviceProfile,
        sessionId: String,
        timezone: String,
        locale: String
    ): String {
        val safeTz = timezone.ifBlank { "America/New_York" }
        val tzObj = TimeZone.getTimeZone(safeTz)
        val nowMs = System.currentTimeMillis()
        val rawOffsetMs = tzObj.getOffset(nowMs)
        val tzOffsetMin = -(rawOffsetMs / 60_000)
        val inDst = tzObj.inDaylightTime(Date(nowMs))
        val tzLongName = tzObj.getDisplayName(inDst, TimeZone.LONG, Locale.US).ifBlank { "Eastern Standard Time" }
        val sign = if (rawOffsetMs >= 0) "+" else "-"
        val absMin = abs(rawOffsetMs / 60_000)
        val gmtLabel = "GMT$sign${"%02d".format(absMin / 60)}${"%02d".format(absMin % 60)} ($tzLongName)"

        val langPrimary = locale.ifBlank { "en-US" }
        val langBase = langPrimary.substringBefore('-')
        val seed = (sessionId.hashCode() and 0x7FFFFFFF).coerceAtLeast(17)
        val q = { s: String -> JSONObject.quote(s) }

        return """
(function() {
  const GUARD = Symbol.for('psp.v4.s');
  if (window[GUARD]) return;
  try { Object.defineProperty(window, GUARD, { value: 1, enumerable: false, configurable: false }); } catch (_) { window[GUARD] = 1; }

  const SEED = $seed;
  const TARGET_UA = ${q(profile.userAgent)};
  const TARGET_MODEL = ${q(profile.model)};
  const TARGET_ANDROID = ${q(profile.androidVersion)};
  const TARGET_CHROME = ${q(profile.chromeVersion)};
  const TARGET_MAJOR = ${q(profile.chromeMajor)};
  const TARGET_TZ = ${q(safeTz)};
  const TARGET_OFFSET = $tzOffsetMin;
  const TARGET_GMT_LABEL = ${q(gmtLabel)};
  const TARGET_LOCALE = ${q(langPrimary)};
  const TARGET_LANGS = Object.freeze([${q(langPrimary)}, ${q(langBase)}]);
  const TARGET_CORES = ${profile.cpuCores};
  const TARGET_MEM = ${profile.memoryGb};
  const TARGET_W = ${profile.screenWidth};
  const TARGET_H = ${profile.screenHeight};
  const TARGET_DPR = ${profile.dpr};
  const GPU_VENDOR = ${q(profile.gpuVendor)};
  const GPU_RENDERER = ${q(profile.gpuRenderer)};

  // 0. Full [native code] masking registry for Function.prototype.toString
  const origFnToString = Function.prototype.toString;
  const nativeMap = new WeakMap();
  const maskNative = (fn, name) => {
    if (typeof fn === 'function') {
      nativeMap.set(fn, 'function ' + (name || '') + '() { [native code] }');
    }
    return fn;
  };
  try {
    const patchedToString = function toString() {
      if (nativeMap.has(this)) return nativeMap.get(this);
      return origFnToString.apply(this, arguments);
    };
    maskNative(patchedToString, 'toString');
    Object.defineProperty(Function.prototype, 'toString', {
      value: patchedToString,
      writable: true,
      configurable: true
    });
  } catch (_) {}

  const defProp = (obj, key, getter) => {
    try {
      maskNative(getter, 'get ' + key);
      Object.defineProperty(obj, key, { get: getter, configurable: true });
    } catch (_) {}
  };

  // 1. Hide WebDriver & Automation markers
  defProp(Navigator.prototype, 'webdriver', function() { return false; });
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Array; } catch (_) {}
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Promise; } catch (_) {}
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Symbol; } catch (_) {}

  // 2. Visibility & Focus Spoofing (eliminates offscreen/headless WebView detection)
  try {
    defProp(Document.prototype, 'visibilityState', function() { return 'visible'; });
    defProp(Document.prototype, 'webkitVisibilityState', function() { return 'visible'; });
    defProp(Document.prototype, 'hidden', function() { return false; });
    defProp(Document.prototype, 'webkitHidden', function() { return false; });
    const patchedHasFocus = maskNative(function hasFocus() { return true; }, 'hasFocus');
    Object.defineProperty(Document.prototype, 'hasFocus', {
      value: patchedHasFocus,
      writable: true,
      configurable: true
    });
  } catch (_) {}

  // 3. Navigator core properties & Client Hints (synced to real WebView Chromium version)
  defProp(Navigator.prototype, 'userAgent', function() { return TARGET_UA; });
  defProp(Navigator.prototype, 'appVersion', function() { return TARGET_UA.replace(/^Mozilla\//, ''); });
  defProp(Navigator.prototype, 'platform', function() { return 'Linux armv81'; });
  defProp(Navigator.prototype, 'vendor', function() { return 'Google Inc.'; });
  defProp(Navigator.prototype, 'hardwareConcurrency', function() { return TARGET_CORES; });
  defProp(Navigator.prototype, 'deviceMemory', function() { return TARGET_MEM; });
  defProp(Navigator.prototype, 'maxTouchPoints', function() { return 5; });
  defProp(Navigator.prototype, 'language', function() { return TARGET_LOCALE; });
  defProp(Navigator.prototype, 'languages', function() { return TARGET_LANGS; });
  defProp(Navigator.prototype, 'doNotTrack', function() { return null; });
  defProp(Navigator.prototype, 'pdfViewerEnabled', function() { return false; });

  const brands = Object.freeze([
    Object.freeze({ brand: 'Chromium', version: TARGET_MAJOR }),
    Object.freeze({ brand: 'Not:A-Brand', version: '24' }),
    Object.freeze({ brand: 'Google Chrome', version: TARGET_MAJOR })
  ]);
  const fullVersionList = Object.freeze([
    Object.freeze({ brand: 'Chromium', version: TARGET_CHROME }),
    Object.freeze({ brand: 'Not:A-Brand', version: '24.0.0.0' }),
    Object.freeze({ brand: 'Google Chrome', version: TARGET_CHROME })
  ]);
  const uaDataToJson = maskNative(function toJSON() {
    return { brands: brands, mobile: true, platform: 'Android' };
  }, 'toJSON');
  const uaDataGetHighEntropy = maskNative(function getHighEntropyValues(hints) {
    const full = {
      architecture: 'arm',
      bitness: '64',
      brands: brands,
      formFactors: ['Mobile'],
      fullVersionList: fullVersionList,
      mobile: true,
      model: TARGET_MODEL,
      platform: 'Android',
      platformVersion: TARGET_ANDROID + '.0.0',
      uaFullVersion: TARGET_CHROME,
      wow64: false
    };
    const out = { brands: brands, mobile: true, platform: 'Android' };
    if (Array.isArray(hints)) {
      for (const h of hints) {
        if (Object.prototype.hasOwnProperty.call(full, h)) out[h] = full[h];
      }
    }
    return Promise.resolve(out);
  }, 'getHighEntropyValues');
  const uaDataObj = Object.freeze({
    brands: brands,
    mobile: true,
    platform: 'Android',
    toJSON: uaDataToJson,
    getHighEntropyValues: uaDataGetHighEntropy
  });
  defProp(Navigator.prototype, 'userAgentData', function() { return uaDataObj; });

  // 4. Consistent Screen & Viewport Metrics
  try {
    defProp(Screen.prototype, 'width', function() { return TARGET_W; });
    defProp(Screen.prototype, 'height', function() { return TARGET_H; });
    defProp(Screen.prototype, 'availWidth', function() { return TARGET_W; });
    defProp(Screen.prototype, 'availHeight', function() { return TARGET_H; });
    defProp(Screen.prototype, 'colorDepth', function() { return 24; });
    defProp(Screen.prototype, 'pixelDepth', function() { return 24; });
    defProp(window, 'devicePixelRatio', function() { return TARGET_DPR; });
    defProp(window, 'outerWidth', function() { return TARGET_W; });
    defProp(window, 'outerHeight', function() { return TARGET_H; });
  } catch (_) {}

  // 5. WebGL Vendor & Renderer Spoofing (masked as native)
  try {
    const hookWebGL = (proto) => {
      if (!proto) return;
      const origGetParam = proto.getParameter;
      const origGetExt = proto.getExtension;
      proto.getParameter = maskNative(function getParameter(param) {
        if (param === 37445) return GPU_VENDOR;
        if (param === 37446) return GPU_RENDERER;
        return origGetParam.apply(this, arguments);
      }, 'getParameter');
      proto.getExtension = maskNative(function getExtension(name) {
        if (name === 'WEBGL_debug_renderer_info') {
          return { UNMASKED_VENDOR_WEBGL: 37445, UNMASKED_RENDERER_WEBGL: 37446 };
        }
        return origGetExt.apply(this, arguments);
      }, 'getExtension');
    };
    if (typeof WebGLRenderingContext !== 'undefined') hookWebGL(WebGLRenderingContext.prototype);
    if (typeof WebGL2RenderingContext !== 'undefined') hookWebGL(WebGL2RenderingContext.prototype);
  } catch (_) {}

  // 6. WebRTC Leak Protection
  try {
    const noop = maskNative(function() {}, '');
    const BlockedRTC = maskNative(function RTCPeerConnection() {
      return {
        createOffer: maskNative(() => Promise.reject(new DOMException('Disabled', 'NotAllowedError')), 'createOffer'),
        createAnswer: maskNative(() => Promise.reject(new DOMException('Disabled', 'NotAllowedError')), 'createAnswer'),
        setLocalDescription: maskNative(() => Promise.resolve(), 'setLocalDescription'),
        setRemoteDescription: maskNative(() => Promise.resolve(), 'setRemoteDescription'),
        addIceCandidate: maskNative(() => Promise.resolve(), 'addIceCandidate'),
        getStats: maskNative(() => Promise.resolve(new Map()), 'getStats'),
        close: noop,
        addEventListener: noop,
        removeEventListener: noop
      };
    }, 'RTCPeerConnection');
    BlockedRTC.prototype = {};
    window.RTCPeerConnection = BlockedRTC;
    window.webkitRTCPeerConnection = BlockedRTC;
    window.mozRTCPeerConnection = BlockedRTC;
    if (navigator.mediaDevices) {
      navigator.mediaDevices.enumerateDevices = maskNative(() => Promise.resolve([]), 'enumerateDevices');
      navigator.mediaDevices.getUserMedia = maskNative(() => Promise.reject(new DOMException('Denied', 'NotAllowedError')), 'getUserMedia');
    }
  } catch (_) {}

  // 7. Full Timezone, Intl, and Date.prototype.toString Alignment
  try {
    const OrigDTF = Intl.DateTimeFormat;
    const WrappedDTF = maskNative(function DateTimeFormat(locale, options) {
      const opts = options ? Object.assign({}, options) : {};
      if (!opts.timeZone) opts.timeZone = TARGET_TZ;
      const effLocale = (locale === undefined || locale === null) ? TARGET_LOCALE : locale;
      try {
        return new OrigDTF(effLocale, opts);
      } catch (_) {
        return new OrigDTF(locale, opts);
      }
    }, 'DateTimeFormat');
    WrappedDTF.prototype = OrigDTF.prototype;
    WrappedDTF.supportedLocalesOf = maskNative(OrigDTF.supportedLocalesOf.bind(OrigDTF), 'supportedLocalesOf');
    Intl.DateTimeFormat = WrappedDTF;

    const DAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
    const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    const pad2 = (n) => (n < 10 ? '0' + n : '' + n);
    const pad4 = (n) => String(n).padStart(4, '0');
    const toShiftedParts = (d) => {
      const t = d.getTime();
      if (isNaN(t)) return null;
      const s = new Date(t - TARGET_OFFSET * 60000);
      return {
        day: DAYS[s.getUTCDay()],
        mon: MONTHS[s.getUTCMonth()],
        date: pad2(s.getUTCDate()),
        year: pad4(s.getUTCFullYear()),
        hh: pad2(s.getUTCHours()),
        mm: pad2(s.getUTCMinutes()),
        ss: pad2(s.getUTCSeconds())
      };
    };

    Date.prototype.getTimezoneOffset = maskNative(function getTimezoneOffset() {
      return TARGET_OFFSET;
    }, 'getTimezoneOffset');
    Date.prototype.toDateString = maskNative(function toDateString() {
      const p = toShiftedParts(this);
      return p ? (p.day + ' ' + p.mon + ' ' + p.date + ' ' + p.year) : 'Invalid Date';
    }, 'toDateString');
    Date.prototype.toTimeString = maskNative(function toTimeString() {
      const p = toShiftedParts(this);
      return p ? (p.hh + ':' + p.mm + ':' + p.ss + ' ' + TARGET_GMT_LABEL) : 'Invalid Date';
    }, 'toTimeString');
    Date.prototype.toString = maskNative(function toString() {
      const p = toShiftedParts(this);
      return p ? (p.day + ' ' + p.mon + ' ' + p.date + ' ' + p.year + ' ' + p.hh + ':' + p.mm + ':' + p.ss + ' ' + TARGET_GMT_LABEL) : 'Invalid Date';
    }, 'toString');
  } catch (_) {}

  // 8. Deterministic Per-Session Canvas & Audio Micro-Noise (masked as native)
  try {
    const delta = ((SEED % 5) - 2) || 1;
    const origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
    CanvasRenderingContext2D.prototype.getImageData = maskNative(function getImageData(x, y, w, h) {
      const img = origGetImageData.apply(this, arguments);
      if (img && img.data && img.data.length >= 16) {
        const idx = (SEED % Math.max(1, (img.data.length / 4) | 0)) * 4;
        img.data[idx] = (img.data[idx] + delta + 256) % 256;
      }
      return img;
    }, 'getImageData');

    const origToDataURL = HTMLCanvasElement.prototype.toDataURL;
    HTMLCanvasElement.prototype.toDataURL = maskNative(function toDataURL() {
      try {
        const ctx = this.getContext && this.getContext('2d');
        if (ctx && this.width > 4 && this.height > 4) {
          const px = origGetImageData.call(ctx, 0, 0, 1, 1);
          px.data[0] = (px.data[0] + delta + 256) % 256;
          ctx.putImageData(px, 0, 0);
        }
      } catch (_) {}
      return origToDataURL.apply(this, arguments);
    }, 'toDataURL');
  } catch (_) {}

  try {
    if (typeof AudioBuffer !== 'undefined') {
      const NOISE_SYM = Symbol('n');
      const origGetChannelData = AudioBuffer.prototype.getChannelData;
      const eps = ((SEED % 7) + 1) * 1e-7;
      AudioBuffer.prototype.getChannelData = maskNative(function getChannelData() {
        const arr = origGetChannelData.apply(this, arguments);
        if (arr && arr.length > 10 && !arr[NOISE_SYM]) {
          arr[0] = arr[0] + eps;
          try { Object.defineProperty(arr, NOISE_SYM, { value: true, enumerable: false }); } catch (_) {}
        }
        return arr;
      }, 'getChannelData');
    }
  } catch (_) {}

  // 9. Realistic Mobile Connection & Battery (masked as native)
  try {
    const noopEvt = maskNative(function() {}, '');
    const connObj = {
      effectiveType: '4g',
      rtt: 50 + (SEED % 45),
      downlink: Number((8.5 + (SEED % 12) * 0.7).toFixed(1)),
      saveData: false,
      addEventListener: noopEvt,
      removeEventListener: noopEvt
    };
    defProp(Navigator.prototype, 'connection', function() { return connObj; });
    const level = Number((0.42 + ((SEED % 48) / 100)).toFixed(2));
    Navigator.prototype.getBattery = maskNative(function getBattery() {
      return Promise.resolve({
        charging: (SEED % 3) === 0,
        chargingTime: Infinity,
        dischargingTime: 14400 + (SEED % 7200),
        level: level,
        addEventListener: noopEvt,
        removeEventListener: noopEvt
      });
    }, 'getBattery');
  } catch (_) {}
})();
""".trimIndent()
    }
}
