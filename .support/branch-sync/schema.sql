-- Branch-sync run records (sync.sh). Idempotent: sync.sh applies it before every write.
-- Own schema so it can share a database (here migration_risk, whose UI will show it) without touching
-- that application's Flyway history. Add columns with ALTER ... ADD COLUMN IF NOT EXISTS, never edit a
-- CREATE below into a different shape: existing databases would keep the old one.
set client_min_messages = warning;   -- no NOTICE for every "already exists"
create schema if not exists branch_sync;

-- One row per sync.sh init / daily / finish invocation; `record` is the same JSON the run writes to disk.
create table if not exists branch_sync.sync_run (
    run_id              uuid        primary key,
    pair                text        not null,            -- '<source> -> <target>'
    command             text        not null,            -- init | daily | finish
    sync_date           date        not null,
    result              text        not null,            -- INITIALIZED UP_TO_DATE BUILT APPLIED CONFLICT REWRITE_FAILED BUILD_FAILED ERROR
    exit_code           integer     not null,
    source_sha          text,
    previous_source_sha text,
    new_commits         integer,
    shadow_sha          text,
    sync_branch         text,
    sync_head           text,
    conflicts           jsonb       not null default '[]',
    rerere_resolved     jsonb       not null default '[]',
    assignee            text,
    resolved_by         text,
    runner              text        not null,
    host                text,
    recipe_config_hash  text,
    started_at          timestamptz not null,
    finished_at         timestamptz not null,
    record              jsonb       not null
);
create index if not exists sync_run_pair_date on branch_sync.sync_run (pair, sync_date);

-- One row per pair and day: is the day done, and who did it / who has to.
create table if not exists branch_sync.sync_day (
    pair          text        not null,
    sync_date     date        not null,
    status        text        not null,   -- NO_CHANGES AWAITING_MERGE CONFLICT FAILED COMPLETED SKIPPED
    source_sha    text,
    shadow_sha    text,
    sync_branch   text,
    assignee      text,                   -- who has to act while it is not done
    resolved_by   text,                   -- who resolved the conflict by hand
    completed_by  text,                   -- who finished it
    completed_at  timestamptz,
    completion    text,                   -- AUTO MANUAL MERGED MARKED
    note          text,
    last_run_id   uuid references branch_sync.sync_run (run_id),
    updated_at    timestamptz not null default now(),
    primary key (pair, sync_date)
);
