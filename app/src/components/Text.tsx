import { Text as RNText, type TextProps } from 'react-native';

/**
 * 한글 줄바꿈을 맞춘 Text. react-native 의 Text 대신 이것을 쓴다 (#17).
 *
 * 유니코드 줄바꿈 규칙(UAX #14)은 한글 음절 사이를 끊어도 되는 자리로 본다. 공백이 없어도
 * 끊긴다는 뜻이라, 손대지 않으면 "나중에 오는 사람에게 읽 / 혀요" 처럼 단어 가운데가 갈린다.
 * 웹이라면 word-break: keep-all 이지만 React Native 에는 그 속성이 없다.
 *
 * iOS  — lineBreakStrategyIOS="hangul-word" 가 **정확히 그 일을 한다** (iOS 14+).
 * Android — 대응하는 속성이 없다. textBreakStrategy="balanced" 로 줄 길이를 고르게 만들어
 *           어색한 자리를 줄이는 것까지가 한계다. 단어가 안 갈린다고 보장하지는 못한다.
 *
 * 그래서 **꼭 지켜야 할 줄바꿈은 문구에 \n 을 직접 넣는다.** 안내 문구 몇 개가 이미 그렇다.
 */
export function Text(props: TextProps) {
  return <RNText textBreakStrategy="balanced" lineBreakStrategyIOS="hangul-word" {...props} />;
}
