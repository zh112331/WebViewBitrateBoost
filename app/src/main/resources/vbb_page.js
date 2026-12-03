// Page-complete WebView shim (injected on onPageFinished, readable ES2022, zero build step).
(() => {
  'use strict';

  const host = window.location?.hostname?.toLowerCase() ?? '';
  if (!host || host === '127.0.0.1' || host === 'localhost' || host === '::1' || host === '[::1]') return;
  if (window.__VBB_INJECTED__) return;
  window.__VBB_INJECTED__ = true;

  // 1. Dynamic CDN preconnect (top 3 non-tracker third-party origins).
  try {
    const head = document.head || document.documentElement;
    if (head && typeof document.querySelectorAll === 'function' && typeof URL === 'function') {
      const curOrigin = window.location?.origin ?? '';
      const skipRe = /(doubleclick\.net|google-analytics\.com|googletagmanager\.com|hm\.baidu\.com|cnzz\.com|umeng\.com|sentry\.io|127\.0\.0\.1|localhost)/i;
      const seen = new Set();
      for (const el of document.querySelectorAll('script[src], link[href], img[src]')) {
        if (seen.size >= 3) break;
        const raw = el.src || el.href;
        if (!raw || !raw.startsWith('http')) continue;
        try {
          const u = new URL(raw);
          if (u.origin && u.origin !== curOrigin && !seen.has(u.origin) && !skipRe.test(u.hostname)) {
            seen.add(u.origin);
            const lk = document.createElement('link');
            lk.rel = 'preconnect';
            lk.href = u.origin;
            lk.crossOrigin = 'anonymous';
            head.appendChild(lk);
          }
        } catch {}
      }
    }
  } catch {}

  // 2. HTML5 <video preload="auto"> nudge.
  try {
    for (const v of document.querySelectorAll?.('video') ?? []) {
      if (!v.preload || v.preload === 'none' || v.preload === 'metadata') v.preload = 'auto';
    }
  } catch {}

  // 3. YouTube Web quality preference nudge.
  if (host.includes('youtube.com')) {
    try {
      const now = Date.now();
      window.localStorage.setItem('yt-player-quality', JSON.stringify({ data: 'hd1080', expiration: now + 2_592_000_000, creation: now }));
    } catch {}
    const nudgeYt = () => {
      try {
        const p = document.getElementById('movie_player');
        if (!p?.getAvailableQualityLevels) return;
        const vid = p.getVideoData?.()?.video_id ?? window.location.href;
        if (window.__VBB_YT_LAST_VID__ === vid) return;
        const levels = p.getAvailableQualityLevels();
        if (levels?.[0] && levels[0] !== 'auto') {
          p.setPlaybackQualityRange?.(levels[0], levels[0]);
          p.setPlaybackQuality?.(levels[0]);
          window.__VBB_YT_LAST_VID__ = vid;
        }
      } catch {}
    };
    setTimeout(nudgeYt, 800);
    window.addEventListener('yt-navigate-finish', () => setTimeout(nudgeYt, 800));
  }

  // 4. Bilibili Web quality & codec preference nudge.
  if (host.includes('bilibili.com')) {
    try {
      if (!window.localStorage.getItem('bilibili_player_codec_prefer_type')) {
        window.localStorage.setItem('bilibili_player_codec_prefer_type', '1');
      }
      const raw = window.localStorage.getItem('bpx_player_profile');
      const pf = raw ? JSON.parse(raw) : {};
      pf.media = pf.media || {};
      if (!pf.media.quality || pf.media.quality < 80) pf.media.quality = 80;
      if (pf.media.autoplay === undefined) pf.media.autoplay = true;
      window.localStorage.setItem('bpx_player_profile', JSON.stringify(pf));
    } catch {}
  }

  // 5. Conservative Speculation Rules prefetch (fires only on pointerdown/touchstart).
  try {
    const sc = globalThis.HTMLScriptElement;
    if (sc?.supports?.('speculationrules')) {
      const s = document.createElement('script');
      s.type = 'speculationrules';
      s.textContent = JSON.stringify({
        prefetch: [{
          where: {
            and: [
              { href_matches: '/*' },
              { not: { href_matches: '/logout*' } },
              { not: { href_matches: '/login*' } },
              { not: { href_matches: '/auth*' } },
              { not: { href_matches: '/*.apk' } },
              { not: { href_matches: '/*.zip' } },
            ],
          },
          eagerness: 'conservative',
        }],
      });
      (document.head || document.documentElement).appendChild(s);
    }
  } catch {}

  // 6. Viewport-aware image & iframe priority.
  try {
    const vh = window.innerHeight || 800;
    for (const img of document.querySelectorAll?.('img') ?? []) {
      if (!img.decoding) img.decoding = 'async';
      if (typeof img.getBoundingClientRect === 'function') {
        const top = img.getBoundingClientRect().top;
        if (top > vh * 1.5) {
          if (!img.loading) img.loading = 'lazy';
          if (!img.fetchPriority) img.fetchPriority = 'low';
        } else if (top >= 0 && top < vh) {
          if (!img.fetchPriority) img.fetchPriority = 'high';
        }
      }
    }
    for (const fr of document.querySelectorAll?.('iframe') ?? []) {
      if (typeof fr.getBoundingClientRect === 'function' && fr.getBoundingClientRect().top > vh * 1.5 && !fr.loading) {
        fr.loading = 'lazy';
      }
    }
  } catch {}
})();
