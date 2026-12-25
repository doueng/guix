#ifndef AGENTS_CSQLITE_H
#define AGENTS_CSQLITE_H

#if __has_include("../vendor/sqlite3.h")
#include "../vendor/sqlite3.h"
#else
#include <sqlite3.h>
#endif

/* SQLITE_TRANSIENT is a function-pointer cast, which Swift cannot import. */
int agents_sqlite_bind_text(sqlite3_stmt *stmt, int index, const char *text, int length);
int agents_sqlite_bind_blob(sqlite3_stmt *stmt, int index, const void *bytes, int length);

#endif
