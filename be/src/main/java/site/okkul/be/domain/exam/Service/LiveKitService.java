package site.okkul.be.domain.exam.Service;



import io.livekit.server.AccessToken;
import io.livekit.server.RoomJoin;
import io.livekit.server.RoomName;
import java.util.Map;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

@Service
public class LiveKitService {

	// Cloudflare 정보
	private final String CF_TOKEN = "fad05a9cce30e254a9ae365613041435f6ddb41b21a7cb5bfbdd1e0398234675";
	private final String CF_KEY_ID = "192a810b2f967eed66b322ea71556fe2";
	private final String CF_URL = "https://rtc.live.cloudflare.com/v1/turn/keys/" + CF_KEY_ID + "/credentials/generate-ice-servers";

	public Map<String, Object> getJoinInfo(String roomName, String participantName) {
		// 1. LiveKit 토큰 생성
		AccessToken token = new AccessToken("key1", "secret1"); // livekit.yaml의 keys와 일치
		token.setName(participantName);
		token.setIdentity(participantName);
		token.addGrants(new RoomJoin(true), new RoomName(roomName));

		// 2. Cloudflare TURN 서버 정보 가져오기
		RestTemplate restTemplate = new RestTemplate();
		HttpHeaders headers = new HttpHeaders();
		headers.setBearerAuth(CF_TOKEN);
		headers.setContentType(MediaType.APPLICATION_JSON);

		// JSON Body: {"ttl": 86400}
		Map<String, Object> body = Map.of("ttl", 86400);
		HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

		// Cloudflare로부터 iceServers 배열을 받아옴
		ResponseEntity<Map> cfResponse = restTemplate.postForEntity(CF_URL, entity, Map.class);

		// 3. 응답 구성
		return Map.of(
				"serverUrl", "wss://lk.okkul.site", // Nginx 도메인 주소
				"accessToken", token.toJwt(),
				"iceServers", cfResponse.getBody().get("iceServers")
		);
	}
}
