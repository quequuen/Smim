package com.smim.server.presence;

import com.smim.server.common.GeoPoint;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * 트랙 A — Redis GEO. 근거: docs/tracks.md 3장 · D8
 *
 * 키 셋을 함께 쓴다. GEO 는 멤버별 TTL 이 없고 임계값이 stale-after · purge-after 둘이라,
 * 유통기한 대신 <b>seen 의 점수(시각)를 직접 읽어</b> 판단한다 (D8).
 *
 * <pre>
 * GEO   smim:presence         멤버 = sessionId   좌표
 * ZSET  smim:presence:seen    멤버 = sessionId   점수 = 마지막 갱신 epoch ms   ← 시계
 * HASH  smim:presence:author  필드 = sessionId   값  = authorKey
 * </pre>
 *
 * 세 키가 <b>항상 같이</b> 바뀌어야 해서 쓰기·조회를 전부 Lua 로 묶는다. 중간에 끊기면
 * seen 에 없는 유령이 GEO 에 남아 영원히 안 지워지고, author 가 비면 "지금 N명" 이 덜 센다.
 *
 * 시각은 Redis 의 TIME 을 쓴다 — 트랙 B 가 Postgres 의 now() 를 쓰는 것과 같은 이유로,
 * 시계를 저장소 한 곳으로 모은다.
 *
 * Redis Cluster 로 가면 세 키가 같은 슬롯에 있어야 한다(해시 태그). 지금은 단일 인스턴스다.
 */
@Component
@ConditionalOnProperty(name = "smim.presence.store", havingValue = "redis")
public class RedisPresenceStore implements PresenceStore {

	static final String GEO = "smim:presence";

	static final String SEEN = "smim:presence:seen";

	static final String AUTHOR = "smim:presence:author";

	private static final List<String> KEYS = List.of(GEO, SEEN, AUTHOR);

	/** Redis 서버 시각을 ms 로. TIME 은 [초, 마이크로초] 를 돌려준다 */
	private static final String NOW_MS = """
			local t = redis.call('TIME')
			local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
			""";

	/**
	 * 반경 안에서 아직 살아 있는 세션을 모은다. 조회와 집계가 공유한다.
	 *
	 * GEOSEARCH 는 멤버 이름만 돌려주므로 시간 필터를 여기서 직접 건다 —
	 * 트랙 B 가 SQL 의 WHERE 절 한 줄로 끝내는 부분이다 (D8 "읽기가 한 번에 끝나지 않는다").
	 */
	private static final String ALIVE_IN_RADIUS = NOW_MS + """
			local minScore = nowMs - tonumber(ARGV[3])
			local found = redis.call('GEOSEARCH', KEYS[1], 'FROMLONLAT', ARGV[1], ARGV[2],
			                         'BYRADIUS', ARGV[4], 'm')
			local alive = {}
			for i = 1, #found do
			  local score = redis.call('ZSCORE', KEYS[2], found[i])
			  if score and tonumber(score) > minScore then
			    alive[#alive + 1] = found[i]
			  end
			end
			""";

	/**
	 * 등록·갱신. 남의 세션이면 아무것도 하지 않는다 —
	 * 트랙 B 의 {@code ON CONFLICT ... WHERE author_key = EXCLUDED.author_key} 에 해당한다.
	 *
	 * 읽고 비교하고 쓰는 세 박자라 MULTI/EXEC 로는 안 된다(읽은 값으로 분기할 수 없다). 그래서 Lua 다.
	 *
	 * 트랙 B 와 달리 move-tolerance 를 두지 않는다. 그 우회는 위치 컬럼의 GiST 인덱스를 피하려는
	 * 것이고, ZSET 삽입은 움직였든 아니든 값이 같다.
	 */
	private static final RedisScript<Long> UPSERT = new DefaultRedisScript<>(NOW_MS + """
			local owner = redis.call('HGET', KEYS[3], ARGV[1])
			if owner and owner ~= ARGV[2] then
			  return 0
			end
			redis.call('GEOADD', KEYS[1], ARGV[3], ARGV[4], ARGV[1])
			redis.call('ZADD',   KEYS[2], nowMs, ARGV[1])
			redis.call('HSET',   KEYS[3], ARGV[1], ARGV[2])
			return 1
			""", Long.class);

	@SuppressWarnings("rawtypes")
	private static final RedisScript<List> FIND = new DefaultRedisScript<>(ALIVE_IN_RADIUS + """
			return alive
			""", List.class);

	/** 같은 필터로 사람 수만 센다. 세션이 아니라 author_key 를 세는 이유는 PresenceStore javadoc 에 있다 */
	private static final RedisScript<Long> COUNT_AUTHORS = new DefaultRedisScript<>(ALIVE_IN_RADIUS + """
			local distinct = {}
			local n = 0
			for i = 1, #alive do
			  local author = redis.call('HGET', KEYS[3], alive[i])
			  if author and not distinct[author] then
			    distinct[author] = true
			    n = n + 1
			  end
			end
			return n
			""", Long.class);

	/** 같은 필터에서 이 사람의 세션이 하나라도 있으면 1 */
	private static final RedisScript<Long> HAS_AUTHOR = new DefaultRedisScript<>(ALIVE_IN_RADIUS + """
			for i = 1, #alive do
			  if redis.call('HGET', KEYS[3], alive[i]) == ARGV[5] then
			    return 1
			  end
			end
			return 0
			""", Long.class);

	/**
	 * 살아 있음만 알린다. <b>XX 가 핵심</b> — 없으면 ZADD 가 새로 만들어, 이미 지워진 세션이
	 * 하트비트 한 번에 되살아난다. 트랙 B 의 {@code UPDATE ... WHERE session_id = :id} 와 같다.
	 */
	private static final RedisScript<Long> TOUCH = new DefaultRedisScript<>(NOW_MS + """
			return redis.call('ZADD', KEYS[2], 'XX', 'CH', nowMs, ARGV[1])
			""", Long.class);

	/** GEO 는 ZSET 이므로 멤버 삭제도 ZREM 이다. 세 키에서 함께 지우지 않으면 샌다 */
	private static final RedisScript<Long> REMOVE = new DefaultRedisScript<>("""
			redis.call('ZREM', KEYS[1], ARGV[1])
			redis.call('ZREM', KEYS[2], ARGV[1])
			redis.call('HDEL', KEYS[3], ARGV[1])
			return 1
			""", Long.class);

	/**
	 * 만료 처리 ② — <b>no-op 이 아니다.</b> TTL 로 대체할 수 없는 이유는 D8 에 있다.
	 * seen 을 시계로 삼아 오래된 것을 찾고, 세 키에서 함께 지운다.
	 */
	private static final RedisScript<Long> PURGE = new DefaultRedisScript<>(NOW_MS + """
			local cutoff = nowMs - tonumber(ARGV[1])
			local dead = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', '(' .. cutoff)
			for i = 1, #dead do
			  redis.call('ZREM', KEYS[1], dead[i])
			  redis.call('HDEL', KEYS[3], dead[i])
			end
			if #dead > 0 then
			  redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', '(' .. cutoff)
			end
			return #dead
			""", Long.class);

	private final StringRedisTemplate redis;

	private final PresenceProperties props;

	public RedisPresenceStore(StringRedisTemplate redis, PresenceProperties props) {
		this.redis = redis;
		this.props = props;
	}

	private static String num(double v) {
		return Double.toString(v);
	}

	@Override
	public void upsert(String sessionId, String authorKey, GeoPoint location) {
		redis.execute(UPSERT, KEYS, sessionId, authorKey, num(location.lon()), num(location.lat()));
	}

	@Override
	public void touch(String sessionId) {
		redis.execute(TOUCH, KEYS, sessionId);
	}

	@Override
	@SuppressWarnings("unchecked")
	public List<String> findSessionsWithin(GeoPoint center, int radiusM) {
		List<String> ids = redis.execute(FIND, KEYS, num(center.lon()), num(center.lat()),
				Long.toString(props.staleAfter().toMillis()), Integer.toString(radiusM));
		return ids == null ? List.of() : ids;
	}

	@Override
	public int countAuthorsWithin(GeoPoint center, int radiusM) {
		Long n = redis.execute(COUNT_AUTHORS, KEYS, num(center.lon()), num(center.lat()),
				Long.toString(props.staleAfter().toMillis()), Integer.toString(radiusM));
		return n == null ? 0 : n.intValue();
	}

	@Override
	public boolean isAuthorWithin(String authorKey, GeoPoint center, int radiusM) {
		Long n = redis.execute(HAS_AUTHOR, KEYS, num(center.lon()), num(center.lat()),
				Long.toString(props.staleAfter().toMillis()), Integer.toString(radiusM), authorKey);
		return n != null && n == 1;
	}

	@Override
	public void remove(String sessionId) {
		redis.execute(REMOVE, KEYS, sessionId);
	}

	@Override
	public int purgeStale(Duration olderThan) {
		Long n = redis.execute(PURGE, KEYS, Long.toString(olderThan.toMillis()));
		return n == null ? 0 : n.intValue();
	}
}
