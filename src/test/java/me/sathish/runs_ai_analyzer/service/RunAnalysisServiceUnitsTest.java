package me.sathish.runs_ai_analyzer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import me.sathish.runs_ai_analyzer.dto.GarminRunDataDTO;
import me.sathish.runs_ai_analyzer.dto.RunAnalysisResponse;
import me.sathish.runs_ai_analyzer.entity.RunAnalysisDocument;
import me.sathish.runs_ai_analyzer.service.ai.AiProviderChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * runs-app sends distance in miles. The analyzer must pass it through unchanged: commit 297f89e
 * converted it again as if it were km, so a 9:00/mi runner was shown to the LLM at about 14:29/mi.
 */
@ExtendWith(MockitoExtension.class)
class RunAnalysisServiceUnitsTest {

    private static final String AI_JSON = """
            {"summary":"ok","insights":[{"category":"Volume","observation":"o","recommendation":"r"}],
             "recommendations":["a","b"],"riskFlags":[],"confidenceScore":80}
            """;

    @Mock
    private AiProviderChain aiProviderChain;

    @Mock
    private RagStorageService ragStorageService;

    @Mock
    private RunAnalysisEventPublisher eventPublisher;

    private RunAnalysisServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new RunAnalysisServiceImpl(aiProviderChain, ragStorageService, new ObjectMapper(), eventPublisher);
        when(aiProviderChain.call(anyString(), anyString())).thenReturn(AI_JSON);
        when(ragStorageService.storeAnalysis(anyList(), any(), anyString(), anyString()))
                .thenReturn(RunAnalysisDocument.builder().documentId(UUID.randomUUID()).build());
    }

    @Test
    void milesFromRunsAppArePassedThroughUnchanged() {
        RunAnalysisResponse response = service.analyzeRuns(List.of(
                run("A1", "5.00", "00:45:00"),
                run("A2", "13.10", "02:00:00")), true);

        assertThat(response.getMetrics().getTotalDistanceMiles()).isEqualTo(18.10);
        // 165 minutes over 18.10 mi
        assertThat(response.getMetrics().getAveragePaceMinPerMile()).isEqualTo(9.12);

        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(aiProviderChain).call(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue())
                .contains("- Distance: 5.00 mi")
                .contains("- Distance: 13.10 mi")
                .contains("- Total distance: 18.10 mi")
                .doesNotContain("3.11 mi");
    }

    @Test
    void nineMinuteMilePaceStaysNineMinutes() {
        RunAnalysisResponse response = service.analyzeRuns(List.of(run("A1", "5.00", "00:45:00")), true);

        assertThat(response.getMetrics().getAveragePaceMinPerMile()).isEqualTo(9.0);
        verify(ragStorageService).storeAnalysis(anyList(), eq(response), anyString(), anyString());
    }

    private static GarminRunDataDTO run(String id, String miles, String elapsed) {
        return GarminRunDataDTO.builder()
                .activityId(id)
                .activityDate("2026-11-2" + id.charAt(1))
                .activityType("running")
                .activityName("Run " + id)
                .distance(miles)
                .elapsedTime(elapsed)
                .maxHeartRate("170")
                .calories("600")
                .build();
    }
}
