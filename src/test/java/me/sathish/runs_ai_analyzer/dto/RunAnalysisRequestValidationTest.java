package me.sathish.runs_ai_analyzer.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Cross-training is prompt context only: an odd session must not reject the whole analysis request. */
class RunAnalysisRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void malformedCrossTrainingDoesNotFailTheRequest() {
        RunAnalysisRequest request = RunAnalysisRequest.builder()
                .runs(List.of(GarminRunDataDTO.builder().activityId("1").activityDate("2026-11-26T08:31:44")
                        .activityType("running").activityName("Fitchburg Running").distance("6.30")
                        .elapsedTime("01:12:00").build()))
                .crossTraining(List.of(GarminRunDataDTO.builder().activityType("yoga").elapsedTime("25 min").build()))
                .build();

        assertThat(validator.validate(request)).isEmpty();
        assertThat(request.getCrossTrainingOrEmpty()).hasSize(1);
    }

    @Test
    void missingCrossTrainingIsAnEmptyList() {
        assertThat(RunAnalysisRequest.builder().runs(List.of()).build().getCrossTrainingOrEmpty()).isEmpty();
    }
}
