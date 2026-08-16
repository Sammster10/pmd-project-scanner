# Web-CAT PMD Project Scanner

This self-contained distribution runs the same PMD 7.21.0 libraries, XML
rulesets, and custom-rule JAR bundled by the Web-CAT Style Checking Eclipse
plugin.

## Requirements

- Java 21 or newer

## Scan one project

Run this command from the directory where you want the `reports/` folder:

```bash
/path/to/pmd-project-scanner/run-pmd.sh --project /path/to/project
```

## Scan a directory of projects

The scanner examines only immediate child directories. A child is treated as
a project when it contains at least one `.java` file (at any depth inside that
project).

```bash
/path/to/pmd-project-scanner/run-pmd.sh \
    --projects-dir /path/to/sample-projects
```

Use `--reports-dir PATH` to override the default `./reports` destination.
Paths containing spaces are supported.

## Reports and exit status

For a project named `example`, a violation in `src/one/Two.java` is written to:

```text
reports/example/src/one/Two.txt
```

Each report includes locations, rule names, ruleset names, priorities, and the
same violation message exposed by the Eclipse plugin. Source files without
violations do not get a text file. During analysis, the terminal prints the
full path of every file as scanning begins, followed by a one-line result with
that file's violation count, error count, and elapsed time. The final summary
shows project, Java file, affected-file, violation, and analysis-error totals.
Startup messages also identify configuration validation, report preparation,
source discovery, and ruleset loading so long-running scans never have a silent
phase.

The scanner returns `0` when PMD completes successfully, even when it finds
violations. It returns `2` for invalid arguments, missing configuration,
ruleset load failures, PMD processing/configuration errors, or fatal project
errors.

To prevent stale findings, each run replaces the contents of its report
destination. The scanner marks directories it creates and refuses to clean a
non-empty directory that it does not own.
