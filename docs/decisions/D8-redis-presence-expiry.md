# D8. Redis 구현에서도 purgeStale 은 필요하다 — TTL 로 대체되지 않는다

> 확정 · 2026-11 · **tracks.md 의 전제를 번복한 결정**

## 상황

[`tracks.md`](../tracks.md) 3장의 매핑 표는 트랙 A(Redis)의 `purgeStale` 을
**"불필요 (TTL 자동) · no-op"** 으로 적어 뒀다. `PresenceJanitor` 의 주석에도 같은 말이 있다.

구현에 들어가기 전에 그 전제를 확인했더니 **틀렸다.** 세 가지 이유 때문이다.

### ① GEO 에는 멤버별 TTL 이 없다

Redis 의 GEO 는 별도 자료구조가 아니라 **ZSET** 이다 (score 에 geohash 를 넣는다).
`EXPIRE` 는 **키 전체**에만 걸린다. 멤버 하나를 2분 뒤 사라지게 하는 명령이 없다.

키에 EXPIRE 를 걸면 접속자 전원이 한꺼번에 사라진다.

### ② 임계값이 하나가 아니라 둘이다

```yaml
stale-after: 2m     # 이보다 오래된 세션은 조회에서 뺀다 (아직 지우지는 않는다)
purge-after: 10m    # 이보다 오래된 세션은 지운다
```

TTL 은 하나뿐이다. 2분에 맞추면 10분까지 살아 있어야 할 행이 사라지고,
10분에 맞추면 **2~10분 사이의 유령 세션이 조회에 섞인다.**
지금 Postgres 는 이것을 조회 조건(`updated_at > now() - staleSec`)으로 막고 있다.

### ③ 지울 것이 GEO 하나가 아니다

`countAuthorsWithin` 은 세션이 아니라 **author_key** 를 센다.
GEOSEARCH 는 멤버(session_id)만 돌려주므로 `session_id → author_key` 매핑을 따로 둬야 한다.
GEO 만 비워지고 매핑이 남으면 **조용히 샌다.**

## 결정

**키 셋 + Lua 스크립트.** `seen` 이 시계 역할을 한다.

```
GEO   smim:presence         member = sessionId   좌표
ZSET  smim:presence:seen    member = sessionId   score  = 최근 갱신 epoch ms
HASH  smim:presence:author  field  = sessionId   value  = authorKey
```

| 인터페이스 | Redis 동작 |
|---|---|
| `upsert` | Lua — author 가드 → `GEOADD` + `ZADD seen` + `HSET author` |
| `touch` | `ZADD seen XX` 하나. **XX 가 핵심** — 없는 세션을 만들지 않는다 |
| `findSessionsWithin` | Lua — `GEOSEARCH` → `seen >= now - staleAfter` 로 거름 |
| `countAuthorsWithin` | Lua — 위와 같은 필터 → `HMGET author` → 중복 제거 후 개수 |
| `remove` | Lua — 세 키에서 함께 제거 |
| `purgeStale` | Lua — `ZRANGEBYSCORE seen -inf (now-olderThan)` → 세 키에서 제거, 지운 수 반환 |

**`purgeStale` 은 no-op 이 아니다.** `PresenceJanitor` 는 그대로 두고, 트랙 B 와 똑같이 5분마다 돈다.

### 왜 Lua 인가

세 키가 **항상 같이** 바뀌어야 한다. 중간에 끊기면 이렇게 된다.

| 끊긴 지점 | 결과 |
|---|---|
| `GEOADD` 뒤, `ZADD` 전 | 조회에 안 잡힌다(fail-closed, 안전) — 그러나 **영원히 안 지워진다.** `purgeStale` 은 `seen` 을 스캔하므로 거기 없으면 못 찾는다 |
| `ZADD` 뒤, `HSET` 전 | 조회에는 잡히는데 author 를 모른다. `countAuthorsWithin` 이 사람을 덜 센다 |

`upsert` 의 **author 가드**도 Lua 가 필요한 이유다.
Postgres 는 한 문장으로 끝낸다 — `ON CONFLICT ... WHERE active_session.author_key = EXCLUDED.author_key`.
Redis 에서 같은 것을 하려면 읽고 → 비교하고 → 쓴다. `MULTI/EXEC` 는 **읽은 값으로 분기할 수 없어**
가드가 안 된다. `WATCH` 는 되지만 재시도 루프가 하트비트마다 돈다.

## 대안

| 버린 안 | 이유 |
|---|---|
| 세션마다 `smim:presence:s:<id>` 키 + TTL | 조회가 GEOSEARCH 결과 수만큼 round trip 이고, **임계값 둘 문제가 그대로 남는다** |
| TTL 을 `purge-after` 에 맞추고 stale 필터를 포기 | 2~10분 사이 유령에게 메시지를 보낸다. 지금 막고 있는 것을 푸는 셈이다 |
| GEO 키 전체에 `EXPIRE` | 접속자 전원이 한 번에 사라진다 |
| keyspace notification 으로 만료를 감지해 매핑 정리 | **전달 보장이 없다** (Redis 문서 명시). 놓치면 조용히 샌다 |

## 결과

### tracks.md 를 고쳐야 한다

3장 매핑 표의 `purgeStale` 행과, "바뀌지 않는 것" 목록이 사실과 다르다.
`PresenceJanitor` 의 javadoc 도 같이 고친다.

### 읽기가 한 번에 끝나지 않는다

Postgres 는 반경·시간·집계를 **SQL 한 문장**으로 끝낸다.
Redis 는 GEOSEARCH 로 후보를 받고, 시간으로 거르고, author 를 또 조회한다.
Lua 로 묶어 round trip 은 1회로 만들지만 **연산 자체는 세 단계** 그대로다.

> 목록 조회에서는 이 예상이 맞았다(B 가 1.4~2배). 사람 수 집계에서는 틀렸다 —
> 세 단계를 도는 비용보다 Postgres 의 `DISTINCT` 집계가 비쌌다. 2026-11-20 측정.

### 실험 2 의 비교축이 생겼다

이것이 이 결정의 실제 소득이다. 두 구현의 차이가 "빠르다/느리다" 가 아니라
**어디에 비용을 두느냐** 로 정리된다.

| | 쓰기 (하트비트) | 읽기 (전달 대상 조회) |
|---|---|---|
| **B · Postgres** | 비싸다 — GiST 인덱스 갱신, 그래서 `move-tolerance-m` 으로 우회 | 싸다 — 한 문장, 서버에서 집계 |
| **A · Redis** | 싸다 — ZSET 삽입 | 조립해야 한다 — 세 단계를 Lua 로 묶음 |

스밈의 부하는 **하트비트가 압도적**이다 (접속자 N명 / 45초). 읽기는 메시지를 쓸 때만 일어난다.
비율로 보면 Redis 쪽이 유리한 모양이지만, `move-tolerance-m: 10` 이 이미
Postgres 쓰기의 대부분을 `updated_at` 만 바꾸는 UPDATE 로 떨어뜨려 놨다.
**9주차 비교는 이 우회가 얼마나 벌어줬는지를 재는 것이 된다.**

> [!check] 2026-11-20 측정으로 확인 — 위 표의 절반이 틀렸다
> 접속자 1,000명 기준 실측 결과는 `docs/devlog/02-redis-geo.md` 에 있다. 요약하면:
>
> 1. **쓰기는 세 구현이 다 비슷하다.** `move-tolerance` 를 켜고 끈 차이가
>    측정 노이즈(19%) 안에 들어온다. 1,000행짜리 인덱스 갱신은 JDBC 왕복에 묻힌다.
>    우회가 틀린 게 아니라 **이 규모에서 이르다.**
> 2. **`countAuthorsWithin` 은 A 에 불리하지 않았다 — 가장 유리했다 (2.2~2.4배).**
>    `COUNT(DISTINCT author_key)` 가 행을 전부 돌려주는 것보다 4배 비싸서,
>    A 의 HGET 왕복이 오히려 쌌다. 아래 "결과" 항목의 예상이 뒤집혔다.
> 3. 목록 조회(`findSessionsWithin`)는 예상대로 **B 가 1.4~2배 빠르다.**

## 번복

**쉽다.** 바뀌는 것은 구현 파일 하나와 Lua 스크립트뿐이다.
스위치는 `smim.presence.store` 이고, 앱 · 스키마 · 컨트롤러 · 서비스는 건드리지 않는다.

배포도 두 단계로 나눈다 — 코드를 올리되 `store: postgres` 로 두고,
서버에서 환경변수만 바꿔 전환한다. 되돌릴 때도 환경변수 한 줄이다.
