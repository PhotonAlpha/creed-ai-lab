#!/usr/bin/env bash
# Regenerates src/main/resources/META-INF/creed-sync/{boot4,jackson3}-relocations.tsv: the types Spring Boot 4 and
# Jackson 3 moved, computed from the jars - not from release notes. RelocateTypes applies a table in one pass per file
# (com.creed.sync.generated.* in META-INF/rewrite/relocations.yml); as 700 declarative ChangeType steps the ruoyi
# rewrite went from 4 to 20+ minutes.
#
#   Boot:    every class of the Boot OLD_BOOT jars missing at the same name in the BOOT jars, matched to the one class of
#            the same simple name there (or "Data" + name: Boot 4 renamed RedisProperties -> DataRedisProperties & co.).
#            An old package whose moved classes all land in one new package, same names, none left behind, becomes one
#            ChangePackage; the rest are single ChangeTypes. No unique match = not emitted (listed on stderr's count).
#   Jackson: jackson-databind JACKSON2 classes missing in JACKSON3 under the same relative name, unique simple-name
#            match. Written as tools.jackson.X -> tools.jackson.Y: they run AFTER UpgradeJackson_2_3, which has already
#            turned com.fasterxml.jackson.databind.* into tools.jackson.databind.* without moving these
#            (ser.std.NumberSerializer -> ser.jdk.NumberSerializer, deser.std.StringDeserializer -> deser.jdk.…).
#
# Why generated: rewrite-spring 6.37.1's MigrateAutoconfigurePackages misses many (ruoyi-vue-pro, 2026-12-09:
# RedisProperties, SqlInitializationProperties, MeterRegistryCustomizer, RedisAutoConfiguration ...), and each one is
# a compile error on the jdk21 side or a hand fix that conflicts later. Unused entries cost nothing: ChangeType /
# ChangePackage only touch sources that use the type. A wrong unique-name match is possible in theory; the daily build
# is the gate.
#
# Usage: recipes/gen-relocations.sh   (needs network or a filled local repo; JDK + mvn + python3 on the PATH)
set -euo pipefail
OLD_BOOT=${OLD_BOOT:-3.5.16} BOOT=${BOOT:-4.1.1} JACKSON2=${JACKSON2:-2.21.8} JACKSON3=${JACKSON3:-3.1.9}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$HERE/src/main/resources/META-INF/creed-sync
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT

copy() { # name, gav..., with exclusions: the jars themselves, nothing transitive
    local name=$1; shift
    { echo "<project><modelVersion>4.0.0</modelVersion><groupId>x</groupId><artifactId>$name</artifactId><version>1</version><dependencies>"
      local g a v
      for gav in "$@"; do IFS=: read -r g a v <<< "$gav"
          echo "<dependency><groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version><exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId></exclusion></exclusions></dependency>"
      done
      echo "</dependencies></project>"; } > "$W/$name.xml"
    mvn -B -q -f "$W/$name.xml" dependency:copy-dependencies -DoutputDirectory="$W/$name" >&2
}
classes() { # dir -> top-level class names
    for j in "$1"/*.jar; do unzip -Z1 "$j"; done | grep '\.class$' | grep -v -e '\$' -e package-info -e module-info \
        | sed 's|\.class$||; s|/|.|g' | LC_ALL=C sort -u
}
boot_modules() { # version -> the Boot module artifactIds its BOM lists (no starters / build tooling)
    mvn -B -q dependency:get -Dartifact="org.springframework.boot:spring-boot-dependencies:$1:pom" >&2
    local bom
    bom=$(mvn -B -q help:evaluate -Dexpression=settings.localRepository -DforceStdout)/org/springframework/boot/spring-boot-dependencies/$1/spring-boot-dependencies-$1.pom
    grep -A1 '<groupId>org.springframework.boot</groupId>' "$bom" | sed -n 's/.*<artifactId>\(spring-boot[^<]*\)<\/artifactId>.*/\1/p' \
        | grep -vE 'starter|docker-compose|testcontainers|maven-plugin|gradle|loader|buildpack|properties-migrator|-tools|jarmode|devtools|dependencies|parent' \
        | LC_ALL=C sort -u | sed "s/^/org.springframework.boot:/; s/\$/:$1/"
}

copy boot-old $(boot_modules "$OLD_BOOT")
copy boot-new $(boot_modules "$BOOT")
copy jackson2 "com.fasterxml.jackson.core:jackson-databind:$JACKSON2"
copy jackson3 "tools.jackson.core:jackson-databind:$JACKSON3"
classes "$W/boot-old" > "$W/boot-old.txt"; classes "$W/boot-new" > "$W/boot-new.txt"
classes "$W/jackson2" | sed 's/^com\.fasterxml\.jackson\./tools.jackson./' > "$W/jackson2.txt"; classes "$W/jackson3" > "$W/jackson3.txt"

python3 -I - "$W" "$OUT" "$OLD_BOOT" "$BOOT" "$JACKSON2" "$JACKSON3" <<'PY'
import sys, collections
w, out, old_boot, boot, j2, j3 = sys.argv[1:]
def read(n): return set(open(f"{w}/{n}.txt").read().split())

def relocations(old, new, rename_prefix=None):
    by_name = collections.defaultdict(list)
    for c in new: by_name[c.rsplit('.', 1)[1]].append(c)
    moved = {}
    for c in sorted(old - new):
        n = c.rsplit('.', 1)[1]
        cands = by_name.get(n) or (by_name.get(rename_prefix + n, []) if rename_prefix else [])
        if len(cands) == 1: moved[c] = cands[0]
    targets = collections.defaultdict(set)
    for o, n in moved.items():
        targets[o.rsplit('.', 1)[0]].add((o.rsplit('.', 1)[1] == n.rsplit('.', 1)[1], n.rsplit('.', 1)[0]))
    new_pkgs = {c.rsplit('.', 1)[0] for c in new}
    pkgs = {p: next(iter(t))[1] for p, t in targets.items() if len(t) == 1 and next(iter(t))[0] and p not in new_pkgs}
    types = {o: n for o, n in moved.items() if o.rsplit('.', 1)[0] not in pkgs}
    print(f"{len(old - new)} gone, {len(moved)} relocated: {len(pkgs)} packages + {len(types)} types", file=sys.stderr)
    return pkgs, types

def write(name, title, pkgs, types):
    with open(f"{out}/{name}", 'w') as f:
        f.write(f"# GENERATED by recipes/gen-relocations.sh - do not edit. {title}\n# kind<TAB>old<TAB>new\n")
        for p in sorted(pkgs): f.write(f"package\t{p}\t{pkgs[p]}\n")
        for o in sorted(types): f.write(f"type\t{o}\t{types[o]}\n")

write('boot4-relocations.tsv', f"Spring Boot {old_boot} -> {boot}", *relocations(read('boot-old'), read('boot-new'), 'Data'))
# tools.jackson.X -> tools.jackson.Y: applied after UpgradeJackson_2_3 has renamed the packages
write('jackson3-relocations.tsv', f"jackson-databind {j2} -> {j3}", *relocations(read('jackson2'), read('jackson3')))
PY
echo "wrote $OUT/*.tsv" >&2
