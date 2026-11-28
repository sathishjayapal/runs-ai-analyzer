package me.sathish.runs_ai_analyzer.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RunAnalysisRequest {

    @NotEmpty(message = "At least one run data entry is required")
    @Valid
    private List<GarminRunDataDTO> runs;

    /**
     * When true, bypasses RAG cache and forces a fresh LLM analysis.
     * Default is false (use cache if available).
     */
    @Builder.Default
    private Boolean forceRefresh = false;

    /**
     * Optional: the non-run activities (strength, elliptical, cycling...) from the same window as {@link #runs}.
     * They are not analyzed as runs; the prompt lists them so the model knows what the runner already does
     * instead of recommending it as something new. Not validated: it is context only, and one odd session
     * must not fail the whole analysis with a 400.
     */
    private List<GarminRunDataDTO> crossTraining;

    public List<GarminRunDataDTO> getCrossTrainingOrEmpty() {
        return crossTraining == null ? List.of() : crossTraining;
    }

    public boolean isForceRefresh() {
        return forceRefresh != null && forceRefresh;
    }
}
