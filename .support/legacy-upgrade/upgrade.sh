#!/usr/bin/env bash
# One-off upgrade of a Maven project: JDK 11 / Spring Boot 2.x / Camel 2.x -> JDK 21 / Boot 4.1 / Camel 4.22.
#
#   source ──●                    the JDK 11 branch, never touched
#             ╲
#   target     B──R1──F1──R2──F2──R3──F3     B  = source as it is (built on JDK 11 first)
#                                            Rn = stage n's OpenRewrite output, one commit, nothing else in it
#                                            Fn = your hand fixes until stage n builds (only if it did not)
#
#   stage 1  JDK 11  Boot 2.7.18  Camel 3.22.4   JUnit 5         (javax)
#   stage 2  JDK 17  Boot 3.5.16  Camel 4.18.6   jakarta
#   stage 3  JDK 21  Boot 4.1.3   Camel 4.22.3   Jackson 3
#
# Every stage ends on a Boot/Camel/JDK combination Camel itself is built against, so each one can be built, tested
# and even started before the next. Recipes: rewrite.yml next to this script. Full write-up: README.md.
#
# Usage: upgrade.sh [OPTIONS] COMMAND
#   --repo DIR       the project's git repository (default: the current directory's)
#   --source BRANCH  the JDK 11 branch to start from (start only; default: the repo's current branch)
#   --target BRANCH  the branch to build the upgrade on (default upgrade/jdk21-boot4); start creates it
#   --worktree DIR   where the target branch is checked out (default <repo>-upgrade, next to the repo)
#   --to N           stop after stage N (default 3) - e.g. --to 1 to review stage 1 before going on
#   --skip-tests     build with -DskipTests (default: tests run - a stage is not "done" while its tests fail)
#   --skip-baseline  start: do not build the source on JDK 11 first
#
#   upgrade.sh plan       print the stages, versions and JDKs, change nothing
#   upgrade.sh start      create the target branch + worktree from the source, build it on JDK 11, run the stages
#   upgrade.sh continue   after fixing a failed build in the worktree: build the stage again; when it passes,
#                         commit what you changed (Upgrade-Step: fix) and run the next stages
#   upgrade.sh status     the stage the target branch is at, and its commits
#
# Environment: JDK11_HOME / JDK17_HOME / JDK21_HOME (defaults below), UPGRADE_BUILD_CMD (default "mvn -B verify"),
# UPGRADE_LOG_DIR (default <worktree>-logs). Exit codes: 0 done, 3 rewrite failed, 4 build failed (fix, then
# `continue`), 5 the source does not build on JDK 11, 1 other error.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
RECIPE_CONFIG=$HERE/rewrite.yml
REWRITE_PLUGIN=org.openrewrite.maven:rewrite-maven-plugin:6.46.1
TOOLS_JDK=/Users/ethan/Desktop/workspace/tools/jdk

usage() { awk 'NR > 1 && /^set -euo/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0"; exit 1; }
log() { printf '[upgrade] %s\n' "$*" >&2; }
die() { printf '[upgrade] ERROR: %s\n' "$1" >&2; exit "${2:-1}"; }

REPO="" SRC="" DST="" WT="" TO=3 SKIP_TESTS=false SKIP_BASELINE=false CMD=""
while [ $# -gt 0 ]; do
    case "$1" in
        --repo|--source|--target|--worktree|--to)
            [ $# -ge 2 ] && [ -n "$2" ] || die "$1 needs a value"
            case "$1" in
                --repo) REPO=$2 ;; --source) SRC=$2 ;; --target) DST=$2 ;; --worktree) WT=$2 ;; --to) TO=$2 ;;
            esac
            shift 2 ;;
        --skip-tests) SKIP_TESTS=true; shift ;;
        --skip-baseline) SKIP_BASELINE=true; shift ;;
        -h|--help) usage ;;
        -*) die "unknown option $1" ;;
        *) [ -z "$CMD" ] || die "one command only (got $CMD and $1)"; CMD=$1; shift ;;
    esac
done
[ -n "$CMD" ] || usage
case "$TO" in 1|2|3) ;; *) die "--to must be 1, 2 or 3" ;; esac

REPO=$(git -C "${REPO:-.}" rev-parse --show-toplevel) || die "not a git repository: ${REPO:-.}"
DST=${DST:-upgrade/jdk21-boot4}
WT=${WT:-$REPO-upgrade}
# absolute: `git -C $REPO worktree add` would read a relative path against the repo, everything else against the cwd
case "$WT" in /*) ;; *) WT=$PWD/$WT ;; esac
LOG_DIR=${UPGRADE_LOG_DIR:-$WT-logs}
case "$LOG_DIR" in /*) ;; *) LOG_DIR=$PWD/$LOG_DIR ;; esac

# JDK homes: macOS bundles keep the real home under Contents/Home
jdk_home() { # name default-dir
    local dir=${!1:-$2}
    [ -x "$dir/Contents/Home/bin/java" ] && dir=$dir/Contents/Home
    [ -x "$dir/bin/java" ] || die "$1: no JDK at $dir (set $1)"
    printf '%s' "$dir"
}
stage_jdk() { # stage 0..3 -> JAVA_HOME; stage 0 = the source as it is
    case "$1" in
        0|1) jdk_home JDK11_HOME "$TOOLS_JDK/jdk-11" ;;
        2) jdk_home JDK17_HOME "$TOOLS_JDK/jdk-17" ;;
        3) jdk_home JDK21_HOME "$TOOLS_JDK/jdk-21.0.11+10" ;;
    esac
}
# the JDK a stage's REWRITE runs on: one that compiles the tree as the previous stage left it (test-compile comes
# first, see rewrite()) and loads the stage's recipe jars. Stage 1: JDK 11 (rewrite-spring / -migrate-java are Java 8
# bytecode). Stages 2 and 3: JDK 17 - camel-upgrade-recipes is Java 17 bytecode (UnsupportedClassVersionError on 11,
# fixture run 2026-12-04), and the Boot 2.7 / Java 11 tree stage 1 leaves compiles on 17.
rewrite_jdk() {
    case "$1" in
        1) stage_jdk 1 ;;
        *) stage_jdk 2 ;;
    esac
}
stage_title() {
    case "$1" in
        1) echo "JDK 11, Boot 2.7.18, Camel 3.22.4, JUnit 5" ;;
        2) echo "JDK 17, Boot 3.5.16, Camel 4.18.6, jakarta" ;;
        3) echo "JDK 21, Boot 4.1.3, Camel 4.22.3, Jackson 3" ;;
    esac
}
# the recipe jars a stage needs; a stage never sees another stage's Camel recipes
stage_artifacts() {
    local a=org.openrewrite.recipe:rewrite-spring:6.37.1,org.openrewrite.recipe:rewrite-migrate-java:3.42.1
    case "$1" in
        2) a=$a,org.apache.camel.upgrade:camel-upgrade-recipes:4.23.0 ;;
        3) a=$a,org.apache.camel.upgrade:camel-upgrade-recipes:4.23.0,org.openrewrite.recipe:rewrite-jackson:1.29.0 ;;
    esac
    printf '%s' "$a"
}

build_cmd() {
    local cmd=${UPGRADE_BUILD_CMD:-mvn -B verify}
    $SKIP_TESTS && cmd="$cmd -DskipTests"
    printf '%s' "$cmd"
}

# the stage the target branch is at: the last commit carrying an Upgrade-Stage trailer (0 = baseline only)
current_stage() {
    git -C "$WT" log -1 --grep '^Upgrade-Stage: ' --format=%B | sed -n 's/^Upgrade-Stage: //p' | head -1
}

require_worktree() {
    [ -d "$WT" ] && git -C "$WT" rev-parse --git-dir >/dev/null 2>&1 || die "no worktree at $WT - run start first"
    local branch
    branch=$(git -C "$WT" symbolic-ref --short HEAD 2>/dev/null || true)
    [ "$branch" = "$DST" ] || die "$WT has '$branch' checked out, expected $DST"
}

commit() { # stage step subject [--allow-empty]
    local stage=$1 step=$2 subject=$3
    shift 3
    git -C "$WT" add -A
    git -C "$WT" commit -q "$@" -F - <<EOF
upgrade: $subject

Upgrade-Stage: $stage
Upgrade-Step: $step
EOF
}

# build the worktree as stage N with stage N's JDK; return the build's status, never exit
build() { # stage label
    local stage=$1 label=$2 java cmd logf
    java=$(stage_jdk "$stage")
    cmd=$(build_cmd)
    logf=$LOG_DIR/build-stage$stage.log
    log "building $label: JAVA_HOME=$java $cmd   (log: $logf)"
    if (cd "$WT" && JAVA_HOME=$java PATH=$java/bin:$PATH $cmd) > "$logf" 2>&1; then
        log "$label builds"
        return 0
    fi
    grep -E '^\[ERROR\]' "$logf" | head -40 >&2 || tail -40 "$logf" >&2
    return 1
}

rewrite() { # stage
    local stage=$1 java logf
    # test-compile first, in the same Maven run: runNoFork types test sources against target/classes, and a recipe
    # skips what it cannot type - silently
    java=$(rewrite_jdk "$stage")
    logf=$LOG_DIR/rewrite-stage$stage.log
    [ -z "$(git -C "$WT" status --porcelain)" ] || die "$WT has uncommitted changes; commit or discard them first"
    log "stage $stage rewrite ($(stage_title "$stage")) on JAVA_HOME=$java   (log: $logf)"
    if ! (cd "$WT" && JAVA_HOME=$java PATH=$java/bin:$PATH mvn -B -DskipTests test-compile "$REWRITE_PLUGIN:runNoFork" \
            -Drewrite.configLocation="$RECIPE_CONFIG" \
            -Drewrite.activeRecipes="com.creed.upgrade.Stage$stage" \
            -Drewrite.recipeArtifactCoordinates="$(stage_artifacts "$stage")" \
            -Drewrite.exportDatatables=false) > "$logf" 2>&1; then
        grep -E '^\[ERROR\]' "$logf" | sort -u | head -20 >&2 || true
        discard
        die "stage $stage rewrite failed, see $logf" 3
    fi
    # the plugin only logs a recipe it cannot load or configure, and applies the rest: a half-done stage
    if grep -q 'Recipe validation error' "$logf"; then
        grep 'Recipe validation error' "$logf" | sed 's/ for property / /' | sort -u | head -10 >&2
        discard
        die "recipe validation failed, see $logf" 3
    fi
    log "stage $stage changed $(git -C "$WT" status --porcelain | wc -l | tr -d ' ') files"
    commit "$stage" rewrite "stage $stage rewrite - $(stage_title "$stage")" --allow-empty
}

# a failed rewrite leaves a partial result behind; drop it so `continue` does not commit it as the previous stage's fix
discard() {
    git -C "$WT" reset -q --hard
    git -C "$WT" clean -qfd
    log "rewrite output discarded; $WT is back at $(git -C "$WT" log -1 --format='%h %s')"
}

failed() { # stage
    cat >&2 <<EOF

[upgrade] stage $1 does not build yet. Fix it in $WT (log: $LOG_DIR/build-stage$1.log), then:
[upgrade]     $0 --repo $REPO --target $DST${WT:+ --worktree $WT} continue
[upgrade] Uncommitted fixes are committed for you as "Upgrade-Step: fix"; commits of your own are kept as they are.
[upgrade] A fix that is a pure rename or move belongs in rewrite.yml - see README "Iterating on the recipes".
EOF
    exit 4
}

run_stages() { # first stage
    local s
    for ((s = $1; s <= TO; s++)); do
        rewrite "$s"
        build "$s" "stage $s" || failed "$s"
    done
    if [ "$TO" -lt 3 ]; then
        log "stopped after stage $TO as asked (--to $TO); run continue to go on"
    else
        log "done: $DST is on $(stage_title 3). Review per stage: git log --format='%h %s' $DST"
    fi
}

cmd_plan() {
    local s
    echo "repo      $REPO"
    echo "source    ${SRC:-$(git -C "$REPO" symbolic-ref --short HEAD)}"
    echo "target    $DST  (worktree $WT, logs $LOG_DIR)"
    echo "build     $(build_cmd)"
    echo "stage 0   baseline on $(stage_jdk 0)"
    for s in 1 2 3; do
        echo "stage $s   $(stage_title "$s")"
        echo "          rewrite on $(rewrite_jdk "$s"), build on $(stage_jdk "$s")"
        echo "          recipes com.creed.upgrade.Stage$s from $(stage_artifacts "$s")"
    done
}

cmd_start() {
    SRC=${SRC:-$(git -C "$REPO" symbolic-ref --short HEAD)}
    git -C "$REPO" rev-parse --verify -q "$SRC^{commit}" >/dev/null || die "source $SRC does not exist"
    ! git -C "$REPO" rev-parse --verify -q "refs/heads/$DST" >/dev/null || die "branch $DST already exists - use continue, or delete it"
    [ ! -e "$WT" ] || die "$WT already exists"
    mkdir -p "$LOG_DIR"
    git -C "$REPO" worktree add -q -b "$DST" "$WT" "$SRC"
    log "created $DST from $SRC at $WT"
    if ! $SKIP_BASELINE; then
        build 0 "the source on JDK 11" || die "the source does not build on JDK 11 - nothing to compare against; fix it on $SRC first (or --skip-baseline)" 5
    fi
    commit 0 baseline "baseline - $SRC builds on JDK 11" --allow-empty
    run_stages 1
}

cmd_continue() {
    require_worktree
    mkdir -p "$LOG_DIR"
    local stage
    stage=$(current_stage)
    [ -n "$stage" ] || die "$DST has no Upgrade-Stage commit - was it made by start?"
    if [ "$stage" -ge 1 ]; then
        build "$stage" "stage $stage" || failed "$stage"
        if [ -n "$(git -C "$WT" status --porcelain)" ]; then
            commit "$stage" fix "stage $stage fixes - $(stage_title "$stage")"
            log "committed your stage $stage fixes"
        fi
    fi
    [ "$stage" -lt "$TO" ] || { log "already at stage $stage (--to $TO): nothing to do"; return; }
    run_stages $((stage + 1))
}

cmd_status() {
    require_worktree
    local stage
    stage=$(current_stage)
    echo "$DST at $WT: stage ${stage:-?}${stage:+ - }$( [ "${stage:-0}" -ge 1 ] && stage_title "$stage" || echo baseline)"
    git -C "$WT" log --format='  %h %s' --grep '^Upgrade-Stage: '
    [ -z "$(git -C "$WT" status --porcelain)" ] || echo "  (uncommitted changes in the worktree)"
}

case "$CMD" in
    plan) cmd_plan ;;
    start) cmd_start ;;
    continue) cmd_continue ;;
    status) cmd_status ;;
    *) usage ;;
esac
