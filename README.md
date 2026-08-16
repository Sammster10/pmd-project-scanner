# PMD Project Scanner

This is the standalone development project for the Web-CAT PMD scanner. It
builds with Java 21 and packages the end-user tool from `dist/`.

## Gradle

On Windows:

```powershell
.\gradlew.bat clean build
.\gradlew.bat distZip
```

On macOS or Linux:

```bash
./gradlew clean build
./gradlew distZip
```

`build` compiles `src/main/java` and writes the runner directly to
`dist/lib/runner/pmd-project-scanner-runner.jar`. `distZip` creates
`build/distributions/pmd-project-scanner.zip` containing only the contents of
`dist/`.

## IntelliJ IDEA

Open this directory as a project and import the Gradle build when prompted.
The conventional `src/main/java` layout is detected automatically. Configure
the Gradle JVM as Java 21 if IntelliJ does not select it automatically.

## Running the scanner

The distributable tool can be run directly from this checkout:

```bash
bash ./dist/run-pmd.sh --project /path/to/project
bash ./dist/run-pmd.sh --projects-dir /path/to/projects
```

See `dist/README.md` for end-user behavior and report details.
