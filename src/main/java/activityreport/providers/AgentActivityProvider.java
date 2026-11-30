package activityreport.providers;

import activityreport.config.AppConfig;
import activityreport.model.ActionCategory;
import activityreport.model.Activity;
import activityreport.model.ActivityProvider;
import activityreport.util.ProgressLog;
import activityreport.util.UrlExtractor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.function.Consumer;

public class AgentActivityProvider implements ActivityProvider {
    private final AppConfig.Agent.AgentInstance instance;
    private final List<AppConfig.Project> projects;
    private final List<String> collectedSources;
    private final ObjectReader reader;

    public AgentActivityProvider(AppConfig.Agent.AgentInstance instance, AppConfig config,
                                 ObjectMapper mapper) {
        this.instance = instance;
        this.projects = config.projects().orElse(List.of());
        this.collectedSources = collectedSources(config.providers());
        this.reader = mapper.readerFor(new TypeReference<List<Entry>>() {})
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    private static List<String> collectedSources(AppConfig.Providers providers) {
        final List<String> sources = new ArrayList<>();
        providers.github().filter(AppConfig.Github::enabled).ifPresent(github ->
            github.instances().forEach(instance -> sources.add(
                "GitHub " + instance.name() + " (" + instance.url().orElse("https://api.github.com") + ")")));
        providers.jira().filter(AppConfig.Jira::enabled).ifPresent(jira ->
            jira.instances().forEach(instance -> sources.add(
                "Jira " + instance.name() + " (" + instance.url() + ")")));
        providers.zulip().filter(AppConfig.Zulip::enabled).ifPresent(zulip ->
            zulip.instances().forEach(instance -> sources.add("Zulip (" + instance.url() + ")")));
        return sources;
    }

    @Override
    public String getName() {
        return instance.name();
    }

    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public List<Activity> fetchActivities(Instant startDate, Instant endDate, UrlExtractor urlExtractor) {
        return fetchActivities(startDate, endDate, urlExtractor, System.out::print, System.out::print);
    }

    public List<Activity> fetchActivities(Instant startDate, Instant endDate, UrlExtractor urlExtractor,
                                          Consumer<String> showPrompt, Consumer<String> showRetry) {
        final var console = System.console();
        if (console == null || !console.isTerminal()) {
            ProgressLog.info("Skipping %s because no interactive console is available.", getName());
            return List.of();
        }

        final ZoneId zone = ZoneId.systemDefault();
        final LocalDate firstDay = startDate.atZone(zone).toLocalDate();
        final var end = endDate.atZone(zone);
        final LocalDate lastDay = end.toLocalTime().equals(LocalTime.MIDNIGHT)
            ? end.toLocalDate().minusDays(1) : end.toLocalDate();
        if (lastDay.isBefore(firstDay)) {
            return List.of();
        }

        final String instructions = "Paste the JSON, then press Ctrl+D on a fresh line or enter END on its own line. "
            + "Use either with no JSON to skip.";
        showPrompt.accept(String.format(Locale.ROOT, "Copy this prompt into %s:%n%n%s%n%n%s%n",
            getName(), prompt(firstDay, lastDay, zone), instructions));
        while (true) {
            final StringBuilder response = new StringBuilder();
            String line;
            while ((line = console.readLine()) != null && !line.strip().equals("END")) {
                response.append(line).append('\n');
            }
            if (response.toString().isBlank()) {
                return List.of();
            }

            final String error;
            try {
                return parse(response.toString(), firstDay, lastDay, zone, urlExtractor);
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            } catch (JsonProcessingException e) {
                error = "Expected a JSON array using the fields in the prompt. Check the response and try again.";
            }
            showRetry.accept(String.format(Locale.ROOT, "%s%n%s%n", error, instructions));
        }
    }

    String prompt(LocalDate firstDay, LocalDate lastDay, ZoneId zone) {
        final String sources = instance.sources().stream().distinct()
            .map(source -> source.name().toLowerCase(Locale.ROOT)).collect(Collectors.joining(" and "));
        final StringBuilder prompt = new StringBuilder(String.format(Locale.ROOT,
            "Summarize my substantive work contributions from %s, %s through %s inclusive (%s). "
                + "Skip routine mail and emails from github.com. Merge evidence about the same outcome.%n", sources, firstDay, lastDay, zone));
        if (instance.sources().contains(AppConfig.Agent.Source.CALENDAR)) {
            prompt.append("""
                Review calendar events even when you only have a title, attendee list, or partial transcript.
                Include events with clear evidence of my contribution. Exclude events with clear evidence I did not contribute.
                For each potentially relevant event where my contribution is unclear, identify it by title and date, ask what I contributed, and wait for my answer before producing JSON.
                """);
        }
        if (!collectedSources.isEmpty()) {
            prompt.append("The report already collects activity from ").append(String.join("; ", collectedSources))
                .append(". Skip activities captured by those sources, including emails that only mirror them.\n");
        }
        if (!projects.isEmpty()) {
            prompt.append("Projects: ").append(projects.stream().map(project -> project.name()
                + project.urlPatterns().filter(patterns -> !patterns.isEmpty())
                    .map(patterns -> " (" + String.join(", ", patterns) + ")").orElse(""))
                .collect(Collectors.joining("; "))).append(".\n");
        }
        instance.promptAddition().filter(addition -> !addition.isBlank())
            .ifPresent(addition -> prompt.append(addition.strip()).append('\n'));
        return prompt.append("""
            If details are unclear, ask concise questions only about specific items you found. Never ask me to supply additional activities or a list of my work. If you ask a question, wait for my answer before producing JSON.
            Once clarified, return only a JSON array (or [] if none), one object per contribution:
            {"date":"YYYY-MM-DD","project":null,"category":"DISCUSS","title":"Short title","summary":"What I did and the outcome","url":null}
            Use an exact project name or null, and a direct source URL or null. Categories: CODE (implementation), REVIEW (feedback), DISCUSS (decisions/triage), CHORE (maintenance).
            Use only supported facts and omit unnecessary private details.""").toString();
    }

    List<Activity> parse(String response, LocalDate firstDay, LocalDate lastDay, ZoneId zone,
                         UrlExtractor urlExtractor) throws JsonProcessingException {
        final String json = response.strip()
            .replaceFirst("(?i)^`{3}(?:json)?[ \t]*\\R", "")
            .replaceFirst("\\R[ \t]*`{3}$", "");
        final List<Entry> entries = reader.readValue(json);
        if (entries == null) {
            throw new IllegalArgumentException("Expected a JSON array.");
        }
        final List<Activity> activities = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            try {
                activities.add(toActivity(entries.get(i), firstDay, lastDay, zone, urlExtractor));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Entry " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        return activities;
    }

    private Activity toActivity(Entry entry, LocalDate firstDay, LocalDate lastDay, ZoneId zone,
                                UrlExtractor urlExtractor) {
        if (entry == null || entry.title() == null || entry.title().isBlank()
                || entry.summary() == null || entry.summary().isBlank()) {
            throw new IllegalArgumentException("A title and summary are required.");
        }
        final LocalDate date;
        try {
            date = LocalDate.parse(Objects.requireNonNullElse(entry.date(), ""));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Use a date in YYYY-MM-DD format.");
        }
        if (date.isBefore(firstDay) || date.isAfter(lastDay)) {
            throw new IllegalArgumentException("Date is outside the report window.");
        }
        if (entry.category() == null) {
            throw new IllegalArgumentException("A category is required.");
        }
        final ActionCategory category;
        try {
            category = ActionCategory.valueOf(entry.category());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Use CODE, REVIEW, DISCUSS, or CHORE as the category.");
        }
        if (entry.project() != null && projects.stream().noneMatch(project -> project.name().equals(entry.project()))) {
            throw new IllegalArgumentException("Use a configured project name or null.");
        }
        if (entry.url() != null) {
            final URI uri;
            try {
                uri = URI.create(entry.url());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Use a direct HTTP(S) source URL or null.");
            }
            if (uri.getHost() == null || !("https".equalsIgnoreCase(uri.getScheme())
                    || "http".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Use a direct HTTP(S) source URL or null.");
            }
        }
        final var contentUrls = new LinkedHashSet<String>();
        urlExtractor.extractExternalUrls(entry.summary(), contentUrls);
        return new Activity(getName(), "agent", category, entry.title(), entry.summary(), entry.url(),
            date.atStartOfDay(zone).toInstant(), new ArrayList<>(contentUrls),
            entry.project());
    }

    record Entry(String date, String project, String category, String title, String summary, String url) {}
}
