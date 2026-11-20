package com.smim.server.config;

import com.smim.server.presence.PresenceProperties;
import java.time.Duration;
import java.util.List;

/**
 * MockMvc standaloneSetup 으로 컨트롤러를 직접 만드는 테스트가 쓰는 설정 뭉치.
 *
 * 설정 레코드에 항목이 늘 때마다 테스트가 줄줄이 깨지는 것을 막기 위해 한곳에 모았다.
 * 각 테스트는 자기가 보는 부분만 인자로 바꾼다.
 */
public final class TestProps {

	public static final List<SmimProperties.Group> GROUPS = List.of(new SmimProperties.Group("A", 100, 150, 15),
			new SmimProperties.Group("B", 150, 225, 20), new SmimProperties.Group("C", 300, 450, 45),
			new SmimProperties.Group("D", 500, 750, 70));

	private TestProps() {
	}

	public static SmimProperties smim() {
		return smim(new SmimProperties.Experiment(GROUPS));
	}

	public static SmimProperties smim(SmimProperties.Experiment experiment) {
		return new SmimProperties(experiment, new SmimProperties.Location(45), new SmimProperties.Marker(6, 300),
				new SmimProperties.Moderation(5, Duration.ofMinutes(1), 5, 3, 100, Duration.ofHours(24)),
				new SmimProperties.Admin(null));
	}

	/** @param nearbyMin "이 근처 N명" 하한 — 이보다 적으면 숫자를 지워 보낸다 */
	public static PresenceProperties presence(int nearbyMin) {
		return new PresenceProperties("postgres", Duration.ofMinutes(2), Duration.ofMinutes(10), 10, nearbyMin);
	}

	/**
	 * 저장소와 이동 허용 오차를 바꿔 끼운다 — 두 구현을 같은 JVM 에서 비교할 때 쓴다.
	 *
	 * @param store 포함되는 구현을 고르는 값이 아니라, 여기서는 기록용이다 (직접 생성하므로)
	 * @param moveToleranceM 이 안의 하트비트는 위치를 다시 쓰지 않는다 (트랙 B 전용 우회)
	 */
	public static PresenceProperties presence(String store, int moveToleranceM) {
		return new PresenceProperties(store, Duration.ofMinutes(2), Duration.ofMinutes(10), moveToleranceM, 3);
	}
}
