#!/usr/bin/env bash
# Daily sync of the JDK17 / Boot 3 / Camel 3 branch into the JDK21 / Boot 4 / Camel 4 branch.
#
#   source ──●──●──●──           business commits, never touched by this script
#             │     │
#          rewrite rewrite       OpenRewrite (rewrite.yml) over the WHOLE source tree
#             ▼     ▼
#   shadow ──S0────S1──          machine-only branch: shadow = rewrite(source HEAD)
#              ╲     ╲  merge
#   target ──●──●─────●──        the JDK21 branch; hand-made migration fixes live here
#
# Merging S(n) into target has merge base S(n-1), so what arrives is
# rewrite(today) - rewrite(yesterday): the business delta, already migrated. Full write-up:
# .support/branch-sync/README.md.
#
# Usage: sync.sh [--source BRANCH] [--target BRANCH] [--shadow BRANCH] COMMAND [ARGS]
#   (the options may also come after the command; env SYNC_SOURCE / SYNC_TARGET / SYNC_SHADOW do the same)
#   --source  the JDK17 branch to read: a local branch or a remote-tracking one (origin/<name>, after git fetch)
#   --target  the JDK21 branch to merge into: must be a LOCAL branch (the script moves it with --apply / init)
#   --shadow  the machine-only branch for this pair; default <target>-shadow. One shadow per source/target pair.
#   --remote  NAME  (env SYNC_REMOTE) share target / shadow through a remote, e.g. origin (CI): before the run
#             `git fetch NAME` and take NAME/<target>, NAME/<shadow> into the local branches (created when missing,
#             fast-forwarded when behind, kept when ahead, refused when diverged); after init / daily / finish push
#             what moved, atomically: the shadow whenever it got a commit (conflicts and failed builds included), the
#             target after init / --apply, the sync branch when it built or failed to build. The source stays as
#             given: pass the remote-tracking one (--source NAME/<jdk17>).
#   --optional NAME[,NAME]  also run these optional recipes, BEFORE the base one (env SYNC_OPTIONAL); known: powermock.
#             The shadow commit records them; `check` reruns with the recorded set. A changed set makes `daily` rewrite
#             again even without new source commits, and also rewrites code that is already synced.
#
#   sync.sh init              first run: create S0 and record it as merged into target (-s ours)
#   sync.sh daily [--apply]   rewrite the new source HEAD, merge it into a sync branch, build it;
#                             --apply fast-forwards target to it (stand-in for merging the PR)
#   sync.sh finish [--apply]  after resolving a conflict by hand in the target worktree
#   sync.sh resume [--apply]  merge the shadow the target does not contain yet, no rewrite: a run elsewhere (CI, with
#                             --remote) ended in a conflict - redo its merge here, resolve, then finish
#   sync.sh check             recipe drift: rewrite the source the shadow last saw again and compare
#   sync.sh reconcile         (DB) mark days whose shadow commit reached the target as COMPLETED, by its merger
#   sync.sh days [N]          (DB) the last N days (default 14): done or not, by whom
#   sync.sh mark DATE COMPLETED|SKIPPED [NOTE]   (DB) close a day by hand, as $SYNC_ACTOR
#   sync.sh assign DATE WHO   (DB) who has to deal with an open day
#
#   (rewrite.yml, plus project-rewrite.yml next to it when present: com.creed.sync.Project, run after the base recipe)
#
# Every init / daily / finish writes a JSON run record to $SYNC_WORK_DIR/runs/<date>/ (and latest.json),
# and - when SYNC_PSQL is set - the same record plus the day's status to PostgreSQL (schema.sql).
#
# Exit codes: 0 done / nothing to do, 2 merge conflict, 3 rewrite failed, 4 build failed, 1 other error.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(git -C "$HERE" rev-parse --show-toplevel)
# the main checkout (not this worktree): scratch worktrees go to its git-ignored tmp/
# (--path-format=absolute: in the main checkout plain --git-common-dir is relative to $HERE, not to the cwd)
MAIN=$(cd "$(git -C "$HERE" rev-parse --path-format=absolute --git-common-dir)/.." && pwd)

usage() { awk 'NR > 1 && /^set -euo/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0"; exit 1; }

# --source / --target / --shadow anywhere on the command line; everything else stays positional
OPT_SRC="" OPT_DST="" OPT_SHADOW="" OPT_OPTIONAL="" OPT_REMOTE="" ARGS=()
while [ $# -gt 0 ]; do
    case "$1" in
        --source|--target|--shadow|--optional|--remote)
            [ $# -ge 2 ] && [ -n "$2" ] || { echo "$1 needs a value" >&2; exit 1; }
            case "$1" in
                --source) OPT_SRC=$2 ;; --target) OPT_DST=$2 ;; --shadow) OPT_SHADOW=$2 ;;
                --optional) OPT_OPTIONAL=${OPT_OPTIONAL:+$OPT_OPTIONAL,}$2 ;;
                --remote) OPT_REMOTE=$2 ;;
            esac
            shift 2 ;;
        --optional=*) OPT_OPTIONAL=${OPT_OPTIONAL:+$OPT_OPTIONAL,}${1#*=}; shift ;;
        --remote=*) OPT_REMOTE=${1#*=}; shift ;;
        --source=*) OPT_SRC=${1#*=}; shift ;;
        --target=*) OPT_DST=${1#*=}; shift ;;
        --shadow=*) OPT_SHADOW=${1#*=}; shift ;;
        -h|--help) usage ;;
        *) ARGS+=("$1"); shift ;;
    esac
done
set -- ${ARGS[@]+"${ARGS[@]}"}

# No default branches: every run names its pair (--source / --target or SYNC_SOURCE / SYNC_TARGET); the shadow
# defaults to <target>-shadow. (The PoC's sync-poc/* branches, README section 3, pass all three explicitly.)
SRC=${OPT_SRC:-${SYNC_SOURCE:-}}
DST=${OPT_DST:-${SYNC_TARGET:-}}
case "${1:-}" in
    init|daily|finish|check|reconcile|days|mark|assign)
        if [ -z "$SRC" ] || [ -z "$DST" ]; then
            echo "[sync] name the branches: --source <jdk17 branch> --target <jdk21 branch> (or SYNC_SOURCE / SYNC_TARGET)" >&2
            exit 1
        fi ;;
esac
SHADOW=${OPT_SHADOW:-${SYNC_SHADOW:-$DST-shadow}}
REMOTE=${OPT_REMOTE:-${SYNC_REMOTE:-}}
# the key of this pair in the run records and the database: spell the branches the same way every day
PAIR="$SRC -> $DST"
# per pair: pending.json, the source / target worktrees and the run records must not be shared between pairs
WORK=${SYNC_WORK_DIR:-$MAIN/tmp/branch-sync-work/$(printf '%s' "$DST" | tr '/' '_')}
RECIPE_CONFIG=${SYNC_RECIPE_CONFIG:-$HERE/rewrite.yml}
RECIPE=${SYNC_RECIPE:-com.creed.sync.Jdk17ToJdk21}
# Project-specific recipes (third-party starter renames, the project's own version properties): a file next to
# rewrite.yml that defines com.creed.sync.Project. Appended to rewrite.yml for the run - the plugin reads one config
# file - and active AFTER the base recipe, so rewrite.yml stays the same for every project. Optional.
PROJECT_CONFIG=${SYNC_PROJECT_CONFIG:-$HERE/project-rewrite.yml}
PROJECT_RECIPE=com.creed.sync.Project
# Every version pinned: the same source must always give the same shadow tree (sync.sh check).
REWRITE_PLUGIN=org.openrewrite.maven:rewrite-maven-plugin:6.46.1
# Optional recipe sets: name -> the rewrite.yml recipe, and the recipe jars only it needs (not loaded otherwise, so a
# run without it resolves exactly the same jars as before).
optional_recipe() {
    case "$1" in
        powermock) echo com.creed.sync.optional.PowerMockToMockito5 ;;
        *) return 1 ;;
    esac
}
optional_artifacts() {
    case "$1" in
        # rewrite-static-analysis pinned to 2.41.1 at depth 1: rewrite-testing-frameworks 3.44.0 declares 2.41.0, which
        # lacks RemoveDuplicateAnnotations - a recipe validation error otherwise (2026-12-01)
        powermock) echo org.openrewrite.recipe:rewrite-testing-frameworks:3.44.0,org.openrewrite.recipe:rewrite-static-analysis:2.41.1 ;;
    esac
}
# "a,b,a" -> "a,b" (sorted, unique, validated); "" stays ""
normalize_optional() {
    local n out=()
    for n in $(printf '%s' "$1" | tr ', ' '\n\n' | sed '/^$/d' | LC_ALL=C sort -u); do
        optional_recipe "$n" >/dev/null || { echo "unknown optional recipe '$n' (known: powermock)" >&2; exit 1; }
        out+=("$n")
    done
    local IFS=,
    echo "${out[*]-}"
}
OPTIONAL=$(normalize_optional "${OPT_OPTIONAL:-${SYNC_OPTIONAL:-}}")

# own Java recipes (what rewrite.yml cannot express declaratively): built from $HERE/recipes before every rewrite
LOCAL_RECIPES=$HERE/recipes
LOCAL_RECIPES_GAV=com.creed.sync:creed-sync-recipes:1.0.0
RECIPE_ARTIFACTS=org.openrewrite.recipe:rewrite-spring:6.37.1,org.openrewrite.recipe:rewrite-jackson:1.29.0,org.openrewrite.recipe:rewrite-migrate-java:3.42.1,org.apache.camel.upgrade:camel-upgrade-recipes:4.23.0,org.openrewrite.recipe:rewrite-apache:2.30.0,$LOCAL_RECIPES_GAV
REWRITE_JAVA_HOME=${REWRITE_JAVA_HOME:-${JAVA_HOME:-}}
BUILD_JAVA_HOME=${BUILD_JAVA_HOME:-$REWRITE_JAVA_HOME}
# the gate a sync branch has to pass; a pair with known-broken tests on the source side overrides it (the PoC
# excluded one: SYNC_BUILD_CMD="mvn -B -q install -Dtest=!ActuatorMetricsLoggerTest -Dsurefire.failIfNoSpecifiedTests=false")
BUILD_CMD=${SYNC_BUILD_CMD:-mvn -B -q install}

# Who runs this: CI sets SYNC_ACTOR (e.g. "ci-bot" or the scheduler's user); locally it is the git identity.
ACTOR=${SYNC_ACTOR:-"$(git config user.name || echo unknown) <$(git config user.email || true)>"}
# The day a run counts for. Override only to backfill or to test (the PoC simulates several days).
SYNC_DATE=${SYNC_DATE:-$(date +%F)}
# Whole psql command, connection included, e.g. "psql postgresql://sync@db:5432/migration_risk" (password from
# PGPASSWORD / ~/.pgpass, never on the command line) or "docker exec -i creed-artifactory-db psql -U artifactory
# -d migration_risk". Unset: JSON files only.
SYNC_PSQL=${SYNC_PSQL:-}

log() { printf '[sync] %s\n' "$*" >&2; }
die() { log "$1"; exit "${2:-1}"; }

mkdir -p "$WORK"
cd "$ROOT"

# ---------------------------------------------------------------- run record state (written by on_exit)
RECORD=0
RUN_ID=$(uuidgen | tr 'A-Z' 'a-z')
COMMAND=${1:-}
STARTED_AT=$(date -u +%Y-%m-%dT%H:%M:%SZ)
RESULT=""            # set on the exit-0 paths; failures are derived from the exit code
SRC_SHA="" PREV_SHA="" NEW_COMMITS="" SHADOW_SHA="" SYNC_BRANCH="" SYNC_HEAD=""
ASSIGNEE="" RESOLVED_BY="" DAY_DATE=$SYNC_DATE
CONFLICTS=() RERERE=()
REWRITE_LOG=$WORK/rewrite.log BUILD_LOG=$WORK/build.log MERGE_LOG=$WORK/merge.log
PENDING=$WORK/pending.json   # the open sync branch's facts, for `finish`

# Moving a branch that some worktree has checked out would leave that worktree's files behind its HEAD.
target_movable() {
    if git worktree list --porcelain | grep -qx "branch refs/heads/$DST"; then
        die "$DST is checked out in a worktree (git worktree list): switch it away (git switch --detach) first"
    fi
}

# Wrong branch names fail here, before anything is rewritten, merged or moved.
check_branches() {
    git rev-parse --verify -q "$SRC^{commit}" >/dev/null \
        || die "source branch '$SRC' not found (a remote one is origin/<name>, after git fetch)"
    git show-ref --verify -q "refs/heads/$DST" \
        || die "target branch '$DST' is not a local branch: create one first (git branch ${DST##*/} $DST) and pass --target ${DST##*/}"
    [ "$SRC" != "$DST" ] && [ "$SHADOW" != "$SRC" ] && [ "$SHADOW" != "$DST" ] \
        || die "source, target and shadow must be three different branches"
    # a shadow is written to, so it is a local branch: "origin/x" would become a LOCAL branch named origin/x
    local r
    for r in $(git remote); do
        case "$SHADOW" in "$r"/*)
            die "shadow '$SHADOW' looks like a remote-tracking branch: name the local one (--shadow ${SHADOW#"$r"/}), add --remote $r to share it" ;;
        esac
    done
    # a shadow made from another source would merge that branch's code into the target
    if git show-ref --verify -q "refs/heads/$SHADOW" && [ "${SYNC_SHADOW_FORCE:-0}" != 1 ]; then
        local made_from
        made_from=$(git log -1 --format=%s "refs/heads/$SHADOW" | sed -n 's/^shadow: rewrite of \(.*\)@[0-9a-f]*$/\1/p')
        [ "$made_from" = "$SRC" ] || die "shadow '$SHADOW' was made from '$made_from', not '$SRC': wrong --shadow? \
(renamed the source on purpose: SYNC_SHADOW_FORCE=1 once)"
    fi
    log "source $SRC -> target $DST (shadow $SHADOW)${OPTIONAL:+, optional recipes: $OPTIONAL}"
}

# ---------------------------------------------------------------- --remote: fetch before, push after

# Take the remote's target and shadow into the local branches the script works on (a CI clone has neither).
sync_from_remote() {
    [ -n "$REMOTE" ] || return 0
    git remote get-url "$REMOTE" >/dev/null 2>&1 || die "--remote $REMOTE: no such remote (git remote -v)"
    log "fetching $REMOTE"
    git fetch -q "$REMOTE" || die "git fetch $REMOTE failed"
    adopt_remote_branch "$DST"
    adopt_remote_branch "$SHADOW"
}

adopt_remote_branch() { # branch
    local b=$1 r l
    r=$(git rev-parse -q --verify "refs/remotes/$REMOTE/$b^{commit}") || return 0   # not on the remote (yet)
    if ! l=$(git rev-parse -q --verify "refs/heads/$b^{commit}"); then
        git update-ref "refs/heads/$b" "$r"
        log "$b: created from $REMOTE/$b (${r:0:10})"
    elif [ "$l" = "$r" ]; then
        return 0
    elif git merge-base --is-ancestor "$l" "$r"; then
        git worktree list --porcelain | grep -qx "branch refs/heads/$b" \
            && die "$b is checked out in a worktree and behind $REMOTE/$b: switch it away (git switch --detach) first"
        git update-ref "refs/heads/$b" "$r" "$l"
        log "$b: fast-forwarded to $REMOTE/$b (${r:0:10})"
    elif git merge-base --is-ancestor "$r" "$l"; then
        log "WARN: $b is ahead of $REMOTE/$b (not pushed yet) - keeping the local one (only init / --apply push the target)"
    else
        die "$b and $REMOTE/$b have diverged (local ${l:0:10}, remote ${r:0:10}): reconcile them by hand first"
    fi
}

# What this run moved, in one atomic push. The shadow goes up even on a conflict or a failed build: the shadow commit
# is made with the current time, so a lost one cannot be made again with the same id, and the day's merge base is gone.
push_to_remote() {
    [ -n "$REMOTE" ] || return 0
    case "$COMMAND" in init|daily|resume|finish) ;; *) return 0 ;; esac
    local refs=()
    if [ -n "$SHADOW_SHA" ] && git show-ref -q --verify "refs/heads/$SHADOW"; then
        refs+=("refs/heads/$SHADOW:refs/heads/$SHADOW")
    fi
    case "$RESULT" in INITIALIZED|APPLIED) refs+=("refs/heads/$DST:refs/heads/$DST") ;; esac
    # the sync branch is per source commit and re-created by a rerun of the same day: forced, it is the machine's
    case "$RESULT" in BUILT|BUILD_FAILED)
        if [ -n "$SYNC_BRANCH" ] && git show-ref -q --verify "refs/heads/$SYNC_BRANCH"; then
            refs+=("+refs/heads/$SYNC_BRANCH:refs/heads/$SYNC_BRANCH")
        fi ;;
    esac
    [ ${#refs[@]} -gt 0 ] || return 0
    log "pushing to $REMOTE: ${refs[*]}"
    git push -q --atomic "$REMOTE" "${refs[@]}"
}

sync_branch() { printf 'sync/%s-%s' "${DST##*/}" "${1:0:10}"; }

shadow_source() { git log -1 --format=%B "refs/heads/$SHADOW" | sed -n 's/^Source-Commit: //p'; }

fresh_worktree() { # dir, commit-ish, then `git worktree add` options
    local dir=$1 rev=$2; shift 2
    git worktree remove --force "$dir" 2>/dev/null || true
    git worktree prune
    git worktree add --force "$@" "$dir" "$rev" >/dev/null 2>&1 || git worktree add --force "$@" "$dir" "$rev" >&2
}

# Authors of the source commits in PREV..SRC (optionally only those touching the given paths): who has to act.
authors_of() {
    [ -n "$PREV_SHA" ] && [ -n "$SRC_SHA" ] || return 0
    git log --format='%an <%ae>' "$PREV_SHA..$SRC_SHA" -- "$@" | sort -u | paste -sd, - | sed 's/,/, /g'
}

# Everything that decides what the rewrite produces: rewrite.yml, the own recipes' sources, and this script (how it
# runs the plugin - e.g. the test-compile it needs). Goes into the shadow commit (Recipe-Config) and the run record,
# so a changed recipe is visible next to the diff it causes, and `daily` rewrites again when it changed.
recipe_hash() {
    { cat "$RECIPE_CONFIG" "$HERE/sync.sh"; [ ! -f "$PROJECT_CONFIG" ] || cat "$PROJECT_CONFIG"; find "$LOCAL_RECIPES/pom.xml" "$LOCAL_RECIPES/src/main" -type f | LC_ALL=C sort | xargs cat; } \
        | git hash-object --stdin
}
shadow_recipe_hash() { git log -1 --format=%B "refs/heads/$SHADOW" | sed -n 's/^Recipe-Config: //p'; }

# The own recipes jar, built and tested from this checkout's sources into the local Maven repo.
install_local_recipes() {
    log "installing $LOCAL_RECIPES_GAV"
    (cd "$LOCAL_RECIPES" && JAVA_HOME=$REWRITE_JAVA_HOME mvn -B -q install) > "$WORK/recipes.log" 2>&1 \
        || die "the own recipes do not build or their tests fail, see $WORK/recipes.log" 3
}

# The recipes of this run, in order: the enabled optional ones FIRST, then the base recipe. powermock has to come
# first - UpgradeSpringBoot_4_0 walks down to Boot 2.4's SpringBoot2JUnit4to5Migration -> Mockito1to4Migration ->
# ReplacePowerMockito and, in that order, deletes mockStatic(..) without creating a MockedStatic and leaves whenNew /
# verifyStatic / doNothing on a removed dependency (2026-12-01). Migrated first, nothing PowerMock is left for it.
active_recipes() {
    local n list=""
    for n in $(printf '%s' "$OPTIONAL" | tr ',' ' '); do list="$list$(optional_recipe "$n"),"; done
    list="$list$RECIPE"
    if [ -f "$PROJECT_CONFIG" ]; then list="$list,$PROJECT_RECIPE"; fi
    echo "$list"
}
# rewrite.yml, plus project-rewrite.yml when there is one (it starts with its own `---`)
effective_config() {
    [ -f "$PROJECT_CONFIG" ] || { echo "$RECIPE_CONFIG"; return 0; }
    # otherwise the plugin fails late with "Recipe(s) not found: com.creed.sync.Project"
    grep -qE "^name: *$PROJECT_RECIPE *\$" "$PROJECT_CONFIG" \
        || die "$PROJECT_CONFIG does not define $PROJECT_RECIPE (a recipe with 'name: $PROJECT_RECIPE')" 3
    { cat "$RECIPE_CONFIG"; echo; cat "$PROJECT_CONFIG"; } > "$WORK/rewrite-effective.yml"
    echo "$WORK/rewrite-effective.yml"
}
active_artifacts() {
    local n list=$RECIPE_ARTIFACTS
    for n in $(printf '%s' "$OPTIONAL" | tr ',' ' '); do list="$list,$(optional_artifacts "$n")"; done
    echo "$list"
}
# the optional set the shadow's last commit was made with ("" for none, also for shadows made before the trailer)
shadow_optional() {
    git log -1 --format=%B "refs/heads/$SHADOW" 2>/dev/null | sed -n 's/^Optional-Recipes: //p' | sed 's/^none$//'
}

# rewrite(source commit) -> tree id on stdout
rewrite_tree() {
    local sha=$1 wt=$WORK/source config
    # checked before anything is checked out or rewritten; explicit exit: set -e does not reach into $(..)
    config=$(effective_config) || exit 3
    install_local_recipes
    fresh_worktree "$wt" "$sha" --detach
    log "rewriting $SRC@${sha:0:10} with $(active_recipes)"
    # test-compile first, in the same Maven run: runNoFork parses test sources against target/classes, and a fresh
    # worktree has none - every project class used in a test is then untyped and type-matching recipes skip it
    # silently (found 2026-12-01: OrderIds / Stamp in OrderNumbersTest "type is missing", via FindMissingTypes).
    if ! (cd "$wt" && JAVA_HOME=$REWRITE_JAVA_HOME mvn -B -DskipTests test-compile "$REWRITE_PLUGIN:runNoFork" \
            -Drewrite.configLocation="$config" \
            -Drewrite.activeRecipes="$(active_recipes)" \
            -Drewrite.recipeArtifactCoordinates="$(active_artifacts)" \
            -Drewrite.exportDatatables=false) > "$REWRITE_LOG" 2>&1; then
        die "rewrite failed, see $REWRITE_LOG" 3
    fi
    # the plugin only logs a bad recipe parameter and carries on with the step skipped
    if grep -q 'Recipe validation error' "$REWRITE_LOG"; then
        grep 'Recipe validation error' "$REWRITE_LOG" >&2
        die "recipe validation failed, see $REWRITE_LOG" 3
    fi
    git -C "$wt" add -A   # target/ is git-ignored, the compiled classes stay out of the tree
    git -C "$wt" write-tree
}

shadow_commit() { # tree, source sha, [parent]
    local msg
    msg="shadow: rewrite of $SRC@${2:0:10}

Source-Commit: $2
Recipe: $RECIPE
Optional-Recipes: ${OPTIONAL:-none}
Recipe-Config: $(recipe_hash)"
    if [ -n "${3:-}" ]; then
        git commit-tree "$1" -p "$3" -m "$msg"
    else
        git commit-tree "$1" -m "$msg"
    fi
}

build_and_apply() { # worktree, apply flag
    local wt=$1 apply=$2 head
    if [ -n "$(git -C "$wt" diff --name-only --diff-filter=U)" ] || [ -f "$(git -C "$wt" rev-parse --git-dir)/MERGE_HEAD" ]; then
        die "the merge in $wt is not committed yet" 2
    fi
    SYNC_HEAD=$(git -C "$wt" rev-parse HEAD)
    log "building $(git -C "$wt" rev-parse --abbrev-ref HEAD): $BUILD_CMD"
    if ! (cd "$wt" && JAVA_HOME=$BUILD_JAVA_HOME bash -c "$BUILD_CMD") > "$BUILD_LOG" 2>&1; then
        [ -n "$ASSIGNEE" ] || ASSIGNEE=$(authors_of)
        die "build failed, see $BUILD_LOG (the sync branch is kept for the fix)" 4
    fi
    head=$SYNC_HEAD
    if [ "$apply" = 1 ]; then
        target_movable
        # compare-and-swap: refuses if someone moved the target meanwhile
        git merge-base --is-ancestor "refs/heads/$DST" "$head" || die "$DST moved on, rerun" 1
        git update-ref "refs/heads/$DST" "$head" "$(git rev-parse "refs/heads/$DST")"
        log "$DST -> ${head:0:10}"
        RESULT=APPLIED
    else
        if [ -n "$REMOTE" ]; then
            log "built. $(git -C "$wt" rev-parse --abbrev-ref HEAD) goes to $REMOTE at the end of this run: open a PR into $DST"
        else
            log "built. Push $(git -C "$wt" rev-parse --abbrev-ref HEAD) and open a PR into $DST"
        fi
        RESULT=BUILT
    fi
}

# ---------------------------------------------------------------- JSON record + DB

# lines on stdin -> the named array (bash 3.2, macOS's /bin/bash, has no mapfile)
lines_into() {
    local __line
    eval "$1=()"
    while IFS= read -r __line; do
        [ -n "$__line" ] && eval "$1+=(\"\$__line\")"
    done
    return 0
}

json_array() { # args -> JSON array of strings
    if [ $# -eq 0 ]; then echo '[]'; else printf '%s\n' "$@" | jq -R . | jq -sc .; fi
}

# result of this run -> the day's status / completion
day_status() {
    case "$RESULT" in
        UP_TO_DATE)  echo NO_CHANGES ;;
        INITIALIZED) echo COMPLETED ;;
        APPLIED)     echo COMPLETED ;;
        BUILT)       echo AWAITING_MERGE ;;
        CONFLICT)    echo CONFLICT ;;
        *)           echo FAILED ;;
    esac
}
completion() {
    [ "$(day_status)" = NO_CHANGES ] && { echo AUTO; return 0; }
    [ "$(day_status)" = COMPLETED ] || return 0
    if [ -n "$RESOLVED_BY" ]; then echo MANUAL; else echo AUTO; fi
}
completed_by() {
    case "$(day_status)" in COMPLETED|NO_CHANGES) ;; *) return 0 ;; esac
    if [ -n "$RESOLVED_BY" ]; then echo "$RESOLVED_BY"; else echo "$ACTOR"; fi
}

write_record() { # exit code -> one-line JSON on stdout
    local code=$1 finished
    finished=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    jq -nc \
        --arg runId "$RUN_ID" --arg command "$COMMAND" --arg pair "$PAIR" --arg syncDate "$DAY_DATE" \
        --arg result "$RESULT" --argjson exitCode "$code" \
        --arg srcBranch "$SRC" --arg srcSha "$SRC_SHA" --arg prevSha "$PREV_SHA" --arg newCommits "$NEW_COMMITS" \
        --arg shadowBranch "$SHADOW" --arg shadowSha "$SHADOW_SHA" \
        --arg dstBranch "$DST" --arg dstSha "$(git rev-parse -q --verify "refs/heads/$DST" || true)" \
        --arg syncBranch "$SYNC_BRANCH" --arg syncHead "$SYNC_HEAD" \
        --argjson conflicts "$(json_array ${CONFLICTS[@]+"${CONFLICTS[@]}"})" \
        --argjson rerere "$(json_array ${RERERE[@]+"${RERERE[@]}"})" \
        --arg dayStatus "$(day_status)" --arg completion "$(completion)" --arg completedBy "$(completed_by)" \
        --arg assignee "$ASSIGNEE" --arg resolvedBy "$RESOLVED_BY" \
        --arg runner "$ACTOR" --arg host "${SYNC_HOST:-$(hostname)}" \
        --arg recipe "$RECIPE" --arg optional "$OPTIONAL" --arg recipeHash "$(recipe_hash)" --arg plugin "$REWRITE_PLUGIN" \
        --arg startedAt "$STARTED_AT" --arg finishedAt "$finished" --argjson duration "$SECONDS" \
        'def n: if . == "" then null else . end;
        {
          schemaVersion: 1, runId: $runId, command: $command, pair: $pair, syncDate: $syncDate,
          result: $result, exitCode: $exitCode,
          source: {branch: $srcBranch, sha: ($srcSha|n), previousSha: ($prevSha|n),
                   newCommits: (if $newCommits == "" then null else ($newCommits|tonumber) end)},
          shadow: {branch: $shadowBranch, sha: ($shadowSha|n)},
          target: {branch: $dstBranch, sha: ($dstSha|n)},
          syncBranch: {name: ($syncBranch|n), head: ($syncHead|n)},
          conflicts: $conflicts, rerereResolved: $rerere,
          day: {status: $dayStatus, completion: ($completion|n), completedBy: ($completedBy|n),
                assignee: ($assignee|n), resolvedBy: ($resolvedBy|n)},
          runner: $runner, host: $host,
          recipe: {name: $recipe, optional: ($optional | split(",") | map(select(. != ""))),
                   configHash: $recipeHash, plugin: $plugin},
          startedAt: $startedAt, finishedAt: $finishedAt, durationSeconds: $duration
        }'
}

psql_run() { # SQL on stdin, psql -v pairs as args
    local cmd
    read -r -a cmd <<< "$SYNC_PSQL"
    "${cmd[@]}" -X -q -v ON_ERROR_STOP=1 "$@"
}

db_record() { # record json
    local rec=$1 status
    status=$(jq -r .day.status <<< "$rec")
    { cat "$HERE/schema.sql"; cat <<'SQL'
begin;
insert into branch_sync.sync_run (run_id, pair, command, sync_date, result, exit_code, source_sha, previous_source_sha,
    new_commits, shadow_sha, sync_branch, sync_head, conflicts, rerere_resolved, assignee, resolved_by, runner, host,
    recipe_config_hash, started_at, finished_at, record)
select (r->>'runId')::uuid, r->>'pair', r->>'command', (r->>'syncDate')::date, r->>'result', (r->>'exitCode')::int,
    r#>>'{source,sha}', r#>>'{source,previousSha}', (r#>>'{source,newCommits}')::int, r#>>'{shadow,sha}',
    r#>>'{syncBranch,name}', r#>>'{syncBranch,head}', r->'conflicts', r->'rerereResolved', r#>>'{day,assignee}',
    r#>>'{day,resolvedBy}', r->>'runner', r->>'host', r#>>'{recipe,configHash}', (r->>'startedAt')::timestamptz,
    (r->>'finishedAt')::timestamptz, r
from (select :'rec'::jsonb as r) x;

-- a NO_CHANGES run never overwrites what the day already says
insert into branch_sync.sync_day as d (pair, sync_date, status, source_sha, shadow_sha, sync_branch, assignee,
    resolved_by, completed_by, completed_at, completion, last_run_id, updated_at)
select r->>'pair', (r->>'syncDate')::date, r#>>'{day,status}', r#>>'{source,sha}', r#>>'{shadow,sha}',
    r#>>'{syncBranch,name}', r#>>'{day,assignee}', r#>>'{day,resolvedBy}', r#>>'{day,completedBy}',
    case when r#>>'{day,status}' in ('COMPLETED', 'NO_CHANGES') then (r->>'finishedAt')::timestamptz end,
    coalesce(r#>>'{day,completion}', case when r#>>'{day,status}' = 'NO_CHANGES' then 'AUTO' end),
    (r->>'runId')::uuid, now()
from (select :'rec'::jsonb as r) x
on conflict (pair, sync_date) do update set
    status       = excluded.status,
    source_sha   = coalesce(excluded.source_sha, d.source_sha),
    shadow_sha   = coalesce(excluded.shadow_sha, d.shadow_sha),
    sync_branch  = coalesce(excluded.sync_branch, d.sync_branch),
    assignee     = coalesce(excluded.assignee, d.assignee),
    resolved_by  = coalesce(excluded.resolved_by, d.resolved_by),
    completed_by = excluded.completed_by,
    completed_at = excluded.completed_at,
    completion   = excluded.completion,
    last_run_id  = excluded.last_run_id,
    updated_at   = now()
where excluded.status <> 'NO_CHANGES';
commit;
SQL
    } | psql_run -v rec="$rec" >/dev/null || return 1
    log "recorded run ${RUN_ID:0:8} in the database: day $DAY_DATE = $status"
}

# Open days whose shadow commit is now in the target: COMPLETED by whoever merged it (the first-parent commit of the
# target that brought it in - the PR merge, or the sync merge --apply made). Also closes days a later sync superseded.
# The commit on the target's first-parent line that brought `sha` in: the oldest one still containing it.
# (rev-list --first-parent --ancestry-path finds nothing here: the walk never follows the merge's 2nd parent.)
merger_of() {
    local c found=""
    while read -r c; do
        git merge-base --is-ancestor "$1" "$c" || break
        found=$c
    done < <(git rev-list --first-parent "refs/heads/$DST")
    echo "$found"
}

db_reconcile() {
    local rows date sha merger by at
    rows=$(psql_run -At -F $'\t' -v pair="$PAIR" <<'SQL'
select sync_date, shadow_sha from branch_sync.sync_day
where pair = :'pair' and status in ('AWAITING_MERGE', 'CONFLICT', 'FAILED') and shadow_sha is not null
order by sync_date;
SQL
) || return 1
    [ -n "$rows" ] || return 0
    while IFS=$'\t' read -r date sha; do
        git merge-base --is-ancestor "$sha" "refs/heads/$DST" 2>/dev/null || continue
        merger=$(merger_of "$sha")
        [ -n "$merger" ] || continue
        by=$(git log -1 --format='%an <%ae>' "$merger")
        at=$(git log -1 --format=%cI "$merger")
        psql_run -v pair="$PAIR" -v d="$date" -v by="$by" -v at="$at" -v merger="$merger" >/dev/null <<'SQL'
update branch_sync.sync_day
set status = 'COMPLETED', completion = 'MERGED', completed_by = :'by', completed_at = :'at'::timestamptz,
    note = coalesce(note || ' / ', '') || 'reached the target in ' || left(:'merger', 10), updated_at = now()
where pair = :'pair' and sync_date = :'d'::date and status in ('AWAITING_MERGE', 'CONFLICT', 'FAILED');
SQL
        log "day $date: COMPLETED - its shadow commit reached $DST in ${merger:0:10} by $by"
    done <<< "$rows"
}

on_exit() {
    local code=$? dir rec
    [ "$RECORD" = 1 ] || return 0
    set +e
    if [ -z "$RESULT" ] || [ "$code" != 0 ]; then
        case $code in 0) RESULT=UNKNOWN ;; 2) RESULT=CONFLICT ;; 3) RESULT=REWRITE_FAILED ;; 4) RESULT=BUILD_FAILED ;; *) RESULT=ERROR ;; esac
    fi
    if [ "$RESULT" = REWRITE_FAILED ] && [ -z "$ASSIGNEE" ]; then ASSIGNEE=$(authors_of); fi
    # before the record: a push that fails turns a good run into exit 1 (tomorrow's run would miss today's shadow)
    if ! push_to_remote; then
        log "ERROR: the push to $REMOTE failed - push by hand: the shadow above all (git push $REMOTE $SHADOW)"
        [ "$code" != 0 ] || code=1
    fi
    rec=$(write_record "$code")
    dir=$WORK/runs/$DAY_DATE
    mkdir -p "$dir"
    jq . <<< "$rec" > "$dir/$(date +%H%M%S)-${RUN_ID:0:8}.json"
    jq . <<< "$rec" > "$WORK/runs/latest.json"
    # keep the logs this run produced next to its record
    for f in "$REWRITE_LOG" "$MERGE_LOG" "$BUILD_LOG"; do
        [ -f "$f" ] && [ "$f" -nt "$WORK/runs/.start-$RUN_ID" ] && cp "$f" "$dir/${RUN_ID:0:8}-$(basename "$f")"
    done
    rm -f "$WORK/runs/.start-$RUN_ID"
    log "run record: $dir (result $RESULT, day $(jq -r .day.status <<< "$rec"))"
    if [ -n "$SYNC_PSQL" ]; then
        # the record on disk is the source of truth; a database that is down must not fail a good sync
        db_record "$rec" || log "WARN: could not write the run to the database - it is in $dir"
        db_reconcile || log "WARN: reconcile against the database failed"
    fi
    exit "$code"
}

start_record() {
    RECORD=1
    mkdir -p "$WORK/runs"
    touch "$WORK/runs/.start-$RUN_ID"
    trap on_exit EXIT
}

# ---------------------------------------------------------------- commands

cmd_init() {
    git rev-parse --verify -q "refs/heads/$SHADOW" >/dev/null && die "$SHADOW exists already"
    target_movable
    local tree wt=$WORK/target
    SRC_SHA=$(git rev-parse --verify "$SRC^{commit}")
    tree=$(rewrite_tree "$SRC_SHA")
    SHADOW_SHA=$(shadow_commit "$tree" "$SRC_SHA")
    git update-ref "refs/heads/$SHADOW" "$SHADOW_SHA"
    log "$SHADOW = ${SHADOW_SHA:0:10} (root)"

    # The target already holds its own migration of this source: record S0 as merged without taking
    # anything from it, so the first daily merge has S0 as its base.
    fresh_worktree "$wt" "refs/heads/$DST" --detach
    git -C "$wt" merge -s ours --allow-unrelated-histories --no-edit \
        -m "sync: baseline $SHADOW (rewrite of $SRC@${SRC_SHA:0:10}), marked as merged" "$SHADOW_SHA" >/dev/null
    git update-ref "refs/heads/$DST" "$(git -C "$wt" rev-parse HEAD)" "$(git rev-parse "refs/heads/$DST")"
    log "$DST now records S0 as merged. Where the target differs from the recipe output (the hand fixes):"
    git diff --stat "$SHADOW_SHA" "refs/heads/$DST" -- . ':(exclude).support/branch-sync' >&2 || true
    RESULT=INITIALIZED
}

cmd_daily() {
    local apply=0 tree parent wt=$WORK/target
    [ "${1:-}" = --apply ] && apply=1
    git rev-parse --verify -q "refs/heads/$SHADOW" >/dev/null || die "no $SHADOW: run sync.sh init first"
    SRC_SHA=$(git rev-parse --verify "$SRC^{commit}")
    PREV_SHA=$(shadow_source)
    # same source but a different optional set or changed recipes: rewrite again - the shadow then carries exactly
    # what the new recipes do differently, and today's merge brings it
    if [ "$SRC_SHA" = "$PREV_SHA" ] && [ "$(shadow_optional)" = "$OPTIONAL" ] && [ "$(shadow_recipe_hash)" = "$(recipe_hash)" ]; then
        log "$SRC@${SRC_SHA:0:10} already synced"
        NEW_COMMITS=0
        RESULT=UP_TO_DATE
        return 0
    fi
    if [ "$(shadow_optional)" != "$OPTIONAL" ]; then
        log "NOTE: optional recipes change from '$(shadow_optional)' to '$OPTIONAL': today's merge also carries their"
        log "      rewrite of code synced before - review it as such"
    fi
    NEW_COMMITS=$(git rev-list --count "$PREV_SHA..$SRC_SHA")
    if [ "$(shadow_recipe_hash)" != "$(recipe_hash)" ]; then
        log "NOTE: the recipes changed since the shadow was made (Recipe-Config $(shadow_recipe_hash | cut -c1-10) -> $(recipe_hash | cut -c1-10)):"
        log "      today's merge also carries what they now do differently to code synced before"
    fi
    if [ "$SRC_SHA" = "$PREV_SHA" ]; then
        log "$SRC@${SRC_SHA:0:10}: no new commits, rewriting again for the changed recipes / optional set"
    else
        log "$SRC: ${PREV_SHA:0:10} -> ${SRC_SHA:0:10} ($NEW_COMMITS new commits)"
    fi
    tree=$(rewrite_tree "$SRC_SHA")
    parent=$(git rev-parse "refs/heads/$SHADOW")
    SHADOW_SHA=$(shadow_commit "$tree" "$SRC_SHA" "$parent")
    git update-ref "refs/heads/$SHADOW" "$SHADOW_SHA" "$parent"
    log "$SHADOW -> ${SHADOW_SHA:0:10}: $(git diff --shortstat "$parent" "$SHADOW_SHA")"

    merge_shadow "$apply"
}

# The shadow's tip into a fresh sync branch off the target (rerere on), then build. Shared by daily and resume.
merge_shadow() { # apply flag
    local apply=$1 wt=$WORK/target
    SYNC_BRANCH=$(sync_branch "$SRC_SHA")
    fresh_worktree "$wt" "refs/heads/$DST" -B "$SYNC_BRANCH"
    if ! git -C "$wt" -c rerere.enabled=true -c rerere.autoUpdate=true \
            merge --no-ff --no-edit -m "sync: $SRC@${SRC_SHA:0:10} into $DST" "refs/heads/$SHADOW" > "$MERGE_LOG" 2>&1; then
        cat "$MERGE_LOG" >&2
        lines_into RERERE < <(sed -n "s/^Staged '\(.*\)' using previous resolution.*/\1/p" "$MERGE_LOG")
        lines_into CONFLICTS < <(git -C "$wt" diff --name-only --diff-filter=U)
        if [ ${#CONFLICTS[@]} -eq 0 ]; then
            log "every conflict was resolved from a recorded resolution (rerere) - review them in the PR"
            git -C "$wt" commit --no-edit >/dev/null
        else
            ASSIGNEE=${SYNC_ASSIGNEE:-$(authors_of "${CONFLICTS[@]}")}
            [ -n "$ASSIGNEE" ] || ASSIGNEE=$(authors_of)
            save_pending
            log "conflicts in $wt (assigned to: ${ASSIGNEE:-nobody}):"
            printf '  %s\n' "${CONFLICTS[@]}" >&2
            [ -z "$REMOTE" ] || [ "$COMMAND" = resume ] || log "the shadow is pushed to $REMOTE: on another machine, sync.sh --remote $REMOTE --source $SRC --target $DST resume"
            die "resolve, git add, git commit (rerere records the resolution), then: sync.sh finish" 2
        fi
    else
        cat "$MERGE_LOG" >&2
    fi
    save_pending
    build_and_apply "$wt" "$apply"
}

save_pending() {
    jq -n --arg date "$DAY_DATE" --arg src "$SRC_SHA" --arg prev "$PREV_SHA" --arg shadow "$SHADOW_SHA" \
        --arg branch "$SYNC_BRANCH" --arg assignee "$ASSIGNEE" --arg newCommits "$NEW_COMMITS" \
        --argjson conflicts "$(json_array ${CONFLICTS[@]+"${CONFLICTS[@]}"})" \
        '{syncDate: $date, sourceSha: $src, previousSha: $prev, shadowSha: $shadow, syncBranch: $branch,
          assignee: $assignee, newCommits: $newCommits, conflicts: $conflicts}' > "$PENDING"
}

# Merge the shadow the target does not contain yet, without rewriting: after a run elsewhere (CI) ended in a conflict,
# its shadow commit is on the remote but its sync worktree is not here - and `daily` would only say "already synced".
cmd_resume() {
    local apply=0 base
    [ "${1:-}" = --apply ] && apply=1
    git rev-parse --verify -q "refs/heads/$SHADOW" >/dev/null || die "no $SHADOW: run sync.sh init first"
    SHADOW_SHA=$(git rev-parse "refs/heads/$SHADOW")
    SRC_SHA=$(shadow_source)
    if git merge-base --is-ancestor "$SHADOW_SHA" "refs/heads/$DST"; then
        log "$DST already contains $SHADOW@${SHADOW_SHA:0:10}: nothing to resume"
        NEW_COMMITS=0
        RESULT=UP_TO_DATE
        return 0
    fi
    # the source commit the target last took in: its shadow commit is the merge base
    base=$(git merge-base "refs/heads/$DST" "$SHADOW_SHA")
    PREV_SHA=$(git log -1 --format=%B "$base" | sed -n 's/^Source-Commit: //p')
    [ -z "$PREV_SHA" ] || NEW_COMMITS=$(git rev-list --count "$PREV_SHA..$SRC_SHA")
    log "resuming $SHADOW@${SHADOW_SHA:0:10} (rewrite of $SRC@${SRC_SHA:0:10}) into $DST - no rewrite"
    merge_shadow "$apply"
}

cmd_finish() {
    local apply=0 wt=$WORK/target
    [ "${1:-}" = --apply ] && apply=1
    [ -f "$PENDING" ] || die "no open sync branch to finish ($PENDING missing)"
    # the run counts for the day the conflict was found on, not the day it was resolved
    DAY_DATE=$(jq -r .syncDate "$PENDING")
    SRC_SHA=$(jq -r .sourceSha "$PENDING")
    PREV_SHA=$(jq -r .previousSha "$PENDING")
    SHADOW_SHA=$(jq -r .shadowSha "$PENDING")
    SYNC_BRANCH=$(jq -r .syncBranch "$PENDING")
    NEW_COMMITS=$(jq -r .newCommits "$PENDING")
    ASSIGNEE=$(jq -r .assignee "$PENDING")
    lines_into CONFLICTS < <(jq -r '.conflicts[]' "$PENDING")
    [ "$(git -C "$wt" rev-parse --abbrev-ref HEAD)" = "$SYNC_BRANCH" ] || die "$wt is not on $SYNC_BRANCH"
    if [ ${#CONFLICTS[@]} -gt 0 ]; then
        # whoever committed the resolved merge did the hand work
        RESOLVED_BY=$(git -C "$wt" log -1 --format='%an <%ae>')
    fi
    build_and_apply "$wt" "$apply"
}

cmd_check() {
    local src tree shadow_tree
    # compare like with like: the optional recipes the shadow was made with, whatever this run was given
    if [ "$(shadow_optional)" != "$OPTIONAL" ]; then
        log "check uses the shadow's optional recipes '$(shadow_optional)' (not '$OPTIONAL')"
        OPTIONAL=$(shadow_optional)
    fi
    src=$(shadow_source)
    tree=$(rewrite_tree "$src")
    shadow_tree=$(git rev-parse "refs/heads/$SHADOW^{tree}")
    if [ "$tree" = "$shadow_tree" ]; then
        log "deterministic: rewrite of ${src:0:10} is still $tree"
    else
        log "DRIFT: rewrite of ${src:0:10} now gives $tree, the shadow holds $shadow_tree"
        git diff --stat "$shadow_tree" "$tree" >&2
        exit 1
    fi
}

need_db() { [ -n "$SYNC_PSQL" ] || die "set SYNC_PSQL (see the top of this file)"; }

valid_date() { [[ $1 =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || die "date must be YYYY-MM-DD: $1"; }

cmd_days() {
    need_db
    local n=${1:-14}
    [[ $n =~ ^[0-9]+$ ]] || die "N must be a number"
    psql_run < "$HERE/schema.sql" >/dev/null
    psql_run -P pager=off -v pair="$PAIR" -v n="$n" <<'SQL'
select sync_date as day, status, completion as how, completed_by, to_char(completed_at, 'MM-DD HH24:MI') as at,
       assignee, resolved_by, left(source_sha, 10) as source, note
from branch_sync.sync_day where pair = :'pair' order by sync_date desc limit :n;
SQL
}

cmd_mark() {
    need_db
    local date=${1:-} status=${2:-} note=${3:-}
    valid_date "$date"
    case "$status" in COMPLETED|SKIPPED) ;; *) die "status must be COMPLETED or SKIPPED" ;; esac
    psql_run < "$HERE/schema.sql" >/dev/null
    psql_run -v pair="$PAIR" -v d="$date" -v st="$status" -v by="$ACTOR" -v note="$note" >/dev/null <<'SQL'
insert into branch_sync.sync_day as d (pair, sync_date, status, completed_by, completed_at, completion, note)
values (:'pair', :'d'::date, :'st', :'by', now(), 'MARKED', nullif(:'note', ''))
on conflict (pair, sync_date) do update set status = excluded.status, completed_by = excluded.completed_by,
    completed_at = excluded.completed_at, completion = excluded.completion,
    note = coalesce(excluded.note, d.note), updated_at = now();
SQL
    log "day $date: $status, marked by $ACTOR"
}

cmd_assign() {
    need_db
    local date=${1:-} who=${2:-}
    valid_date "$date"
    [ -n "$who" ] || die "usage: sync.sh assign DATE WHO"
    local updated
    updated=$(psql_run -v pair="$PAIR" -v d="$date" -v who="$who" -At <<'SQL'
update branch_sync.sync_day set assignee = :'who', updated_at = now()
where pair = :'pair' and sync_date = :'d'::date returning 1;
SQL
)
    [ -n "$updated" ] || die "no day $date for $PAIR"
    log "day $date assigned to $who"
}

case "$COMMAND" in
    init) sync_from_remote; check_branches; start_record; cmd_init ;;
    daily) shift; sync_from_remote; check_branches; start_record; cmd_daily "$@" ;;
    finish) shift; sync_from_remote; check_branches; start_record; cmd_finish "$@" ;;
    resume) shift; sync_from_remote; check_branches; start_record; cmd_resume "$@" ;;
    check) sync_from_remote; check_branches; cmd_check ;;
    reconcile) need_db; sync_from_remote; db_reconcile ;;
    days) shift; cmd_days "$@" ;;
    mark) shift; cmd_mark "$@" ;;
    assign) shift; cmd_assign "$@" ;;
    *) usage ;;
esac
