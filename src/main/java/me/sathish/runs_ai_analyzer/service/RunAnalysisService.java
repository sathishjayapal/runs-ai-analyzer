package me.sathish.runs_ai_analyzer.service;

import me.sathish.runs_ai_analyzer.dto.GarminRunDataDTO;
import me.sathish.runs_ai_analyzer.dto.RunAnalysisResponse;

import java.util.List;

public interface RunAnalysisService {

    RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs);

    RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs, boolean forceRefresh);

    /** As above, with the cross-training from the same window listed in the prompt for context. */
    RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs, List<GarminRunDataDTO> crossTraining, boolean forceRefresh);

    boolean containsRunData(List<GarminRunDataDTO> runs);
}
