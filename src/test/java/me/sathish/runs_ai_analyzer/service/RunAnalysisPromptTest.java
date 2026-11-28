package me.sathish.runs_ai_analyzer.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import me.sathish.runs_ai_analyzer.dto.GarminRunDataDTO;
import me.sathish.runs_ai_analyzer.entity.RunAnalysisDocument;
import me.sathish.runs_ai_analyzer.entity.RunJournalEntry;
import me.sathish.runs_ai_analyzer.repository.RunJournalEntryRepository;
import me.sathish.runs_ai_analyzer.service.ai.AiProviderChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The analysis prompt has to carry what a coach would need: today's date, weekly structure, which runs were
 * races, what cross-training is already done and what the journal says. Without them the model gave generic
 * advice, such as recommending strength training to someone who already does it twice a week.
 */
@ExtendWith(MockitoExtension.class)
class RunAnalysisPromptTest {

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

    @Mock
    private RunJournalEntryRepository journalRepository;

    private RunAnalysisServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new RunAnalysisServiceImpl(aiProviderChain, ragStorageService, new ObjectMapper(), eventPublisher,
                journalRepository);
        service.setClock(Clock.fixed(LocalDate.of(2026, 11, 27).atStartOfDay(ZoneId.of("America/Chicago")).toInstant(),
                ZoneId.of("America/Chicago")));
        when(aiProviderChain.call(anyString(), anyString())).thenReturn(AI_JSON);
        when(ragStorageService.storeAnalysis(anyList(), any(), anyString(), anyString()))
                .thenReturn(RunAnalysisDocument.builder().documentId(UUID.randomUUID()).build());
    }

    @Test
    void promptCarriesDatesWeeksRacesCrossTrainingAndJournal() {
        when(journalRepository.findByEntryDateBetweenOrderByEntryDateAsc(LocalDate.of(2026, 10, 18), LocalDate.of(2026, 11, 27)))
                .thenReturn(List.of(RunJournalEntry.builder()
                        .entryDate(LocalDate.of(2026, 11, 26))
                        .feel(RunJournalEntry.Feel.ROUGH)
                        .perceivedEffort((short) 7)
                        .bodyNotes("Sprained my hand, skipped stretching")
                        .build()));

        // newest first, as the page sends them
        List<GarminRunDataDTO> runs = List.of(
                run("2026-11-26T08:31:44", "Fitchburg Running", "6.30", "01:12:00"),
                run("2026-11-01T08:00:40", "Albuquerque - Albuquerque Marathon (Half Marathon)", "13.09", "02:37:18"),
                run("2026-10-18T08:27:13", "Des Moines - IMT Des Moines Marathon", "13.30", "02:20:54"));
        List<GarminRunDataDTO> crossTraining = List.of(
                other("2026-11-23T20:40:16", "strength_training", "Strength", "00:25:24"),
                other("2026-11-20T06:47:45", "elliptical", "Elliptical", "00:19:32"),
                other("2026-09-01T20:33:13", "strength_training", "Strength", "00:31:56")); // before the window

        service.setAthleteProfile("Cannot do tempo, interval, hill-repeat or other speed work.");
        service.analyzeRuns(runs, crossTraining, true);

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(aiProviderChain).call(system.capture(), prompt.capture());
        String p = prompt.getValue();

        assertThat(system.getValue())
                .contains("\"About the runner\" outranks any general training advice")
                .contains("must not exceed the \"Next-week ceiling\"")
                .contains("Do not judge fitness, effort or improvement from pace");
        assertThat(p).contains("About the runner:\nCannot do tempo, interval, hill-repeat or other speed work.\n")
                .contains("- Most recent complete week with runs: week of 2026-10-26, 13.09 mi")
                .contains("- Next-week ceiling (+10%): 14.40 mi")
                .contains("- Last 4 complete weeks: 0.3 runs and 3.27 mi a week on average")
                .contains("- Longest non-race run in the last 4 weeks: 6.30 mi (Thu 2026-11-26)")
                .contains("- Days since the last race: 26 (Sun 2026-11-01, Albuquerque - Albuquerque Marathon (Half Marathon))")
                .doesNotContain("kcal");

        assertThat(p).contains("Today: Fri 2026-11-27")
                .contains("Window: 2026-10-18 to 2026-11-26 (40 days), 3 runs")
                .contains("- Week of 2026-10-12: 1 run, 13.30 mi, long run 13.30 mi")
                .contains("- Week of 2026-10-19: 0 runs, 0.00 mi\n")
                .contains("- Week of 2026-11-02: 0 runs, 0.00 mi\n")
                .contains("- Week of 2026-11-16: 0 runs, 0.00 mi; cross-training 1 session, 20 min")
                .contains("- Week of 2026-11-23 (in progress): 1 run, 6.30 mi, long run 6.30 mi; cross-training 1 session, 25 min")
                .contains("- Sun 2026-10-18 · Des Moines - IMT Des Moines Marathon [likely race] · 13.30 mi · 02:20:54 · 10:36/mi")
                .contains("- Thu 2026-11-26 · Fitchburg Running · 6.30 mi · 01:12:00 · 11:26/mi")
                .contains("- Mon 2026-11-23 · strength_training · Strength · 25 min")
                .contains("- Thu 2026-11-26 · feel ROUGH · effort 7/10 · body: Sprained my hand, skipped stretching")
                .doesNotContain("2026-09-01")
                .doesNotContain("Fitchburg Running [likely race]");
        // oldest first
        String runList = p.substring(p.indexOf("Runs, oldest first:"), p.indexOf("Cross-training in the same window:"));
        assertThat(runList.indexOf("Des Moines")).isLessThan(runList.indexOf("Albuquerque")).isLessThan(runList.indexOf("Fitchburg"));
    }

    @Test
    void crossTrainingIsListedButNotCountedAsRuns() {
        var response = service.analyzeRuns(
                List.of(run("2026-11-26T08:31:44", "Fitchburg Running", "6.30", "01:12:00")),
                List.of(other("2026-11-23T20:40:16", "strength_training", "Strength", "00:25:24")), true);

        assertThat(response.getMetrics().getTotalRuns()).isEqualTo(1);
        assertThat(response.getMetrics().getTotalDistanceMiles()).isEqualTo(6.30);
    }

    @Test
    void noJournalOrCrossTrainingSaysSo() {
        service.analyzeRuns(List.of(run("2026-11-26T08:31:44", "Fitchburg Running", "6.30", "01:12:00")), true);

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(aiProviderChain).call(anyString(), prompt.capture());
        assertThat(prompt.getValue())
                .doesNotContain("About the runner")
                .contains("- No complete week with runs yet: keep next week short and easy")
                .contains("Cross-training in the same window:\n- None recorded")
                .contains("Journal entries in the same window:\n- None");
    }

    private static GarminRunDataDTO run(String date, String name, String miles, String elapsed) {
        return GarminRunDataDTO.builder().activityId(date).activityDate(date).activityType("running")
                .activityName(name).distance(miles).elapsedTime(elapsed).build();
    }

    private static GarminRunDataDTO other(String date, String type, String name, String elapsed) {
        return GarminRunDataDTO.builder().activityId(date).activityDate(date).activityType(type)
                .activityName(name).distance("0.00").elapsedTime(elapsed).build();
    }
}
