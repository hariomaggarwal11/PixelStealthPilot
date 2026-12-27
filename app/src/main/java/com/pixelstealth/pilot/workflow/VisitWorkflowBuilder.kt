package com.pixelstealth.pilot.workflow

/**
 * Generates randomized human-like visit workflows per tab:
 * - AUTO_6_PERSONA: Each tab picks 1 of 6 distinct browsing personas
 *   with automatic fallback to AutoPilot's safe CTA detector on any site.
 * - AUTOPILOT_SMART_CTA: Safe-browse warm-up + CTA scoring (strictly excludes ad decoys).
 * - CUSTOM_JS: Runs user-provided JS inside each isolated tab.
 */
object VisitWorkflowBuilder {

    fun buildScript(
        workflowMode: String,
        customJs: String,
        clickChance: Float,
        dwellMinSec: Int,
        dwellMaxSec: Int
    ): String {
        if (workflowMode == "CUSTOM_JS" && customJs.isNotBlank()) {
            return "(function(){\n$customJs\n})();"
        }

        val safeChance = clickChance.coerceIn(0.0f, 1.0f)
        val dMinMs = (dwellMinSec.coerceIn(5, 120)) * 1000
        val dMaxMs = (dwellMaxSec.coerceIn(dwellMinSec.coerceIn(5, 120), 180)) * 1000
        val modeFlag = if (workflowMode == "AUTOPILOT_SMART_CTA") "smart_cta" else "six_persona"

        return """
(function() {
  if (window.__pspFlowState === 'running') {
    return 'active:' + (window.__pspFlowProfile || 'flow');
  }

  const rand = (min, max) => Math.floor(Math.random() * (max - min + 1)) + min;
  const pick = (arr) => (arr.length ? arr[Math.floor(Math.random() * arr.length)] : null);

  const isAdOrUnsafe = (el) => {
    try {
      if (el.closest('ins.adsbygoogle, [data-ad], [data-ad-slot], .adsbygoogle, [id*="adsterra" i], [class*="adsterra" i], [id*="propeller" i]')) return true;
      const sig = [
        el.getAttribute('href') || '',
        el.id || '',
        typeof el.className === 'string' ? el.className : '',
        el.getAttribute('data-url') || ''
      ].join(' ').toLowerCase();
      if (/adsterra|doubleclick|googlesyndication|propellerads|popads|popcash|monetag|highperformanceformat/.test(sig)) return true;
      const txt = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').toLowerCase();
      if (/\b(log\s*out|sign\s*out|delete\s*account|unsubscribe|checkout|pay\s*now)\b/.test(txt)) return true;
    } catch (_) {}
    return false;
  };

  const isVis = (el) => {
    if (!el || isAdOrUnsafe(el)) return false;
    const s = getComputedStyle(el);
    if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
    const r = el.getBoundingClientRect();
    return r.width > 12 && r.height > 12;
  };

  const qVis = (sel) => {
    try { return Array.from(document.querySelectorAll(sel)).filter(isVis); } catch (_) { return []; }
  };

  const smoothScrollTo = (targetY, done) => {
    const maxY = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    const goal = Math.max(0, Math.min(maxY, Math.round(targetY)));
    const start = window.scrollY || document.documentElement.scrollTop || 0;
    const steps = rand(6, 13);
    let i = 0;
    const tick = () => {
      i++;
      const p = i / steps;
      const ease = p * (2 - p);
      window.scrollTo(0, Math.round(start + (goal - start) * ease));
      if (i < steps) setTimeout(tick, rand(35, 80));
      else if (done) done();
    };
    tick();
  };

  const humanClick = (el, cb) => {
    if (!el || !isVis(el)) { if (cb) cb(); return; }
    el.scrollIntoView({ behavior: 'auto', block: 'center', inline: 'center' });
    setTimeout(() => {
      const r = el.getBoundingClientRect();
      const cx = Math.round(r.left + r.width * (0.25 + Math.random() * 0.5));
      const cy = Math.round(r.top + r.height * (0.25 + Math.random() * 0.5));
      ['pointerover', 'mouseover', 'pointerdown', 'mousedown', 'pointerup', 'mouseup'].forEach((ev) => {
        try { el.dispatchEvent(new MouseEvent(ev, { bubbles: true, cancelable: true, clientX: cx, clientY: cy })); } catch (_) {}
      });
      try { el.click(); } catch (_) {}
      if (cb) cb();
    }, rand(280, 780));
  };

  const wait = (minMs, maxMs) => (next) => setTimeout(next, rand(minMs, maxMs));
  const scrollPct = (minP, maxP) => (next) => {
    const maxY = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    smoothScrollTo(maxY * (rand(minP, maxP) / 100), next);
  };

  const findGenericCtas = () => {
    const explicit = qVis('.js-ap-target, [data-ap-cta], [data-ap-download]');
    if (explicit.length) return explicit;
    return qVis('main a[href], article a[href], section a[href], button[data-url]').filter((el) => {
      const href = (el.getAttribute('href') || el.getAttribute('data-url') || '').trim();
      return href && href !== '#' && !href.startsWith('javascript:') && !href.startsWith('mailto:');
    });
  };

  const clickBalancedTarget = (sel) => (next) => {
    let pool = sel ? qVis(sel) : [];
    if (!pool.length) pool = findGenericCtas();
    if (!pool.length) { next(); return; }
    const hosts = [...new Set(pool.map((el) => {
      try { return new URL(el.getAttribute('data-url') || el.href || '', location.href).hostname; } catch (_) { return ''; }
    }).filter(Boolean))];
    if (hosts.length > 1) {
      const chosenHost = pick(hosts);
      const hostPool = pool.filter((el) => (el.getAttribute('data-url') || el.href || '').includes(chosenHost));
      if (hostPool.length) pool = hostPool;
    }
    humanClick(pick(pool), next);
  };

  const clickWarmup = () => (next) => {
    const tabs = qVis('button[data-ap-tab][aria-selected="false"], [data-ap-faq], .js-expand[aria-expanded="false"], [role="tab"][aria-selected="false"]');
    humanClick(pick(tabs), next);
  };

  const clickPreview = () => (next) => {
    const previews = qVis('li article div[role="presentation"], summary');
    humanClick(pick(previews), next);
  };

  const clickBrowseCtrl = () => (next) => {
    const ctrls = qVis('button[data-ap-browse="true"]:not([data-ap-tab])');
    humanClick(pick(ctrls), next);
  };

  const runSteps = (steps, idx) => {
    if (idx >= steps.length) {
      window.__pspFlowState = 'done';
      return;
    }
    steps[idx](() => runSteps(steps, idx + 1));
  };

  const ctas = findGenericCtas();
  if (!ctas.length) {
    window.__pspFlowState = 'running';
    window.__pspFlowProfile = 'dest_dwell';
    runSteps([
      wait(1200, 3000),
      scrollPct(18, 65),
      wait($dMinMs, $dMaxMs),
      scrollPct(35, 85)
    ], 0);
    return 'dest_dwell';
  }

  const workflows = {
    quick_heart: [
      wait(1100, 2900),
      scrollPct(14, 52),
      wait(1400, 3600),
      clickBalancedTarget('button.js-ap-target[data-ap-zone^="heart_"]')
    ],
    filter_explorer: [
      wait(1000, 2400),
      scrollPct(5, 18),
      clickWarmup(),
      wait(1600, 3900),
      scrollPct(28, 72),
      wait(1800, 4200),
      clickBalancedTarget('a.js-ap-target[data-ap-zone^="card_"]')
    ],
    deep_reader: [
      wait(1400, 3200),
      scrollPct(24, 48),
      wait(1400, 2900),
      clickPreview(),
      wait(2000, 4500),
      scrollPct(52, 86),
      wait(1500, 3400),
      scrollPct(32, 58),
      wait(1200, 2600),
      clickBalancedTarget('.js-ap-target[data-ap-zone^="detail_"], a.js-ap-target[data-ap-zone^="card_"]')
    ],
    sort_and_browse: [
      wait(1100, 2600),
      clickBrowseCtrl(),
      wait(1500, 3400),
      scrollPct(38, 84),
      wait(1900, 4600),
      clickBalancedTarget('.js-ap-target[data-ap-zone^="card_"], .js-ap-target[data-ap-zone^="heart_"]')
    ],
    top_cta_visitor: [
      wait(1600, 4000),
      scrollPct(6, 24),
      wait(1200, 2800),
      clickBalancedTarget('[data-ap-zone="hero_kit"], [data-ap-zone="filter_cast"], [data-ap-zone="filter_liked"]')
    ],
    multi_tab_curious: [
      wait(900, 2300),
      clickWarmup(),
      wait(1400, 3100),
      scrollPct(22, 62),
      wait(1600, 3600),
      clickWarmup(),
      wait(1300, 2800),
      scrollPct(36, 78),
      wait(1400, 3200),
      clickBalancedTarget('')
    ]
  };

  const chosenName = ('$modeFlag' === 'smart_cta')
    ? 'filter_explorer'
    : pick(Object.keys(workflows));
  const steps = workflows[chosenName].slice();

  if (Math.random() > $safeChance) {
    steps.pop();
    steps.push(scrollPct(12, 42), wait(2000, 4200));
  }

  window.__pspFlowState = 'running';
  window.__pspFlowProfile = chosenName;
  runSteps(steps, 0);
  return 'started:' + chosenName;
})();
""".trimIndent()
    }
}
