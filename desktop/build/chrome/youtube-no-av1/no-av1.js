// YouTube picks AV1 whenever Chrome says it can decode it, and the M1 has no
// AV1 decoder, so Chrome decodes it in software (dav1d) on the CPU. Answer
// "no" for AV1 in the three places a page asks, before YouTube's player
// loads, and YouTube serves VP9 or H.264, which the AVD decodes (T460).
(() => {
  const isAv1 = (type) => typeof type === 'string' && /\bav0?1\b/i.test(type);

  for (const name of ['MediaSource', 'ManagedMediaSource', 'WebKitMediaSource']) {
    const ms = globalThis[name];
    if (!ms || typeof ms.isTypeSupported !== 'function') continue;
    const original = ms.isTypeSupported.bind(ms);
    ms.isTypeSupported = (type) => !isAv1(type) && original(type);
  }

  const media = globalThis.HTMLMediaElement && globalThis.HTMLMediaElement.prototype;
  if (media && typeof media.canPlayType === 'function') {
    const canPlayType = media.canPlayType;
    media.canPlayType = function (type) {
      return isAv1(type) ? '' : canPlayType.call(this, type);
    };
  }

  const caps = globalThis.navigator && globalThis.navigator.mediaCapabilities;
  if (caps && typeof caps.decodingInfo === 'function') {
    const decodingInfo = caps.decodingInfo.bind(caps);
    caps.decodingInfo = (config) =>
      isAv1(config && config.video && config.video.contentType)
        ? Promise.resolve({ supported: false, smooth: false, powerEfficient: false, configuration: config })
        : decodingInfo(config);
  }
})();
