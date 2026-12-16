package com.smim.server.block;

import com.smim.server.common.DeviceKeys;
import com.smim.server.message.NearbyGuard;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BlockController {

	private final BlockService service;

	private final NearbyGuard nearby;

	public BlockController(BlockService service, NearbyGuard nearby) {
		this.service = service;
		this.nearby = nearby;
	}

	@PostMapping("/blocks")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void block(@RequestHeader(name = DeviceKeys.HEADER, required = false) String deviceKey,
			@Valid @RequestBody BlockRequest req) {
		String me = DeviceKeys.toAuthorKey(deviceKey);
		nearby.requireNear(me, req.messageId());
		service.block(me, req.messageId());
	}

	@GetMapping("/blocks")
	public Map<String, List<BlockResponse>> list(
			@RequestHeader(name = DeviceKeys.HEADER, required = false) String deviceKey) {
		return Map.of("blocks", service.list(DeviceKeys.toAuthorKey(deviceKey)));
	}

	@DeleteMapping("/blocks/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void unblock(@RequestHeader(name = DeviceKeys.HEADER, required = false) String deviceKey,
			@PathVariable long id) {
		service.unblock(DeviceKeys.toAuthorKey(deviceKey), id);
	}
}
