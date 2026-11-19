const { withAndroidManifest } = require('expo/config-plugins');

/**
 * `android:screenOrientation="portrait"` 를 보면 Play 가
 * `android.hardware.screen.portrait` 를 **필수 기능**으로 유추한다.
 * 그러면 그 기능이 없는 기기에 설치가 막히고, 검토 제출 자체가 거부된다.
 *
 * 세로 고정은 유지하되(화면이 글 목록이라 가로가 의미 없다) 하드웨어 요구로는
 * 걸지 않도록 required="false" 를 명시한다. 명시가 있으면 유추가 일어나지 않는다.
 *
 * 근거: Play Console 사전 검사 "필수 하드웨어 기능 선언으로 인해 앱의 사용 가능 여부가 제한됨"
 */
const FEATURE = 'android.hardware.screen.portrait';

module.exports = function withOptionalPortrait(config) {
  return withAndroidManifest(config, (cfg) => {
    const manifest = cfg.modResults.manifest;
    const features = manifest['uses-feature'] ?? (manifest['uses-feature'] = []);
    const existing = features.find((f) => f?.$?.['android:name'] === FEATURE);
    if (existing) {
      existing.$['android:required'] = 'false';
    } else {
      features.push({ $: { 'android:name': FEATURE, 'android:required': 'false' } });
    }
    return cfg;
  });
};
