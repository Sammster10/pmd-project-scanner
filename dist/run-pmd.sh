#!/usr/bin/env bash

set -euo pipefail

usage()
{
    cat <<'EOF'
Run the Web-CAT PMD rules against Java projects.

Usage:
  ./run-pmd.sh --project PATH [--reports-dir PATH]
  ./run-pmd.sh --projects-dir PATH [--reports-dir PATH]

Modes:
  --project PATH       Scan one Java project recursively.
  --projects-dir PATH  Scan each immediate child directory containing Java.

Options:
  --reports-dir PATH   Report destination (default: ./reports).
  -h, --help           Show this help.

Each run replaces reports previously generated in the destination. A report is
written only for a .java file that has at least one PMD violation.
EOF
}

scanner_dir="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
scan_mode=""
scan_target=""
reports_target="$(pwd -P)/reports"

while (($# > 0)); do
    case "$1" in
        --project|--projects-dir)
            if [[ -n "$scan_mode" ]]; then
                echo "Error: use exactly one of --project or --projects-dir." >&2
                usage >&2
                exit 2
            fi
            if (($# < 2)); then
                echo "Error: missing path after $1." >&2
                usage >&2
                exit 2
            fi
            scan_mode="$1"
            scan_target="$2"
            shift 2
            ;;
        --reports-dir)
            if (($# < 2)); then
                echo "Error: missing path after --reports-dir." >&2
                usage >&2
                exit 2
            fi
            reports_target="$2"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Error: unknown argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ -z "$scan_mode" ]]; then
    echo "Error: --project or --projects-dir is required." >&2
    usage >&2
    exit 2
fi

pmd_java_command="${PMD_JAVA:-java}"

if ! command -v "$pmd_java_command" >/dev/null 2>&1; then
    echo "Error: Java was not found. Install Java 21 or set PMD_JAVA." >&2
    exit 2
fi

runner_jar="$scanner_dir/lib/runner/pmd-project-scanner-runner.jar"

if [[ ! -f "$runner_jar" ]]; then
    echo "Error: runner JAR is missing: $runner_jar" >&2
    exit 2
fi

java_path()
{
    case "$(uname -s)" in
        CYGWIN*|MINGW*|MSYS*) cygpath -w "$1" ;;
        *) printf '%s\n' "$1" ;;
    esac
}

case "$(uname -s)" in
    CYGWIN*|MINGW*|MSYS*) classpath_separator=';' ;;
    *) classpath_separator=':' ;;
esac

runner_jar_java="$(java_path "$runner_jar")"
pmd_libraries_java="$(java_path "$scanner_dir/lib/pmd")"
rules_java="$(java_path "$scanner_dir/config/pmd/rules")"
custom_libraries_java="$(java_path "$scanner_dir/config/pmd/lib")"
target_java="$(java_path "$scan_target")"
reports_java="$(java_path "$reports_target")"
scanner_classpath="${runner_jar_java}${classpath_separator}${pmd_libraries_java}/*"

printf '%s\n' \
    'Starting Web-CAT PMD scanner...' \
    "Mode: ${scan_mode#--}" \
    "Target: $target_java" \
    "Reports: $reports_java" \
    'Launching Java runner...'

exec "$pmd_java_command" -cp "$scanner_classpath" \
    webcat.tools.PmdProjectScanner \
    "$scan_mode" "$target_java" \
    --reports-dir "$reports_java" \
    --rules-dir "$rules_java" \
    --custom-lib-dir "$custom_libraries_java"
