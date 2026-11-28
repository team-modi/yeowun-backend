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
import modi.backend.ingestion.application.CollectFacade;
import modi.backend.ingestion.application.IngestionQueryFacade;
import modi.backend.ingestion.domain.orchestration.StepStatus;
import modi.backend.ingestion.interfaces.admin.dto.IngestionDto;
import modi.backend.support.response.ApiResponse;

/**
 * 수집 관리 API: 진행 현황, 목록 수집 실행 기록, 상태별 단계, 전시 한 건의 단계와 이력, 수동 목록 수집.
 * 처리 불가 메시지와 재처리는 {@link AdminDeadLetterV1Controller}가 맡는다. 관리자 게이트는 {@code /api-admin/**} 공통
 * 인터셉터가 맡고, 관리자 전용이라 Swagger에 노출하지 않는다.
 */
@Hidden
@RestController
@RequestMapping("/api-admin/v1/ingestion")
@RequiredArgsConstructor
public class AdminIngestionV1Controller {

	private final IngestionQueryFacade queryFacade;
	private final CollectFacade collectFacade;

	@GetMapping("/summary")
	public ApiResponse<IngestionDto.SummaryResponse> summary() {
		return ApiResponse.success(IngestionDto.SummaryResponse.from(queryFacade.summary()));
	}

	@GetMapping("/runs")
	public ApiResponse<List<IngestionDto.RunResponse>> runs(
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return ApiResponse.success(queryFacade.runs(page, size).stream().map(IngestionDto.RunResponse::from).toList());
	}

	@GetMapping("/steps")
	public ApiResponse<List<IngestionDto.StepResponse>> steps(
			@RequestParam(defaultValue = "HALTED") StepStatus status,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return ApiResponse.success(queryFacade.stepsIn(status, page, size).stream()
				.map(IngestionDto.StepResponse::from).toList());
	}

	@GetMapping("/exhibitions/{externalId}")
	public ApiResponse<IngestionDto.ExhibitionResponse> exhibition(@PathVariable String externalId) {
		return ApiResponse.success(IngestionDto.ExhibitionResponse.from(queryFacade.exhibition(externalId)));
	}

	/** 실행 기록과 상관없이 지금 목록을 받아 새 전시의 수집을 시작한다(이미 본 전시는 건너뛴다). */
	@PostMapping("/collect")
	public ApiResponse<IngestionDto.CollectResponse> collect() {
		return ApiResponse.success(IngestionDto.CollectResponse.from(collectFacade.collect()));
	}
}
