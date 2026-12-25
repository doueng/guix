#if __has_include("vendor/sqlite3.c")
#include "vendor/sqlite3.c"
#endif

#include "include/CSQLite.h"

int agents_sqlite_bind_text(sqlite3_stmt *stmt, int index, const char *text, int length) {
    return sqlite3_bind_text(stmt, index, text, length, SQLITE_TRANSIENT);
}

int agents_sqlite_bind_blob(sqlite3_stmt *stmt, int index, const void *bytes, int length) {
    /* A null pointer would bind NULL, and an empty blob is not NULL. */
    return sqlite3_bind_blob(stmt, index, length ? bytes : "", length, SQLITE_TRANSIENT);
}
