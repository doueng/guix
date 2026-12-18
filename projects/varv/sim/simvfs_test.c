/*
 * simvfs_test.c — Native verification harness for sim/simvfs.c against
 * libsqlite3.so.0: runs varv.super.store's exact WAL schema, injects
 * SQLITE_FULL (ENOSPC), SQLITE_BUSY, and crash_before_fsync, and proves
 * SQLite WAL recovery restores the exact last durable commit with zero
 * corruption.
 */

#include <assert.h>
#include <sqlite3.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

int simvfs_init(void);
void simvfs_reset_all(void);
void simvfs_configure(uint64_t seed, uint32_t enospc_ppm, uint32_t busy_ppm, uint32_t crash_before_fsync_ppm);
void simvfs_clear_faults(void);
void simvfs_set_time_ms(int64_t epoch_ms);
void simvfs_crash(void);
int64_t simvfs_stat(int which);

static int exec_sql(sqlite3 *db, const char *sql) {
    char *err = NULL;
    int rc = sqlite3_exec(db, sql, NULL, NULL, &err);
    if (err) sqlite3_free(err);
    return rc;
}

static int query_int(sqlite3 *db, const char *sql) {
    sqlite3_stmt *stmt = NULL;
    int rc = sqlite3_prepare_v2(db, sql, -1, &stmt, NULL);
    assert(rc == SQLITE_OK);
    rc = sqlite3_step(stmt);
    assert(rc == SQLITE_ROW);
    int v = sqlite3_column_int(stmt, 0);
    sqlite3_finalize(stmt);
    return v;
}

int main(void) {
    assert(simvfs_init() == SQLITE_OK);
    simvfs_reset_all();
    simvfs_configure(42, 0, 0, 0);
    simvfs_set_time_ms(1765843200000LL);

    sqlite3 *db = NULL;
    int flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE;
    assert(sqlite3_open_v2("/sim/super.db", &db, flags, "simvfs") == SQLITE_OK);
    assert(exec_sql(db, "pragma journal_mode=wal;") == SQLITE_OK);
    assert(exec_sql(db, "pragma synchronous=full;") == SQLITE_OK);
    assert(exec_sql(db, "create table events (seq integer primary key, kind text not null, data text not null);") == SQLITE_OK);
    assert(exec_sql(db, "create table commands (id text primary key, result text not null);") == SQLITE_OK);

    /* Commit 1: durable */
    assert(exec_sql(db, "begin immediate; insert into events values (1, 'thread-created', '{:id \"T1\"}'); insert into commands values ('c1', '\"T1\"'); commit;") == SQLITE_OK);
    assert(query_int(db, "select count(*) from events;") == 1);
    assert(simvfs_stat(1) > 0); /* xSync ran */

    /* Inject crash_before_fsync on Commit 2 */
    simvfs_configure(42, 0, 0, 1000000);
    int rc_crash = exec_sql(db, "begin immediate; insert into events values (2, 'thread-created', '{:id \"T2\"}'); insert into commands values ('c2', '\"T2\"'); commit;");
    assert(rc_crash != SQLITE_OK);
    assert(simvfs_stat(4) >= 1); /* crash injected */
    sqlite3_close(db);

    /* Simulate SIGKILL + power loss: drop all unsynced dirty pages + wipe SHM */
    simvfs_crash();
    simvfs_clear_faults();

    /* Reopen and verify real SQLite WAL recovery */
    sqlite3 *db2 = NULL;
    assert(sqlite3_open_v2("/sim/super.db", &db2, flags, "simvfs") == SQLITE_OK);
    assert(query_int(db2, "select count(*) from events;") == 1);
    assert(query_int(db2, "select count(*) from commands;") == 1);

    /* Integrity check after WAL crash recovery */
    sqlite3_stmt *ic = NULL;
    assert(sqlite3_prepare_v2(db2, "pragma integrity_check;", -1, &ic, NULL) == SQLITE_OK);
    assert(sqlite3_step(ic) == SQLITE_ROW);
    assert(strcmp((const char *)sqlite3_column_text(ic, 0), "ok") == 0);
    sqlite3_finalize(ic);

    /* Inject SQLITE_FULL (ENOSPC) */
    simvfs_configure(99, 1000000, 0, 0);
    int rc_full = exec_sql(db2, "begin immediate; insert into events values (2, 'thread-created', '{:id \"T2\"}'); commit;");
    assert(rc_full == SQLITE_FULL);
    assert(simvfs_stat(2) >= 1);
    exec_sql(db2, "rollback;");

    /* Inject SQLITE_BUSY */
    simvfs_configure(100, 0, 1000000, 0);
    int rc_busy = exec_sql(db2, "begin immediate; insert into events values (2, 'thread-created', '{:id \"T2\"}'); commit;");
    assert(rc_busy == SQLITE_BUSY);
    assert(simvfs_stat(3) >= 1);
    exec_sql(db2, "rollback;");

    /* Clear faults and confirm Commit 2 succeeds cleanly */
    simvfs_clear_faults();
    assert(exec_sql(db2, "begin immediate; insert into events values (2, 'thread-created', '{:id \"T2\"}'); commit;") == SQLITE_OK);
    assert(query_int(db2, "select count(*) from events;") == 2);
    sqlite3_close(db2);

    printf("simvfs_test: ok (writes=%lld syncs=%lld enospc=%lld busy=%lld crashes=%lld dropped=%lld)\n",
           (long long)simvfs_stat(0), (long long)simvfs_stat(1),
           (long long)simvfs_stat(2), (long long)simvfs_stat(3),
           (long long)simvfs_stat(4), (long long)simvfs_stat(5));
    return 0;
}
