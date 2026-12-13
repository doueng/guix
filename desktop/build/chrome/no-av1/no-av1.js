// Sites pick AV1 whenever Chrome says it can decode it, and the M1 has no AV1
// decoder, so Chrome decodes it in software (dav1d) on the CPU. Answer "no"
// for AV1 everywhere a page asks, before its player loads, and the site serves
// VP9, HEVC or H.264, which the AVD decodes (T460, T478). The places a player
// asks: MediaSource.isTypeSupported (MSE streaming), canPlayType (plain
// <video>), mediaCapabilities.decodingInfo, WebCodecs' isConfigSupported, and
// requestMediaKeySystemAccess (DRM players such as Netflix list codecs there).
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

  const nav = globalThis.navigator;
  const caps = nav && nav.mediaCapabilities;
  if (caps && typeof caps.decodingInfo === 'function') {
    const decodingInfo = caps.decodingInfo.bind(caps);
    caps.decodingInfo = (config) =>
      isAv1(config && config.video && config.video.contentType)
        ? Promise.resolve({ supported: false, smooth: false, powerEfficient: false, configuration: config })
        : decodingInfo(config);
  }

  const decoder = globalThis.VideoDecoder;
  if (decoder && typeof decoder.isConfigSupported === 'function') {
    const isConfigSupported = decoder.isConfigSupported.bind(decoder);
    decoder.isConfigSupported = (config) =>
      isAv1(config && config.codec) ? Promise.resolve({ supported: false, config }) : isConfigSupported(config);
  }

  // A DRM config whose video capabilities were all AV1 is dropped whole;
  // when nothing is left the request fails as if no config were supported.
  if (nav && typeof nav.requestMediaKeySystemAccess === 'function') {
    const request = nav.requestMediaKeySystemAccess.bind(nav);
    nav.requestMediaKeySystemAccess = (keySystem, configs) => {
      if (!Array.isArray(configs)) return request(keySystem, configs);
      const kept = configs.flatMap((c) => {
        const video = c && c.videoCapabilities;
        if (!Array.isArray(video) || video.length === 0) return [c];
        const rest = video.filter((v) => !isAv1(v && v.contentType));
        return rest.length ? [{ ...c, videoCapabilities: rest }] : [];
      });
      return kept.length || !configs.length
        ? request(keySystem, kept)
        : Promise.reject(new DOMException('No supported configuration (AV1 refused)', 'NotSupportedError'));
    };
  }
})();
