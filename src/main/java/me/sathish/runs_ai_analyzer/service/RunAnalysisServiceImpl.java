package me.sathish.runs_ai_analyzer.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import me.sathish.runs_ai_analyzer.dto.AiStructuredAnalysis;
import me.sathish.runs_ai_analyzer.dto.GarminRunDataDTO;
import me.sathish.runs_ai_analyzer.dto.RunAnalysisResponse;
import me.sathish.runs_ai_analyzer.dto.RunAnalysisResponse.PerformanceMetrics;
import me.sathish.runs_ai_analyzer.dto.RunAnalysisResponse.RunInsight;
import me.sathish.runs_ai_analyzer.entity.RunAnalysisDocument;
import me.sathish.runs_ai_analyzer.entity.RunJournalEntry;
import me.sathish.runs_ai_analyzer.repository.RunJournalEntryRepository;
import me.sathish.runs_ai_analyzer.service.ai.AiProviderChain;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.Map;

@Service
@Slf4j
public class RunAnalysisServiceImpl implements RunAnalysisService {

    private static final String SYSTEM_PROMPT = """
            You are an expert running coach and sports analyst.
            Analyze the provided Garmin running data and return valid JSON only.

            Requirements:
            - Use this exact schema:
              {
                "summary": "string",
                "insights": [
                  {
                    "category": "string",
                    "observation": "string",
                    "recommendation": "string"
                  }
                ],
                "recommendations": ["string"],
                "riskFlags": ["string"],
                "confidenceScore": 0
              }
            - Return between 2 and 5 insights.
            - Return between 2 and 5 recommendations.
            - Use an empty array for riskFlags when there are no clear concerns.
            - confidenceScore must be an integer from 0 to 100.
            - Do not wrap the JSON in markdown code fences.
            - Base your analysis only on the supplied running data and derived metrics.
            - "About the runner" outranks any general training advice. Never recommend what it rules out.
            - Ground every insight in the data: name the dates, runs or weeks it comes from and quote their numbers.
            - Use the numbers under "Computed guide" as given; do not recompute them.
            - Next week's total running distance must not exceed the "Next-week ceiling".
            - Recommendations must be things the runner can act on: which days to run, how far or how long at
              easy effort, where the long run goes, rest days, and when to hold back.
            - Runs marked [likely race] are races. Read the lighter weeks before and after a race as taper and
              recovery, not as inconsistency.
            - Session names such as Tempo, Hills or Intervals come from a plan template. They do not show how
              hard a run was; judge runs by distance, time and date only.
            - Paces are elapsed time and include stops. Do not judge fitness, effort or improvement from pace.
            - Heart rate is each run's maximum only. Do not infer zones, average effort or fitness from it.
              Ignore calories.
            - The cross-training listed is already part of the runner's week. Build on it; do not recommend it
              as something new.
            - Use the journal entries (feel, effort, body notes) when you judge recovery and injury risk; if one
              mentions pain or injury, recommend holding volume until it settles.
            - "Next week" means the week after Today.
            - Skip generic advice (nutrition, hydration, sleep, heart-rate monitoring, strength programs).
            """;

    // runs-app stores and sends distance in miles (GarminCsvParser -> distanceMiles); it is used as-is.
    // Converting it again (commit 297f89e) shrank every run to 62% and made every pace 1.6x too slow.

    private final AiProviderChain aiProviderChain;
    private final RagStorageService ragStorageService;
    private final ObjectMapper objectMapper;
    private final RunAnalysisEventPublisher eventPublisher;
    private final RunJournalEntryRepository journalRepository;
    private Clock clock = Clock.systemDefaultZone();

    @Value("${analysis.athlete-profile:}")
    private String athleteProfile = "";

    private static final Pattern LIKELY_RACE = Pattern.compile("(?i)(marathon|half|race|\\b5k\\b|\\b10k\\b)");
    private static final int MAX_JOURNAL_CHARS = 240;

    public RunAnalysisServiceImpl(
            AiProviderChain aiProviderChain,
            RagStorageService ragStorageService,
            ObjectMapper objectMapper,
            RunAnalysisEventPublisher eventPublisher,
            RunJournalEntryRepository journalRepository) {
        this.aiProviderChain = aiProviderChain;
        this.ragStorageService = ragStorageService;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.journalRepository = journalRepository;
    }

    /** Tests pin "today" so the prompt (and its cache key) is reproducible. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    void setAthleteProfile(String athleteProfile) {
        this.athleteProfile = athleteProfile;
    }

    @Override
    public RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs) {
        return analyzeRuns(runs, false);
    }

    @Override
    public RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs, boolean forceRefresh) {
        return analyzeRuns(runs, List.of(), forceRefresh);
    }

    @Override
    public RunAnalysisResponse analyzeRuns(List<GarminRunDataDTO> runs, List<GarminRunDataDTO> crossTraining,
                                           boolean forceRefresh) {
        log.debug("Analyzing {} run(s) with {} cross-training session(s), forceRefresh={}",
                runs.size(), crossTraining == null ? 0 : crossTraining.size(), forceRefresh);

        if (!containsRunData(runs)) {
            RunAnalysisResponse response = RunAnalysisResponse.builder()
                    .containsRunData(false)
                    .summary("No running activity data found in the provided dataset.")
                    .insights(List.of())
                    .recommendations(List.of())
                    .riskFlags(List.of())
                    .analyzedAt(Instant.now())
                    .build();
            eventPublisher.publishAnalysisCompleted(response, List.of());
            return response;
        }

        List<GarminRunDataDTO> runningActivities = runs.stream()
                .filter(run -> "running".equalsIgnoreCase(run.getActivityType()))
                .toList();

        List<GarminRunDataDTO> otherActivities = new ArrayList<>();
        runs.stream().filter(run -> !"running".equalsIgnoreCase(run.getActivityType())).forEach(otherActivities::add);
        if (crossTraining != null) {
            crossTraining.stream().filter(run -> !"running".equalsIgnoreCase(run.getActivityType())).forEach(otherActivities::add);
        }

        String queryText = formatRunDataForAi(runningActivities);
        PerformanceMetrics metrics = calculateMetrics(runningActivities);
        String userPrompt = buildUserPrompt(metrics, runningActivities, otherActivities, queryText);
        String cacheKey = buildCacheKey(SYSTEM_PROMPT, userPrompt);

        if (!forceRefresh) {
            RunAnalysisResponse cachedResponse = tryGetCachedAnalysis(cacheKey, runningActivities);
            if (cachedResponse != null) {
                eventPublisher.publishAnalysisCompleted(cachedResponse, runningActivities);
                return cachedResponse;
            }
        }

        log.info("Generating fresh AI analysis for {} runs (forceRefresh={})", runningActivities.size(), forceRefresh);
        String aiAnalysis = aiProviderChain.call(SYSTEM_PROMPT, userPrompt);
        AiStructuredAnalysis structuredAnalysis = toStructuredAnalysis(aiAnalysis, metrics, runningActivities);

        RunAnalysisResponse response = RunAnalysisResponse.builder()
                .containsRunData(true)
                .summary(structuredAnalysis.getSummary())
                .insights(defaultInsights(structuredAnalysis.getInsights()))
                .recommendations(defaultStrings(structuredAnalysis.getRecommendations()))
                .riskFlags(defaultStrings(structuredAnalysis.getRiskFlags()))
                .confidenceScore(normalizeConfidence(structuredAnalysis.getConfidenceScore()))
                .metrics(metrics)
                .rawAnalysis(aiAnalysis)
                .analyzedAt(Instant.now())
                .cachedResult(false)
                .build();

        RunAnalysisDocument savedDocument = storeAnalysisInRag(runningActivities, response, queryText, cacheKey);
        if (savedDocument != null) {
            response.setDocumentId(savedDocument.getDocumentId());
        }

        eventPublisher.publishAnalysisCompleted(response, runningActivities);
        return response;
    }

    /**
     * Exact-match cache key: SHA-256 over the full LLM input. A new run, an edited run,
     * or a prompt change all produce a different key, so stale analyses are never reused.
     */
    static String buildCacheKey(String systemPrompt, String userPrompt) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(systemPrompt.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(userPrompt.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private RunAnalysisResponse tryGetCachedAnalysis(String cacheKey, List<GarminRunDataDTO> runs) {
        try {
            var cachedDoc = ragStorageService.findCachedAnalysis(cacheKey);
            if (cachedDoc.isPresent()) {
                log.info("Using cached RAG analysis (documentId={})", cachedDoc.get().getDocumentId());
                return convertCachedDocumentToResponse(cachedDoc.get(), runs);
            }
        } catch (Exception e) {
            log.warn("Error checking RAG cache: {}. Proceeding with fresh analysis.", e.getMessage());
        }
        return null;
    }

    private RunAnalysisResponse convertCachedDocumentToResponse(RunAnalysisDocument cachedDoc, List<GarminRunDataDTO> runs) {
        Map<String, Object> metadata = cachedDoc.getMetadata() != null ? cachedDoc.getMetadata() : Map.of();

        PerformanceMetrics metrics = PerformanceMetrics.builder()
                .totalRuns(readInt(metadata, "totalRuns", cachedDoc.getTotalRuns() != null ? cachedDoc.getTotalRuns() : runs.size()))
                .totalDistanceMiles(readDouble(metadata, "totalDistanceMiles", cachedDoc.getTotalDistanceMiles() != null ? cachedDoc.getTotalDistanceMiles() : 0.0))
                .totalDuration(readString(metadata, "totalDuration"))
                .averagePaceMinPerMile(readNullableDouble(metadata, "averagePace"))
                .averageHeartRate(readNullableInt(metadata, "averageHeartRate"))
                .totalCalories(readNullableInt(metadata, "totalCalories"))
                .build();

        return RunAnalysisResponse.builder()
                .documentId(cachedDoc.getDocumentId())
                .containsRunData(true)
                .summary(readString(metadata, "structuredSummary", cachedDoc.getSummary()))
                .insights(readInsights(metadata.get("insights")))
                .recommendations(readStringList(metadata.get("recommendations")))
                .riskFlags(readStringList(metadata.get("riskFlags")))
                .confidenceScore(readNullableInt(metadata, "confidenceScore"))
                .metrics(metrics)
                .rawAnalysis(cachedDoc.getAnalysisContent())
                .analyzedAt(Instant.now())
                .cachedResult(true)
                .build();
    }

    private RunAnalysisDocument storeAnalysisInRag(List<GarminRunDataDTO> runs, RunAnalysisResponse response,
                                                   String queryText, String cacheKey) {
        try {
            RunAnalysisDocument saved = ragStorageService.storeAnalysis(runs, response, queryText, cacheKey);
            log.info("Stored analysis in RAG database for {} runs", runs.size());
            return saved;
        } catch (Exception e) {
            log.warn("Failed to store analysis in RAG database: {}. Continuing without storage.", e.getMessage());
            return null;
        }
    }

    @Override
    public boolean containsRunData(List<GarminRunDataDTO> runs) {
        return runs.stream().anyMatch(run -> "running".equalsIgnoreCase(run.getActivityType()));
    }

    private String buildUserPrompt(PerformanceMetrics metrics, List<GarminRunDataDTO> runs,
                                   List<GarminRunDataDTO> crossTraining, String runDataSummary) {
        LocalDate today = LocalDate.now(clock);
        LocalDate first = runs.stream().map(r -> day(r.getActivityDate())).filter(java.util.Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(today);
        LocalDate last = runs.stream().map(r -> day(r.getActivityDate())).filter(java.util.Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(today);
        List<GarminRunDataDTO> crossInWindow = crossTraining.stream()
                .filter(r -> {
                    LocalDate d = day(r.getActivityDate());
                    return d != null && !d.isBefore(first) && !d.isAfter(today);
                })
                .sorted(Comparator.comparing(GarminRunDataDTO::getActivityDate))
                .toList();

        return """
                Please analyze this runner's recent training.

                Today: %s
                Window: %s to %s (%d days), %d runs
                %s
                Derived metrics:
                %s
                Computed guide (use these numbers as given):
                %s
                Weekly volume (weeks start Monday):
                %s
                Runs, oldest first:
                %s
                Cross-training in the same window:
                %s
                Journal entries in the same window:
                %s
                """.formatted(
                label(today), first, last, ChronoUnit.DAYS.between(first, last) + 1, runs.size(),
                athleteProfile == null || athleteProfile.isBlank() ? "" : "\nAbout the runner:\n" + athleteProfile.strip() + "\n",
                formatMetricsForPrompt(metrics),
                formatGuide(runs, today),
                formatWeeks(runs, crossInWindow),
                runDataSummary,
                formatCrossTraining(crossInWindow),
                formatJournal(first, today));
    }

    private static LocalDate day(String activityDate) {
        if (activityDate == null || activityDate.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(activityDate.substring(0, 10));
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static String label(LocalDate date) {
        return date.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.US) + " " + date;
    }

    private static boolean isLikelyRace(GarminRunDataDTO run) {
        return run.getActivityName() != null && LIKELY_RACE.matcher(run.getActivityName()).find();
    }

    /** Numbers the coach needs for easy-effort planning, worked out here so the model does no arithmetic. */
    private String formatGuide(List<GarminRunDataDTO> runs, LocalDate today) {
        LocalDate thisWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        TreeMap<LocalDate, double[]> weeks = new TreeMap<>(); // runs, miles
        for (GarminRunDataDTO run : runs) {
            LocalDate d = day(run.getActivityDate());
            if (d == null) continue;
            double[] w = weeks.computeIfAbsent(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), k -> new double[2]);
            w[0]++;
            w[1] += parseDouble(run.getDistance());
        }
        StringBuilder sb = new StringBuilder();

        weeks.headMap(thisWeek, false).descendingMap().entrySet().stream()
                .filter(e -> e.getValue()[0] > 0)
                .findFirst()
                .ifPresentOrElse(e -> sb
                                .append("- Most recent complete week with runs: week of ").append(e.getKey()).append(", ")
                                .append(String.format("%.2f", e.getValue()[1])).append(" mi\n")
                                .append("- Next-week ceiling (+10%): ").append(String.format("%.2f", e.getValue()[1] * 1.10)).append(" mi\n"),
                        () -> sb.append("- No complete week with runs yet: keep next week short and easy\n"));

        double runs4 = 0, miles4 = 0;
        for (int i = 1; i <= 4; i++) {
            double[] w = weeks.getOrDefault(thisWeek.minusWeeks(i), new double[2]);
            runs4 += w[0];
            miles4 += w[1];
        }
        sb.append("- Last 4 complete weeks: ").append(String.format("%.1f", runs4 / 4)).append(" runs and ")
                .append(String.format("%.2f", miles4 / 4)).append(" mi a week on average\n");

        LocalDate fourWeeksAgo = today.minusDays(27);
        runs.stream()
                .filter(r -> !isLikelyRace(r))
                .filter(r -> {
                    LocalDate d = day(r.getActivityDate());
                    return d != null && !d.isBefore(fourWeeksAgo);
                })
                .max(Comparator.comparingDouble(r -> parseDouble(r.getDistance())))
                .ifPresent(r -> sb.append("- Longest non-race run in the last 4 weeks: ")
                        .append(String.format("%.2f", parseDouble(r.getDistance()))).append(" mi (")
                        .append(label(day(r.getActivityDate()))).append(")\n"));

        runs.stream()
                .filter(RunAnalysisServiceImpl::isLikelyRace)
                .filter(r -> day(r.getActivityDate()) != null)
                .max(Comparator.comparing(r -> day(r.getActivityDate())))
                .ifPresent(r -> sb.append("- Days since the last race: ")
                        .append(ChronoUnit.DAYS.between(day(r.getActivityDate()), today)).append(" (")
                        .append(label(day(r.getActivityDate()))).append(", ").append(r.getActivityName()).append(")\n"));
        return sb.toString();
    }

    private String formatWeeks(List<GarminRunDataDTO> runs, List<GarminRunDataDTO> crossTraining) {
        TreeMap<LocalDate, double[]> weeks = new TreeMap<>(); // runs, miles, long run, cross sessions, cross minutes
        for (GarminRunDataDTO run : runs) {
            LocalDate d = day(run.getActivityDate());
            if (d == null) continue;
            double[] w = weeks.computeIfAbsent(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), k -> new double[5]);
            double miles = parseDouble(run.getDistance());
            w[0]++;
            w[1] += miles;
            w[2] = Math.max(w[2], miles);
        }
        for (GarminRunDataDTO session : crossTraining) {
            LocalDate d = day(session.getActivityDate());
            if (d == null) continue;
            double[] w = weeks.computeIfAbsent(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), k -> new double[5]);
            w[3]++;
            w[4] += parseTimeToSeconds(session.getElapsedTime()) / 60.0;
        }
        if (weeks.isEmpty()) {
            return "- None\n";
        }
        // Every week from the first to this one, so a week off (race recovery, illness) shows as 0, not as a gap.
        LocalDate thisWeek = LocalDate.now(clock).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate lastWeek = weeks.lastKey().isAfter(thisWeek) ? weeks.lastKey() : thisWeek;
        StringBuilder sb = new StringBuilder();
        for (LocalDate monday = weeks.firstKey(); !monday.isAfter(lastWeek); monday = monday.plusWeeks(1)) {
            double[] w = weeks.getOrDefault(monday, new double[5]);
            sb.append("- Week of ").append(monday).append(monday.equals(thisWeek) ? " (in progress)" : "").append(": ")
                    .append((int) w[0]).append(w[0] == 1 ? " run, " : " runs, ")
                    .append(String.format("%.2f", w[1])).append(" mi");
            if (w[0] > 0) {
                sb.append(", long run ").append(String.format("%.2f", w[2])).append(" mi");
            }
            if (w[3] > 0) {
                sb.append("; cross-training %d session%s, %d min".formatted((int) w[3], w[3] == 1 ? "" : "s", Math.round(w[4])));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String formatCrossTraining(List<GarminRunDataDTO> sessions) {
        if (sessions.isEmpty()) {
            return "- None recorded\n";
        }
        StringBuilder sb = new StringBuilder();
        for (GarminRunDataDTO s : sessions) {
            LocalDate d = day(s.getActivityDate());
            sb.append("- ").append(d != null ? label(d) : s.getActivityDate())
                    .append(" · ").append(s.getActivityType())
                    .append(" · ").append(s.getActivityName())
                    .append(" · ").append(Math.round(parseTimeToSeconds(s.getElapsedTime()) / 60.0)).append(" min");
            if (s.getMaxHeartRate() != null) {
                sb.append(" · max HR ").append(s.getMaxHeartRate());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String formatJournal(LocalDate from, LocalDate to) {
        List<RunJournalEntry> entries;
        try {
            entries = journalRepository == null ? List.of()
                    : journalRepository.findByEntryDateBetweenOrderByEntryDateAsc(from, to);
        } catch (Exception e) {
            log.warn("Could not read journal entries for the prompt: {}", e.getMessage());
            entries = List.of();
        }
        if (entries == null || entries.isEmpty()) {
            return "- None\n";
        }
        StringBuilder sb = new StringBuilder();
        for (RunJournalEntry e : entries) {
            sb.append("- ").append(e.getEntryDate() != null ? label(e.getEntryDate()) : "undated");
            if (e.getFeel() != null) sb.append(" · feel ").append(e.getFeel());
            if (e.getPerceivedEffort() != null) sb.append(" · effort ").append(e.getPerceivedEffort()).append("/10");
            if (e.getBodyNotes() != null && !e.getBodyNotes().isBlank()) sb.append(" · body: ").append(shorten(e.getBodyNotes()));
            if (e.getNarrative() != null && !e.getNarrative().isBlank()) sb.append(" · ").append(shorten(e.getNarrative()));
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String shorten(String text) {
        String flat = text.strip().replaceAll("\\s+", " ");
        return flat.length() <= MAX_JOURNAL_CHARS ? flat : flat.substring(0, MAX_JOURNAL_CHARS) + "…";
    }

    private AiStructuredAnalysis toStructuredAnalysis(String aiAnalysis, PerformanceMetrics metrics, List<GarminRunDataDTO> runs) {
        try {
            return sanitizeStructuredAnalysis(parseStructuredAnalysis(aiAnalysis), metrics, runs);
        } catch (Exception ex) {
            log.warn("Failed to parse structured AI response. Falling back to deterministic insights: {}", ex.getMessage());
            return buildFallbackAnalysis(metrics, runs);
        }
    }

    private AiStructuredAnalysis parseStructuredAnalysis(String aiAnalysis) throws JsonProcessingException {
        String normalized = aiAnalysis.strip();
        if (normalized.startsWith("```")) {
            normalized = normalized.replaceFirst("^```(?:json)?\\s*", "");
            normalized = normalized.replaceFirst("\\s*```$", "");
        }

        try {
            return objectMapper.readValue(normalized, AiStructuredAnalysis.class);
        } catch (JsonProcessingException ex) {
            int firstBrace = normalized.indexOf('{');
            int lastBrace = normalized.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                String jsonOnly = normalized.substring(firstBrace, lastBrace + 1);
                return objectMapper.readValue(jsonOnly, AiStructuredAnalysis.class);
            }
            throw ex;
        }
    }

    private AiStructuredAnalysis sanitizeStructuredAnalysis(
            AiStructuredAnalysis analysis,
            PerformanceMetrics metrics,
            List<GarminRunDataDTO> runs) {

        List<RunInsight> insights = defaultInsights(analysis.getInsights());
        if (insights.isEmpty()) {
            insights = buildFallbackAnalysis(metrics, runs).getInsights();
        }

        String summary = analysis.getSummary();
        if (summary == null || summary.isBlank()) {
            summary = generateSummary(metrics);
        }

        return AiStructuredAnalysis.builder()
                .summary(summary)
                .insights(insights)
                .recommendations(defaultStrings(analysis.getRecommendations()))
                .riskFlags(defaultStrings(analysis.getRiskFlags()))
                .confidenceScore(normalizeConfidence(analysis.getConfidenceScore()))
                .build();
    }

    private AiStructuredAnalysis buildFallbackAnalysis(PerformanceMetrics metrics, List<GarminRunDataDTO> runs) {
        List<RunInsight> insights = new ArrayList<>();
        insights.add(RunInsight.builder()
                .category("Volume")
                .observation("Analyzed %d running activities covering %.2f mi.".formatted(
                        metrics.getTotalRuns(), metrics.getTotalDistanceMiles()))
                .recommendation("Keep weekly volume steady before increasing distance or intensity.")
                .build());

        if (metrics.getAveragePaceMinPerMile() != null) {
            insights.add(RunInsight.builder()
                    .category("Pace")
                    .observation("Average pace across the analyzed block was %.2f min/mi.".formatted(
                            metrics.getAveragePaceMinPerMile()))
                    .recommendation("Review your easiest sessions and keep them controlled enough to support recovery.")
                    .build());
        }

        if (metrics.getAverageHeartRate() != null) {
            insights.add(RunInsight.builder()
                    .category("Effort")
                    .observation("Average max heart rate across runs was %d bpm.".formatted(metrics.getAverageHeartRate()))
                    .recommendation("Compare heart-rate drift against pace to spot fatigue or heat impact.")
                    .build());
        }

        List<String> recommendations = new ArrayList<>();
        recommendations.add("Repeat a similar analysis after your next training block to compare load and recovery.");
        recommendations.add("Tag runs with workout intent so the model can better separate easy, tempo, and interval sessions.");

        List<String> riskFlags = new ArrayList<>();
        if (runs.size() >= 4) {
            riskFlags.add("Verify that your hardest sessions still have easy-day spacing around them.");
        }

        return AiStructuredAnalysis.builder()
                .summary(generateSummary(metrics))
                .insights(insights)
                .recommendations(recommendations)
                .riskFlags(riskFlags)
                .confidenceScore(60)
                .build();
    }

    private String formatRunDataForAi(List<GarminRunDataDTO> runs) {
        StringBuilder sb = new StringBuilder();
        List<GarminRunDataDTO> oldestFirst = runs.stream()
                .sorted(Comparator.comparing(r -> r.getActivityDate() == null ? "" : r.getActivityDate()))
                .toList();
        for (GarminRunDataDTO run : oldestFirst) {
            LocalDate d = day(run.getActivityDate());
            double miles = parseDouble(run.getDistance());
            long seconds = parseTimeToSeconds(run.getElapsedTime());
            sb.append("- ").append(d != null ? label(d) : run.getActivityDate())
                    .append(" · ").append(run.getActivityName());
            if (isLikelyRace(run)) {
                sb.append(" [likely race]");
            }
            sb.append(" · ").append(String.format("%.2f", miles)).append(" mi")
                    .append(" · ").append(run.getElapsedTime());
            if (miles > 0 && seconds > 0) {
                sb.append(" · ").append(pace(seconds / 60.0 / miles)).append("/mi");
            }
            if (run.getMaxHeartRate() != null) {
                sb.append(" · max HR ").append(run.getMaxHeartRate());
            }
            if (run.getActivityDescription() != null && !run.getActivityDescription().isBlank()) {
                sb.append(" · notes: ").append(shorten(run.getActivityDescription()));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String pace(double minutesPerMile) {
        long whole = (long) minutesPerMile;
        long secs = Math.round((minutesPerMile - whole) * 60);
        if (secs == 60) {
            whole++;
            secs = 0;
        }
        return whole + ":" + (secs < 10 ? "0" : "") + secs;
    }

    private String formatMetricsForPrompt(PerformanceMetrics metrics) {
        return """
                - Total runs: %d
                - Total distance: %.2f mi
                - Total duration: %s
                - Average pace: %s min/mi
                - Average max heart rate: %s bpm
                - Total calories: %s
                """.formatted(
                metrics.getTotalRuns(),
                metrics.getTotalDistanceMiles(),
                metrics.getTotalDuration(),
                metrics.getAveragePaceMinPerMile() != null ? metrics.getAveragePaceMinPerMile() : "n/a",
                metrics.getAverageHeartRate() != null ? metrics.getAverageHeartRate() : "n/a",
                metrics.getTotalCalories() != null ? metrics.getTotalCalories() : "n/a");
    }

    private PerformanceMetrics calculateMetrics(List<GarminRunDataDTO> runs) {
        double totalDistanceMiles = runs.stream()
                .mapToDouble(r -> parseDouble(r.getDistance()))
                .sum();

        long totalSeconds = runs.stream()
                .mapToLong(r -> parseTimeToSeconds(r.getElapsedTime()))
                .sum();

        Double avgPaceMinPerMile = totalDistanceMiles > 0 ? (totalSeconds / 60.0) / totalDistanceMiles : null;

        Integer avgHr = runs.stream()
                .filter(r -> r.getMaxHeartRate() != null)
                .mapToInt(r -> parseInt(r.getMaxHeartRate()))
                .average()
                .stream()
                .mapToInt(d -> (int) Math.round(d))
                .findFirst()
                .orElse(0);

        int totalCalories = runs.stream()
                .filter(r -> r.getCalories() != null)
                .mapToInt(r -> parseInt(r.getCalories()))
                .sum();

        return PerformanceMetrics.builder()
                .totalRuns(runs.size())
                .totalDistanceMiles(round(totalDistanceMiles))
                .totalDuration(formatSecondsToTime(totalSeconds))
                .averagePaceMinPerMile(avgPaceMinPerMile != null ? round(avgPaceMinPerMile) : null)
                .averageHeartRate(avgHr > 0 ? avgHr : null)
                .totalCalories(totalCalories > 0 ? totalCalories : null)
                .build();
    }

    private String generateSummary(PerformanceMetrics metrics) {
        return "Analysis of %d running activities covering %.2f mi in %s. Average pace: %s min/mi."
                .formatted(
                        metrics.getTotalRuns(),
                        metrics.getTotalDistanceMiles(),
                        metrics.getTotalDuration(),
                        metrics.getAveragePaceMinPerMile() != null ? metrics.getAveragePaceMinPerMile() : "n/a");
    }

    private List<RunInsight> defaultInsights(List<RunInsight> insights) {
        return insights == null ? List.of() : insights.stream()
                .filter(insight -> insight.getCategory() != null || insight.getObservation() != null || insight.getRecommendation() != null)
                .toList();
    }

    private List<String> defaultStrings(List<String> values) {
        return values == null ? List.of() : values.stream()
                .filter(value -> value != null && !value.isBlank())
                .toList();
    }

    private Integer normalizeConfidence(Integer confidenceScore) {
        if (confidenceScore == null) {
            return null;
        }
        return Math.max(0, Math.min(confidenceScore, 100));
    }

    private List<RunInsight> readInsights(Object rawValue) {
        if (rawValue == null) {
            return List.of();
        }
        return objectMapper.convertValue(
                rawValue,
                objectMapper.getTypeFactory().constructCollectionType(List.class, RunInsight.class));
    }

    private List<String> readStringList(Object rawValue) {
        if (rawValue == null) {
            return List.of();
        }
        return objectMapper.convertValue(
                rawValue,
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
    }

    private String readString(Map<String, Object> metadata, String key) {
        return readString(metadata, key, null);
    }

    private String readString(Map<String, Object> metadata, String key, String defaultValue) {
        Object value = metadata.get(key);
        return value != null ? String.valueOf(value) : defaultValue;
    }

    private Integer readInt(Map<String, Object> metadata, String key, Integer defaultValue) {
        Object value = metadata.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    private Integer readNullableInt(Map<String, Object> metadata, String key) {
        return readInt(metadata, key, null);
    }

    private Double readDouble(Map<String, Object> metadata, String key, Double defaultValue) {
        Object value = metadata.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    private Double readNullableDouble(Map<String, Object> metadata, String key) {
        return readDouble(metadata, key, null);
    }

    private double parseDouble(String value) {
        try {
            return value != null ? Double.parseDouble(value) : 0.0;
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private int parseInt(String value) {
        try {
            return value != null ? Integer.parseInt(value) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private long parseTimeToSeconds(String time) {
        if (time == null || !time.matches("\\d{2}:\\d{2}:\\d{2}")) {
            return 0;
        }
        String[] parts = time.split(":");
        return Long.parseLong(parts[0]) * 3600 + Long.parseLong(parts[1]) * 60 + Long.parseLong(parts[2]);
    }

    private String formatSecondsToTime(long totalSeconds) {
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        return "%02d:%02d:%02d".formatted(hours, minutes, seconds);
    }

    private double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
