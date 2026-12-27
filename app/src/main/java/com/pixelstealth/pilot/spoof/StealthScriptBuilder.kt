package com.pixelstealth.pilot.spoof

import org.json.JSONObject
import java.util.TimeZone

/**
 * Generates pre-document stealth JavaScript injected via WebViewCompat.addDocumentStartJavaScript()
 * BEFORE any website script executes.
 */
object StealthScriptBuilder {

    fun build(
        profile: SpoofDeviceProfile,
        sessionId: String,
        timezone: String,
        locale: String
    ): String {
        val safeTz = timezone.ifBlank { "America/New_York" }
        val tzOffsetMin = computeJsTimezoneOffsetMinutes(safeTz)
        val langPrimary = locale.ifBlank { "en-US" }
        val langBase = langPrimary.substringBefore('-')
        val seed = (sessionId.hashCode() and 0x7FFFFFFF).coerceAtLeast(17)
        val q = { s: String -> JSONObject.quote(s) }

        return """
(function() {
  if (window.__pspStealthInstalled) return;
  window.__pspStealthInstalled = true;

  const SEED = $seed;
  const TARGET_UA = ${q(profile.userAgent)};
  const TARGET_MODEL = ${q(profile.model)};
  const TARGET_ANDROID = ${q(profile.androidVersion)};
  const TARGET_CHROME = ${q(profile.chromeVersion)};
  const TARGET_MAJOR = ${q(profile.chromeMajor)};
  const TARGET_TZ = ${q(safeTz)};
  const TARGET_OFFSET = $tzOffsetMin;
  const TARGET_LOCALE = ${q(langPrimary)};
  const TARGET_LANGS = Object.freeze([${q(langPrimary)}, ${q(langBase)}]);
  const TARGET_CORES = ${profile.cpuCores};
  const TARGET_MEM = ${profile.memoryGb};
  const TARGET_W = ${profile.screenWidth};
  const TARGET_H = ${profile.screenHeight};
  const TARGET_DPR = ${profile.dpr};
  const GPU_VENDOR = ${q(profile.gpuVendor)};
  const GPU_RENDERER = ${q(profile.gpuRenderer)};

  const defProp = (obj, key, getter) => {
    try {
      Object.defineProperty(obj, key, { get: getter, configurable: true });
    } catch (_) {}
  };

  // 1. Hide WebDriver & Automation markers
  defProp(Navigator.prototype, 'webdriver', () => false);
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Array; } catch (_) {}
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Promise; } catch (_) {}
  try { delete window.cdc_adoQpoasnfa76pfcZLmcfl_Symbol; } catch (_) {}

  // 2. Navigator core properties & Client Hints (navigator.userAgentData)
  defProp(Navigator.prototype, 'userAgent', () => TARGET_UA);
  defProp(Navigator.prototype, 'appVersion', () => TARGET_UA.replace(/^Mozilla\//, ''));
  defProp(Navigator.prototype, 'platform', () => 'Linux armv81');
  defProp(Navigator.prototype, 'vendor', () => 'Google Inc.');
  defProp(Navigator.prototype, 'hardwareConcurrency', () => TARGET_CORES);
  defProp(Navigator.prototype, 'deviceMemory', () => TARGET_MEM);
  defProp(Navigator.prototype, 'maxTouchPoints', () => 5);
  defProp(Navigator.prototype, 'language', () => TARGET_LOCALE);
  defProp(Navigator.prototype, 'languages', () => TARGET_LANGS);
  defProp(Navigator.prototype, 'doNotTrack', () => null);
  defProp(Navigator.prototype, 'pdfViewerEnabled', () => false);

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
  const uaDataObj = Object.freeze({
    brands: brands,
    mobile: true,
    platform: 'Android',
    toJSON: function() { return { brands: brands, mobile: true, platform: 'Android' }; },
    getHighEntropyValues: function(hints) {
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
    }
  });
  defProp(Navigator.prototype, 'userAgentData', () => uaDataObj);

  // 3. Consistent Screen & Viewport Metrics
  try {
    defProp(Screen.prototype, 'width', () => TARGET_W);
    defProp(Screen.prototype, 'height', () => TARGET_H);
    defProp(Screen.prototype, 'availWidth', () => TARGET_W);
    defProp(Screen.prototype, 'availHeight', () => TARGET_H);
    defProp(Screen.prototype, 'colorDepth', () => 24);
    defProp(Screen.prototype, 'pixelDepth', () => 24);
    defProp(window, 'devicePixelRatio', () => TARGET_DPR);
    defProp(window, 'outerWidth', () => TARGET_W);
    defProp(window, 'outerHeight', () => TARGET_H);
  } catch (_) {}

  // 4. WebGL Vendor & Renderer Spoofing
  try {
    const hookWebGL = (proto) => {
      if (!proto) return;
      const origGetParam = proto.getParameter;
      const origGetExt = proto.getExtension;
      proto.getParameter = function(param) {
        if (param === 37445) return GPU_VENDOR;
        if (param === 37446) return GPU_RENDERER;
        return origGetParam.apply(this, arguments);
      };
      proto.getExtension = function(name) {
        if (name === 'WEBGL_debug_renderer_info') {
          return { UNMASKED_VENDOR_WEBGL: 37445, UNMASKED_RENDERER_WEBGL: 37446 };
        }
        return origGetExt.apply(this, arguments);
      };
    };
    if (typeof WebGLRenderingContext !== 'undefined') hookWebGL(WebGLRenderingContext.prototype);
    if (typeof WebGL2RenderingContext !== 'undefined') hookWebGL(WebGL2RenderingContext.prototype);
  } catch (_) {}

  // 5. WebRTC Leak Protection
  try {
    const noop = function() {};
    const BlockedRTC = function() {
      return {
        createOffer: () => Promise.reject(new DOMException('Disabled', 'NotAllowedError')),
        createAnswer: () => Promise.reject(new DOMException('Disabled', 'NotAllowedError')),
        setLocalDescription: () => Promise.resolve(),
        setRemoteDescription: () => Promise.resolve(),
        addIceCandidate: () => Promise.resolve(),
        getStats: () => Promise.resolve(new Map()),
        close: noop,
        addEventListener: noop,
        removeEventListener: noop
      };
    };
    BlockedRTC.prototype = {};
    window.RTCPeerConnection = BlockedRTC;
    window.webkitRTCPeerConnection = BlockedRTC;
    window.mozRTCPeerConnection = BlockedRTC;
    if (navigator.mediaDevices) {
      navigator.mediaDevices.enumerateDevices = () => Promise.resolve([]);
      navigator.mediaDevices.getUserMedia = () => Promise.reject(new DOMException('Denied', 'NotAllowedError'));
    }
  } catch (_) {}

  // 6. Timezone & Intl Alignment to US/CA Proxy Exit
  try {
    const OrigDTF = Intl.DateTimeFormat;
    const WrappedDTF = function(locale, options) {
      const opts = options ? Object.assign({}, options) : {};
      if (!opts.timeZone) opts.timeZone = TARGET_TZ;
      const effLocale = (locale === undefined || locale === null) ? TARGET_LOCALE : locale;
      try {
        return new OrigDTF(effLocale, opts);
      } catch (_) {
        return new OrigDTF(locale, opts);
      }
    };
    WrappedDTF.prototype = OrigDTF.prototype;
    WrappedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
    Intl.DateTimeFormat = WrappedDTF;

    Date.prototype.getTimezoneOffset = function() {
      return TARGET_OFFSET;
    };
  } catch (_) {}

  // 7. Deterministic Per-Session Canvas & Audio Micro-Noise
  try {
    const delta = ((SEED % 5) - 2) || 1;
    const origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
    CanvasRenderingContext2D.prototype.getImageData = function(x, y, w, h) {
      const img = origGetImageData.apply(this, arguments);
      if (img && img.data && img.data.length >= 16) {
        const idx = (SEED % Math.max(1, (img.data.length / 4) | 0)) * 4;
        img.data[idx] = (img.data[idx] + delta + 256) % 256;
      }
      return img;
    };
    const origToDataURL = HTMLCanvasElement.prototype.toDataURL;
    HTMLCanvasElement.prototype.toDataURL = function() {
      try {
        const ctx = this.getContext && this.getContext('2d');
        if (ctx && this.width > 4 && this.height > 4) {
          const px = origGetImageData.call(ctx, 0, 0, 1, 1);
          px.data[0] = (px.data[0] + delta + 256) % 256;
          ctx.putImageData(px, 0, 0);
        }
      } catch (_) {}
      return origToDataURL.apply(this, arguments);
    };
  } catch (_) {}

  try {
    if (typeof AudioBuffer !== 'undefined') {
      const origGetChannelData = AudioBuffer.prototype.getChannelData;
      const eps = ((SEED % 7) + 1) * 1e-7;
      AudioBuffer.prototype.getChannelData = function() {
        const arr = origGetChannelData.apply(this, arguments);
        if (arr && arr.length > 10 && !arr.__pspNoised) {
          arr[0] = arr[0] + eps;
          try { Object.defineProperty(arr, '__pspNoised', { value: true }); } catch (_) {}
        }
        return arr;
      };
    }
  } catch (_) {}

  // 8. Realistic Mobile Connection & Battery
  try {
    const connObj = {
      effectiveType: '4g',
      rtt: 50 + (SEED % 45),
      downlink: Number((8.5 + (SEED % 12) * 0.7).toFixed(1)),
      saveData: false,
      addEventListener: function() {},
      removeEventListener: function() {}
    };
    defProp(Navigator.prototype, 'connection', () => connObj);
    const level = Number((0.42 + ((SEED % 48) / 100)).toFixed(2));
    Navigator.prototype.getBattery = function() {
      return Promise.resolve({
        charging: (SEED % 3) === 0,
        chargingTime: Infinity,
        dischargingTime: 14400 + (SEED % 7200),
        level: level,
        addEventListener: function() {},
        removeEventListener: function() {}
      });
    };
  } catch (_) {}
})();
""".trimIndent()
    }

    private fun computeJsTimezoneOffsetMinutes(tzId: String): Int {
        val tz = TimeZone.getTimeZone(tzId)
        val rawOffsetMs = tz.getOffset(System.currentTimeMillis())
        return -(rawOffsetMs / 60_000)
    }
}
