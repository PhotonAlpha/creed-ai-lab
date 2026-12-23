#!/usr/bin/env bash
# Resolved Maven dependencies of a project, as one JSON report - run it once on the JDK 11 branch and once on the
# upgraded one, then compare the two files on the env-matrix "Dependency diff" page (/dependency-diff).
#
# What it reads is `mvn dependency:list` - the versions Maven actually RESOLVED (BOMs, mediation, exclusions applied),
# never what a pom declares. A BOM bump that moves twenty transitive jars shows up here and nowhere in a pom diff.
#
# Usage: dep-report.sh [OPTIONS]
#   --repo DIR        the Maven project (default: the current directory)
#   -o, --output FILE where to write the JSON (default tmp/dep-report-<dir>-<branch>.json under this repo's root)
#   --label TEXT      a name shown on the page, e.g. "JDK 11" (default: the git branch, else the directory)
#   --scope SCOPE     runtime (default: compile + runtime - what ships), compile, test (everything), provided
#   --java-home DIR   JDK to run Maven with - the old branch usually needs its own (e.g. tools/jdk/jdk-11)
#   --pl LIST         only these modules (Maven -pl), e.g. app,common
#   --phase PHASE     run a lifecycle phase first, e.g. compile - needed when sibling modules are not installed
#                     in the local repository and Maven cannot resolve them from the reactor otherwise
#   --mvn-arg ARG     one extra Maven argument, repeatable: --mvn-arg -Pprod --mvn-arg -s --mvn-arg settings.xml
#
# The Maven log is kept next to the report (<output>.log). Needs: mvn, python3. Exit codes: 0 written, 2 Maven
# failed, 1 other error.
#
# Report format (creed-dep-report v1):
#   { format, version, label, generatedAt, scope, java, maven,
#     project: { path, name, gitBranch, gitCommit },
#     modules: [ { artifactId, dependencyCount } ],
#     dependencies: [ { groupId, artifactId, type, classifier, version, scopes[], modules[], optional, reactor } ] }
# One entry per groupId:artifactId:type:classifier:version - a jar resolved to two versions in two modules is two
# entries, which is exactly what the page should show.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
# Pinned: an old project's pluginManagement may pin maven-dependency-plugin 2.x, whose list output differs.
DEP_PLUGIN=org.apache.maven.plugins:maven-dependency-plugin:3.8.1

usage() { awk 'NR > 1 && /^set -euo/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0"; exit 1; }
log() { printf '[dep-report] %s\n' "$*" >&2; }
die() { printf '[dep-report] ERROR: %s\n' "$1" >&2; exit "${2:-1}"; }

REPO=. OUT="" LABEL="" SCOPE=runtime JH="" PL="" PHASE="" EXTRA=()
while [ $# -gt 0 ]; do
    case "$1" in
        --repo|-o|--output|--label|--scope|--java-home|--pl|--phase|--mvn-arg)
            [ $# -ge 2 ] && [ -n "$2" ] || die "$1 needs a value"
            case "$1" in
                --repo) REPO=$2 ;; -o|--output) OUT=$2 ;; --label) LABEL=$2 ;; --scope) SCOPE=$2 ;;
                --java-home) JH=$2 ;; --pl) PL=$2 ;; --phase) PHASE=$2 ;; --mvn-arg) EXTRA+=("$2") ;;
            esac
            shift 2 ;;
        -h|--help) usage ;;
        *) die "unknown argument $1 (see --help)" ;;
    esac
done

case "$SCOPE" in runtime|compile|test|provided) ;; *) die "--scope must be runtime, compile, test or provided" ;; esac
REPO=$(cd "$REPO" && pwd) || die "no such directory: $REPO"
[ -f "$REPO/pom.xml" ] || die "no pom.xml in $REPO"
command -v python3 >/dev/null || die "python3 is required"

if [ -n "$JH" ]; then
    # macOS bundles keep the real home under Contents/Home
    [ -x "$JH/bin/java" ] || { [ -x "$JH/Contents/Home/bin/java" ] && JH=$JH/Contents/Home; } \
        || die "no bin/java under $JH"
    export JAVA_HOME=$JH PATH=$JH/bin:$PATH
fi
command -v mvn >/dev/null || die "mvn is not on the PATH"

BRANCH=$(git -C "$REPO" rev-parse --abbrev-ref HEAD 2>/dev/null || true)
COMMIT=$(git -C "$REPO" rev-parse --short HEAD 2>/dev/null || true)
NAME=$(basename "$REPO")
LABEL=${LABEL:-${BRANCH:-$NAME}}
if [ -z "$OUT" ]; then
    mkdir -p "$ROOT/tmp"
    OUT=$ROOT/tmp/dep-report-$NAME-$(printf '%s' "${BRANCH:-local}" | tr -c 'A-Za-z0-9._-' '_').json
fi
case "$OUT" in /*) ;; *) OUT=$PWD/$OUT ;; esac
mkdir -p "$(dirname "$OUT")"
MVN_LOG=$OUT.log

ARGS=(-B -ntp)
[ -n "$PL" ] && ARGS+=(-pl "$PL")
[ ${#EXTRA[@]} -gt 0 ] && ARGS+=("${EXTRA[@]}")
[ -n "$PHASE" ] && ARGS+=("$PHASE")
# "runtime" is Maven's compile + runtime; "test" is every scope
ARGS+=("$DEP_PLUGIN:list" -DincludeScope="$SCOPE" -Dsort=true -DoutputAbsoluteArtifactFilename=false)

log "project $REPO (${BRANCH:-no git}${COMMIT:+ @ $COMMIT}), scope $SCOPE"
log "mvn ${ARGS[*]}"
if ! (cd "$REPO" && mvn "${ARGS[@]}") >"$MVN_LOG" 2>&1; then
    tail -n 30 "$MVN_LOG" >&2
    die "Maven failed - full log: $MVN_LOG" 2
fi
MVN_VERSION=$(cd "$REPO" && mvn -v 2>/dev/null | awk '/^Apache Maven/ { print $3; exit }')
JAVA_VERSION=$(cd "$REPO" && mvn -v 2>/dev/null | awk -F'[:,] *' '/^Java version/ { print $2; exit }')

python3 -I - "$MVN_LOG" "$OUT" "$LABEL" "$SCOPE" "$REPO" "$NAME" "$BRANCH" "$COMMIT" "$JAVA_VERSION" "$MVN_VERSION" <<'PY'
import json, re, sys
from datetime import datetime, timezone

log_file, out, label, scope, path, name, branch, commit, java, maven = sys.argv[1:11]

# "[INFO] --- dependency:3.8.1:list (default-cli) @ my-module ---" (Maven 3.9),
# "[INFO] --- maven-dependency-plugin:3.8.1:list (default-cli) @ my-module ---" (older Maven)
header = re.compile(r'^\[INFO\] --- (?:maven-)?dependency(?:-plugin)?:[^:]+:list \S+ @ (\S+) ---')
# "[INFO]    g:a:type[:classifier]:version:scope[ (optional)][ -- module x[ [auto]]]"
entry = re.compile(r'^\[INFO\] {4}(\S+:\S+)(?: \(optional\))?(?: -- module .*)?$')

modules, deps, current = [], {}, None
with open(log_file, encoding='utf-8', errors='replace') as f:
    for line in f:
        line = line.rstrip('\n')
        m = header.match(line)
        if m:
            current = {'artifactId': m.group(1), 'dependencyCount': 0}
            modules.append(current)
            continue
        if current is None:
            continue
        if line.startswith('[INFO] ---') or line.startswith('[INFO] BUILD') or line.startswith('[INFO] Reactor'):
            current = None
            continue
        m = entry.match(line)
        if not m:
            continue
        parts = m.group(1).split(':')
        if len(parts) == 5:
            g, a, t, v, s = parts; c = ''
        elif len(parts) == 6:
            g, a, t, c, v, s = parts
        else:
            continue
        key = (g, a, t, c, v)
        d = deps.setdefault(key, {'groupId': g, 'artifactId': a, 'type': t, 'classifier': c, 'version': v,
                                  'scopes': set(), 'modules': set(), 'optional': True})
        d['scopes'].add(s)
        d['modules'].add(current['artifactId'])
        # optional only if it is optional everywhere it appears
        d['optional'] = d['optional'] and '(optional)' in line
        current['dependencyCount'] += 1

reactor = {m['artifactId'] for m in modules}
dependencies = []
for key in sorted(deps):
    d = deps[key]
    d['scopes'] = sorted(d['scopes'])
    d['modules'] = sorted(d['modules'])
    d['reactor'] = d['artifactId'] in reactor
    dependencies.append(d)

report = {
    'format': 'creed-dep-report', 'version': 1, 'label': label,
    'generatedAt': datetime.now(timezone.utc).isoformat(timespec='seconds'),
    'scope': scope, 'java': java, 'maven': maven,
    'project': {'path': path, 'name': name, 'gitBranch': branch or None, 'gitCommit': commit or None},
    'modules': modules, 'dependencies': dependencies,
}
with open(out, 'w', encoding='utf-8') as f:
    json.dump(report, f, indent=2, ensure_ascii=False)
    f.write('\n')
if not modules:
    sys.exit('no dependency:list output found in ' + log_file)
print(f'[dep-report] {len(dependencies)} dependencies in {len(modules)} module(s) -> {out}', file=sys.stderr)
PY
