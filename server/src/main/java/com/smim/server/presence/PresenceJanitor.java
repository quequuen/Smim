package com.smim.server.presence;

import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 만료 처리 ② — 오래 갱신되지 않은 세션을 주기적으로 지운다. 근거: docs/tracks.md 2장
 *
 * **Redis 구현도 이것이 필요하다.** GEO 에는 멤버별 TTL 이 없고, 임계값이
 * stale-after · purge-after 둘이라 TTL 하나로 대체되지 않는다. 근거: D8
 */
@Component
public class PresenceJanitor {

	private static final Logger log = LoggerFactory.getLogger(PresenceJanitor.class);

	private final PresenceStore store;

	private final PresenceProperties props;

	public PresenceJanitor(PresenceStore store, PresenceProperties props) {
		this.store = store;
		this.props = props;
	}

	@Scheduled(fixedDelay = 5, initialDelay = 5, timeUnit = TimeUnit.MINUTES)
	void purge() {
		int n = store.purgeStale(props.purgeAfter());
		if (n > 0) {
			log.info("presence purged {} stale sessions", n);
		}
	}
}
