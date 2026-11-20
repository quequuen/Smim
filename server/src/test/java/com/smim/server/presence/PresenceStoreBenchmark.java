package com.smim.server.presence;

import com.smim.server.common.GeoPoint;
import com.smim.server.config.TestProps;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 실험 2 — 트랙 A(Redis) 와 트랙 B(PostgreSQL) 의 비용 비교. 근거: docs/tracks.md 3장 · D8
 *
 * <p>평소에는 돌지 않는다. 시간이 오래 걸리고 개발 DB 에 부하를 준다.
 *
 * <pre>
 * docker compose up -d postgres redis
 * ./gradlew test --tests '*PresenceStoreBenchmark*' -Dbench=true
 * </pre>
 *
 * <p><b>무엇을 재는가.</b> "Redis 가 빠른가" 가 아니라 <b>트랙 B 의 move-tolerance 우회가
 * 얼마나 벌어주는가</b> 를 잰다. 스밈의 부하는 하트비트가 압도적인데(접속자 N명 / 45초),
 * 그 대부분이 제자리라서 트랙 B 는 위치 컬럼(GiST 인덱스)을 건드리지 않고 빠져나간다.
 * 그 우회를 끈 B 와 켠 B 를 함께 재야 Redis 와의 차이가 설계 차이인지 보정 차이인지 갈린다.
 *
 * <p>세 저장소를 <b>같은 JVM · 같은 데이터</b>로 돌린다. 스프링 빈으로 받으면 store 설정에 따라
 * 하나만 생기므로 여기서는 직접 만든다.
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "bench", matches = "true",
		disabledReason = "-Dbench=true 로만 돈다 — 개발 DB 에 부하를 준다")
class PresenceStoreBenchmark {

	/** 동시 접속자 수. 1,000명은 tracks.md 규모 표의 두 번째 칸이다 */
	private static final int SESSIONS = 1_000;

	private static final int WARMUP = 300;

	private static final int MEASURE = 3_000;

	private static final int ROUNDS = 3;

	private static final int READ_MEASURE = 300;

	private static final String PREFIX = "bench-";

	private static final GeoPoint CENTER = new GeoPoint(37.5563, 126.9238);

	@Autowired
	NamedParameterJdbcTemplate named;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	StringRedisTemplate redis;

	private PresenceStore bTolerant;

	private PresenceStore bStrict;

	private PresenceStore a;

	private final List<String> ids = new ArrayList<>();

	private final List<String> report = new ArrayList<>();

	/**
	 * 우회를 **정말로** 끈 트랙 B. move-tolerance 를 0 으로 줘도 끌 수 없다 —
	 * {@code ST_DWithin(location, point, 0)} 은 제자리(거리 0)에서 참이라 지름길이 그대로 걸린다.
	 * 그래서 짧은 UPDATE 를 건너뛰고 <b>항상</b> 위치를 쓰는 경로만 돌린다.
	 */
	private record AlwaysWritePostgresStore(NamedParameterJdbcTemplate jdbc) implements PresenceStore {

		@Override
		public void upsert(String sessionId, String authorKey, GeoPoint location) {
			jdbc.update("""
					INSERT INTO active_session (session_id, author_key, location)
					VALUES (:id, :author, ST_MakePoint(:lon, :lat)::geography)
					ON CONFLICT (session_id) DO UPDATE
					  SET location = EXCLUDED.location, updated_at = now()
					  WHERE active_session.author_key = EXCLUDED.author_key
					""",
					new org.springframework.jdbc.core.namedparam.MapSqlParameterSource().addValue("id", sessionId)
						.addValue("author", authorKey)
						.addValue("lat", location.lat())
						.addValue("lon", location.lon()));
		}

		@Override
		public void touch(String sessionId) {
			jdbc.update("UPDATE active_session SET updated_at = now() WHERE session_id = :id",
					new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("id", sessionId));
		}

		@Override
		public List<String> findSessionsWithin(GeoPoint center, int radiusM) {
			throw new UnsupportedOperationException("쓰기 비교 전용");
		}

		@Override
		public int countAuthorsWithin(GeoPoint center, int radiusM) {
			throw new UnsupportedOperationException("쓰기 비교 전용");
		}

		@Override
		public void remove(String sessionId) {
			throw new UnsupportedOperationException("쓰기 비교 전용");
		}

		@Override
		public int purgeStale(java.time.Duration olderThan) {
			throw new UnsupportedOperationException("쓰기 비교 전용");
		}
	}

	@BeforeEach
	void setUp() {
		// 켠 B — 운영 기본값. 10m 안의 하트비트는 위치를 다시 쓰지 않는다
		bTolerant = new PostgresPresenceStore(named, TestProps.presence("postgres", 10));
		// 끈 B — 지름길 없이 매번 위치를 쓴다
		bStrict = new AlwaysWritePostgresStore(named);
		a = new RedisPresenceStore(redis, TestProps.presence("redis", 10));

		ids.clear();
		for (int i = 0; i < SESSIONS; i++) {
			ids.add(PREFIX + i);
		}
	}

	@AfterEach
	void cleanUp() {
		jdbc.update("DELETE FROM active_session WHERE session_id LIKE 'bench-%'");
		for (String id : ids) {
			a.remove(id);
		}
		if (!report.isEmpty()) {
			System.out.println(String.join("\n", report));
			report.clear();
		}
	}

	/** 접속자를 중심에서 반경 200m 안에 흩어 놓는다. 두 저장소에 같은 좌표를 넣는다 */
	private void seed(PresenceStore store) {
		for (int i = 0; i < SESSIONS; i++) {
			store.upsert(ids.get(i), author(i), spread(i));
		}
	}

	private static String author(int i) {
		// 사람보다 세션이 조금 많게 — 한 사람이 두 기기를 켠 경우가 섞인다
		return String.format("%064d", i / 2);
	}

	/** i 번째 접속자의 자리. 위도 0.001° ≈ 111m */
	private static GeoPoint spread(int i) {
		double ring = (i % 20) * 0.00009; // 0 ~ 190m
		double angle = i * 0.618; // 황금각 — 고르게 흩어진다
		return new GeoPoint(CENTER.lat() + ring * Math.cos(angle), CENTER.lon() + ring * Math.sin(angle));
	}

	private static GeoPoint moved(int i, double meters) {
		GeoPoint p = spread(i);
		return new GeoPoint(p.lat() + meters / 111_000, p.lon());
	}

	/** 중앙값 ops/sec. 워밍업으로 JIT 를 깨운 뒤 ROUNDS 번 재고 가운데 값을 쓴다 */
	private static double opsPerSec(IntConsumer op, int measure) {
		for (int i = 0; i < WARMUP; i++) {
			op.accept(i);
		}
		double[] rates = new double[ROUNDS];
		for (int r = 0; r < ROUNDS; r++) {
			long t0 = System.nanoTime();
			for (int i = 0; i < measure; i++) {
				op.accept(i);
			}
			rates[r] = measure / ((System.nanoTime() - t0) / 1e9);
		}
		java.util.Arrays.sort(rates);
		return rates[ROUNDS / 2];
	}

	private void row(String label, double bTol, double bStr, double aRate) {
		report.add(String.format(Locale.ROOT, "| %-14s | %,10.0f | %,10.0f | %,10.0f | %5.2f× |", label, bTol, bStr,
				aRate, aRate / bTol));
	}

	private void head(String title, String unit) {
		head(title, unit, true);
	}

	private void head(String title, String unit, boolean twoB) {
		report.add("");
		report.add("### " + title + "  (" + unit + ", 높을수록 좋다)");
		report.add("");
		report.add(twoB ? "| 시나리오         | B 우회 켬  | B 우회 끔  | A · Redis  |  A/B 켬 |"
				: "| 시나리오         | B · Postgres | (동일)    | A · Redis  |   A/B |");
		report.add("|----------------|-----------:|-----------:|-----------:|--------:|");
	}

	@Test
	void 하트비트_쓰기_처리량을_잰다() {
		head("하트비트 쓰기 (upsert)", "ops/sec");

		seed(bTolerant);
		seed(a);

		for (double meters : new double[] { 0, 5, 50 }) {
			double bTol = opsPerSec(i -> {
				int s = i % SESSIONS;
				bTolerant.upsert(ids.get(s), author(s), moved(s, meters));
			}, MEASURE);
			double bStr = opsPerSec(i -> {
				int s = i % SESSIONS;
				bStrict.upsert(ids.get(s), author(s), moved(s, meters));
			}, MEASURE);
			double aRate = opsPerSec(i -> {
				int s = i % SESSIONS;
				a.upsert(ids.get(s), author(s), moved(s, meters));
			}, MEASURE);

			row(meters == 0 ? "제자리" : (int) meters + "m 이동", bTol, bStr, aRate);
		}

		report.add("");
		report.add("> 제자리·5m 는 B 의 우회가 걸리는 구간(위치 컬럼을 안 쓴다), 50m 는 안 걸리는 구간이다.");
		report.add("> 우회 켬/끔 차이가 이 보정이 벌어주는 몫인데, **touch 행의 노이즈 폭보다 작으면 없는 것이다.**");
	}

	@Test
	void 살아있음_신호_처리량을_잰다() {
		head("살아있음 신호 (touch)", "ops/sec");

		seed(bTolerant);
		seed(a);

		double bTol = opsPerSec(i -> bTolerant.touch(ids.get(i % SESSIONS)), MEASURE);
		double bStr = opsPerSec(i -> bStrict.touch(ids.get(i % SESSIONS)), MEASURE);  // 같은 SQL — 검산용
		double aRate = opsPerSec(i -> a.touch(ids.get(i % SESSIONS)), MEASURE);
		row("touch", bTol, bStr, aRate);

		report.add("");
		report.add("> **검산 줄이다.** 두 B 열은 글자 그대로 같은 SQL 이므로 차이가 0 이어야 한다.");
		report.add("> 실제로 벌어지는 폭이 이 측정의 **노이즈 바닥**이고, 다른 표의 차이는 그보다 커야 의미가 있다.");
	}

	@Test
	void 전달_대상_조회_처리량을_잰다() {
		head("전달 대상 조회 (findSessionsWithin)", "ops/sec", false);

		seed(bTolerant);
		seed(a);

		for (int radius : new int[] { 100, 300, 500 }) {
			double bTol = opsPerSec(i -> bTolerant.findSessionsWithin(CENTER, radius), READ_MEASURE);
			double aRate = opsPerSec(i -> a.findSessionsWithin(CENTER, radius), READ_MEASURE);
			row("반경 " + radius + "m", bTol, bTol, aRate);
		}

		report.add("");
		report.add("> B 는 반경·시간을 SQL 한 문장으로 끝낸다. A 는 GEOSEARCH 뒤 시간 필터를 Lua 안에서 직접 돈다.");
		report.add("> 반경이 커질수록 A 가 훑는 후보가 늘어난다 — 그 기울기가 D8 의 \"읽기를 조립한다\" 다.");
	}

	@Test
	void 사람_수_집계_처리량을_잰다() {
		head("\"지금 N명\" 집계 (countAuthorsWithin)", "ops/sec", false);

		seed(bTolerant);
		seed(a);

		for (int radius : new int[] { 100, 300, 500 }) {
			double bTol = opsPerSec(i -> bTolerant.countAuthorsWithin(CENTER, radius), READ_MEASURE);
			double aRate = opsPerSec(i -> a.countAuthorsWithin(CENTER, radius), READ_MEASURE);
			row("반경 " + radius + "m", bTol, bTol, aRate);
		}

		report.add("");
		report.add("> B 는 COUNT(DISTINCT author_key) 한 줄. A 는 후보마다 HGET 을 돌아 중복을 거른다.");
		report.add("> D8 은 여기가 A 에 가장 불리할 것으로 봤는데 **반대로 나왔다** — 측정 결과를 보라.");
		report.add("> Postgres 쪽 DISTINCT 집계 비용이 A 의 HGET 왕복보다 크다.");
	}

	@Test
	void 두_구현이_같은_답을_내는지_먼저_확인한다() {
		seed(bTolerant);
		seed(a);

		for (int radius : new int[] { 100, 300, 500 }) {
			int bSessions = bTolerant.findSessionsWithin(CENTER, radius).size();
			int aSessions = a.findSessionsWithin(CENTER, radius).size();
			int bPeople = bTolerant.countAuthorsWithin(CENTER, radius);
			int aPeople = a.countAuthorsWithin(CENTER, radius);

			report.add(String.format(Locale.ROOT, "반경 %3dm — 세션 B=%d A=%d · 사람 B=%d A=%d", radius, bSessions,
					aSessions, bPeople, aPeople));

			// PostGIS 는 타원체, Redis GEO 는 구면이라 경계에서 몇 개가 갈릴 수 있다
			org.assertj.core.api.Assertions.assertThat(aSessions)
				.as("반경 %dm 세션 수가 크게 다르면 측정이 공정하지 않다", radius)
				.isCloseTo(bSessions, org.assertj.core.data.Offset.offset(Math.max(2, bSessions / 50)));
			org.assertj.core.api.Assertions.assertThat(aPeople)
				.as("반경 %dm 사람 수", radius)
				.isCloseTo(bPeople, org.assertj.core.data.Offset.offset(Math.max(2, bPeople / 50)));
		}
	}
}
