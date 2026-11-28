package modi.backend.ingestion.interfaces.admin;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import modi.backend.ingestion.application.DeadLetterFacade;
import modi.backend.ingestion.domain.deadletter.DeadLetterStatus;
import modi.backend.ingestion.interfaces.admin.dto.DeadLetterDto;
import modi.backend.support.response.ApiResponse;

/**
 * 수집의 처리 불가 메시지(DLQ) 관리 API. 중단된 단계를 되살리는 길은 여기 하나다(재처리는 원래 큐에 다시 넣지 않고, 중단된 단계를
 * 대기로 되돌려 다시 지시한다). 관리자 게이트는 {@code /api-admin/**} 공통 인터셉터가 맡는다.
 */
@Hidden
@RestController
@RequestMapping("/api-admin/v1/ingestion/dead-letters")
@RequiredArgsConstructor
public class AdminDeadLetterV1Controller {

	private final DeadLetterFacade deadLetterFacade;

	@GetMapping
	public ApiResponse<List<DeadLetterDto.Response>> deadLetters(
			@RequestParam(defaultValue = "OPEN") DeadLetterStatus status,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return ApiResponse.success(deadLetterFacade.deadLettersIn(status, page, size).stream()
				.map(DeadLetterDto.Response::from).toList());
	}

	@PostMapping("/{id}/reprocess")
	public ApiResponse<DeadLetterDto.ReprocessResponse> reprocess(@PathVariable long id) {
		return ApiResponse.success(new DeadLetterDto.ReprocessResponse(deadLetterFacade.reprocess(id).name()));
	}
}
