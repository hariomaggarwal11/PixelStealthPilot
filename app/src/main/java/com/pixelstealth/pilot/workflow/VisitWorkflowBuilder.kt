package com.pixelstealth.pilot.workflow

import org.json.JSONObject
import java.security.SecureRandom

sealed class WorkflowStep {
    data class Wait(val minMs: Int, val maxMs: Int) : WorkflowStep()
    data class SwipeToPct(val minPct: Int, val maxPct: Int) : WorkflowStep()
    data class TapTarget(
        val selector: String,
        val balancedByHost: Boolean = false,
        val isPrimaryCta: Boolean = false
    ) : WorkflowStep()
}

data class PersonaPlan(
    val name: String,
    val steps: List<WorkflowStep>
)

object VisitWorkflowBuilder {
    private val rng = SecureRandom()

    private const val SHARED_DOM_HELPERS = """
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
  const findGenericCtas = () => {
    const explicit = qVis('.js-ap-target, [data-ap-cta], [data-ap-download]');
    if (explicit.length) return explicit;
    return qVis('main a[href], article a[href], section a[href], button[data-url]').filter((el) => {
      const href = (el.getAttribute('href') || el.getAttribute('data-url') || '').trim();
      return href && href !== '#' && !href.startsWith('javascript:') && !href.startsWith('mailto:');
    });
  };
"""

    fun buildPersonaPlan(workflowMode: String, clickChance: Float): PersonaPlan {
        val safeChance = clickChance.coerceIn(0.0f, 1.0f)
        val warmupSel = "button[data-ap-tab][aria-selected=\"false\"], [data-ap-faq], .js-expand[aria-expanded=\"false\"], [role=\"tab\"][aria-selected=\"false\"]"
        val previewSel = "li article div[role=\"presentation\"], summary"
        val browseCtrlSel = "button[data-ap-browse=\"true\"]:not([data-ap-tab])"

        val personas: List<Pair<String, List<WorkflowStep>>> = listOf(
            "quick_heart" to listOf(
                WorkflowStep.Wait(1100, 2700),
                WorkflowStep.SwipeToPct(14, 52),
                WorkflowStep.Wait(1300, 3200),
                WorkflowStep.TapTarget("button.js-ap-target[data-ap-zone^=\"heart_\"]", balancedByHost = true, isPrimaryCta = true)
            ),
            "filter_explorer" to listOf(
                WorkflowStep.Wait(1000, 2300),
                WorkflowStep.SwipeToPct(5, 20),
                WorkflowStep.TapTarget(warmupSel),
                WorkflowStep.Wait(1500, 3500),
                WorkflowStep.SwipeToPct(28, 72),
                WorkflowStep.Wait(1600, 3800),
                WorkflowStep.TapTarget("a.js-ap-target[data-ap-zone^=\"card_\"]", balancedByHost = true, isPrimaryCta = true)
            ),
            "deep_reader" to listOf(
                WorkflowStep.Wait(1300, 3000),
                WorkflowStep.SwipeToPct(24, 48),
                WorkflowStep.Wait(1300, 2700),
                WorkflowStep.TapTarget(previewSel),
                WorkflowStep.Wait(1800, 4100),
                WorkflowStep.SwipeToPct(52, 86),
                WorkflowStep.Wait(1400, 3100),
                WorkflowStep.SwipeToPct(30, 56),
                WorkflowStep.Wait(1100, 2400),
                WorkflowStep.TapTarget(".js-ap-target[data-ap-zone^=\"detail_\"], a.js-ap-target[data-ap-zone^=\"card_\"]", balancedByHost = true, isPrimaryCta = true)
            ),
            "sort_and_browse" to listOf(
                WorkflowStep.Wait(1100, 2500),
                WorkflowStep.TapTarget(browseCtrlSel),
                WorkflowStep.Wait(1400, 3200),
                WorkflowStep.SwipeToPct(38, 84),
                WorkflowStep.Wait(1700, 4200),
                WorkflowStep.TapTarget(".js-ap-target[data-ap-zone^=\"card_\"], .js-ap-target[data-ap-zone^=\"heart_\"]", balancedByHost = true, isPrimaryCta = true)
            ),
            "top_cta_visitor" to listOf(
                WorkflowStep.Wait(1400, 3500),
                WorkflowStep.SwipeToPct(6, 26),
                WorkflowStep.Wait(1100, 2500),
                WorkflowStep.TapTarget("[data-ap-zone=\"hero_kit\"], [data-ap-zone=\"filter_cast\"], [data-ap-zone=\"filter_liked\"]", balancedByHost = true, isPrimaryCta = true)
            ),
            "multi_tab_curious" to listOf(
                WorkflowStep.Wait(900, 2200),
                WorkflowStep.TapTarget(warmupSel),
                WorkflowStep.Wait(1300, 2900),
                WorkflowStep.SwipeToPct(22, 62),
                WorkflowStep.Wait(1500, 3300),
                WorkflowStep.TapTarget(warmupSel),
                WorkflowStep.Wait(1200, 2600),
                WorkflowStep.SwipeToPct(36, 78),
                WorkflowStep.Wait(1300, 2900),
                WorkflowStep.TapTarget("", balancedByHost = true, isPrimaryCta = true)
            )
        )

        val chosen = if (workflowMode == "AUTOPILOT_SMART_CTA") {
            personas[1]
        } else {
            personas[rng.nextInt(personas.size)]
        }

        val steps = chosen.second.toMutableList()
        if (rng.nextFloat() > safeChance && steps.isNotEmpty() && (steps.last() as? WorkflowStep.TapTarget)?.isPrimaryCta == true) {
            steps.removeAt(steps.lastIndex)
            steps.add(WorkflowStep.SwipeToPct(12, 44))
            steps.add(WorkflowStep.Wait(2000, 4200))
        }
        return PersonaPlan(chosen.first, steps)
    }

    fun buildInspectPageScript(): String = """
(function() {
  try {
$SHARED_DOM_HELPERS
    const ctas = findGenericCtas();
    const maxY = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
    return JSON.stringify({
      hasCtas: ctas.length > 0,
      ctaCount: ctas.length,
      vw: window.innerWidth || 412,
      vh: window.innerHeight || 915,
      scrollY: window.scrollY || document.documentElement.scrollTop || 0,
      maxY: maxY
    });
  } catch (e) {
    return JSON.stringify({ hasCtas: false, err: String(e) });
  }
})();
""".trimIndent()

    fun buildScrollStateScript(): String = """
(function() {
  const maxY = Math.max(0, document.documentElement.scrollHeight - window.innerHeight);
  return JSON.stringify({
    vw: window.innerWidth || 412,
    vh: window.innerHeight || 915,
    scrollY: window.scrollY || document.documentElement.scrollTop || 0,
    maxY: maxY
  });
})();
""".trimIndent()

    fun buildSelectTargetScript(selector: String, balancedByHost: Boolean, fallbackGeneric: Boolean): String {
        val qSel = JSONObject.quote(selector)
        return """
(function() {
  try {
$SHARED_DOM_HELPERS
    const pick = (arr) => (arr.length ? arr[Math.floor(Math.random() * arr.length)] : null);
    let pool = $qSel ? qVis($qSel) : [];
    if (!pool.length && $fallbackGeneric) pool = findGenericCtas();
    if (!pool.length) return JSON.stringify({ found: false });

    if ($balancedByHost) {
      const hosts = [...new Set(pool.map((el) => {
        try { return new URL(el.getAttribute('data-url') || el.href || '', location.href).hostname; } catch (_) { return ''; }
      }).filter(Boolean))];
      if (hosts.length > 1) {
        const chosenHost = pick(hosts);
        const hostPool = pool.filter((el) => (el.getAttribute('data-url') || el.href || '').includes(chosenHost));
        if (hostPool.length) pool = hostPool;
      }
    }

    const el = pick(pool);
    if (!el) return JSON.stringify({ found: false });
    const TK = Symbol.for('psp.v4.t');
    window[TK] = el;

    const r = el.getBoundingClientRect();
    const vw = window.innerWidth || 412;
    const vh = window.innerHeight || 915;
    const cx = r.left + r.width * (0.28 + Math.random() * 0.44);
    const cy = r.top + r.height * (0.28 + Math.random() * 0.44);
    const scrollY = window.scrollY || document.documentElement.scrollTop || 0;
    const maxY = Math.max(0, document.documentElement.scrollHeight - vh);
    const inView = cy >= vh * 0.12 && cy <= vh * 0.88 && cx >= 4 && cx <= vw - 4;
    return JSON.stringify({
      found: true,
      cx: cx,
      cy: cy,
      vw: vw,
      vh: vh,
      scrollY: scrollY,
      maxY: maxY,
      inView: inView,
      absTop: r.top + scrollY
    });
  } catch (e) {
    return JSON.stringify({ found: false, err: String(e) });
  }
})();
""".trimIndent()
    }

    fun buildArmAndMeasureSelectedScript(): String = """
(function() {
  try {
    const TK = Symbol.for('psp.v4.t');
    const VK = Symbol.for('psp.v4.v');
    const el = window[TK];
    if (!el || !el.isConnected) return JSON.stringify({ found: false });

    const vw = window.innerWidth || 412;
    const vh = window.innerHeight || 915;
    let r = el.getBoundingClientRect();
    if (r.width <= 2 || r.height <= 2) return JSON.stringify({ found: false });

    // If still outside comfortable viewport band after native swipe, center element before tapping
    const midY = r.top + r.height * 0.5;
    if (midY < vh * 0.14 || midY > vh * 0.86) {
      try { el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' }); } catch (_) {
        try { el.scrollIntoView(true); } catch (__) {}
      }
      r = el.getBoundingClientRect();
    }

    const cx = Math.max(8, Math.min(vw - 8, r.left + r.width * (0.30 + Math.random() * 0.40)));
    const cy = Math.max(8, Math.min(vh - 8, r.top + r.height * (0.30 + Math.random() * 0.40)));

    const rec = { touchTrusted: false, clickTrusted: false };
    window[VK] = rec;
    const hitTarget = (t) => {
      if (!t) return false;
      try { return t === el || el.contains(t) || (t.contains && t.contains(el)); } catch (_) { return false; }
    };
    const onTouch = (e) => { if (e && e.isTrusted && hitTarget(e.target)) rec.touchTrusted = true; };
    const onClick = (e) => { if (e && e.isTrusted && hitTarget(e.target)) rec.clickTrusted = true; };
    document.addEventListener('touchstart', onTouch, { capture: true, passive: true });
    document.addEventListener('click', onClick, { capture: true, passive: true });
    setTimeout(() => {
      document.removeEventListener('touchstart', onTouch, true);
      document.removeEventListener('click', onClick, true);
    }, 1800);

    return JSON.stringify({ found: true, cx: cx, cy: cy, vw: vw, vh: vh });
  } catch (e) {
    return JSON.stringify({ found: false, err: String(e) });
  }
})();
""".trimIndent()

    fun buildVerifyAndFallbackScript(): String = """
(function() {
  try {
    const TK = Symbol.for('psp.v4.t');
    const VK = Symbol.for('psp.v4.v');
    const rec = window[VK] || { touchTrusted: false, clickTrusted: false };
    let usedFallback = false;
    if (!rec.clickTrusted) {
      const el = window[TK];
      if (el && el.isConnected) {
        try { el.click(); usedFallback = true; } catch (_) {}
      }
    }
    return JSON.stringify({
      touchTrusted: !!rec.touchTrusted,
      clickTrusted: !!rec.clickTrusted,
      usedFallback: usedFallback
    });
  } catch (e) {
    return JSON.stringify({ touchTrusted: false, clickTrusted: false, usedFallback: false });
  }
})();
""".trimIndent()

    fun buildCustomScript(customJs: String): String = "(function(){\n$customJs\n})();"
}
