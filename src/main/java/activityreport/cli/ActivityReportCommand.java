package activityreport.cli;

import activityreport.config.AppConfig;
import activityreport.model.Activity;
import activityreport.model.ActivityProvider;
import activityreport.providers.GitHubProvider;
import activityreport.providers.AgentActivityProvider;
import activityreport.providers.JiraProvider;
import activityreport.providers.ZulipProvider;
import activityreport.report.ActivityGroup;
import activityreport.report.AIProcessor;
import activityreport.report.MarkdownReportGenerator;
import activityreport.report.ProjectClassifier;
import activityreport.report.SimpleGrouper;
import activityreport.util.UrlExtractor;
import activityreport.util.ProgressLog;
import io.quarkus.logging.Log;
import io.quarkus.picocli.runtime.annotations.TopCommand;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import picocli.CommandLine.Command;
import picocli.CommandLine.IVersionProvider;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

@TopCommand
@Command(
    name = "report",
    mixinStandardHelpOptions = true,
    versionProvider = ActivityReportCommand.ManifestVersionProvider.class,
    description = "Generate activity reports from GitHub, JIRA, Zulip, and other sources",
    footer = {
        "",
        "Wrapper script options:",
        "  --config <path>     Path to config file (or set REPORT_CONFIG_PATH)",
        "  --trace             Enable trace logging",
        "  -J <arg>            Pass a JVM argument (e.g. -J -Xmx512m)",
        "",
        "Environment variables:",
        "  REPORT_CONFIG_PATH  Path to config file (overrides XDG location)",
        "  REPORT_DATA_PATH    Report output directory (overrides XDG location)",
        "  XDG_CONFIG_HOME     Config file base directory (default: ~/.config)",
        "  XDG_DATA_HOME       Report output base directory (default: ~/.local/share)"
    }
)
public class ActivityReportCommand implements Runnable {

    @Inject
    AppConfig config;

    @Inject
    com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Option(names = {"-d", "--days"}, description = "Number of days to look back (default: 7)")
    private int days = 7;

    @Option(names = {"--start"}, description = "Start date (ISO format: YYYY-MM-DD)")
    private String startDateStr;

    @Option(names = {"--end"}, description = "End date (ISO format: YYYY-MM-DD)")
    private String endDateStr;

    @Option(names = {"--no-ai"}, description = "Disable AI processing and use simple markdown generation")
    private boolean noAi = false;

    @Option(names = {"--data"}, description = "Report output directory (or set REPORT_DATA_PATH)")
    private Path dataDir;

    /**
     * Validate the configuration file exists.
     * Detailed validation is handled by Hibernate Validator at startup.
     */
    private void validateConfig() {
        if (config == null || config.providers() == null) {
            String configPath = activityreport.config.XdgYamlConfigSource.getConfigPath().toString();
            throw new IllegalStateException(
                "Configuration file not found at: " + configPath + "\n" +
                "See config.yaml.example for reference.\n" +
                "You can specify a custom config location with: report --config /path/to/config.yaml"
            );
        }
        // All other validation handled by Hibernate Validator at startup
    }

    @Override
    public void run() {
        try {
            ProgressLog.header("Activity Report Generator");
            ProgressLog.header("=========================");
            ProgressLog.blank();

            // Validate configuration
            validateConfig();
            ProgressLog.info("Configuration loaded successfully.");
            ProgressLog.blank();

            // Determine date range
            Instant startDate, endDate;
            if (endDateStr != null) {
                endDate = LocalDate.parse(endDateStr).atTime(LocalTime.MAX).atZone(ZoneId.systemDefault()).toInstant();
            } else {
                endDate = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant();
            }
            if (startDateStr != null) {
                startDate = LocalDate.parse(startDateStr).atStartOfDay(ZoneId.systemDefault()).toInstant();
            } else {
                startDate = endDate.atZone(ZoneId.systemDefault()).minus(Duration.ofDays(days)).with(LocalTime.MIN).toInstant();
            }

            DateTimeFormatter formatter = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneId.systemDefault());
            ProgressLog.info("Fetching activities from %s to %s",
                     formatter.format(startDate), formatter.format(endDate));
            ProgressLog.blank();

            final FetchResult fetched = fetchActivities(startDate, endDate);
            if (fetched == null) {
                ProgressLog.error("No providers are configured and enabled.");
                System.exit(1);
                return;
            }
            final List<Activity> allActivities = fetched.activities();
            final List<String> errors = fetched.errors();

            ProgressLog.blank();
            ProgressLog.resultHighlight("Total: %d activities", allActivities.size());

            // Dump activities to JSON for debugging
            if (!allActivities.isEmpty()) {
                try {
                    dumpActivitiesToJson(allActivities, startDate, endDate);
                } catch (Exception e) {
                    Log.warnf("Failed to dump activities to JSON: %s", e.getMessage());
                }
            }

            if (allActivities.isEmpty()) {
                StringBuilder emptyReport = new StringBuilder();
                emptyReport.append("# Activity Report\n\n");
                emptyReport.append("No activities found for the specified date range.\n\n");
                if (!errors.isEmpty()) {
                    emptyReport.append("## Errors\n\n");
                    for (String error : errors) {
                        emptyReport.append("- ").append(error).append("\n");
                    }
                }
                Path outputPath = writeReportToFile(emptyReport.toString(), startDate, endDate);
                ProgressLog.info("Report written to: %s", outputPath);
                openInEditor(outputPath);
                return;
            }

            // Classify activities into projects (for those without projects)
            ProgressLog.blank();
            ProgressLog.section("Classifying activities into projects...");
            ProjectClassifier classifier = new ProjectClassifier(config);
            List<Activity> classifiedActivities = new ArrayList<>();
            for (Activity activity : allActivities) {
                // Only classify if not already classified
                if (activity.project() == null) {
                    var projectOpt = classifier.classifyActivity(activity);
                    if (projectOpt.isPresent()) {
                        classifiedActivities.add(new Activity(
                            activity.source(),
                            activity.action(),
                            activity.actionCategory(),
                            activity.title(),
                            activity.description(),
                            activity.url(),
                            activity.timestamp(),
                            activity.contentUrls(),
                            projectOpt.get(),
                            activity.metadata()
                        ));
                    } else {
                        classifiedActivities.add(activity);
                    }
                } else {
                    classifiedActivities.add(activity);
                }
            }

            // Process with AI or simple grouping
            List<ActivityGroup> groups;
            if (noAi || config.ai().isEmpty()) {
                ProgressLog.section("Grouping activities (simple URL-based)...");
                groups = SimpleGrouper.groupActivities(classifiedActivities);
            } else {
                AIProcessor aiProcessor = new AIProcessor(config);
                if (aiProcessor.isAvailable()) {
                    // Step 1: Enrich activities with descriptions and projects
                    List<Activity> enrichedActivities = aiProcessor.enrichActivities(classifiedActivities);

                    // Step 2: Group related activities
                    groups = aiProcessor.groupActivities(enrichedActivities);
                } else {
                    ProgressLog.warn("AI model not available, falling back to simple grouping");
                    groups = SimpleGrouper.groupActivities(classifiedActivities);
                }
            }

            // Generate report
            ProgressLog.blank();
            ProgressLog.section("Generating report...");
            List<String> projectOrder = config.projects()
                .map(projects -> projects.stream().map(AppConfig.Project::name).toList())
                .orElse(List.of());
            String report = MarkdownReportGenerator.generate(groups, projectOrder);

            // Write report to file
            Path outputPath = writeReportToFile(report, startDate, endDate);
            ProgressLog.blank();
            ProgressLog.result("Report written to: %s", outputPath);

            // Report any errors at the end
            if (!errors.isEmpty()) {
                ProgressLog.blank();
                ProgressLog.warn("Some providers encountered errors:");
                ProgressLog.indented(() -> {
                    for (String error : errors) {
                        ProgressLog.warn("%s", error);
                    }
                });
            }

            // Open in editor
            openInEditor(outputPath);

        } catch (Exception e) {
            ProgressLog.error("%s", e.getMessage());
            ProgressLog.error("", e);
            System.exit(1);
        }
    }

    private List<ActivityProvider> automatedProviders(UrlExtractor urlExtractor) {
        final List<ActivityProvider> providers = new ArrayList<>();
        if (config.providers().github().map(g -> g.enabled()).orElse(false)) {
            var githubProvider = new GitHubProvider(config, urlExtractor);
            if (githubProvider.isConfigured()) {
                providers.add(githubProvider);
            }
        }

        if (config.providers().jira().map(j -> j.enabled()).orElse(false)) {
            var jiraProvider = new JiraProvider(config, urlExtractor);
            if (jiraProvider.isConfigured()) {
                providers.add(jiraProvider);
            }
        }

        if (config.providers().zulip().map(z -> z.enabled()).orElse(false)) {
            var zulipProvider = new ZulipProvider(config, urlExtractor);
            if (zulipProvider.isConfigured()) {
                providers.add(zulipProvider);
            }
        }

        return providers;
    }

    private FetchResult fetchActivities(Instant start, Instant end) throws Exception {
        final List<AgentActivityProvider> agents = config.providers().agent()
            .filter(AppConfig.Agent::enabled)
            .map(agent -> agent.instances().stream()
                .map(instance -> new AgentActivityProvider(instance, config, objectMapper)).toList())
            .orElse(List.of());
        final boolean hasAutomatedProviders = config.providers().github().map(AppConfig.Github::enabled).orElse(false)
            || config.providers().jira().map(AppConfig.Jira::enabled).orElse(false)
            || config.providers().zulip().map(AppConfig.Zulip::enabled).orElse(false);
        final var console = System.console();
        final UrlExtractor urlExtractor = new UrlExtractor();
        if (!hasAutomatedProviders || agents.isEmpty() || console == null || !console.isTerminal()) {
            return fetchSequentially(agents, start, end, urlExtractor);
        }

        final ProviderTerminal terminal;
        try {
            terminal = new ProviderTerminal();
        } catch (IOException e) {
            ProgressLog.warn("Could not buffer automated provider logs. Fetching providers sequentially.");
            return fetchSequentially(agents, start, end, urlExtractor);
        }

        try (terminal; final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var background = executor.submit(() -> ProgressLog.withOutput(terminal.progress(),
                () -> collect(automatedProviders(urlExtractor), start, end, urlExtractor, null)));
            try {
                final FetchResult agentResult = collect(agents, start, end, new UrlExtractor(), terminal);
                terminal.finishForeground();
                final FetchResult result = background.get();

                // Automated providers register cross-source URL patterns during initialization.
                for (Activity activity : agentResult.activities()) {
                    final var urls = new LinkedHashSet<String>();
                    urlExtractor.extractExternalUrls(activity.description(), urls);
                    activity.contentUrls().addAll(urls);
                }

                result.activities().addAll(agentResult.activities());
                result.errors().addAll(agentResult.errors());
                return result;
            } finally {
                background.cancel(true);
            }
        }
    }

    private FetchResult fetchSequentially(List<AgentActivityProvider> agents, Instant start, Instant end,
                                         UrlExtractor urlExtractor) {
        final List<ActivityProvider> providers = automatedProviders(urlExtractor);
        providers.addAll(agents);
        return providers.isEmpty() ? null : collect(providers, start, end, urlExtractor, null);
    }

    private FetchResult collect(List<? extends ActivityProvider> providers, Instant start, Instant end,
                                UrlExtractor urlExtractor, ProviderTerminal terminal) {
        final FetchResult result = new FetchResult();
        for (ActivityProvider provider : providers) {
            ProgressLog.section("Fetching from %s...", provider.getName());
            try {
                final int before = result.activities().size();
                ProgressLog.indented(() -> {
                    if (terminal != null && provider instanceof AgentActivityProvider agent) {
                        result.activities().addAll(agent.fetchActivities(start, end, urlExtractor, terminal::showPrompt, terminal::showRetry));
                    } else {
                        result.activities().addAll(provider.fetchActivities(start, end, urlExtractor));
                    }
                });
                ProgressLog.result("Found %d activities", result.activities().size() - before);
            } catch (Exception e) {
                ProgressLog.error("%s", e.getMessage());
                result.errors().add(provider.getName() + ": " + e.getMessage());
            }
        }
        return result;
    }

    private record FetchResult(List<Activity> activities, List<String> errors) {
        FetchResult() {
            this(new ArrayList<>(), new ArrayList<>());
        }
    }

    /**
     * Get the base output directory using XDG standards or REPORT_DATA_PATH override.
     */
    private Path getOutputDirectory() {
        // CLI option takes precedence
        if (dataDir != null) {
            return dataDir;
        }

        // Then check env var
        String reportDataPath = System.getenv("REPORT_DATA_PATH");
        if (reportDataPath != null && !reportDataPath.isEmpty()) {
            return Path.of(reportDataPath);
        }

        // When using a custom config, default to PWD instead of XDG
        String reportConfigPath = System.getenv("REPORT_CONFIG_PATH");
        if (reportConfigPath != null && !reportConfigPath.isEmpty()) {
            return Path.of(System.getProperty("user.dir"));
        }

        // Fall back to XDG standards
        String xdgDataHome = System.getenv("XDG_DATA_HOME");
        if (xdgDataHome != null && !xdgDataHome.isEmpty()) {
            return Path.of(xdgDataHome, "activity-report");
        } else {
            return Path.of(System.getProperty("user.home"), ".local", "share", "activity-report");
        }
    }

    /**
     * Dump activities to JSON file in dumps/ subdirectory for debugging.
     */
    private void dumpActivitiesToJson(List<Activity> activities, Instant startDate, Instant endDate) throws IOException {
        Path dataDir = getOutputDirectory().resolve("dumps");

        // Create directory if it doesn't exist
        Files.createDirectories(dataDir);

        // Generate filename based on date range
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());
        String filename = String.format("activities_%s_to_%s.json",
            formatter.format(startDate),
            formatter.format(endDate));

        Path outputPath = dataDir.resolve(filename);

        // Serialize activities to JSON using injected ObjectMapper
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(outputPath.toFile(), activities);

        ProgressLog.detail("Activities dumped to: %s", outputPath);
    }

    /**
     * Write report to file in XDG_DATA_HOME directory.
     * Uses a temporary file and only moves to final location on success.
     */
    private Path writeReportToFile(String report, Instant startDate, Instant endDate) throws IOException {
        Path dataDir = getOutputDirectory();

        // Create directory if it doesn't exist
        Files.createDirectories(dataDir);

        // Generate filename based on date range
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());
        String filename = String.format("report_%s_to_%s.md",
            formatter.format(startDate),
            formatter.format(endDate));

        Path finalPath = dataDir.resolve(filename);
        Path tempPath = dataDir.resolve(filename + ".tmp");

        // Write to temporary file
        Files.writeString(tempPath, report);

        // Move to final location (atomic operation)
        Files.move(tempPath, finalPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        return finalPath;
    }

    /**
     * Open the report file using a configured command or xdg-open as default.
     */
    private void openInEditor(Path filePath) {
        ProgressLog.info("Report file: %s", filePath);

        try {
            ProgressLog.info("Opening report...");

            ProcessBuilder pb;
            if (config.open().flatMap(AppConfig.Open::command).isPresent()) {
                String command = activityreport.util.OpenCommandBuilder.substituteCommand(
                        config.open().get().command().get(), filePath);
                pb = new ProcessBuilder("sh", "-c", command);
            } else {
                pb = new ProcessBuilder("xdg-open", filePath.toString());
            }
            pb.start();

        } catch (IOException e) {
            Log.warnf("Failed to open file: %s", e.getMessage());
        }
    }

    /**
     * Version provider that reads version information from Quarkus configuration.
     * The version is injected from pom.xml via Maven resource filtering.
     */
    static class ManifestVersionProvider implements IVersionProvider {
        @Override
        public String[] getVersion() {
            var config = ConfigProvider.getConfig();
            String version = config.getOptionalValue("app.version", String.class).orElse("unknown");
            String name = config.getOptionalValue("app.name", String.class).orElse("report");
            return new String[] { name + " " + version };
        }
    }
}
