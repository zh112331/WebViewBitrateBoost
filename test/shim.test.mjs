import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const resDir = path.resolve(__dirname, '../app/src/main/resources');
const EARLY_JS = fs.readFileSync(path.join(resDir, 'vbb_early.js'), 'utf8');
const PAGE_JS = fs.readFileSync(path.join(resDir, 'vbb_page.js'), 'utf8');

class FakeResponse {
  constructor(body, opts = {}) {
    this._body = body;
    this.status = opts.status || 200;
    this.statusText = opts.statusText || 'OK';
    this.headers = opts.headers || {};
    this.ok = this.status >= 200 && this.status < 300;
  }
  clone() {
    return new FakeResponse(this._body, { status: this.status, statusText: this.statusText, headers: this.headers });
  }
  async text() {
    return this._body;
  }
}

const HLS_MIXED = [
  '#EXTM3U',
  '#EXT-X-STREAM-INF:BANDWIDTH=450000,RESOLUTION=640x360',
  '360p.m3u8',
  '#EXT-X-STREAM-INF:BANDWIDTH=3800000,RESOLUTION=1920x1080',
  '1080p.m3u8',
].join('\n');

const DASH_MIXED = `<MPD>
  <AdaptationSet mimeType="video/mp4">
    <Representation id="360" bandwidth="500000" height="360"><BaseURL>v360.m4s</BaseURL></Representation>
    <Representation id="1080" bandwidth="4200000" height="1080"><BaseURL>v1080.m4s</BaseURL></Representation>
  </AdaptationSet>
  <AdaptationSet mimeType="audio/mp4">
    <Representation id="a128" bandwidth="128000"><BaseURL>a128.m4s</BaseURL></Representation>
  </AdaptationSet>
</MPD>`;

function createSandbox(mode, hostname) {
  const headChildren = [];
  const beacons = [];
  const heroImg = { decoding: '', loading: '', fetchPriority: '', getBoundingClientRect: () => ({ top: 100 }) };
  const belowImg = { decoding: '', loading: '', fetchPriority: '', getBoundingClientRect: () => ({ top: 2000 }) };
  const video = { preload: 'metadata' };

  const sandbox = {
    Date, JSON, Object, Promise, Error, URL, Set,
    Response: FakeResponse,
    setTimeout: (fn) => fn(),
    HTMLScriptElement: { supports: (t) => t === 'speculationrules' },
    window: {
      __VBB_WEBRTC_MODE__: mode,
      innerHeight: 800,
      location: { hostname, origin: `https://${hostname}`, href: `https://${hostname}/watch` },
      RTCPeerConnection: function FakeRTC() { this.ok = true; },
      localStorage: { getItem: () => null, setItem: () => {} },
      addEventListener: () => {},
      fetch: async (url) => {
        if (String(url).includes('mixed.m3u8')) return new FakeResponse(HLS_MIXED);
        if (String(url).includes('stream.mpd')) return new FakeResponse(DASH_MIXED);
        return new FakeResponse('ok');
      },
    },
    navigator: {
      sendBeacon: (u) => { beacons.push(String(u)); return true; },
      mediaCapabilities: { decodingInfo: async () => ({ supported: true, smooth: false }) },
    },
    document: {
      head: { appendChild: (el) => headChildren.push(el) },
      documentElement: { appendChild: (el) => headChildren.push(el) },
      createElement: (tag) => ({ tag }),
      querySelectorAll: (sel) => {
        if (sel === 'video') return [video];
        if (sel === 'img') return [heroImg, belowImg];
        if (sel === 'script[src], link[href], img[src]') {
          return [{ src: 'https://cdn.static.example/a.js' }, { src: 'https://www.google-analytics.com/ga.js' }];
        }
        return [];
      },
      getElementById: () => null,
    },
  };
  sandbox.globalThis = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(EARLY_JS, sandbox);
  vm.runInContext(PAGE_JS, sandbox);
  return { sandbox, headChildren, beacons, heroImg, belowImg, video };
}

test('strict mode blocks WebRTC and strips sub-720p HLS/DASH tracks while keeping audio', async () => {
  const { sandbox, video } = createSandbox('strict', 'm.youtube.com');
  assert.throws(() => new sandbox.window.RTCPeerConnection(), /WebRTC disabled/);
  assert.equal(sandbox.document.visibilityState, 'visible');
  assert.equal(video.preload, 'auto');

  const hls = await (await sandbox.window.fetch('https://cdn.example/mixed.m3u8')).text();
  assert.ok(!hls.includes('360p.m3u8') && hls.includes('1080p.m3u8'));

  const dash = await (await sandbox.window.fetch('https://cdn.example/stream.mpd')).text();
  assert.ok(!dash.includes('v360.m4s') && dash.includes('v1080.m4s') && dash.includes('a128.m4s'));
});

test('video_domains allows WebRTC on Meet, sets viewport priority, and filters trackers', () => {
  const { sandbox, headChildren, beacons, heroImg, belowImg } = createSandbox('video_domains', 'meet.google.com');
  assert.equal(new sandbox.window.RTCPeerConnection().ok, true);
  assert.equal(heroImg.fetchPriority, 'high');
  assert.equal(belowImg.loading, 'lazy');
  assert.ok(headChildren.some((e) => e.rel === 'preconnect' && e.href === 'https://cdn.static.example'));
  assert.ok(!headChildren.some((e) => e.href === 'https://www.google-analytics.com'));

  sandbox.navigator.sendBeacon('https://data.bilibili.com/log');
  sandbox.navigator.sendBeacon('https://meet.google.com/ok');
  assert.deepEqual(beacons, ['https://meet.google.com/ok']);
});

test('127.0.0.1 loopback (BiliPureCDN BTR proxy) is untouched', () => {
  const { sandbox } = createSandbox('strict', '127.0.0.1');
  assert.equal(sandbox.window.__VBB_EARLY__, undefined);
  assert.equal(new sandbox.window.RTCPeerConnection().ok, true);
});
