package com.smim.server.presence;

import static org.assertj.core.api.Assertions.assertThat;

import com.smim.server.common.GeoPoint;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 트랙 A. 실제 Redis 에 붙는다 (docker compose up -d redis).
 *
 * 개발 Redis 를 같이 쓰므로 test- 로 시작하는 세션만 만들고 지운다.
 * 위치를 어디에 두든 결과가 같아야 하므로 PostgresPresenceStoreTest 와 같은 것을 묻고,
 * 거기에 D8 에서 찾은 세 가지(누수 · 되살아남 · 임계값 둘)를 더 본다.
 */
@SpringBootTest(properties = "smim.presence.store=redis")
class RedisPresenceStoreTest {

	private static final String ME = "a".repeat(64);

	private static final String OTHER = "b".repeat(64);

	// 홍대입구역 근처. 위도 0.001° ≈ 111m
	private static final GeoPoint HERE = new GeoPoint(37.5563, 126.9238);

	@Autowired
	PresenceStore store;

	@Autowired
	StringRedisTemplate redis;

	@AfterEach
	void cleanUp() {
		Set<String> members = redis.opsForZSet().range(RedisPresenceStore.SEEN, 0, -1);
		Set<String> fields = redis.<String, String>opsForHash().keys(RedisPresenceStore.AUTHOR);
		Set<String> geo = redis.opsForZSet().range(RedisPresenceStore.GEO, 0, -1);
		for (Set<String> ids : java.util.List.of(nullSafe(members), nullSafe(fields), nullSafe(geo))) {
			for (String id : ids) {
				if (id.startsWith("test-")) {
					store.remove(id);
				}
			}
		}
	}

	private static Set<String> nullSafe(Set<String> s) {
		return s == null ? Set.of() : s;
	}

	private static GeoPoint north(double meters) {
		return new GeoPoint(HERE.lat() + meters / 111_000, HERE.lon());
	}

	/** seen 의 점수를 과거로 돌린다. Postgres 쪽 age() 가 updated_at 을 되돌리는 것과 같다 */
	private void age(String sessionId, Duration ago) {
		Double score = redis.opsForZSet().score(RedisPresenceStore.SEEN, sessionId);
		assertThat(score).as("age() 전에 세션이 있어야 한다").isNotNull();
		redis.opsForZSet().add(RedisPresenceStore.SEEN, sessionId, score - ago.toMillis());
	}

	private boolean inGeo(String sessionId) {
		return redis.opsForZSet().score(RedisPresenceStore.GEO, sessionId) != null;
	}

	private boolean inSeen(String sessionId) {
		return redis.opsForZSet().score(RedisPresenceStore.SEEN, sessionId) != null;
	}

	private boolean inAuthor(String sessionId) {
		return redis.opsForHash().hasKey(RedisPresenceStore.AUTHOR, sessionId);
	}

	@Test
	void 반경_안의_세션만_찾는다() {
		store.upsert("test-near", ME, north(100));
		store.upsert("test-far", ME, north(400));

		assertThat(store.findSessionsWithin(HERE, 300)).contains("test-near").doesNotContain("test-far");
	}

	@Test
	void 오래_갱신되지_않은_세션은_조회에서_빠진다() {
		store.upsert("test-s", ME, HERE);
		age("test-s", Duration.ofMinutes(3)); // stale-after 2분을 넘김

		assertThat(store.findSessionsWithin(HERE, 300)).doesNotContain("test-s");
	}

	@Test
	void 조회에서_빠져도_아직_지워지지는_않는다() {
		store.upsert("test-s", ME, HERE);
		age("test-s", Duration.ofMinutes(3)); // stale-after(2분)는 넘고 purge-after(10분)는 아님

		assertThat(store.findSessionsWithin(HERE, 300)).doesNotContain("test-s");
		assertThat(inSeen("test-s")).as("임계값이 둘이라 아직 남아 있어야 한다 (D8 ②)").isTrue();
	}

	@Test
	void 같은_사람의_여러_세션은_한_명으로_센다() {
		store.upsert("test-phone", ME, HERE);
		store.upsert("test-tablet", ME, north(10));
		store.upsert("test-other", OTHER, north(20));

		assertThat(store.findSessionsWithin(HERE, 300)).hasSize(3);
		assertThat(store.countAuthorsWithin(HERE, 300)).isEqualTo(2);
	}

	@Test
	void 오래_갱신되지_않은_세션은_세지_않는다() {
		store.upsert("test-live", ME, HERE);
		store.upsert("test-dead", OTHER, HERE);
		age("test-dead", Duration.ofMinutes(3));

		assertThat(store.countAuthorsWithin(HERE, 300)).isEqualTo(1);
	}

	@Test
	void 반경_밖의_사람은_세지_않는다() {
		store.upsert("test-near", ME, north(100));
		store.upsert("test-far", OTHER, north(400));

		assertThat(store.countAuthorsWithin(HERE, 300)).isEqualTo(1);
	}

	@Test
	void 남의_세션은_덮어쓰지_못한다() {
		store.upsert("test-s", ME, HERE);

		store.upsert("test-s", OTHER, north(200));

		assertThat(redis.<String, String>opsForHash().get(RedisPresenceStore.AUTHOR, "test-s")).isEqualTo(ME);
		assertThat(store.countAuthorsWithin(HERE, 50)).as("원래 위치에 그대로 있어야 한다").isEqualTo(1);
	}

	@Test
	void 하트비트는_위치를_옮기지_않는다() {
		store.upsert("test-s", ME, HERE);
		Double before = redis.opsForZSet().score(RedisPresenceStore.GEO, "test-s");

		store.touch("test-s");

		assertThat(redis.opsForZSet().score(RedisPresenceStore.GEO, "test-s")).isEqualTo(before);
	}

	@Test
	void 죽은_세션은_하트비트로_되살아나지_않는다() {
		store.touch("test-ghost"); // 등록된 적 없는 세션

		assertThat(inSeen("test-ghost")).as("ZADD 에 XX 가 없으면 여기서 되살아난다 (D8)").isFalse();
		assertThat(store.findSessionsWithin(HERE, 300)).doesNotContain("test-ghost");
	}

	@Test
	void 하트비트가_오면_다시_조회에_잡힌다() {
		store.upsert("test-s", ME, HERE);
		age("test-s", Duration.ofMinutes(3));
		assertThat(store.findSessionsWithin(HERE, 300)).doesNotContain("test-s");

		store.touch("test-s");

		assertThat(store.findSessionsWithin(HERE, 300)).contains("test-s");
	}

	@Test
	void 연결이_끊기면_세_곳에서_모두_지운다() {
		store.upsert("test-s", ME, HERE);

		store.remove("test-s");

		assertThat(inGeo("test-s")).isFalse();
		assertThat(inSeen("test-s")).isFalse();
		assertThat(inAuthor("test-s")).as("author 가 남으면 조용히 샌다 (D8 ③)").isFalse();
	}

	@Test
	void 오래된_세션을_치우면_세_곳에서_모두_사라진다() {
		store.upsert("test-dead", ME, HERE);
		age("test-dead", Duration.ofMinutes(11)); // purge-after 10분을 넘김

		assertThat(store.purgeStale(Duration.ofMinutes(10))).isEqualTo(1);

		assertThat(inGeo("test-dead")).isFalse();
		assertThat(inSeen("test-dead")).isFalse();
		assertThat(inAuthor("test-dead")).as("TTL 로는 여기까지 못 지운다 (D8 ①③)").isFalse();
	}

	@Test
	void 치우기는_살아있는_세션을_건드리지_않는다() {
		store.upsert("test-live", ME, HERE);
		store.upsert("test-dead", OTHER, HERE);
		age("test-dead", Duration.ofMinutes(11));

		assertThat(store.purgeStale(Duration.ofMinutes(10))).isEqualTo(1);

		assertThat(inGeo("test-live")).isTrue();
		assertThat(store.findSessionsWithin(HERE, 300)).containsExactly("test-live");
	}

	@Test
	void 치울_것이_없으면_0_을_돌려준다() {
		store.upsert("test-live", ME, HERE);

		assertThat(store.purgeStale(Duration.ofMinutes(10))).isZero();
	}

	/** 신고 · 차단이 이것으로 "그 자리에 있나" 를 본다 (NearbyGuard) */
	@Test
	void 그_사람이_반경_안에_살아_있을_때만_있다고_한다() {
		store.upsert("test-me", ME, north(100));
		store.upsert("test-other", OTHER, north(400));

		assertThat(store.isAuthorWithin(ME, HERE, 300)).isTrue();
		assertThat(store.isAuthorWithin(OTHER, HERE, 300)).isFalse();

		age("test-me", Duration.ofMinutes(3)); // stale-after 2m 초과
		assertThat(store.isAuthorWithin(ME, HERE, 300)).isFalse();
	}
}
