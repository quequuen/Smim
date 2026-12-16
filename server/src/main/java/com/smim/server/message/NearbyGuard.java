package com.smim.server.message;

import com.smim.server.common.ApiException;
import com.smim.server.common.ErrorCode;
import com.smim.server.common.GeoPoint;
import com.smim.server.config.SmimProperties;
import com.smim.server.presence.PresenceStore;
import org.springframework.stereotype.Component;

/**
 * 신고 · 차단은 그 글 근처에 있는 기기만 할 수 있다. 근거: docs/api.md 3장
 *
 * 글 번호는 순서대로라 1 부터 훑을 수 있다. 번호만으로 받아 주면 차단 목록(GET /blocks)이 본문을 돌려주므로
 * 어디서든 모든 글을 읽을 수 있고, 가 본 적 없는 곳의 글도 신고해 가릴 수 있다.
 *
 * 요청에 좌표를 새로 받지 않고 하트비트로 등록된 위치를 본다 — 이미 배포된 앱이 그대로 동작한다.
 * <b>위치를 속이는 것까지 막지는 못한다.</b> 좌표는 여전히 클라이언트가 보낸 값이다.
 *
 * PresenceStore 는 트랜잭션 밖에서 불러야 하므로(tracks.md 1장) 서비스가 아니라 컨트롤러가 먼저 부른다.
 */
@Component
public class NearbyGuard {

	private final MessageRepository messages;

	private final PresenceStore presence;

	private final SmimProperties props;

	public NearbyGuard(MessageRepository messages, PresenceStore presence, SmimProperties props) {
		this.messages = messages;
		this.presence = presence;
		this.props = props;
	}

	/** 멀리 있으면 없는 글과 같은 NOT_FOUND — 번호가 실제로 있는지 구분해 알려주지 않는다 */
	public void requireNear(String me, long messageId) {
		GeoPoint at = messages.locationOf(messageId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!presence.isAuthorWithin(me, at, props.experiment().maxKeepRadiusM())) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
	}
}
