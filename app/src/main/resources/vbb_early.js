// Early-stage WebView shim (injected on onPageStarted, readable ES2022, zero build step).
(() => {
  'use strict';

  const host = window.location?.hostname?.toLowerCase() ?? '';
  if (!host || host === '127.0.0.1' || host === 'localhost' || host === '::1' || host === '[::1]') return;
  if (window.__VBB_EARLY__) return;
  window.__VBB_EARLY__ = true;

  const MIN_BW = 1_500_000;
  const MIN_H = 720;
  const isVideoDomain = host.includes('bilibili.com') || host.includes('youtube.com');
  const mode = window.__VBB_WEBRTC_MODE__ ?? 'video_domains';

  // 1. WebRTC control (strict / video_domains / allow).
  if (mode === 'strict' || (mode === 'video_domains' && isVideoDomain)) {
    try {
      const blocked = function () {
        if (typeof DOMException === 'function') throw new DOMException('WebRTC disabled by policy', 'NotAllowedError');
        const err = new Error('WebRTC disabled by policy');
        err.name = 'NotAllowedError';
        throw err;
      };
      for (const prop of ['RTCPeerConnection', 'webkitRTCPeerConnection', 'mozRTCPeerConnection', 'RTCDataChannel']) {
        try {
          Object.defineProperty(window, prop, { value: blocked, writable: false, configurable: false });
        } catch {}
      }
    } catch {}
  }

  // 2. Keep visibilityState visible on video domains to avoid PiP/background ABR drops.
  if (isVideoDomain) {
    try {
      Object.defineProperty(document, 'visibilityState', { get: () => 'visible', configurable: true });
      Object.defineProperty(document, 'hidden', { get: () => false, configurable: true });
    } catch {}
  }

  // 3. Strip sub-720p variants from HLS (.m3u8) & DASH (.mpd) manifests when >=720p tracks exist.
  const filterHls = (text) => {
    if (!text || !text.includes('#EXT-X-STREAM-INF')) return text;
    const lines = text.split(/\r?\n/);
    const header = [];
    const variants = [];
    for (let i = 0; i < lines.length; i++) {
      const ln = lines[i];
      if (ln.startsWith('#EXT-X-STREAM-INF:') && i + 1 < lines.length) {
        const bw = parseInt(ln.match(/BANDWIDTH=(\d+)/i)?.[1] ?? '0', 10);
        const h = parseInt(ln.match(/RESOLUTION=\d+x(\d+)/i)?.[1] ?? '0', 10);
        variants.push({ inf: ln, uri: lines[i + 1], high: bw >= MIN_BW || h >= MIN_H });
        i++;
      } else {
        header.push(ln);
      }
    }
    const kept = variants.filter((v) => v.high);
    if (kept.length === 0 || kept.length === variants.length) return text;
    return [...header, ...kept.flatMap((v) => [v.inf, v.uri])].join('\n');
  };

  const filterDash = (text) => {
    if (!text || !text.includes('<Representation')) return text;
    return text.replace(/<AdaptationSet\b[^>]*>[\s\S]*?<\/AdaptationSet>/gi, (block) => {
      if (!/video/i.test(block)) return block;
      const reps = block.match(/<Representation\b[^>]*?(?:\/>|>[\s\S]*?<\/Representation>)/gi);
      if (!reps || reps.length <= 1) return block;
      const high = reps.filter((r) => {
        const bw = parseInt(r.match(/\bbandwidth=["'](\d+)["']/i)?.[1] ?? '0', 10);
        const h = parseInt(r.match(/\bheight=["'](\d+)["']/i)?.[1] ?? '0', 10);
        return bw >= MIN_BW || h >= MIN_H;
      });
      if (high.length === 0 || high.length === reps.length) return block;
      let out = block;
      for (const r of reps) if (!high.includes(r)) out = out.replace(r, '');
      return out;
    });
  };

  try {
    if (typeof window.fetch === 'function' && typeof Response === 'function') {
      const origFetch = window.fetch.bind(window);
      window.fetch = function (input, init) {
        const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input?.url ?? '';
        const isHls = /\.m3u8(\?|$)/i.test(url);
        const isDash = /\.mpd(\?|$)/i.test(url);
        if ((!isHls && !isDash) || /(127\.0\.0\.1|localhost)/i.test(url)) return origFetch(input, init);
        return origFetch(input, init).then((resp) => {
          if (!resp || !resp.ok) return resp;
          return resp.clone().text().then((body) => {
            const rewritten = isHls ? filterHls(body) : filterDash(body);
            return rewritten === body
              ? resp
              : new Response(rewritten, { status: resp.status, statusText: resp.statusText, headers: resp.headers });
          }).catch(() => resp);
        });
      };
    }
  } catch {}

  // 4. Drop tracker sendBeacon calls.
  try {
    if (navigator && typeof navigator.sendBeacon === 'function') {
      const origBeacon = navigator.sendBeacon.bind(navigator);
      const trackerRe = /(doubleclick\.net|google-analytics\.com|googletagmanager\.com|data\.bilibili\.com|cm\.bilibili\.com|hm\.baidu\.com|cnzz\.com|umeng\.com|sentry\.io)/i;
      navigator.sendBeacon = (u, d) => (trackerRe.test(String(u)) ? true : origBeacon(u, d));
    }
  } catch {}

  // 5. High-throughput NetworkInformation + smooth MediaCapabilities.
  try {
    const conn = {
      effectiveType: '4g', type: 'wifi', downlink: 100, downlinkMax: 1000, rtt: 20, saveData: false,
      onchange: null, addEventListener: () => {}, removeEventListener: () => {}, dispatchEvent: () => true,
    };
    Object.defineProperty(navigator, 'connection', { get: () => conn, configurable: true });
  } catch {}

  try {
    if (navigator.mediaCapabilities?.decodingInfo) {
      const orig = navigator.mediaCapabilities.decodingInfo.bind(navigator.mediaCapabilities);
      navigator.mediaCapabilities.decodingInfo = (cfg) =>
        orig(cfg).then((info) => (info?.supported ? { ...info, supported: true, smooth: true, powerEfficient: true } : info));
    }
  } catch {}

  // 6. Official CDN preconnect hints.
  try {
    const head = document.head || document.documentElement;
    if (head) {
      const origins = host.includes('youtube.com')
        ? ['https://i.ytimg.com', 'https://yt3.ggpht.com', 'https://www.gstatic.com']
        : host.includes('bilibili.com')
          ? ['https://api.bilibili.com', 'https://i0.hdslb.com', 'https://upos-sz-mirrorcos.bilivideo.com']
          : [];
      for (const href of origins) {
        const pc = document.createElement('link');
        pc.rel = 'preconnect';
        pc.href = href;
        pc.crossOrigin = 'anonymous';
        head.appendChild(pc);
      }
    }
  } catch {}
})();
