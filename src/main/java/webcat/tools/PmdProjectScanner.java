package webcat.tools;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.document.TextFile;
import net.sourceforge.pmd.lang.rule.Rule;
import net.sourceforge.pmd.lang.rule.RuleSet;
import net.sourceforge.pmd.lang.rule.RuleSetLoader;
import net.sourceforge.pmd.reporting.FileAnalysisListener;
import net.sourceforge.pmd.reporting.GlobalAnalysisListener;
import net.sourceforge.pmd.reporting.Report;
import net.sourceforge.pmd.reporting.RuleViolation;

/**
 * Runs the Web-CAT PMD configuration over one or more Java projects and writes
 * one human-readable report for every source file containing violations.
 */
public final class PmdProjectScanner
{
    private static final String REPORT_MARKER =
        ".pmd-project-scanner-output";
    private static final boolean CASE_INSENSITIVE_PATHS =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
            .contains("win");

    private final Options options;
    private final List<Path> rulesets;
    private final List<URL> customRuleJars;

    private PmdProjectScanner(Options options) throws IOException
    {
        this.options = options;
        rulesets = listFiles(options.rulesDirectory(), ".xml");
        customRuleJars = toUrls(listFiles(options.customLibraryDirectory(),
            ".jar"));
    }

    /**
     * Program entry point.
     *
     * @param arguments command-line arguments supplied by run-pmd.sh
     */
    public static void main(String[] arguments)
    {
        int exitCode;

        try
        {
            Options parsedOptions = Options.parse(arguments);
            exitCode = new PmdProjectScanner(parsedOptions).run();
        }
        catch (IllegalArgumentException exception)
        {
            System.err.println("Error: " + exception.getMessage());
            exitCode = 2;
        }
        catch (Exception exception)
        {
            System.err.println("Fatal scanner error: " + exception.getMessage());
            exception.printStackTrace(System.err);
            exitCode = 2;
        }

        System.exit(exitCode);
    }

    private int run() throws IOException
    {
        printStatus("Validating packaged PMD configuration...");
        validateConfiguration();
        validateReportsLocation();
        printStatus("Preparing reports directory: "
            + options.reportsDirectory());
        prepareReportsDirectory();

        printStatus("Discovering Java source files under: "
            + options.targetDirectory());
        List<Project> projects = discoverProjects();
        Instant start = Instant.now();
        Totals totals = new Totals();

        printBanner(projects.size());

        for (Project project : projects)
        {
            ProjectResult result = scanProject(project);
            totals.add(result);
            printProjectSummary(project, result);
        }

        printOverallSummary(projects.size(), totals,
            Duration.between(start, Instant.now()));
        return totals.errorCount() == 0 ? 0 : 2;
    }

    private void validateConfiguration()
    {
        requireDirectory(options.rulesDirectory(), "Ruleset directory");
        requireDirectory(options.customLibraryDirectory(),
            "Custom-rule library directory");

        if (rulesets.isEmpty())
        {
            throw new IllegalArgumentException(
                "No XML rulesets found in " + options.rulesDirectory());
        }
    }

    private void validateReportsLocation()
    {
        Path target = options.targetDirectory();
        Path reports = options.reportsDirectory();

        if (samePath(target, reports) || target.startsWith(reports))
        {
            throw new IllegalArgumentException(
                "Reports directory cannot be the scan target or one of its "
                    + "parents: " + reports);
        }
    }

    private void prepareReportsDirectory() throws IOException
    {
        Path reportsDirectory = options.reportsDirectory();

        if (Files.exists(reportsDirectory)
            && !Files.isDirectory(reportsDirectory))
        {
            throw new IllegalArgumentException(
                "Reports path is not a directory: " + reportsDirectory);
        }

        Files.createDirectories(reportsDirectory);
        Path marker = reportsDirectory.resolve(REPORT_MARKER);

        if (!Files.exists(marker))
        {
            try (Stream<Path> entries = Files.list(reportsDirectory))
            {
                if (entries.findAny().isPresent())
                {
                    throw new IllegalArgumentException(
                        "Refusing to replace non-scanner directory: "
                            + reportsDirectory
                            + ". Move it or choose another --reports-dir.");
                }
            }

            Files.writeString(marker,
                "Managed by the Web-CAT PMD project scanner.\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            return;
        }

        try (Stream<Path> entries = Files.list(reportsDirectory))
        {
            for (Path entry : entries.toList())
            {
                if (!entry.equals(marker))
                {
                    deleteRecursively(entry);
                }
            }
        }
    }

    private List<Project> discoverProjects() throws IOException
    {
        Path target = options.targetDirectory();
        requireDirectory(target, options.collectionMode()
            ? "Projects directory" : "Project directory");

        if (!options.collectionMode())
        {
            return List.of(new Project(projectName(target), target,
                findJavaFiles(target)));
        }

        List<Project> projects = new ArrayList<>();

        try (Stream<Path> children = Files.list(target))
        {
            for (Path child : children
                .filter(path -> Files.isDirectory(path,
                    LinkOption.NOFOLLOW_LINKS))
                .filter(path -> !samePath(path, options.reportsDirectory()))
                .sorted(Comparator.comparing(path -> path.getFileName()
                    .toString()))
                .toList())
            {
                List<Path> javaFiles = findJavaFiles(child);

                if (!javaFiles.isEmpty())
                {
                    projects.add(new Project(projectName(child), child,
                        javaFiles));
                }
            }
        }

        return projects;
    }

    private ProjectResult scanProject(Project project)
    {
        Instant start = Instant.now();
        int rulesetErrors = 0;
        int processingErrors = 0;
        int configurationErrors = 0;
        int fatalErrors = 0;
        List<Violation> violations = new ArrayList<>();

        Path projectReports = options.reportsDirectory()
            .resolve(project.name());

        try
        {
            Files.createDirectories(projectReports);

            if (project.javaFiles().isEmpty())
            {
                return new ProjectResult(0, 0, 0, 0, 0, 0,
                    Duration.between(start, Instant.now()));
            }

            PMDConfiguration configuration = new PMDConfiguration();
            configuration.setIgnoreIncrementalAnalysis(true);

            System.out.printf("[%s] Loading %d PMD rulesets...%n",
                project.name(), rulesets.size());
            System.out.flush();

            try (URLClassLoader customClassLoader = new URLClassLoader(
                    customRuleJars.toArray(URL[]::new),
                    PmdProjectScanner.class.getClassLoader()))
            {
                if (!customRuleJars.isEmpty())
                {
                    configuration.setClassLoader(customClassLoader);
                }

                try (PmdAnalysis analysis = PmdAnalysis.create(configuration))
                {
                    RuleSetLoader loader = analysis.newRuleSetLoader();

                    if (!customRuleJars.isEmpty())
                    {
                        loader.loadResourcesWith(customClassLoader);
                    }

                    int loadedRulesets = 0;

                    for (Path ruleset : rulesets)
                    {
                        try
                        {
                            RuleSet loaded = loader.loadFromResource(
                                ruleset.toAbsolutePath().toString());
                            analysis.addRuleSet(loaded);
                            loadedRulesets++;
                        }
                        catch (Exception exception)
                        {
                            rulesetErrors++;
                            printRulesetError(project, ruleset, exception);
                        }
                    }

                    if (loadedRulesets == 0)
                    {
                        throw new IllegalStateException(
                            "No rulesets could be loaded");
                    }

                    System.out.printf(
                        "[%s] Loaded %d/%d rulesets; starting %d files.%n",
                        project.name(), loadedRulesets, rulesets.size(),
                        project.javaFiles().size());
                    System.out.flush();

                    for (Path javaFile : project.javaFiles())
                    {
                        analysis.files().addFile(javaFile);
                    }

                    analysis.addListener(new ProgressListener(project.name(),
                        project.javaFiles().size()));
                    Report report = analysis.performAnalysisAndCollectReport();
                    violations.addAll(copyViolations(report));
                    processingErrors = report.getProcessingErrors().size();
                    configurationErrors = report.getConfigurationErrors().size();
                    printAnalysisErrors(project, report);
                }
            }

            writeViolationReports(project, violations);
        }
        catch (Exception exception)
        {
            fatalErrors++;
            System.err.printf("[%s] Analysis failed: %s%n",
                project.name(), rootMessage(exception));
        }

        int filesWithViolations = (int) violations.stream()
            .map(Violation::sourceKey)
            .distinct()
            .count();
        int errorCount = rulesetErrors + processingErrors
            + configurationErrors + fatalErrors;

        return new ProjectResult(project.javaFiles().size(),
            filesWithViolations, violations.size(), rulesetErrors,
            processingErrors + configurationErrors, fatalErrors,
            Duration.between(start, Instant.now()), errorCount);
    }

    private List<Violation> copyViolations(Report report)
    {
        List<Violation> copied = new ArrayList<>();

        for (RuleViolation violation : report.getViolations())
        {
            Rule rule = violation.getRule();
            copied.add(new Violation(
                pathKey(Path.of(violation.getFileId().getAbsolutePath())),
                violation.getBeginLine(), violation.getBeginColumn(),
                violation.getEndLine(), violation.getEndColumn(),
                rule.getName(), rule.getRuleSetName(),
                rule.getPriority().getPriority(),
                rule.getPriority().getName(), violation.getDescription()));
        }

        copied.sort(Comparator
            .comparing(Violation::sourceKey)
            .thenComparingInt(Violation::beginLine)
            .thenComparingInt(Violation::beginColumn)
            .thenComparing(Violation::ruleName));
        return copied;
    }

    private void writeViolationReports(Project project,
        List<Violation> violations) throws IOException
    {
        Map<String, Path> sourceByKey = new LinkedHashMap<>();

        for (Path source : project.javaFiles())
        {
            sourceByKey.put(pathKey(source), source);
        }

        Map<String, List<Violation>> bySource = new LinkedHashMap<>();

        for (Violation violation : violations)
        {
            bySource.computeIfAbsent(violation.sourceKey(),
                ignored -> new ArrayList<>()).add(violation);
        }

        for (Map.Entry<String, List<Violation>> entry : bySource.entrySet())
        {
            Path source = sourceByKey.get(entry.getKey());

            if (source == null)
            {
                System.err.printf("[%s] Could not map PMD result to source: %s%n",
                    project.name(), entry.getKey());
                continue;
            }

            Path relativeSource = project.root().relativize(source);
            Path reportRelative = replaceJavaExtension(relativeSource);
            Path reportFile = options.reportsDirectory()
                .resolve(project.name()).resolve(reportRelative);
            Files.createDirectories(Objects.requireNonNull(reportFile.getParent()));
            Files.writeString(reportFile,
                renderReport(project, relativeSource, entry.getValue()),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
        }
    }

    private String renderReport(Project project, Path relativeSource,
        List<Violation> violations)
    {
        StringBuilder output = new StringBuilder();
        output.append("PMD violations for ")
            .append(toPortablePath(relativeSource)).append('\n');
        output.append("Project: ").append(project.name()).append('\n');
        output.append("Source: ").append(toPortablePath(relativeSource))
            .append('\n');
        output.append("Violations: ").append(violations.size())
            .append("\n\n");

        for (int index = 0; index < violations.size(); index++)
        {
            Violation violation = violations.get(index);
            output.append(index + 1).append(". ")
                .append(formatLocation(violation)).append('\n');
            output.append("   Rule: ").append(violation.ruleName())
                .append('\n');
            output.append("   Ruleset: ").append(violation.rulesetName())
                .append('\n');
            output.append("   Priority: ").append(violation.priority())
                .append(" (").append(violation.priorityName()).append(")\n");
            output.append("   Message: ")
                .append(indentContinuationLines(violation.message(), 12))
                .append("\n\n");
        }

        return output.toString();
    }

    private void printAnalysisErrors(Project project, Report report)
    {
        for (Report.ProcessingError error : report.getProcessingErrors())
        {
            System.err.printf("[%s] Processing error in %s: %s%n",
                project.name(), error.getFileId().getOriginalPath(),
                error.getMsg());
        }

        for (Report.ConfigurationError error
            : report.getConfigurationErrors())
        {
            System.err.printf("[%s] Configuration error in rule %s: %s%n",
                project.name(), error.rule().getName(), error.issue());
        }
    }

    private void printRulesetError(Project project, Path ruleset,
        Exception exception)
    {
        System.err.printf("[%s] Could not load ruleset %s: %s%n",
            project.name(), ruleset.getFileName(), rootMessage(exception));
    }

    private void printBanner(int projectCount)
    {
        System.out.println("Web-CAT PMD project scanner");
        System.out.printf("Projects selected: %d%n", projectCount);
        System.out.printf("Rulesets configured: %d%n", rulesets.size());
        System.out.printf("Custom rule JARs: %d%n", customRuleJars.size());
        System.out.printf("Reports directory: %s%n%n",
            options.reportsDirectory());
    }

    private void printProjectSummary(Project project, ProjectResult result)
    {
        System.out.printf(
            "%-28s %5d Java files | %5d files with violations | "
                + "%6d violations | %3d errors | %6.2fs%n",
            project.name(), result.javaFiles(), result.filesWithViolations(),
            result.violations(), result.errorCount(),
            seconds(result.elapsed()));
    }

    private void printOverallSummary(int projectCount, Totals totals,
        Duration elapsed)
    {
        System.out.println("\nOverall summary");
        System.out.printf("Projects scanned: %d%n", projectCount);
        System.out.printf("Java source files: %d%n", totals.javaFiles);
        System.out.printf("Files with violations: %d%n",
            totals.filesWithViolations);
        System.out.printf("Violations: %d%n", totals.violations);
        System.out.printf("Ruleset load errors: %d%n", totals.rulesetErrors);
        System.out.printf("PMD processing/configuration errors: %d%n",
            totals.analysisErrors);
        System.out.printf("Fatal project errors: %d%n", totals.fatalErrors);
        System.out.printf("Elapsed: %.2fs%n", seconds(elapsed));
        System.out.printf("Reports written to: %s%n",
            options.reportsDirectory());
    }

    private static List<Path> findJavaFiles(Path root) throws IOException
    {
        try (Stream<Path> paths = Files.walk(root))
        {
            return paths
                .filter(path -> Files.isRegularFile(path,
                    LinkOption.NOFOLLOW_LINKS))
                .filter(path -> path.getFileName().toString()
                    .endsWith(".java"))
                .map(path -> path.toAbsolutePath().normalize())
                .sorted(Comparator.comparing(PmdProjectScanner::pathKey))
                .toList();
        }
    }

    private static List<Path> listFiles(Path directory, String extension)
        throws IOException
    {
        if (!Files.isDirectory(directory))
        {
            return List.of();
        }

        try (Stream<Path> paths = Files.list(directory))
        {
            return paths
                .filter(path -> Files.isRegularFile(path,
                    LinkOption.NOFOLLOW_LINKS))
                .filter(path -> path.getFileName().toString()
                    .endsWith(extension))
                .map(path -> path.toAbsolutePath().normalize())
                .sorted(Comparator.comparing(path -> path.getFileName()
                    .toString()))
                .toList();
        }
    }

    private static List<URL> toUrls(List<Path> paths) throws IOException
    {
        List<URL> urls = new ArrayList<>();

        for (Path path : paths)
        {
            urls.add(path.toUri().toURL());
        }

        return List.copyOf(urls);
    }

    private static Path replaceJavaExtension(Path source)
    {
        String fileName = source.getFileName().toString();
        String reportName = fileName.substring(0,
            fileName.length() - ".java".length()) + ".txt";
        return source.resolveSibling(reportName);
    }

    private static String projectName(Path projectRoot)
    {
        Path normalized = projectRoot.toAbsolutePath().normalize();
        Path name = normalized.getFileName();
        return name == null ? "project" : name.toString();
    }

    private static String pathKey(Path path)
    {
        String value = path.toAbsolutePath().normalize().toString();
        return CASE_INSENSITIVE_PATHS ? value.toLowerCase(Locale.ROOT) : value;
    }

    private static boolean samePath(Path first, Path second)
    {
        return pathKey(first).equals(pathKey(second));
    }

    private static String toPortablePath(Path path)
    {
        return path.toString().replace('\\', '/');
    }

    private static String formatLocation(Violation violation)
    {
        if (violation.beginLine() == violation.endLine())
        {
            return String.format("Line %d, columns %d-%d",
                violation.beginLine(), violation.beginColumn(),
                violation.endColumn());
        }

        return String.format("Lines %d:%d-%d:%d", violation.beginLine(),
            violation.beginColumn(), violation.endLine(),
            violation.endColumn());
    }

    private static String indentContinuationLines(String value, int spaces)
    {
        String normalized = String.valueOf(value).replace("\r\n", "\n")
            .replace('\r', '\n');
        return normalized.replace("\n", "\n" + " ".repeat(spaces));
    }

    private static String rootMessage(Throwable throwable)
    {
        Throwable root = throwable;

        while (root.getCause() != null && root.getCause() != root)
        {
            root = root.getCause();
        }

        String message = root.getMessage();
        return root.getClass().getSimpleName()
            + (message == null ? "" : ": " + message);
    }

    private static double seconds(Duration duration)
    {
        return duration.toNanos() / 1_000_000_000.0;
    }

    private static void printStatus(String message)
    {
        System.out.println(message);
        System.out.flush();
    }

    private static void requireDirectory(Path path, String description)
    {
        if (!Files.isDirectory(path))
        {
            throw new IllegalArgumentException(description
                + " does not exist: " + path);
        }
    }

    private static void deleteRecursively(Path target) throws IOException
    {
        try (Stream<Path> paths = Files.walk(target))
        {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
            {
                Files.delete(path);
            }
        }
    }

    private record Options(Path targetDirectory, boolean collectionMode,
        Path reportsDirectory, Path rulesDirectory,
        Path customLibraryDirectory)
    {
        private static Options parse(String[] arguments)
        {
            Path target = null;
            Path reports = null;
            Path rules = null;
            Path customLibraries = null;
            boolean collection = false;

            for (int index = 0; index < arguments.length; index++)
            {
                String argument = arguments[index];

                switch (argument)
                {
                    case "--project" ->
                    {
                        ensureNoTarget(target);
                        target = pathValue(arguments, ++index, argument);
                    }
                    case "--projects-dir" ->
                    {
                        ensureNoTarget(target);
                        target = pathValue(arguments, ++index, argument);
                        collection = true;
                    }
                    case "--reports-dir" -> reports =
                        pathValue(arguments, ++index, argument);
                    case "--rules-dir" -> rules =
                        pathValue(arguments, ++index, argument);
                    case "--custom-lib-dir" -> customLibraries =
                        pathValue(arguments, ++index, argument);
                    default -> throw new IllegalArgumentException(
                        "Unknown argument: " + argument);
                }
            }

            if (target == null || reports == null || rules == null
                || customLibraries == null)
            {
                throw new IllegalArgumentException(
                    "Missing required scanner arguments. Use run-pmd.sh.");
            }

            return new Options(normalize(target), collection,
                normalize(reports), normalize(rules),
                normalize(customLibraries));
        }

        private static void ensureNoTarget(Path target)
        {
            if (target != null)
            {
                throw new IllegalArgumentException(
                    "Use exactly one of --project or --projects-dir");
            }
        }

        private static Path pathValue(String[] arguments, int index,
            String option)
        {
            if (index >= arguments.length)
            {
                throw new IllegalArgumentException(
                    "Missing path after " + option);
            }

            return Path.of(arguments[index]);
        }

        private static Path normalize(Path path)
        {
            return path.toAbsolutePath().normalize();
        }
    }

    private record Project(String name, Path root, List<Path> javaFiles)
    {
        private Project
        {
            root = root.toAbsolutePath().normalize();
            javaFiles = List.copyOf(javaFiles);
        }
    }

    private record Violation(String sourceKey, int beginLine,
        int beginColumn, int endLine, int endColumn, String ruleName,
        String rulesetName, int priority, String priorityName,
        String message)
    {
    }

    private record ProjectResult(int javaFiles, int filesWithViolations,
        int violations, int rulesetErrors, int analysisErrors,
        int fatalErrors, Duration elapsed, int errorCount)
    {
        private ProjectResult(int javaFiles, int filesWithViolations,
            int violations, int rulesetErrors, int analysisErrors,
            int fatalErrors, Duration elapsed)
        {
            this(javaFiles, filesWithViolations, violations, rulesetErrors,
                analysisErrors, fatalErrors, elapsed,
                rulesetErrors + analysisErrors + fatalErrors);
        }
    }

    private static final class Totals
    {
        private int javaFiles;
        private int filesWithViolations;
        private int violations;
        private int rulesetErrors;
        private int analysisErrors;
        private int fatalErrors;

        private void add(ProjectResult result)
        {
            javaFiles += result.javaFiles();
            filesWithViolations += result.filesWithViolations();
            violations += result.violations();
            rulesetErrors += result.rulesetErrors();
            analysisErrors += result.analysisErrors();
            fatalErrors += result.fatalErrors();
        }

        private int errorCount()
        {
            return rulesetErrors + analysisErrors + fatalErrors;
        }
    }

    private static final class ProgressListener
        implements GlobalAnalysisListener
    {
        private final String projectName;
        private final int totalFiles;
        private final AtomicInteger nextFile = new AtomicInteger();

        private ProgressListener(String projectName, int totalFiles)
        {
            this.projectName = projectName;
            this.totalFiles = totalFiles;
        }

        @Override
        public synchronized FileAnalysisListener startFileAnalysis(TextFile file)
        {
            int fileNumber = nextFile.incrementAndGet();
            String fullPath = file.getFileId().getAbsolutePath();
            long startNanos = System.nanoTime();

            System.out.printf("[%s %d/%d] Scanning: %s%n", projectName,
                fileNumber, totalFiles, fullPath);
            System.out.flush();

            return new FileAnalysisListener()
            {
                private int violations;
                private int errors;

                @Override
                public void onRuleViolation(RuleViolation violation)
                {
                    violations++;
                }

                @Override
                public void onError(Report.ProcessingError error)
                {
                    errors++;
                }

                @Override
                public void close()
                {
                    double elapsedSeconds =
                        (System.nanoTime() - startNanos) / 1_000_000_000.0;
                    System.out.printf(
                        "[%s %d/%d] Done: %s | %d violation%s | "
                            + "%d error%s | %.2fs%n",
                        projectName, fileNumber, totalFiles, fullPath,
                        violations, violations == 1 ? "" : "s", errors,
                        errors == 1 ? "" : "s", elapsedSeconds);
                    System.out.flush();
                }
            };
        }

        @Override
        public void close()
        {
            // Nothing to release. Per-file listeners print their own results.
        }
    }
}
